package com.github.lucasskywalker64.guild.ticket.transcript;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.StorageSettings;
import jakarta.annotation.PreDestroy;
import jakarta.persistence.PersistenceException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Component
public class S3AttachmentObjectStorage implements AttachmentObjectStorage, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(S3AttachmentObjectStorage.class);
    private static final Duration DEFAULT_UPLOAD_TIMEOUT = Duration.ofSeconds(30);
    private static final String DEFAULT_CONTENT_TYPE = "application/octet-stream";

    private final Supplier<StorageSettings> settingsSupplier;
    private final Object clientLock = new Object();
    private @Nullable CachedClients cached;

    @Autowired
    public S3AttachmentObjectStorage(InstallationConfigurationService installation) {
        this(Objects.requireNonNull(installation, "installation")::storageSettings);
    }

    S3AttachmentObjectStorage(Supplier<StorageSettings> settingsSupplier) {
        this.settingsSupplier = Objects.requireNonNull(settingsSupplier, "settingsSupplier");
    }

    @Override
    public boolean isEnabled() {
        try {
            return isEnabledOrThrow();
        } catch (RuntimeException failure) {
            log.warn("Failed reading installation storage configuration", failure);
            return false;
        }
    }

    @Override
    public boolean isEnabledOrThrow() {
        StorageSettings settings = settingsSupplier.get();
        if (!settings.isConfigured()) {
            close();
            return false;
        }
        return true;
    }

    @Override
    public @Nullable String configuredEndpointOrigin() {
        try {
            StorageSettings settings = settingsSupplier.get();
            if (!settings.isConfigured()) {
                close();
                return null;
            }
            URI uri = URI.create(settings.endpoint());
            if (uri.getScheme() == null || uri.getHost() == null) {
                return null;
            }
            int port = uri.getPort();
            return port > 0
                    ? uri.getScheme() + "://" + uri.getHost() + ":" + port
                    : uri.getScheme() + "://" + uri.getHost();
        } catch (RuntimeException failure) {
            log.warn("Failed resolving configured storage endpoint origin", failure);
            return null;
        }
    }

    @Override
    public void uploadFile(String objectKey, Path file, long contentLength, String contentType, Duration timeout) {
        Objects.requireNonNull(objectKey, "objectKey");
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(timeout, "timeout");
        if (contentLength < 0) {
            throw new IllegalArgumentException("contentLength must be >= 0");
        }
        long timeoutNanos = timeout.toNanos();
        if (timeoutNanos <= 0L) {
            throw new StorageUnavailableException("Attachment upload time budget exceeded");
        }
        long deadlineNanos = System.nanoTime() + timeoutNanos;
        String effectiveContentType = (contentType == null || contentType.isBlank())
                ? DEFAULT_CONTENT_TYPE
                : contentType.strip();
        CachedClients active = acquireActiveClients();
        try {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs < 1L) {
                throw new StorageUnavailableException("Attachment upload time budget exceeded");
            }
            Duration effectiveTimeout = Duration.ofMillis(remainingMs);
            PutObjectRequest request = PutObjectRequest.builder()
                    .bucket(active.settings().bucket())
                    .key(objectKey)
                    .contentLength(contentLength)
                    .contentType(effectiveContentType)
                    .overrideConfiguration(config -> config.apiCallTimeout(effectiveTimeout))
                    .build();
            active.client().putObject(request, RequestBody.fromFile(file));
        } catch (StorageUnavailableException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new StorageUnavailableException("Failed uploading attachment to object storage", failure);
        } finally {
            active.release();
        }
    }

    @Override
    public String presignDownload(String objectKey, String originalFileName, Duration duration) {
        Objects.requireNonNull(objectKey, "objectKey");
        Objects.requireNonNull(duration, "duration");
        String disposition = TicketAttachmentKeys.attachmentContentDisposition(originalFileName);
        CachedClients active = acquireActiveClients();
        try {
            GetObjectRequest getRequest = GetObjectRequest.builder()
                    .bucket(active.settings().bucket())
                    .key(objectKey)
                    .responseContentDisposition(disposition)
                    .build();
            GetObjectPresignRequest presignRequest = GetObjectPresignRequest.builder()
                    .signatureDuration(duration)
                    .getObjectRequest(getRequest)
                    .build();
            return active.presigner().presignGetObject(presignRequest).url().toString();
        } catch (RuntimeException failure) {
            throw new StorageUnavailableException("Failed presigning attachment download URL", failure);
        } finally {
            active.release();
        }
    }

    @Override
    @PreDestroy
    public void close() {
        CachedClients toRetire;
        synchronized (clientLock) {
            toRetire = cached;
            cached = null;
        }
        if (toRetire != null) {
            toRetire.retire();
        }
    }

    boolean hasCachedClients() {
        synchronized (clientLock) {
            return cached != null;
        }
    }

    private CachedClients acquireActiveClients() {
        StorageSettings settings;
        try {
            settings = settingsSupplier.get();
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new StorageUnavailableException("Unable to read installation storage settings", failure);
        }
        if (!settings.isConfigured()) {
            close();
            throw new StorageUnavailableException("Attachment storage is disabled");
        }
        CachedClients stale = null;
        CachedClients acquired;
        synchronized (clientLock) {
            if (cached != null && cached.settings().equals(settings) && cached.tryAcquire()) {
                return cached;
            }
            CachedClients created = buildClients(settings);
            created.tryAcquire();
            stale = cached;
            cached = created;
            acquired = created;
        }
        if (stale != null) {
            stale.retire();
        }
        return acquired;
    }

    private static CachedClients buildClients(StorageSettings settings) {
        try {
            URI endpoint = URI.create(settings.endpoint());
            Region region = Region.of(settings.region());
            var credentials = StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(settings.accessKey(), settings.secretKey()));
            var s3Config = S3Configuration.builder()
                    .pathStyleAccessEnabled(true)
                    .chunkedEncodingEnabled(false)
                    .build();
            S3Client client = S3Client.builder()
                    .endpointOverride(endpoint)
                    .region(region)
                    .serviceConfiguration(s3Config)
                    .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                    .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                    .credentialsProvider(credentials)
                    .overrideConfiguration(config -> config
                            .apiCallTimeout(DEFAULT_UPLOAD_TIMEOUT)
                            .retryStrategy(StandardRetryStrategy.builder().maxAttempts(2).build()))
                    .build();
            S3Presigner presigner = S3Presigner.builder()
                    .endpointOverride(endpoint)
                    .region(region)
                    .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                    .credentialsProvider(credentials)
                    .build();
            return new CachedClients(settings, client, presigner);
        } catch (SdkException | IllegalArgumentException failure) {
            throw new StorageUnavailableException("Invalid S3 storage configuration", failure);
        }
    }

    private static final class CachedClients {
        private final StorageSettings settings;
        private final S3Client client;
        private final S3Presigner presigner;
        private int activeCalls;
        private boolean retired;
        private boolean closed;

        CachedClients(StorageSettings settings, S3Client client, S3Presigner presigner) {
            this.settings = settings;
            this.client = client;
            this.presigner = presigner;
        }

        StorageSettings settings() {
            return settings;
        }

        S3Client client() {
            return client;
        }

        S3Presigner presigner() {
            return presigner;
        }

        synchronized boolean tryAcquire() {
            if (retired || closed) {
                return false;
            }
            activeCalls++;
            return true;
        }

        void release() {
            boolean shouldClose;
            synchronized (this) {
                activeCalls--;
                shouldClose = retired && activeCalls == 0 && !closed;
                if (shouldClose) {
                    closed = true;
                }
            }
            if (shouldClose) {
                closeQuietly();
            }
        }

        void retire() {
            boolean shouldClose;
            synchronized (this) {
                retired = true;
                shouldClose = activeCalls == 0 && !closed;
                if (shouldClose) {
                    closed = true;
                }
            }
            if (shouldClose) {
                closeQuietly();
            }
        }

        private void closeQuietly() {
            try {
                presigner.close();
            } catch (RuntimeException failure) {
                log.warn("Failed closing retired S3 presigner", failure);
            }
            try {
                client.close();
            } catch (RuntimeException failure) {
                log.warn("Failed closing retired S3 client", failure);
            }
        }
    }
}
