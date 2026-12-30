package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.zip.ZipFile;

import jakarta.annotation.PostConstruct;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.ContentWriter;
import tr.edu.iyte.gradplatform.model.RasterInput;

@Component
final class LocalArtifactStore implements ArtifactStore {

    private final Path root;
    private long reservedRasterBytes;

    LocalArtifactStore(@Value("${iyte.artifacts.root}") Path root) {
        if (root.toString().isBlank()) {
            throw new IllegalArgumentException("Artifact root is required");
        }
        this.root = root.toAbsolutePath().normalize();
    }

    @PostConstruct
    void recoverRasterWork() {
        try {
            RasterWorkspace.recover(root);
        } catch (IOException | UnsupportedOperationException failed) {
            LoggerFactory.getLogger(LocalArtifactStore.class).warn("Could not reconcile private raster scratch");
        }
    }

    // The upload stream and a running window can overlap even though GDAL calls are serialized.
    // Conservatively count the full budget of every active step until its scratch is closed.
    @Override
    public synchronized RasterWorkspace rasterWorkspace(long requiredBytes) throws IOException {
        if (requiredBytes < 0 || requiredBytes > Long.MAX_VALUE - reservedRasterBytes) {
            throw new IOException("Invalid combined raster disk budget");
        }
        long total = reservedRasterBytes + requiredBytes;
        var workspace = RasterWorkspace.create(root, total, () -> release(requiredBytes));
        reservedRasterBytes = total;
        return workspace;
    }

    synchronized void checkSpace(long required) {
        try {
            long total = Math.addExact(reservedRasterBytes, required);
            long free = Files.getFileStore(root).getUsableSpace();
            if (total > free) {
                throw new IllegalArgumentException("Insufficient disk space. Need " + total
                        + " bytes, available " + free + " bytes.");
            }
        } catch (IOException | ArithmeticException unavailable) {
            throw new IllegalArgumentException("Cannot verify the raster disk budget.");
        }
    }

    private synchronized void release(long bytes) {
        reservedRasterBytes -= bytes;
    }

    /** Reuse the existing no-replacement publication primitive for files completed by a local helper. */
    Staged stagedRasterFile(RasterWorkspace work, String name) throws IOException {
        if (!name.equals("grid.tif") && !name.equals("display.png") && !name.equals("upload.part")) {
            throw new IllegalArgumentException("Unexpected grid output");
        }
        Path file = work.directory().resolve(name);
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            var digest = PayloadDigest.compute(input);
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            return new LocalStaged(root.resolve("objects"), file, digest.sizeBytes(), digest.sha256());
        }
    }

    private static Path directory(Path path) throws IOException {
        Files.createDirectories(path);
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new ArtifactAccessException(ArtifactAccessException.Reason.INVALID_STORAGE_KEY);
        }
        return path;
    }

    @Override
    public SeekableByteChannel open(ArtifactId id, String storageKey) throws IOException {
        return Files.newByteChannel(object(id, storageKey), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    }

    private Path object(ArtifactId id, String storageKey) throws ArtifactAccessException {
        Path objects = root.resolve("objects");
        if (!id.value().toString().equals(storageKey) || Files.isSymbolicLink(objects)) {
            throw new ArtifactAccessException(ArtifactAccessException.Reason.INVALID_STORAGE_KEY);
        }
        return objects.resolve(storageKey);
    }

    @Override
    public void unlink(ArtifactId id, String storageKey) throws IOException {
        Files.deleteIfExists(object(id, storageKey));
    }

    ZipFile verifiedZip(RasterWorkspace work, RasterInput source) throws IOException {
        return new ZipFile(pinArchive(work, BoundRaster.resolve(source)).toFile());
    }

    Path pinArchive(RasterWorkspace work, ArtifactRepository.Payload payload) throws IOException {
        if (!PayloadDigest.ALGORITHM.equals(payload.digestAlgorithm())) {
            throw new ArtifactAccessException(ArtifactAccessException.Reason.UNSUPPORTED_DIGEST);
        }
        // Pin the inode first. A replaced object name cannot redirect the subsequent archive open.
        Path link = work.directory().resolve("source.zip");
        try {
            Files.createLink(link, object(payload.id(), payload.storageKey()));
            if (!Files.isRegularFile(link, LinkOption.NOFOLLOW_LINKS)) {
                throw new ArtifactAccessException(ArtifactAccessException.Reason.INVALID_STORAGE_KEY);
            }
            try (var channel = Files.newByteChannel(link, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                PayloadDigest.verifyBytes(channel, payload.sizeBytes(), payload.digest());
            }
        } catch (java.nio.file.NoSuchFileException missing) {
            throw new ArtifactAccessException(ArtifactAccessException.Reason.MISSING_PAYLOAD);
        }
        return link;
    }

    @Override
    public Staged stage(RasterWorkspace workspace, boolean preview, ContentWriter writer) throws IOException {
        if (workspace == null) return stage(writer);
        String name = preview ? "display.png" : "grid.tif";
        try (var output = Files.newOutputStream(workspace.directory().resolve(name), StandardOpenOption.CREATE_NEW)) {
            writer.writeTo(output);
        }
        return stagedRasterFile(workspace, name);
    }

    @Override
    public Staged stage(ContentWriter writer) throws IOException {
        Path staging = directory(root.resolve(".staging"));
        Path file = Files.createTempFile(staging, "payload-", ".part");
        try {
            try (var output = Files.newOutputStream(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                writer.writeTo(output);
            }
            try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                var digest = PayloadDigest.compute(input);
                return new LocalStaged(root.resolve("objects"), file, digest.sizeBytes(), digest.sha256());
            }
        } catch (IOException | RuntimeException | Error failure) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private record LocalStaged(Path objects, Path file, long sizeBytes, String sha256) implements Staged {
        @Override
        public SeekableByteChannel open() throws IOException {
            return Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        }

        @Override
        public String finish(ArtifactId id) throws IOException {
            String key = id.value().toString();
            directory(objects);
            // ATOMIC_MOVE may replace an existing target. A hard link fails if the name is taken.
            Files.createLink(objects.resolve(key), file);
            return key;
        }

        @Override
        public void close() throws IOException {
            Files.deleteIfExists(file);
        }
    }
}
