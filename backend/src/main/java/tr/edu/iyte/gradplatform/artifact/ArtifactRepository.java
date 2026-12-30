package tr.edu.iyte.gradplatform.artifact;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.AcquisitionPair;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;

@Repository
class ArtifactRepository {

    record Payload(ArtifactId id, String storageKey, long sizeBytes, String digestAlgorithm, String digest) {}

    record Entry(DataReference reference, String storageKey, RasterMetadata raster) {
        Payload payload() {
            return new Payload(reference.artifactId(), storageKey, reference.sizeBytes(),
                    reference.digestAlgorithm(), reference.digest());
        }
    }

    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    ArtifactRepository(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    void insert(Entry entry) {
        DataReference ref = entry.reference();
        RasterMetadata raster = entry.raster();
        jdbc.update("""
                INSERT INTO artifact (artifact_id, logical_type, media_type, size_bytes,
                    digest_algorithm, digest, metadata, storage_key, width, height, band_names, no_data, footprint)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?,
                    ST_Transform(ST_Segmentize(ST_MakeEnvelope(?, ?, ?, ?, ?), 1000), 4326))
                """, ref.artifactId().value(), ref.type().name(), ref.mediaType(), ref.sizeBytes(),
                ref.digestAlgorithm(), ref.digest(), json.writeValueAsString(ref.metadata()), entry.storageKey(),
                raster == null ? null : raster.width(), raster == null ? null : raster.height(),
                raster == null ? null : raster.bandNames().toArray(String[]::new),
                raster == null ? null : raster.noData(),
                raster == null ? null : raster.west(), raster == null ? null : raster.south(),
                raster == null ? null : raster.east(), raster == null ? null : raster.north(),
                raster == null ? 4326 : raster.srid());
    }

    @Transactional
    public void insertWithPreview(Entry entry, Payload preview) {
        insert(entry);
        jdbc.update("""
                INSERT INTO artifact (artifact_id, media_type, size_bytes, digest_algorithm, digest, storage_key, preview_of)
                VALUES (?, 'image/png', ?, ?, ?, ?, ?)
                """, preview.id().value(), preview.sizeBytes(), preview.digestAlgorithm(), preview.digest(),
                preview.storageKey(), entry.reference().artifactId().value());
    }

    Optional<Payload> findPreview(ArtifactId parent) {
        return jdbc.query("""
                SELECT artifact_id, storage_key, size_bytes, digest_algorithm, digest
                FROM artifact WHERE preview_of = ? AND media_type = 'image/png'
                ORDER BY created_at DESC, artifact_id LIMIT 1
                """, (rs, row) -> new Payload(new ArtifactId(rs.getObject("artifact_id", UUID.class)),
                rs.getString("storage_key"), rs.getLong("size_bytes"), rs.getString("digest_algorithm"),
                rs.getString("digest")), parent.value()).stream().findFirst();
    }

    void insertProduct(Payload payload, String name) {
        jdbc.update("""
                INSERT INTO artifact (artifact_id, logical_type, media_type, size_bytes, digest_algorithm,
                                      digest, storage_key, metadata)
                VALUES (?, 'UPLOADED_PRODUCT', ?, ?, ?, ?, ?, ?::jsonb)
                """, payload.id().value(), ProductArtifacts.isTar(name) ? "application/x-tar" : "application/zip",
                payload.sizeBytes(), payload.digestAlgorithm(), payload.digest(),
                payload.storageKey(), json.writeValueAsString(Map.of("originalFilename", name)));
    }

    void insertProductPreview(UUID product, Payload png) {
        jdbc.update("""
                INSERT INTO artifact (artifact_id, media_type, size_bytes, digest_algorithm, digest, storage_key,
                                      product_preview_of)
                VALUES (?, 'image/png', ?, ?, ?, ?, ?)
                """, png.id().value(), png.sizeBytes(), png.digestAlgorithm(), png.digest(), png.storageKey(), product);
    }

    Payload product(UUID id, boolean preview) throws ArtifactAccessException {
        return jdbc.query("""
                SELECT artifact_id, storage_key, size_bytes, digest_algorithm, digest FROM artifact
                WHERE """ + (preview ? " product_preview_of = ?" : " product_id = ?"),
                (rs, row) -> new Payload(new ArtifactId(rs.getObject("artifact_id", UUID.class)),
                        rs.getString("storage_key"), rs.getLong("size_bytes"), rs.getString("digest_algorithm"),
                        rs.getString("digest")), id).stream().findFirst()
                .orElseThrow(() -> new ArtifactAccessException(ArtifactAccessException.Reason.NOT_FOUND));
    }

    // Project collection takes FOR UPDATE on these same rows before computing
    // reachability. After waiting, it will see the committed profile dependency.
    void lockPrepared(ArtifactId id) throws ArtifactAccessException {
        if (jdbc.queryForList("""
                SELECT artifact_id FROM artifact
                WHERE artifact_id=? AND logical_type='PREPARED_RASTER' FOR SHARE
                """, UUID.class, id.value()).isEmpty()) {
            throw new ArtifactAccessException(ArtifactAccessException.Reason.NOT_FOUND);
        }
    }

    Optional<Entry> find(ArtifactId id) {
        return jdbc.query("""
                SELECT artifact_id, logical_type, media_type, size_bytes, digest_algorithm, digest,
                    metadata, storage_key, width, height, band_names, no_data, ST_SRID(footprint) AS srid,
                    l.product::text AS inspection,
                    ST_XMin(footprint) AS west, ST_YMin(footprint) AS south,
                    ST_XMax(footprint) AS east, ST_YMax(footprint) AS north
                FROM artifact LEFT JOIN library_item l ON l.upload_id = artifact.product_id
                    AND l.product_request_id IS NOT NULL AND l.inspection_state = 'READY'
                WHERE artifact_id = ? AND logical_type IS NOT NULL
                  AND (product_id IS NULL OR l.product IS NOT NULL)
                """, (rs, row) -> {
            var metadata = json.readValue(rs.getString("metadata"), new TypeReference<Map<String, String>>() {});
            if (rs.getString("inspection") != null) metadata.put("inspection", rs.getString("inspection"));
            var ref = new DataReference(new ArtifactId(rs.getObject("artifact_id", UUID.class)),
                    DataType.valueOf(rs.getString("logical_type")), rs.getString("media_type"),
                    rs.getLong("size_bytes"), rs.getString("digest_algorithm"), rs.getString("digest"),
                    metadata);
            int width = rs.getInt("width"), height = rs.getInt("height");
            boolean nativeGrid = metadata.containsKey("nativeSrid");
            // P3 and P4 recorded the origin only. All their native rasters were 10 m.
            int step = nativeGrid ? Integer.parseInt(metadata.getOrDefault("nativeMetres", "10")) : 0;
            double west = nativeGrid ? Double.parseDouble(metadata.get("nativeWest")) : rs.getDouble("west");
            double north = nativeGrid ? Double.parseDouble(metadata.get("nativeNorth")) : rs.getDouble("north");
            var raster = rs.getObject("srid") == null ? null : new RasterMetadata(
                    width, height, List.of((String[]) rs.getArray("band_names").getArray()),
                    rs.getObject("no_data", Double.class),
                    nativeGrid ? Integer.parseInt(metadata.get("nativeSrid")) : rs.getInt("srid"),
                    west, nativeGrid ? north - height * (double) step : rs.getDouble("south"),
                    nativeGrid ? west + width * (double) step : rs.getDouble("east"), north, AcquisitionPair.from(metadata));
            return new Entry(ref, rs.getString("storage_key"), raster);
        }, id.value()).stream().findFirst();
    }
}
