package com.github.lucasskywalker64.installation;

import com.github.lucasskywalker64.DiscordBotApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatasourcePasswordFileEnvironmentPostProcessorTest {

    private final DatasourcePasswordFileEnvironmentPostProcessor processor =
            new DatasourcePasswordFileEnvironmentPostProcessor();
    private final SpringApplication application = new SpringApplication(DiscordBotApplication.class);

    @Test
    void doesNothingWhenPasswordFileIsNotConfigured() {
        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(
                new MapPropertySource("test", Map.of("spring.datasource.password", "direct-secret")));

        processor.postProcessEnvironment(environment, application);

        assertEquals("direct-secret", environment.getProperty("spring.datasource.password"));
        assertFalse(environment.getPropertySources().contains(
                DatasourcePasswordFileEnvironmentPostProcessor.PROPERTY_SOURCE_NAME));
    }

    @Test
    void loadsPasswordFromFileAndStripsTrailingLineEndings(@TempDir Path tempDir) throws IOException {
        Path secretFile = tempDir.resolve("db_password");
        Files.writeString(secretFile, "s3cr3t-v@lue!\r\n\n", StandardCharsets.UTF_8);

        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(
                new SystemEnvironmentPropertySource("systemEnvTest",
                        Map.of("SPRING_DATASOURCE_PASSWORD_FILE", secretFile.toString())));

        processor.postProcessEnvironment(environment, application);

        assertEquals("s3cr3t-v@lue!", environment.getProperty("spring.datasource.password"));
    }

    @Test
    void rejectsWhenBothPasswordAndPasswordFileAreSet(@TempDir Path tempDir) throws IOException {
        Path secretFile = tempDir.resolve("db_password");
        Files.writeString(secretFile, "file-secret", StandardCharsets.UTF_8);

        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(
                new SystemEnvironmentPropertySource("systemEnvTest", Map.of(
                        "SPRING_DATASOURCE_PASSWORD", "env-secret",
                        "SPRING_DATASOURCE_PASSWORD_FILE", secretFile.toString())));

        var failure = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(environment, application));

        assertTrue(failure.getMessage().contains("not both"));
        assertFalse(failure.getMessage().contains("env-secret"));
        assertFalse(failure.getMessage().contains("file-secret"));
    }

    @Test
    void rejectsBlankPasswordFilePath() {
        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(
                new MapPropertySource("test", Map.of("spring.datasource.password-file", "   ")));

        var failure = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(environment, application));

        assertTrue(failure.getMessage().contains("must not be blank"));
        assertNull(environment.getProperty("spring.datasource.password"));
    }

    @Test
    void rejectsMissingPasswordFile(@TempDir Path tempDir) {
        Path missing = tempDir.resolve("does-not-exist");
        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(
                new MapPropertySource("test", Map.of("spring.datasource.password-file", missing.toString())));

        var failure = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(environment, application));

        assertTrue(failure.getMessage().contains("does not exist"));
    }

    @Test
    void rejectsDirectoryPath(@TempDir Path tempDir) {
        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(
                new MapPropertySource("test", Map.of("spring.datasource.password-file", tempDir.toString())));

        var failure = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(environment, application));

        assertTrue(failure.getMessage().contains("regular file"));
    }

    @Test
    void rejectsEmptyOrWhitespaceOnlySecret(@TempDir Path tempDir) throws IOException {
        Path secretFile = tempDir.resolve("empty_password");
        Files.writeString(secretFile, "   \n", StandardCharsets.UTF_8);

        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(
                new MapPropertySource("test", Map.of("spring.datasource.password-file", secretFile.toString())));

        var failure = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(environment, application));

        assertTrue(failure.getMessage().contains("single-line non-empty password"));
    }

    @Test
    void rejectsMultiLineOrNulPasswordWithoutLeakingSecret(@TempDir Path tempDir) throws IOException {
        Path multiLineFile = tempDir.resolve("multiline_password");
        Files.writeString(multiLineFile, "line-one-secret\nline-two-secret", StandardCharsets.UTF_8);

        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(
                new MapPropertySource("test", Map.of("spring.datasource.password-file", multiLineFile.toString())));

        var multiLineFailure = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(environment, application));
        assertFalse(multiLineFailure.getMessage().contains("line-one-secret"));
        assertFalse(multiLineFailure.getMessage().contains("line-two-secret"));

        Path nulFile = tempDir.resolve("nul_password");
        Files.writeString(nulFile, "before\0after", StandardCharsets.UTF_8);

        var nulEnv = new StandardEnvironment();
        nulEnv.getPropertySources().addFirst(
                new MapPropertySource("test", Map.of("spring.datasource.password-file", nulFile.toString())));

        var nulFailure = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(nulEnv, application));
        assertFalse(nulFailure.getMessage().contains("before"));
    }

    @Test
    void rejectsOversizedPasswordFile(@TempDir Path tempDir) throws IOException {
        Path hugeFile = tempDir.resolve("huge_password");
        Files.writeString(hugeFile, "a".repeat(5000), StandardCharsets.UTF_8);

        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(
                new MapPropertySource("test", Map.of("spring.datasource.password-file", hugeFile.toString())));

        var failure = assertThrows(IllegalStateException.class,
                () -> processor.postProcessEnvironment(environment, application));

        assertTrue(failure.getMessage().contains("maximum allowed size"));
    }
}
