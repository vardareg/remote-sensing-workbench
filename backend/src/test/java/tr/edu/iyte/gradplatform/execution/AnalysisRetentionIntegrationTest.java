package tr.edu.iyte.gradplatform.execution;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.GradPlatformApplication;
import tr.edu.iyte.gradplatform.analysis.InteractiveAnalysisService;
import tr.edu.iyte.gradplatform.artifact.ArtifactService;
import tr.edu.iyte.gradplatform.artifact.ResultService;
import tr.edu.iyte.gradplatform.workflow.PipelineDefinition;
import tr.edu.iyte.gradplatform.workflow.PipelineInput;
import tr.edu.iyte.gradplatform.workflow.PipelineRevisionService;
import tr.edu.iyte.gradplatform.workflow.PortReference;
import tr.edu.iyte.gradplatform.workspace.DraftService;
import tr.edu.iyte.gradplatform.workspace.LibraryService;
import tr.edu.iyte.gradplatform.workspace.ProjectRunService;
import tr.edu.iyte.gradplatform.workspace.ProjectService;
import tr.edu.iyte.gradplatform.workspace.UploadRemoval;
import tr.edu.iyte.gradplatform.workspace.WorkspaceException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static tr.edu.iyte.gradplatform.model.DataType.*;

@SpringBootTest
class AnalysisRetentionIntegrationTest {
    @Autowired JdbcTemplate database;
    @Autowired TransactionTemplate transactions;
    @TempDir Path root;

    private final String source = "retention_" + UUID.randomUUID().toString().replace("-", "");
    private final String upgraded = source + "_upgrade";

    @AfterEach
    void dropTestSchemas() {
        database.execute("DROP SCHEMA IF EXISTS " + upgraded + " CASCADE");
        database.execute("DROP SCHEMA IF EXISTS " + source + " CASCADE");
    }

    @Test
    void oneDraftPinProtectsTheEntireBundleUntilTheLastProjectIsDeleted() throws Exception {
        try (var app = start(source, null)) {
            var seed = seed(app);
            var projects = app.getBean(ProjectService.class);
            var drafts = app.getBean(DraftService.class);
            var peer = project(app, seed.item());
            var draft = drafts.get(peer);
            // A draft is allowed to hold an unfinished edit without being executable.
            drafts.save(peer, new DraftService.Edit(1, 1, draft.document(), Map.of(),
                    List.of(new DraftService.Input(draft.document().inputs().getFirst().target().stageId(),
                            "external", seed.bundle().value())), null, Map.of()));
            var before = objects();
            projects.delete(seed.project());

            assertThat(objects()).containsExactlyElementsOf(before);
            checkContents(app, seed, seed.bundle());
            projects.delete(peer);

            assertThat(objects()).containsExactly(seed.upload().value().toString());
            assertThat(app.getBean(LibraryService.class).detail(seed.item()).item().uploadId())
                    .isEqualTo(seed.upload().value());
            assertThat(app.getBean(JdbcTemplate.class).queryForList("SELECT artifact_id FROM artifact", UUID.class))
                    .containsExactly(seed.upload().value());
        }
    }

    @Test
    void standaloneInputsAndProfilesSurviveUpgradeDeletionAndTwoRestarts() throws Exception {
        Seed seed;
        JobDetails standalone;
        try (var app = start(source, null)) {
            seed = seed(app);
            var graph = graph(app);
            var join = new PipelineDefinition("standalone", 1, "Reuse results", Map.of(),
                    List.of(graph.stages().getLast()), List.of(), List.of(
                    new PipelineInput("ndvi", DERIVED_RASTER, new PortReference("collect", "ndvi")),
                    new PipelineInput("ndwi", DERIVED_RASTER, new PortReference("collect", "ndwi")),
                    new PipelineInput("profile", SPECTRAL_PROFILE, new PortReference("collect", "profile"))),
                    graph.results());
            app.getBean(PipelineRevisionService.class).create(join);
            var job = app.getBean(JobSubmissionService.class).submit(join.id(), 1, seed.children(), Optional.empty());
            standalone = completed(app, job);
            checkPins(app, seed, standalone);
        }

        // Populate V11 with the actual outputs, their history and a pending upload unlink.
        // The current services run only against their own current schema.
        var pending = UUID.randomUUID();
        copyToVersionEleven(pending);
        var queued = root.resolve("objects").resolve(pending.toString());
        var unrelated = root.resolve("objects").resolve(UUID.randomUUID().toString());
        Files.writeString(queued, "pending");
        Files.writeString(unrelated, "not in the queue");
        var bundle = new ArtifactId(standalone.results().get("analysis").artifactId());
        List<String> remaining;
        try (var first = start(upgraded, pending)) {
            var jdbc = first.getBean(JdbcTemplate.class);
            assertThat(queued).doesNotExist();
            assertThat(unrelated).hasContent("not in the queue");
            assertThat(jdbc.queryForList("SELECT artifact_id FROM pending_artifact_unlink", UUID.class)).isEmpty();
            checkPins(first, seed, standalone);
            first.getBean(ProjectService.class).delete(seed.project());
            assertThat(first.getBean(LibraryService.class).detail(seed.item()).item().uploadId())
                    .isEqualTo(seed.upload().value());
            first.getBean(UploadRemoval.class).delete(seed.item());
            checkContents(first, seed, bundle);
            remaining = objects();
            assertThat(remaining).doesNotContain(seed.bundle().value().toString(), seed.upload().value().toString());
        }

        // A second startup must not repeat the previous unlink or sweep unknown objects.
        Files.writeString(queued, "new file without a pending record");
        try (var second = start(upgraded, null)) {
            assertThat(queued).hasContent("new file without a pending record");
            assertThat(unrelated).hasContent("not in the queue");
            assertThat(objects()).containsExactlyInAnyOrderElementsOf(
                    java.util.stream.Stream.concat(remaining.stream(), java.util.stream.Stream.of(pending.toString())).toList());
            checkPins(second, seed, standalone);
            checkContents(second, seed, bundle);
            assertThat(second.getBean(JobPollingRepository.class).find(standalone.jobId())).contains(standalone);
        }
    }

    @Test
    void restartRetriesOnlyTheBlockedObjectOfAPartiallyCleanedGroup() throws Exception {
        var group = UUID.randomUUID();
        var keys = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var blocked = keys.get(1);
        var directory = Files.createDirectories(root.resolve("objects"));
        var target = directory.resolve(blocked.toString());
        try (var initial = start(source, null)) {
            var jdbc = initial.getBean(JdbcTemplate.class);
            for (var key : keys) {
                jdbc.update("INSERT INTO pending_artifact_unlink(artifact_id,item_id,storage_key) VALUES (?,?,?)",
                        key, group, key.toString());
                if (key.equals(blocked)) Files.createFile(Files.createDirectory(target).resolve("block"));
                else Files.writeString(directory.resolve(key.toString()), "pending");
            }
            assertThatThrownBy(() -> initial.getBean(UploadRemoval.class).delete(group))
                    .isInstanceOfSatisfying(WorkspaceException.class,
                            error -> assertThat(error.code).isEqualTo("STORAGE_UNAVAILABLE"));
            assertThat(objects()).containsExactly(blocked.toString());
            assertThat(jdbc.queryForList("SELECT artifact_id FROM pending_artifact_unlink", UUID.class))
                    .containsExactly(blocked);
        }
        Files.delete(target.resolve("block"));
        Files.delete(target);
        for (var key : keys) Files.writeString(directory.resolve(key.toString()), "file");
        try (var restarted = start(source, blocked)) {
            assertThat(objects()).containsExactlyInAnyOrder(keys.getFirst().toString(), keys.getLast().toString());
            assertThat(restarted.getBean(JdbcTemplate.class)
                    .queryForList("SELECT artifact_id FROM pending_artifact_unlink", UUID.class)).isEmpty();
        }
    }

    private ConfigurableApplicationContext start(String schema, UUID pending) {
        database.execute("CREATE SCHEMA IF NOT EXISTS " + schema);
        ApplicationListener<ApplicationStartedEvent> beforeReady = event -> {
            var jdbc = event.getApplicationContext().getBean(JdbcTemplate.class);
            assertThat(jdbc.queryForObject("SELECT current_schema()", String.class)).isEqualTo(schema);
            var rows = jdbc.queryForList("SELECT artifact_id FROM pending_artifact_unlink", UUID.class);
            if (pending == null) assertThat(rows).isEmpty();
            else assertThat(rows).containsExactly(pending);
        };
        return new SpringApplicationBuilder(GradPlatformApplication.class)
                .web(WebApplicationType.NONE).listeners(beforeReady)
                .run("--spring.flyway.default-schema=" + schema,
                        "--spring.datasource.hikari.connection-init-sql=SET search_path TO " + schema + ", public",
                        "--iyte.artifacts.root=" + root);
    }

    private void copyToVersionEleven(UUID pending) {
        database.execute("CREATE SCHEMA " + upgraded);
        Flyway.configure().dataSource(database.getDataSource()).defaultSchema(upgraded).target("11").load().migrate();
        transactions.executeWithoutResult(status -> {
            database.execute("SET LOCAL search_path TO " + upgraded + ", public");
            // Copy only V11's stored columns. Its snapshot trigger recreates upload pins.
            for (var table : List.of("artifact", "pipeline_revision", "execution_snapshot", "execution_job",
                    "stage_execution", "stage_output", "job_result", "workspace_project", "library_item",
                    "workspace_draft", "draft_input", "workspace_event", "project_run")) {
                var columns = database.queryForObject("""
                        SELECT string_agg(quote_ident(column_name), ',' ORDER BY ordinal_position)
                        FROM information_schema.columns
                        WHERE table_schema=? AND table_name=? AND is_generated='NEVER'
                        """, String.class, upgraded, table);
                database.update("INSERT INTO " + upgraded + "." + table + "(" + columns + ") SELECT "
                        + columns + " FROM " + source + "." + table);
            }
            database.update("INSERT INTO pending_upload_unlink(artifact_id,item_id,storage_key) VALUES (?,?,?)",
                    pending, UUID.randomUUID(), pending.toString());
        });
    }

    private PipelineDefinition graph(ConfigurableApplicationContext app) throws IOException {
        try (var input = getClass().getResourceAsStream("/fixtures/required-plugins-pipeline.json")) {
            return app.getBean(JsonMapper.class).readValue(input, PipelineDefinition.class);
        }
    }

    private UUID project(ConfigurableApplicationContext app, UUID item) {
        return app.getBean(ProjectService.class).create(new ProjectService.Create(
                "Retention", item, List.of("NDVI"), UUID.randomUUID())).value().project().projectId();
    }

    private record Seed(UUID project, UUID item, ArtifactId upload, ArtifactId bundle, ResultService.Bundle manifest,
                        ArtifactId source, ArtifactId prepared, ArtifactId interactive, byte[] profile) {
        Map<String, ArtifactId> children() {
            return Map.of("ndvi", manifest.ndvi().reference().artifactId(),
                    "ndwi", manifest.ndwi().reference().artifactId(), "profile", manifest.profile().reference().artifactId());
        }
    }

    private Seed seed(ConfigurableApplicationContext app) throws Exception {
        var artifacts = app.getBean(ArtifactService.class);
        var results = app.getBean(ResultService.class);
        ArtifactId upload;
        try (var image = getClass().getResourceAsStream("/fixtures/green-red-nir.tif")) {
            upload = artifacts.publish(UPLOADED_GEOTIFF, "image/tiff", Map.of("originalFilename", "input.tif"),
                    null, image::transferTo).artifactId();
        }
        var item = app.getBean(LibraryService.class).register(upload.value()).detail().item().itemId();
        var project = project(app, item);
        var draft = app.getBean(DraftService.class).save(project, new DraftService.Edit(1, 1, graph(app), Map.of(),
                List.of(new DraftService.Input("ingest", "upload", upload.value())), null, Map.of()));
        var run = app.getBean(ProjectRunService.class).submit(project,
                new ProjectRunService.Command(UUID.randomUUID(), draft.draftVersion(), null));
        var job = completed(app, run.jobId());
        var bundle = new ArtifactId(job.results().get("analysis").artifactId());
        var prepared = output(job, "PREPARED_RASTER");
        var profile = app.getBean(InteractiveAnalysisService.class)
                .spectralProfile(prepared, 26.625, 38.32).artifactId();
        return new Seed(project, item, upload, bundle, results.bundle(bundle), output(job, "SOURCE_RASTER"),
                prepared, profile, results.profile(profile));
    }

    private ArtifactId output(JobDetails job, String type) {
        return new ArtifactId(job.stages().stream().flatMap(stage -> stage.outputs().values().stream())
                .filter(out -> out.type().equals(type)).findFirst().orElseThrow().artifactId());
    }

    private JobDetails completed(ConfigurableApplicationContext app, UUID job) {
        var polling = app.getBean(JobPollingRepository.class);
        await().atMost(Duration.ofSeconds(10)).until(() ->
                List.of("SUCCEEDED", "FAILED").contains(polling.find(job).orElseThrow().state()));
        var details = polling.find(job).orElseThrow();
        assertThat(details.state()).as("%s", details.failure()).isEqualTo("SUCCEEDED");
        return details;
    }

    private void checkPins(ConfigurableApplicationContext app, Seed seed, JobDetails job) {
        var jdbc = app.getBean(JdbcTemplate.class);
        assertThat(jdbc.queryForList("SELECT artifact_id FROM snapshot_analysis_input WHERE snapshot_id=?",
                UUID.class, job.snapshotId()))
                .containsExactlyInAnyOrderElementsOf(seed.children().values().stream().map(ArtifactId::value).toList());
        assertThat(jdbc.queryForList("SELECT source FROM analysis_dependency WHERE consumer=?",
                UUID.class, seed.interactive().value())).containsExactly(seed.prepared().value());
    }

    private void checkContents(ConfigurableApplicationContext app, Seed seed, ArtifactId bundle) throws IOException {
        var results = app.getBean(ResultService.class);
        var artifacts = app.getBean(ArtifactService.class);
        assertThat(results.bundle(bundle)).isEqualTo(seed.manifest());
        for (var raster : List.of(seed.source(), seed.prepared(), seed.children().get("ndvi"), seed.children().get("ndwi"))) {
            assertThat(artifacts.metadata(raster).hasPreview()).isTrue();
            assertThat(artifacts.preview(raster)).startsWith((byte) 0x89, (byte) 'P', (byte) 'N', (byte) 'G');
        }
        assertThat(results.profile(seed.interactive())).isEqualTo(seed.profile());
        assertThat(results.profile(seed.children().get("profile"))).isEqualTo(seed.profile());
    }

    private List<String> objects() throws IOException {
        try (var paths = Files.list(root.resolve("objects"))) {
            return paths.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }
}
