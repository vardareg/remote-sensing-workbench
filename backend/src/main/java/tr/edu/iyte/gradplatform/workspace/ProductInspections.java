package tr.edu.iyte.gradplatform.workspace;

import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Service;

import tr.edu.iyte.gradplatform.artifact.ProductArtifacts;
import tr.edu.iyte.gradplatform.artifact.ProductLimits;
import tr.edu.iyte.gradplatform.artifact.UnsupportedProduct;
import tr.edu.iyte.gradplatform.workspace.LibraryService.Detail;
import tr.edu.iyte.gradplatform.workspace.LibraryService.State;

/** One active large transfer and inspection at a time. No automatic resume or durable job queue. */
@Service
public final class ProductInspections implements SmartInitializingSingleton {
    private final LibraryRepository library;
    private final ProductArtifacts products;
    private final ProductLimits limits;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final Semaphore transfer = new Semaphore(1);
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("product-inspection").daemon(true).factory());

    ProductInspections(LibraryRepository library, ProductArtifacts products, ProductLimits limits) {
        this.library = library;
        this.products = products;
        this.limits = limits;
    }

    @Override
    public void afterSingletonsInstantiated() {
        library.interruptPending();
    }

    public Detail byRequest(UUID request) {
        return library.detail(library.byRequest(request).orElseThrow(WorkspaceException::missing));
    }

    public Detail receive(UUID request, String name, long size, InputStream input) throws IOException {
        if (!name.matches("(?i)[^/\\\\\\p{Cntrl}]{1,220}\\.(zip|tar)") || name.isBlank()) {
            throw new WorkspaceException("INVALID_FILENAME", "Choose a Sentinel-2 L2A ZIP or Landsat Collection 2 Level-2 TAR.");
        }
        if (size < 1) throw new WorkspaceException("INVALID_LENGTH", "A non-empty file and Content-Length are required.");
        if (size > limits.maxBytes()) {
            throw new WorkspaceException("PRODUCT_TOO_LARGE", "Package exceeds the configured limit of "
                    + limits.maxBytes() + " bytes.");
        }
        if (!transfer.tryAcquire()) throw busy();
        try {
            var existing = library.byRequest(request);
            if (existing.isPresent()) {
                var detail = library.detail(existing.get());
                if (size != detail.item().sizeBytes() || !name.equals(detail.item().displayName())
                        || !products.matches(input, size, detail.archiveSha256())) {
                    throw new WorkspaceException("REQUEST_REUSED", "This request ID belongs to another upload.");
                }
                return library.detail(existing.get());
            }
            if (!busy.compareAndSet(false, true)) throw busy();
            UUID item = UUID.randomUUID();
            try {
                products.receive(input, size, name, upload -> library.pending(item, upload, request, name));
                return schedule(item);
            } catch (IOException | RuntimeException failure) {
                busy.set(false);
                if (failure instanceof ProductArtifacts.TransferInterrupted) {
                    throw new WorkspaceException("TRANSFER_INTERRUPTED", "Transfer interrupted. Select the file again.");
                }
                if (failure instanceof IOException) {
                    throw new WorkspaceException("STORAGE_UNAVAILABLE", "Check private disk space and permissions, then retry.");
                }
                throw failure;
            }
        } finally {
            transfer.release();
        }
    }

    public Detail retry(UUID item) {
        if (!busy.compareAndSet(false, true)) throw busy();
        try {
            if (!library.retry(item)) {
                throw new WorkspaceException("NOT_RETRYABLE", "Only failed package inspections can be retried.");
            }
            return schedule(item);
        } catch (RuntimeException failure) {
            busy.set(false);
            throw failure;
        }
    }

    private WorkspaceException busy() {
        return new WorkspaceException("INSPECTION_BUSY", "Another package is in progress. Wait for it to finish.");
    }

    private Detail schedule(UUID item) {
        try {
            var pending = library.detail(item);
            worker.execute(() -> inspect(pending.item()));
            return pending;
        } catch (RuntimeException failure) {
            library.failed(item, State.ERROR, "INSPECTION_INTERRUPTED");
            throw failure;
        }
    }

    private void inspect(LibraryService.Item item) {
        try {
            products.inspect(item.uploadId(), item.displayName(), metadata -> library.ready(item.itemId(), metadata));
        } catch (UnsupportedProduct invalid) {
            library.failed(item.itemId(), State.UNSUPPORTED, invalid.getMessage());
        } catch (ProductArtifacts.ToolsUnavailable unavailable) {
            library.failed(item.itemId(), State.ERROR, "GDAL_UNAVAILABLE");
        } catch (IOException | RuntimeException failed) {
            library.failed(item.itemId(), State.ERROR, worker.isShutdown() ? "INSPECTION_INTERRUPTED" : "INSPECTION_FAILED");
        } finally {
            busy.set(false);
        }
    }

    @PreDestroy
    void close() {
        worker.shutdownNow();
        try {
            worker.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
