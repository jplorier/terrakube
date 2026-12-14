package io.terrakube.executor.plugin.tfstate.configuration;

import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.google.auth.Credentials;
import com.google.auth.oauth2.GoogleCredentials;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageOptions;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.executor.plugin.tfstate.StorageRetryMetrics;
import io.terrakube.executor.plugin.tfstate.TerraformOutputPathService;
import io.terrakube.executor.plugin.tfstate.TerraformState;
import io.terrakube.executor.plugin.tfstate.TerraformStateMetadataService;
import io.terrakube.executor.plugin.tfstate.TerraformStatePathService;
import io.terrakube.executor.plugin.tfstate.api.ApiTerraformStateImpl;
import io.terrakube.executor.plugin.tfstate.aws.AwsTerraformStateImpl;
import io.terrakube.executor.plugin.tfstate.aws.AwsTerraformStateProperties;
import io.terrakube.executor.plugin.tfstate.azure.AzureTerraformStateImpl;
import io.terrakube.executor.plugin.tfstate.azure.AzureTerraformStateProperties;
import io.terrakube.executor.plugin.tfstate.gcp.GcpTerraformStateImpl;
import io.terrakube.executor.plugin.tfstate.gcp.GcpTerraformStateProperties;
import io.terrakube.executor.plugin.tfstate.http.HttpTerraformStateImpl;
import io.terrakube.executor.plugin.tfstate.local.LocalTerraformStateImpl;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.binary.Base64;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;

@Slf4j
@AllArgsConstructor
@Configuration
@EnableConfigurationProperties({
        TerraformStateProperties.class,
        AzureTerraformStateProperties.class,
        AwsTerraformStateProperties.class,
        GcpTerraformStateProperties.class
})
@ConditionalOnMissingBean(TerraformState.class)
public class TerraformStateAutoConfiguration {

    @Bean
    public TerraformState terraformState(
            TerrakubeClient terrakubeClient,
            TerraformStateProperties terraformStateProperties,
            AzureTerraformStateProperties azureTerraformStateProperties,
            AwsTerraformStateProperties awsTerraformStateProperties,
            GcpTerraformStateProperties gcpTerraformStateProperties,
            TerraformStatePathService terraformStatePathService,
            TerraformOutputPathService terraformOutputPathService,
            TerraformStateMetadataService terraformStateMetadataService,
            StorageRetryMetrics storageRetryMetrics,
            @org.springframework.beans.factory.annotation.Autowired(required = false) io.terrakube.executor.service.workspace.security.WorkspaceSecurity workspaceSecurity) {
        TerraformState terraformState = null;

        if (terraformStateProperties != null)
            switch (terraformStateProperties.getType()) {
                case AzureTerraformStateImpl:
                    BlobServiceClient blobServiceClient = new BlobServiceClientBuilder()
                            .connectionString(
                                    String.format("DefaultEndpointsProtocol=https;AccountName=%s;AccountKey=%s;EndpointSuffix=core.windows.net",
                                            azureTerraformStateProperties.getStorageAccountName(),
                                            azureTerraformStateProperties.getStorageAccessKey())
                            ).buildClient();

                    terraformState = AzureTerraformStateImpl.builder()
                            .resourceGroupName(azureTerraformStateProperties.getResourceGroupName())
                            .storageAccountName(azureTerraformStateProperties.getStorageAccountName())
                            .storageContainerName(azureTerraformStateProperties.getStorageContainerName())
                            .storageAccessKey(azureTerraformStateProperties.getStorageAccessKey())
                            .blobServiceClient(blobServiceClient)
                            .terrakubeClient(terrakubeClient)
                            .terraformOutputPathService(terraformOutputPathService)
                            .terraformStatePathService(terraformStatePathService)
                            .terraformStateMetadataService(terraformStateMetadataService)
                            .storageRetryMetrics(storageRetryMetrics)
                            .build();
                    break;
                case AwsTerraformStateImpl:
                    S3Client s3client = null;

                    if (awsTerraformStateProperties.isEnableRoleAuthentication()) {
                        log.info("Creating AWS SDK with default credentials");
                        s3client = S3Client.builder()
                                .region(Region.of(awsTerraformStateProperties.getRegion()))
                                .credentialsProvider(DefaultCredentialsProvider.create())
                                .build();
                    } else if (awsTerraformStateProperties.getEndpoint() != null && !awsTerraformStateProperties.getEndpoint().isEmpty()) {
                        log.info("Creating AWS with custom endpoint and custom credentials");

                        // Checksum behavior must be configured on the client only; setting it on
                        // S3Configuration as well makes the SDK throw at build time (#3528).
                        S3Configuration serviceConfiguration = S3Configuration.builder()
                                .pathStyleAccessEnabled(awsTerraformStateProperties.isPathStyleAccessEnabled())
                                .chunkedEncodingEnabled(awsTerraformStateProperties.isChunkedEncodingEnabled())
                                .build();

                        s3client = S3Client.builder()
                                .credentialsProvider(StaticCredentialsProvider.create(getAwsBasicCredentials(awsTerraformStateProperties)))
                                .region(Region.of(awsTerraformStateProperties.getEndpointRegion()))
                                .endpointOverride(URI.create(awsTerraformStateProperties.getEndpoint()))
                                .serviceConfiguration(serviceConfiguration)
                                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                                .responseChecksumValidation(responseChecksumValidation(awsTerraformStateProperties.isChecksumValidationEnabled()))
                                .build();
                    } else {
                        log.info("Creating AWS SDK with custom credentials");
                        s3client = S3Client.builder()
                                .region(Region.of(awsTerraformStateProperties.getRegion()))
                                .credentialsProvider(StaticCredentialsProvider.create(getAwsBasicCredentials(awsTerraformStateProperties)))
                                .build();
                    }


                    terraformState = AwsTerraformStateImpl.builder()
                            .s3client(s3client)
                            .endpoint(!awsTerraformStateProperties.getEndpoint().equals("") ? awsTerraformStateProperties.getEndpoint(): null)
                            .bucketName(awsTerraformStateProperties.getBucketName())
                            .accessKey(awsTerraformStateProperties.getAccessKey())
                            .secretKey(awsTerraformStateProperties.getSecretKey())
                            .region(Region.of(awsTerraformStateProperties.getRegion()))
                            .includeBackendKeys(awsTerraformStateProperties.isIncludeBackendKeys())
                            .useLockfile(awsTerraformStateProperties.isUseLockfile())
                            .pathStyleAccessEnabled(awsTerraformStateProperties.isPathStyleAccessEnabled())
                            .terrakubeClient(terrakubeClient)
                            .terraformStatePathService(terraformStatePathService)
                            .terraformOutputPathService(terraformOutputPathService)
                            .terraformStateMetadataService(terraformStateMetadataService)
                            .storageRetryMetrics(storageRetryMetrics)
                            .build();
                    break;
                case GcpTerraformStateImpl:
                    try {
                        log.info("GCP Credentials Base64 {} length", gcpTerraformStateProperties.getCredentials().length());
                        Credentials gcpCredentials = GoogleCredentials.fromStream(
                                new ByteArrayInputStream(
                                        Base64.decodeBase64(gcpTerraformStateProperties.getCredentials())
                                )
                        );
                        Storage gcpStorage = StorageOptions.newBuilder()
                                .setCredentials(gcpCredentials)
                                .setProjectId(gcpTerraformStateProperties.getProjectId())
                                .build()
                                .getService();

                        terraformState = GcpTerraformStateImpl.builder().storage(gcpStorage)
                                .terraformStatePathService(terraformStatePathService)
                                .terraformOutputPathService(terraformOutputPathService)
                                .bucketName(gcpTerraformStateProperties.getBucketName())
                                .credentials(gcpTerraformStateProperties.getCredentials())
                                .terrakubeClient(terrakubeClient)
                                .terraformStateMetadataService(terraformStateMetadataService)
                                .storageRetryMetrics(storageRetryMetrics)
                                .build();
                    } catch (IOException e) {
                        log.error(e.getMessage());
                    }
                    break;
                case HttpTerraformStateImpl:
                    TerraformState localDelegate = LocalTerraformStateImpl.builder()
                            .terrakubeClient(terrakubeClient)
                            .terraformStatePathService(terraformStatePathService)
                            .terraformOutputPathService(terraformOutputPathService)
                            .terraformStateMetadataService(terraformStateMetadataService)
                            .storageRetryMetrics(storageRetryMetrics)
                            .workspaceSecurity(workspaceSecurity)
                            .build();
                    terraformState = HttpTerraformStateImpl.builder()
                            .terraformStatePathService(terraformStatePathService)
                            .workspaceSecurity(workspaceSecurity)
                            .delegate(localDelegate)
                            .tokenTtlMinutes(terraformStateProperties != null ? terraformStateProperties.getHttpTokenTtlMinutes() : 360)
                            .build();
                    break;
                case ApiTerraformStateImpl:
                    // For an executor that reaches the API and nothing else: no object storage, no shared volume.
                    if (workspaceSecurity == null) {
                        throw new IllegalStateException("TerraformStateType=ApiTerraformStateImpl needs the executor's WorkspaceSecurity to sign its requests to the API");
                    }
                    TerraformState apiDelegate = ApiTerraformStateImpl.builder()
                            .apiUrl(terraformStatePathService.getApiUrl())
                            .terrakubeClient(terrakubeClient)
                            .terraformStatePathService(terraformStatePathService)
                            .terraformOutputPathService(terraformOutputPathService)
                            .terraformStateMetadataService(terraformStateMetadataService)
                            .storageRetryMetrics(storageRetryMetrics)
                            .workspaceSecurity(workspaceSecurity)
                            .connectTimeout(Duration.ofSeconds(terraformStateProperties.getApiConnectTimeoutSeconds()))
                            .requestTimeout(Duration.ofSeconds(terraformStateProperties.getApiRequestTimeoutSeconds()))
                            .outageTolerance(Duration.ofSeconds(Math.max(0, terraformStateProperties.getApiOutageToleranceSeconds())))
                            .outboxDirectory(outboxDirectory(terraformStateProperties.getApiOutboxDirectory()))
                            .build();
                    terraformState = HttpTerraformStateImpl.builder()
                            .terraformStatePathService(terraformStatePathService)
                            .workspaceSecurity(workspaceSecurity)
                            .delegate(apiDelegate)
                            .outageTolerance(cliRetryWindow(terraformStateProperties))
                            .tokenTtlMinutes(terraformStateProperties.getHttpTokenTtlMinutes())
                            .build();
                    break;
                default:
                    terraformState = LocalTerraformStateImpl.builder()
                            .terrakubeClient(terrakubeClient)
                            .terraformStatePathService(terraformStatePathService)
                            .terraformOutputPathService(terraformOutputPathService)
                            .terraformStateMetadataService(terraformStateMetadataService)
                            .storageRetryMetrics(storageRetryMetrics)
                            .workspaceSecurity(workspaceSecurity)
                            .build();
            }
        else
            terraformState = LocalTerraformStateImpl.builder()
                    .terrakubeClient(terrakubeClient)
                    .terraformStatePathService(terraformStatePathService)
                    .terraformStateMetadataService(terraformStateMetadataService)
                    .storageRetryMetrics(storageRetryMetrics)
                    .workspaceSecurity(workspaceSecurity)
                    .build();
        if (terraformStateProperties != null && terraformStateProperties.isHttpBackend()
                && terraformState != null && !(terraformState instanceof HttpTerraformStateImpl)) {
            log.info("Wrapping {} with HttpTerraformStateImpl for HTTP backend override generation",
                    terraformState.getClass().getSimpleName());
            terraformState = HttpTerraformStateImpl.builder()
                    .terraformStatePathService(terraformStatePathService)
                    .workspaceSecurity(workspaceSecurity)
                    .delegate(terraformState)
                    .tokenTtlMinutes(terraformStateProperties.getHttpTokenTtlMinutes())
                    .build();
        }
        return terraformState;
    }

    static ResponseChecksumValidation responseChecksumValidation(boolean checksumValidationEnabled) {
        return checksumValidationEnabled
                ? ResponseChecksumValidation.WHEN_SUPPORTED
                : ResponseChecksumValidation.WHEN_REQUIRED;
    }

    private AwsBasicCredentials getAwsBasicCredentials(AwsTerraformStateProperties awsTerraformStateProperties) {
        return AwsBasicCredentials.create(awsTerraformStateProperties.getAccessKey(), awsTerraformStateProperties.getSecretKey());
    }

    // While the CLI retries, the new state exists only in its memory, and a restart of the executor loses it. With
    // a persistent outbox the CLI gives up after two minutes instead: it then leaves errored.tfstate, which the
    // executor keeps in the outbox and sends for the rest of the tolerance.
    private static Duration cliRetryWindow(TerraformStateProperties properties) {
        Duration tolerance = Duration.ofSeconds(Math.max(0, properties.getApiOutageToleranceSeconds()));
        boolean persistentOutbox = properties.getApiOutboxDirectory() != null && !properties.getApiOutboxDirectory().isBlank();
        Duration cap = Duration.ofMinutes(2);
        return persistentOutbox && tolerance.compareTo(cap) > 0 ? cap : tolerance;
    }

    /** The outbox of ApiTerraformStateImpl, created now so a directory that cannot be written stops the executor at start. */
    private static java.nio.file.Path outboxDirectory(String configured) {
        if (configured == null || configured.isBlank()) {
            return null;
        }
        try {
            java.nio.file.Path directory = java.nio.file.Files.createDirectories(java.nio.file.Path.of(configured));
            if (!java.nio.file.Files.isWritable(directory)) {
                throw new IllegalStateException("ExecutorOutboxDirectory " + directory + " is not writable");
            }
            return directory;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Could not create ExecutorOutboxDirectory " + configured + ": " + e.getMessage(), e);
        }
    }
}
