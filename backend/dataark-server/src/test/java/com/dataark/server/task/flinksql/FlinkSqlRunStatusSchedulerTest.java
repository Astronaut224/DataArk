package com.dataark.server.task.flinksql;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

class FlinkSqlRunStatusSchedulerTest {

    @Test
    void tickDelegatesToLifecycleWhenEnabled() {
        FlinkSqlRunLifecycle lifecycle = mock(FlinkSqlRunLifecycle.class);
        FlinkSqlTargetClaimService targetClaims = mock(FlinkSqlTargetClaimService.class);
        when(lifecycle.reconcileActiveRuns()).thenReturn(2);

        new FlinkSqlRunStatusScheduler(lifecycle, targetClaims, true).tick();

        verify(lifecycle).reconcileActiveRuns();
        verify(targetClaims).reconcileAll();
    }

    @Test
    void tickSkipsWhenPollingDisabled() {
        FlinkSqlRunLifecycle lifecycle = mock(FlinkSqlRunLifecycle.class);
        FlinkSqlTargetClaimService targetClaims = mock(FlinkSqlTargetClaimService.class);

        new FlinkSqlRunStatusScheduler(lifecycle, targetClaims, false).tick();

        verify(lifecycle, never()).reconcileActiveRuns();
        verify(targetClaims, never()).reconcileAll();
    }

    @Test
    void tickDoesNotPropagateSingleRoundFailure() {
        FlinkSqlRunLifecycle lifecycle = mock(FlinkSqlRunLifecycle.class);
        FlinkSqlTargetClaimService targetClaims = mock(FlinkSqlTargetClaimService.class);
        when(lifecycle.reconcileActiveRuns()).thenThrow(new IllegalStateException("boom"));

        assertThatCode(() -> new FlinkSqlRunStatusScheduler(lifecycle, targetClaims, true).tick())
                .doesNotThrowAnyException();
        verify(targetClaims).reconcileAll();
    }
}
