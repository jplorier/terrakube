package io.terrakube.executor.plugin.tfstate.api;

import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.model.organization.job.JobAttributes;
import io.terrakube.client.model.organization.workspace.history.History;
import io.terrakube.client.model.organization.workspace.history.HistoryAttributes;
import io.terrakube.client.model.organization.workspace.history.HistoryRequest;
import io.terrakube.executor.plugin.tfstate.ArtifactStorageKeys;
import io.terrakube.executor.plugin.tfstate.ArtifactVerificationException;
import io.terrakube.executor.plugin.tfstate.StorageRetryMetrics;
import io.terrakube.executor.plugin.tfstate.TerraformOutputPathService;
import io.terrakube.executor.plugin.tfstate.TerraformState;
import io.terrakube.executor.plugin.tfstate.TerraformStateMetadata;
import io.terrakube.executor.plugin.tfstate.TerraformStateMetadataService;
import io.terrakube.executor.plugin.tfstate.TerraformStatePathService;
import io.terrakube.executor.plugin.tfstate.TerraformStateUnavailableException;
import io.terrakube.executor.service.logs.StepOutputBuffer;
import io.terrakube.executor.service.logs.StepOutputPartWriter;
import io.terrakube.executor.service.mode.TerraformJob;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import lombok.Builder;
import lombok.Getter;
import lombok.NonNull;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.input.BoundedInputStream;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps everything {@code LocalTerraformStateImpl} writes to disk (plans, plan JSON, state history, plan
 * artifacts, step output and its parts, context spool) in the API's storage instead, over HTTPS, for an
 * executor that reaches the Terrakube API and nothing else (no object storage, no Redis). Live state goes
 * through the HTTP backend of {@code HttpTerraformStateImpl}, which uses this class as its delegate.
 *
 * <p>Every request carries the executor's own token for the job ({@link WorkspaceSecurity#generateServiceToken}),
 * every upload its SHA-256 in {@value #SHA256_HEADER} (the API refuses a body that does not match it before
 * storing anything), and every download is checked against the SHA-256 the API sends back. Requests, retries
 * and the outbox that keeps writes until the API confirms them are {@link ApiDelivery}'s; what cannot be sent is
 * reported as a {@link TerraformStateUnavailableException}. Binary caches are not kept: those methods keep the interface's
 * defaults, so binaries are downloaded as usual.
 */
@Slf4j
@Builder
@Getter
@Setter
public class ApiTerraformStateImpl implements TerraformState {

    public static final String SHA256_HEADER = ApiDelivery.SHA256_HEADER;

    private static final String TERRAFORM_PLAN_FILE = "terraformLibrary.tfPlan";
    private static final String TERRAFORM_PLAN_JSON_FILE = "plan.json";
    private static final String CONTEXT_SPOOL_LOCATION = "context-spool/%s/%s/%s-%s.json.gz";

    private static final String SAFE_STEP = "[A-Za-z0-9._-]+";
    // A plan recorded by this backend: <api>/tfstate/v1/organization/<org>/workspace/<ws>/job/<job>/step/<step>/plan
    private static final Pattern API_PLAN = Pattern.compile(
            "/tfstate/v1/organization/([^/]+)/workspace/([^/]+)/job/(\\d+)/step/(" + SAFE_STEP + ")/plan$");
    // A plan recorded by an executor that writes the storage itself (bucket URL or local path):
    // .../<org>/<ws>/<job>/<step>/terraformLibrary.tfPlan
    private static final Pattern STORED_PLAN = Pattern.compile(
            "/([^/]+)/([^/]+)/(\\d+)/(" + SAFE_STEP + ")/" + Pattern.quote(TERRAFORM_PLAN_FILE) + "$");
    private static final Pattern API_ARTIFACTS = Pattern.compile(
            "/tfstate/v1/organization/([^/]+)/workspace/([^/]+)/job/(\\d+)/step/(" + SAFE_STEP + ")/artifacts$");

    /** {@code io.terrakube.api.url}: every request goes there, whatever URL a job record holds. */
    @NonNull
    private String apiUrl;

    @NonNull
    private TerrakubeClient terrakubeClient;

    @NonNull
    private TerraformStatePathService terraformStatePathService;

    @NonNull
    private TerraformOutputPathService terraformOutputPathService;

    @NonNull
    private StorageRetryMetrics storageRetryMetrics;

    @NonNull
    private WorkspaceSecurity workspaceSecurity;

    @Builder.Default
    private TerraformStateMetadataService terraformStateMetadataService = new TerraformStateMetadataService(null);

    /** Lifetime of the token minted for each attempt of each request. */
    @Builder.Default
    private int tokenTtlMinutes = 10;

    @Builder.Default
    private Duration connectTimeout = Duration.ofSeconds(10);

    /** How long a request may take until the API answers (the upload of the body included). */
    @Builder.Default
    private Duration requestTimeout = Duration.ofMinutes(10);

    @Builder.Default
    private HttpClient httpClient = null;

    /** How long to keep trying a request the API does not answer; see {@link ApiDelivery#getOutageTolerance()}. */
    @Builder.Default
    private Duration outageTolerance = Duration.ZERO;

    /** Where writes wait until the API confirms them; see {@link ApiDelivery#getOutboxDirectory()}. */
    @Builder.Default
    private Path outboxDirectory = null;

    @Builder.Default
    private ApiDelivery delivery = null;

    @Override
    public String getBackendStateFile(String organizationId, String workspaceId, File workingDirectory, String terraformVersion) {
        // HttpTerraformStateImpl writes the backend; this class only ever runs as its delegate.
        throw new UnsupportedOperationException("ApiTerraformStateImpl keeps live state through the HTTP backend: "
                + "use it as the delegate of HttpTerraformStateImpl (TerraformStateType=ApiTerraformStateImpl)");
    }

    // ---- plan -------------------------------------------------------------------------------------------

    @Override
    public String saveTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId, File workingDirectory) {
        File tfPlan = new File(workingDirectory, TERRAFORM_PLAN_FILE);
        log.info("terraformStateFile Path: {} {}", tfPlan.getAbsolutePath(), tfPlan.exists());
        if (!tfPlan.exists()) {
            return null;
        }
        String planUrl = planUrl(organizationId, workspaceId, jobId, stepId);
        put("plan-write", "the Terraform plan of job " + jobId + " step " + stepId, planUrl,
                fileBody(tfPlan), organizationId, jobId, stepId);

        File tfPlanJson = new File(workingDirectory, TERRAFORM_PLAN_JSON_FILE);
        if (tfPlanJson.exists()) {
            put("plan-json-write", "the Terraform plan JSON of job " + jobId + " step " + stepId, planUrl + ".json",
                    fileBody(tfPlanJson), organizationId, jobId, stepId);
        }
        log.info("Terraform plan of job {} step {} saved through the API: {}", jobId, stepId, planUrl);
        return planUrl;
    }

    @Override
    public boolean downloadTerraformPlan(String organizationId, String workspaceId, String jobId, String stepId, File workingDirectory) {
        String recorded = terrakubeClient.getJobById(organizationId, jobId).getData().getAttributes().getTerraformPlan();
        if (recorded == null || recorded.isBlank()) {
            return false;
        }
        String planUrl = recordedPlanUrl(recorded, organizationId, workspaceId, jobId);
        log.info("Downloading the Terraform plan of job {} from {}", jobId, planUrl);
        // The caller only asks when a plan is recorded, so a missing one is a failure, not "no plan" (#3671).
        boolean found = get("plan-read", "the Terraform plan of job " + jobId, planUrl,
                new File(workingDirectory, TERRAFORM_PLAN_FILE), organizationId, jobId, stepId);
        if (!found) {
            throw new TerraformStateUnavailableException("The Terraform plan recorded on job " + jobId
                    + " is not in the API's storage (GET " + planUrl + " answered 404)", null);
        }
        return true;
    }

    @Override
    public boolean downloadTerraformPlanJson(String organizationId, String workspaceId, String jobId, String stepId, File workingDirectory) {
        String recorded = terrakubeClient.getJobById(organizationId, jobId).getData().getAttributes().getTerraformPlan();
        if (recorded == null || recorded.isBlank()) {
            return false;
        }
        String planJsonUrl = recordedPlanUrl(recorded, organizationId, workspaceId, jobId) + ".json";
        log.info("Downloading the Terraform plan JSON of job {} from {}", jobId, planJsonUrl);
        boolean found = get("plan-json-read", "the Terraform plan JSON of job " + jobId, planJsonUrl,
                new File(workingDirectory, TERRAFORM_PLAN_JSON_FILE), organizationId, jobId, stepId);
        if (!found) {
            log.warn("Terraform plan JSON {} not found", planJsonUrl);
        }
        return found;
    }

    /**
     * The URL to read a recorded plan from, rebuilt on {@link #apiUrl} from the ids the record holds. The
     * plan may be another job's of the same workspace (a policy evaluation reads the plan it checks), never
     * another workspace's, and the token is never sent to a host the record names.
     */
    private String recordedPlanUrl(String recorded, String organizationId, String workspaceId, String jobId) {
        String path = pathOf(recorded);
        for (Pattern pattern : new Pattern[]{API_PLAN, STORED_PLAN}) {
            Matcher matcher = pattern.matcher(path);
            if (matcher.find() && organizationId.equals(matcher.group(1)) && workspaceId.equals(matcher.group(2))
                    && isSafeStep(matcher.group(4))) {
                return planUrl(organizationId, workspaceId, matcher.group(3), matcher.group(4));
            }
        }
        throw new TerraformStateUnavailableException("The Terraform plan recorded on job " + jobId + " (" + recorded
                + ") is not a plan of workspace " + workspaceId + ", so it was not downloaded", null);
    }

    // ---- plan artifacts ----------------------------------------------------------------------------------

    @Override
    public String saveArtifacts(String organizationId, String workspaceId, String jobId, String stepId, File bundle) {
        String url = artifactsUrl(organizationId, workspaceId, jobId, stepId);
        put("artifacts-write", "the plan artifacts of job " + jobId + " step " + stepId, url,
                fileBody(bundle), organizationId, jobId, stepId);
        log.info("Plan artifacts of job {} step {} saved through the API: {}", jobId, stepId, url);
        return url;
    }

    @Override
    public String downloadArtifacts(String organizationId, String workspaceId, String jobId, File target)
            throws ArtifactVerificationException {
        JobAttributes attributes = terrakubeClient.getJobById(organizationId, jobId).getData().getAttributes();
        String location = attributes.getTerraformPlanArtifacts();
        if (location == null || location.isBlank()) {
            return null;
        }
        String url = artifactsUrl(organizationId, workspaceId, jobId, artifactsStep(location, organizationId, workspaceId, jobId));
        log.info("Downloading the plan artifacts of job {} from {}", jobId, url);
        boolean found = get("artifacts-read", "the plan artifacts of job " + jobId, url, target, organizationId, jobId, null);
        if (!found) {
            throw new ArtifactVerificationException("The plan artifacts bundle of job " + jobId
                    + " is missing from the API's storage (GET " + url + " answered 404)");
        }
        return attributes.getTerraformPlanArtifactsChecksum() == null ? "" : attributes.getTerraformPlanArtifactsChecksum();
    }

    /** The step of a recorded artifacts location, which must be this job's: written by this backend or by one that writes the storage itself. */
    private String artifactsStep(String location, String organizationId, String workspaceId, String jobId)
            throws ArtifactVerificationException {
        Matcher matcher = API_ARTIFACTS.matcher(pathOf(location));
        if (matcher.find()) {
            if (organizationId.equals(matcher.group(1)) && workspaceId.equals(matcher.group(2))
                    && jobId.equals(matcher.group(3)) && isSafeStep(matcher.group(4))) {
                return matcher.group(4);
            }
            throw new ArtifactVerificationException("The recorded plan artifacts location is not this job's artifacts bundle: " + location);
        }
        // plan-artifacts/<org>/<ws>/<job>/<step>/plan-artifacts.tar.gz; throws when it is not this job's.
        return ArtifactStorageKeys.keyFromLocation(location, organizationId, workspaceId, jobId).split("/")[4];
    }

    @Override
    public void deleteArtifacts(String organizationId, String workspaceId, String jobId) {
        String url = String.format("%s/tfstate/v1/organization/%s/workspace/%s/job/%s/artifacts", base(), organizationId, workspaceId, jobId);
        try {
            delete("artifacts-delete", "the plan artifacts of job " + jobId, url, organizationId, jobId, null);
        } catch (RuntimeException e) {
            // The storage's lifecycle rule for plan-artifacts/ is the backstop.
            log.warn("Could not delete the plan artifacts of job {}: {}", jobId, e.getMessage());
        }
    }

    // ---- state history -----------------------------------------------------------------------------------

    @Override
    public void saveStateJson(TerraformJob terraformJob, String applyJSON, String rawState) {
        if (applyJSON == null) {
            return;
        }
        String organizationId = terraformJob.getOrganizationId();
        String workspaceId = terraformJob.getWorkspaceId();
        String jobId = terraformJob.getJobId();
        String stepId = terraformJob.getStepId();
        String historyId = UUID.randomUUID().toString();
        String historyBase = String.format("%s/tfstate/v1/organization/%s/workspace/%s/job/%s/history/%s",
                base(), organizationId, workspaceId, jobId, historyId);

        put("state-write", "the state JSON of job " + jobId + " (history " + historyId + ")", historyBase + "/state.json",
                bytesBody(applyJSON.getBytes(StandardCharsets.UTF_8)), organizationId, jobId, stepId);
        put("state-write", "the raw state of job " + jobId + " (history " + historyId + ")", historyBase + "/state.raw.json",
                bytesBody((rawState == null ? "" : rawState).getBytes(StandardCharsets.UTF_8)), organizationId, jobId, stepId);

        // Only once both files are stored, so a failed upload never leaves a history row pointing at nothing.
        HistoryAttributes historyAttributes = new HistoryAttributes();
        TerraformStateMetadata metadata = terraformStateMetadataService.extractMetadata(rawState);
        historyAttributes.setOutput(terraformStatePathService.getStateJsonPath(organizationId, workspaceId, historyId));
        historyAttributes.setSerial(metadata.getSerial());
        historyAttributes.setMd5(metadata.getMd5());
        historyAttributes.setLineage(metadata.getLineage());
        historyAttributes.setJobReference(jobId);
        History newHistory = new History();
        newHistory.setType("history");
        newHistory.setAttributes(historyAttributes);
        HistoryRequest historyRequest = new HistoryRequest();
        historyRequest.setData(newHistory);

        terrakubeClient.createHistory(historyRequest, organizationId, workspaceId);
    }

    // ---- step output -------------------------------------------------------------------------------------

    @Override
    public String saveBufferedOutput(String organizationId, String jobId, String stepId, StepOutputBuffer output, String outputError) {
        // The outbox copies the buffer once: every attempt sends exactly the bytes that were hashed.
        put("output-write", "the output of job " + jobId + " step " + stepId, outputUrl(organizationId, jobId, stepId),
                () -> output.openStream(outputError), organizationId, jobId, stepId);
        log.info("Output of job {} step {} saved through the API", jobId, stepId);
        return terraformOutputPathService.getOutputPath(organizationId, jobId, stepId);
    }

    @Override
    public boolean saveOutputPart(String organizationId, String jobId, String stepId, int partNumber, StepOutputPartWriter.PartSource data) {
        // Not kept in the outbox: parts only matter while the step runs, and the final output replaces them.
        delivery().putTransient("output-part-write", "output part " + partNumber + " of job " + jobId + " step " + stepId,
                relative(outputUrl(organizationId, jobId, stepId) + "/parts/" + partNumber),
                data::open, new ApiDelivery.Scope(organizationId, null, jobId, stepId));
        return true;
    }

    @Override
    public void deleteOutputParts(String organizationId, String jobId, String stepId) {
        try {
            delete("output-parts-delete", "the output parts of job " + jobId + " step " + stepId,
                    outputUrl(organizationId, jobId, stepId) + "/parts", organizationId, jobId, stepId);
        } catch (RuntimeException e) {
            // Removed with the rest of the job's output when the workspace data is deleted.
            log.warn("Could not delete the output parts of step {}: {}", stepId, e.getMessage());
        }
    }

    // ---- context spool -----------------------------------------------------------------------------------

    @Override
    public String spoolContextPatch(String organizationId, String jobId, String stepId, String phase, byte[] data) {
        String url = String.format("%s/context/v1/%s/step/%s/spool/%s", base(), jobId, stepId, phase);
        try {
            put("spool-write", "the " + phase + " context spool of job " + jobId + " step " + stepId, url,
                    bytesBody(data), organizationId, jobId, stepId);
            log.info("Successfully spooled context patch for job {} step {} phase {} through the API", jobId, stepId, phase);
            return String.format(CONTEXT_SPOOL_LOCATION, organizationId, jobId, stepId, phase);
        } catch (RuntimeException e) {
            log.warn("Failed to spool context patch for job {} step {} phase {} through the API: {}", jobId, stepId, phase, e.getMessage());
            return null;
        }
    }

    // ---- HTTP --------------------------------------------------------------------------------------------

    private static ApiDelivery.BodySource fileBody(File file) {
        Path path = file.toPath();
        return () -> Files.newInputStream(path);
    }

    private static ApiDelivery.BodySource bytesBody(byte[] data) {
        return () -> new ByteArrayInputStream(data);
    }

    private void put(String operation, String what, String url, ApiDelivery.BodySource body, String organizationId, String jobId, String stepId) {
        delivery().put(operation, what, relative(url), body, new ApiDelivery.Scope(organizationId, null, jobId, stepId));
    }

    private void delete(String operation, String what, String url, String organizationId, String jobId, String stepId) {
        delivery().delete(operation, what, relative(url), new ApiDelivery.Scope(organizationId, null, jobId, stepId));
    }

    /** @return false when the API has nothing there (404) */
    private boolean get(String operation, String what, String url, File target, String organizationId, String jobId, String stepId) {
        return delivery().get(operation, what, relative(url), target.toPath(), new ApiDelivery.Scope(organizationId, null, jobId, stepId));
    }

    /** The requests, retries and outbox; built from this class's settings when none was given. */
    public synchronized ApiDelivery delivery() {
        if (delivery == null) {
            delivery = ApiDelivery.builder()
                    .apiUrl(apiUrl)
                    .workspaceSecurity(workspaceSecurity)
                    .storageRetryMetrics(storageRetryMetrics)
                    .tokenTtlMinutes(tokenTtlMinutes)
                    .connectTimeout(connectTimeout)
                    .requestTimeout(requestTimeout)
                    .httpClient(httpClient)
                    .outageTolerance(outageTolerance)
                    .outboxDirectory(outboxDirectory)
                    .build();
        }
        return delivery;
    }

    private String relative(String url) {
        return url.substring(base().length());
    }

    // ---- URLs --------------------------------------------------------------------------------------------

    private String base() {
        String url = apiUrl.strip();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    private String planUrl(String organizationId, String workspaceId, String jobId, String stepId) {
        return String.format("%s/tfstate/v1/organization/%s/workspace/%s/job/%s/step/%s/plan",
                base(), organizationId, workspaceId, jobId, stepId);
    }

    private String artifactsUrl(String organizationId, String workspaceId, String jobId, String stepId) {
        return String.format("%s/tfstate/v1/organization/%s/workspace/%s/job/%s/step/%s/artifacts",
                base(), organizationId, workspaceId, jobId, stepId);
    }

    private String outputUrl(String organizationId, String jobId, String stepId) {
        return String.format("%s/tfoutput/v1/organization/%s/job/%s/step/%s", base(), organizationId, jobId, stepId);
    }

    private static String pathOf(String location) {
        String path = location.strip();
        if (path.contains("://")) {
            try {
                path = URI.create(path).getPath();
            } catch (IllegalArgumentException e) {
                return "";
            }
        }
        return path == null ? "" : path.replace('\\', '/');
    }

    private static boolean isSafeStep(String stepId) {
        return !".".equals(stepId) && !"..".equals(stepId);
    }
}
