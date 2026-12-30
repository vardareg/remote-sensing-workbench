package tr.edu.iyte.gradplatform.artifact;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class CatalogueFootprintIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;
    @Autowired ArtifactRepository repository;
    private final String schema = "footprint_" + UUID.randomUUID().toString().replace("-", "");

    // Geometry only. No full-scene raster payload is required to test P0 grid extents.
    private record Grid(int west, int north, int width, int height, int step) {
        RasterMetadata raster() {
            return new RasterMetadata(width, height, List.of("NDVI"), -1e10, 32635,
                    west, north - height * step, west + width * step, north);
        }

        Map<String, String> metadata() {
            return Map.of("nativeSrid", "32635", "nativeMetres", String.valueOf(step),
                    "nativeWest", String.valueOf((double) west), "nativeNorth", String.valueOf((double) north));
        }
    }

    private static final List<Grid> GRIDS = List.of(new Grid(399960, 4300020, 10980, 10980, 10),
            new Grid(399960, 4300020, 5490, 5490, 20), new Grid(353985, 4423815, 7751, 7871, 30),
            new Grid(352485, 4423815, 7751, 7871, 30), new Grid(465320, 4244420, 600, 600, 10));

    @Test
    void oldAndNewFootprintsCoverEdgePixelsWithoutReinterpretingOtherRows() {
        jdbc.execute("CREATE SCHEMA " + schema);
        try {
            migrate("12");
            var old = transactions.execute(status -> {
                selectSchema();
                var rows = GRIDS.stream().map(grid -> {
                    var entry = insert(grid.raster(), grid.metadata());
                    var r = grid.raster();
                    jdbc.update("""
                            UPDATE artifact SET footprint=ST_Transform(ST_MakeEnvelope(?,?,?,?,?),4326)
                            WHERE artifact_id=?
                            """, r.west(), r.south(), r.east(), r.north(), r.srid(), entry.reference().artifactId().value());
                    if (grid.width() > 600) assertThat(covered(entry)).isLessThan(4);
                    return entry;
                }).toList();
                var geographic = new RasterMetadata(4, 3, List.of("red"), null, 4326, 26.60, 38.29, 26.64, 38.35);
                insert(geographic, Map.of());
                insert(geographic, Map.of("nativeSrid", "32635"));
                insert(geographic, Map.of("nativeSrid", "32635", "nativeWest", "1e999999",
                        "nativeNorth", "NaN", "nativeMetres", "20"));
                insert(geographic, GRIDS.getFirst().metadata());
                return new Baseline(rows, controls());
            });

            migrate("14");
            transactions.executeWithoutResult(status -> {
                selectSchema();
                assertThat(controls()).hasSize(4).isEqualTo(old.controls());
                for (var entry : old.rows()) {
                    assertPreserved(entry);
                    assertPreserved(insert(entry.raster(), entry.reference().metadata()));
                }
            });
        } finally {
            jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private record Baseline(List<ArtifactRepository.Entry> rows, List<String> controls) {}

    private void migrate(String version) {
        Flyway.configure().dataSource(jdbc.getDataSource()).defaultSchema(schema).target(version).load().migrate();
    }

    private void selectSchema() {
        jdbc.execute("SET LOCAL search_path TO " + schema + ", public");
        assertThat(jdbc.queryForObject("SELECT current_schema()", String.class)).isEqualTo(schema);
    }

    private ArtifactRepository.Entry insert(RasterMetadata grid, Map<String, String> metadata) {
        var id = ArtifactId.generate();
        var ref = new DataReference(id, DataType.DERIVED_RASTER, "image/tiff", 1, "SHA-256", "ac".repeat(32), metadata);
        var entry = new ArtifactRepository.Entry(ref, id.value().toString(), grid);
        repository.insert(entry);
        return entry;
    }

    private List<String> controls() {
        return jdbc.queryForList("SELECT to_jsonb(a)::text FROM artifact a WHERE width=4 ORDER BY artifact_id", String.class);
    }

    private void assertPreserved(ArtifactRepository.Entry entry) {
        assertThat(repository.find(entry.reference().artifactId())).contains(entry);
        assertThat(covered(entry)).isEqualTo(4);
    }

    private int covered(ArtifactRepository.Entry entry) {
        var grid = entry.raster();
        return jdbc.queryForObject("""
                WITH grid AS (SELECT ?::float8 AS west, ?::float8 AS north, ?::float8 AS step),
                probes AS (
                    SELECT footprint, ST_Transform(ST_SetSRID(ST_MakePoint(
                        west + (x + 0.5) * step, north - (y + 0.5) * step), 32635), 4326) AS centre
                    FROM artifact, grid, LATERAL (VALUES
                        (width/2,0), (width/2,height-1), (0,height/2), (width-1,height/2)
                    ) AS edge(x,y)
                    WHERE artifact_id=?
                )
                SELECT count(*) FROM probes WHERE ST_SRID(footprint)=4326
                    AND ST_IsValid(footprint) AND ST_Covers(footprint,centre)
                """, Integer.class, grid.west(), grid.north(), grid.metres(), entry.reference().artifactId().value());
    }
}
