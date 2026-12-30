package tr.edu.iyte.gradplatform.workspace;

import java.io.ByteArrayInputStream;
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
import javax.imageio.ImageIO;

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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.ArtifactAccessException;
import tr.edu.iyte.gradplatform.artifact.ArtifactService;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.address=127.0.0.1")
class LibraryPreviewIntegrationTest {
    @TempDir
    static Path root;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", root::toString);
    }

    @LocalServerPort int port;
    @MockitoSpyBean ArtifactService artifacts;
    @Autowired LibraryService library;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<UUID> uploads = new ArrayList<>();

    @AfterEach
    void cleanup() {
        reset(artifacts);
        http.close();
        for (UUID upload : uploads) {
            jdbc.update("DELETE FROM library_item WHERE upload_id = ?", upload);
            jdbc.update("DELETE FROM artifact WHERE artifact_id = ?", upload);
        }
    }

    private LibraryService.Item registerFixture() throws Exception {
        byte[] bytes = Files.readAllBytes(Path.of("src/test/resources/fixtures/green-red-nir.tif"));
        DataReference ref = artifacts.publish(DataType.UPLOADED_GEOTIFF, "image/tiff",
                Map.of("originalFilename", UUID.randomUUID() + ".tif"), null, out -> out.write(bytes));
        uploads.add(ref.artifactId().value());
        return library.register(ref.artifactId().value()).detail().item();
    }

    private HttpResponse<byte[]> getBytes(String path, String ifNoneMatch) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET();
        if (ifNoneMatch != null) {
            builder.header("If-None-Match", ifNoneMatch);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private JsonNode assertProblem(HttpResponse<byte[]> response, int expectedStatus, String expectedCode) {
        String body = new String(response.body(), UTF_8);
        assertEquals(expectedStatus, response.statusCode(), body);
        var contentType = response.headers().firstValue("Content-Type").orElse("");
        assertTrue(contentType.contains("application/problem+json"), "Expected ProblemDetail content type, got: " + contentType);
        var node = json.readTree(body);
        assertEquals(expectedStatus, node.get("status").asInt(), body);
        assertEquals(expectedCode, node.get("code").asString(), body);
        return node;
    }

    private static void assertPrivateRevalidate(HttpResponse<?> response) {
        String cc = response.headers().firstValue("Cache-Control").orElse("");
        assertTrue(cc.contains("private"), cc);
        assertTrue(cc.contains("no-cache"), cc);
        assertTrue(cc.contains("must-revalidate"), cc);
    }

    @Test
    void previewServesDefaultVariantsSharedStretchAndConditionalGet() throws Exception {
        var item = registerFixture();
        String base = "/api/library/" + item.itemId() + "/preview";

        var def = getBytes(base, null);
        assertEquals(200, def.statusCode());
        assertEquals("image/png", def.headers().firstValue("Content-Type").orElse(""));
        assertPrivateRevalidate(def);
        String defEtag = def.headers().firstValue("ETag").orElseThrow();
        var defImg = ImageIO.read(new ByteArrayInputStream(def.body()));
        assertEquals(4, defImg.getWidth());
        assertEquals(3, defImg.getHeight());

        var def304 = getBytes(base, defEtag);
        assertEquals(304, def304.statusCode());
        assertEquals(defEtag, def304.headers().firstValue("ETag").orElseThrow());
        assertPrivateRevalidate(def304);
        assertEquals(0, def304.body().length);

        var sharedNoBand = getBytes(base + "?stretch=shared", null);
        var sharedGreen = getBytes(base + "?band=green&stretch=shared", null);
        assertEquals(200, sharedNoBand.statusCode());
        assertEquals(200, sharedGreen.statusCode());
        String sharedEtag = sharedNoBand.headers().firstValue("ETag").orElseThrow();
        assertNotEquals(defEtag, sharedEtag);
        assertEquals(304, getBytes(base + "?stretch=shared", sharedEtag).statusCode());
        var snbImg = ImageIO.read(new ByteArrayInputStream(sharedNoBand.body()));
        var sgImg = ImageIO.read(new ByteArrayInputStream(sharedGreen.body()));
        assertEquals(sgImg.getRGB(1, 1), snbImg.getRGB(1, 1));
        assertNotEquals(defImg.getRGB(1, 1), snbImg.getRGB(1, 1));

        var compShared = getBytes(base + "?r=NIR&g=red&b=green&stretch=shared", null);
        assertEquals(200, compShared.statusCode());
        var csImg = ImageIO.read(new ByteArrayInputStream(compShared.body()));
        int sh = csImg.getRGB(2, 1);
        assertTrue(((sh >> 16) & 255) > ((sh >> 8) & 255) && ((sh >> 8) & 255) > (sh & 255));

        assertProblem(getBytes("/api/library/" + UUID.randomUUID() + "/preview", null), 404, "NOT_FOUND");
    }

    @Test
    void previewRejectsInvalidBandAndStretchWithoutEchoingRawInput() throws Exception {
        var item = registerFixture();
        String base = "/api/library/" + item.itemId() + "/preview";

        var badStretch = assertProblem(getBytes(base + "?stretch=secret-lib-stretch", null), 422, "INVALID_STRETCH");
        assertFalse(badStretch.toString().contains("secret-lib-stretch"));

        var badBand = assertProblem(getBytes(base + "?band=secret-lib-band", null), 422, "INVALID_BAND");
        assertFalse(badBand.toString().contains("secret-lib-band"));

        assertProblem(getBytes(base + "?r=red&g=green", null), 422, "INVALID_BAND");
        assertProblem(getBytes(base + "?band=green&r=red&g=green&b=NIR", null), 422, "INVALID_BAND");
    }

    @Test
    void previewDoesNotMaskArtifactAccessNotFoundOrTypeMismatchAs503() throws Exception {
        var missingItem = registerFixture();
        ArtifactAccessException notFound = assertThrows(ArtifactAccessException.class,
                () -> artifacts.openVerified(new ArtifactId(UUID.randomUUID()), DataType.UPLOADED_GEOTIFF));
        assertEquals(ArtifactAccessException.Reason.NOT_FOUND, notFound.reason());
        doThrow(notFound).when(artifacts).openVerified(eq(new ArtifactId(missingItem.uploadId())), eq(DataType.UPLOADED_GEOTIFF));

        var notFoundResponse = getBytes("/api/library/" + missingItem.itemId() + "/preview", null);
        assertNotEquals(503, notFoundResponse.statusCode());
        assertProblem(notFoundResponse, 404, "NOT_FOUND");

        var wrongTypeItem = registerFixture();
        jdbc.update("UPDATE artifact SET logical_type = 'SPECTRAL_PROFILE' WHERE artifact_id = ?", wrongTypeItem.uploadId());

        var wrongTypeResponse = getBytes("/api/library/" + wrongTypeItem.itemId() + "/preview", null);
        assertNotEquals(503, wrongTypeResponse.statusCode());
        assertProblem(wrongTypeResponse, 422, "INVALID_UPLOAD");
    }
}
