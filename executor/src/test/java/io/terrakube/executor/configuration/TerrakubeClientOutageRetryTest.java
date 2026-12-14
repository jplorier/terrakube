package io.terrakube.executor.configuration;

import feign.Request;
import feign.Response;
import feign.RetryableException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ExecutorApiOutageToleranceSeconds on the Feign client: what is tried again, and for how long. */
class TerrakubeClientOutageRetryTest {

    private static Request request(String url) {
        return Request.create(Request.HttpMethod.GET, url, Collections.emptyMap(), null, StandardCharsets.UTF_8, null);
    }

    private static RetryableException unreachable(String url) {
        return new RetryableException(-1, "Connection refused", Request.HttpMethod.GET, (Long) null, request(url));
    }

    @Test
    void aRequestIsTriedAgainWithinTheTolerance() {
        TerrakubeClientConfiguration.OutageRetryer retryer =
                new TerrakubeClientConfiguration.OutageRetryer(Duration.ofSeconds(3), Clock.systemUTC());

        // The first pause (1 second) fits in 3 seconds; the second (2 seconds) would end after them.
        assertDoesNotThrow(() -> retryer.continueOrPropagate(unreachable("https://api/api/v1/organization/o/job/1")));
        RetryableException again = unreachable("https://api/api/v1/organization/o/job/1");
        assertSame(again, assertThrows(RetryableException.class, () -> retryer.continueOrPropagate(again)));
    }

    @Test
    void logBatchesAreNeverHeldBack() {
        TerrakubeClientConfiguration.OutageRetryer retryer =
                new TerrakubeClientConfiguration.OutageRetryer(Duration.ofMinutes(30), Clock.systemUTC());

        RetryableException logs = unreachable("https://api/logs");
        assertSame(logs, assertThrows(RetryableException.class, () -> retryer.continueOrPropagate(logs)));
    }

    @Test
    void eachRequestGetsItsOwnTolerance() {
        TerrakubeClientConfiguration.OutageRetryer retryer =
                new TerrakubeClientConfiguration.OutageRetryer(Duration.ofSeconds(1), Clock.systemUTC());
        RetryableException first = unreachable("https://api/api/v1/organization/o/job/1");
        assertThrows(RetryableException.class, () -> retryer.continueOrPropagate(first));

        assertTrue(retryer.clone() instanceof TerrakubeClientConfiguration.OutageRetryer);
        assertFalse(retryer.clone() == retryer);
    }

    @Test
    void gatewayErrorsAreRetriedOtherErrorsAreNot() {
        TerrakubeClientConfiguration.GatewayErrorDecoder decoder = new TerrakubeClientConfiguration.GatewayErrorDecoder();
        for (int status : new int[]{502, 503, 504}) {
            assertTrue(decoder.decode("TerrakubeClient#getJobById", response(status)) instanceof RetryableException, "status " + status);
        }
        for (int status : new int[]{400, 403, 404, 500}) {
            assertFalse(decoder.decode("TerrakubeClient#getJobById", response(status, "application/vnd.api+json")) instanceof RetryableException, "status " + status);
        }
    }

    @Test
    void aNotFoundPageFromAProxyIsRetriedTheApisOwnNotFoundIsNot() {
        TerrakubeClientConfiguration.GatewayErrorDecoder decoder = new TerrakubeClientConfiguration.GatewayErrorDecoder();

        assertTrue(decoder.decode("TerrakubeClient#getJobById", response(404, "text/plain; charset=utf-8")) instanceof RetryableException);
        assertFalse(decoder.decode("TerrakubeClient#getJobById", response(404, "application/json")) instanceof RetryableException);
    }

    private static Response response(int status) {
        return response(status, "application/json");
    }

    private static Response response(int status, String contentType) {
        return Response.builder()
                .status(status)
                .reason("test")
                .request(request("https://api/api/v1/organization/o/job/1"))
                .headers(java.util.Map.of("Content-Type", java.util.List.of(contentType)))
                .body("{}", StandardCharsets.UTF_8)
                .build();
    }
}
