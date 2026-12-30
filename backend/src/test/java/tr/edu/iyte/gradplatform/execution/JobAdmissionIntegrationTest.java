package tr.edu.iyte.gradplatform.execution;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.workflow.*;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static tr.edu.iyte.gradplatform.model.DataType.UPLOADED_GEOTIFF;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "iyte.execution.workers=1", "iyte.execution.queue-capacity=1"
})
class JobAdmissionIntegrationTest {
    @TempDir static Path root;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", root::toString);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Config {
        @Bean BlockingPlugin blockingPlugin() { return new BlockingPlugin(); }
    }

    static class BlockingPlugin implements DataIngestor {
        final BlockingQueue<String> calls = new LinkedBlockingQueue<>();
        volatile CountDownLatch release;

        @Override
        public PluginDescriptor descriptor() {
            return new PluginDescriptor(new PluginId("blocking"), new PluginVersion("1.0.0"), "Block", "Test gate",
                    PluginCategory.DATA_INGESTOR, List.of(
                    new PortDefinition("image", PortDirection.INPUT, UPLOADED_GEOTIFF, true),
                    new PortDefinition("copy", PortDirection.OUTPUT, UPLOADED_GEOTIFF, true)),
                    Set.of(), new ParameterSchema(Map.of()));
        }

        @Override
        public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                                  ExecutionContext context) throws IOException {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            calls.add(Thread.currentThread().getName());
            try {
                if (!release.await(15, SECONDS)) {
                    throw new IOException("Test gate timed out");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
            return Map.of("copy", inputs.get("image"));
        }
    }

    @LocalServerPort int port;
    @Autowired BlockingPlugin plugin;
    @Autowired JobRunner runner;
    @Autowired ExecutionState state;
    @Autowired SubmissionBinder binder;
    @Autowired PipelineRevisionService revisions;
    @Autowired ArtifactService artifacts;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;

    private final HttpClient client = HttpClient.newHttpClient();
    private final String id = "admission-" + UUID.randomUUID();
    private ArtifactId upload;

    @BeforeEach
    void prepare() throws IOException {
        plugin.release = new CountDownLatch(1);
        plugin.calls.clear();
        var stage = new PipelineStage("block", PluginCategory.DATA_INGESTOR,
                new StageReference.Plugin(plugin.descriptor().id()), Map.of());
        revisions.create(new PipelineDefinition(id, 1, "Block worker", Map.of(), List.of(stage), List.of(),
                List.of(new PipelineInput("image", UPLOADED_GEOTIFF, new PortReference("block", "image"))),
                List.of(new PipelineResult("result", UPLOADED_GEOTIFF, new PortReference("block", "copy")))));
        try (var input = getClass().getResourceAsStream("/fixtures/green-red-nir.tif")) {
            upload = artifacts.publish(UPLOADED_GEOTIFF, "image/tiff", Map.of(), null, input::transferTo).artifactId();
        }
    }

    @AfterEach
    void cleanup() {
        plugin.release.countDown();
        client.close();
        for (var table : List.of("job_result", "stage_output", "execution_failure", "stage_execution")) {
            jdbc.update("DELETE FROM " + table + " e USING execution_job j, execution_snapshot s "
                    + "WHERE e.job_id = j.job_id AND j.snapshot_id = s.snapshot_id AND s.pipeline_id = ?", id);
        }
        jdbc.update("""
                DELETE FROM execution_job j USING execution_snapshot s
                WHERE j.snapshot_id = s.snapshot_id AND s.pipeline_id = ?
                """, id);
        jdbc.update("DELETE FROM execution_snapshot WHERE pipeline_id = ?", id);
        jdbc.update("DELETE FROM pipeline_revision WHERE pipeline_id = ?", id);
        jdbc.update("DELETE FROM artifact WHERE artifact_id = ?", upload.value());
    }

    @Test
    void returnsBeforeCompletionAndFailsExcessWorkDurably() throws Exception {
        var first = UUID.fromString(post(202).get("jobId").asString());
        assertThat(plugin.calls.poll(5, SECONDS)).startsWith("iyte-job-");
        assertThat(status(first)).isEqualTo("RUNNING");
        var waiting = UUID.fromString(post(202).get("jobId").asString());
        assertThat(status(waiting)).isEqualTo("QUEUED");

        var failure = post(503);
        var rejected = UUID.fromString(failure.get("jobId").asString());
        assertThat(failure.get("code").asString()).isEqualTo("EXECUTOR_ADMISSION_FAILED");
        assertThat(state.snapshot(rejected)).isPresent();
        assertThat(jdbc.queryForObject("""
                SELECT f.message FROM execution_job j JOIN execution_failure f USING (job_id)
                JOIN stage_execution e ON j.job_id = e.job_id
                WHERE j.job_id = ? AND j.state = 'FAILED' AND j.started_at IS NULL
                AND j.finished_at = f.occurred_at AND j.updated_at = j.finished_at
                AND f.code = 'EXECUTOR_ADMISSION_FAILED' AND f.stage_id IS NULL
                AND e.state = 'SKIPPED' AND e.skip_reason = f.code AND e.progress = 0
                AND e.started_at IS NULL AND e.finished_at = j.finished_at AND e.updated_at = e.finished_at
                """, String.class, rejected)).isEqualTo(failure.get("message").asString());
        var detail = get(rejected, 200);
        assertThat(detail.get("failure").get("code").asString()).isEqualTo("EXECUTOR_ADMISSION_FAILED");
        assertThat(detail.get("stages").get(0).get("skipReason").asString()).isEqualTo("EXECUTOR_ADMISSION_FAILED");
        runner.run(rejected);
        assertThat(plugin.calls).isEmpty();
        plugin.release.countDown();
        await().atMost(5, SECONDS).until(() -> status(waiting).equals("SUCCEEDED"));
        assertThat(status(first)).isEqualTo("SUCCEEDED");
        assertThat(status(rejected)).isEqualTo("FAILED");
        assertThat(plugin.calls).hasSize(1);
    }

    @Test
    void twoClaimantsReachExactlyOneInvocation() throws Exception {
        var binding = binder.bind(id, 1, Map.of("image", upload), Optional.empty());
        var job = state.create(binding, List.of("block"));
        var start = new CyclicBarrier(2);
        try (var racers = Executors.newFixedThreadPool(2)) {
            Callable<Void> claim = () -> {
                start.await(5, SECONDS);
                runner.run(job);
                return null;
            };
            var first = racers.submit(claim);
            var second = racers.submit(claim);
            try {
                assertThat(plugin.calls.poll(5, SECONDS)).isNotNull();
                assertThat(status(job)).isEqualTo("RUNNING");
                assertThat(state.failAdmission(job)).isFalse();
            } finally {
                plugin.release.countDown();
            }
            first.get(5, SECONDS);
            second.get(5, SECONDS);
        }
        assertThat(plugin.calls).isEmpty();
        assertThat(status(job)).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("""
                SELECT started_at <= finished_at AND finished_at = updated_at
                FROM execution_job WHERE job_id = ?
                """, Boolean.class, job)).isTrue();
    }

    @Test
    void pollsQueuedRunningAndTerminalStatesWithoutRegressingProgress() throws Exception {
        var binding = binder.bind(id, 1, Map.of("image", upload), Optional.empty());
        var job = state.create(binding, List.of("block"));
        var queued = get(job, 200);
        assertThat(queued.get("state").asString()).isEqualTo("QUEUED");
        assertThat(queued.get("progress").asInt()).isZero();
        var claim = new ExecutionState.Claim(job);
        assertThat(state.claim(claim)).isTrue();
        state.startStage(job, "block", List.of(), Map.of());
        assertThat(get(job, 200).get("progress").asInt()).isZero();
        state.reportProgress(job, "block", 99);
        var running = get(job, 200);
        assertThat(running.get("progress").asInt()).isEqualTo(99);
        state.reportProgress(job, "block", 50);
        state.reportProgress(job, "block", 99);
        assertThat(get(job, 200)).isEqualTo(running);
        state.recordFailure(claim, binding, FailureCode.PLUGIN_EXECUTION_FAILED);
        var failed = get(job, 200);
        assertThat(failed.get("progress").asInt()).isEqualTo(99);
        assertThat(failed.get("state").asString()).isEqualTo("FAILED");
        assertThat(get(job, 200)).isEqualTo(failed);
    }

    @Test
    void unknownJobReturnsNotFound() throws Exception {
        get(UUID.randomUUID(), 404);
    }

    private JsonNode get(UUID job, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/jobs/" + job))
                .timeout(Duration.ofSeconds(5)).GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expected);
        return json.readTree(response.body());
    }

    private String status(UUID job) {
        return jdbc.queryForObject("SELECT state FROM execution_job WHERE job_id = ?", String.class, job);
    }

    private JsonNode post(int expected) throws Exception {
        var body = Map.of("pipelineId", id, "revision", 1, "inputs", Map.of("image", upload.value()));
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/jobs"))
                .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expected);
        return json.readTree(response.body());
    }
}
