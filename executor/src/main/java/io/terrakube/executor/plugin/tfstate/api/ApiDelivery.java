package io.terrakube.executor.plugin.tfstate.api;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.terrakube.executor.plugin.tfstate.StorageRetryMetrics;
import io.terrakube.executor.plugin.tfstate.TerraformStateUnavailableException;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import lombok.Builder;
import lombok.Getter;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.input.BoundedInputStream;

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
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * The requests of an executor that reaches the Terrakube API and nothing else: the HTTP client, a token minted
 * for each attempt, the retries, and an outbox that keeps every write on disk until the API has confirmed it.
 *
 * <p>Retries: each request gets the shared {@link StorageRetryMetrics} attempts (IO errors, 5xx, 409). With an
 * {@link #outageTolerance} those rounds are repeated, with a backoff of up to 30 seconds, until the tolerance has
 * passed, so a network drop or an API restart only delays the job.
 *
 * <p>Outbox: a write is first saved under {@link #outboxDirectory} (body, then a small JSON description that
 * commits it), then sent. The writes of a job are always sent in the order they were made, so a job is never
 * completed before its state and output have arrived. A write the API refuses for good (a 4xx other than 404, 408,
 * 409 and 429, which a proxy answers while the API restarts) is moved to {@code failed/} and logged as an error, as
 * is a write still not accepted a week after it was made. When the tolerance runs out the write stays in the outbox, and
 * {@link #drainAll()} sends it later, also after a restart when the directory is on a persistent volume.
 */
@Slf4j
@Builder
@Getter
public class ApiDelivery {

    public static final String SHA256_HEADER = "X-Content-Sha256";

    private static final String BACKEND = "api";
    private static final int MAX_ERROR_DETAIL = 300;
    private static final Duration FIRST_BACKOFF = Duration.ofSeconds(1);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(30);
    private static final String HTTP_BACKEND_USERNAME = "terraform";
    private static final String FAILED_DIRECTORY = "failed";
    private static final Duration MAX_ENTRY_AGE = Duration.ofDays(7);
    private static final Pattern JOB_DIRECTORY = Pattern.compile("[1-9][0-9]{0,9}");
    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** How a request is signed. */
    public enum Auth {
        /** The executor's own token for the job ({@link WorkspaceSecurity#generateServiceToken}). */
        SERVICE,
        /** The runner token of the step as HTTP basic auth, like the Terraform CLI's HTTP backend sends it. */
        BACKEND
    }

    /** The job (and step) a request is about: what its token is minted for. */
    public record Scope(String organizationId, String workspaceId, String jobId, String stepId) {
    }

    /** A request body that can be read again for each attempt. */
    @FunctionalInterface
    public interface BodySource {
        InputStream open() throws IOException;
    }

    /** Waits between retries; replaced in tests. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    /** Everything needed to send a saved write again, possibly after a restart. */
    record Entry(String operation, String what, String method, String path, String contentType,
                 String sha256, String contentMd5, Auth auth,
                 String organizationId, String workspaceId, String jobId, String stepId) {
    }

    /** A write saved in the outbox: its description and the file holding its body. */
    record Staged(Entry entry, Path meta, Path body, long length) {
    }

    /** The outcome of an attempt the API answered with a status that is not retried. */
    record Answer(int status, String detail) {
        boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    /** An attempt that failed in a way worth retrying: a 5xx, a 409, or a download that did not match its SHA-256. */
    static final class RetryableApiException extends IOException {
        RetryableApiException(String message) {
            super(message);
        }
    }

    @FunctionalInterface
    interface Attempt {
        Answer run() throws Exception;
    }

    @NonNull
    private String apiUrl;

    @NonNull
    private WorkspaceSecurity workspaceSecurity;

    @NonNull
    private StorageRetryMetrics storageRetryMetrics;

    /** Lifetime of the service token minted for each attempt. */
    @Builder.Default
    private int tokenTtlMinutes = 10;

    /** Lifetime of the runner token minted for each attempt of a state upload. */
    @Builder.Default
    private int backendTokenTtlMinutes = 10;

    @Builder.Default
    private Duration connectTimeout = Duration.ofSeconds(10);

    /** How long a request may take until the API answers (the upload of the body included). */
    @Builder.Default
    private Duration requestTimeout = Duration.ofMinutes(10);

    /** How long to keep trying a request the API does not answer. Zero: only the shared attempts. */
    @Builder.Default
    private Duration outageTolerance = Duration.ZERO;

    /** Where writes wait until the API confirms them. Null: a temporary directory, lost on restart. */
    @Builder.Default
    private Path outboxDirectory = null;

    @Builder.Default
    private HttpClient httpClient = null;

    @Builder.Default
    private Clock clock = Clock.systemUTC();

    @Builder.Default
    private Sleeper sleeper = duration -> Thread.sleep(duration.toMillis());

    // Writes are sent one at a time, so the writes of a job keep their order.
    private final ReentrantLock sendLock = new ReentrantLock();
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicReference<Path> temporaryOutbox = new AtomicReference<>();

    // ---- writes through the outbox -----------------------------------------------------------------------

    /** Stores a binary through an executor endpoint: PUT with its SHA-256. */
    public void put(String operation, String what, String path, BodySource body, Scope scope) {
        deliver(operation, what, "PUT", path, "application/octet-stream", body, true, false, Auth.SERVICE, scope);
    }

    /** A JSON:API write (a step or job update, a history row). */
    public void sendJson(String operation, String what, String method, String path, byte[] json, Scope scope) {
        deliver(operation, what, method, path, "application/vnd.api+json",
                () -> new java.io.ByteArrayInputStream(json), false, false, Auth.SERVICE, scope);
    }

    /** Uploads a Terraform state to the HTTP backend, as the CLI would: POST with Content-MD5 and the runner token. */
    public void pushState(String what, String path, BodySource state, Scope scope) {
        deliver("state-push", what, "POST", path, "application/json", state, false, true, Auth.BACKEND, scope);
    }

    private void deliver(String operation, String what, String method, String path, String contentType, BodySource body,
                         boolean sha256Header, boolean md5Header, Auth auth, Scope scope) {
        sendLock.lock();
        try {
            Staged staged = stage(operation, what, method, path, contentType, body, sha256Header, md5Header, auth, scope);
            // Whatever this job still has in the outbox goes first, so its writes arrive in order.
            drainJob(scope.jobId(), staged);
        } finally {
            sendLock.unlock();
        }
    }

    /**
     * Sends everything waiting in the outbox, job by job, in order. A job whose writes still cannot be sent keeps
     * them for the next call.
     *
     * @return how many writes were delivered
     */
    public int drainAll() {
        sendLock.lock();
        try {
            int delivered = 0;
            for (String jobId : pendingJobs()) {
                try {
                    delivered += drainJob(jobId, null);
                } catch (TerraformStateUnavailableException e) {
                    log.warn("The outbox still holds writes of job {}: {}", jobId, e.getMessage());
                }
            }
            return delivered;
        } finally {
            sendLock.unlock();
        }
    }

    /** True when writes are waiting in the outbox. */
    public boolean hasPending() {
        return !pendingJobs().isEmpty();
    }

    /**
     * Sends the writes of one job in order. {@code current} is the write being made now: when the API refuses it
     * for good the caller gets an exception; an older write refused for good is only moved out of the way.
     */
    private int drainJob(String jobId, Staged current) {
        int delivered = 0;
        for (Staged staged : pending(jobId)) {
            Entry entry = staged.entry();
            Answer answer;
            try {
                answer = callWithin(entry.operation(), "store " + entry.what(), entry.method(), url(entry.path()),
                        () -> attempt(staged));
            } catch (TerraformStateUnavailableException e) {
                if (outboxDirectory != null && stagedLongAgo(staged)) {
                    // Never accepted in a week: keep it for an operator instead of trying it on every drain.
                    quarantine(staged, new Answer(0, "not delivered within " + MAX_ENTRY_AGE.toDays() + " days: " + e.getMessage()));
                    continue;
                }
                if (outboxDirectory == null) {
                    // Nothing would send it again: without a configured outbox the write is reported as failed.
                    remove(staged);
                } else {
                    log.error("Could not deliver {} to the Terrakube API, it stays in the outbox ({}) and is sent "
                            + "when the API is reachable again", entry.what(), staged.meta());
                }
                throw e;
            }
            if (answer.ok()) {
                remove(staged);
                delivered++;
                continue;
            }
            quarantine(staged, answer);
            if (current != null && staged.meta().equals(current.meta())) {
                throw unstored("store " + entry.what(), entry.method(), url(entry.path()),
                        "the API answered " + answer.status() + detail(answer.detail()), null);
            }
        }
        return delivered;
    }

    private Answer attempt(Staged staged) throws IOException {
        Entry entry = staged.entry();
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url(entry.path())))
                .timeout(requestTimeout)
                .header("Authorization", authorization(entry))
                .header("Content-Type", entry.contentType());
        if (entry.sha256() != null) {
            builder.header(SHA256_HEADER, entry.sha256());
        }
        if (entry.contentMd5() != null) {
            builder.header("Content-MD5", entry.contentMd5());
        }
        HttpRequest request = builder.method(entry.method(), publisher(staged.body(), staged.length())).build();
        HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());
        int status = response.statusCode();
        // A proxy or ingress in front of an API that is restarting answers 404 (no route) or 408/429: retried like a
        // 5xx, since a write to a wrong path is a bug and not something to give up on in seconds.
        if (status == 404 || status == 408 || status == 429) {
            throw new RetryableApiException("the API answered " + status + detail(response.body()));
        }
        return answer(status, response.body());
    }

    private String authorization(Entry entry) {
        if (entry.auth() == Auth.BACKEND) {
            String token = workspaceSecurity.generateAccessToken(backendTokenTtlMinutes, entry.organizationId(),
                    entry.workspaceId(), entry.jobId(), entry.stepId());
            String basic = HTTP_BACKEND_USERNAME + ":" + (token == null ? "" : token);
            return "Basic " + Base64.getEncoder().encodeToString(basic.getBytes(StandardCharsets.UTF_8));
        }
        return "Bearer " + workspaceSecurity.generateServiceToken(tokenTtlMinutes, entry.organizationId(),
                entry.jobId(), entry.stepId());
    }

    // ---- outbox files ------------------------------------------------------------------------------------

    private Staged stage(String operation, String what, String method, String path, String contentType, BodySource body,
                         boolean sha256Header, boolean md5Header, Auth auth, Scope scope) {
        if (scope.jobId() == null || !JOB_DIRECTORY.matcher(scope.jobId()).matches()) {
            throw new IllegalArgumentException("Not a job id: " + scope.jobId());
        }
        try {
            Path jobDirectory = Files.createDirectories(outbox().resolve(scope.jobId()));
            String name = String.format("%013d-%06d", clock.millis(), sequence.incrementAndGet() % 1_000_000);
            Path bodyFile = jobDirectory.resolve(name + ".body");
            Path metaFile = jobDirectory.resolve(name + ".json");
            // One read of the source: the copy on disk is what gets hashed and what every attempt sends.
            MessageDigest sha256 = digest("SHA-256");
            MessageDigest md5 = digest("MD5");
            long length;
            Path partial = jobDirectory.resolve(name + ".body.partial");
            try (InputStream in = body.open();
                 OutputStream out = Files.newOutputStream(partial)) {
                DigestInputStream hashing = new DigestInputStream(new DigestInputStream(in, sha256), md5);
                length = hashing.transferTo(out);
            }
            move(partial, bodyFile);
            Entry entry = new Entry(operation, what, method, path, contentType,
                    sha256Header ? HexFormat.of().formatHex(sha256.digest()) : null,
                    md5Header ? Base64.getEncoder().encodeToString(md5.digest()) : null,
                    auth, scope.organizationId(), scope.workspaceId(), scope.jobId(), scope.stepId());
            Path partialMeta = jobDirectory.resolve(name + ".json.partial");
            Files.write(partialMeta, JSON.writeValueAsBytes(entry));
            // The description is written last: a write without one never got as far as being sent.
            move(partialMeta, metaFile);
            return new Staged(entry, metaFile, bodyFile, length);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save " + what + " in the outbox " + outbox() + ": " + e.getMessage(), e);
        }
    }

    private List<String> pendingJobs() {
        List<String> jobs = new ArrayList<>();
        Path root = outboxDirectory != null ? outboxDirectory : temporaryOutbox.get();
        if (root == null || !Files.isDirectory(root)) {
            return jobs;
        }
        try (DirectoryStream<Path> directories = Files.newDirectoryStream(root)) {
            for (Path directory : directories) {
                String name = directory.getFileName().toString();
                if (Files.isDirectory(directory) && JOB_DIRECTORY.matcher(name).matches() && !pending(name).isEmpty()) {
                    jobs.add(name);
                }
            }
        } catch (IOException e) {
            log.warn("Could not list the outbox {}: {}", root, e.getMessage());
        }
        jobs.sort((a, b) -> Long.compare(Long.parseLong(a), Long.parseLong(b)));
        return jobs;
    }

    private List<Staged> pending(String jobId) {
        List<Staged> staged = new ArrayList<>();
        Path jobDirectory = outbox().resolve(jobId);
        if (!Files.isDirectory(jobDirectory)) {
            return staged;
        }
        List<Path> metas = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(jobDirectory, "*.json")) {
            files.forEach(metas::add);
        } catch (IOException e) {
            log.warn("Could not list the outbox of job {}: {}", jobId, e.getMessage());
            return staged;
        }
        metas.sort(null);
        for (Path meta : metas) {
            String name = meta.getFileName().toString();
            Path body = meta.resolveSibling(name.substring(0, name.length() - ".json".length()) + ".body");
            try {
                Entry entry = JSON.readValue(meta.toFile(), Entry.class);
                if (!jobId.equals(entry.jobId()) || !Files.isRegularFile(body)) {
                    throw new IOException("the description does not match its job or its body is missing");
                }
                staged.add(new Staged(entry, meta, body, Files.size(body)));
            } catch (IOException e) {
                log.error("Ignoring the unreadable outbox entry {}: {}", meta, e.getMessage());
                quarantineFiles(meta, body, jobId);
            }
        }
        return staged;
    }

    /** Entries are named after the time they were saved (see {@link #stage}). */
    private boolean stagedLongAgo(Staged staged) {
        String name = staged.meta().getFileName().toString();
        try {
            long savedAt = Long.parseLong(name.substring(0, name.indexOf('-')));
            return clock.millis() - savedAt > MAX_ENTRY_AGE.toMillis();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void remove(Staged staged) {
        try {
            Files.deleteIfExists(staged.meta());
            Files.deleteIfExists(staged.body());
        } catch (IOException e) {
            log.warn("Could not remove the delivered outbox entry {}: {}", staged.meta(), e.getMessage());
        }
    }

    private void quarantine(Staged staged, Answer answer) {
        Path target = quarantineFiles(staged.meta(), staged.body(), staged.entry().jobId());
        log.error("{} was not accepted by the Terrakube API ({}{}); it was moved to {} and will not be sent again",
                staged.entry().what(), answer.status() == 0 ? "gave up" : answer.status(), detail(answer.detail()), target);
    }

    private Path quarantineFiles(Path meta, Path body, String jobId) {
        Path target = outbox().resolve(FAILED_DIRECTORY).resolve(jobId);
        try {
            Files.createDirectories(target);
            if (Files.exists(body)) {
                move(body, target.resolve(body.getFileName()));
            }
            if (Files.exists(meta)) {
                move(meta, target.resolve(meta.getFileName()));
            }
        } catch (IOException e) {
            log.error("Could not move {} out of the outbox: {}", meta, e.getMessage());
        }
        return target;
    }

    private synchronized Path outbox() {
        if (outboxDirectory != null) {
            return outboxDirectory;
        }
        if (temporaryOutbox.get() == null) {
            try {
                temporaryOutbox.set(Files.createTempDirectory("terrakube-outbox-"));
            } catch (IOException e) {
                throw new UncheckedIOException("Could not create a temporary outbox: " + e.getMessage(), e);
            }
        }
        return temporaryOutbox.get();
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // ---- requests that are not kept ----------------------------------------------------------------------

    /** Stores a binary without keeping it in the outbox (output parts: the final output replaces them). */
    public void putTransient(String operation, String what, String path, BodySource source, Scope scope) {
        long length;
        String sha256;
        MessageDigest digest = digest("SHA-256");
        try (InputStream in = source.open()) {
            length = new DigestInputStream(in, digest).transferTo(OutputStream.nullOutputStream());
            sha256 = HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read the data to upload: " + e.getMessage(), e);
        }
        String url = url(path);
        Answer answer = call(operation, "store " + what, "PUT", url, () -> {
            HttpRequest request = request(url, scope)
                    .header(SHA256_HEADER, sha256)
                    .header("Content-Type", "application/octet-stream")
                    .PUT(publisher(source, length))
                    .build();
            HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());
            return answer(response.statusCode(), response.body());
        });
        if (!answer.ok()) {
            throw unstored("store " + what, "PUT", url, "the API answered " + answer.status() + detail(answer.detail()), null);
        }
    }

    /** Deletes; 404 counts as done. */
    public void delete(String operation, String what, String path, Scope scope) {
        String url = url(path);
        Answer answer = callWithin(operation, "delete " + what, "DELETE", url, () -> {
            HttpResponse<String> response = send(request(url, scope).DELETE().build(), HttpResponse.BodyHandlers.ofString());
            return answer(response.statusCode(), response.body());
        });
        if (!answer.ok() && answer.status() != 404) {
            throw new TerraformStateUnavailableException("Could not delete " + what + " through the Terrakube API (DELETE "
                    + url + "): the API answered " + answer.status() + detail(answer.detail()), null);
        }
    }

    /**
     * Downloads into {@code target} once its SHA-256 matches the one the API sent.
     *
     * @return false when the API has nothing there (404)
     */
    public boolean get(String operation, String what, String path, Path target, Scope scope) {
        String url = url(path);
        Answer answer = callWithin(operation, "read " + what, "GET", url, () -> {
            HttpResponse<InputStream> response = send(request(url, scope).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = response.body()) {
                if (response.statusCode() != 200) {
                    return answer(response.statusCode(), new String(in.readNBytes(MAX_ERROR_DETAIL), StandardCharsets.UTF_8));
                }
                String expected = response.headers().firstValue(SHA256_HEADER).orElse("");
                if (!expected.matches("[0-9a-fA-F]{64}")) {
                    throw new RetryableApiException("the response has no valid " + SHA256_HEADER + " header");
                }
                writeVerified(in, target, expected);
                return new Answer(200, "");
            }
        });
        if (answer.status() == 404) {
            return false;
        }
        if (!answer.ok()) {
            throw new TerraformStateUnavailableException("Could not read " + what + " from the Terrakube API (GET " + url
                    + "): the API answered " + answer.status() + detail(answer.detail()) + ". Nothing was written to "
                    + target.toAbsolutePath(), null);
        }
        return true;
    }

    /** Streams {@code in} to a file next to {@code target} and moves it into place only when it hashes to {@code expected}. */
    private static void writeVerified(InputStream in, Path target, String expected) throws IOException {
        Path targetPath = target.toAbsolutePath();
        Files.createDirectories(targetPath.getParent());
        Path temp = Files.createTempFile(targetPath.getParent(), targetPath.getFileName().toString(), ".download");
        try {
            DigestInputStream digesting = new DigestInputStream(in, digest("SHA-256"));
            try (OutputStream out = Files.newOutputStream(temp)) {
                digesting.transferTo(out);
            }
            String actual = HexFormat.of().formatHex(digesting.getMessageDigest().digest());
            if (!actual.equalsIgnoreCase(expected)) {
                throw new RetryableApiException("the downloaded data hashed to " + actual + " but the API sent "
                        + SHA256_HEADER + " " + expected);
            }
            move(temp, targetPath);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    // ---- retries -----------------------------------------------------------------------------------------

    /**
     * Repeats the shared attempts with a growing pause until {@link #outageTolerance} has passed. Answers that
     * are not retried (2xx, 4xx other than 409) come back at once.
     */
    Answer callWithin(String operation, String action, String method, String url, Attempt attempt) {
        Instant deadline = clock.instant().plus(outageTolerance);
        Duration backoff = FIRST_BACKOFF;
        while (true) {
            try {
                return call(operation, action, method, url, attempt);
            } catch (TerraformStateUnavailableException e) {
                if (!clock.instant().plus(backoff).isBefore(deadline)) {
                    throw e;
                }
                log.warn("Could not {} through the Terrakube API, trying again in {}s (until {}): {}",
                        action, backoff.toSeconds(), deadline, e.getMessage());
                try {
                    sleeper.sleep(backoff);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
                backoff = backoff.multipliedBy(2).compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : backoff.multipliedBy(2);
            }
        }
    }

    /** The shared attempts and metrics; answers that are not retried come back as they are. */
    private Answer call(String operation, String action, String method, String url, Attempt attempt) {
        try {
            return storageRetryMetrics.withRetry(BACKEND, operation, attempt::run);
        } catch (TerraformStateUnavailableException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw unstored(action, method, url, e.getMessage() + ": " + cause.getMessage(), e);
        }
    }

    static TerraformStateUnavailableException unstored(String action, String method, String url, String reason, Throwable cause) {
        String outcome = "GET".equals(method) || "DELETE".equals(method)
                ? "."
                : ". The API did not confirm the upload, so nothing is treated as stored.";
        return new TerraformStateUnavailableException("Could not " + action + " through the Terrakube API ("
                + method + " " + url + "): " + reason + outcome, cause);
    }

    private static Answer answer(int status, String body) throws RetryableApiException {
        if (status >= 500 || status == 409) {
            throw new RetryableApiException("the API answered " + status + detail(body));
        }
        return new Answer(status, body);
    }

    static String detail(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        String trimmed = body.strip();
        return " " + (trimmed.length() > MAX_ERROR_DETAIL ? trimmed.substring(0, MAX_ERROR_DETAIL) + "..." : trimmed);
    }

    // ---- HTTP --------------------------------------------------------------------------------------------

    /** Streams the body with an exact Content-Length, re-opening it for each attempt. */
    private static HttpRequest.BodyPublisher publisher(BodySource source, long length) {
        if (length == 0) {
            return HttpRequest.BodyPublishers.ofByteArray(new byte[0]);
        }
        return HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofInputStream(() -> {
            try {
                return BoundedInputStream.builder().setInputStream(source.open()).setMaxCount(length).get();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }), length);
    }

    private static HttpRequest.BodyPublisher publisher(Path body, long length) {
        return publisher(() -> Files.newInputStream(body), length);
    }

    private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException {
        try {
            return http().send(request, handler);
        } catch (InterruptedException e) {
            // Keeps the flag, so the retry backoff stops at once instead of trying again.
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for the API", e);
        }
    }

    private HttpRequest.Builder request(String url, Scope scope) {
        return HttpRequest.newBuilder(URI.create(url))
                .timeout(requestTimeout)
                .header("Authorization", "Bearer "
                        + workspaceSecurity.generateServiceToken(tokenTtlMinutes, scope.organizationId(), scope.jobId(), scope.stepId()));
    }

    private synchronized HttpClient http() {
        if (httpClient == null) {
            // HTTP/1.1: no h2c upgrade on a plain http API URL, which some proxies reject on a request with a body.
            // Redirects are never followed, so the token only ever goes to the API URL.
            httpClient = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(connectTimeout)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
        }
        return httpClient;
    }

    /** The API URL without a trailing slash. */
    public String base() {
        String url = apiUrl.strip();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    private String url(String path) {
        return base() + path;
    }

    private static MessageDigest digest(String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(algorithm + " is not available", e);
        }
    }
}
