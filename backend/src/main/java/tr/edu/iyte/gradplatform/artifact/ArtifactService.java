package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.NoSuchFileException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.ContentWriter;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

import static tr.edu.iyte.gradplatform.artifact.ArtifactAccessException.Reason.*;

@Service
public class ArtifactService {

    private final ArtifactStore store;
    private final ArtifactRepository repository;
    private final long reserveBytes;

    ArtifactService(ArtifactStore store, ArtifactRepository repository) {
        this(store, repository, 0);
    }

    @Autowired
    ArtifactService(ArtifactStore store, ArtifactRepository repository,
                    @Value("${iyte.products.reserve-bytes}") long reserveBytes) {
        this.reserveBytes = reserveBytes;
        this.store = store;
        this.repository = repository;
    }

    // Keep file I/O outside the transaction that commits the catalogue records.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public DataReference publish(DataType type, String mediaType, Map<String, String> metadata,
                                 RasterMetadata raster, ContentWriter writer) throws IOException {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(writer, "writer");
        boolean requiresRaster = switch (type) {
            case SOURCE_RASTER, PREPARED_RASTER, DERIVED_RASTER -> true;
            default -> false;
        };
        if (requiresRaster != (raster != null)) {
            throw new IllegalArgumentException("Raster metadata does not match " + type);
        }
        ArtifactId id = ArtifactId.generate();
        ArtifactRepository.Entry entry;
        ArtifactRepository.Payload preview = null;
        // Validate and render while both files are still private.
        boolean large = raster != null && WindowTiff.large(raster);
        // The source writer already holds the floor in the adapter while its planes are active.
        // Recheck the floor for each later stage, including direct use of earlier intermediates.
        long floor = type == DataType.SOURCE_RASTER ? 0 : reserveBytes;
        long required = large ? Math.addExact(floor, WindowTiff.size(raster) + (2L << 20)) : 0;
        try (var budget = large ? store.rasterWorkspace(required) : null;
             var staged = store.stage(budget, false, writer);
             var png = raster == null ? null : stagePreview(staged, raster, budget)) {
            // Streaming writers finish collecting band and quality counts with the final row.
            var snapshot = snapshotMetadata(type, metadata);
            if (raster != null && raster.srid() != 4326) {
                var nativeGrid = new HashMap<>(snapshot);
                nativeGrid.put("nativeMetres", Integer.toString(raster.metres()));
                nativeGrid.put("nativeSrid", Integer.toString(raster.srid()));
                nativeGrid.put("nativeWest", Double.toString(raster.west()));
                nativeGrid.put("nativeNorth", Double.toString(raster.north()));
                snapshot = Map.copyOf(nativeGrid);
            }
            var ref = new DataReference(id, type, mediaType, staged.sizeBytes(), PayloadDigest.ALGORITHM,
                    staged.sha256(), snapshot);
            entry = new ArtifactRepository.Entry(ref, staged.finish(id), raster);
            if (png != null) {
                var previewId = ArtifactId.generate();
                preview = new ArtifactRepository.Payload(previewId, png.finish(previewId), png.sizeBytes(),
                        PayloadDigest.ALGORITHM, png.sha256());
            }
        }
        if (preview == null) {
            repository.insert(entry);
        } else {
            repository.insertWithPreview(entry, preview);
        }
        return entry.reference();
    }

    ArtifactStore.Staged stageProfile(ContentWriter writer) throws IOException {
        return store.stage(writer);
    }

    // Only the catalogue check, final link and V12 dependency trigger need the source lock.
    @Transactional(rollbackFor = IOException.class)
    DataReference commitProfile(VerifiedRaster prepared, String mediaType, Map<String, String> metadata,
                                ArtifactStore.Staged staged) throws IOException {
        var source = prepared.reference();
        var id = source.artifactId();
        repository.lockPrepared(id);
        var current = lookup(id, DataType.PREPARED_RASTER, source);
        if (!prepared.raster().equals(current.raster())
                || !id.value().toString().equals(metadata.get("preparedRasterId"))) {
            throw new ArtifactAccessException(CONFLICTING_REFERENCE);
        }
        var profile = new DataReference(ArtifactId.generate(), DataType.SPECTRAL_PROFILE, mediaType,
                staged.sizeBytes(), PayloadDigest.ALGORITHM, staged.sha256(), metadata);
        var profileId = profile.artifactId();
        var key = staged.finish(profileId);
        // Closing the staged file removes only its temporary name. An ambiguous commit
        // might still reference the final link, so remove it only on confirmed rollback.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_ROLLED_BACK) return;
                try {
                    store.unlink(profileId, key);
                } catch (IOException failure) {
                    LoggerFactory.getLogger(ArtifactService.class)
                            .warn("Could not remove rolled-back profile {}", profileId.value(), failure);
                }
            }
        });
        repository.insert(new ArtifactRepository.Entry(profile, key, null));
        return profile;
    }

    private ArtifactStore.Staged stagePreview(ArtifactStore.Staged raster, RasterMetadata metadata,
                                              RasterWorkspace budget) throws IOException {
        return store.stage(budget, true, out -> {
            // The staged file is private and was just hashed by store.stage.
            try (var channel = raster.open()) {
                if (WindowTiff.large(metadata)) {
                    if (channel.size() != WindowTiff.size(metadata)) throw new IOException("Incomplete native TIFF");
                    RasterPreview.writeWindow(Channels.newInputStream(channel), metadata, out,
                            PreviewParams.parse(null, null, null, null, null), RasterWindow.full(metadata));
                } else {
                    RasterPreview.write(Channels.newInputStream(channel), metadata, out);
                }
            }
        });
    }

    public record Metadata(DataReference reference, RasterMetadata raster, boolean hasPreview) {
        public boolean numericGeoTiff() {
            return isNumericGeoTiff(reference, raster);
        }
    }

    // The two published index encodings have distinct missing values, including on legacy runs.
    private static boolean isNumericGeoTiff(DataReference ref, RasterMetadata grid) {
        if (ref.type() != DataType.DERIVED_RASTER || !"image/tiff".equals(ref.mediaType())
                || grid == null || grid.bandNames().size() != 1 || grid.noData() == null) return false;
        var band = grid.bandNames().getFirst();
        if (grid.dates() != null && grid.dates().role().equals("difference")) {
            return grid.dates().matches(band) && band.equals(ref.metadata().get("operation"))
                    && "float64".equals(ref.metadata().get("sampleType")) && grid.noData() == -1e10
                    && "joint-difference-v1".equals(ref.metadata().get("precision"));
        }
        if (!Set.of("NDVI", "NDWI", "NDMI", "NBR").contains(band)
                || !band.equals(ref.metadata().get("operation"))) return false;
        return switch (ref.metadata().getOrDefault("sampleType", "")) {
            case "float32" -> grid.noData() == -9999d;
            case "float64" -> grid.noData() == -1e10;
            default -> false;
        };
    }
    public record RenderedPreview(byte[] png, String digest) {}
    public record VerifiedRaster(DataReference reference, RasterMetadata raster, InputStream stream)
            implements AutoCloseable {
        @Override
        public void close() throws IOException {
            stream.close();
        }
    }

    public RasterMetadata rasterMetadataOnly(ArtifactId id, DataType requiredType) throws ArtifactAccessException {
        var entry = repository.find(Objects.requireNonNull(id, "id"))
                .orElseThrow(() -> new ArtifactAccessException(NOT_FOUND));
        if (entry.reference().type() != requiredType || entry.raster() == null) {
            throw new ArtifactAccessException(TYPE_MISMATCH);
        }
        return entry.raster();
    }

    public record VerifiedArtifact(DataReference reference, InputStream stream) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            stream.close();
        }
    }

    public VerifiedArtifact openVerified(ArtifactId id, DataType requiredType) throws IOException {
        var entry = lookup(id, requiredType, null);
        return new VerifiedArtifact(entry.reference(), verifiedStream(entry.payload()));
    }

    public VerifiedRaster openRaster(ArtifactId id, DataType requiredType) throws IOException {
        var entry = lookup(id, requiredType, null);
        return openRaster(entry);
    }

    public Optional<VerifiedRaster> openNumericGeoTiff(ArtifactId id) throws IOException {
        var entry = repository.find(id).filter(e -> isNumericGeoTiff(e.reference(), e.raster()));
        return entry.isPresent() ? Optional.of(openRaster(entry.get())) : Optional.empty();
    }

    private VerifiedRaster openRaster(ArtifactRepository.Entry entry) throws IOException {
        if (entry.raster() == null) {
            throw new ArtifactAccessException(TYPE_MISMATCH);
        }
        return new VerifiedRaster(entry.reference(), entry.raster(), verifiedStream(entry.payload()));
    }

    public Metadata metadata(ArtifactId id) throws IOException {
        var entry = repository.find(id).orElseThrow(() -> new ArtifactAccessException(NOT_FOUND));
        return metadata(entry);
    }

    public Metadata metadata(DataReference claim) throws IOException {
        return metadata(lookup(claim.artifactId(), claim.type(), claim));
    }

    private Metadata metadata(ArtifactRepository.Entry entry) throws IOException {
        var ref = verify(entry);
        return new Metadata(ref, entry.raster(), entry.raster() != null && hasUsablePreview(ref.artifactId()));
    }

    private boolean hasUsablePreview(ArtifactId id) throws IOException {
        var preview = repository.findPreview(id);
        if (preview.isEmpty()) {
            return false;
        }
        try (var ignored = verifiedStream(preview.get())) {
            return true;
        } catch (ArtifactAccessException unavailable) {
            // Keep the canonical metadata accessible. The preview endpoint reports the specific failure.
            return false;
        }
    }

    public QualityMask.Pixel qualityPixel(ArtifactId id, String operation, int column, int row) throws IOException {
        try (var raw = openRaster(id, DataType.SOURCE_RASTER)) {
            return QualityMask.pixel(raw, operation, column, row);
        }
    }

    public byte[] qualityPreview(ArtifactId id, String operation, RasterWindow window) throws IOException {
        try (var raw = openRaster(id, DataType.SOURCE_RASTER)) {
            return QualityMask.preview(raw, operation, window);
        }
    }

    public byte[] preview(ArtifactId id) throws IOException {
        return previewWithDigest(id).png();
    }

    public RenderedPreview previewWithDigest(ArtifactId id) throws IOException {
        var preview = repository.findPreview(id).orElseThrow(() -> new ArtifactAccessException(NOT_FOUND));
        try (var input = verifiedStream(preview)) {
            return new RenderedPreview(input.readAllBytes(), preview.digest());
        }
    }

    public RenderedPreview previewRendered(ArtifactId id, PreviewParams params) throws IOException {
        return previewRendered(id, params, null);
    }

    public RenderedPreview previewRendered(ArtifactId id, PreviewParams params, RasterWindow window) throws IOException {
        var entry = rasterEntry(id);
        if (window != null) window.validate(entry.raster());
        try (var input = verifiedStream(entry.payload())) {
            var out = new java.io.ByteArrayOutputStream();
            if (WindowTiff.large(entry.raster())) {
                RasterPreview.writeWindow(input, entry.raster(), out, params,
                        window == null ? RasterWindow.full(entry.raster()) : window);
            } else {
                RasterPreview.write(input, entry.raster(), out, params);
            }
            return new RenderedPreview(out.toByteArray(), entry.payload().digest());
        }
    }

    public byte[] previewBand(ArtifactId id, String band, boolean sharedStretch) throws IOException {
        return previewRendered(id, PreviewParams.parse(band, null, null, null, sharedStretch ? "shared" : "band")).png();
    }

    public byte[] previewComposite(ArtifactId id, String red, String green, String blue, boolean sharedStretch)
            throws IOException {
        return previewRendered(id, PreviewParams.parse(null, red, green, blue, sharedStretch ? "shared" : "band")).png();
    }

    private ArtifactRepository.Entry rasterEntry(ArtifactId id) throws ArtifactAccessException {
        var entry = repository.find(Objects.requireNonNull(id, "id"))
                .orElseThrow(() -> new ArtifactAccessException(NOT_FOUND));
        if (entry.raster() == null) {
            throw new ArtifactAccessException(TYPE_MISMATCH);
        }
        return entry;
    }

    public DataReference resolve(ArtifactId id, DataType requiredType) throws IOException {
        return verify(lookup(id, requiredType, null));
    }

    public DataReference resolve(DataReference claim, DataType requiredType) throws IOException {
        return verify(lookup(claim.artifactId(), requiredType, claim));
    }

    RasterMetadata rasterMetadata(DataReference claim, DataType requiredType) throws IOException {
        var raster = lookup(claim.artifactId(), requiredType, claim).raster();
        if (raster == null) {
            throw new IllegalArgumentException("Input is not a raster");
        }
        return raster;
    }

    public InputStream open(ArtifactId id, DataType requiredType) throws IOException {
        return verifiedStream(lookup(id, requiredType, null).payload());
    }

    /** The caller owns the stream. Recheck even when the reference was resolved earlier. */
    public InputStream open(DataReference claim, DataType requiredType) throws IOException {
        return verifiedStream(inputPayload(claim, requiredType));
    }

    ArtifactRepository.Payload inputPayload(DataReference claim, DataType requiredType) throws ArtifactAccessException {
        return lookup(claim.artifactId(), requiredType, claim).payload();
    }

    private ArtifactRepository.Entry lookup(ArtifactId id, DataType requiredType, DataReference claim)
            throws ArtifactAccessException {
        var entry = repository.find(Objects.requireNonNull(id, "id"))
                .orElseThrow(() -> new ArtifactAccessException(NOT_FOUND));
        if (entry.reference().type() != requiredType) {
            throw new ArtifactAccessException(TYPE_MISMATCH);
        }
        if (claim != null && !entry.reference().equals(claim)) {
            throw new ArtifactAccessException(CONFLICTING_REFERENCE);
        }
        return entry;
    }

    private DataReference verify(ArtifactRepository.Entry entry) throws IOException {
        try (var ignored = verifiedStream(entry.payload())) {
            return entry.reference();
        }
    }

    InputStream verifiedStream(ArtifactRepository.Payload ref) throws ArtifactAccessException {
        return Channels.newInputStream(verifiedChannel(ref));
    }

    SeekableByteChannel verifiedChannel(ArtifactId id, DataType type) throws IOException {
        return verifiedChannel(lookup(id, type, null).payload());
    }

    private SeekableByteChannel verifiedChannel(ArtifactRepository.Payload ref) throws ArtifactAccessException {
        if (!PayloadDigest.ALGORITHM.equals(ref.digestAlgorithm())) {
            throw new ArtifactAccessException(UNSUPPORTED_DIGEST);
        }
        try {
            var channel = store.open(ref.id(), ref.storageKey());
            try {
                PayloadDigest.verifyBytes(channel, ref.sizeBytes(), ref.digest());
                return channel;
            } catch (IOException | RuntimeException | Error failure) {
                channel.close();
                throw failure;
            }
        } catch (ArtifactAccessException failure) {
            throw failure;
        } catch (NoSuchFileException missing) {
            throw new ArtifactAccessException(MISSING_PAYLOAD);
        } catch (IOException failure) {
            throw new ArtifactAccessException(READ_FAILED);
        }
    }

    private static Map<String, String> snapshotMetadata(DataType type, Map<String, String> metadata) {
        if (type != DataType.UPLOADED_GEOTIFF || !metadata.containsKey("originalFilename")) {
            return Map.copyOf(metadata);
        }
        var snapshot = new HashMap<>(metadata);
        String name = snapshot.remove("originalFilename").replace('\\', '/');
        String basename = name.substring(name.lastIndexOf('/') + 1);
        if (!basename.isBlank() && !basename.equals(".") && !basename.equals("..")) {
            snapshot.put("originalFilename", basename);
        }
        return Map.copyOf(snapshot);
    }
}
