package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.function.Consumer;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.ProductMetadata;

/** The workspace controls transitions. Physical keys, staged bytes and checks stay here. */
@Service
public final class ProductArtifacts {
    public static final class ToolsUnavailable extends IOException {}
    public static final class TransferInterrupted extends IOException {}

    private final ProductLimits limits;
    private final LocalArtifactStore store;
    private final ArtifactRepository catalogue;
    private final ArtifactService artifacts;
    private final GdalAdapter adapter;
    private final TransactionTemplate transaction;

    ProductArtifacts(ProductLimits limits, LocalArtifactStore store, ArtifactRepository catalogue,
                     ArtifactService artifacts, GdalAdapter adapter, TransactionTemplate transaction) {
        this.limits = limits;
        this.store = store;
        this.catalogue = catalogue;
        this.artifacts = artifacts;
        this.adapter = adapter;
        this.transaction = transaction;
    }

    static boolean isTar(String name) {
        return name.toLowerCase(java.util.Locale.ROOT).endsWith(".tar");
    }

    public boolean matches(InputStream body, long size, String sha256) throws IOException {
        var digest = PayloadDigest.compute(body);
        return digest.sizeBytes() == size && digest.sha256().equals(sha256);
    }

    public void receive(InputStream body, long size, String name, Consumer<UUID> pending) throws IOException {
        if (size < 1 || size > limits.maxBytes()) throw new TransferInterrupted();
        ArtifactRepository.Payload source;
        try (var work = store.rasterWorkspace(size + limits.reserveBytes() + ProductLimits.INSPECTION_BYTES)) {
            var file = work.directory().resolve("upload.part");
            try (var out = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW)) {
                byte[] buffer = new byte[65536];
                long remaining = size;
                while (remaining > 0) {
                    int read;
                    try {
                        read = body.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                    } catch (IOException interrupted) {
                        throw new TransferInterrupted();
                    }
                    if (read < 1 || Thread.currentThread().isInterrupted()) throw new TransferInterrupted();
                    out.write(buffer, 0, read);
                    remaining -= read;
                }
                if (body.read() != -1) throw new TransferInterrupted();
            }
            try (var staged = store.stagedRasterFile(work, "upload.part")) {
                if (staged.sizeBytes() != size) throw new TransferInterrupted();
                source = publish(staged);
            }
        }
        // A failed close must never strand a committed PENDING row without a worker.
        transaction.executeWithoutResult(status -> {
            catalogue.insertProduct(source, name);
            pending.accept(source.id().value());
        });
    }

    public void inspect(UUID id, String name, Consumer<ProductMetadata> ready) throws IOException {
        var product = catalogue.product(id, false);
        ProductMetadata metadata;
        ArtifactRepository.Payload preview;
        try (var work = store.rasterWorkspace(limits.reserveBytes() + ProductLimits.INSPECTION_BYTES)) {
            metadata = adapter.inspect(work, product, limits, isTar(name));
            try (var staged = store.stagedRasterFile(work, "display.png")) {
                preview = publish(staged);
            }
        }
        transaction.executeWithoutResult(status -> {
            catalogue.insertProductPreview(id, preview);
            ready.accept(metadata);
        });
    }

    private static ArtifactRepository.Payload publish(ArtifactStore.Staged staged) throws IOException {
        var id = ArtifactId.generate();
        return new ArtifactRepository.Payload(id, staged.finish(id), staged.sizeBytes(),
                PayloadDigest.ALGORITHM, staged.sha256());
    }

    public ArtifactService.RenderedPreview preview(UUID id) throws IOException {
        var png = catalogue.product(id, true);
        try (var input = artifacts.verifiedStream(png)) {
            return new ArtifactService.RenderedPreview(input.readAllBytes(), png.digest());
        }
    }
}
