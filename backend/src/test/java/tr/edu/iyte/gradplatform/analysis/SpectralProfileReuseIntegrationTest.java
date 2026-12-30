package tr.edu.iyte.gradplatform.analysis;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.execution.JobPollingRepository;
import tr.edu.iyte.gradplatform.execution.JobSubmissionService;
import tr.edu.iyte.gradplatform.plugin.analysis.SpectralProfileTool;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;
import tr.edu.iyte.gradplatform.workflow.PipelineDefinition;
import tr.edu.iyte.gradplatform.workflow.PipelineRevisionService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class SpectralProfileReuseIntegrationTest {
    @TempDir static Path root;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", root::toString);
    }

    @LocalServerPort int port;
    @Autowired ArtifactService artifacts;
    @Autowired PipelineRevisionService revisions;
    @Autowired JobSubmissionService submissions;
    @Autowired JobPollingRepository jobs;
    @Autowired PluginRegistry registry;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @MockitoSpyBean SpectralProfileTool tool;

    private final String pipeline = "reuse-" + UUID.randomUUID();
    private final HttpClient client = HttpClient.newHttpClient();
    private final List<UUID> published = new ArrayList<>();
    private UUID job;

    @AfterEach
    void cleanup() {
        client.close();
        if (job != null) {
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

    private UUID run(String provider) throws Exception {
        try (var input = getClass().getResourceAsStream("/fixtures/required-plugins-pipeline.json")) {
            var graph = json.readValue(input, PipelineDefinition.class);
            revisions.create(new PipelineDefinition(pipeline, 1, graph.name(), graph.parameters(), graph.stages(),
                    graph.edges(), graph.inputs(), graph.results()));
        }
        try (var input = getClass().getResourceAsStream("/fixtures/green-red-nir.tif")) {
            var upload = artifacts.publish(DataType.UPLOADED_GEOTIFF, "image/tiff", Map.of(), null, input::transferTo);
            published.add(upload.artifactId().value());
            job = submissions.submit(pipeline, 1, Map.of("image", upload.artifactId()), Optional.of(new PluginId(provider)));
        }
        await().atMost(Duration.ofSeconds(15)).until(() ->
                List.of("FAILED", "SUCCEEDED").contains(jobs.find(job).orElseThrow().state()));
        var view = jobs.find(job).orElseThrow();
        assertThat(view.state()).isEqualTo("SUCCEEDED");
        return view.results().get("analysis").artifactId();
    }

    private UUID output(String stage) {
        return jdbc.queryForObject("SELECT artifact_id FROM stage_output WHERE job_id = ? AND stage_id = ?",
                UUID.class, job, stage);
    }

    @ParameterizedTest
    @ValueSource(strings = {"mock-engine", "lightweight-engine"})
    void bothPathsUseOneRegisteredToolAndReturnReadableResults(String provider) throws Exception {
        var bundle = run(provider);
        var prepared = output("prepare");
        var ref = artifacts.resolve(new ArtifactId(prepared), DataType.PREPARED_RASTER);
        Map<String, Object> coordinates = Map.of("longitude", 26.625, "latitude", 38.32);
        assertThat(registry.find(new PluginId("spectral-profile")).orElseThrow()).isSameAs(tool);
        verify(tool).execute(eq(Map.of("raster", ref)), eq(coordinates), any());

        var metadata = get("/api/artifacts/" + bundle);
        var children = get(metadata.get("bundleUrl").asString());
        assertThat(children.toString()).doesNotContain("storageKey", root.toString());
        for (var entry : Map.of("ndvi", "vegetation", "ndwi", "water").entrySet()) {
            var child = children.get(entry.getKey());
            assertThat(child.get("artifactId").asString()).isEqualTo(output(entry.getValue()).toString());
            assertThat(child.get("type").asString()).isEqualTo("DERIVED_RASTER");
            assertThat(child.at("/raster/bandNames/0").asString()).isEqualTo(entry.getKey().toUpperCase(Locale.ROOT));
            var png = client.send(request(child.get("previewUrl").asString()).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(png.statusCode()).isEqualTo(200);
            assertThat(png.headers().firstValue("Content-Type")).contains("image/png");
            var image = ImageIO.read(new ByteArrayInputStream(png.body()));
            assertThat(image.getWidth()).isEqualTo(4);
            assertThat(image.getHeight()).isEqualTo(3);
        }
        var profile = children.get("profile");
        assertThat(profile.get("artifactId").asString()).isEqualTo(output("pixel").toString());
        var pipelineResult = get(profile.get("profileUrl").asString());
        assertThat(pipelineResult.get("preparedRasterId").asString()).isEqualTo(prepared.toString());

        var response = post(Map.of("preparedRasterId", prepared, "longitude", 26.625, "latitude", 38.32), 201);
        var created = json.readTree(response.body());
        var id = UUID.fromString(created.get("artifactId").asString());
        published.add(id);
        assertThat(id).isNotEqualTo(output("pixel"));
        assertThat(created.get("type").asString()).isEqualTo("SPECTRAL_PROFILE");
        var url = created.get("profileUrl").asString();
        assertThat(response.headers().firstValue("Location")).contains(url);
        assertThat(get("/api/artifacts/" + id).get("profileUrl").asString()).isEqualTo(url);
        assertThat(get(url)).isEqualTo(pipelineResult);
        verify(tool, times(2)).execute(eq(Map.of("raster", ref)), eq(coordinates), any());
    }

    @Test
    void inspectingOtherPixelsPreservesTheSavedBundleAndJob() throws Exception {
        var bundle = run("mock-engine");
        var prepared = output("prepare");
        var before = jobs.find(job).orElseThrow();
        var saved = get("/api/artifacts/" + bundle + "/bundle");
        var original = get(saved.at("/profile/profileUrl").asString());

        var first = inspect(prepared, 26.605, 38.34);
        assertThat(first.at("/pixel/column").asInt()).isZero();
        assertThat(first.at("/pixel/row").asInt()).isZero();
        assertThat(first.at("/bands/0/value").asDouble()).isEqualTo(1000);
        var last = inspect(prepared, 26.635, 38.30);
        assertThat(last.at("/pixel/column").asInt()).isEqualTo(3);
        assertThat(last.at("/pixel/row").asInt()).isEqualTo(2);
        assertThat(last.get("bands").size()).isEqualTo(3);
        for (var band : last.get("bands")) {
            assertThat(band.get("value").isNull()).isTrue();
        }
        assertThat(jobs.find(job).orElseThrow()).isEqualTo(before);
        assertThat(get("/api/artifacts/" + bundle + "/bundle")).isEqualTo(saved);
        assertThat(get(saved.at("/profile/profileUrl").asString())).isEqualTo(original);
    }

    private JsonNode inspect(UUID prepared, double longitude, double latitude) throws Exception {
        var response = post(Map.of("preparedRasterId", prepared, "longitude", longitude, "latitude", latitude), 201);
        var created = json.readTree(response.body());
        published.add(UUID.fromString(created.get("artifactId").asString()));
        var profile = get(created.get("profileUrl").asString());
        assertThat(profile.get("preparedRasterId").asString()).isEqualTo(prepared.toString());
        return profile;
    }

    @Test
    void rejectsMalformedOutOfBoundsWrongTypeAndUnavailableRequestsWithoutPublication() throws Exception {
        run("mock-engine");
        var id = output("prepare");
        int before = jdbc.queryForObject("SELECT count(*) FROM artifact", Integer.class);
        post(Map.of("longitude", 26.625, "latitude", 38.32), 400);
        post(Map.of("preparedRasterId", id, "longitude", "26.625", "latitude", 38.32), 400);
        post(Map.of("preparedRasterId", id, "longitude", 26.625), 400);
        post(Map.of("preparedRasterId", id, "longitude", 26.64, "latitude", 38.32), 422);
        post(Map.of("preparedRasterId", id, "longitude", 181, "latitude", 38.32), 422);
        post(Map.of("preparedRasterId", output("ingest"), "longitude", 26.625, "latitude", 38.32), 409);
        post(Map.of("preparedRasterId", UUID.randomUUID(), "longitude", 26.625, "latitude", 38.32), 404);
        doReturn(PluginReadiness.unavailable("Private reason")).when(tool).readiness();
        var response = post(Map.of("preparedRasterId", id, "longitude", 26.625, "latitude", 38.32), 503);
        assertThat(response.body()).doesNotContain("Private reason");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM artifact", Integer.class)).isEqualTo(before);
    }

    @Test
    void missingPreviewLeavesTheBundleReadableButAConflictingChildReferenceDoesNot() throws Exception {
        var bundle = run("mock-engine");
        var ndvi = output("vegetation");
        var path = "/api/artifacts/" + bundle + "/bundle";
        var preview = jdbc.queryForObject("SELECT storage_key FROM artifact WHERE preview_of = ?", String.class, ndvi);
        Files.delete(root.resolve("objects").resolve(preview));
        var children = get(path);
        assertThat(children.at("/ndvi/previewUrl").isNull()).isTrue();
        assertThat(children.at("/ndwi/previewUrl").asString()).endsWith("/preview");
        getStatus("/api/artifacts/" + ndvi + "/preview", 404);

        // A matching ID alone is insufficient when the catalogue disagrees with the manifest.
        jdbc.update("UPDATE artifact SET metadata = '{}' WHERE artifact_id = ?", ndvi);
        var response = getStatus(path, 409);
        assertThat(response.body()).contains("CONFLICTING_REFERENCE");
    }

    @Test
    void verifiesEachChildAndRejectsWrongResultTypes() throws Exception {
        var bundle = run("mock-engine");
        var profile = output("pixel");
        getStatus("/api/artifacts/" + bundle + "/profile", 409);
        getStatus("/api/artifacts/" + profile + "/bundle", 409);
        var file = root.resolve("objects").resolve(profile.toString());
        var bytes = Files.readAllBytes(file);
        bytes[0] ^= 1;
        Files.write(file, bytes);
        getStatus("/api/artifacts/" + profile + "/profile", 409);
        getStatus("/api/artifacts/" + bundle + "/bundle", 409);
        Files.delete(file);
        getStatus("/api/artifacts/" + bundle + "/bundle", 404);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
    }

    private JsonNode get(String path) throws Exception {
        return json.readTree(getStatus(path, 200).body());
    }

    private HttpResponse<String> getStatus(String path, int status) throws Exception {
        var response = client.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return response;
    }

    private HttpResponse<String> post(Map<String, ?> body, int status) throws Exception {
        var request = request("/api/analysis/spectral-profile").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return response;
    }
}
