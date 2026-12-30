package tr.edu.iyte.gradplatform.execution;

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
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.ArtifactService;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.workflow.PipelineDefinition;
import tr.edu.iyte.gradplatform.workflow.PipelineRevisionService;
import tr.edu.iyte.gradplatform.workflow.TestAnalysisTools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
@Import(TestAnalysisTools.class)
class SubmissionIntegrationTest {
    @TempDir static Path root;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", root::toString);
    }

    @LocalServerPort int port;
    @Autowired PipelineRevisionService revisions;
    @Autowired ExecutionState state;
    @Autowired ArtifactService artifacts;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @MockitoSpyBean ExecutionStateRepository repository;
    @MockitoBean JobExecutor executor;

    private final HttpClient client = HttpClient.newHttpClient();
    private final String id = "submission-" + UUID.randomUUID();
    private UUID upload;

    @BeforeEach
    void prepare() throws IOException {
        try (var input = getClass().getResourceAsStream("/fixtures/green-red-nir.tif");
             var graph = getClass().getResourceAsStream("/fixtures/branching-pipeline.json")) {
            upload = artifacts.publish(DataType.UPLOADED_GEOTIFF, "image/tiff", Map.of(), null,
                    input::transferTo).artifactId().value();
            var base = json.readValue(graph, PipelineDefinition.class);
            revisions.create(new PipelineDefinition(id, 1, base.name(), base.parameters(), base.stages(),
                    base.edges(), base.inputs(), base.results()));
            revisions.append(id, new PipelineDefinition(id, 1, "Reordered", base.parameters(),
                    base.stages().reversed(), base.edges().reversed(), base.inputs(), base.results()));
        }
    }

    @AfterEach
    void cleanup() {
        client.close();
        jdbc.update("""
                DELETE FROM execution_failure f USING execution_job j, execution_snapshot s
                WHERE f.job_id = j.job_id AND j.snapshot_id = s.snapshot_id AND s.pipeline_id = ?
                """, id);
        jdbc.update("""
                DELETE FROM stage_execution e USING execution_job j, execution_snapshot s
                WHERE e.job_id = j.job_id AND j.snapshot_id = s.snapshot_id AND s.pipeline_id = ?
                """, id);
        jdbc.update("""
                DELETE FROM execution_job j USING execution_snapshot s
                WHERE j.snapshot_id = s.snapshot_id AND s.pipeline_id = ?
                """, id);
        jdbc.update("DELETE FROM execution_snapshot WHERE pipeline_id = ?", id);
        jdbc.update("DELETE FROM pipeline_revision WHERE pipeline_id = ?", id);
        jdbc.update("DELETE FROM artifact WHERE artifact_id = ?", upload);
    }

    @Test
    void acceptsExactRevisionsAndCommitsTheSamePlanRegardlessOfDeclarationOrder() throws Exception {
        var first = submit(request());
        var explicit = request();
        explicit.put("revision", 2);
        explicit.put("provider", "mock-engine");
        var second = submit(explicit);
        assertThat(second).isNotEqualTo(first);
        for (var job : List.of(first, second)) {
            verify(executor).admit(job);
            var binding = state.snapshot(job).orElseThrow().binding();
            assertThat(binding.definition()).isEqualTo(revisions.load(id, job.equals(first) ? 1 : 2));
            assertThat(binding.inputs().get("image").artifactId().value()).isEqualTo(upload);
            assertThat(binding.engine().orElseThrow().selection()).isEqualTo(job.equals(first)
                    ? ProcessingEngineResolver.Selection.DEFAULT : ProcessingEngineResolver.Selection.EXPLICIT);
            assertThat(jdbc.queryForObject("SELECT state FROM execution_job WHERE job_id = ?", String.class, job))
                    .isEqualTo("QUEUED");
            assertThat(jdbc.queryForList("""
                    SELECT stage_id FROM stage_execution WHERE job_id = ? AND state = 'PENDING' AND progress = 0
                    ORDER BY plan_position
                    """, String.class, job)).containsExactly("ingest", "prepare", "pixel", "vegetation", "water", "collect");
        }
        assertThat(counts()).isEqualTo(new Counts(2, 2, 12));
    }

    @Test
    void rejectsInvalidSavedGraphAndBindingFailuresWithoutAnyExecutionRows() throws Exception {
        var missing = request();
        missing.put("revision", 3);
        reject(missing, 422, "REVISION_NOT_FOUND");
        var badInput = request();
        badInput.put("inputs", Map.of("image", UUID.randomUUID()));
        reject(badInput, 422, "ARTIFACT_NOT_FOUND");
        badInput.put("inputs", Map.of());
        reject(badInput, 422, "MISSING_INPUT");
        var unknown = request();
        unknown.put("provider", "unknown");
        reject(unknown, 422, "UNKNOWN_PROVIDER");

        // Simulate a historical revision whose plugin is no longer registered.
        jdbc.update("""
                UPDATE pipeline_revision SET definition = replace(definition::text,
                    'generic-geotiff-ingestor', 'removed-ingestor')::json
                WHERE pipeline_id = ? AND revision = 1
                """, id);
        reject(request(), 422, "MISSING_PLUGIN");
    }

    @Test
    void rejectsMalformedRequestsWithoutSilentlyDefaultingOrTruncating() throws Exception {
        for (var change : Map.<String, Object>of("revision", 1.5, "provider", " ", "pipelineId", 123,
                "inputs", Map.of("image", "invalid"), "plan", List.of("collect")).entrySet()) {
            var malformed = request();
            malformed.put(change.getKey(), change.getValue());
            reject(malformed, 400, "MALFORMED_SUBMISSION");
        }
        var malformed = request();
        malformed.put("pipelineId", id + '\0');
        reject(malformed, 400, "MALFORMED_SUBMISSION");
        malformed = request();
        malformed.put("provider", true);
        reject(malformed, 400, "MALFORMED_SUBMISSION");
    }

    @Test
    void rollsBackEvenAfterAllThreeInsertsHaveRun() throws Exception {
        var beforeFailure = new AtomicReference<Counts>();
        doAnswer(invocation -> {
            invocation.callRealMethod();
            beforeFailure.set(counts());
            throw new IllegalStateException("Injected failure after stage insertion");
        }).when(repository).insertJob(any(), any(), anyList());
        post(request(), 500);
        verifyNoInteractions(executor);
        assertThat(beforeFailure.get()).isEqualTo(new Counts(1, 1, 6));
        assertThat(counts()).isEqualTo(new Counts(0, 0, 0));
    }

    @Test
    void unexpectedSchedulingErrorReturnsOnlyThePersistedFailure() throws Exception {
        doThrow(new IllegalStateException("private scheduler detail")).when(executor).admit(any());
        var response = post(request(), 503);
        var job = UUID.fromString(response.get("jobId").asString());
        assertThat(response.get("code").asString()).isEqualTo("EXECUTOR_ADMISSION_FAILED");
        assertThat(response.toString()).doesNotContain("private scheduler detail");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM execution_job j JOIN stage_execution e USING (job_id)
                JOIN execution_failure f USING (job_id)
                WHERE j.job_id = ? AND j.state = 'FAILED' AND e.state = 'SKIPPED'
                AND f.code = 'EXECUTOR_ADMISSION_FAILED' AND e.skip_reason = f.code
                """, Integer.class, job)).isEqualTo(6);
    }

    private record Counts(int snapshots, int jobs, int stages) {}

    private Counts counts() {
        return jdbc.queryForObject("""
                SELECT count(DISTINCT s.snapshot_id), count(DISTINCT j.job_id), count(e.stage_id)
                FROM execution_snapshot s LEFT JOIN execution_job j USING (snapshot_id)
                LEFT JOIN stage_execution e USING (job_id) WHERE s.pipeline_id = ?
                """, (rs, row) -> new Counts(rs.getInt(1), rs.getInt(2), rs.getInt(3)), id);
    }

    private Map<String, Object> request() {
        return new HashMap<>(Map.of("pipelineId", id, "revision", 1, "inputs", Map.of("image", upload)));
    }

    private UUID submit(Map<String, Object> body) throws Exception {
        return UUID.fromString(post(body, 202).get("jobId").asString());
    }

    private void reject(Map<String, Object> body, int status, String code) throws Exception {
        var report = post(body, status);
        verifyNoInteractions(executor);
        assertThat(report.get("valid").asBoolean()).isFalse();
        assertThat(report.at("/issues/0/code").asString()).isEqualTo(code);
        assertThat(counts()).isEqualTo(new Counts(0, 0, 0));
    }

    private JsonNode post(Map<String, Object> body, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/jobs"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return json.readTree(response.body());
    }
}
