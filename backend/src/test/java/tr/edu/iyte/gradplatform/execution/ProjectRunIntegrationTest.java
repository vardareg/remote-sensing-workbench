package tr.edu.iyte.gradplatform.execution;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.analysis.InteractiveAnalysisService;
import tr.edu.iyte.gradplatform.artifact.ArtifactService;
import tr.edu.iyte.gradplatform.workspace.*;
import tr.edu.iyte.gradplatform.workspace.ProjectRunService.Command;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class ProjectRunIntegrationTest {
    @TempDir static Path root;
    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", root::toString);
    }

    @Autowired ArtifactService artifacts;
    @Autowired InteractiveAnalysisService analysis;
    @Autowired LibraryService library;
    @Autowired ProjectService projects;
    @Autowired DraftService drafts;
    @Autowired ProjectRunService runs;
    @Autowired ExecutionState state;
    @Autowired JobRunner runner;
    @Autowired JobPollingRepository polling;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @MockitoBean JobExecutor executor;
    @LocalServerPort int port;
    private final HttpClient client = HttpClient.newHttpClient();
    private UUID id;
    private UUID upload;
    private UUID replacement;

    @BeforeEach
    void setup() throws Exception {
        var ref = artifacts.publish(DataType.UPLOADED_GEOTIFF, "image/tiff", Map.of("originalFilename", "one.tif"),
                null, out -> Files.copy(Path.of("src/test/resources/fixtures/green-red-nir.tif"), out));
        upload = ref.artifactId().value();
        var item = library.register(upload).detail().item();
        id = projects.create(new ProjectService.Create("Example", item.itemId(),
                List.of("NDVI", "NDWI"), UUID.randomUUID())).value().project().projectId();
    }

    @AfterEach
    void cleanup() {
        client.close();
        var outputs = jdbc.queryForList("""
                SELECT artifact_id FROM stage_output JOIN project_run USING(job_id) WHERE project_id=?
                """, UUID.class, id);
        for (String table : List.of("job_result", "stage_output", "execution_failure", "stage_execution")) {
            jdbc.update("DELETE FROM " + table + " WHERE job_id IN (SELECT job_id FROM project_run WHERE project_id=?)", id);
        }
        for (var output : outputs) {
            jdbc.update("DELETE FROM artifact WHERE preview_of=?", output);
            jdbc.update("DELETE FROM artifact WHERE artifact_id=?", output);
        }
        for (String table : List.of("project_run", "workspace_event", "draft_input", "workspace_draft", "workspace_project")) {
            jdbc.update("DELETE FROM " + table + " WHERE project_id=?", id);
        }
        jdbc.update("DELETE FROM execution_job WHERE snapshot_id IN (SELECT snapshot_id FROM execution_snapshot WHERE pipeline_id=?)", "p-" + id);
        jdbc.update("DELETE FROM execution_snapshot WHERE pipeline_id=?", "p-" + id);
        jdbc.update("DELETE FROM pipeline_revision WHERE pipeline_id=?", "p-" + id);
        if (replacement != null) jdbc.update("DELETE FROM artifact WHERE artifact_id=?", replacement);
        jdbc.update("DELETE FROM library_item WHERE upload_id=?", upload);
        jdbc.update("DELETE FROM artifact WHERE artifact_id=?", upload);
    }

    private JsonNode call(String method, String path, Object body, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/projects/" + id + path))
                .header("Content-Type", "application/json").method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), response.body());
        return json.readTree(response.body());
    }

    private Map<String,Object> edit() {
        var draft = drafts.get(id);
        return new HashMap<>(Map.of("expectedVersion", draft.draftVersion(), "schemaVersion", 1,
                "document", json.valueToTree(draft.document()).asObject(), "layout", draft.layout(),
                "inputBindings", draft.inputBindings()));
    }

    private JobDetails completed() throws Exception {
        var job = runs.submit(id, new Command(UUID.randomUUID(), 1L, null)).jobId();
        runner.run(job);
        var details = polling.find(job).orElseThrow();
        assertEquals("SUCCEEDED", details.state());
        return details;
    }

    private HttpResponse<byte[]> download(UUID project, UUID job, UUID layer) throws Exception {
        var uri = URI.create("http://127.0.0.1:" + port + "/api/projects/" + project
                + "/runs/" + job + "/layers/" + layer + "/geotiff");
        return client.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    void swappedJoinSurvivesDraftSaveButCheckAndRunIdentifyBothPortsWithoutPublishing() throws Exception {
        var graph = json.readTree(Files.readString(Path.of("src/test/resources/fixtures/required-plugins-pipeline.json")));
        graph.at("/stages/2/parameters").asObject().put("operation", "NDWI");
        graph.at("/stages/3/parameters").asObject().put("operation", "NDVI");
        var command = edit();
        command.put("document", graph);
        command.put("layout", Map.of());
        command.put("inputBindings", List.of(new DraftService.Input("ingest", "upload", upload)));
        var saved = call("PUT", "/draft", command, 200);
        assertEquals(graph.get("edges"), saved.at("/document/edges"));
        assertEquals(graph.get("stages"), saved.at("/document/stages"));
        var check = postPipeline("/validate");
        assertEquals(200, check.statusCode());
        var issues = json.readTree(check.body()).get("issues");
        assertEquals(2, issues.size());
        assertEquals("INDEX_MISMATCH", issues.at("/0/code").asString());
        assertEquals("stages/collect/ports/ndvi", issues.at("/0/location").asString());
        assertEquals("stages/collect/ports/ndwi", issues.at("/1/location").asString());
        var run = new Command(UUID.randomUUID(), saved.get("draftVersion").asLong(), null);
        assertEquals(issues, call("POST", "/runs", run, 422).get("issues"));
        assertEquals(saved, call("GET", "/draft", null, 200));
        for (var table : List.of("pipeline_revision", "execution_snapshot")) {
            assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE pipeline_id=?",
                    Integer.class, "p-" + id));
        }
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM project_run WHERE project_id=?", Integer.class, id));
        verifyNoInteractions(executor);
    }

    @Test
    void deletionRefusesActiveRunsThenRemovesHistoryAndReleasesTheLibraryInput() throws Exception {
        var first = completed();
        var prepared = first.stages().stream().flatMap(stage -> stage.outputs().values().stream())
                .filter(out -> out.type().equals("PREPARED_RASTER")).findFirst().orElseThrow().artifactId();
        var profile = analysis.spectralProfile(new ArtifactId(prepared), 26.625, 38.32).artifactId().value();
        assertTrue(Files.exists(root.resolve("objects").resolve(profile.toString())));
        var replay = runs.submit(id, new Command(UUID.randomUUID(), null, first.jobId())).jobId();
        assertEquals("PROJECT_CONFLICT", call("DELETE", "", null, 409).get("code").asString());
        runner.run(replay);
        var files = jdbc.queryForList("""
                SELECT storage_key FROM artifact WHERE artifact_id IN (SELECT artifact_id FROM stage_output WHERE job_id IN (?,?))
                   OR preview_of IN (SELECT artifact_id FROM stage_output WHERE job_id IN (?,?))
                """, String.class, first.jobId(), replay, first.jobId(), replay);
        assertFalse(files.isEmpty());
        var libraryId = library.byUpload(upload).item().itemId();
        call("DELETE", "", null, 200);
        call("DELETE", "", null, 200);
        call("GET", "", null, 404);
        assertFalse(Files.exists(root.resolve("objects").resolve(profile.toString())));
        for (var file : files) assertFalse(Files.exists(root.resolve("objects").resolve(file)), file);
        assertTrue(polling.find(first.jobId()).isEmpty());
        assertTrue(polling.find(replay).isEmpty());
        assertTrue(state.snapshot(first.jobId()).isEmpty());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM snapshot_upload WHERE upload_id=?", Integer.class, upload));
        assertEquals(upload, library.detail(libraryId).item().uploadId());
        assertTrue(Files.exists(root.resolve("objects").resolve(upload.toString())));
    }

    @Test
    void sharedIndexSurvivesWithItsPreviewUntilTheLastProjectIsDeleted() throws Exception {
        var first = completed();
        var keep = first.results().get("ndvi").artifactId();
        var discard = first.results().get("ndwi").artifactId();
        var preview = jdbc.queryForObject("SELECT storage_key FROM artifact WHERE preview_of=?", String.class, keep);
        var peer = projects.create(new ProjectService.Create("Second project", library.byUpload(upload).item().itemId(),
                List.of("NDVI"), UUID.randomUUID())).value().project().projectId();
        jdbc.update("INSERT INTO draft_input VALUES (?, 'external', 'index', ?)", peer, keep);
        try {
            call("DELETE", "", null, 200);
            assertTrue(Files.exists(root.resolve("objects").resolve(keep.toString())));
            assertTrue(Files.exists(root.resolve("objects").resolve(preview)));
            assertFalse(Files.exists(root.resolve("objects").resolve(discard.toString())));
        } finally {
            projects.delete(peer);
        }
        assertFalse(Files.exists(root.resolve("objects").resolve(keep.toString())));
        assertFalse(Files.exists(root.resolve("objects").resolve(preview)));
    }

    @Test
    void downloadsOnlyTheExactAnalysisLayerOfItsOriginalProjectRun() throws Exception {
        var first = completed();
        var second = completed();
        var layer = first.results().get("ndvi").artifactId();
        var bytes = Files.readAllBytes(root.resolve("objects").resolve(layer.toString()));
        var response = download(id, first.jobId(), layer);
        assertEquals(200, response.statusCode());
        assertArrayEquals(bytes, response.body());
        assertEquals("image/tiff", response.headers().firstValue("Content-Type").orElseThrow());
        assertEquals(bytes.length, response.headers().firstValueAsLong("Content-Length").orElseThrow());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("attachment; filename=\"NDVI-" + id + "-" + first.jobId() + "-" + layer + ".tif\"",
                response.headers().firstValue("Content-Disposition").orElseThrow());
        assertEquals(404, download(UUID.randomUUID(), first.jobId(), layer).statusCode());
        assertEquals(404, download(id, second.jobId(), layer).statusCode());
        assertEquals(404, download(id, first.jobId(), UUID.randomUUID()).statusCode());
        assertEquals(404, download(id, first.jobId(), upload).statusCode());
        for (var stage : first.stages()) {
            for (var output : stage.outputs().values()) {
                if (!output.type().equals("DERIVED_RASTER")) {
                    assertEquals(404, download(id, first.jobId(), output.artifactId()).statusCode());
                }
            }
        }
    }

    @Test
    void evenAPublishedIndexCannotBeDownloadedFromAnIncompleteOrFailedRun() throws Exception {
        var job = completed();
        var layer = job.results().get("ndvi").artifactId();
        // Retain the same published outputs so only the job state can block access.
        jdbc.update("UPDATE execution_job SET state='RUNNING', finished_at=null WHERE job_id=?", job.jobId());
        assertEquals(404, download(id, job.jobId(), layer).statusCode());
        jdbc.update("UPDATE execution_job SET state='FAILED', finished_at=updated_at WHERE job_id=?", job.jobId());
        assertEquals(404, download(id, job.jobId(), layer).statusCode());
    }

    @Test
    void exportSuitabilityTracksTheSavedPrecisionAndNeverTreatsZeroAsNoData() throws Exception {
        var run = completed();
        var layer = run.results().get("ndvi").artifactId();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/artifacts/" + layer)).build();
        jdbc.update("UPDATE artifact SET no_data=0 WHERE artifact_id=?", layer);
        assertEquals(404, download(id, run.jobId(), layer).statusCode());
        var invalid = json.readTree(client.send(request, HttpResponse.BodyHandlers.ofString()).body());
        assertFalse(invalid.path("numericGeoTiff").asBoolean(false));
        jdbc.update("UPDATE artifact SET no_data=-1e10 WHERE artifact_id=?", layer);
        assertEquals(404, download(id, run.jobId(), layer).statusCode());
        jdbc.update("UPDATE artifact SET no_data=-9999 WHERE artifact_id=?", layer);
        var valid = json.readTree(client.send(request, HttpResponse.BodyHandlers.ofString()).body());
        assertTrue(valid.path("numericGeoTiff").asBoolean(false));
        assertEquals(200, download(id, run.jobId(), layer).statusCode());
    }

    @Test
    void aRasterNeedsASuccessfulProducerAndMatchingNumericTiffMetadata() throws Exception {
        var run = completed();
        var layer = run.results().get("ndvi").artifactId();
        jdbc.update("UPDATE artifact SET media_type='image/png' WHERE artifact_id=?", layer);
        assertEquals(404, download(id, run.jobId(), layer).statusCode());
        jdbc.update("UPDATE artifact SET media_type='image/tiff', band_names=ARRAY['NDWI'] WHERE artifact_id=?", layer);
        assertEquals(404, download(id, run.jobId(), layer).statusCode());
        jdbc.update("UPDATE artifact SET band_names=ARRAY['NDVI'] WHERE artifact_id=?", layer);
        jdbc.update("""
                UPDATE stage_execution SET state='RUNNING', progress=99, finished_at=null
                WHERE job_id=? AND stage_id='ndvi'
                """, run.jobId());
        assertEquals(404, download(id, run.jobId(), layer).statusCode());
    }

    @Test
    void rejectsDamagedOrMissingBytesBeforeWritingAttachmentHeaders() throws Exception {
        var job = completed();
        var layer = job.results().get("ndwi").artifactId();
        var path = root.resolve("objects").resolve(layer.toString());
        var bytes = Files.readAllBytes(path);
        bytes[bytes.length - 1] ^= 1;
        Files.write(path, bytes);
        var corrupted = download(id, job.jobId(), layer);
        assertEquals(409, corrupted.statusCode());
        assertTrue(corrupted.headers().firstValue("Content-Disposition").isEmpty());
        assertFalse(new String(corrupted.body()).contains(root.toString()));
        Files.write(path, new byte[0]);
        assertEquals(409, download(id, job.jobId(), layer).statusCode());
        Files.delete(path);
        assertEquals(404, download(id, job.jobId(), layer).statusCode());
    }

    private HttpResponse<String> postPipeline(String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/pipelines" + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(drafts.get(id).document()))).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void directPipelineWritesCannotTakeOverProjectRevisions() throws Exception {
        var create = postPipeline("");
        assertEquals(409, create.statusCode());
        assertEquals("PROJECT_OWNED", json.readTree(create.body()).get("code").asString());
        var first = runs.submit(id, new Command(UUID.randomUUID(), 1L, null));
        var rejected = postPipeline("/" + first.pipelineId() + "/revisions");
        assertEquals(409, rejected.statusCode());
        assertEquals("PROJECT_OWNED", json.readTree(rejected.body()).get("code").asString());
        assertEquals(1, runs.submit(id, new Command(UUID.randomUUID(), 1L, null)).revision());
    }

    @Test
    void restoreRecoversAnAlreadyDivergedProjectWithoutOverwritingHistory() throws Exception {
        var first = runs.submit(id, new Command(UUID.randomUUID(), 1L, null));
        // Simulate a direct pipeline write made before project ownership was enforced.
        jdbc.update("""
                INSERT INTO pipeline_revision (pipeline_id, revision, definition)
                SELECT pipeline_id, 2, jsonb_set(definition::jsonb, '{revision}', '2')::json
                FROM pipeline_revision WHERE pipeline_id=? AND revision=1
                """, first.pipelineId());
        assertThrows(tr.edu.iyte.gradplatform.workflow.PipelineRevisionService.Conflict.class,
                () -> runs.submit(id, new Command(UUID.randomUUID(), 1L, null)));
        var original = drafts.get(id);
        var recovered = drafts.restore(id, new DraftService.Restore(1, 1));
        assertEquals(2L, recovered.baseRevision());
        assertEquals(2L, recovered.document().revision());
        var next = edit();
        next.put("inputBindings", original.inputBindings());
        call("PUT", "/draft", next, 200);
        assertEquals(2, runs.submit(id, new Command(UUID.randomUUID(), 3L, null)).revision());
        assertEquals(1, state.snapshot(first.jobId()).orElseThrow().binding().definition().revision());
    }

    @Test
    void latestSuccessfulRunUsesSubmissionOrderEvenWhenOlderRunFinishesLast() throws Exception {
        var slow = runs.submit(id, new Command(UUID.randomUUID(), 1L, null));
        var fast = runs.submit(id, new Command(UUID.randomUUID(), 1L, null));
        for (var job : List.of(fast, slow)) {
            jdbc.update("""
                    UPDATE execution_job SET state='SUCCEEDED', started_at=submitted_at,
                        finished_at=now(), updated_at=now() WHERE job_id=?
                    """, job.jobId());
        }
        assertEquals(fast.jobId(), projects.get(id).project().lastSuccessfulJobId());
        assertEquals(List.of(fast.jobId()), runs.current(id));
    }

    @Test
    void incompleteDraftSurvivesReloadAndStaleEditIsRejected() throws Exception {
        var edit = edit();
        var graph = ((JsonNode) edit.get("document")).asObject();
        graph.put("id", "untrusted");
        graph.putArray("edges");
        edit.put("inputBindings", List.of());
        call("PUT", "/draft", edit, 200);
        var result = call("GET", "/draft", null, 200);
        assertEquals("p-" + id, result.at("/document/id").asString());
        assertTrue(result.at("/document/edges").isEmpty());
        assertTrue(result.get("inputBindings").isEmpty());
        call("GET", "", null, 200);
        assertEquals("DRAFT_CONFLICT", call("PUT", "/draft", edit, 409).get("code").asString());
        assertFalse(call("POST", "/runs", new Command(UUID.randomUUID(), 2L, null), 422).get("issues").isEmpty());
        assertNull(drafts.get(id).baseRevision());
        verifyNoInteractions(executor);
    }

    @Test
    void concurrentRequestsAndLostResponseProduceOneAdmission() throws Exception {
        var command = new Command(UUID.randomUUID(), 1L, null);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var start = new CyclicBarrier(2);
            Callable<ProjectRunService.Ticket> task = () -> {
                start.await(10, TimeUnit.SECONDS);
                return runs.submit(id, command);
            };
            var a = pool.submit(task);
            var b = pool.submit(task);
            var ticket = a.get();
            assertEquals(ticket, b.get());
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM execution_snapshot WHERE pipeline_id=?", Integer.class, "p-" + id));
            var edit = edit();
            edit.put("providerPreference", "lightweight-engine");
            call("PUT", "/draft", edit, 200);
            assertEquals(ticket, runs.submit(id, command));
            assertEquals(ticket.jobId().toString(), call("GET", "/runs/by-request/" + command.requestId(), null, 200).get("jobId").asString());
            call("POST", "/runs", new Command(command.requestId(), 2L, null), 409);
            call("POST", "/runs", new Command(UUID.randomUUID(), 1L, null), 409);
            verify(executor, only()).admit(ticket.jobId());
            state.reconcileInterruptedJobs();
            assertEquals(0, projects.get(id).project().activeJobs());
            assertEquals(ticket, runs.lookup(id, command.requestId()));
        }
    }

    @Test
    void replayPinsOriginalEngineAndRevisionAcrossEdits() throws Exception {
        var first = runs.submit(id, new Command(UUID.randomUUID(), 1L, null));
        var edit = edit();
        var results = ((JsonNode) edit.get("document")).get("results").asArray();
        results.add(results.remove(0));
        edit.put("layout", Map.of("ingest", Map.of("x", 20, "y", -3)));
        edit.put("providerPreference", "lightweight-engine");
        call("PUT", "/draft", edit, 200);
        var next = runs.submit(id, new Command(UUID.randomUUID(), 2L, null));
        assertEquals(first.revision(), next.revision());
        assertNotEquals(state.snapshot(first.jobId()).orElseThrow().id(), state.snapshot(next.jobId()).orElseThrow().id());
        assertEquals("lightweight-engine", runs.detail(id, next.jobId()).provider());
        results.get(0).asObject().put("name", "changed");
        edit.put("expectedVersion", 2);
        call("PUT", "/draft", edit, 200);
        assertEquals(2, runs.submit(id, new Command(UUID.randomUUID(), 3L, null)).revision());
        var before = drafts.get(id);
        var replay = call("POST", "/runs", new Command(UUID.randomUUID(), null, first.jobId()), 202);
        assertEquals(1, replay.get("revision").asInt());
        var detail = call("GET", "/runs/" + replay.get("jobId").asString(), null, 200);
        assertEquals("mock-engine", detail.get("provider").asString());
        assertEquals("one.tif", detail.at("/inputNames/image").asString());
        assertFalse(detail.toString().contains("configuration"));
        assertEquals(before, drafts.get(id));
        assertThrows(WorkspaceException.class, () -> runs.detail(UUID.randomUUID(), first.jobId()));
        Files.write(root.resolve("objects").resolve(upload.toString()), new byte[0]);
        assertEquals("REPLAY_CHANGED", call("POST", "/runs", new Command(UUID.randomUUID(), null, first.jobId()), 409).get("code").asString());
    }

    @Test
    void bindingFailureKeepsRevisionAndReplacementDoesNotChangeEarlierWork() throws Exception {
        var edit = edit();
        edit.put("inputBindings", List.of());
        call("PUT", "/draft", edit, 200);
        var rejected = call("POST", "/runs", new Command(UUID.randomUUID(), 2L, null), 422);
        assertEquals("MISSING_INPUT", rejected.at("/issues/0/code").asString());
        assertNull(drafts.get(id).baseRevision());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM pipeline_revision WHERE pipeline_id=?",
                Integer.class, "p-" + id));
        assertTrue(runs.current(id).isEmpty());
        verifyNoInteractions(executor);

        edit.put("expectedVersion", 2);
        edit.put("inputBindings", List.of(new DraftService.Input("ingest", "upload", upload)));
        call("PUT", "/draft", edit, 200);
        var first = runs.submit(id, new Command(UUID.randomUUID(), 3L, null));
        replacement = artifacts.publish(DataType.UPLOADED_GEOTIFF, "image/tiff",
                Map.of("originalFilename", "two.tif"), null,
                out -> Files.copy(Path.of("src/test/resources/fixtures/green-red-nir.tif"), out)).artifactId().value();
        edit.put("expectedVersion", 3);
        edit.put("inputBindings", List.of(new DraftService.Input("ingest", "upload", replacement)));
        call("PUT", "/draft", edit, 200);
        var second = runs.submit(id, new Command(UUID.randomUUID(), 4L, null));
        assertEquals(first.revision(), second.revision());
        assertEquals("one.tif", runs.detail(id, first.jobId()).inputNames().get("image"));
        assertEquals("two.tif", runs.detail(id, second.jobId()).inputNames().get("image"));
        assertEquals(2, projects.get(id).project().activeJobs());
    }

    @Test
    void failedAdmissionRemainsDiscoverable() throws Exception {
        doThrow(new RejectedExecutionException()).when(executor).admit(any());
        var command = new Command(UUID.randomUUID(), 1L, null);
        var response = call("POST", "/runs", command, 503);
        var job = UUID.fromString(response.get("jobId").asString());
        assertEquals(job, runs.submit(id, command).jobId());
        assertEquals("EXECUTOR_ADMISSION_FAILED", response.get("code").asString());
        assertTrue(state.failure(job).isPresent());
        verify(executor, only()).admit(job);
    }

    @Test
    void activityPagesStableEventsAndRestoresOnlyTheDraft() throws Exception {
        var first = runs.submit(id, new Command(UUID.randomUUID(), 1L, null));
        var edit = edit();
        edit.put("providerPreference", "lightweight-engine");
        call("PUT", "/draft", edit, 200);
        runs.submit(id, new Command(UUID.randomUUID(), 2L, null));
        var page = call("GET", "/activity?kind=runs&limit=1", null, 200);
        assertEquals("lightweight-engine", page.at("/items/0/provider").asString());
        assertEquals("progress", page.at("/items/0/actions/0").asString());
        var cursor = page.get("nextCursor").asString();
        var second = call("GET", "/activity?kind=runs&limit=1&cursor=" + cursor, null, 200);
        assertEquals(first.jobId().toString(), second.at("/items/0/key").asString());
        assertEquals("one.tif", second.at("/items/0/inputs/image").asString());
        assertTrue(second.get("nextCursor").isNull());
        call("GET", "/activity?kind=changes&cursor=" + cursor, null, 422);
        call("GET", "/activity?kind=unknown", null, 422);
        call("GET", "/activity?limit=101", null, 422);
        state.reconcileInterruptedJobs();
        var failed = call("GET", "/activity?kind=runs", null, 200);
        assertEquals(2, failed.get("items").size());
        assertFalse(failed.toString().contains("restore"));
        assertTrue(failed.toString().contains("fix"));
        assertEquals(1, call("GET", "/activity?kind=versions", null, 200).get("items").size());

        var changed = edit();
        ((JsonNode) changed.get("document")).at("/results/0").asObject().put("name", "changed");
        call("PUT", "/draft", changed, 200);
        runs.submit(id, new Command(UUID.randomUUID(), 3L, null));
        call("POST", "/draft/restore", new DraftService.Restore(2, 1), 409);
        call("POST", "/draft/restore", new DraftService.Restore(3, 99), 404);
        var copy = call("POST", "/draft/restore", new DraftService.Restore(3, 1), 200);
        assertEquals(4, copy.get("draftVersion").asInt());
        assertEquals(2, copy.get("baseRevision").asInt());
        assertTrue(copy.get("inputBindings").isEmpty());
        assertTrue(copy.get("providerPreference").isNull());
        assertFalse(copy.toString().contains("changed"));
        assertEquals(2, call("GET", "/activity?kind=versions", null, 200).get("items").size());
        assertEquals(3, call("GET", "/activity?kind=runs", null, 200).get("items").size());
        assertTrue(call("GET", "/activity", null, 200).toString().contains("Version 1 copied"));
        assertEquals(first.revision(), state.snapshot(first.jobId()).orElseThrow().binding().definition().revision());
    }

    @Test
    void omittedLabelsKeepOnlyNamesStillDeclaredByTheDraft() throws Exception {
        var first = edit();
        first.put("outputLabels", Map.of("ndvi", "Forest", "ndwi", "Water"));
        call("PUT", "/draft", first, 200);
        var job = runs.submit(id, new Command(UUID.randomUUID(), 2L, null));
        var rename = edit();
        ((JsonNode) rename.get("document")).at("/results/0").asObject().put("name", "other");
        call("PUT", "/draft", rename, 200);
        assertEquals(Map.of("ndwi", "Water"), drafts.get(id).outputLabels());
        var current = runs.submit(id, new Command(UUID.randomUUID(), 3L, null));
        assertEquals(Map.of("ndwi", "Water"), runs.detail(id, current.jobId()).outputLabels());
        var invalid = edit();
        invalid.put("outputLabels", Map.of("ndvi", "Unused"));
        call("PUT", "/draft", invalid, 422);
        invalid.put("outputLabels", Map.of());
        assertTrue(call("PUT", "/draft", invalid, 200).get("outputLabels").isEmpty());
        var replay = runs.submit(id, new Command(UUID.randomUUID(), null, job.jobId()));
        assertEquals(Map.of("ndvi", "Forest", "ndwi", "Water"), runs.detail(id, replay.jobId()).outputLabels());
        assertEquals(runs.detail(id, job.jobId()).outputLabels(), runs.detail(id, replay.jobId()).outputLabels());
    }

    @Test
    void replayKeepsLabelsAndOldClientsCanOmitThem() throws Exception {
        var first = edit();
        first.put("outputLabels", Map.of("ndvi", "Forest"));
        call("PUT", "/draft", first, 200);
        var job = runs.submit(id, new Command(UUID.randomUUID(), 2L, null));
        var older = edit();
        older.put("layout", Map.of("ingest", Map.of("x", 4, "y", 7)));
        assertEquals("Forest", call("PUT", "/draft", older, 200).at("/outputLabels/ndvi").asString());
        var changed = edit();
        changed.put("outputLabels", Map.of("ndvi", "Valley"));
        call("PUT", "/draft", changed, 200);
        var replay = runs.submit(id, new Command(UUID.randomUUID(), null, job.jobId()));
        assertEquals("Forest", runs.detail(id, replay.jobId()).outputLabels().get("ndvi"));
        assertEquals("Valley", drafts.get(id).outputLabels().get("ndvi"));
    }
}
