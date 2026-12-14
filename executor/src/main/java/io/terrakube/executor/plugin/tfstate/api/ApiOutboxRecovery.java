package io.terrakube.executor.plugin.tfstate.api;

import io.terrakube.executor.service.executor.ExecutorCapacityGate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Sends what is left in the outbox of {@link ApiDelivery}: writes made before a restart (when the outbox is on a
 * persistent volume) or writes a job gave up on when the API stayed unreachable longer than the tolerance. It
 * runs only while no job does, and holds the executor's capacity meanwhile, so no new job starts before the
 * writes of the previous ones have arrived.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "io.terrakube.executor.plugin.tfstate.type", havingValue = "ApiTerraformStateImpl")
public class ApiOutboxRecovery {

    private final ApiDelivery apiDelivery;
    private final ExecutorCapacityGate executorCapacityGate;

    public ApiOutboxRecovery(ApiDelivery apiDelivery, ExecutorCapacityGate executorCapacityGate) {
        this.apiDelivery = apiDelivery;
        this.executorCapacityGate = executorCapacityGate;
    }

    @Scheduled(initialDelay = 5_000, fixedDelay = 60_000)
    void drain() {
        if (!apiDelivery.hasPending() || !executorCapacityGate.tryAcquire()) {
            return;
        }
        try {
            log.info("Sending the writes left in the outbox before taking a new job");
            int delivered = apiDelivery.drainAll();
            log.info("Delivered {} write(s) from the outbox{}", delivered,
                    apiDelivery.hasPending() ? "; the rest is sent on the next try" : "");
        } catch (RuntimeException e) {
            log.warn("Could not empty the outbox: {}", e.getMessage());
        } finally {
            executorCapacityGate.release();
        }
    }
}
