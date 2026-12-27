package com.github.lucasskywalker64.installation;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Map;

public final class DatasourcePasswordFileEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String PASSWORD_PROPERTY = "spring.datasource.password";
    static final String PASSWORD_FILE_PROPERTY = "spring.datasource.password-file";
    static final String PROPERTY_SOURCE_NAME = "datasourcePasswordFile";
    private static final long MAX_PASSWORD_FILE_BYTES = 4096;

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        var binder = Binder.get(environment);
        var fileBinding = binder.bind(PASSWORD_FILE_PROPERTY, String.class);
        if (!fileBinding.isBound()) {
            return;
        }

        String rawPath = fileBinding.get();
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalStateException(PASSWORD_FILE_PROPERTY + " must not be blank.");
        }

        if (binder.bind(PASSWORD_PROPERTY, String.class).isBound()) {
            throw new IllegalStateException(
                    "Configure either " + PASSWORD_PROPERTY + " or " + PASSWORD_FILE_PROPERTY + ", not both.");
        }

        Path path = resolvePath(rawPath.strip());
        String password = readPassword(path);
        environment.getPropertySources().addFirst(
                new MapPropertySource(PROPERTY_SOURCE_NAME, Map.of(PASSWORD_PROPERTY, password)));
    }

    private static Path resolvePath(String rawPath) {
        try {
            return Path.of(rawPath);
        } catch (InvalidPathException ex) {
            throw new IllegalStateException("Invalid " + PASSWORD_FILE_PROPERTY + " path: " + rawPath, ex);
        }
    }

    private static String readPassword(Path path) {
        if (!Files.exists(path)) {
            throw new IllegalStateException(PASSWORD_FILE_PROPERTY + " does not exist: " + path);
        }
        if (!Files.isRegularFile(path)) {
            throw new IllegalStateException(PASSWORD_FILE_PROPERTY + " must be a regular file: " + path);
        }
        if (!Files.isReadable(path)) {
            throw new IllegalStateException(PASSWORD_FILE_PROPERTY + " is not readable: " + path);
        }

        String rawContent;
        try {
            if (Files.size(path) > MAX_PASSWORD_FILE_BYTES) {
                throw new IllegalStateException(
                        PASSWORD_FILE_PROPERTY + " exceeds maximum allowed size of " + MAX_PASSWORD_FILE_BYTES + " bytes: " + path);
            }
            rawContent = Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to read " + PASSWORD_FILE_PROPERTY + ": " + path, ex);
        }

        String password = stripTrailingLineEndings(rawContent);
        if (password.isBlank() || password.indexOf('\n') >= 0 || password.indexOf('\r') >= 0 || password.indexOf('\0') >= 0) {
            throw new IllegalStateException(
                    PASSWORD_FILE_PROPERTY + " must contain a single-line non-empty password: " + path);
        }
        return password;
    }

    private static String stripTrailingLineEndings(String value) {
        int end = value.length();
        while (end > 0 && (value.charAt(end - 1) == '\n' || value.charAt(end - 1) == '\r')) {
            end--;
        }
        return value.substring(0, end);
    }
}
