package io.terrakube.executor.plugin.tfstate.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.terrakube.executor.plugin.tfstate.StorageRetryMetrics;
import io.terrakube.executor.plugin.tfstate.TerraformStateUnavailableException;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The outbox and the outage retries of ApiDelivery, against an in-process stand-in for the API. */
class ApiDeliveryTest {

    private static final ApiDelivery.Scope SCOPE = new ApiDelivery.Scope("org1", "ws1", "42", "step1");

    record Received(String method, String path, String authorization, String sha256, String md5, String contentType, byte[] body) {
    }

    private HttpServer server;
    private String apiUrl;
    private final List<Received> received = new CopyOnWriteArrayList<>();
    /** Statuses to answer instead of 201/200, one per request, oldest first. */
    private final Deque<Integer> answers = new ArrayDeque<>();
    /** When true every request is answered 503, like a proxy in front of an API that is down. */
    private volatile boolean down;

    /** A clock moved by the fake sleeper, so the retries run without waiting. */
    private final MutableClock clock = new MutableClock();
    private final List<Duration> sleeps = new ArrayList<>();

    @TempDir
    Path outbox;

    private WorkspaceSecurity workspaceSecurity;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        apiUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        workspaceSecurity = mock(WorkspaceSecurity.class);
        when(workspaceSecurity.generateServiceToken(anyInt(), any(), anyString(), any())).thenReturn("service-token");
        when(workspaceSecurity.generateAccessToken(anyInt(), any(), any(), anyString(), any())).thenReturn("runner-token");
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] body;
        try (InputStream in = exchange.getRequestBody()) {
            body = in.readAllBytes();
        }
        received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders().getFirst("Authorization"),
                exchange.getRequestHeaders().getFirst("X-Content-Sha256"),
                exchange.getRequestHeaders().getFirst("Content-MD5"),
                exchange.getRequestHeaders().getFirst("Content-Type"), body));
        Integer status;
        synchronized (answers) {
            status = answers.poll();
        }
        if (status == null) {
            status = down ? 503 : 201;
        }
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    private ApiDelivery delivery(Duration tolerance, Path directory) {
        return ApiDelivery.builder()
                .apiUrl(apiUrl)
                .workspaceSecurity(workspaceSecurity)
                .storageRetryMetrics(new StorageRetryMetrics(new SimpleMeterRegistry()))
                .outageTolerance(tolerance)
                .outboxDirectory(directory)
                .clock(clock)
                .sleeper(duration -> {
                    sleeps.add(duration);
                    clock.advance(duration);
                })
                .build();
    }

    private static ApiDelivery.BodySource bytes(String text) {
        return () -> new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private long filesIn(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return 0;
        }
        try (Stream<Path> files = Files.walk(directory)) {
            return files.filter(Files::isRegularFile).count();
        }
    }

    @Test
    void putSendsTheBodyWithItsSha256AndEmptiesTheOutbox() throws Exception {
        ApiDelivery delivery = delivery(Duration.ZERO, outbox);

        delivery.put("plan-write", "the plan", "/tfstate/v1/plan", bytes("plan bytes"), SCOPE);

        assertEquals(1, received.size());
        Received request = received.get(0);
        assertEquals("PUT", request.method());
        assertEquals("/tfstate/v1/plan", request.path());
        assertEquals("Bearer service-token", request.authorization());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest("plan bytes".getBytes(StandardCharsets.UTF_8))), request.sha256());
        assertArrayEquals("plan bytes".getBytes(StandardCharsets.UTF_8), request.body());
        assertEquals(0, filesIn(outbox));
        assertFalse(delivery.hasPending());
    }

    @Test
    void anOutageShorterThanTheToleranceOnlyDelaysTheWrite() {
        ApiDelivery delivery = delivery(Duration.ofMinutes(5), outbox);
        // Three rounds of three attempts fail (the shared attempts), the fourth round gets through.
        synchronized (answers) {
            for (int i = 0; i < 9; i++) {
                answers.add(503);
            }
        }

        delivery.put("output-write", "the output", "/tfoutput/v1/out", bytes("log"), SCOPE);

        assertEquals(10, received.size());
        assertEquals(List.of(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4)), sleeps);
        assertFalse(delivery.hasPending());
    }

    @Test
    void theBackoffStopsGrowingAtThirtySeconds() {
        ApiDelivery delivery = delivery(Duration.ofMinutes(3), outbox);
        down = true;

        assertThrows(TerraformStateUnavailableException.class,
                () -> delivery.put("output-write", "the output", "/tfoutput/v1/out", bytes("log"), SCOPE));

        assertTrue(sleeps.contains(Duration.ofSeconds(30)));
        assertTrue(sleeps.stream().allMatch(sleep -> sleep.compareTo(Duration.ofSeconds(30)) <= 0));
        Duration waited = sleeps.stream().reduce(Duration.ZERO, Duration::plus);
        assertTrue(waited.compareTo(Duration.ofMinutes(3)) <= 0, "waited " + waited);
    }

    @Test
    void aWriteTheApiNeverConfirmedStaysInThePersistentOutboxAndIsSentLaterInOrder() throws Exception {
        ApiDelivery delivery = delivery(Duration.ofSeconds(10), outbox);
        down = true;

        assertThrows(TerraformStateUnavailableException.class,
                () -> delivery.put("output-write", "the output", "/tfoutput/v1/first", bytes("first"), SCOPE));
        assertTrue(delivery.hasPending());
        // A later write of the same job waits behind the first one.
        assertThrows(TerraformStateUnavailableException.class,
                () -> delivery.sendJson("job-update", "the status", "PATCH", "/api/v1/job/42", "{}".getBytes(), SCOPE));
        assertEquals(4, filesIn(outbox.resolve("42")));

        down = false;
        received.clear();
        assertEquals(2, delivery.drainAll());

        assertEquals(List.of("/tfoutput/v1/first", "/api/v1/job/42"), received.stream().map(Received::path).toList());
        assertEquals("application/vnd.api+json", received.get(1).contentType());
        assertFalse(delivery.hasPending());
    }

    @Test
    void anotherExecutorOnTheSameDirectorySendsWhatWasLeftBeforeARestart() {
        down = true;
        assertThrows(TerraformStateUnavailableException.class, () -> delivery(Duration.ZERO, outbox)
                .put("state-write", "the state JSON", "/tfstate/v1/history/state.json", bytes("{\"serial\":3}"), SCOPE));

        down = false;
        received.clear();
        ApiDelivery afterRestart = delivery(Duration.ZERO, outbox);
        assertTrue(afterRestart.hasPending());
        assertEquals(1, afterRestart.drainAll());

        assertEquals(1, received.size());
        assertArrayEquals("{\"serial\":3}".getBytes(StandardCharsets.UTF_8), received.get(0).body());
        assertFalse(afterRestart.hasPending());
    }

    @Test
    void aWriteTheApiRefusesForGoodIsMovedAsideAndTheNextOnesStillGo() throws Exception {
        ApiDelivery delivery = delivery(Duration.ofSeconds(10), outbox);
        down = true;
        assertThrows(TerraformStateUnavailableException.class,
                () -> delivery.put("output-write", "the output", "/tfoutput/v1/first", bytes("first"), SCOPE));

        down = false;
        synchronized (answers) {
            answers.add(403);
        }
        // The pending write is refused for good; the new one behind it is still sent.
        delivery.sendJson("job-update", "the status", "PATCH", "/api/v1/job/42", "{}".getBytes(), SCOPE);

        assertEquals(2, filesIn(outbox.resolve("failed").resolve("42")));
        assertFalse(delivery.hasPending());
        assertEquals("/api/v1/job/42", received.get(received.size() - 1).path());
    }

    @Test
    void theCallerIsToldWhenItsOwnWriteIsRefused() throws Exception {
        ApiDelivery delivery = delivery(Duration.ZERO, outbox);
        synchronized (answers) {
            answers.add(403);
        }

        TerraformStateUnavailableException e = assertThrows(TerraformStateUnavailableException.class,
                () -> delivery.put("plan-write", "the plan", "/tfstate/v1/plan", bytes("plan"), SCOPE));

        assertTrue(e.getMessage().contains("403"), e.getMessage());
        assertEquals(1, received.size());
        assertEquals(2, filesIn(outbox.resolve("failed").resolve("42")));
    }

    @Test
    void aProxyWithNoRouteToTheApiIsWaitedOutLikeAnOutage() {
        ApiDelivery delivery = delivery(Duration.ofMinutes(5), outbox);
        // An ingress answers 404 while the API restarts, then the API takes the write.
        synchronized (answers) {
            for (int i = 0; i < 4; i++) {
                answers.add(404);
            }
        }

        delivery.put("state-write", "the state JSON", "/tfstate/v1/history/state.json", bytes("{}"), SCOPE);

        assertEquals(5, received.size());
        assertFalse(delivery.hasPending());
        assertFalse(Files.exists(outbox.resolve("failed")));
    }

    @Test
    void aWriteStillNotAcceptedAWeekLaterIsMovedAside() throws Exception {
        down = true;
        assertThrows(TerraformStateUnavailableException.class, () -> delivery(Duration.ZERO, outbox)
                .put("output-write", "the output", "/tfoutput/v1/out", bytes("log"), SCOPE));

        clock.advance(Duration.ofDays(8));
        assertEquals(0, delivery(Duration.ZERO, outbox).drainAll());

        assertEquals(2, filesIn(outbox.resolve("failed").resolve("42")));
        assertFalse(delivery(Duration.ZERO, outbox).hasPending());
    }

    @Test
    void withoutAConfiguredOutboxAFailedWriteIsNotKept() {
        ApiDelivery delivery = delivery(Duration.ZERO, null);
        down = true;

        assertThrows(TerraformStateUnavailableException.class,
                () -> delivery.put("plan-write", "the plan", "/tfstate/v1/plan", bytes("plan"), SCOPE));

        assertFalse(delivery.hasPending());
    }

    @Test
    void aStateGoesToTheBackendLikeTheCliSendsIt() throws Exception {
        ApiDelivery delivery = delivery(Duration.ZERO, outbox);
        String state = "{\"version\":4,\"serial\":7}";

        delivery.pushState("the errored state", "/tfstate/v1/organization/org1/workspace/ws1/backend/terraform.tfstate",
                bytes(state), SCOPE);

        Received request = received.get(0);
        assertEquals("POST", request.method());
        assertEquals("Basic " + Base64.getEncoder().encodeToString("terraform:runner-token".getBytes(StandardCharsets.UTF_8)),
                request.authorization());
        assertEquals(Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5")
                .digest(state.getBytes(StandardCharsets.UTF_8))), request.md5());
        assertEquals(null, request.sha256());
        assertArrayEquals(state.getBytes(StandardCharsets.UTF_8), request.body());
    }

    @Test
    void theBodyIsReadOnceSoAGrowingSourceCannotBreakItsSha256() throws Exception {
        ApiDelivery delivery = delivery(Duration.ZERO, outbox);
        StringBuilder growing = new StringBuilder("line 1\n");
        synchronized (answers) {
            answers.add(500);
        }

        delivery.put("output-write", "the output", "/tfoutput/v1/out", () -> {
            InputStream in = new ByteArrayInputStream(growing.toString().getBytes(StandardCharsets.UTF_8));
            growing.append("line 2\n");
            return in;
        }, SCOPE);

        assertEquals(2, received.size());
        assertArrayEquals("line 1\n".getBytes(StandardCharsets.UTF_8), received.get(1).body());
        assertEquals(received.get(0).sha256(), received.get(1).sha256());
    }

    @Test
    void anEntryThatCannotBeReadIsMovedAside() throws Exception {
        Path job = Files.createDirectories(outbox.resolve("42"));
        Files.writeString(job.resolve("0000000000001-000001.json"), "not json");
        Files.writeString(job.resolve("0000000000001-000001.body"), "body");
        ApiDelivery delivery = delivery(Duration.ZERO, outbox);

        assertFalse(delivery.hasPending());
        assertEquals(0, received.size());
        assertEquals(2, filesIn(outbox.resolve("failed").resolve("42")));
    }

    /** A clock the fake sleeper moves forward. */
    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-14T00:00:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public long millis() {
            return now.toEpochMilli();
        }
    }
}
