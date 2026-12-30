package tr.edu.iyte.gradplatform.workflow;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.catalogue.EditorCatalogue;
import tr.edu.iyte.gradplatform.plugin.contract.*;

import static org.assertj.core.api.Assertions.assertThat;
import static tr.edu.iyte.gradplatform.workflow.PipelineFixtures.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@Import(TestAnalysisTools.class)
class CatalogueApiTest {
    @TempDir
    static Path root;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", root::toString);
    }

    @LocalServerPort
    private int port;
    @Autowired
    private JsonMapper mapper;
    @Autowired
    private JdbcTemplate jdbc;

    private final HttpClient client = HttpClient.newHttpClient();
    private final String id = "catalogue-" + UUID.randomUUID();

    @AfterEach
    void cleanup() {
        client.close();
        jdbc.update("DELETE FROM pipeline_revision WHERE pipeline_id = ?", id);
    }

    @Test
    void returnsStableDescriptorsCapabilitySchemasAndEveryCompatibilityDecision() throws Exception {
        var body = get("/catalogue");
        assertThat(get("/catalogue")).isEqualTo(body);
        var catalogue = mapper.readValue(body, EditorCatalogue.Snapshot.class);
        assertThat(catalogue.plugins()).extracting(EditorCatalogue.PluginEntry::id)
                .containsExactly("band-math", "generic-geotiff-ingestor", "index-change", "join", "landsat-c2-l2", "lightweight-engine",
                        "mock-engine", "ndvi", "ndwi", "profile", "result-join", "sentinel2-l2a", "spectral-profile",
                        "threshold-area");
        assertThat(catalogue.plugins().getFirst().parameterSchema()).containsOnlyKeys("operation")
                .containsEntry("operation", new EditorCatalogue.Parameter(ParameterType.STRING, true, null,
                        List.of("NBR", "NDMI", "NDVI", "NDWI"), null, null));
        assertThat(catalogue.providers()).containsExactly(
                new EditorCatalogue.Provider("lightweight-engine", "Lightweight preparation", "1.0.0",
                        "raster.prepare", true, null, false,
                        List.of(DataType.UPLOADED_GEOTIFF, DataType.UPLOADED_PRODUCT), List.of(DataType.UPLOADED_PRODUCT)),
                new EditorCatalogue.Provider("mock-engine", "Mock preparation", "1.0.0",
                        "raster.prepare", true, null, true,
                        List.of(DataType.UPLOADED_GEOTIFF), List.of(DataType.UPLOADED_GEOTIFF)));
        var change = catalogue.plugins().stream().filter(p -> p.id().equals("index-change")).findFirst().orElseThrow();
        assertThat(change.ports()).containsExactly(
                new PortDefinition("after", PortDirection.INPUT, DataType.DERIVED_RASTER, true),
                new PortDefinition("before", PortDirection.INPUT, DataType.DERIVED_RASTER, true),
                new PortDefinition("difference", PortDirection.OUTPUT, DataType.DERIVED_RASTER, true));
        var area = catalogue.plugins().getLast();
        assertThat(area.parameterSchema()).containsOnlyKeys("threshold")
                .containsEntry("threshold", new EditorCatalogue.Parameter(ParameterType.NUMBER, true, null,
                        List.of(), null, null));
        assertThat(area.ports()).containsExactly(
                new PortDefinition("index", PortDirection.INPUT, DataType.DERIVED_RASTER, true),
                new PortDefinition("report", PortDirection.OUTPUT, DataType.THRESHOLD_REPORT, true));
        var spectral = catalogue.plugins().stream().filter(p -> p.id().equals("spectral-profile")).findFirst().orElseThrow();
        assertThat(spectral.category()).isEqualTo(PluginCategory.ANALYSIS_TOOL);
        assertThat(spectral.parameterSchema()).containsOnlyKeys("longitude", "latitude")
                .containsEntry("longitude", new EditorCatalogue.Parameter(ParameterType.NUMBER, true, null,
                        List.of(), -180.0, 180.0))
                .containsEntry("latitude", new EditorCatalogue.Parameter(ParameterType.NUMBER, true, null,
                        List.of(), -90.0, 90.0));
        var profile = catalogue.plugins().stream().filter(p -> p.id().equals("profile")).findFirst().orElseThrow();
        assertThat(profile.category()).isEqualTo(PluginCategory.ANALYSIS_TOOL);
        assertThat(profile.parameterSchema().keySet()).containsExactly("x", "y");
        assertThat(profile.parameterSchema().get("x")).isEqualTo(
                new EditorCatalogue.Parameter(ParameterType.INTEGER, true, null, List.of(), 0.0, null));
        assertThat(catalogue.capabilities()).containsExactly(new EditorCatalogue.CapabilityEntry(
                "raster.prepare", PREPARE.category(), PREPARE.ports(), Map.of()));
        int index = 0;
        for (var source : DataType.values()) {
            for (var target : DataType.values()) {
                assertThat(catalogue.compatibility().get(index++))
                        .isEqualTo(new EditorCatalogue.Compatibility(source, target, source == target));
            }
        }
        assertThat(catalogue.compatibility()).hasSize(index);
    }

    @Test
    void cataloguePortsMatchValidatedSavedAndReloadedLinearAndBranchingGraphs() throws Exception {
        var catalogue = mapper.readValue(get("/catalogue"), EditorCatalogue.Snapshot.class);
        var contracts = new HashMap<StageReference, List<PortDefinition>>();
        catalogue.plugins().forEach(p -> contracts.put(new StageReference.Plugin(new PluginId(p.id())), p.ports()));
        catalogue.capabilities().forEach(c -> contracts.put(
                new StageReference.Capability(new CapabilityId(c.id())), c.ports()));

        for (var file : List.of("linear-pipeline.json", "branching-pipeline.json")) {
            var graph = mapper.treeToValue(fixture(file), PipelineDefinition.class);
            boolean first = graph.revision() == 1;
            assertThat(graph).isEqualTo(first ? linear() : branching());
            var edit = new PipelineDefinition(id, 1, graph.name(), graph.parameters(), graph.stages(),
                    graph.edges(), graph.inputs(), graph.results());
            assertThat(post("/pipelines/validate", edit, 200).get("valid").asBoolean()).isTrue();
            var path = "/pipelines/" + id + "/revisions";
            var saved = post(first ? "/pipelines" : path, edit, 201);
            var loaded = mapper.readTree(get(path + "/" + graph.revision()));
            assertThat(loaded).isEqualTo(saved);
            var definition = mapper.treeToValue(loaded, PipelineDefinition.class);
            assertThat(definition.stages()).isEqualTo(graph.stages());
            assertThat(definition.edges()).isEqualTo(graph.edges());
            var ports = new HashMap<PortReference, PortDefinition>();
            for (var stage : definition.stages()) {
                for (var port : contracts.get(stage.reference())) {
                    ports.put(new PortReference(stage.id(), port.name()), port);
                }
            }
            for (var edge : definition.edges()) {
                assertThat(ports.get(edge.source()).direction()).isEqualTo(PortDirection.OUTPUT);
                assertThat(ports.get(edge.target()).direction()).isEqualTo(PortDirection.INPUT);
                assertThat(ports.get(edge.source()).type()).isEqualTo(ports.get(edge.target()).type());
            }
            definition.inputs().forEach(input -> assertThat(ports.get(input.target()).type()).isEqualTo(input.type()));
            definition.results().forEach(result -> assertThat(ports.get(result.source()).type()).isEqualTo(result.type()));
        }
    }

    @Test
    void missingJoinBindingPointsToTheInputNamedByTheCatalogue() throws Exception {
        var catalogue = mapper.readValue(get("/catalogue"), EditorCatalogue.Snapshot.class);
        var join = catalogue.plugins().stream().filter(p -> p.id().equals(JOIN.id().value())).findFirst().orElseThrow();
        var inputs = join.ports().stream().filter(p -> p.direction() == PortDirection.INPUT).toList();
        assertThat(inputs).extracting(PortDefinition::name).containsExactly("ndvi", "ndwi", "profile");
        var graph = branching();
        for (var input : inputs) {
            var target = new PortReference("collect", input.name());
            var edges = graph.edges().stream().filter(edge -> !edge.target().equals(target)).toList();
            var edit = new PipelineDefinition(id, 1, graph.name(), graph.parameters(), graph.stages(),
                    edges, graph.inputs(), graph.results());
            var report = post("/pipelines/validate", edit, 200);
            assertThat(report.at("/issues/0/code").asString()).isEqualTo("MISSING_BINDING");
            assertThat(report.at("/issues/0/location").asString()).isEqualTo("stages/collect/ports/" + input.name());
        }
    }

    @Test
    void rejectedExamplesKeepTheirOrderedIssueCodesAndLocations() throws Exception {
        for (var example : fixture("rejected-pipelines.json")) {
            var report = post("/pipelines/validate", example.get("definition"), 200);
            assertThat(report.get("valid").asBoolean()).isFalse();
            var expected = example.get("issues");
            var actual = report.get("issues");
            assertThat(actual.size()).isEqualTo(expected.size());
            for (int i = 0; i < expected.size(); i++) {
                assertThat(actual.get(i).get("code")).isEqualTo(expected.get(i).get("code"));
                assertThat(actual.get(i).get("location")).isEqualTo(expected.get(i).get("location"));
            }
        }
    }

    private JsonNode fixture(String file) throws IOException {
        try (var input = getClass().getResourceAsStream("/fixtures/" + file)) {
            return mapper.readTree(input);
        }
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api" + path));
    }

    private String get(String path) throws Exception {
        var response = client.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response.body();
    }

    private JsonNode post(String path, Object body, int status) throws Exception {
        var request = request(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return mapper.readTree(response.body());
    }
}
