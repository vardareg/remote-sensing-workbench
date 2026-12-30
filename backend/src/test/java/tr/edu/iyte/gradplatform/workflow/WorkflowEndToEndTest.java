package tr.edu.iyte.gradplatform.workflow;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.ArtifactService;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.execution.ExecutionState;
import tr.edu.iyte.gradplatform.execution.JobDetails;
import tr.edu.iyte.gradplatform.execution.ProcessingEngineResolver.Selection;
import tr.edu.iyte.gradplatform.plugin.contract.PluginInvoker;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class WorkflowEndToEndTest {
    @TempDir static Path root;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", root::toString);
        properties.add("iyte.gdal.bin", () -> root.resolve("no-tools").toString());
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired ExecutionState state;
    @Autowired ArtifactService artifacts;
    @MockitoSpyBean PluginInvoker invoker;

    private final String pipeline = "m58-" + UUID.randomUUID();
    private final List<Map<String, Object>> submissions = new ArrayList<>();
    private final List<UUID> jobs = new ArrayList<>();
    private final List<UUID> published = new ArrayList<>();
    private RestClient http;

    @AfterEach
    void cleanup() {
        for (var job : jobs) {
            published.addAll(jdbc.queryForList("SELECT artifact_id FROM stage_output WHERE job_id = ?", UUID.class, job));
            for (var table : List.of("job_result", "stage_output", "execution_failure", "stage_execution", "execution_job")) {
                jdbc.update("DELETE FROM " + table + " WHERE job_id = ?", job);
            }
        }
        jdbc.update("DELETE FROM execution_snapshot WHERE pipeline_id = ?", pipeline);
        jdbc.update("DELETE FROM pipeline_revision WHERE pipeline_id = ?", pipeline);
        for (var id : published) {
            jdbc.update("DELETE FROM artifact WHERE preview_of = ?", id);
            jdbc.update("DELETE FROM artifact WHERE artifact_id = ?", id);
        }
    }

    @Test
    void replaysOneSavedWorkflowThroughBothEnginesAndChecksFailureBoundaries(@TempDir Path files) throws Exception {
        http = RestClient.create("http://127.0.0.1:" + port);
        var gdal = http.get().uri("/actuator/info").retrieve().body(JsonNode.class).path("gdal");
        assertThat(gdal.path("available").asBoolean(true)).isFalse();
        assertThat(gdal.path("reason").asString()).isEqualTo("Missing local gdalinfo");
        var fixture = files.resolve("green-red-nir.tif");
        try (var stream = getClass().getResourceAsStream("/fixtures/green-red-nir.tif")) {
            Files.copy(stream, fixture);
        }
        var upload = upload(fixture);
        var graph = saveGraph();
        var first = submit(upload, null);
        var mock = verifySuccess(first, graph, upload, "mock-engine", Selection.DEFAULT, 1.0);
        var second = submit(upload, "lightweight-engine");
        var lightweight = verifySuccess(second, graph, upload, "lightweight-engine", Selection.EXPLICIT, 1.0 / 65536);

        assertThat(second.jobId()).isNotEqualTo(first.jobId());
        assertThat(second.snapshotId()).isNotEqualTo(first.snapshotId());
        assertThat(lightweight.prepared()).isNotEqualTo(mock.prepared());
        assertThat(lightweight.digest()).isNotEqualTo(mock.digest());
        assertThat(mock.digest()).isEqualTo(metadata(upload).get("digest").asString());
        assertThat(lightweight.bundle()).isNotEqualTo(mock.bundle());

        var unknown = reject(request(upload, "unknown-engine"), "UNKNOWN_PROVIDER", "provider");
        var missing = reject(request(null, null), "MISSING_INPUT", "inputs/image");

        // Keep the TIFF offsets and all samples intact. Only the red band description changes.
        var original = Files.readString(fixture, StandardCharsets.ISO_8859_1);
        assertThat(original).containsOnlyOnce(">red<");
        var noRed = files.resolve("missing-red.tif");
        Files.writeString(noRed, original.replace(">red<", ">foo<"), StandardCharsets.ISO_8859_1);
        var badUpload = upload(noRed);
        var failed = submit(badUpload, null);
        verifyFailure(failed);

        var evidence = Map.of("definition", graph, "submissions", submissions, "runs", List.of(mock, lightweight),
                "rejections", List.of(unknown, missing), "missingRedUpload", badUpload, "failedJob", failed);
        json.writerWithDefaultPrettyPrinter().writeValue(Path.of("target/m5-http-evidence.json").toFile(), evidence);
    }

    private UUID upload(Path file) {
        var form = new LinkedMultiValueMap<String, Object>();
        form.add("file", new FileSystemResource(file));
        var response = http.post().uri("/api/uploads").contentType(MediaType.MULTIPART_FORM_DATA)
                .body(form).retrieve().toEntity(JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(201);
        var id = UUID.fromString(response.getBody().get("artifactId").asString());
        published.add(id);
        assertThat(response.getBody().get("type").asString()).isEqualTo("UPLOADED_GEOTIFF");
        return id;
    }

    @Test
    void resultJoinRejectsWrongIndexOnPublicationAndDirectRasterBinding() throws Exception {
        http = RestClient.create("http://127.0.0.1:" + port);
        var graph = saveGraph();
        var changed = json.valueToTree(graph);
        changed.at("/stages/2/parameters").asObject().put("operation", "NDMI");
        var path = "/api/pipelines/" + pipeline + "/revisions";
        var failure = catchThrowableOfType(HttpClientErrorException.class, () ->
                http.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                        .body(changed).retrieve().toBodilessEntity());
        assertThat(failure.getStatusCode().value()).isEqualTo(422);
        assertThat(json.readTree(failure.getResponseBodyAsByteArray()).at("/issues/0/message").asString())
                .isEqualTo("Input ndvi expects NDVI but received NDMI.");

        var run = submit(upload(Path.of("src/test/resources/fixtures/green-red-nir.tif")), null);
        assertThat(run.state()).isEqualTo("SUCCEEDED");
        var external = new PipelineDefinition(pipeline, 1, graph.name(), Map.of(),
                List.of(graph.stages().getLast()), List.of(), List.of(
                        new PipelineInput("left", DataType.DERIVED_RASTER, new PortReference("collect", "ndvi")),
                        new PipelineInput("right", DataType.DERIVED_RASTER, new PortReference("collect", "ndwi")),
                        new PipelineInput("point", DataType.SPECTRAL_PROFILE, new PortReference("collect", "profile"))),
                graph.results());
        var saved = http.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                .body(external).retrieve().body(PipelineDefinition.class);
        assertThat(saved.revision()).isEqualTo(2);
        var water = output(run, "water", "result");
        var inputs = Map.of("left", water, "right", water, "point", output(run, "pixel", "result"));
        var rejected = reject(Map.of("pipelineId", pipeline, "revision", 2, "inputs", inputs),
                "INDEX_MISMATCH", "stages/collect/ports/ndvi");
        assertThat(rejected.report().at("/issues/0/message").asString())
                .isEqualTo("Input ndvi expects NDVI but received NDWI.");
    }

    private PipelineDefinition saveGraph() throws IOException {
        try (var stream = getClass().getResourceAsStream("/fixtures/required-plugins-pipeline.json")) {
            var fixture = json.readValue(stream, PipelineDefinition.class);
            var graph = new PipelineDefinition(pipeline, 1, fixture.name(), fixture.parameters(), fixture.stages(),
                    fixture.edges(), fixture.inputs(), fixture.results());
            var response = http.post().uri("/api/pipelines").contentType(MediaType.APPLICATION_JSON)
                    .body(graph).retrieve().toEntity(PipelineDefinition.class);
            assertThat(response.getStatusCode().value()).isEqualTo(201);
            assertThat(response.getBody()).isEqualTo(graph);
            assertThat(http.get().uri("/api/pipelines/{id}/revisions/1", pipeline).retrieve()
                    .body(PipelineDefinition.class)).isEqualTo(graph);
            return graph;
        }
    }

    private Map<String, Object> request(UUID upload, String provider) {
        var body = new HashMap<String, Object>();
        body.put("pipelineId", pipeline);
        body.put("revision", 1);
        body.put("inputs", upload == null ? Map.of() : Map.of("image", upload));
        if (provider != null) {
            body.put("provider", provider);
        }
        return body;
    }

    private JobDetails submit(UUID upload, String provider) {
        var request = request(upload, provider);
        submissions.add(request);
        var response = http.post().uri("/api/jobs").contentType(MediaType.APPLICATION_JSON)
                .body(request).retrieve().toEntity(JsonNode.class);
        assertThat(response.getStatusCode().value()).isEqualTo(202);
        var job = UUID.fromString(response.getBody().get("jobId").asString());
        jobs.add(job);
        var view = await().atMost(Duration.ofSeconds(15)).until(
                () -> http.get().uri("/api/jobs/{id}", job).retrieve().body(JobDetails.class),
                result -> List.of("SUCCEEDED", "FAILED").contains(result.state()));
        assertThat(view.jobId()).isEqualTo(job);
        assertThat(view.pipelineId()).isEqualTo(pipeline);
        assertThat(view.revision()).isOne();
        assertThat(view.stages()).extracting(JobDetails.Stage::stageId)
                .containsExactly("ingest", "prepare", "pixel", "vegetation", "water", "collect");
        return view;
    }

    private record Run(JobDetails job, UUID prepared, String digest, UUID bundle, JsonNode children, JsonNode profile) {}

    private Run verifySuccess(JobDetails job, PipelineDefinition graph, UUID upload, String provider,
                              Selection selection, double scale) throws IOException {
        assertThat(job.state()).isEqualTo("SUCCEEDED");
        assertThat(job.progress()).isEqualTo(100);
        assertThat(job.stages()).allSatisfy(stage -> assertThat(stage.state()).isEqualTo("SUCCEEDED"));
        var snapshot = state.snapshot(job.jobId()).orElseThrow();
        assertThat(snapshot.id()).isEqualTo(job.snapshotId());
        assertThat(snapshot.binding().definition()).isEqualTo(graph);
        assertThat(snapshot.binding().inputs().get("image").artifactId().value()).isEqualTo(upload);
        var engine = snapshot.binding().engine().orElseThrow();
        assertThat(engine.provider().value()).isEqualTo(provider);
        assertThat(engine.version().value()).isEqualTo("1.0.0");
        assertThat(engine.selection()).isEqualTo(selection);
        assertThat(job.provider()).isEqualTo(new JobDetails.Provider(provider, "1.0.0", "raster.prepare", selection));
        assertThat(job.stages().get(1).pluginId()).isEqualTo(provider);
        assertThat(job.stages().get(1).pluginVersion()).isEqualTo(engine.version().value());
        assertThat(snapshot.binding().stages().get("prepare").plugin()).isEqualTo(engine.provider());

        var prepared = output(job, "prepare", "preparedRaster");
        var ref = artifacts.resolve(new ArtifactId(prepared), DataType.PREPARED_RASTER);
        assertThat(ref.metadata()).containsEntry("sampleType", selection == Selection.DEFAULT ? "uint16" : "float32");
        verify(invoker, times(3)).invoke(eq(job.jobId()), any(), eq(Map.of("raster", ref)), any(), any(), any());
        var bundle = output(job, "collect", "bundle");
        assertThat(job.results()).containsOnlyKeys("analysis")
                .containsEntry("analysis", new JobDetails.Output(bundle, "RESULT_BUNDLE"));
        var children = get(metadata(bundle).get("bundleUrl").asString());
        checkPreview(children.get("ndvi"), output(job, "vegetation", "result"), "NDVI");
        checkPreview(children.get("ndwi"), output(job, "water", "result"), "NDWI");
        var child = children.get("profile");
        assertThat(child.get("artifactId").asString()).isEqualTo(output(job, "pixel", "result").toString());
        assertThat(child.get("type").asString()).isEqualTo("SPECTRAL_PROFILE");
        var profile = get(child.get("profileUrl").asString());
        assertThat(profile.get("preparedRasterId").asString()).isEqualTo(prepared.toString());
        assertThat(profile.at("/coordinate/longitude").asDouble()).isEqualTo(26.625);
        assertThat(profile.at("/coordinate/latitude").asDouble()).isEqualTo(38.32);
        assertThat(profile.at("/pixel/column").asInt()).isEqualTo(2);
        assertThat(profile.at("/pixel/row").asInt()).isEqualTo(1);
        assertThat(profile.get("bands").size()).isEqualTo(3);
        for (int i = 0; i < 3; i++) {
            var band = profile.get("bands").get(i);
            assertThat(band.get("name").asString()).isEqualTo(List.of("green", "red", "NIR").get(i));
            assertThat(band.get("value").asDouble()).isEqualTo((1000 * (i + 1) + 6) * scale);
        }
        return new Run(job, prepared, ref.digest(), bundle, children, profile);
    }

    private void checkPreview(JsonNode child, UUID id, String band) throws IOException {
        assertThat(child.get("artifactId").asString()).isEqualTo(id.toString());
        assertThat(child.get("type").asString()).isEqualTo("DERIVED_RASTER");
        var grid = child.get("raster");
        assertThat(grid.at("/bandNames/0").asString()).isEqualTo(band);
        assertThat(grid.get("srid").asInt()).isEqualTo(4326);
        assertThat(grid.get("west").asDouble()).isCloseTo(26.60, within(1e-12));
        assertThat(grid.get("east").asDouble()).isCloseTo(26.64, within(1e-12));
        assertThat(grid.get("south").asDouble()).isCloseTo(38.29, within(1e-12));
        assertThat(grid.get("north").asDouble()).isCloseTo(38.35, within(1e-12));
        var png = http.get().uri(child.get("previewUrl").asString()).retrieve().toEntity(byte[].class);
        assertThat(png.getHeaders().getContentType()).isEqualTo(MediaType.IMAGE_PNG);
        var image = ImageIO.read(new ByteArrayInputStream(png.getBody()));
        assertThat(image.getWidth()).isEqualTo(4);
        assertThat(image.getHeight()).isEqualTo(3);
        assertThat(image.getRGB(3, 2) >>> 24).isZero();
    }

    private record Rejection(int status, JsonNode report, int jobsBefore, int jobsAfter) {}

    private Rejection reject(Map<String, Object> request, String code, String location) throws IOException {
        int before = jobCount();
        submissions.add(request);
        var error = catchThrowableOfType(HttpClientErrorException.class, () ->
                http.post().uri("/api/jobs").contentType(MediaType.APPLICATION_JSON)
                        .body(request).retrieve().toBodilessEntity());
        assertThat(error.getStatusCode().value()).isEqualTo(422);
        var report = json.readTree(error.getResponseBodyAsByteArray());
        assertThat(report.get("valid").asBoolean()).isFalse();
        assertThat(report.get("issues").size()).isOne();
        assertThat(report.at("/issues/0/code").asString()).isEqualTo(code);
        assertThat(report.at("/issues/0/location").asString()).isEqualTo(location);
        int after = jobCount();
        assertThat(after).isEqualTo(before);
        return new Rejection(error.getStatusCode().value(), report, before, after);
    }

    private int jobCount() {
        return jdbc.queryForObject("SELECT count(*) FROM execution_job j JOIN execution_snapshot s "
                + "ON j.snapshot_id = s.snapshot_id WHERE s.pipeline_id = ?", Integer.class, pipeline);
    }

    private void verifyFailure(JobDetails job) {
        assertThat(job.state()).isEqualTo("FAILED");
        assertThat(job.results()).isEmpty();
        assertThat(job.failure().code()).isEqualTo("PLUGIN_EXECUTION_FAILED");
        assertThat(job.failure().stageId()).isEqualTo("vegetation");
        assertThat(job.failure().pluginId()).isEqualTo("band-math");
        assertThat(job.stages()).extracting(JobDetails.Stage::state)
                .containsExactly("SUCCEEDED", "SUCCEEDED", "SUCCEEDED", "FAILED", "SKIPPED", "SKIPPED");
        assertThat(job.stages().get(3).failure()).isEqualTo(job.failure());
        assertThat(job.stages().subList(3, 6)).allSatisfy(stage -> assertThat(stage.outputs()).isEmpty());
        assertThat(job.stages().subList(4, 6)).allSatisfy(stage -> {
            assertThat(stage.skipReason()).isEqualTo("FAIL_FAST_AFTER_STAGE_FAILURE");
            assertThat(stage.causalStageId()).isEqualTo("vegetation");
            assertThat(stage.startedAt()).isNull();
        });
        var source = metadata(output(job, "ingest", "sourceRaster"));
        var prepared = metadata(output(job, "prepare", "preparedRaster"));
        assertThat(source.at("/raster/bandNames/1").asString()).isEqualTo("foo");
        assertThat(prepared.get("raster")).isEqualTo(source.get("raster"));
        var profile = get(metadata(output(job, "pixel", "result")).get("profileUrl").asString());
        assertThat(profile.get("preparedRasterId")).isEqualTo(prepared.get("artifactId"));
        assertThat(profile.at("/bands/1/name").asString()).isEqualTo("foo");
    }

    private UUID output(JobDetails job, String stageId, String port) {
        return job.stages().stream().filter(stage -> stage.stageId().equals(stageId))
                .findFirst().orElseThrow().outputs().get(port).artifactId();
    }

    private JsonNode metadata(UUID id) {
        return get("/api/artifacts/" + id);
    }

    private JsonNode get(String path) {
        return http.get().uri(path).retrieve().body(JsonNode.class);
    }
}
