package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.analysis.InteractiveAnalysisService;
import tr.edu.iyte.gradplatform.execution.JobPollingRepository;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;
import tr.edu.iyte.gradplatform.workspace.*;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;
import static tr.edu.iyte.gradplatform.model.DataType.*;

@SpringBootTest(properties = "logging.level.tr.edu.iyte.gradplatform.artifact.PayloadDigest=DEBUG")
class ProfilePublicationIntegrationTest {
    private static final Path root = Path.of("target", "profile-" + UUID.randomUUID()).toAbsolutePath();

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", root::toString);
    }

    @Autowired ArtifactService artifacts;
    @Autowired InteractiveAnalysisService analysis;
    @Autowired RasterCoordinates coordinates;
    @Autowired ResultService results;
    @Autowired LibraryService library;
    @Autowired ProjectService projects;
    @Autowired ProjectRunService runs;
    @Autowired JobPollingRepository polling;
    @Autowired UploadRemoval removal;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @MockitoSpyBean LocalArtifactStore store;
    @MockitoSpyBean ArtifactRepository repository;

    private final List<UUID> projectIds = new ArrayList<>();
    private UUID item;
    private ArtifactId largeRaster;

    @AfterEach
    void clean() {
        projectIds.forEach(projects::delete);
        if (item != null) removal.delete(item);
        if (largeRaster != null) {
            jdbc.update("DELETE FROM artifact WHERE metadata->>'preparedRasterId'=?", largeRaster.value().toString());
            jdbc.update("DELETE FROM artifact WHERE preview_of=?", largeRaster.value());
            jdbc.update("DELETE FROM artifact WHERE artifact_id=?", largeRaster.value());
        }
    }

    @Test
    void everyProfileUsesOneVerifiedHandleAndClosesItOnSuccessOrFailure() throws Exception {
        var grid = new RasterMetadata(600, 600, List.of("red", "NIR", "green"), -1e10,
                32635, 465320, 4238420, 471320, 4244420);
        var prepared = artifacts.publish(PREPARED_RASTER, "image/tiff", Map.of(), grid, out -> {
            out.write(WindowTiff.header(grid));
            var line = WindowTiff.row(grid);
            for (int y = 0; y < grid.height(); y++) {
                line.clear();
                for (int x = 0; x < grid.width(); x++) line.putDouble(x).putDouble(y).putDouble(0.1968);
                out.write(line.array());
            }
        });
        assertThat(prepared.sizeBytes()).isEqualTo(8_648_192);
        largeRaster = prepared.artifactId();
        var point = coordinates.centre(grid, 110, 302);
        var handles = new ArrayList<SeekableByteChannel>();
        doAnswer(call -> {
            var channel = (SeekableByteChannel) call.callRealMethod();
            handles.add(channel);
            return channel;
        }).when(store).open(eq(largeRaster), anyString());

        for (int i = 1; i <= 2; i++) {
            var profile = analysis.spectralProfile(largeRaster, point.longitude(), point.latitude());
            var body = json.readTree(results.profile(profile.artifactId()));
            assertThat(body.at("/pixel/column").asInt()).isEqualTo(110);
            assertThat(body.at("/pixel/row").asInt()).isEqualTo(302);
            assertThat(body.at("/bands/0/value").asDouble()).isEqualTo(110.0);
            assertThat(body.at("/bands/1/value").asDouble()).isEqualTo(302.0);
            assertThat(body.at("/bands/2/value").asDouble()).isEqualTo(0.1968);
            assertThat(handles).hasSize(i).allMatch(handle -> !handle.isOpen());
        }
        assertThatThrownBy(() -> analysis.spectralProfile(largeRaster, 181, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(handles).hasSize(3).allMatch(handle -> !handle.isOpen());

        var file = root.resolve("objects").resolve(largeRaster.value().toString());
        try (var channel = Files.newByteChannel(file, StandardOpenOption.WRITE)) {
            channel.position(8192);
            channel.write(ByteBuffer.wrap(new byte[]{1})); // Outside the requested pixel, same file length.
        }
        assertThatThrownBy(() -> analysis.spectralProfile(largeRaster, point.longitude(), point.latitude()))
                .isInstanceOf(ArtifactAccessException.class).hasMessageContaining("DIGEST_MISMATCH");
        assertThat(handles).hasSize(4).allMatch(handle -> !handle.isOpen());
        Files.delete(file);
        assertThatThrownBy(() -> analysis.spectralProfile(largeRaster, point.longitude(), point.latitude()))
                .isInstanceOf(ArtifactAccessException.class).hasMessageContaining("MISSING_PAYLOAD");
        assertThat(profileCount(largeRaster)).isEqualTo(2);
    }

    @Test
    void aRolledBackProfileDoesNotLeaveAnUnreferencedObject() throws Exception {
        var prepared = prepared(project());
        List<Path> before;
        try (var objects = Files.list(root.resolve("objects"))) {
            before = objects.toList();
        }
        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("Simulated failure after profile insert");
        }).when(repository).insert(argThat(entry -> entry.reference().type() == SPECTRAL_PROFILE));

        assertThatThrownBy(() -> analysis.spectralProfile(prepared, 26.625, 38.32))
                .isInstanceOf(ArtifactPublicationException.class)
                .hasRootCauseMessage("Simulated failure after profile insert");
        assertThat(profileCount(prepared)).isZero();
        assertThat(root.resolve(".staging")).isEmptyDirectory();
        try (var objects = Files.list(root.resolve("objects"))) {
            assertThat(objects.toList()).containsExactlyInAnyOrderElementsOf(before);
        }
    }

    @Test
    void aSlowReadDoesNotHoldUpDeletionAndCannotPublishAfterItsSourceWasRemoved() throws Exception {
        var producer = project();
        var prepared = prepared(producer);
        var unrelated = project();
        List<Path> before;
        try (var objects = Files.list(root.resolve("objects"))) {
            before = objects.toList();
        }
        var reading = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        doAnswer(call -> {
            var channel = (SeekableByteChannel) call.callRealMethod();
            reading.countDown();
            assertThat(resume.await(15, TimeUnit.SECONDS)).isTrue();
            return channel;
        }).when(store).open(eq(prepared), anyString());

        try (var pool = Executors.newFixedThreadPool(2)) {
            var pending = pool.submit(() -> analysis.spectralProfile(prepared, 26.625, 38.32));
            try {
                assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
                pool.submit(() -> projects.delete(unrelated)).get(5, TimeUnit.SECONDS);
                pool.submit(() -> projects.delete(producer)).get(5, TimeUnit.SECONDS);
            } finally {
                resume.countDown();
            }
            assertThatThrownBy(() -> pending.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ArtifactAccessException.class).hasRootCauseMessage("Artifact access failed: NOT_FOUND");
        }
        assertThat(profileCount(prepared)).isZero();
        assertThat(root.resolve(".staging")).isEmptyDirectory();
        try (var objects = Files.list(root.resolve("objects"))) {
            assertThat(objects.toList()).isSubsetOf(before);
        }
    }

    @Test
    void collectionWaitsForTheProfileAndDependencyThenRetainsBothForASharedSource() throws Exception {
        var producer = project();
        var prepared = prepared(producer);
        var peer = project();
        jdbc.update("INSERT INTO draft_input VALUES (?, 'external', 'raster', ?)", peer, prepared.value());
        var locked = new CompletableFuture<Integer>();
        var resume = new CountDownLatch(1);
        doAnswer(call -> {
            call.callRealMethod();
            locked.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
            assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(repository).lockPrepared(prepared);

        try (var pool = Executors.newFixedThreadPool(2)) {
            var pending = pool.submit(() -> analysis.spectralProfile(prepared, 26.625, 38.32));
            var pid = locked.get(5, TimeUnit.SECONDS);
            var deletion = pool.submit(() -> projects.delete(producer));
            try {
                await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject("""
                        SELECT EXISTS (SELECT FROM pg_stat_activity WHERE ?=ANY(pg_blocking_pids(pid)))
                        """, Boolean.class, pid));
            } finally {
                resume.countDown();
            }
            var profile = pending.get(5, TimeUnit.SECONDS);
            deletion.get(5, TimeUnit.SECONDS);
            assertThat(jdbc.queryForList("SELECT source FROM analysis_dependency WHERE consumer=?", UUID.class,
                    profile.artifactId().value())).containsExactly(prepared.value());
            assertThat(results.profile(profile.artifactId())).isNotEmpty();
            projects.delete(peer);
            assertThat(profileCount(prepared)).isZero();
        }
    }

    private UUID project() throws IOException {
        if (item == null) {
            try (var input = getClass().getResourceAsStream("/fixtures/green-red-nir.tif")) {
                var upload = artifacts.publish(UPLOADED_GEOTIFF, "image/tiff", Map.of("originalFilename", "test.tif"),
                        null, input::transferTo);
                item = library.register(upload.artifactId().value()).detail().item().itemId();
            }
        }
        var project = projects.create(new ProjectService.Create("Profile", item, List.of("NDVI"), UUID.randomUUID()))
                .value().project().projectId();
        projectIds.add(project);
        return project;
    }

    private ArtifactId prepared(UUID project) throws IOException {
        var run = runs.submit(project, new ProjectRunService.Command(UUID.randomUUID(), 1L, null));
        await().atMost(Duration.ofSeconds(10)).until(() -> polling.find(run.jobId()).orElseThrow().state().equals("SUCCEEDED"));
        return new ArtifactId(jdbc.queryForObject("""
                SELECT artifact_id FROM stage_output JOIN artifact USING (artifact_id)
                WHERE job_id=? AND logical_type='PREPARED_RASTER'
                """, UUID.class, run.jobId()));
    }

    private int profileCount(ArtifactId raster) {
        return jdbc.queryForObject("SELECT count(*) FROM artifact WHERE metadata->>'preparedRasterId'=?",
                Integer.class, raster.value().toString());
    }
}
