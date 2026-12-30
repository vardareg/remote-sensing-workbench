package tr.edu.iyte.gradplatform.workspace;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.ProductMetadata;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.catalogue.EditorCatalogue;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.ingestion.GeoTiffInspection;
import tr.edu.iyte.gradplatform.plugin.ingestion.InvalidGeoTiffException;

import static tr.edu.iyte.gradplatform.model.DataType.UPLOADED_GEOTIFF;

@Service
public class LibraryService {
    public enum State { PENDING, READY, UNSUPPORTED, ERROR }
    public record Item(UUID itemId, UUID uploadId, String displayName, Instant createdAt,
                       long sizeBytes, State inspectionState, String errorCode, String kind, Instant acquiredAt,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                       String productId) {
        boolean product() { return "UPLOADED_PRODUCT".equals(kind); }
    }
    public record Coverage(double west, double south, double east, double north) {}
    public record Detail(Item item, RasterMetadata raster, List<String> analyses, Map<String, String> reasons,
                         long projectCount, UUID duplicateItemId, List<String> supportedOperations,
                         Map<String, String> operationReasons, ProductMetadata product, Coverage coverage,
                         String archiveSha256) {}

    private final EditorCatalogue catalogue;

    private Detail eligible(Detail detail) {
        if (detail.raster() == null && detail.product() == null) return detail;
        var snapshot = catalogue.snapshot();
        var reasons = new java.util.LinkedHashMap<String, String>();
        var supported = new java.util.ArrayList<String>();
        var outputs = new java.util.HashSet<DataType>();
        outputs.add(DataType.PREPARED_RASTER);
        int count;
        do {
            count = supported.size();
            for (var plugin : snapshot.plugins()) {
                for (var op : plugin.operations()) {
                    String key = plugin.id() + "/" + op.operationId();
                    if (supported.contains(key)) continue;
                    String reason = null;
                    if (detail.product() == null && plugin.ports().stream().anyMatch(port ->
                            port.direction() == PortDirection.OUTPUT && port.name().equals(op.outputPort())
                                    && port.type() == DataType.THRESHOLD_REPORT)) {
                        reason = "Area estimates require a native metric grid. This image uses degrees.";
                    } else if (detail.product() != null) {
                        reason = SatelliteBands.unavailable(detail.product(), op.requiredBands());
                    } else {
                        var bands = detail.raster().bandNames();
                        for (String band : op.requiredBands()) {
                            long matches = bands.stream().filter(band::equalsIgnoreCase).count();
                            if (matches != 1) {
                                reason = (matches == 0 ? "Missing band: " : "Ambiguous band: ") + band;
                                break;
                            }
                        }
                    }
                    var input = plugin.ports().stream().filter(p -> p.direction() == PortDirection.INPUT
                            && p.name().equals(op.inputPort())).findFirst().orElseThrow();
                    if (reason == null && snapshot.compatibility().stream().noneMatch(c -> c.compatible()
                            && c.target() == input.type() && outputs.contains(c.source()))) {
                        reason = "No compatible input layer.";
                    }
                    if (reason != null) {
                        reasons.put(key, reason);
                        continue;
                    }
                    supported.add(key);
                    reasons.remove(key);
                    if (op.basic()) plugin.ports().stream().filter(p -> p.direction() == PortDirection.OUTPUT
                            && p.name().equals(op.outputPort())).forEach(p -> outputs.add(p.type()));
                }
            }
        } while (supported.size() > count);
        var legacy = List.of("NDVI", "NDWI");
        var oldReasons = new java.util.HashMap<String, String>();
        for (var id : legacy) {
            if (!supported.contains("band-math/" + id)) {
                oldReasons.put(id, reasons.getOrDefault("band-math/" + id, "Operation unavailable."));
            }
        }
        return new Detail(detail.item(), detail.raster(), legacy.stream().filter(id -> !oldReasons.containsKey(id)).toList(),
                oldReasons, detail.projectCount(), detail.duplicateItemId(), supported, reasons,
                detail.product(), detail.coverage(), detail.archiveSha256());
    }
    public record Registration(boolean created, Detail detail) {}

    private final LibraryRepository repository;
    private final ArtifactService artifacts;

    private final ProductArtifacts products;

    public LibraryService(LibraryRepository repository, ArtifactService artifacts, EditorCatalogue catalogue,
                          ProductArtifacts products) {
        this.products = products;
        this.catalogue = catalogue;
        this.repository = repository;
        this.artifacts = artifacts;
    }

    public Page<Item> list(String q, String band, Instant from, Instant to, String cursor, int limit) {
        if (from != null && to != null && !from.isBefore(to)) {
            throw new WorkspaceException("INVALID_RANGE", "End time must be after start time.");
        }
        return repository.list(q.strip(), band.strip(), from, to, Page.Cursor.parse(cursor, limit), limit);
    }

    private GeoTiffInspection inspect(UUID upload) throws IOException {
        try (var input = artifacts.open(new ArtifactId(upload), UPLOADED_GEOTIFF)) {
            return GeoTiffInspection.read(input);
        }
    }

    public Registration register(UUID upload) {
        if (upload == null) throw new WorkspaceException("INVALID_UPLOAD", "Choose a file.");
        var existing = repository.find(upload).map(this::detail);
        if (existing.isPresent() && existing.get().item().product()) {
            throw new WorkspaceException("INVALID_UPLOAD", "Use the satellite package inspection route.");
        }
        if (existing.isPresent() && existing.get().item().inspectionState() != State.ERROR) {
            return new Registration(false, existing.get());
        }
        boolean created;
        try {
            created = repository.register(upload, State.READY, null, inspect(upload).raster());
        } catch (InvalidGeoTiffException invalid) {
            created = repository.register(upload, State.UNSUPPORTED, "INVALID_GEOTIFF", null);
        } catch (IOException error) {
            if (error instanceof ArtifactAccessException access) {
                switch (access.reason()) {
                    case NOT_FOUND -> throw WorkspaceException.missing();
                    case TYPE_MISMATCH -> throw new WorkspaceException("INVALID_UPLOAD", "Choose an original upload.");
                    default -> { }
                }
            }
            created = repository.register(upload, State.ERROR, "READ_FAILED", null);
        }
        return new Registration(created, detail(repository.find(upload).orElseThrow(WorkspaceException::missing)));
    }

    public Detail byUpload(UUID upload) {
        return detail(repository.find(upload).orElseThrow(WorkspaceException::missing));
    }

    public Detail detail(UUID id) {
        Detail detail = repository.detail(id);
        if (!detail.item().product() && detail.item().inspectionState() == State.READY) {
            try {
                artifacts.resolve(new ArtifactId(detail.item().uploadId()), UPLOADED_GEOTIFF);
            } catch (IOException error) {
                throw unavailable();
            }
        }
        return eligible(detail);
    }

    public byte[] preview(UUID id) {
        return preview(id, null, null, null, null, "band");
    }

    public record LibraryPreview(byte[] png, String digest, String variant) {}

    public byte[] preview(UUID id, String band, String r, String g, String b, String stretch) {
        return previewWithDigest(id, band, r, g, b, stretch, false).png();
    }

    public LibraryPreview previewWithDigest(UUID id, String band, String r, String g, String b, String stretch,
                                            boolean thumbnail) {
        var detail = repository.detail(id);
        var item = detail.item();
        if (item.inspectionState() == State.ERROR) throw unavailable();
        if (item.product()) {
            if (item.inspectionState() != State.READY || band != null || r != null || g != null || b != null
                    || !"band".equals(stretch)) {
                throw new WorkspaceException("NO_PREVIEW", "Only an inspected product has a fixed preview.");
            }
            try {
                var preview = products.preview(item.uploadId());
                return new LibraryPreview(preview.png(), preview.digest(), "product-v1");
            } catch (IOException failed) {
                throw unavailable();
            }
        }
        if (item.inspectionState() != State.READY || detail.raster() == null) {
            throw new WorkspaceException("NO_PREVIEW", "Preview unavailable. Choose a supported GeoTIFF.");
        }
        if (thumbnail && band == null && r == null && g == null && b == null) {
            var bands = detail.raster().bandNames();
            if (java.util.List.of("Red", "Green", "Blue").stream()
                    .allMatch(channel -> bands.stream().filter(channel::equalsIgnoreCase).count() == 1)) {
                r = "Red";
                g = "Green";
                b = "Blue";
            }
        }
        PreviewParams params;
        try {
            params = PreviewParams.parse(band, r, g, b, stretch);
        } catch (PreviewParams.InvalidPreviewParamException invalid) {
            throw new WorkspaceException(invalid.code(), invalid.getMessage());
        }
        try (var opened = artifacts.openVerified(new ArtifactId(item.uploadId()), UPLOADED_GEOTIFF)) {
            var bytes = new ByteArrayOutputStream();
            RasterPreview.write(opened.stream(), detail.raster(), bytes, params);
            String variant = String.join("|", String.valueOf(params.band()), String.valueOf(params.r()),
                    String.valueOf(params.g()), String.valueOf(params.b()), String.valueOf(params.sharedStretch()));
            return new LibraryPreview(bytes.toByteArray(), opened.reference().digest(), variant);
        } catch (ArtifactAccessException access) {
            throw switch (access.reason()) {
                case NOT_FOUND -> WorkspaceException.missing();
                case TYPE_MISMATCH -> new WorkspaceException("INVALID_UPLOAD", "Choose an original upload.");
                default -> unavailable();
            };
        } catch (IllegalArgumentException invalid) {
            throw new WorkspaceException("INVALID_BAND", invalid.getMessage());
        } catch (IOException error) {
            throw unavailable();
        }
    }

    private WorkspaceException unavailable() {
        return new WorkspaceException("READ_FAILED", "Cannot verify the image. Retry or upload another copy.");
    }
}
