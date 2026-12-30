package tr.edu.iyte.gradplatform.workspace;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.ArtifactService;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class LibraryIntegrationTest {
    @TestConfiguration(proxyBeanMethods = false)
    static class TestOperations {
        private static volatile boolean offline;

        @Bean
        AnalysisTool scale() {
            return new AnalysisTool() {
                private final PluginDescriptor descriptor = new PluginDescriptor(new PluginId("scale"),
                        new PluginVersion("1.0.0"), "Scale", "Test operation", PluginCategory.ANALYSIS_TOOL,
                        List.of(new PortDefinition("input", PortDirection.INPUT, DataType.DERIVED_RASTER, true),
                                new PortDefinition("output", PortDirection.OUTPUT, DataType.DERIVED_RASTER, true)),
                        java.util.Set.of(), new ParameterSchema(Map.of()), List.of(
                            new OperationDefinition("rescale", "Scale", Map.of(), true, List.of(), "input", "output", "RASTER"),
                            new OperationDefinition("manual", "Manual", Map.of(), false, List.of(), "input", "output", "RASTER")));

                @Override public PluginDescriptor descriptor() { return descriptor; }
                @Override public PluginReadiness readiness() {
                    return offline ? PluginReadiness.unavailable("Offline test tool") : PluginReadiness.available();
                }

                @Override public Map<String, DataReference> execute(Map<String, DataReference> inputs,
                        Map<String, Object> settings, ExecutionContext context) {
                    throw new AssertionError("Project creation must not execute tools");
                }
            };
        }
    }

    @TempDir static Path root;
    @LocalServerPort int port;
    @Autowired ArtifactService artifacts;
    @Autowired LibraryService library;
    @Autowired ProjectService projects;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    private final String name = UUID.randomUUID() + ".tif";
    private final List<UUID> uploads = new ArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", root::toString);
    }

    @AfterEach
    void clean() {
        http.close();
        for (UUID upload : uploads) {
            for (UUID id : jdbc.queryForList("SELECT project_id FROM draft_input WHERE artifact_id=?", UUID.class, upload)) {
                for (String table : List.of("workspace_event", "draft_input", "workspace_draft", "workspace_project")) {
                    jdbc.update("DELETE FROM " + table + " WHERE project_id=?", id);
                }
            }
            jdbc.update("DELETE FROM library_item WHERE upload_id=?", upload);
            jdbc.update("DELETE FROM artifact WHERE artifact_id=?", upload);
        }
    }

    private byte[] fixture() throws Exception {
        return Files.readAllBytes(Path.of("src/test/resources/fixtures/green-red-nir.tif"));
    }

    private DataReference upload(byte[] bytes) throws Exception {
        var ref = artifacts.publish(DataType.UPLOADED_GEOTIFF, "image/tiff",
                Map.of("originalFilename", "private/" + name), null, out -> out.write(bytes));
        uploads.add(ref.artifactId().value());
        return ref;
    }

    private JsonNode call(String method, String path, Object body, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/" + path))
                .header("Content-Type", "application/json").method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode(), response.body());
        return json.readTree(response.body());
    }

    @Test
    void deletesOnlyTheUnusedUploadAndKeepsAnIdenticalProjectInput() throws Exception {
        var keep = library.register(upload(fixture()).artifactId().value()).detail().item();
        var discard = library.register(upload(fixture()).artifactId().value()).detail().item();
        projects.create(new ProjectService.Create(name, keep.itemId(), List.of("NDVI"), UUID.randomUUID()));

        assertEquals("UPLOAD_IN_USE", call("DELETE", "library/" + keep.itemId(), null, 409).get("code").asString());
        String path = "library/" + discard.itemId();
        call("DELETE", path, null, 200);
        call("DELETE", path, null, 200);
        call("GET", path, null, 404);
        assertFalse(Files.exists(root.resolve("objects").resolve(discard.uploadId().toString())));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM artifact WHERE artifact_id=?", Integer.class, discard.uploadId()));
        assertArrayEquals(fixture(), Files.readAllBytes(root.resolve("objects").resolve(keep.uploadId().toString())));
    }

    @Test
    void deletingDraftReleasesOnlyItsOwnReferenceToTheUpload() throws Exception {
        var item = library.register(upload(fixture()).artifactId().value()).detail().item();
        var path = "library/" + item.itemId();
        var command = new ProjectService.Create(name, item.itemId(), List.of("NDVI"), UUID.randomUUID());
        var first = projects.create(command).value().project().projectId();
        var second = projects.create(new ProjectService.Create(name, item.itemId(), List.of("NDVI"), UUID.randomUUID()))
                .value().project().projectId();
        call("DELETE", "projects/" + first, null, 200);
        call("GET", "projects/" + first, null, 404);
        call("GET", "projects/" + second, null, 200);
        call("DELETE", path, null, 409);
        call("DELETE", "projects/" + second, null, 200);
        call("GET", path, null, 200);
        call("DELETE", path, null, 200);
    }

    @Test
    void retriesCommittedCleanupAfterDiskFailure() throws Exception {
        var item = library.register(upload(fixture()).artifactId().value()).detail().item();
        var path = "library/" + item.itemId();
        var object = root.resolve("objects").resolve(item.uploadId().toString());
        var held = Files.move(object, root.resolve("held-" + item.uploadId()));
        Files.createDirectory(object);
        Files.createFile(object.resolve("block"));
        var siblings = List.of(UUID.randomUUID(), UUID.randomUUID());
        for (var sibling : siblings) {
            Files.writeString(object.resolveSibling(sibling.toString()), "unlinked independently");
            jdbc.update("INSERT INTO pending_artifact_unlink VALUES (?,?,?)", sibling, item.itemId(), sibling.toString());
        }
        try {
            call("DELETE", path, null, 503);
            call("GET", path, null, 404);
            for (var sibling : siblings) assertFalse(Files.exists(object.resolveSibling(sibling.toString())));
            assertEquals(List.of(item.uploadId()), jdbc.queryForList(
                    "SELECT artifact_id FROM pending_artifact_unlink WHERE item_id=?", UUID.class, item.itemId()));
            call("DELETE", path, null, 503);
        } finally {
            Files.delete(object.resolve("block"));
            Files.delete(object);
            Files.move(held, object);
        }
        call("DELETE", path, null, 200);
        assertFalse(Files.exists(object));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM pending_artifact_unlink WHERE item_id=?", Integer.class, item.itemId()));
    }

    @Test
    void registerPreviewFilterAndPageWithoutChangingUpload() throws Exception {
        var ref = upload(fixture());
        var body = Map.of("uploadId", ref.artifactId().value());
        var first = call("POST", "library", body, 201);
        assertEquals(first, call("POST", "library", body, 200));
        var id = first.at("/item/itemId").asString();
        assertEquals(name, first.at("/item/displayName").asString());
        assertEquals(4326, first.at("/raster/srid").asInt());
        assertEquals(2, first.get("analyses").size());
        assertTrue(first.get("supportedOperations").toString().contains("band-math/NDWI"));
        assertEquals(first, call("GET", "library/" + id, null, 200));
        var png = library.preview(UUID.fromString(id));
        assertArrayEquals(png, library.previewWithDigest(UUID.fromString(id), null, null, null, null, "band", true).png());
        assertEquals(4, javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(png)).getWidth());
        assertEquals(ref, artifacts.resolve(ref.artifactId(), ref.type()));
        assertFalse(artifacts.metadata(ref.artifactId()).hasPreview());
        var second = library.register(upload(fixture()).artifactId().value()).detail();
        assertEquals(id, second.duplicateItemId().toString());
        String query = "library?q=" + name + "&band=nir&limit=1";
        var page = call("GET", query, null, 200);
        assertEquals(second.item().itemId().toString(), page.at("/items/0/itemId").asString());
        var next = call("GET", query + "&cursor=" + page.get("nextCursor").asString(), null, 200);
        assertEquals(id, next.at("/items/0/itemId").asString());
        assertTrue(next.get("nextCursor").isNull());
        assertTrue(call("GET", query + "&to=2000-01-01T00:00:00Z", null, 200).get("items").isEmpty());
        call("GET", "library?limit=101", null, 422);
        call("GET", "library?cursor=invalid", null, 422);
        call("GET", "library/" + UUID.randomUUID(), null, 404);
    }

    @Test
    void invalidFilesHaveNoPreviewOrProject() throws Exception {
        for (byte[] bytes : List.of(new byte[0], new byte[]{1, 2}, new byte[1048577])) {
            var item = library.register(upload(bytes).artifactId().value()).detail();
            assertEquals(LibraryService.State.UNSUPPORTED, item.item().inspectionState());
            assertNull(item.raster());
            assertTrue(item.analyses().isEmpty());
            call("GET", "library/" + item.item().itemId() + "/preview", null, 422);
            call("POST", "projects", new ProjectService.Create(name, item.item().itemId(),
                    List.of("NDVI"), UUID.randomUUID()), 422);
            call("POST", "projects", new ProjectService.Create(name, item.item().itemId(),
                    List.of("EXPLORE"), UUID.randomUUID()), 422);
        }
        assertTrue(projects.list(name, null, 10).items().isEmpty());
    }

    @Test
    void exploreProducesOnlyThePreparedImageWithoutIndexBands() throws Exception {
        var bytes = new String(fixture(), ISO_8859_1).replace(">NIR<", ">BLU<").getBytes(ISO_8859_1);
        var image = library.register(upload(bytes).artifactId().value()).detail();
        assertTrue(image.analyses().isEmpty());
        var item = image.item().itemId();
        var command = new ProjectService.Create(name, item, List.of("EXPLORE"), UUID.randomUUID());
        var project = call("POST", "projects", command, 201);
        assertEquals(project, call("POST", "projects", command, 200));
        var graph = project.at("/draft/document");
        assertEquals(List.of("Custom workflow"), projects.list(name, null, 1).items().getFirst().analyses());
        assertEquals(2, graph.get("stages").size());
        assertEquals(1, graph.get("edges").size());
        assertEquals(1, graph.get("results").size());
        assertEquals("PREPARED_RASTER", graph.at("/results/0/type").asString());
        assertEquals("prepare", graph.at("/results/0/source/stageId").asString());
        assertEquals("preparedRaster", graph.at("/results/0/source/portName").asString());
        call("POST", "projects", new ProjectService.Create(name, item, List.of("NDVI"), UUID.randomUUID()), 422);
        var full = library.register(upload(fixture()).artifactId().value()).detail().item();
        call("POST", "projects", new ProjectService.Create(name, full.itemId(),
                List.of("EXPLORE", "NDVI"), UUID.randomUUID()), 422);
    }

    @Test
    void missingAndRepeatedBandsOnlyExcludeAffectedOperations() throws Exception {
        for (String replacement : List.of("xyz", "nir")) {
            var bytes = new String(fixture(), ISO_8859_1).replace(">red<", ">" + replacement + "<").getBytes(ISO_8859_1);
            var info = library.register(upload(bytes).artifactId().value()).detail();
            assertEquals(LibraryService.State.READY, info.item().inspectionState());
            assertTrue(info.reasons().containsKey("NDVI"));
            assertEquals(replacement.equals("xyz") ? List.of("NDWI") : List.of(), info.analyses());
        }
    }

    @Test
    void cardsFollowSavedDraftWithoutDuplicatingProjects() throws Exception {
        var a = library.register(upload(fixture()).artifactId().value()).detail().item();
        var b = library.register(upload(fixture()).artifactId().value()).detail().item();
        var first = projects.create(new ProjectService.Create(name, a.itemId(), List.of("NDVI"), UUID.randomUUID()))
                .value().project();
        var second = projects.create(new ProjectService.Create(name, b.itemId(), List.of("NDWI"), UUID.randomUUID()))
                .value().project();
        String path = "projects?q=" + name + "&limit=1";
        var page = call("GET", path, null, 200);
        assertEquals(second.projectId().toString(), page.at("/items/0/projectId").asString());
        assertEquals("NDWI", page.at("/items/0/analyses/0").asString());
        String next = path + "&cursor=" + page.get("nextCursor").asString();
        assertEquals("NDVI", call("GET", next, null, 200).at("/items/0/analyses/0").asString());
        jdbc.update("UPDATE workspace_draft SET document=?::json WHERE project_id=?",
                json.writeValueAsString(InitialDraft.build(first.pipelineId(), name, List.of("NDVI", "NDWI"))),
                first.projectId());
        jdbc.update("INSERT INTO draft_input VALUES (?, 'another', 'upload', ?)", first.projectId(), b.uploadId());
        var changed = call("GET", next, null, 200);
        assertEquals(2, changed.at("/items/0/sourceCount").asInt());
        assertEquals(name, changed.at("/items/0/firstSource").asString());
        assertEquals(2, changed.at("/items/0/analyses").size());
        assertTrue(changed.get("nextCursor").isNull());
        jdbc.update("DELETE FROM draft_input WHERE project_id=?", second.projectId());
        try {
            var detached = call("GET", path, null, 200);
            assertTrue(detached.at("/items/0/firstSource").isNull());
            assertEquals(0, detached.at("/items/0/sourceCount").asInt());
        } finally {
            jdbc.update("INSERT INTO draft_input VALUES (?, 'ingest', 'upload', ?)", second.projectId(), b.uploadId());
        }
    }

    @Test
    void createReplayAndRenameDoNotPublishRevisionsOrRequestCoordinates() throws Exception {
        var image = library.register(upload(fixture()).artifactId().value()).detail().item();
        var command = new ProjectService.Create(name, image.itemId(), List.of("NDWI","NDVI"), UUID.randomUUID());
        var result = call("POST", "projects", command, 201);
        assertEquals(result, call("POST", "projects", command, 200));
        var id = result.at("/project/projectId").asString();
        assertEquals(result, call("GET", "projects/" + id, null, 200));
        assertEquals(image.uploadId().toString(), result.at("/draft/uploadId").asString());
        assertEquals(4, result.at("/draft/document/stages").size());
        assertEquals(2, result.at("/draft/document/results").size());
        assertTrue(result.at("/draft/baseRevision").isNull());
        assertFalse(result.toString().contains("spectral-profile"));
        assertEquals(1, library.detail(image.itemId()).projectCount());
        assertEquals(1, call("GET", "projects?q=" + name, null, 200).get("items").size());
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM pipeline_revision WHERE pipeline_id=?",
                Integer.class, "p-" + id));
        var other = new ProjectService.Create(name, image.itemId(), List.of("NDWI"), command.clientRequestId());
        assertEquals("REQUEST_REUSED", call("POST", "projects", other, 409).get("code").asString());
        var rename = Map.of("expectedVersion", 1, "displayName", "Updated");
        var updated = call("PATCH", "projects/" + id, rename, 200);
        assertEquals("p-" + id, updated.get("pipelineId").asString());
        assertEquals(2, updated.get("projectVersion").asInt());
        call("PATCH", "projects/" + id, rename, 409);
        call("PATCH", "projects/" + id, Map.of("displayName","Test","expectedVersion",2.5), 400);
        assertEquals(result.get("draft"), call("GET", "projects/" + id, null, 200).get("draft"));
    }

    @Test
    void retryMissingPayloadAndRejectChangedBytesWithoutScanningFilesOnList() throws Exception {
        var ref = upload(fixture());
        var id = ref.artifactId().value();
        Path file = root.resolve("objects").resolve(id.toString());
        Path offline = Files.move(file, root.resolve("offline"));
        var failed = library.register(id);
        assertEquals(LibraryService.State.ERROR, failed.detail().item().inspectionState());
        Files.move(offline, file);
        var retry = library.register(id);
        assertFalse(retry.created());
        var item = retry.detail().item();
        assertEquals(failed.detail().item().itemId(), item.itemId());
        assertEquals(LibraryService.State.READY, item.inspectionState());
        Files.write(file, new byte[fixture().length]);
        assertEquals(List.of(item), library.list(name, "", null, null, null, 1).items());
        call("GET", "library/" + item.itemId(), null, 503);
        call("GET", "library/" + item.itemId() + "/preview", null, 503);
        call("POST", "projects", new ProjectService.Create(name, item.itemId(),
                List.of("NDWI"), UUID.randomUUID()), 503);
        assertEquals(0, projects.list(name, null, 1).items().size());
    }

    @Test
    void rejectOtherArtifactTypesAndUnknownUploads() throws Exception {
        var ref = artifacts.publish(DataType.SPECTRAL_PROFILE, "application/json",
                Map.of(), null, out -> out.write("{}".getBytes(ISO_8859_1)));
        uploads.add(ref.artifactId().value());
        call("POST", "library", Map.of("uploadId", ref.artifactId().value()), 422);
        call("POST", "library", Map.of("uploadId", UUID.randomUUID()), 404);
    }

    @Test
    void invalidSettingsAndUnavailableToolsDoNotCreateProjects() throws Exception {
        var item = library.register(upload(fixture()).artifactId().value()).detail().item().itemId();
        var key = UUID.randomUUID();
        var invalid = new ProjectService.Selection("band-math", "NDVI", Map.of("threshold", .3), null, null);
        var problem = call("POST", "projects",
                new ProjectService.Create(name, item, null, key, "BASIC", List.of(invalid)), 422);
        assertEquals("INVALID_SELECTION", problem.get("code").asString());
        assertTrue(problem.get("detail").asString().contains("threshold"));
        var index = new ProjectService.Selection("band-math", "NDVI", Map.of(), null, null);
        var child = new ProjectService.Selection("scale", "rescale", Map.of(), index.key(), "result");
        var request = new ProjectService.Create(name, item, null, key, "BASIC", List.of(index, child));
        TestOperations.offline = true;
        try {
            assertEquals("UNAVAILABLE_WORKFLOW", call("POST", "projects", request, 503).get("code").asString());
        } finally {
            TestOperations.offline = false;
        }
        assertTrue(projects.list(name, null, 10).items().isEmpty());
        assertEquals(0, library.detail(item).projectCount());
        call("POST", "projects", request, 201);
        assertEquals(1, library.detail(item).projectCount());
    }

    @Test
    void concurrentCreatesShareOneDraft() throws Exception {
        var image = library.register(upload(fixture()).artifactId().value()).detail().item();
        var command = new ProjectService.Create(name, image.itemId(), List.of("NDVI"), UUID.randomUUID());
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> projects.create(command));
            var second = pool.submit(() -> projects.create(command));
            assertNotEquals(first.get().created(), second.get().created());
            assertEquals(first.get().value(), second.get().value());
            assertEquals(1, library.detail(image.itemId()).projectCount());
        }
    }

    @Test
    void createModesAndReplay() throws Exception {
        var item = library.register(upload(fixture()).artifactId().value()).detail().item().itemId();
        var request = UUID.randomUUID();
        var empty = new ProjectService.Create(name, item, null, request, "ADVANCED", List.of());
        var project = call("POST", "projects", empty, 201);
        assertEquals(2, project.at("/draft/document/stages").size());
        assertEquals(0, project.at("/draft/document/results").size());
        assertEquals("ADVANCED", call("GET", "projects/" + project.at("/project/projectId").asString(),
                null, 200).at("/project/workflowMode").asString());
        assertEquals(project, call("POST", "projects", empty, 200));
        var choices = List.of(new ProjectService.Selection("band-math", "NDVI", Map.of(), null, null),
                new ProjectService.Selection("band-math", "NDWI", Map.of(), null, null));
        call("POST", "projects", new ProjectService.Create(name, item, null, request, "BASIC", choices), 409);
        var basic = new ProjectService.Create(name, item, null, UUID.randomUUID(), "BASIC", choices);
        assertEquals(4, call("POST", "projects", basic, 201).at("/draft/document/stages").size());
        assertEquals(item, projects.list(name, null, 10).items().getFirst().firstItemId());
    }

    @Test
    void basicRequiresAnEligibleOperationAndCompatibleParentPort() throws Exception {
        var detail = library.register(upload(fixture()).artifactId().value()).detail();
        assertTrue(detail.supportedOperations().contains("scale/rescale"));
        var source = new ProjectService.Selection("band-math", "NDWI", Map.of(), null, null);
        var child = new ProjectService.Selection("scale", "rescale", Map.of(), source.key(), "result");
        var item = detail.item().itemId();
        var command = new ProjectService.Create(name, item, null, UUID.randomUUID(), "BASIC", List.of(child, source));
        var graph = call("POST", "projects", command, 201).at("/draft/document");
        assertEquals("ndwi", graph.at("/edges/1/source/stageId").asString());
        assertEquals("rescale", graph.at("/edges/1/target/stageId").asString());
        for (var invalid : List.of(List.of(child), List.of(source, source),
                List.of(source, new ProjectService.Selection("scale", "manual", Map.of(), source.key(), "result")),
                List.of(source, new ProjectService.Selection("scale", "rescale", Map.of(), source.key(), "wrong")),
                List.of(new ProjectService.Selection("band-math", "NDWI", Map.of("operation", "NDVI"), null, null)))) {
            call("POST", "projects", new ProjectService.Create(name, item, null, UUID.randomUUID(), "BASIC", invalid), 422);
        }
    }
}
