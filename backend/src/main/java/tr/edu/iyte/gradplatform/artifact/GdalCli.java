package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.info.Info;
import org.springframework.boot.actuate.info.InfoContributor;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Only the adapter builds arguments. Never propagate an argv, path or raw tool diagnostic to a caller. */
@Component
final class GdalCli implements InfoContributor {
    private static final Pattern VERSION = Pattern.compile("^GDAL (3\\.(\\d{1,2})\\.\\d{1,3})\\b");
    private static final List<String> DRIVERS = List.of("JP2OpenJPEG", "SENTINEL2", "ENVI", "GTiff", "PNG");
    private static final Path SETPRIV = Path.of("/usr/bin/setpriv");
    private final Path bin;
    private final Duration timeout;
    private final ReentrantLock commands = new ReentrantLock(true);
    private final Object lifecycle = new Object();
    private Process active;
    private boolean stopping;
    private Status status;

    GdalCli(@Value("${iyte.gdal.bin}") Path bin, @Value("${iyte.gdal.timeout}") Duration timeout) {
        this.bin = bin;
        this.timeout = timeout;
    }

    record Status(boolean available, String reason, String version, List<String> drivers) {}

    @Override
    public void contribute(Info.Builder builder) {
        builder.withDetail("gdal", status());
    }

    // Probe on first use, independently of plugin initialization and the mandatory health check.
    synchronized Status status() {
        if (status == null) {
            try {
                String version = version(info(null, "--version"));
                if (!version.equals(version(translate(null, "--version")))) {
                    throw new IOException("GDAL tool versions differ");
                }
                String formats = info(null, "--formats");
                for (String driver : DRIVERS) {
                    String access = switch (driver) {
                        case "ENVI", "GTiff", "PNG" -> "rw";
                        default -> "r";
                    };
                    var format = Pattern.compile("^\\s*" + driver + "\\s+-raster[^ ]*\\s+\\(" + access);
                    if (formats.lines().noneMatch(line -> format.matcher(line).find())) {
                        throw new IOException("Missing GDAL driver or required access for " + driver);
                    }
                }
                status = new Status(true, "", version, DRIVERS);
            } catch (IOException failure) {
                var unavailable = new Status(false, failure.getMessage(), "", List.of());
                // An interrupted caller says nothing about the shared installation.
                if (Thread.currentThread().isInterrupted()) return unavailable;
                status = unavailable;
            }
        }
        return status;
    }

    private static String version(String output) throws IOException {
        var match = VERSION.matcher(output);
        if (!match.find() || Integer.parseInt(match.group(2)) < 13) {
            throw new IOException("Expected GDAL 3.13 or newer in the 3.x series");
        }
        return match.group(1);
    }

    String info(Path work, String... args) throws IOException {
        return run(work, "gdalinfo", args);
    }

    String translate(Path work, String... args) throws IOException {
        return run(work, "gdal_translate", args);
    }

    void requireWarp() {
        var installation = status();
        if (!installation.available()) throw new IllegalArgumentException(installation.reason());
        try {
            if (!installation.version().equals(version(warp(null, "--version")))) {
                throw new IllegalArgumentException("GDAL and gdalwarp versions differ. Use the same GDAL installation.");
            }
        } catch (IOException failure) {
            throw new IllegalArgumentException("Cannot check gdalwarp for alignment. " + failure.getMessage(), failure);
        }
    }

    String warp(Path work, String... args) throws IOException {
        return run(work, "gdalwarp", args);
    }

    private Process start(Path work, String tool, String[] args) throws IOException {
        var binary = bin.resolve(tool);
        if (!bin.isAbsolute() || !Files.isExecutable(binary) || !Files.isRegularFile(binary)) {
            throw new IOException("Missing local " + tool);
        }
        if (!Files.isExecutable(SETPRIV)) {
            throw new IOException("Missing setpriv for GDAL process supervision");
        }
        // Native tools run directly after exec. Even SIGKILL of the JVM must stop an active helper.
        var command = new ArrayList<>(List.of(SETPRIV.toString(), "--pdeathsig", "KILL", "--", binary.toString()));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command);
        var env = builder.environment();
        env.clear();
        env.putAll(Map.of("LC_ALL", "C", "GDAL_PAM_ENABLED", "NO", "GDAL_CACHEMAX", "128",
                "GDAL_NUM_THREADS", "1", "OPJ_NUM_THREADS", "1", "PROJ_NETWORK", "OFF",
                "GDAL_CONFIG_FILE", "/dev/null", "GDAL_DISABLE_READDIR_ON_OPEN", "TRUE"));
        if (work != null) {
            builder.directory(work.toFile());
            env.put("TMPDIR", work.toString());
            env.put("CPL_TMPDIR", work.toString());
        }
        synchronized (lifecycle) {
            checkRunning();
            if (active != null) {
                throw new IOException("GDAL helper already in use");
            }
            try {
                active = builder.start();
                return active;
            } catch (IOException unavailable) {
                throw new IOException("Cannot start local " + tool);
            }
        }
    }

    // Serialize native processes, including alignment preflight. Cached readiness and shutdown
    // must not wait behind a long read, and interrupted workers must not launch another child.
    private String run(Path work, String tool, String[] args) throws IOException {
        try {
            commands.lockInterruptibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("GDAL operation interrupted");
        }
        try {
            return execute(work, tool, args);
        } finally {
            commands.unlock();
        }
    }

    private String execute(Path work, String tool, String[] args) throws IOException {
        if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofHours(1)) > 0) {
            throw new IOException("Invalid GDAL timeout");
        }
        var process = start(work, tool, args);
        try {
            var output = drain(process.getInputStream(), 128 * 1024);
            var errors = drain(process.getErrorStream(), 8192);
            process.getOutputStream().close();
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IOException(tool + " timed out");
            }
            checkRunning();
            String diagnostic = errors.get(1, TimeUnit.SECONDS);
            if (process.exitValue() != 0) {
                String space = diagnostic != null && diagnostic.contains("No space left on device") ? " (disk full)" : "";
                throw new IOException(tool + " exited " + process.exitValue() + space);
            }
            String result = output.get(1, TimeUnit.SECONDS);
            if (result == null || diagnostic == null) {
                throw new IOException(tool + " output limit exceeded");
            }
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("GDAL operation interrupted");
        } catch (ExecutionException | TimeoutException failed) {
            throw new IOException("Could not drain GDAL output");
        } finally {
            synchronized (lifecycle) {
                terminate(process);
                active = null;
            }
        }
    }

    private static FutureTask<String> drain(InputStream input, int limit) {
        var capture = new FutureTask<>(() -> {
            try (input) {
                byte[] bytes = input.readNBytes(limit + 1);
                if (bytes.length > limit) {
                    input.transferTo(java.io.OutputStream.nullOutputStream());
                    return null;
                }
                return new String(bytes, StandardCharsets.UTF_8);
            }
        });
        Thread.ofPlatform().daemon().name("iyte-gdal-output").start(capture);
        return capture;
    }

    void checkRunning() throws IOException {
        synchronized (lifecycle) {
            if (stopping || Thread.currentThread().isInterrupted()) {
                throw new IOException("GDAL operation interrupted");
            }
        }
    }

    @EventListener(ContextClosedEvent.class)
    void stop() {
        synchronized (lifecycle) {
            stopping = true;
            if (active != null) {
                terminate(active);
            }
        }
    }

    private static void terminate(Process process) {
        if (process.isAlive()) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            // A previously interrupted worker still has to reap the writer before deleting its files.
            boolean interrupted = Thread.interrupted();
            try {
                process.waitFor(1, TimeUnit.SECONDS);
            } catch (InterruptedException again) {
                interrupted = true;
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
