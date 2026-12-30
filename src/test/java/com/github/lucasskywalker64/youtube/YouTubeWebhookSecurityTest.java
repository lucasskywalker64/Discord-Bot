package com.github.lucasskywalker64.youtube;

import com.github.lucasskywalker64.youtube.YouTubeNotificationsRepository.Source;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class YouTubeWebhookSecurityTest {

    private static final UUID CALLBACK_ID = UUID.fromString("751970d8-677c-4c79-a274-9cfd4824d07b");
    private static final String CHANNEL_ID = "UC1234567890123456789012";
    private static final String WEBHOOK_SECRET = "youtube-webhook-test-secret";

    @Test
    void rejectsMissingTamperedOversizedAndXxePayloads() throws Exception {
        var subscriptions = mock(YouTubeSubscriptions.class);
        var source = mock(Source.class);
        when(source.secret()).thenReturn(WEBHOOK_SECRET);
        when(source.channelId()).thenReturn(CHANNEL_ID);
        when(subscriptions.verifiedSource(CALLBACK_ID)).thenReturn(source);

        var controller = new YouTubeWebhookController(subscriptions);
        byte[] validFeed = """
                <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns="http://www.w3.org/2005/Atom">
                  <entry>
                    <yt:videoId>dQw4w9WgXcQ</yt:videoId>
                    <yt:channelId>UC1234567890123456789012</yt:channelId>
                  </entry>
                </feed>
                """.getBytes(StandardCharsets.UTF_8);

        // Missing signature -> 403
        assertEquals(HttpStatus.FORBIDDEN, controller.receive(CALLBACK_ID, postRequest(validFeed, null)).getStatusCode());

        // Unsupported algorithm / tampered signature -> 403
        assertEquals(HttpStatus.FORBIDDEN,
                controller.receive(CALLBACK_ID, postRequest(validFeed, "md5=deadbeef")).getStatusCode());
        assertEquals(HttpStatus.FORBIDDEN,
                controller.receive(CALLBACK_ID, postRequest(validFeed, "sha256=" + "0".repeat(64))).getStatusCode());

        // Oversized payload (> 256 KiB) -> 413
        byte[] oversized = new byte[256 * 1024 + 1];
        assertEquals(HttpStatus.CONTENT_TOO_LARGE,
                controller.receive(CALLBACK_ID, postRequest(oversized, signSha256(oversized))).getStatusCode());

        // Properly HMAC-signed internal-entity DOCTYPE (would yield a valid video ID if DOCTYPE were allowed) -> 400
        byte[] internalEntity = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE feed [<!ENTITY xxe "dQw4w9WgXcQ">]>
                <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns="http://www.w3.org/2005/Atom">
                  <entry>
                    <yt:videoId>&xxe;</yt:videoId>
                    <yt:channelId>UC1234567890123456789012</yt:channelId>
                  </entry>
                </feed>
                """.getBytes(StandardCharsets.UTF_8);
        assertEquals(HttpStatus.BAD_REQUEST,
                controller.receive(CALLBACK_ID, postRequest(internalEntity, signSha256(internalEntity))).getStatusCode());

        // Properly HMAC-signed external-entity XXE payload -> 400 (DOCTYPE blocked)
        byte[] xxe = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE feed [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns="http://www.w3.org/2005/Atom">
                  <entry>
                    <yt:videoId>&xxe;</yt:videoId>
                    <yt:channelId>UC1234567890123456789012</yt:channelId>
                  </entry>
                </feed>
                """.getBytes(StandardCharsets.UTF_8);
        assertEquals(HttpStatus.BAD_REQUEST,
                controller.receive(CALLBACK_ID, postRequest(xxe, signSha256(xxe))).getStatusCode());

        verify(subscriptions, never()).receive(any(), any());

        // Positive control: identical valid feed with valid signature succeeds -> 204 and invokes receive
        assertEquals(HttpStatus.NO_CONTENT,
                controller.receive(CALLBACK_ID, postRequest(validFeed, signSha256(validFeed))).getStatusCode());
        verify(subscriptions).receive(source, Set.of("dQw4w9WgXcQ"));
    }

    private static HttpServletRequest postRequest(byte[] body, String signature) throws IOException {
        var req = mock(HttpServletRequest.class);
        when(req.getHeader("X-Hub-Signature")).thenReturn(signature);
        var bytes = new ByteArrayInputStream(body);
        when(req.getInputStream()).thenReturn(new ServletInputStream() {
            @Override
            public boolean isFinished() {
                return bytes.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener readListener) {
            }

            @Override
            public int read() {
                return bytes.read();
            }
        });
        return req;
    }

    private static String signSha256(byte[] body) throws Exception {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    }
}
