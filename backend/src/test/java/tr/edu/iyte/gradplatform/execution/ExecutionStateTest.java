package tr.edu.iyte.gradplatform.execution;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.transaction.AfterTransaction;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.ingestion.GenericGeoTIFFIngestor;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;
import tr.edu.iyte.gradplatform.workflow.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue.RASTER_PREPARE;

@SpringBootTest
@Transactional
class ExecutionStateTest {
    private static final List<String> PLAN = List.of("ingest", "prepare");
    @TempDir static Path root;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", root::toString);
    }

    @Autowired ExecutionState state;
    @Autowired SubmissionBinder binder;
    @Autowired PipelineRevisionService revisions;
    @Autowired ArtifactService artifacts;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;

    private final String id = "snapshot-" + UUID.randomUUID();
    private DataReference upload;
    private DataReference preparedRaster;
    private SubmissionBinder.Binding binding;

    @BeforeEach
    void bind() throws IOException {
        try (var graph = getClass().getResourceAsStream("/fixtures/linear-pipeline.json");
             var image = getClass().getResourceAsStream("/fixtures/green-red-nir.tif")) {
            var base = json.readValue(graph, PipelineDefinition.class);
            revisions.create(new PipelineDefinition(id, 1, base.name(), Map.of("scale", 1.0),
                    base.stages().reversed(), base.edges(), base.inputs(), base.results()));
            upload = artifacts.publish(DataType.UPLOADED_GEOTIFF, "image/tiff", Map.of(), null, image::transferTo);
        }
        binding = binder.bind(id, 1, Map.of("image", upload.artifactId()), Optional.empty());
    }

    @AfterTransaction
    void removePublishedInput() {
        // Artifact publication commits independently of the test transaction.
        if (preparedRaster != null) {
            jdbc.update("DELETE FROM artifact WHERE preview_of = ?", preparedRaster.artifactId().value());
            jdbc.update("DELETE FROM artifact WHERE artifact_id = ?", preparedRaster.artifactId().value());
        }
        if (upload != null) {
            jdbc.update("DELETE FROM artifact WHERE artifact_id = ?", upload.artifactId().value());
        }
    }

    @Test
    void reloadsOriginalGraphAndProviderAfterEditingAndChangingDefaults() throws IOException {
        var job = state.create(binding, PLAN);
        var first = state.snapshot(job).orElseThrow();
        assertThat(first.binding()).isEqualTo(binding);
        assertThat(jdbc.queryForList("SELECT upload_id FROM snapshot_upload WHERE snapshot_id=?", UUID.class, first.id()))
                .containsExactly(upload.artifactId().value());
        assertThat(first.binding().engine().orElseThrow().configuration()).containsEntry("delayMs", 0);
        var graph = binding.definition();
        revisions.append(id, new PipelineDefinition(id, 1, "Changed", Map.of("scale", 2.0),
                graph.stages(), graph.edges(), graph.inputs(), graph.results()));

        var updated = changedDefault(new GenericGeoTIFFIngestor()).bind(id, 2, Map.of("image", upload.artifactId()), Optional.empty());
        var next = state.snapshot(state.create(updated, PLAN)).orElseThrow();
        assertThat(next.id()).isNotEqualTo(first.id());
        assertThat(next.binding()).isEqualTo(updated);
        assertThat(next.binding().engine().orElseThrow().provider().value()).isEqualTo("alternative");
        assertThat(next.binding().definition().revision()).isEqualTo(2);
        jdbc.execute("SET LOCAL TIME ZONE 'America/New_York'");
        assertThat(state.snapshot(job)).contains(first);
        assertThat(state.snapshot(UUID.randomUUID())).isEmpty();
    }

    private SubmissionBinder changedDefault(DataIngestor ingestor) {
        var catalogue = new CapabilityCatalogue();
        var contract = catalogue.require(RASTER_PREPARE);
        var alternative = mock(ProcessingEngine.class, CALLS_REAL_METHODS);
        when(alternative.descriptor()).thenReturn(new PluginDescriptor(new PluginId("alternative"),
                new PluginVersion("2.0.0"), "Alternative", "Test engine", contract.category(), contract.ports(),
                Set.of(RASTER_PREPARE), contract.parameterSchema()));
        var registry = new PluginRegistry(List.of(ingestor, alternative), catalogue);
        var defaults = new DefaultPreparationProvider(registry, catalogue, "alternative");
        return new SubmissionBinder(revisions, new WorkflowValidator(registry, catalogue, new TypeCompatibilityService()),
                registry, new ProcessingEngineResolver(registry, defaults), artifacts, List.of());
    }

    @Test
    void persistsPlanOrderAndInitialStateSeparatelyForEachJob() {
        var job = state.create(binding, PLAN);
        var repeat = state.create(binding, PLAN);
        assertThat(repeat).isNotEqualTo(job);
        var snapshot = state.snapshot(job).orElseThrow();
        assertThat(state.snapshot(repeat).orElseThrow().id()).isNotEqualTo(snapshot.id());
        assertThat(jdbc.queryForObject("""
                SELECT submitted_at FROM execution_job WHERE job_id = ? AND state = 'QUEUED'
                AND started_at IS NULL AND finished_at IS NULL AND updated_at = submitted_at
                """, java.sql.Timestamp.class, job).toInstant()).isEqualTo(snapshot.createdAt());
        assertThat(jdbc.queryForList("""
                SELECT stage_id FROM stage_execution WHERE job_id = ? AND state = 'PENDING'
                AND progress = 0 AND started_at IS NULL AND finished_at IS NULL ORDER BY plan_position
                """, String.class, job)).containsExactlyElementsOf(PLAN);
    }

    @Test
    void preservesExplicitSelectionAndEffectiveParameters() throws IOException {
        var prepared = binder.bind(id, 1, Map.of("image", upload.artifactId()),
                Optional.of(new PluginId("mock-engine")));
        var loaded = state.snapshot(state.create(prepared, PLAN)).orElseThrow().binding();
        assertThat(loaded).isEqualTo(prepared);
        assertThatThrownBy(loaded.engine().orElseThrow().configuration()::clear)
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void storesEffectiveStageDefaultsWithoutAnEngine() throws IOException {
        var graph = binding.definition();
        var result = new PipelineResult("source", DataType.SOURCE_RASTER, new PortReference("ingest", "sourceRaster"));
        revisions.append(id, new PipelineDefinition(id, 1, "Ingestion", Map.of(), List.of(graph.stages().getLast()),
                List.of(), graph.inputs(), List.of(result)));
        var original = new GenericGeoTIFFIngestor().descriptor();
        var band = new ParameterDefinition(ParameterType.INTEGER, false, 2, Set.of(), null, null);
        var plugin = mock(DataIngestor.class, CALLS_REAL_METHODS);
        when(plugin.descriptor()).thenReturn(new PluginDescriptor(original.id(), new PluginVersion("2.0.0"),
                original.displayName(), original.description(), original.category(), original.ports(),
                original.capabilities(), new ParameterSchema(Map.of("band", band))));
        var updated = changedDefault(plugin).bind(id, 2, Map.of("image", upload.artifactId()), Optional.empty());
        var loaded = state.snapshot(state.create(updated, List.of("ingest"))).orElseThrow().binding();
        assertThat(loaded.engine()).isEmpty();
        assertThat(loaded.definition().stages().getFirst().parameters()).isEmpty();
        assertThat(loaded.stages().get("ingest").parameters()).containsExactly(entry("band", 2));
    }

    @Test
    void namedResultReferencesThePublishedStageOutput() throws IOException {
        var job = state.create(binding, PLAN);
        var metadata = new RasterMetadata(4, 3, List.of("green", "red", "NIR"), 65535.0,
                4326, 26.60, 38.29, 26.64, 38.35);
        try (var image = artifacts.open(upload, DataType.UPLOADED_GEOTIFF)) {
            preparedRaster = artifacts.publish(DataType.PREPARED_RASTER, "image/tiff", Map.of(),
                    metadata, image::transferTo);
        }
        jdbc.update("""
                INSERT INTO stage_output(job_id, stage_id, port_name, artifact_id)
                VALUES (?, 'prepare', 'preparedRaster', ?)
                """, job, preparedRaster.artifactId().value());
        jdbc.update("""
                INSERT INTO job_result(job_id, result_name, stage_id, port_name)
                VALUES (?, 'prepared', 'prepare', 'preparedRaster')
                """, job);
        var result = jdbc.queryForObject("""
                SELECT artifact_id FROM job_result JOIN stage_output USING (job_id, stage_id, port_name)
                WHERE job_id = ? AND result_name = 'prepared'
                """, UUID.class, job);
        assertThat(artifacts.resolve(new ArtifactId(result), DataType.PREPARED_RASTER)).isEqualTo(preparedRaster);
    }

    @Test
    void storesFailureAndCausalSkipWithinTheJob() {
        var job = state.create(binding, PLAN);
        jdbc.update("""
                UPDATE execution_job SET state = 'FAILED', started_at = now(), finished_at = now()
                WHERE job_id = ?
                """, job);
        jdbc.update("""
                UPDATE stage_execution SET state = 'FAILED', started_at = now(), finished_at = now(), progress = 42
                WHERE job_id = ? AND stage_id = 'ingest'
                """, job);
        jdbc.update("""
                UPDATE stage_execution SET state = 'SKIPPED', finished_at = now(),
                    skip_reason = 'FAIL_FAST_AFTER_STAGE_FAILURE', causal_stage_id = 'ingest'
                WHERE job_id = ? AND stage_id = 'prepare'
                """, job);
        jdbc.update("""
                INSERT INTO execution_failure(job_id, stage_id, code, message, plugin_id, plugin_version)
                VALUES (?, 'ingest', 'PLUGIN_EXECUTION_FAILED', 'Invalid raster', 'generic-geotiff-ingestor', '1.0.0')
                """, job);
        assertThat(jdbc.queryForObject("""
                SELECT failed.progress FROM execution_failure f
                JOIN stage_execution failed USING (job_id, stage_id)
                JOIN stage_execution skipped ON skipped.job_id = f.job_id AND skipped.causal_stage_id = f.stage_id
                WHERE f.job_id = ? AND skipped.progress = 0 AND f.occurred_at IS NOT NULL
                """, Integer.class, job)).isEqualTo(42);
    }

    @Test
    void rejectsInvalidPlansBeforeInsert() {
        assertThatThrownBy(() -> state.create(binding, PLAN.reversed()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> state.create(binding, List.of("prepare")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> state.create(binding, List.of("prepare", "prepare")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM execution_snapshot WHERE pipeline_id = ?",
                Integer.class, id)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE execution_snapshot SET binding = binding WHERE snapshot_id = (SELECT snapshot_id FROM execution_job WHERE job_id = ?)",
            "INSERT INTO stage_execution(job_id, stage_id, plan_position) VALUES (?, 'prepare', 2)",
            "INSERT INTO stage_execution(job_id, stage_id, plan_position) VALUES (?, 'another', 0)",
            "UPDATE stage_execution SET progress = 100 WHERE job_id = ?",
            "UPDATE execution_job SET state = 'SUCCEEDED' WHERE job_id = ?",
            "INSERT INTO job_result(job_id, result_name, stage_id, port_name) VALUES (?, 'prepared', 'prepare', 'missing')"
    })
    void enforcesStorageConstraints(String sql) {
        var job = state.create(binding, PLAN);
        assertThatThrownBy(() -> jdbc.update(sql, job)).isInstanceOf(DataIntegrityViolationException.class);
    }
}
