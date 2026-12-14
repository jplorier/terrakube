package io.terrakube.executor.configuration;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.Feign;
import feign.Request;
import feign.RequestInterceptor;
import feign.http2client.Http2Client;
import feign.jackson.JacksonDecoder;
import feign.jackson.JacksonEncoder;
import io.terrakube.client.TerrakubeClient;
import io.terrakube.client.spring.autoconfigure.RestClientProperties;
import io.terrakube.executor.service.executor.ExecutorHeartbeatClient;
import io.terrakube.executor.service.workspace.security.WorkspaceSecurity;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Configuration
@EnableConfigurationProperties(RestClientProperties.class)
public class TerrakubeClientConfiguration {

    private static final Pattern JOB_PATH = Pattern.compile("/organization/([^/?#]+)/job/(\\d+)(?=[/?#]|$)");

    @Bean
    public TerrakubeClient terrakubeClient(
            RestClientProperties restClientProperties,
            WorkspaceSecurity workspaceSecurity) {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.setSerializationInclusion(JsonInclude.Include.NON_NULL);
        objectMapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

        if (!restClientProperties.isEnableSecurity()) {
            return Feign.builder()
                    .encoder(new JacksonEncoder(objectMapper))
                    .decoder(new JacksonDecoder(objectMapper))
                    .client(new Http2Client())
                    .target(TerrakubeClient.class, restClientProperties.getUrl());
        }

        return Feign.builder()
                .encoder(new JacksonEncoder(objectMapper))
                .decoder(new JacksonDecoder(objectMapper))
                .client(new Http2Client())
                .requestInterceptor(template -> {
                    String token = workspaceSecurity.generateAccessToken(1);
                    template.header("Authorization", "Bearer " + token);
                })
                .target(TerrakubeClient.class, restClientProperties.getUrl());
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
