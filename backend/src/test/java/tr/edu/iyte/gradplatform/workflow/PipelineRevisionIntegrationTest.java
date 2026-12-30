package tr.edu.iyte.gradplatform.workflow;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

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
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.DataType;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class PipelineRevisionIntegrationTest {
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
    @Autowired
    private PipelineRevisionService service;
    @Autowired
    private TransactionTemplate transactions;
    @MockitoSpyBean
    private WorkflowValidator validator;

    private final HttpClient client = HttpClient.newHttpClient();
    private final String id = "test-" + UUID.randomUUID();
    private final String revisions = "/" + id + "/revisions";

    @AfterEach
    void cleanup() {
        client.close();
        jdbc.update("DELETE FROM pipeline_revision WHERE pipeline_id = ?", id);
    }

    @Test
    void createsAndLoadsExactRevisionsWithoutChangingEarlierDefinitions() throws Exception {
        var first = definition(1, "First");
        var created = post("", first);
        assertCreated(created, first);
        assertThat(post("", first).statusCode()).isEqualTo(409);

        var edit = ingestorOnly(1);
        var second = ingestorOnly(2);
        assertCreated(post(revisions, edit), second);
        assertThat(post(revisions, edit).statusCode()).isEqualTo(409);
        assertThat(post(revisions, definition(7, "Future base")).statusCode()).isEqualTo(409);
        assertThat(load(1)).isEqualTo(first);
        assertThat(load(2)).isEqualTo(second);
        assertThat(get(3).statusCode()).isEqualTo(404);
        assertThat(stored()).containsExactly(1L, 2L);
    }

    @Test
    void rejectsInvalidCreatesAndEditsWithTheTransientReportAndNoRevisionGap() throws Exception {
        var first = definition(1, "First");
        var invalid = new PipelineDefinition(id, 1, "Broken", Map.of(), first.stages(), List.of(),
                first.inputs(), first.results());
        var report = post("/validate", invalid);
        assertThat(report.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(report.body()).at("/issues/0/code").asString()).isEqualTo("MISSING_BINDING");
        var rejected = post("", invalid);
        assertThat(rejected.statusCode()).isEqualTo(422);
        assertThat(rejected.body()).isEqualTo(report.body());
        assertThat(stored()).isEmpty();

        assertCreated(post("", first), first);
        var rejectedEdit = post(revisions, invalid);
        assertThat(rejectedEdit.statusCode()).isEqualTo(422);
        assertThat(rejectedEdit.body()).isEqualTo(report.body());
        assertThat(stored()).containsExactly(1L);
        assertThat(load(1)).isEqualTo(first);
        assertCreated(post(revisions, definition(1, "Fixed")), definition(2, "Fixed"));
    }

    @Test
    void rejectsOversizedPipelineIdBeforeItReachesTheRevisionIndex() throws Exception {
        var first = definition(1, "First");
        var boundary = "a".repeat(255);
        var allowed = new PipelineDefinition(boundary, 1, first.name(), first.parameters(),
                first.stages(), first.edges(), first.inputs(), first.results());
        assertThat(mapper.readTree(post("/validate", allowed).body()).get("valid").asBoolean()).isTrue();

        for (var longId : List.of(boundary + "a", id.repeat(120))) {
            var invalid = new PipelineDefinition(longId, 1, first.name(), first.parameters(),
                    first.stages(), first.edges(), first.inputs(), first.results());
            var report = post("/validate", invalid);
            var rejected = post("", invalid);
            assertThat(rejected.statusCode()).isEqualTo(422);
            assertThat(rejected.body()).isEqualTo(report.body());
            var issue = mapper.readTree(report.body()).at("/issues/0");
            assertThat(issue.get("location").asString()).isEqualTo("id");
            assertThat(issue.get("code").asString()).isEqualTo("INVALID_ID");
        }
    }

    @Test
    void rejectsUnknownPipelinesMismatchedIdsAndInvalidRevisionNumbers() throws Exception {
        var first = definition(1, "First");
        assertThat(get(1).statusCode()).isEqualTo(404);
        assertThat(post(revisions, first).statusCode()).isEqualTo(404);
        assertThat(post("", definition(3, "Skipped")).statusCode()).isEqualTo(422);
        assertThat(stored()).isEmpty();
        assertCreated(post("", first), first);
        assertThat(post("/different/revisions", first).statusCode()).isEqualTo(422);
        assertThat(post(revisions, definition(0, "Missing base")).statusCode()).isEqualTo(422);
        assertThat(stored()).containsExactly(1L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.5", "\"1\"", "9223372036854775808", "null"})
    void malformedBaseCannotBeCoercedToTheCurrentRevision(String value) throws Exception {
        var first = definition(1, "First");
        assertCreated(post("", first), first);
        var body = mapper.writeValueAsString(first).replace("\"revision\":1", "\"revision\":" + value);
        var request = endpoint(revisions).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(400);
        assertThat(stored()).containsExactly(1L);
    }

    @Test
    void simultaneousEditorsWithTheSameBaseCannotOverwriteEachOther() throws Exception {
        var first = definition(1, "First");
        assertCreated(post("", first), first);
        // Both transactions have read revision 1 before either may insert revision 2.
        var ready = new CyclicBarrier(2);
        doAnswer(call -> {
            ready.await(10, TimeUnit.SECONDS);
            return call.callRealMethod();
        }).when(validator).validate(argThat(graph -> graph.revision() == 2));

        var left = client.sendAsync(request(revisions, definition(1, "Left")), HttpResponse.BodyHandlers.ofString());
        var right = client.sendAsync(request(revisions, definition(1, "Right")), HttpResponse.BodyHandlers.ofString());
        var a = left.get(20, TimeUnit.SECONDS);
        var b = right.get(20, TimeUnit.SECONDS);
        assertThat(List.of(a.statusCode(), b.statusCode())).containsExactlyInAnyOrder(201, 409);
        var winner = a.statusCode() == 201 ? definition(2, "Left") : definition(2, "Right");
        assertThat(stored()).containsExactly(1L, 2L);
        assertThat(load(1)).isEqualTo(first);
        assertThat(load(2)).isEqualTo(winner);
        assertCreated(post(revisions, definition(2, "Next")), definition(3, "Next"));
        assertThat(load(2)).isEqualTo(winner);
    }

    @Test
    void rollbackAfterInsertLeavesTheOriginalRevisionCurrent() {
        var first = service.create(definition(1, "Original"));
        transactions.executeWithoutResult(status -> {
            service.append(id, definition(1, "Uncommitted"));
            assertThat(stored()).containsExactly(1L, 2L);
            status.setRollbackOnly();
        });
        assertThat(stored()).containsExactly(1L);
        assertThat(service.load(id, 1)).isEqualTo(first);
    }

    private PipelineDefinition ingestorOnly(long revision) {
        var graph = PipelineFixtures.linear();
        var result = new PipelineResult("source", DataType.SOURCE_RASTER, graph.edges().getFirst().source());
        return new PipelineDefinition(id, revision, "İkinci", Map.of("label", "İzmir"),
                List.of(graph.stages().getFirst()), List.of(), graph.inputs(), List.of(result));
    }

    private PipelineDefinition definition(long revision, String name) {
        var graph = PipelineFixtures.linear();
        return new PipelineDefinition(id, revision, name, Map.of("scale", 1.0e20, "count", 2),
                graph.stages(), graph.edges(), graph.inputs(), graph.results());
    }

    private List<Long> stored() {
        return jdbc.queryForList("SELECT revision FROM pipeline_revision WHERE pipeline_id = ? ORDER BY revision",
                Long.class, id);
    }

    private void assertCreated(HttpResponse<String> response, PipelineDefinition expected) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(response.headers().firstValue("Location"))
                .contains("/api/pipelines" + revisions + "/" + expected.revision());
        assertThat(mapper.readValue(response.body(), PipelineDefinition.class)).isEqualTo(expected);
    }

    private HttpRequest.Builder endpoint(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/pipelines" + path))
                .timeout(Duration.ofSeconds(20));
    }

    private HttpRequest request(String path, PipelineDefinition definition) {
        return endpoint(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(definition))).build();
    }

    private HttpResponse<String> post(String path, PipelineDefinition definition) throws Exception {
        return client.send(request(path, definition), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(long revision) throws Exception {
        return client.send(endpoint(revisions + "/" + revision).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private PipelineDefinition load(long revision) throws Exception {
        var response = get(revision);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return mapper.readValue(response.body(), PipelineDefinition.class);
    }
}
