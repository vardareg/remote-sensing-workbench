package tr.edu.iyte.gradplatform.workspace;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.ProductMetadata;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.workspace.LibraryService.*;

@Repository
class LibraryRepository {
    private static final String SUMMARY = """
            SELECT l.item_id, l.upload_id, l.display_name, l.created_at, a.size_bytes,
                   l.inspection_state, l.error_code, a.logical_type, l.acquired_at, l.product->>'productId' AS product_identifier
            """;
    private static final String SOURCE = " FROM library_item l JOIN artifact a ON a.artifact_id = l.upload_id ";
    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    LibraryRepository(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    private Item item(ResultSet rs, int row) throws SQLException {
        var acquired = rs.getTimestamp("acquired_at");
        return new Item(rs.getObject("item_id", UUID.class), rs.getObject("upload_id", UUID.class),
                rs.getString("display_name"), rs.getTimestamp("created_at").toInstant(), rs.getLong("size_bytes"),
                State.valueOf(rs.getString("inspection_state")), rs.getString("error_code"),
                rs.getString("logical_type"), acquired == null ? null : acquired.toInstant(),
                rs.getString("product_identifier"));
    }

    Page<Item> list(String q, String band, Instant from, Instant to, Page.Cursor cursor, int limit) {
        var rows = jdbc.query(SUMMARY + SOURCE + """
                WHERE strpos(lower(l.display_name), lower(?)) > 0
                  AND (? = '' OR EXISTS (SELECT FROM jsonb_array_elements_text(l.raster->'bandNames') b
                                          WHERE lower(b) = lower(?))
                       OR EXISTS (SELECT FROM jsonb_array_elements(l.product->'grids') grid,
                                   jsonb_array_elements(grid->'bands') b WHERE lower(b->>'code') = lower(?)))
                  AND l.created_at >= coalesce(?::timestamptz, '-infinity')
                  AND l.created_at < coalesce(?::timestamptz, 'infinity')
                  AND (l.created_at,l.item_id) < (coalesce(?::timestamptz,'infinity'),?::uuid)
                ORDER BY l.created_at DESC, l.item_id DESC LIMIT ?
                """, this::item, q, band, band, band, timestamp(from), timestamp(to), cursor.timestamp(),
                cursor.id(), limit + 1);
        return Page.of(rows, limit, Item::createdAt, Item::itemId);
    }

    private static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    Optional<UUID> find(UUID upload) {
        return jdbc.queryForList("SELECT item_id FROM library_item WHERE upload_id = ?", UUID.class, upload)
                .stream().findFirst();
    }

    boolean register(UUID upload, State state, String error, RasterMetadata raster) {
        UUID candidate = UUID.randomUUID();
        return jdbc.queryForList("""
                INSERT INTO library_item(item_id, upload_id, display_name, inspection_state, error_code, raster)
                SELECT ?, artifact_id, coalesce(nullif(btrim(metadata->>'originalFilename'),''),'Untitled image'),
                       ?, ?, ?::jsonb FROM artifact WHERE artifact_id = ? AND logical_type = 'UPLOADED_GEOTIFF'
                ON CONFLICT (upload_id) DO UPDATE SET inspection_state = excluded.inspection_state,
                    error_code = excluded.error_code, raster = excluded.raster
                WHERE library_item.inspection_state = 'ERROR' RETURNING item_id
                """, UUID.class, candidate, state.name(), error,
                raster == null ? null : json.writeValueAsString(raster), upload).contains(candidate);
    }

    Optional<UUID> byRequest(UUID request) {
        return jdbc.queryForList("SELECT item_id FROM library_item WHERE product_request_id=?", UUID.class, request)
                .stream().findFirst();
    }

    void pending(UUID item, UUID upload, UUID request, String name) {
        jdbc.update("""
                INSERT INTO library_item(item_id, upload_id, product_request_id, display_name, inspection_state)
                VALUES (?,?,?,?,'PENDING')
                """, item, upload, request, name);
    }

    void interruptPending() {
        jdbc.update("""
                UPDATE library_item SET inspection_state='ERROR', error_code='INSPECTION_INTERRUPTED'
                WHERE inspection_state='PENDING' AND product_request_id IS NOT NULL
                """);
    }

    boolean retry(UUID id) {
        return jdbc.update("""
                UPDATE library_item SET inspection_state='PENDING', error_code=NULL
                WHERE item_id=? AND product_request_id IS NOT NULL AND inspection_state='ERROR'
                """, id) == 1;
    }

    void failed(UUID id, State state, String code) {
        jdbc.update("""
                UPDATE library_item SET inspection_state=?, error_code=? WHERE item_id=? AND inspection_state='PENDING'
                """, state.name(), code, id);
    }

    void ready(UUID id, ProductMetadata product) {
        var grid = product.grids().getFirst();
        int west = grid.transform().getFirst(), north = grid.transform().get(3);
        // Sample the projected tile boundary before transforming it. The envelope alone loses the UTM grid.
        int count = jdbc.update("""
                UPDATE library_item SET inspection_state='READY', product=?::jsonb, acquired_at=?,
                    coverage=ST_Transform(ST_Segmentize(ST_MakeEnvelope(?,?,?,?,?),1000),4326)
                WHERE item_id=? AND inspection_state='PENDING'
                """, json.writeValueAsString(product), timestamp(product.acquiredAt()), west,
                north - grid.height() * grid.metres(), west + grid.width() * grid.metres(), north, grid.epsg(), id);
        if (count != 1) throw new IllegalStateException("Inspection no longer pending");
    }

    Detail detail(UUID id) {
        return jdbc.query(SUMMARY + """
                , l.raster, l.product, a.digest, ST_XMin(l.coverage) west, ST_YMin(l.coverage) south,
                ST_XMax(l.coverage) east, ST_YMax(l.coverage) north,
                (SELECT count(DISTINCT project_id) FROM draft_input WHERE artifact_id = l.upload_id) AS uses,
                (SELECT other.item_id FROM library_item other JOIN artifact f ON f.artifact_id = other.upload_id
                 WHERE f.logical_type = a.logical_type AND f.digest_algorithm = a.digest_algorithm AND f.digest = a.digest
                   AND other.inspection_state = 'READY' AND (other.created_at,other.item_id) < (l.created_at,l.item_id)
                 ORDER BY other.created_at, other.item_id LIMIT 1) AS duplicate
                """ + SOURCE + "WHERE l.item_id = ?", (rs, row) -> {
            var raster = rs.getString("raster");
            var product = rs.getString("product");
            var item = item(rs, row);
            var bounds = product == null ? null : new Coverage(rs.getDouble("west"), rs.getDouble("south"),
                    rs.getDouble("east"), rs.getDouble("north"));
            return new Detail(item, raster == null ? null : json.readValue(raster, RasterMetadata.class),
                    List.of(), Map.of(), rs.getLong("uses"), rs.getObject("duplicate", UUID.class), List.of(), Map.of(),
                    product == null ? null : json.readValue(product, ProductMetadata.class), bounds,
                    item.product() ? rs.getString("digest") : null);
        }, id).stream().findFirst().orElseThrow(WorkspaceException::missing);
    }
}
