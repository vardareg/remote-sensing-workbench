package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;

/** Private, flat, per-operation storage. No file in objects/ or .staging/ is ever a cleanup target. */
final class RasterWorkspace implements AutoCloseable {
    private static final String MARKER = ".iyte-gdal-owner";
    private static final String LOCK = ".iyte-gdal-lock";
    private static final String INSTANCE = UUID.randomUUID().toString();
    private static final String PREFIX = "step-";
    private static final String PERMISSIONS = "rwx------";
    private final Path directory;
    private final String owner;
    private final Object identity;
    private Runnable release;
    private FileChannel lockChannel;

    private RasterWorkspace(Path directory, String owner) throws IOException {
        this.directory = directory;
        this.owner = owner;
        this.identity = Files.readAttributes(directory, BasicFileAttributes.class, NOFOLLOW_LINKS).fileKey();
    }

    static RasterWorkspace create(Path root, long required, Runnable release) throws IOException {
        Path parent = privateRoot(root);
        requireSpace(required, Files.getFileStore(parent).getUsableSpace());
        Path step = Files.createDirectory(parent.resolve(PREFIX + UUID.randomUUID()),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(PERMISSIONS)));
        FileChannel channel = null;
        try {
            String owner = step.getFileName() + "\n" + ProcessHandle.current().pid() + "\n" + INSTANCE;
            channel = FileChannel.open(step.resolve(LOCK), CREATE_NEW, WRITE);
            channel.lock();
            Files.writeString(step.resolve(MARKER), owner, CREATE_NEW);
            var workspace = new RasterWorkspace(step, owner);
            workspace.lockChannel = channel;
            workspace.release = release;
            return workspace;
        } catch (IOException failed) {
            if (channel != null) channel.close();
            Files.deleteIfExists(step.resolve(MARKER));
            Files.deleteIfExists(step.resolve(LOCK));
            Files.deleteIfExists(step);
            throw failed;
        }
    }

    private static Path privateRoot(Path root) throws IOException {
        Files.createDirectories(root);
        if (!root.equals(root.toRealPath())) {
            throw new IOException("Expected a local artifact directory without symbolic links");
        }
        String type = Files.getFileStore(root).type();
        if (Set.of("tmpfs", "ramfs", "devtmpfs").contains(type)) {
            throw new IOException("Raster scratch requires disk-backed artifact storage");
        }
        Path parent = root.resolve(".gdal");
        Files.createDirectories(parent, PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString(PERMISSIONS)));
        if (!Files.isDirectory(parent, NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(parent, NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString(PERMISSIONS))
                || !Files.getFileStore(parent).equals(Files.getFileStore(root))) {
            throw new IOException("Invalid private raster directory");
        }
        return parent;
    }

    static void requireSpace(long required, long available) throws IOException {
        if (required < 0 || available < required) {
            throw new IOException("Insufficient disk space: need " + required + " bytes, available " + available);
        }
    }

    Path directory() {
        return directory;
    }

    private static String ownerOf(Path step) throws IOException {
        Path marker = step.resolve(MARKER);
        if (!Files.isDirectory(step, NOFOLLOW_LINKS) || !Files.isRegularFile(marker, NOFOLLOW_LINKS)) {
            return "";
        }
        try (var input = Files.newInputStream(marker, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(113);
            return bytes.length > 112 ? "" : new String(bytes, StandardCharsets.US_ASCII);
        }
    }

    static void recover(Path root) throws IOException {
        if (!Files.isDirectory(root.resolve(".gdal"), NOFOLLOW_LINKS)) {
            return;
        }
        try (var steps = Files.newDirectoryStream(privateRoot(root), PREFIX + "*")) {
            for (Path step : steps) {
                String name = step.getFileName().toString();
                String marker = ownerOf(step);
                String[] owner = marker.split("\n", -1);
                if ((owner.length != 2 && owner.length != 3) || !owner[0].equals(name)) {
                    continue;
                }
                try {
                    UUID uuid = UUID.fromString(name.substring(PREFIX.length()));
                    long pid = Long.parseLong(owner[1]);
                    if (!name.equals(PREFIX + uuid) || pid <= 0) continue;
                    if (owner.length == 2) {
                        // Pre-lock workspaces can only be reclaimed using the old PID rule.
                        if (ProcessHandle.of(pid).isEmpty()) new RasterWorkspace(step, marker).close();
                    } else if (!INSTANCE.equals(owner[2]) && UUID.fromString(owner[2]).toString().equals(owner[2])) {
                        // PID 1 can be reused on every container start. A live writer holds
                        // the lock even when its PID is invisible in this namespace.
                        Path lock = step.resolve(LOCK);
                        if (!Files.isRegularFile(lock, NOFOLLOW_LINKS)) continue;
                        try (var channel = FileChannel.open(lock, WRITE, NOFOLLOW_LINKS);
                             var acquired = channel.tryLock()) {
                            if (acquired != null) new RasterWorkspace(step, marker).close();
                        }
                    }
                } catch (IllegalArgumentException unknown) {
                    // A partial, malformed or unrecognized marker is not evidence of ownership.
                }
            }
        }
    }

    @Override
    public synchronized void close() throws IOException {
        try {
            try (var channel = lockChannel) {
                clean();
            }
        } finally {
            if (release != null) {
                release.run();
                release = null;
            }
        }
    }

    private void clean() throws IOException {
        // A reused step name (even with the same marker text) must not redirect cleanup.
        if (identity == null || !directory.equals(directory.toRealPath())
                || !identity.equals(Files.readAttributes(directory, BasicFileAttributes.class, NOFOLLOW_LINKS).fileKey())
                || !owner.equals(ownerOf(directory))) {
            throw new IOException("Raster workspace ownership changed");
        }
        // No recursive deletion. Keep the marker until the last file.
        try (var files = Files.newDirectoryStream(directory)) {
            for (Path file : files) {
                if (!file.getFileName().toString().equals(MARKER)) {
                    Files.delete(file);
                }
            }
        }
        Files.delete(directory.resolve(MARKER));
        Files.delete(directory);
    }
}
