package tr.edu.iyte.gradplatform.workspace;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.ArtifactService;
import tr.edu.iyte.gradplatform.artifact.ProductRegion;

import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.ProductMetadata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.anyList;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class ProjectSourceLockIntegrationTest {
    @TempDir static Path root;
    @LocalServerPort int port;
    @Autowired LibraryRepository library;
    @Autowired ArtifactService artifacts;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired ProjectService projects;
    @Autowired UploadRemoval removal;
    @MockitoSpyBean ProjectRepository repository;

    private final UUID request = UUID.randomUUID();
    private final List<UUID> items = new ArrayList<>();
    private final HttpClient client = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", root::toString);
    }

    @AfterEach
    void clean() {
        client.close();
        created().forEach(projects::delete);
        items.forEach(removal::delete);
    }

    private List<UUID> created() {
        return jdbc.queryForList("SELECT project_id FROM workspace_project WHERE client_request_id=?", UUID.class, request);
    }

    private UUID ready(String date) throws Exception {
        var upload = artifacts.publish(DataType.UPLOADED_PRODUCT, "application/zip", Map.of(), null, out -> out.write(1));
        var item = UUID.randomUUID();
        items.add(item);
        library.pending(item, upload.artifactId().value(), UUID.randomUUID(), "test.zip");
        var time = Instant.parse(date + "T10:00:00Z");
        // Synthetic inspection rows exercise catalogue locking without reading an archive.
        var grid = new ProductMetadata.Grid(10, 32635, List.of(465320, 10, 0, 4244420, 0, -10),
                600, 600, 0, List.of());
        library.ready(item, new ProductMetadata(1, "S2-" + date, "tile", "test", time, time, "test", "B04",
                Map.of(), List.of(grid), Map.of()));
        return item;
    }

    private CompletableFuture<HttpResponse<String>> create(UUID earlier, UUID later) {
        var command = new ProjectService.Create("Paired", null, null, request, "ADVANCED", List.of(),
                new ProductRegion(32635, 467320, 4240420, 469320, 4242420), List.of(
                new ProjectService.DatedInput("before", later), new ProjectService.DatedInput("after", earlier)));
        return client.sendAsync(HttpRequest.newBuilder(url("projects")).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(command))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private CompletableFuture<HttpResponse<String>> delete(UUID item) {
        return client.sendAsync(HttpRequest.newBuilder(url("library/" + item)).DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private URI url(String path) {
        return URI.create("http://127.0.0.1:" + port + "/api/" + path);
    }

    @Test
    void deletionAfterInspectionButBeforeLockingReturnsAnActionableErrorAndLeavesNoProject() throws Exception {
        var earlier = ready("2025-03-01");
        var later = ready("2025-03-11");
        var inspected = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            inspected.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(repository).lockSources(anyList());
        var pending = create(earlier, later);
        try {
            assertThat(inspected.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(delete(later).get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        } finally {
            release.countDown();
        }
        var response = pending.get(5, TimeUnit.SECONDS);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
        assertThat(json.readTree(response.body()).path("code").asString()).isEqualTo("INVALID_INPUT");
        assertThat(created()).isEmpty();
    }

    @Test
    void deletionWaitsForBothSourcesOfTheReversedPairAndThenReportsAConflict() throws Exception {
        var earlier = ready("2025-03-01");
        var later = ready("2025-03-11");
        var locked = new CompletableFuture<Integer>();
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            call.callRealMethod();
            locked.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
            assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(repository).lockSources(anyList());
        var pending = create(earlier, later);
        var pid = locked.get(5, TimeUnit.SECONDS);
        var first = delete(earlier);
        var second = delete(later);
        try {
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity WHERE ?=ANY(pg_blocking_pids(pid))
                    """, Integer.class, pid)).isEqualTo(2));
        } finally {
            release.countDown();
        }
        var response = pending.get(5, TimeUnit.SECONDS);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        for (var deletion : List.of(first, second)) {
            var conflict = deletion.get(5, TimeUnit.SECONDS);
            assertThat(conflict.statusCode()).as(conflict.body()).isEqualTo(409);
            assertThat(json.readTree(conflict.body()).path("code").asString()).isEqualTo("UPLOAD_IN_USE");
        }
        assertThat(created()).hasSize(1);
        assertThat(jdbc.queryForList("""
                SELECT item_id FROM draft_input d JOIN library_item l ON l.upload_id=d.artifact_id
                WHERE d.project_id=? ORDER BY d.stage_id DESC
                """, UUID.class, created().getFirst())).containsExactly(earlier, later);
    }
}
