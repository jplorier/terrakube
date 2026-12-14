package io.terrakube.executor.plugin.tfstate.api;

import io.terrakube.executor.plugin.tfstate.TerraformState;
import io.terrakube.executor.plugin.tfstate.http.HttpTerraformStateImpl;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * With TerraformStateType=ApiTerraformStateImpl, the {@link ApiDelivery} of the state backend is shared: job and
 * step updates go through the same outbox, after the writes they report on, and {@link ApiOutboxRecovery} sends
 * what is left in it.
 */
@Configuration
@ConditionalOnProperty(name = "io.terrakube.executor.plugin.tfstate.type", havingValue = "ApiTerraformStateImpl")
public class ApiDeliveryConfiguration {

    @Bean
    public ApiDelivery apiDelivery(TerraformState terraformState) {
        if (terraformState instanceof HttpTerraformStateImpl http && http.getDelegate() instanceof ApiTerraformStateImpl api) {
            return api.delivery();
        }
        throw new IllegalStateException("TerraformStateType=ApiTerraformStateImpl but the state backend is "
                + terraformState.getClass().getSimpleName());
    }
}
