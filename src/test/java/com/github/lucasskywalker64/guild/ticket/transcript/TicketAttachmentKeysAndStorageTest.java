package com.github.lucasskywalker64.guild.ticket.transcript;

import com.github.lucasskywalker64.installation.InstallationConfigurationService.StorageSettings;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TicketAttachmentKeysAndStorageTest {

    @Test
    void buildsSafeObjectKeysAndRfc5987ContentDispositionForSpacesAndUnicode() {
        assertEquals("guild-111/ticket-3/999-my_proof_file.png",
                TicketAttachmentKeys.buildObjectKey("111", 3, "999", "my proof file.png"));
        assertEquals("guild-111/ticket-3/999-file.png",
                TicketAttachmentKeys.buildObjectKey("111", 3, "999", "日本語.png"));
        assertEquals("guild-111/ticket-3/999-secret.txt",
                TicketAttachmentKeys.buildObjectKey("111", 3, "999", "../../secret.txt"));
        assertEquals("guild-111/ticket-3/999-file",
                TicketAttachmentKeys.buildObjectKey("111", 3, "999", "   "));

        String unicodeDisposition = TicketAttachmentKeys.attachmentContentDisposition("スクリーン ショット \"1\".png");
        assertTrue(unicodeDisposition.startsWith("attachment; filename=\""));
        assertTrue(unicodeDisposition.contains("filename*=UTF-8''"));
        assertTrue(unicodeDisposition.contains("%20"));
        assertFalse(unicodeDisposition.contains("\r"));
        assertFalse(unicodeDisposition.contains("\n"));

        String crlfDisposition = TicketAttachmentKeys.attachmentContentDisposition("bad\r\nX-Injected: 1.txt");
        assertFalse(crlfDisposition.contains("\r"));
        assertFalse(crlfDisposition.contains("\n"));
    }

    @Test
    void uploadsExactTempFileBytesAndPresignsPathStyleDownloadsAndReloadsSettings(@TempDir Path tempDir) throws Exception {
        Map<String, byte[]> objects = new ConcurrentHashMap<>();
        AtomicReference<String> lastContentLength = new AtomicReference<>();
        AtomicReference<String> lastContentType = new AtomicReference<>();
        AtomicReference<String> lastGetQuery = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/bucket-a/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                if ("PUT".equals(exchange.getRequestMethod())) {
                    lastContentLength.set(exchange.getRequestHeaders().getFirst("Content-Length"));
                    lastContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
                    byte[] body = exchange.getRequestBody().readAllBytes();
                    objects.put(path, body);
                    exchange.sendResponseHeaders(200, -1);
                } else if ("GET".equals(exchange.getRequestMethod())) {
                    lastGetQuery.set(exchange.getRequestURI().getRawQuery());
                    byte[] body = objects.get(path);
                    if (body == null) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                } else {
                    exchange.sendResponseHeaders(405, -1);
                }
            }
        });
        server.start();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        var settings = new AtomicReference<>(new StorageSettings(
                true, endpoint, "bucket-a", "auto", "access-key", "secret-key"));

        try (var storage = new S3AttachmentObjectStorage(settings::get)) {
            assertTrue(storage.isEnabled());
            assertEquals(endpoint, storage.configuredEndpointOrigin());

            byte[] payload = new byte[]{0, 1, 2, 3, 4, 5, (byte) 0xFF, 42};
            Path tempFile = tempDir.resolve("payload.bin");
            Files.write(tempFile, payload);

            String key = TicketAttachmentKeys.buildObjectKey("111", 7, "1441518057536356503", "hello world 日本語.bin");
            storage.uploadFile(key, tempFile, payload.length, "");

            assertEquals(String.valueOf(payload.length), lastContentLength.get());
            assertEquals("application/octet-stream", lastContentType.get());
            assertArrayEquals(payload, objects.get("/bucket-a/" + key));

            String signedUrl = storage.presignDownload(key, "hello world 日本語.bin", Duration.ofMinutes(15));
            assertTrue(signedUrl.startsWith(endpoint + "/bucket-a/" + key + "?"));
            String decodedQuery = URLDecoder.decode(URI.create(signedUrl).getRawQuery(), StandardCharsets.UTF_8);
            assertTrue(decodedQuery.contains("response-content-disposition=attachment;"));
            assertTrue(decodedQuery.contains("filename*=UTF-8''hello%20world%20"));

            var response = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(signedUrl)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, response.statusCode());
            assertArrayEquals(payload, response.body());
            assertTrue(lastGetQuery.get().contains("X-Amz-Signature="));

            // Disabling storage at runtime takes effect immediately.
            settings.set(new StorageSettings(false, endpoint, "bucket-a", "auto", "access-key", "secret-key"));
            assertFalse(storage.isEnabled());
            assertNull(storage.configuredEndpointOrigin());
            assertThrows(AttachmentObjectStorage.StorageUnavailableException.class,
                    () -> storage.presignDownload(key, "hello.bin", Duration.ofMinutes(5)));
        } finally {
            server.stop(0);
        }
    }
}
