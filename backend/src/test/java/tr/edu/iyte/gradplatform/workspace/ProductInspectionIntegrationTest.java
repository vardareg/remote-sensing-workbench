package tr.edu.iyte.gradplatform.workspace;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "iyte.products.max-bytes=4096"})
class ProductInspectionIntegrationTest {
    @LocalServerPort int port;
    @Autowired ProductInspections products;
    @Autowired LibraryService library;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    private final UUID key = UUID.randomUUID();
    private final HttpClient client = HttpClient.newHttpClient();
    private static final Path ROOT = Path.of("target", "p2-" + UUID.randomUUID());

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", () -> ROOT.toAbsolutePath().toString());
    }

    @AfterEach
    void cleanup() {
        client.close();
        jdbc.update("""
                WITH removed AS (DELETE FROM library_item WHERE product_request_id=? RETURNING upload_id)
                DELETE FROM artifact WHERE artifact_id IN (SELECT upload_id FROM removed)
                """, key);
    }

    private JsonNode call(String path, byte[] body, int expected) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/library/" + path));
        if (body != null) {
            builder.header("Content-Type", path.endsWith(".tar") ? "application/x-tar" : "application/zip")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        }
        var result = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, result.statusCode(), result.body());
        return json.readTree(result.body());
    }

    private JsonNode upload(byte[] bytes, int expected) throws Exception {
        return call("products?requestId=" + key + "&name=scene.zip", bytes, expected);
    }

    private JsonNode settled(String id) throws Exception {
        for (int i = 0; i < 100; i++) {
            var response = call(id, null, 200);
            if (!response.at("/item/inspectionState").asString().equals("PENDING")) return response;
            Thread.sleep(25);
        }
        throw new AssertionError("Inspection did not settle");
    }

    @ParameterizedTest
    @ValueSource(strings = {"zip", "tar"})
    void acceptedThenRecoverableByKeyAndRetryUsesTheSameArchive(String extension) throws Exception {
        String path = "products?requestId=" + key + "&name=scene." + extension;
        var bytes = new byte[]{1, 2, 3};
        var pending = call(path, bytes, 202);
        assertEquals("PENDING", pending.at("/item/inspectionState").asString());
        assertTrue(pending.get("raster").isNull());
        var id = pending.at("/item/itemId").asString();
        var detail = settled(id);
        assertEquals(extension.equals("tar") ? "INVALID_TAR" : "INVALID_ZIP", detail.at("/item/errorCode").asString());
        assertEquals("UNSUPPORTED", detail.at("/item/inspectionState").asString());
        assertEquals(detail, call("products/requests/" + key, null, 200));
        assertEquals(detail, call(path, bytes, 202));
        assertEquals("REQUEST_REUSED", call(path, new byte[]{1, 2, 4}, 409).get("code").asString());
        call(id + "/inspection", new byte[0], 409);
        call(id + "/preview", null, 422);
        var upload = UUID.fromString(detail.at("/item/uploadId").asString());
        assertEquals("INVALID_UPLOAD", assertThrows(WorkspaceException.class, () -> library.register(upload)).code);
        jdbc.update("UPDATE library_item SET inspection_state='PENDING', error_code=NULL WHERE upload_id=?", upload);
        products.afterSingletonsInstantiated();
        assertEquals("INSPECTION_INTERRUPTED", call(id, null, 200).at("/item/errorCode").asString());
        assertEquals(pending, call(id + "/inspection", new byte[0], 202));
        assertEquals(detail, settled(id));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM library_item WHERE product_request_id=?", Integer.class, key));
        Files.write(ROOT.resolve("objects/" + upload), new byte[]{1, 3, 2});
        jdbc.update("UPDATE library_item SET inspection_state='ERROR' WHERE upload_id=?", upload);
        call(id + "/inspection", new byte[0], 202);
        assertEquals("ERROR", settled(id).at("/item/inspectionState").asString());
    }

    @Test
    void levelOneCannotBecomeReady() throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            var member = new ZipEntry("S2A_MSIL1C_EXAMPLE.SAFE/MTD_MSIL1C.xml");
            var crc = new CRC32();
            crc.update(1);
            member.setMethod(ZipEntry.STORED);
            member.setSize(1);
            member.setCrc(crc.getValue());
            zip.putNextEntry(member);
            zip.write(1);
        }
        var pending = upload(bytes.toByteArray(), 202);
        var result = settled(pending.at("/item/itemId").asString());
        assertEquals("UNSUPPORTED_LEVEL", result.at("/item/errorCode").asString());
    }

    @Test
    void concurrentTransferCannotPublishATwinOrExposeAPartialItem() throws Exception {
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var stalled = new ByteArrayInputStream(new byte[]{1, 2, 3}) {
            @Override
            public int read(byte[] bytes, int offset, int length) {
                reading.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Transfer stalled");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
                return super.read(bytes, offset, length);
            }
        };
        try (var executor = Executors.newSingleThreadExecutor()) {
            var first = executor.submit(() -> products.receive(key, "scene.zip", 3, stalled));
            try {
                assertTrue(reading.await(5, TimeUnit.SECONDS));
                call("products/requests/" + key, null, 404);
                assertEquals("INSPECTION_BUSY", upload(new byte[]{1, 2, 3}, 409).get("code").asString());
            } finally {
                release.countDown();
            }
            var item = first.get(5, TimeUnit.SECONDS).item();
            var finalState = settled(item.itemId().toString());
            assertEquals(finalState, upload(new byte[]{1, 2, 3}, 202));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"zip", "tar"})
    void noRowOrPartialFileFromInvalidOrCutRequests(String extension) throws Exception {
        String path = "products?requestId=" + key + "&name=";
        assertEquals("PRODUCT_TOO_LARGE", call(path + "scene." + extension, new byte[4097], 413).get("code").asString());
        call(path + "..%2Ftest." + extension, new byte[1], 422);
        for (int length : new int[]{1, 3}) {
            var input = new ByteArrayInputStream(new byte[length]);
            assertEquals("TRANSFER_INTERRUPTED", assertThrows(WorkspaceException.class,
                    () -> products.receive(key, "scene." + extension, 2, input)).code);
        }
        call("products/requests/" + key, null, 404);
        try (var scratch = Files.list(ROOT.resolve(".gdal"))) {
            assertEquals(0, scratch.count());
        }
    }
}
