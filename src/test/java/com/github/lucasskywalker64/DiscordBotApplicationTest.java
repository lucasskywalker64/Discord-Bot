package com.github.lucasskywalker64;

import com.github.lucasskywalker64.guild.GuildConfiguration;
import com.github.lucasskywalker64.guild.GuildConfigurationRepository;
import org.apache.catalina.connector.Connector;
import org.flywaydb.core.api.FlywayException;
import org.hibernate.tool.schema.spi.SchemaManagementException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

@Testcontainers
class DiscordBotApplicationTest {

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @BeforeEach
    void resetDatabase() throws SQLException {
        try (var connection = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA public CASCADE");
            statement.execute("CREATE SCHEMA public");
        }
    }

    @Test
    void reportsReadyAfterStartup() throws IOException, InterruptedException {
        List<Map<String, Object>> migrations;
        try (var application = startApplication()) {
            assertReady(application);
            var configurations = application.getBean(GuildConfigurationRepository.class);
            configurations.saveAllAndFlush(List.of(
                    new GuildConfiguration("100000000000000001", "200000000000000001"),
                    new GuildConfiguration("100000000000000002", "200000000000000002"),
                    new GuildConfiguration("18446744073709551615", null)));
            var jdbc = application.getBean(JdbcTemplate.class);
            assertThrows(DuplicateKeyException.class, () -> jdbc.update(
                    "INSERT INTO guild_configuration (guild_id) VALUES (?)", "100000000000000001"));
            migrations = appliedMigrations(jdbc);
            assertEquals(24, migrations.size());
            assertEquals("V24__youtube_verification_and_optional_role.sql", migrations.getLast().get("script"));
        }

        try (var application = startApplication()) {
            assertReady(application);
            var configurations = application.getBean(GuildConfigurationRepository.class);
            assertEquals(3, configurations.count());
            assertEquals("200000000000000001", configurations.findById("100000000000000001")
                    .orElseThrow().getMemberCountVoiceChannelId());
            assertEquals("200000000000000002", configurations.findById("100000000000000002")
                    .orElseThrow().getMemberCountVoiceChannelId());
            assertNull(configurations.findById("18446744073709551615")
                    .orElseThrow().getMemberCountVoiceChannelId());
            assertEquals(migrations, appliedMigrations(application.getBean(JdbcTemplate.class)));
        }
    }

    @Test
    void rejectsBrokenMigrationAtStartup() {
        var failure = assertThrows(BeanCreationException.class, () -> {
            try (var _ = startApplication(
                    "--spring.flyway.locations=classpath:db/migration,classpath:db/broken")) {
                // Startup must fail before returning an application context.
            }
        });
        assertHasCause(failure, FlywayException.class);
    }

    @Test
    void rejectsSchemaMismatchInsteadOfRepairingIt() {
        try (var application = startApplication()) {
            application.getBean(JdbcTemplate.class).execute(
                    "ALTER TABLE guild_configuration DROP COLUMN member_count_voice_channel_id");
        }

        var failure = assertThrows(BeanCreationException.class, () -> {
            try (var _ = startApplication()) {
                // Hibernate must validate, rather than change, the migrated schema.
            }
        });
        assertHasCause(failure, SchemaManagementException.class);
    }

    @Test
    void startsWithPasswordFileAndHonorsProbesListenerIsolationAndForwardedHttps(@TempDir Path tempDir)
            throws IOException, InterruptedException {
        Path passwordFile = tempDir.resolve("db_password");
        Files.writeString(passwordFile, postgres.getPassword() + "\n", StandardCharsets.UTF_8);

        try (var application = SpringApplication.run(DiscordBotApplication.class,
                "--server.port=0",
                "--installation.admin.port=0",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password-file=" + passwordFile,
                "--spring.main.banner-mode=off",
                "--logging.level.root=OFF")) {
            int publicPort = ((WebServerApplicationContext) application).getWebServer().getPort();
            int adminPort = adminPort((TomcatWebServer) ((WebServerApplicationContext) application).getWebServer());

            assertProbe(publicPort, "/actuator/health/readiness", 200, "UP");
            assertProbe(publicPort, "/actuator/health/liveness", 200, "UP");

            try (HttpClient client = HttpClient.newHttpClient()) {
                var adminReadiness = client.send(HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + adminPort + "/actuator/health/readiness"))
                        .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(404, adminReadiness.statusCode());

                var adminLiveness = client.send(HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + adminPort + "/actuator/health/liveness"))
                        .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(404, adminLiveness.statusCode());

                var proxiedHttps = client.send(HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + publicPort + "/dashboard/api/session"))
                        .header("X-Forwarded-Proto", "https")
                        .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, proxiedHttps.statusCode());
                List<String> httpsCookies = proxiedHttps.headers().allValues("Set-Cookie");
                assertTrue(httpsCookies.stream().anyMatch(
                                cookie -> cookie.contains("DISCORD_BOT_DASHBOARD_CSRF=") && cookie.contains("Secure")),
                        () -> "Expected Secure CSRF cookie behind HTTPS reverse proxy, got: " + httpsCookies);

                var plainHttp = client.send(HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + publicPort + "/dashboard/api/session"))
                        .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, plainHttp.statusCode());
                List<String> plainCookies = plainHttp.headers().allValues("Set-Cookie");
                assertTrue(plainCookies.stream().anyMatch(
                                cookie -> cookie.contains("DISCORD_BOT_DASHBOARD_CSRF=") && !cookie.contains("Secure")),
                        () -> "Expected non-Secure CSRF cookie for plain loopback HTTP, got: " + plainCookies);
            }
        }
    }

    @Test
    void readinessFailsWhenDatabaseStopsWhileLivenessStaysUp() throws IOException, InterruptedException {
        try (var disposablePostgres = new PostgreSQLContainer("postgres:17-alpine")) {
            disposablePostgres.start();
            try (var application = SpringApplication.run(DiscordBotApplication.class,
                    "--server.port=0",
                    "--installation.admin.port=0",
                    "--spring.datasource.url=" + disposablePostgres.getJdbcUrl(),
                    "--spring.datasource.username=" + disposablePostgres.getUsername(),
                    "--spring.datasource.password=" + disposablePostgres.getPassword(),
                    "--spring.datasource.hikari.connection-timeout=1000",
                    "--spring.datasource.hikari.validation-timeout=1000",
                    "--spring.main.banner-mode=off",
                    "--logging.level.root=OFF")) {
                int publicPort = ((WebServerApplicationContext) application).getWebServer().getPort();
                assertProbe(publicPort, "/actuator/health/readiness", 200, "UP");
                assertProbe(publicPort, "/actuator/health/liveness", 200, "UP");

                disposablePostgres.stop();

                assertProbe(publicPort, "/actuator/health/readiness", 503, "DOWN");
                assertProbe(publicPort, "/actuator/health/liveness", 200, "UP");
            }
        }
    }

    private static ConfigurableApplicationContext startApplication(String... additionalArguments) {
        var arguments = new ArrayList<>(List.of(
                "--server.port=0",
                "--installation.admin.port=0",
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--spring.main.banner-mode=off",
                "--logging.level.root=OFF"));
        arguments.addAll(List.of(additionalArguments));
        return SpringApplication.run(DiscordBotApplication.class, arguments.toArray(String[]::new));
    }

    private static List<Map<String, Object>> appliedMigrations(JdbcTemplate jdbc) {
        return jdbc.queryForList("SELECT * FROM flyway_schema_history ORDER BY installed_rank");
    }

    private static void assertHasCause(Throwable failure, Class<? extends Throwable> expectedType) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (expectedType.isInstance(cause)) {
                return;
            }
        }
        fail("Expected cause " + expectedType.getName() + " in " + failure, failure);
    }

    private static void assertReady(ConfigurableApplicationContext application)
            throws IOException, InterruptedException {
        int port = ((WebServerApplicationContext) application).getWebServer().getPort();
        assertProbe(port, "/actuator/health/readiness", 200, "UP");
    }

    private static void assertProbe(int port, String path, int expectedStatus, String expectedHealth)
            throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5))
                .build();

        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

            assertEquals(expectedStatus, response.statusCode(), response::body);
            var body = new JsonMapper().readTree(response.body());
            assertEquals(expectedHealth, body.path("status").asString());
            assertFalse(body.has("components"), "Health probe should not expose internal component details");
        }
    }

    private static int adminPort(TomcatWebServer server) {
        int publicPort = server.getPort();
        for (Connector connector : server.getTomcat().getService().findConnectors()) {
            if (connector.getLocalPort() != publicPort) {
                return connector.getLocalPort();
            }
        }
        throw new IllegalStateException("Private admin connector not found.");
    }
}
