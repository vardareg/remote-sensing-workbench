package tr.edu.iyte.gradplatform.workflow;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.DataType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class PipelineApiTest {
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
    @MockitoSpyBean
    private DataSource dataSource;

    private final PipelineDefinition graph = PipelineFixtures.linear();

    @BeforeEach
    void ignoreStartupMigrations() {
        clearInvocations(dataSource);
    }

    @AfterEach
    void validationNeverAcquiresADatabaseConnectionOrPublishesFiles() throws Exception {
        verify(dataSource, never()).getConnection();
        verify(dataSource, never()).getConnection(any(), any());
        try (var paths = Files.walk(root)) {
            assertThat(paths.filter(Files::isRegularFile)).isEmpty();
        }
    }

    @Test
    void acceptsTransientGraphWithoutUploadOrProvider() throws Exception {
        String body;
        try (var fixture = getClass().getResourceAsStream("/fixtures/linear-pipeline.json")) {
            body = new String(fixture.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(mapper.readValue(body, PipelineDefinition.class)).isEqualTo(graph);
        var report = repeat(body, 200);
        assertThat(report).isEqualTo(mapper.readTree("""
                {"valid":true,"issues":[]}
                """));
    }

    @Test
    void reportsIndependentProblemsInStableOrderWithoutInventingDownstreamIssues() throws Exception {
        var ingest = graph.stages().getFirst();
        var badStage = new PipelineStage(ingest.id(), ingest.category(), ingest.reference(), Map.of("z/~", 1, "a", 2));
        var invalid = new PipelineDefinition(graph.id(), graph.revision(), graph.name(), Map.of(),
                List.of(badStage, graph.stages().getLast()),
                List.of(new PipelineEdge("broken", new PortReference("ingest", "absent"),
                        new PortReference("prepare", "sourceRaster"))),
                List.of(new PipelineInput("image", DataType.DERIVED_RASTER, graph.inputs().getFirst().target())),
                List.of(new PipelineResult("prepared", DataType.RESULT_BUNDLE, graph.results().getFirst().source())));
        var report = repeat(mapper.writeValueAsString(invalid), 200);
        assertThat(report).isEqualTo(mapper.readTree("""
                {"valid":false,"issues":[
                  {"code":"INVALID_PARAMETER","location":"stages/ingest/parameters/a","message":"Unknown parameter: a"},
                  {"code":"INVALID_PARAMETER","location":"stages/ingest/parameters/z~1~0","message":"Unknown parameter: z/~"},
                  {"code":"TYPE_MISMATCH","location":"inputs/image","message":"Cannot bind DERIVED_RASTER to UPLOADED_GEOTIFF"},
                  {"code":"UNKNOWN_PORT","location":"edges/broken/source","message":"Unknown port absent"},
                  {"code":"TYPE_MISMATCH","location":"results/prepared","message":"Cannot bind PREPARED_RASTER to RESULT_BUNDLE"}
                ]}
                """));
    }

    @Test
    void reportsAnActuallyMissingBindingAtItsStagePort() throws Exception {
        var missing = new PipelineDefinition(graph.id(), graph.revision(), graph.name(), Map.of(),
                graph.stages(), List.of(), graph.inputs(), graph.results());
        var report = repeat(mapper.writeValueAsString(missing), 200);
        assertThat(report.at("/valid").asBoolean()).isFalse();
        assertThat(report.at("/issues/0/code").asString()).isEqualTo("MISSING_BINDING");
        assertThat(report.at("/issues/0/location").asString()).isEqualTo("stages/prepare/ports/sourceRaster");
        assertThat(report.at("/issues/1/code").asString()).isEqualTo("UNUSED_STAGE");
        assertThat(report.at("/issues/2/code").asString()).isEqualTo("UNREACHABLE_STAGE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ingest", "prepare"})
    void unknownStageDoesNotImplyMissingBindingsOrDisconnectedPaths(String stage) throws Exception {
        var edge = graph.edges().getFirst();
        var bad = new PortReference("absent", "sourceRaster");
        var broken = stage.equals("ingest") ? new PipelineEdge("broken", bad, edge.target())
                : new PipelineEdge("broken", edge.source(), bad);
        var invalid = new PipelineDefinition(graph.id(), graph.revision(), graph.name(), Map.of(),
                graph.stages(), List.of(broken), graph.inputs(), graph.results());
        var report = repeat(mapper.writeValueAsString(invalid), 200);
        assertThat(report.get("issues").size()).isOne();
        assertThat(report.at("/issues/0/code").asString()).isEqualTo("UNKNOWN_STAGE");
    }

    @Test
    void badEndpointDoesNotCreateACycleOrDuplicateBindingOrHideAnIndependentMissingPort() throws Exception {
        var broken = new PipelineEdge("broken", new PortReference("prepare", "absent"),
                graph.edges().getFirst().target());
        var invalid = new PipelineDefinition(graph.id(), graph.revision(), graph.name(), Map.of(),
                graph.stages(), List.of(graph.edges().getFirst(), broken), List.of(), graph.results());
        var report = repeat(mapper.writeValueAsString(invalid), 200);
        assertThat(report.get("issues").size()).isEqualTo(3);
        assertThat(report.at("/issues/0/code").asString()).isEqualTo("NO_INPUTS");
        assertThat(report.at("/issues/1/code").asString()).isEqualTo("UNKNOWN_PORT");
        assertThat(report.at("/issues/2/location").asString()).isEqualTo("stages/ingest/ports/upload");
    }

    @Test
    void unknownTargetPortReportsOnlyTheOriginalProblem() throws Exception {
        var broken = new PipelineEdge("broken", graph.edges().getFirst().source(), new PortReference("prepare", "typo"));
        var invalid = new PipelineDefinition(graph.id(), graph.revision(), graph.name(), Map.of(),
                graph.stages(), List.of(broken), graph.inputs(), graph.results());
        var report = repeat(mapper.writeValueAsString(invalid), 200);
        assertThat(report.get("issues").size()).isOne();
        assertThat(report.at("/issues/0/location").asString()).isEqualTo("edges/broken/target");
    }

    @Test
    void malformedRequestsReturnStableClientErrorsWithoutDecoderDetails() throws Exception {
        var unsupported = mapper.writeValueAsString(graph).replace("\"edges\":[{", "\"edges\":[{\"condition\":true,");
        for (var body : List.of("{", "{}", unsupported)) {
            assertThat(repeat(body, 400)).isEqualTo(mapper.readTree("""
                    {"valid":false,"issues":[{"code":"MALFORMED_DEFINITION","location":"body",
                    "message":"Expected a JSON pipeline definition with supported fields and value types"}]}
                    """));
        }
    }

    private JsonNode repeat(String body, int status) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/pipelines/validate"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try (var client = HttpClient.newHttpClient()) {
            var first = client.send(request, HttpResponse.BodyHandlers.ofString());
            var second = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(first.statusCode()).as(first.body()).isEqualTo(status);
            assertThat(second.statusCode()).isEqualTo(status);
            assertThat(second.body()).isEqualTo(first.body());
            return mapper.readTree(first.body());
        }
    }
}
