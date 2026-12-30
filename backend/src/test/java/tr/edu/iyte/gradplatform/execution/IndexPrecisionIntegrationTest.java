package tr.edu.iyte.gradplatform.execution;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.AcquisitionPair;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;
import tr.edu.iyte.gradplatform.workflow.*;
import tr.edu.iyte.gradplatform.workspace.*;
import tr.edu.iyte.gradplatform.workspace.ProjectRunService.Command;

import static org.assertj.core.api.Assertions.*;
import static tr.edu.iyte.gradplatform.model.DataType.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class IndexPrecisionIntegrationTest {
    @TempDir static Path root;
    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", root::toString);
    }

    @Autowired ArtifactService artifacts;
    @Autowired LibraryService library;
    @Autowired ProjectService projects;
    @Autowired DraftService drafts;
    @Autowired ProjectRunService runs;
    @Autowired SubmissionBinder binder;
    @Autowired ExecutionState state;
    @Autowired JobRunner runner;
    @Autowired JobPollingRepository polling;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @MockitoBean JobExecutor executor;
    @LocalServerPort int port;

    private final List<UUID> fixtures = new ArrayList<>();
    private UUID project;
    private UUID upload;
    private String pipeline;
    private RestClient api;

    @BeforeEach
    void project() throws IOException {
        api = RestClient.create("http://127.0.0.1:" + port + "/api");
        upload = artifacts.publish(UPLOADED_GEOTIFF, "image/tiff", Map.of("originalFilename", "one.tif"),
                null, out -> Files.copy(Path.of("src/test/resources/fixtures/green-red-nir.tif"), out)).artifactId().value();
        var item = library.register(upload).detail().item();
        var created = projects.create(new ProjectService.Create("Precision", item.itemId(), List.of("NDVI"),
                UUID.randomUUID())).value().project();
        project = created.projectId();
        pipeline = created.pipelineId();
    }

    @AfterEach
    void cleanup() {
        var jobs = jdbc.queryForList("""
                SELECT job_id FROM execution_job JOIN execution_snapshot USING (snapshot_id) WHERE pipeline_id=?
                """, UUID.class, pipeline);
        jdbc.update("DELETE FROM project_run WHERE project_id=?", project);
        for (var job : jobs) {
            fixtures.addAll(jdbc.queryForList("SELECT artifact_id FROM stage_output WHERE job_id=?", UUID.class, job));
            for (var table : List.of("job_result", "stage_output", "execution_failure", "stage_execution", "execution_job")) {
                jdbc.update("DELETE FROM " + table + " WHERE job_id=?", job);
            }
        }
        jdbc.update("DELETE FROM execution_snapshot WHERE pipeline_id=?", pipeline);
        projects.delete(project);
        jdbc.update("DELETE FROM library_item WHERE upload_id=?", upload);
        fixtures.add(upload);
        for (var artifact : fixtures) {
            jdbc.update("DELETE FROM artifact WHERE preview_of=?", artifact);
            jdbc.update("DELETE FROM artifact WHERE artifact_id=?", artifact);
        }
    }

    private DataReference raster(boolean alignedIndex, boolean green, String divisor, boolean area) throws IOException {
        var facts = new HashMap<>(Map.of("origin", "UPLOADED_PRODUCT", "sampleType", "float64",
                "area.epsg", "32635", "area.west", "467320", "area.east", "467340",
                "area.north", "4242420", "area.south", "4242410", "area.fullScene", "false"));
        if (!area) facts.remove("area.north");
        if (divisor != null) facts.put("reflectanceDivisor", divisor);
        if (alignedIndex) {
            facts.putAll(new AcquisitionPair(LocalDate.of(2025, 5, 26), LocalDate.of(2025, 6, 15),
                    "earlier", "later", "after", "after - before").facts());
            facts.put("precision", "aligned-ratio-v1");
            facts.put("operation", "NDVI");
        } else {
            facts.put("B08.sha3", "verified");
            facts.put("B04.sha3", "verified");
            if (green) facts.put("B03.sha3", "verified");
        }
        var names = alignedIndex ? List.of("NDVI") : green ? List.of("red", "NIR", "green") : List.of("red", "NIR");
        var grid = new RasterMetadata(2, 1, names, -1e10, 32635, 467320, 4242410, 467340, 4242420,
                AcquisitionPair.from(facts));
        var ref = artifacts.publish(alignedIndex ? DERIVED_RASTER : PREPARED_RASTER, "image/tiff", facts, grid, out -> {
            out.write(WindowTiff.header(grid));
            var row = WindowTiff.row(grid);
            for (int x = 0; x < 2; x++) {
                row.putDouble(x == 0 ? .0311 : .2);
                if (!alignedIndex) row.putDouble(x == 0 ? -.03 : .2);
                if (green) row.putDouble(.1);
            }
            out.write(row.array());
        });
        fixtures.add(ref.artifactId().value());
        return ref;
    }

    private DraftService.Draft edit(DataReference input, boolean report) {
        var stages = new ArrayList<PipelineStage>();
        var edges = new ArrayList<PipelineEdge>();
        var results = new ArrayList<PipelineResult>();
        var prepared = input.type() == PREPARED_RASTER;
        var target = new PortReference(prepared ? "ndvi" : "area", prepared ? "raster" : "index");
        if (prepared) {
            stages.add(new PipelineStage("ndvi", PluginCategory.ANALYSIS_TOOL,
                    new StageReference.Plugin(new PluginId("band-math")), Map.of("operation", "NDVI")));
            results.add(new PipelineResult("index", DERIVED_RASTER, new PortReference("ndvi", "result")));
        }
        if (report) {
            stages.add(new PipelineStage("area", PluginCategory.ANALYSIS_TOOL,
                    new StageReference.Plugin(new PluginId("threshold-area")), Map.of("threshold", 0.0)));
            if (prepared) edges.add(new PipelineEdge("to-area", new PortReference("ndvi", "result"),
                    new PortReference("area", "index")));
            results.add(new PipelineResult("area", THRESHOLD_REPORT, new PortReference("area", "report")));
        }
        var graph = new PipelineDefinition(pipeline, 1, "Precision", Map.of(), stages, edges,
                List.of(new PipelineInput("native", input.type(), target)), results);
        var binding = new DraftService.Input(target.stageId(), target.portName(), input.artifactId().value());
        return drafts.save(project, new DraftService.Edit(drafts.get(project).draftVersion(), 1, graph,
                Map.of(), List.of(binding), null, Map.of()));
    }

    private DraftService.Draft legacy(DataReference source) {
        var draft = edit(source, false);
        jdbc.update("""
                INSERT INTO pipeline_revision(pipeline_id,revision,definition,calculation_policy)
                VALUES (?,1,?::json,'LEGACY')
                """, pipeline, json.writeValueAsString(draft.document()));
        jdbc.update("UPDATE workspace_draft SET base_revision=1 WHERE project_id=?", project);
        return drafts.get(project);
    }

    private JobDetails finish(UUID job) {
        runner.run(job);
        var view = polling.find(job).orElseThrow();
        assertThat(view.state()).as(view.toString()).isEqualTo("SUCCEEDED");
        return view;
    }

    private DataReference index(UUID job) throws IOException {
        return artifacts.resolve(new ArtifactId(finish(job).results().get("index").artifactId()), DERIVED_RASTER);
    }

    private Command command(long version) {
        return new Command(UUID.randomUUID(), version, null);
    }

    @Test
    void upgradesOnceAcrossTwoTabsPreservingOldReplayAndExplicitStandaloneRevision() throws Exception {
        var input = raster(false, false, null, true);
        var draft = legacy(input);
        var version = draft.draftVersion();
        var original = binder.bind(pipeline, 1, Map.of("native", input.artifactId()), Optional.empty());
        var old = state.create(original, List.of("ndvi"), new ExecutionState.ProjectRun(
                project, UUID.randomUUID(), version, null, Map.of()));
        var previous = index(old);
        assertThat(previous.metadata()).containsEntry("sampleType", "float32");
        assertThat(runs.detail(project, old).replayBlock()).isNull();
        assertThat(drafts.get(project)).isEqualTo(draft);
        assertThatThrownBy(() -> runs.submit(project, command(version - 1))).isInstanceOf(WorkspaceException.class);
        assertThat(drafts.get(project).baseRevision()).isEqualTo(1);
        var first = command(version);
        var second = command(version);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var ready = new CyclicBarrier(2);
            var left = pool.submit(() -> { ready.await(); return runs.submit(project, first); });
            var right = pool.submit(() -> { ready.await(); return runs.submit(project, second); });
            var a = left.get(10, TimeUnit.SECONDS);
            var b = right.get(10, TimeUnit.SECONDS);
            assertThat(a.jobId()).isNotEqualTo(b.jobId());
            assertThat(a.revision()).isEqualTo(2);
            assertThat(b.revision()).isEqualTo(2);
            assertThat(runs.submit(project, first)).isEqualTo(a);
            assertThat(runs.lookup(project, first.requestId())).isEqualTo(a);
            for (var run : List.of(a, b)) {
                assertThat(index(run.jobId()).metadata()).containsEntry("sampleType", "float64").doesNotContainKey("precision");
            }
        }
        var repeat = runs.submit(project, new Command(UUID.randomUUID(), null, old));
        assertThat(repeat.revision()).isOne();
        assertThat(index(repeat.jobId()).digest()).isEqualTo(previous.digest());
        var direct = api.post().uri("/jobs").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("pipelineId", pipeline, "revision", 1, "inputs", Map.of("native", input.artifactId().value())))
                .retrieve().body(JsonNode.class);
        assertThat(index(UUID.fromString(direct.get("jobId").asString())).digest()).isEqualTo(previous.digest());
        assertThat(drafts.get(project).baseRevision()).isEqualTo(2);
        var restored = drafts.restore(project, new DraftService.Restore(version, 1));
        assertThat(restored.inputBindings()).isEmpty();
        var rebound = edit(input, false);
        var next = runs.submit(project, command(rebound.draftVersion()));
        assertThat(next.revision()).isEqualTo(2);
        assertThat(index(next.jobId()).metadata()).containsEntry("sampleType", "float64");
        assertThat(jdbc.queryForList("SELECT calculation_policy FROM pipeline_revision WHERE pipeline_id=? ORDER BY revision",
                String.class, pipeline)).containsExactly("LEGACY", "SATELLITE_FLOAT64");
        assertThat(jdbc.queryForList("SELECT summary FROM workspace_event WHERE project_id=? AND kind='PRECISION_UPGRADED'",
                String.class, project)).containsExactly("Version 2 uses Float64 for Sentinel-2 NDVI.");
    }

    @Test
    void upgradeDependsOnCurrentBindingsAndNeverRepeatsForAnUpdatedRevision() throws Exception {
        var wide = legacy(raster(false, true, "10000", true));
        var unchanged = runs.submit(project, command(wide.draftVersion()));
        assertThat(unchanged.revision()).isOne();
        assertThat(index(unchanged.jobId()).metadata()).containsEntry("sampleType", "float64");
        var narrow = edit(raster(false, false, "10000", true), false);
        var upgraded = runs.submit(project, command(narrow.draftVersion()));
        assertThat(upgraded.revision()).isEqualTo(2);
        assertThat(index(upgraded.jobId()).metadata()).containsEntry("sampleType", "float64");
        var replaced = edit(raster(false, false, null, true), false);
        var current = runs.submit(project, command(replaced.draftVersion()));
        assertThat(current.revision()).isEqualTo(2);
        assertThat(index(current.jobId()).metadata()).doesNotContainKey("precision");
    }

    @Test
    void rejectsUncalibratedOrIncompleteDirectPreparationsBeforePublicationAndRunsSupportedThresholds() throws Exception {
        for (var source : List.of(raster(false, false, "0", true), raster(false, false, null, true),
                raster(false, false, "10000", false))) {
            var draft = edit(source, true);
            var rejected = catchThrowableOfType(HttpClientErrorException.class, () -> api.post()
                    .uri("/projects/{id}/runs", project).contentType(MediaType.APPLICATION_JSON)
                    .body(command(draft.draftVersion())).retrieve().toBodilessEntity());
            assertThat(rejected.getStatusCode().value()).isEqualTo(422);
            assertThat(rejected.getResponseBodyAsString()).contains("INCOMPATIBLE_INPUT")
                    .contains(source.metadata().containsKey("area.north") ? "calibration" : "area");
            assertThat(drafts.get(project).baseRevision()).isNull();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM execution_snapshot WHERE pipeline_id=?",
                    Integer.class, pipeline)).isZero();
        }
        for (var input : List.of(raster(false, false, "10000", true), raster(true, false, null, true))) {
            var draft = edit(input, true);
            var job = finish(runs.submit(project, command(draft.draftVersion())).jobId());
            assertThat(job.results()).containsKey("area");
        }
    }
}
