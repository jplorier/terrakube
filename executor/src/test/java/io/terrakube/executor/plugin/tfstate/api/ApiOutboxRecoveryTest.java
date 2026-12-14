package io.terrakube.executor.plugin.tfstate.api;

import io.terrakube.executor.service.executor.ExecutorCapacityGate;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApiOutboxRecoveryTest {

    private final ApiDelivery delivery = mock(ApiDelivery.class);
    private final ExecutorCapacityGate gate = new ExecutorCapacityGate();
    private final ApiOutboxRecovery recovery = new ApiOutboxRecovery(delivery, gate);

    @Test
    void sendsWhatIsLeftWhileNoJobRunsAndFreesTheExecutorAfterwards() {
        when(delivery.hasPending()).thenReturn(true, false);

        recovery.drain();

        verify(delivery).drainAll();
        assertTrue(gate.tryAcquire(), "the executor takes jobs again");
    }

    @Test
    void waitsWhileAJobRuns() {
        when(delivery.hasPending()).thenReturn(true);
        gate.tryAcquire();

        recovery.drain();

        verify(delivery, never()).drainAll();
    }

    @Test
    void doesNothingWithAnEmptyOutbox() {
        when(delivery.hasPending()).thenReturn(false);

        recovery.drain();

        verify(delivery, never()).drainAll();
        assertTrue(gate.tryAcquire());
    }

    @Test
    void anErrorStillFreesTheExecutor() {
        when(delivery.hasPending()).thenReturn(true);
        when(delivery.drainAll()).thenThrow(new IllegalStateException("disk full"));

        recovery.drain();

        assertTrue(gate.tryAcquire());
    }
}
