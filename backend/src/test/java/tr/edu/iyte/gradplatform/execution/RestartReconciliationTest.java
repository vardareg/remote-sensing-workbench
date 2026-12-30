package tr.edu.iyte.gradplatform.execution;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.GradPlatformApplication;
import tr.edu.iyte.gradplatform.artifact.ArtifactService;
import tr.edu.iyte.gradplatform.workflow.PipelineDefinition;
import tr.edu.iyte.gradplatform.workflow.PipelineRevisionService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@SpringBootTest
class RestartReconciliationTest {
    @Autowired JdbcTemplate database;
    @TempDir Path root;

    private final String schema = "restart_" + UUID.randomUUID().toString().replace("-", "");
    private final List<String> plan = List.of("ingest", "prepare");

    @Test
    void closesAbandonedWorkBeforeReadinessAndPreservesHistoryAcrossTwoRestarts() throws Exception {
        // Each application uses its own pool and the same disposable schema and artifact store.
        database.execute("CREATE SCHEMA " + schema);
        try {
            Seed seed;
            try (var app = start()) {
                seed = seed(app);
            }
            var beforeRestart = database.queryForObject("SELECT now()", java.sql.Timestamp.class).toInstant();
            List<JobDetails> recovered;
            try (var first = start()) {
                recovered = seed.ids().stream().map(id -> poll(first, id)).toList();
                assertInterrupted(recovered.get(0), beforeRestart, "SKIPPED", "SKIPPED");
                assertThat(recovered.get(0).startedAt()).isNull();
                assertThat(recovered.get(0).failure().stageId()).isNull();

                var active = recovered.get(1);
                assertInterrupted(active, beforeRestart, "FAILED", "SKIPPED");
                var failed = active.stages().getFirst();
                assertThat(failed.progress()).isEqualTo(43);
                assertThat(failed.failure()).isEqualTo(active.failure());
                assertThat(failed.failure().pluginId()).isEqualTo(failed.pluginId());
                assertThat(failed.failure().pluginVersion()).isEqualTo(failed.pluginVersion());
                assertThat(active.stages().getLast().causalStageId()).isEqualTo("ingest");

                var between = recovered.get(2);
                assertInterrupted(between, beforeRestart, "SUCCEEDED", "SKIPPED");
                assertThat(between.failure().stageId()).isNull();
                assertThat(between.stages().getFirst()).isEqualTo(seed.committed());
                assertThat(between.progress()).isEqualTo(50);
                var source = seed.committed().outputs().get("sourceRaster");
                first.getBean(ArtifactService.class).resolve(new ArtifactId(source.artifactId()), DataType.SOURCE_RASTER);
                assertThat(recovered.get(3)).isEqualTo(seed.success());
                assertThat(recovered.get(4)).isEqualTo(seed.failure());
            }
            try (var second = start()) {
                assertThat(seed.ids().stream().map(id -> poll(second, id)).toList()).isEqualTo(recovered);
                assertThat(second.getBean(JdbcTemplate.class).queryForObject(
                        "SELECT count(*) FROM execution_job", Integer.class)).isEqualTo(seed.ids().size());
                var fresh = second.getBean(JobSubmissionService.class)
                        .submit("raster", 1, Map.of("image", seed.upload()), Optional.empty());
                assertThat(seed.ids()).doesNotContain(fresh);
                assertThat(recovered).extracting(JobDetails::snapshotId).doesNotContain(poll(second, fresh).snapshotId());
                await().atMost(Duration.ofSeconds(10)).until(() -> poll(second, fresh).state().equals("SUCCEEDED"));
                assertThat(seed.ids().stream().map(id -> poll(second, id)).toList()).isEqualTo(recovered);
            }
        } finally {
            database.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    @Test
    void refusesStartupAndRollsBackAllTransitionsWhenDiagnosticsCannotBeSaved() throws Exception {
        database.execute("CREATE SCHEMA " + schema);
        try {
            Seed seed;
            try (var app = start()) {
                seed = seed(app);
                app.getBean(JdbcTemplate.class).execute("""
                        ALTER TABLE execution_failure ADD CONSTRAINT reject_interruption
                        CHECK (code <> 'PROCESS_INTERRUPTED')
                        """);
            }
            assertThatThrownBy(this::start).hasStackTraceContaining("reject_interruption");
            assertThat(database.queryForList("SELECT state FROM " + schema + ".execution_job", String.class))
                    .containsExactlyInAnyOrder("QUEUED", "RUNNING", "RUNNING", "SUCCEEDED", "FAILED");
            assertThat(database.queryForList("SELECT state FROM " + schema
                    + ".stage_execution WHERE job_id = ? ORDER BY plan_position", String.class, seed.ids().get(1)))
                    .containsExactly("RUNNING", "PENDING");
        } finally {
            database.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private ConfigurableApplicationContext start() {
        ApplicationListener<ApplicationStartedEvent> beforeReady = event -> {
            var jdbc = event.getApplicationContext().getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForObject("SELECT current_schema()", String.class)).isEqualTo(schema);
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM execution_job WHERE state IN ('QUEUED', 'RUNNING')", Integer.class)).isZero();
        };
        return new SpringApplicationBuilder(GradPlatformApplication.class)
                .web(WebApplicationType.NONE).listeners(beforeReady)
                .run("--spring.flyway.default-schema=" + schema,
                        "--spring.datasource.hikari.connection-init-sql=SET search_path TO " + schema + ", public",
                        "--iyte.artifacts.root=" + root);
    }

    private record Seed(List<UUID> ids, ArtifactId upload, JobDetails.Stage committed,
                        JobDetails success, JobDetails failure) {}

    private Seed seed(ConfigurableApplicationContext app) throws Exception {
        var state = app.getBean(ExecutionState.class);
        var artifacts = app.getBean(ArtifactService.class);
        ArtifactId upload;
        try (var graph = getClass().getResourceAsStream("/fixtures/linear-pipeline.json");
             var image = getClass().getResourceAsStream("/fixtures/green-red-nir.tif")) {
            var definition = app.getBean(JsonMapper.class).readValue(graph, PipelineDefinition.class);
            app.getBean(PipelineRevisionService.class).create(definition);
            upload = artifacts.publish(DataType.UPLOADED_GEOTIFF, "image/tiff", Map.of(), null,
                    image::transferTo).artifactId();
        }
        var binding = app.getBean(SubmissionBinder.class).bind("raster", 1, Map.of("image", upload), Optional.empty());
        var queued = state.create(binding, plan);
        var active = state.create(binding, plan);
        state.claim(new ExecutionState.Claim(active));
        state.startStage(active, "ingest", List.of(), Map.of());
        state.reportProgress(active, "ingest", 43);

        var between = state.create(binding, plan);
        state.claim(new ExecutionState.Claim(between));
        state.startStage(between, "ingest", List.of(), Map.of());
        var outputs = app.getBean(StageInvoker.class).invoke(between, binding.definition().stages().getFirst(), binding,
                Map.of("upload", binding.inputs().get("image")), Set.of(), ignored -> {});
        state.completeStage(between, "ingest", outputs, Map.of());

        var success = state.create(binding, plan);
        app.getBean(JobRunner.class).run(success);
        assertThat(poll(app, success).state()).isEqualTo("SUCCEEDED");
        var failure = state.create(binding, plan);
        state.failAdmission(failure);
        return new Seed(List.of(queued, active, between, success, failure), upload,
                poll(app, between).stages().getFirst(), poll(app, success), poll(app, failure));
    }

    private JobDetails poll(ConfigurableApplicationContext app, UUID id) {
        return app.getBean(JobPollingRepository.class).find(id).orElseThrow();
    }

    private void assertInterrupted(JobDetails job, Instant earliest, String... states) {
        assertThat(job.state()).isEqualTo("FAILED");
        assertThat(job.failure().code()).isEqualTo("PROCESS_INTERRUPTED");
        assertThat(job.finishedAt()).isAfterOrEqualTo(earliest).isEqualTo(job.updatedAt())
                .isEqualTo(job.failure().occurredAt());
        assertThat(job.results()).isEmpty();
        assertThat(job.stages()).extracting(JobDetails.Stage::state).containsExactly(states);
        for (var stage : job.stages()) {
            if (!stage.state().equals("SUCCEEDED")) {
                assertThat(stage.finishedAt()).isEqualTo(job.finishedAt()).isEqualTo(stage.updatedAt());
            }
            if (stage.state().equals("SKIPPED")) {
                assertThat(stage.skipReason()).isEqualTo("PROCESS_INTERRUPTED");
                assertThat(stage.startedAt()).isNull();
                assertThat(stage.progress()).isZero();
            }
        }
    }
}
