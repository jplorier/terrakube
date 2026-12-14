package io.terrakube.executor.plugin.tfstate.http;

import io.terrakube.executor.plugin.tfstate.ArtifactVerificationException;
import io.terrakube.executor.plugin.tfstate.TerraformState;
import io.terrakube.executor.plugin.tfstate.TerraformStatePathService;
import io.terrakube.executor.plugin.tfstate.api.ApiDelivery;
import io.terrakube.executor.plugin.tfstate.api.ApiTerraformStateImpl;
import io.terrakube.executor.service.logs.StepOutputBuffer;
import io.terrakube.executor.service.logs.StepOutputPartWriter;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import lombok.Builder;
import lombok.Getter;
import lombok.NonNull;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.text.TextStringBuilder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

@Slf4j
@Builder
@Getter
@Setter
public class HttpTerraformStateImpl implements TerraformState {

    private static final String BACKEND_FILE_NAME = "terrakube_override.tf";
    private static final String HTTP_BACKEND_USERNAME = "terraform";
    private static final String TF_HTTP_USERNAME = "TF_HTTP_USERNAME";
    private static final String TF_HTTP_PASSWORD = "TF_HTTP_PASSWORD";

    @Builder.Default
    private int tokenTtlMinutes = 360;

    @NonNull
    private TerraformStatePathService terraformStatePathService;

    @Builder.Default
    private WorkspaceSecurity workspaceSecurity = null;

    @Builder.Default
    private TerraformState delegate = null;

    /**
     * How long the Terraform CLI keeps retrying the HTTP backend (TF_HTTP_RETRY_*) when the API does not answer.
     * Zero keeps the CLI's own default of two retries.
     */
    @Builder.Default
    private Duration outageTolerance = Duration.ZERO;

    @Override
    public String getBackendStateFile(String organizationId, String workspaceId, File workingDirectory, String terraformVersion) {
        return getBackendStateFile(organizationId, workspaceId, null, null, workingDirectory, terraformVersion);
    }

    @Override
    public String getBackendStateFile(String organizationId, String workspaceId, String jobId, String stepId, File workingDirectory, String terraformVersion) {
        log.info("Generating HTTP backend override file for terraform {}", terraformVersion);
        String httpBackend = BACKEND_FILE_NAME;
        try {
            String backendAddress = terraformStatePathService.getStateHttpBackendPath(organizationId, workspaceId);

            TextStringBuilder httpBackendHcl = new TextStringBuilder();
            httpBackendHcl.appendln("terraform {");
            httpBackendHcl.appendln("  backend \"http\" {");
            httpBackendHcl.appendln("    address  = \"" + backendAddress + "\"");
            httpBackendHcl.appendln("  }");
            httpBackendHcl.appendln("}");

            File httpBackendFile = new File(
                    FilenameUtils.separatorsToSystem(
                            String.join(File.separator, Stream.of(workingDirectory.getAbsolutePath(), BACKEND_FILE_NAME)
                                    .toArray(String[]::new))));

            String content = httpBackendHcl.toString();
            if (httpBackendFile.exists()) {
                try {
                    String existingContent = FileUtils.readFileToString(httpBackendFile, StandardCharsets.UTF_8);
                    if (existingContent.equals(content)) {
                        log.debug("HTTP Backend File already up-to-date: {}", httpBackendFile.getAbsolutePath());
                        return BACKEND_FILE_NAME;
                    }
                } catch (IOException e) {
                    log.warn("Could not read existing HTTP backend override file, will overwrite: {}", e.getMessage());
                }
            }

            log.info("Creating HTTP Backend File: {}", httpBackendFile.getAbsolutePath());
            FileUtils.writeStringToFile(httpBackendFile, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("Failed to generate HTTP backend override file: {}", e.getMessage());
            httpBackend = null;
        }
        return httpBackend;
    }

    @Override
    public boolean rejectsBackendConfigArguments() {
        return true;
    }

    private String resolveScopedToken(String organizationId, String workspaceId, String jobId, String stepId) {
        if (workspaceSecurity == null) {
            return "";
        }
        String token = workspaceSecurity.generateAccessToken(tokenTtlMinutes, organizationId, workspaceId, jobId, stepId);
        return token != null ? token : "";
    }

    @Override
    public Map<String, String> getBackendEnvironmentVariables(String organizationId, String workspaceId, String jobId, String stepId) {
        Map<String, String> env = new HashMap<>();
        if (delegate != null) {
            env.putAll(delegate.getBackendEnvironmentVariables(organizationId, workspaceId, jobId, stepId));
        }
        String accessToken = resolveScopedToken(organizationId, workspaceId, jobId, stepId);
        if (accessToken != null && !accessToken.isBlank()) {
            env.put(TF_HTTP_USERNAME, HTTP_BACKEND_USERNAME);
            env.put(TF_HTTP_PASSWORD, accessToken);
        }
        if (outageTolerance != null && !outageTolerance.isZero()) {
            env.putAll(retryEnvironment(outageTolerance));
        }
        return env;
    }

    /**
     * Retries of the CLI's HTTP backend that cover {@code tolerance}: its waits start at 1 second and double up to
     * 30 seconds.
     */
    static Map<String, String> retryEnvironment(Duration tolerance) {
        long covered = 0;
        long wait = 1;
        int retries = 0;
        while (covered < tolerance.toSeconds()) {
            covered += wait;
            wait = Math.min(wait * 2, 30);
            retries++;
        }
        return Map.of("TF_HTTP_RETRY_MAX", String.valueOf(Math.max(2, retries)),
                "TF_HTTP_RETRY_WAIT_MIN", "1",
                "TF_HTTP_RETRY_WAIT_MAX", "30");
    }

    @Override
    public boolean saveErroredState(TerraformJob terraformJob, File workingDirectory) {
        File errored = new File(workingDirectory, "errored.tfstate");
        if (!errored.isFile()) {
            return false;
        }
        String jobId = terraformJob.getJobId();
        if (!(delegate instanceof ApiTerraformStateImpl api)) {
            log.error("Terraform could not save the state of job {} to the HTTP backend. It is in {} until the working "
                    + "directory is removed; push it with terraform state push to keep track of the resources", jobId, errored);
            return false;
        }
        String organizationId = terraformJob.getOrganizationId();
        String workspaceId = terraformJob.getWorkspaceId();
        String path = String.format("/tfstate/v1/organization/%s/workspace/%s/backend/terraform.tfstate", organizationId, workspaceId);
        log.warn("Terraform could not save the state of job {} to the HTTP backend, sending its errored.tfstate", jobId);
        // Through the outbox: kept on disk until the API has it, also across a restart when the outbox is persistent.
        api.delivery().pushState("the state Terraform could not save for job " + jobId, path,
                () -> Files.newInputStream(errored.toPath()),
                new ApiDelivery.Scope(organizationId, workspaceId, jobId, terraformJob.getStepId()));
        try {
            Files.delete(errored.toPath());
        } catch (IOException e) {
            log.warn("Could not remove {} after saving it: {}", errored, e.getMessage());
        }
        return true;
    }

    @Override
    public String saveTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId, File workingDirectory) {
        return delegate != null ? delegate.saveTerraformPlan(organizationId, workspaceId, jobId, stepId, workingDirectory) : null;
    }

    @Override
    public boolean downloadTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId, File workingDirectory) {
        return delegate != null && delegate.downloadTerraformPlan(organizationId, workspaceId, jobId, stepId, workingDirectory);
    }

    @Override
    public boolean downloadTerraformPlanJson(String organizationId, String workspaceId, String jobId, String stepId, File workingDirectory) {
        return delegate != null && delegate.downloadTerraformPlanJson(organizationId, workspaceId, jobId, stepId, workingDirectory);
    }

    @Override
    public String saveArtifacts(String organizationId, String workspaceId, String jobId, String stepId, File bundle) {
        return delegate != null ? delegate.saveArtifacts(organizationId, workspaceId, jobId, stepId, bundle) : null;
    }

    @Override
    public String downloadArtifacts(String organizationId, String workspaceId, String jobId, File target) throws ArtifactVerificationException {
        return delegate != null ? delegate.downloadArtifacts(organizationId, workspaceId, jobId, target) : null;
    }

    @Override
    public void deleteArtifacts(String organizationId, String workspaceId, String jobId) {
        if (delegate != null) {
            delegate.deleteArtifacts(organizationId, workspaceId, jobId);
        }
    }

    @Override
    public void saveStateJson(TerraformJob terraformJob, String applyJSON, String rawState) {
        if (delegate != null) {
            delegate.saveStateJson(terraformJob, applyJSON, rawState);
        }
    }

    @Override
    public String saveBufferedOutput(String organizationId, String jobId, String stepId, StepOutputBuffer output, String outputError) {
        return delegate != null ? delegate.saveBufferedOutput(organizationId, jobId, stepId, output, outputError) : null;
    }

    @Override
    public boolean saveOutputPart(String organizationId, String jobId, String stepId, int partNumber, StepOutputPartWriter.PartSource data) throws IOException {
        return delegate != null && delegate.saveOutputPart(organizationId, jobId, stepId, partNumber, data);
    }

    @Override
    public void deleteOutputParts(String organizationId, String jobId, String stepId) {
        if (delegate != null) {
            delegate.deleteOutputParts(organizationId, jobId, stepId);
        }
    }

    @Override
    public boolean saveTerraformBinary(String version, boolean tofu, String os, String arch, File binaryFile) {
        return delegate != null && delegate.saveTerraformBinary(version, tofu, os, arch, binaryFile);
    }

    @Override
    public boolean downloadTerraformBinary(String version, boolean tofu, String os, String arch, File targetFile) {
        return delegate != null && delegate.downloadTerraformBinary(version, tofu, os, arch, targetFile);
    }

    @Override
    public boolean saveOpaBinary(String version, String os, String arch, File sourceFile) {
        return delegate != null && delegate.saveOpaBinary(version, os, arch, sourceFile);
    }

    @Override
    public boolean downloadOpaBinary(String version, String os, String arch, File targetFile) {
        return delegate != null && delegate.downloadOpaBinary(version, os, arch, targetFile);
    }

    @Override
    public boolean saveInfracostBinary(String version, String os, String arch, File sourceFile) {
        return delegate != null && delegate.saveInfracostBinary(version, os, arch, sourceFile);
    }

    @Override
    public boolean downloadInfracostBinary(String version, String os, String arch, File targetFile) {
        return delegate != null && delegate.downloadInfracostBinary(version, os, arch, targetFile);
    }

    @Override
    public boolean saveInfracostChecksum(String version, String os, String arch, String sha1Hex) {
        return delegate != null && delegate.saveInfracostChecksum(version, os, arch, sha1Hex);
    }

    @Override
    public Optional<String> downloadInfracostChecksum(String version, String os, String arch) {
        return delegate != null ? delegate.downloadInfracostChecksum(version, os, arch) : Optional.empty();
    }

    @Override
    public String spoolContextPatch(String organizationId, String jobId, String stepId, String phase, byte[] data) {
        return delegate != null ? delegate.spoolContextPatch(organizationId, jobId, stepId, phase, data) : null;
    }
}

