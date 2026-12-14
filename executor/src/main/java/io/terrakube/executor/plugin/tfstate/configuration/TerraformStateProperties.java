package io.terrakube.executor.plugin.tfstate.configuration;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.PropertySource;
import org.springframework.stereotype.Component;

@Component
@Getter
@Setter
@PropertySource(value = "classpath:application.properties", ignoreResourceNotFound = true)
@PropertySource(value = "classpath:application-${spring.profiles.active}.properties", ignoreResourceNotFound = true)
@ConfigurationProperties(prefix = "io.terrakube.executor.plugin.tfstate")
public class TerraformStateProperties {

    private TerraformStateType type;
    private boolean httpBackend;
    private int httpTokenTtlMinutes = 360;
    /** ApiTerraformStateImpl: how long to wait for a connection to the API. */
    private int apiConnectTimeoutSeconds = 10;
    /** ApiTerraformStateImpl: how long one request may take until the API answers, the upload included. */
    private int apiRequestTimeoutSeconds = 600;
    /**
     * ApiTerraformStateImpl: how long to keep trying a request the API does not answer (a network drop, an API
     * restart) before the step fails. 0 keeps the short retries of the other backends.
     */
    private int apiOutageToleranceSeconds = 0;
    /**
     * ApiTerraformStateImpl: where writes wait until the API confirms them. On a persistent volume, what could not
     * be sent before a restart is sent afterwards. Empty: a temporary directory.
     */
    private String apiOutboxDirectory = "";
}

