package org.dromara.quant.reconcile;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.core.annotation.Order;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@Tag("dev")
class LiveStartupPositionRefreshTest {
    private final QuantCredentialMapper credentials = mock(QuantCredentialMapper.class);
    private final TradingReconciliationService reconciliation = mock(TradingReconciliationService.class);
    private final LiveUserStreamLeaseService leaseService = mock(LiveUserStreamLeaseService.class);
    private final LiveStartupPositionRefresh startup = new LiveStartupPositionRefresh(credentials, reconciliation, leaseService);

    private static QuantCredential credential(long id, String mode) {
        var c = new QuantCredential();
        c.setId(id);
        c.setStatus("0");
        c.setRunMode(mode);
        return c;
    }

    @Test
    void privateStreamLeaseRunnerExecutesBeforeStartupPositionRefresh() {
        assertThatOrderIsBefore(LivePositionStreamTriggers.class, LiveStartupPositionRefresh.class);
    }

    private static void assertThatOrderIsBefore(Class<?> first, Class<?> second) {
        int firstOrder = first.getAnnotation(Order.class).value();
        int secondOrder = second.getAnnotation(Order.class).value();
        org.junit.jupiter.api.Assertions.assertTrue(firstOrder < secondOrder,
            () -> first.getSimpleName() + " must run before " + second.getSimpleName());
    }

    @Test
    void startupRefreshesOwnedLiveAndTestnetEvenWhenNoPeriodicSchedulerRuns() {
        var paper = credential(1L, "PAPER");
        var live = credential(2L, "LIVE");
        var testnet = credential(3L, "TESTNET");
        when(credentials.selectList(any())).thenReturn(List.of(paper, live, testnet));
        when(leaseService.ownsCurrentLease(2L)).thenReturn(true);
        startup.run(new DefaultApplicationArguments());
        verify(reconciliation).refreshPositionsOnly(live);
        verify(reconciliation).refreshPositionsOnly(testnet);
        verify(reconciliation, never()).refreshPositionsOnly(paper);
    }

    @Test
    void startupSkipsLiveSnapshotWhenAnotherNodeOwnsTheLease() {
        var live = credential(2L, "LIVE");
        var testnet = credential(3L, "TESTNET");
        when(credentials.selectList(any())).thenReturn(List.of(live, testnet));
        when(leaseService.ownsCurrentLease(2L)).thenReturn(false);
        assertDoesNotThrow(() -> startup.run(new DefaultApplicationArguments()));
        verify(reconciliation, never()).refreshPositionsOnly(live);
        verify(reconciliation).refreshPositionsOnly(testnet);
    }

    @Test
    void startupRetriesSupersededSnapshotUntilFreshRestCommitSucceeds() {
        var live = credential(2L, "LIVE");
        when(credentials.selectList(any())).thenReturn(List.of(live));
        when(leaseService.ownsCurrentLease(2L)).thenReturn(true);
        doThrow(new TradingReconciliationService.SnapshotSupersededException()).doNothing().when(reconciliation).refreshPositionsOnly(live);
        assertDoesNotThrow(() -> startup.run(new DefaultApplicationArguments()));
        verify(reconciliation, times(2)).refreshPositionsOnly(live);
    }

    @Test
    void startupStillFailsClosedAfterRepeatedAccountEventInvalidation() {
        var live = credential(2L, "LIVE");
        when(credentials.selectList(any())).thenReturn(List.of(live));
        when(leaseService.ownsCurrentLease(2L)).thenReturn(true);
        doThrow(new TradingReconciliationService.SnapshotSupersededException()).when(reconciliation).refreshPositionsOnly(live);
        assertThrows(IllegalStateException.class, () -> startup.run(new DefaultApplicationArguments()));
        verify(reconciliation, times(5)).refreshPositionsOnly(live);
    }

    @Test
    void startupFailsClosedIfAnyOwnedAuthenticatedSnapshotFails() {
        var live = credential(2L, "LIVE");
        when(credentials.selectList(any())).thenReturn(List.of(live));
        when(leaseService.ownsCurrentLease(2L)).thenReturn(true);
        doThrow(new IllegalStateException("REST unavailable")).when(reconciliation).refreshPositionsOnly(live);
        assertThrows(IllegalStateException.class, () -> startup.run(new DefaultApplicationArguments()));
    }
}
