package io.terrakube.executor.configuration;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Feign;
import feign.FeignException;
import feign.Request;
import feign.RequestInterceptor;
import feign.RetryableException;
import feign.Retryer;
import feign.codec.ErrorDecoder;
import feign.http2client.Http2Client;
import feign.jackson.JacksonDecoder;
import feign.jackson.JacksonEncoder;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.spring.autoconfigure.RestClientProperties;
import io.terrakube.executor.service.executor.ExecutorHeartbeatClient;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Configuration
@EnableConfigurationProperties(RestClientProperties.class)
public class TerrakubeClientConfiguration {

    private static final Pattern JOB_PATH = Pattern.compile("/organization/([^/?#]+)/job/(\\d+)(?=[/?#]|$)");

    public TerrakubeClient terrakubeClient(
            RestClientProperties restClientProperties,
            WorkspaceSecurity workspaceSecurity) {
        return terrakubeClient(restClientProperties, workspaceSecurity, 0);
    }

    /**
     * {@code outageToleranceSeconds} (ExecutorApiOutageToleranceSeconds): how long a request that cannot reach
     * the API (or gets 502, 503 or 504 from a proxy in front of it) is tried again. Zero keeps Feign's own retries.
     */
    @Bean
    public TerrakubeClient terrakubeClient(
            RestClientProperties restClientProperties,
            WorkspaceSecurity workspaceSecurity,
            @Value("${io.terrakube.executor.plugin.tfstate.api-outage-tolerance-seconds:0}") long outageToleranceSeconds) {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.setSerializationInclusion(JsonInclude.Include.NON_NULL);
        objectMapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

        Feign.Builder builder = Feign.builder()
                .encoder(new JacksonEncoder(objectMapper))
                .decoder(new JacksonDecoder(objectMapper))
                .client(new Http2Client());
        if (outageToleranceSeconds > 0) {
            builder.retryer(new OutageRetryer(Duration.ofSeconds(outageToleranceSeconds), Clock.systemUTC()))
                    .errorDecoder(new GatewayErrorDecoder());
        }
        if (restClientProperties.isEnableSecurity()) {
            builder.requestInterceptor(template -> {
                String token = workspaceSecurity.generateAccessToken(1);
                template.header("Authorization", "Bearer " + token);
            });
        }
        return builder.target(TerrakubeClient.class, restClientProperties.getUrl());
    }

    /**
     * Tries a request again with a pause growing from 1 to 30 seconds until the tolerance has passed. Log batches
     * are left out: they are queued and sent again by their own schedule, which shares its thread with the
     * heartbeat, so they must never wait here.
     */
    static final class OutageRetryer implements Retryer {
        private static final Duration MAX_BACKOFF = Duration.ofSeconds(30);
        private final Duration tolerance;
        private final Clock clock;
        private Instant deadline;
        private Duration backoff = Duration.ofSeconds(1);

        OutageRetryer(Duration tolerance, Clock clock) {
            this.tolerance = tolerance;
            this.clock = clock;
        }

        @Override
        public void continueOrPropagate(RetryableException e) {
            if (e.request() != null && e.request().url() != null && e.request().url().contains("/logs")) {
                throw e;
            }
            Instant now = clock.instant();
            if (deadline == null) {
                deadline = now.plus(tolerance);
            }
            if (!now.plus(backoff).isBefore(deadline)) {
                throw e;
            }
            log.warn("The Terrakube API could not be reached ({}), trying again in {}s (until {})",
                    e.getMessage(), backoff.toSeconds(), deadline);
            try {
                Thread.sleep(backoff.toMillis());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw e;
            }
            backoff = backoff.multipliedBy(2).compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : backoff.multipliedBy(2);
        }

        @Override
        public Retryer clone() {
            return new OutageRetryer(tolerance, clock);
        }
    }

    /**
     * What stands between the executor and an API that is unavailable answers 502, 503 or 504, or 404 with a page that
     * is not JSON (a proxy with no route to it): retried. The API's own 404s are JSON and come back as they are.
     */
    static final class GatewayErrorDecoder implements ErrorDecoder {
        private final ErrorDecoder fallback = new ErrorDecoder.Default();

        @Override
        public Exception decode(String methodKey, feign.Response response) {
            Exception decoded = fallback.decode(methodKey, response);
            int status = response.status();
            boolean gateway = status == 502 || status == 503 || status == 504 || (status == 404 && !json(response));
            if (gateway && !(decoded instanceof RetryableException)) {
                return new RetryableException(status, decoded.getMessage(), response.request().httpMethod(),
                        decoded instanceof FeignException ? decoded : null, (Long) null, response.request());
            }
            return decoded;
        }

        private static boolean json(feign.Response response) {
            return response.headers().entrySet().stream()
                    .filter(header -> "content-type".equalsIgnoreCase(header.getKey()))
                    .flatMap(header -> header.getValue().stream())
                    .anyMatch(value -> value.toLowerCase(java.util.Locale.ROOT).contains("json"));
        }
    }

    /**
     * The job heartbeat through the API, with a service token for the job in its path. Short
     * timeouts: it runs on the scheduler thread every 15 seconds, and a late one is replaced by the next.
     */
    @Bean
    public ExecutorHeartbeatClient executorHeartbeatClient(
            RestClientProperties restClientProperties,
            WorkspaceSecurity workspaceSecurity) {
        Feign.Builder builder = Feign.builder()
                .client(new Http2Client())
                .options(new Request.Options(5, TimeUnit.SECONDS, 10, TimeUnit.SECONDS, false));
        if (restClientProperties.isEnableSecurity()) {
            builder.requestInterceptor(serviceTokenInterceptor(workspaceSecurity));
        }
        return builder.target(ExecutorHeartbeatClient.class, restClientProperties.getUrl());
    }

    private static RequestInterceptor serviceTokenInterceptor(WorkspaceSecurity workspaceSecurity) {
        return template -> {
            // One token per request, for the job the request is about and nothing else.
            Matcher matcher = JOB_PATH.matcher(template.path());
            if (!matcher.find()) {
                throw new IllegalStateException("Refusing to call the Terrakube API without a job: "
                        + template.method() + " " + template.path());
            }
            String token = workspaceSecurity.generateServiceToken(1, matcher.group(1), matcher.group(2), null);
            template.header("Authorization", "Bearer " + token);
        };
    }
}
