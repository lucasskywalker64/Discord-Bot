package com.github.lucasskywalker64.youtube;

import com.github.lucasskywalker64.DiscordBotApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Testcontainers
class YouTubeNotificationsHttpTest {

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @Test
    void rejectsMalformedVerificationAndDoesNotConfirmUnknownCallback() throws Exception {
        try (var app = SpringApplication.run(DiscordBotApplication.class,
                "--server.port=0", "--installation.admin.port=0",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword());
             var http = HttpClient.newHttpClient()) {
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            String callback = "http://127.0.0.1:" + port
                    + "/api/webhooks/youtube/751970d8-677c-4c79-a274-9cfd4824d07b";
            assertEquals(400, get(http, callback + "?hub.mode=subscribe").statusCode());
            var unknown = get(http, callback + "?hub.mode=subscribe&hub.challenge=example"
                    + "&hub.topic=https%3A%2F%2Fwww.youtube.com%2Fxml%2Ffeeds%2Fvideos.xml%3Fchannel_id%3DUCabc"
                    + "&hub.lease_seconds=3600");
            assertEquals(404, unknown.statusCode());
        }
    }

    private static HttpResponse<String> get(HttpClient http, String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }
}
