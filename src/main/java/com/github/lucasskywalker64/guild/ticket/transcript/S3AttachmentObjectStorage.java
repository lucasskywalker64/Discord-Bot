package com.github.lucasskywalker64.guild.ticket.transcript;

import com.github.lucasskywalker64.installation.InstallationConfigurationService;
import com.github.lucasskywalker64.installation.InstallationConfigurationService.StorageSettings;
import jakarta.annotation.PreDestroy;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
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
import java.util.function.Supplier;

@Component
public class S3AttachmentObjectStorage implements AttachmentObjectStorage, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(S3AttachmentObjectStorage.class);
    private static final Duration UPLOAD_TIMEOUT = Duration.ofSeconds(30);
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
            return settingsSupplier.get().isConfigured();
        } catch (RuntimeException failure) {
            log.warn("Failed reading installation storage configuration", failure);
            return false;
        }
    }

    @Override
    public @Nullable String configuredEndpointOrigin() {
        try {
            StorageSettings settings = settingsSupplier.get();
            if (!settings.isConfigured()) {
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
        } catch (RuntimeException _) {
            return null;
        }
    }

    @Override
    public void uploadFile(String objectKey, Path file, long contentLength, String contentType) {
        Objects.requireNonNull(objectKey, "objectKey");
        Objects.requireNonNull(file, "file");
        if (contentLength < 0) {
            throw new IllegalArgumentException("contentLength must be >= 0");
        }
        CachedClients active = activeClients();
        String effectiveContentType = (contentType == null || contentType.isBlank())
                ? DEFAULT_CONTENT_TYPE
                : contentType.strip();
        try {
            PutObjectRequest request = PutObjectRequest.builder()
                    .bucket(active.settings().bucket())
                    .key(objectKey)
                    .contentLength(contentLength)
                    .contentType(effectiveContentType)
                    .build();
            active.client().putObject(request, RequestBody.fromFile(file));
        } catch (SdkException | IllegalArgumentException failure) {
            throw new StorageUnavailableException("Failed uploading attachment to object storage", failure);
        }
    }

    @Override
    public String presignDownload(String objectKey, String originalFileName, Duration duration) {
        Objects.requireNonNull(objectKey, "objectKey");
        Objects.requireNonNull(duration, "duration");
        CachedClients active = activeClients();
        String disposition = TicketAttachmentKeys.attachmentContentDisposition(originalFileName);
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
        } catch (SdkException | IllegalArgumentException failure) {
            throw new StorageUnavailableException("Failed presigning attachment download URL", failure);
        }
    }

    @PreDestroy
    public void close() {
        CachedClients toClose;
        synchronized (clientLock) {
            toClose = cached;
            cached = null;
        }
        if (toClose != null) {
            toClose.closeQuietly();
        }
    }

    private CachedClients activeClients() {
        StorageSettings settings;
        try {
            settings = settingsSupplier.get();
        } catch (RuntimeException failure) {
            throw new StorageUnavailableException("Unable to read installation storage settings", failure);
        }
        if (!settings.isConfigured()) {
            throw new StorageUnavailableException("Attachment storage is disabled");
        }
        CachedClients stale = null;
        CachedClients result;
        synchronized (clientLock) {
            if (cached != null && cached.settings().equals(settings)) {
                return cached;
            }
            CachedClients created = buildClients(settings);
            stale = cached;
            cached = created;
            result = created;
        }
        if (stale != null) {
            stale.closeQuietly();
        }
        return result;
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
                            .apiCallTimeout(UPLOAD_TIMEOUT)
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

    private record CachedClients(StorageSettings settings, S3Client client, S3Presigner presigner) {
        void closeQuietly() {
            try {
                presigner.close();
            } catch (RuntimeException _) {
            }
            try {
                client.close();
            } catch (RuntimeException _) {
            }
        }
    }
}
