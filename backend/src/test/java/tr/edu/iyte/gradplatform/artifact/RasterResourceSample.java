package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Linux acceptance measurements only. Sampled RSS includes shared pages in each process. */
final class RasterResourceSample implements AutoCloseable {
    private final java.util.concurrent.ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private int samples;
    private long peakRss;
    private long peakScratch;

    RasterResourceSample(Path directory) {
        timer.scheduleWithFixedDelay(() -> {
            var jvm = ProcessHandle.current();
            try (var children = jvm.descendants(); var files = Files.walk(directory)) {
                long rss = rss(jvm) + children.mapToLong(RasterResourceSample::rss).sum();
                long scratch = files.filter(Files::isRegularFile)
                        .filter(file -> !file.getFileName().toString().equals("source.zip"))
                        .mapToLong(path -> path.toFile().length()).sum();
                synchronized (this) {
                    peakRss = Math.max(peakRss, rss);
                    peakScratch = Math.max(peakScratch, scratch);
                    samples++;
                }
            } catch (IOException | java.io.UncheckedIOException transientFile) {
                // A new operation may not have created its scratch directory yet.
            }
        }, 0, 25, TimeUnit.MILLISECONDS);
    }

    private static long rss(ProcessHandle process) {
        try (var lines = Files.lines(Path.of("/proc", Long.toString(process.pid()), "status"))) {
            return lines.filter(line -> line.startsWith("VmRSS:"))
                    .mapToLong(line -> Long.parseLong(line.split("\\s+")[1])).findFirst().orElse(0);
        } catch (IOException | java.io.UncheckedIOException gone) {
            return 0;
        }
    }

    @Override
    public synchronized String toString() {
        return "samples=" + samples + " RSS_KiB=" + peakRss + " scratch_bytes=" + peakScratch;
    }

    @Override
    public void close() {
        timer.shutdownNow();
        timer.close();
    }
}
