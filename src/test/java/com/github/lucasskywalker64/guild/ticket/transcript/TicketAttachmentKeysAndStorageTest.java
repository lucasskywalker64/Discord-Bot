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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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

            // Disabling storage at runtime retires cached clients and takes effect immediately.
            assertTrue(storage.hasCachedClients());
            settings.set(new StorageSettings(false, endpoint, "bucket-a", "auto", "access-key", "secret-key"));
            assertThrows(AttachmentObjectStorage.StorageUnavailableException.class,
                    () -> storage.presignDownload(key, "hello.bin", Duration.ofMinutes(5)));
            assertFalse(storage.hasCachedClients());
            assertFalse(storage.isEnabled());
            assertNull(storage.configuredEndpointOrigin());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rotatingStorageSettingsWhileUploadIsInFlightDoesNotAbortActiveUpload(@TempDir Path tempDir) throws Exception {
        var uploadEntered = new CountDownLatch(1);
        var releaseUpload = new CountDownLatch(1);
        Map<String, byte[]> objects = new ConcurrentHashMap<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(task -> Thread.startVirtualThread(task));
        server.createContext("/bucket-a/", exchange -> {
            try (exchange) {
                if ("PUT".equals(exchange.getRequestMethod())) {
                    uploadEntered.countDown();
                    try {
                        releaseUpload.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                    objects.put(exchange.getRequestURI().getPath(), exchange.getRequestBody().readAllBytes());
                    exchange.sendResponseHeaders(200, -1);
                } else {
                    exchange.sendResponseHeaders(405, -1);
                }
            }
        });
        server.start();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        var settings = new AtomicReference<>(new StorageSettings(
                true, endpoint, "bucket-a", "auto", "access-1", "secret-1"));

        try (var storage = new S3AttachmentObjectStorage(settings::get)) {
            byte[] payload = "in-flight-upload-bytes".getBytes(StandardCharsets.UTF_8);
            Path tempFile = tempDir.resolve("inflight.bin");
            Files.write(tempFile, payload);
            String key = TicketAttachmentKeys.buildObjectKey("111", 8, "1441518057536356599", "inflight.bin");

            var uploadFuture = CompletableFuture.runAsync(() ->
                    storage.uploadFile(key, tempFile, payload.length, "application/octet-stream", Duration.ofSeconds(10)));
            assertTrue(uploadEntered.await(5, TimeUnit.SECONDS));

            // Rotate credentials and trigger a concurrent presign (retiring the previous client while upload is active).
            settings.set(new StorageSettings(true, endpoint, "bucket-a", "auto", "access-2", "secret-2"));
            String rotatedUrl = storage.presignDownload(key, "inflight.bin", Duration.ofMinutes(5));
            assertTrue(rotatedUrl.contains("access-2"));

            releaseUpload.countDown();
            uploadFuture.get(5, TimeUnit.SECONDS);
            assertArrayEquals(payload, objects.get("/bucket-a/" + key));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void uploadBudgetAccountsForClientAcquisitionTimeAndIsEnabledOrThrowPropagatesErrors(@TempDir Path tempDir)
            throws Exception {
        var putRequests = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/bucket-a/", exchange -> {
            try (exchange) {
                putRequests.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.start();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        var configured = new StorageSettings(true, endpoint, "bucket-a", "auto", "access-1", "secret-1");

        try {
            // 1. Sub-budget acquisition delay exhausts the upload budget before calling S3.
            try (var slowAcquisitionStorage = new S3AttachmentObjectStorage(() -> {
                long waitUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(5);
                while (System.nanoTime() < waitUntil) {
                    Thread.onSpinWait();
                }
                return configured;
            })) {
                Path tempFile = tempDir.resolve("budget.bin");
                Files.writeString(tempFile, "abc");
                var ex = assertThrows(AttachmentObjectStorage.StorageUnavailableException.class,
                        () -> slowAcquisitionStorage.uploadFile(
                                "guild-111/ticket-1/123-budget.bin", tempFile, 3L, "text/plain", Duration.ofMillis(2)));
                assertTrue(ex.getMessage().contains("budget"));
                assertEquals(0, putRequests.get());
            }

            // 2. isEnabledOrThrow and uploadFile propagate DB settings read errors while isEnabled degrades to false.
            try (var failingSettingsStorage = new S3AttachmentObjectStorage(() -> {
                throw new org.springframework.dao.TransientDataAccessResourceException("postgres unreachable");
            })) {
                Path tempFile = tempDir.resolve("db-fail.bin");
                Files.writeString(tempFile, "abc");
                assertThrows(org.springframework.dao.TransientDataAccessResourceException.class,
                        failingSettingsStorage::isEnabledOrThrow);
                assertThrows(org.springframework.dao.TransientDataAccessResourceException.class,
                        () -> failingSettingsStorage.uploadFile(
                                "guild-111/ticket-1/124-db-fail.bin", tempFile, 3L, "text/plain", Duration.ofSeconds(5)));
                assertFalse(failingSettingsStorage.isEnabled());
            }
        } finally {
            server.stop(0);
        }
    }
}
