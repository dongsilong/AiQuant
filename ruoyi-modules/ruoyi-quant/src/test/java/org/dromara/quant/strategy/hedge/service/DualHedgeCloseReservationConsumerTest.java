package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.AccountPositionSnapshotQuery;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DualHedgeCloseReservationConsumerTest {

    private final ExecutionRecordService executions = mock(ExecutionRecordService.class);
    private final QuantStrategyHedgeRoundService rounds = mock(QuantStrategyHedgeRoundService.class);
    private final StrategyPositionStateService positionStates = mock(StrategyPositionStateService.class);
    private final QuantCredentialMapper credentials = mock(QuantCredentialMapper.class);
    private final AccountPositionSnapshotQuery positionSnapshotQuery = mock(AccountPositionSnapshotQuery.class);
    private final StrategyRuntimeLeaseService leases = mock(StrategyRuntimeLeaseService.class);
    private final TradeExecutionApplicationService execution = mock(TradeExecutionApplicationService.class);
    private final DualHedgeCloseReservationConsumer consumer = new DualHedgeCloseReservationConsumer(
        executions, rounds, positionStates, credentials, positionSnapshotQuery, leases, execution);

    @Test
    void claimsOnlyTheExactClosingLegAndPositionCycle() {
        QuantStrategyHedgeRound round = round();
        QuantStrategyPositionState state = positionState();
        QuantExecutionRecord record = reservation();
        when(executions.findReservedManualCloses(eq(List.of(7L)), any(LocalDateTime.class), eq(100)))
            .thenReturn(List.of(record));
        when(rounds.findUnfinishedByInstance(7L)).thenReturn(List.of(round));
        when(rounds.findByIdForUpdate(10L)).thenReturn(round);
        when(positionStates.findByInstanceForUpdate(7L, "LONG")).thenReturn(state);
        when(executions.findForUpdate(8L, "close-key")).thenReturn(record);
        when(executions.claimReservedManualClose(eq(record), anyString(), any(LocalDateTime.class),
            any(LocalDateTime.class))).thenAnswer(invocation -> {
                record.setClaimToken(invocation.getArgument(1));
                record.setClaimUntil(invocation.getArgument(3));
                return true;
            });

        List<DualHedgeCloseReservationConsumer.ClaimedClose> claimed = consumer.claimReservedCloses(7L);

        assertEquals(1, claimed.size());
        assertEquals("LONG", claimed.get(0).legKey());
        assertEquals("cycle-long", record.getPositionCycleKey());
        assertEquals(claimed.get(0).claimToken(), record.getClaimToken());
        verify(positionStates).findByInstanceForUpdate(7L, "LONG");
    }

    @Test
    void dispatchesOnlyWhenTheTrustedExchangePositionMatchesThePersistedLegQuantity() {
        QuantExecutionRecord record = reservation();
        record.setClaimToken("claim-token");
        QuantCredential credential = new QuantCredential();
        credential.setId(8L);
        credential.setRunMode("TESTNET");
        credential.setCredentialRuntimeVersion(4L);
        when(credentials.selectById(8L)).thenReturn(credential);
        when(leases.acquireOrRenew(7L, 8L, "BTCUSDT", 4L)).thenReturn(true);
        ExchangeGateway.Credential exchangeCredential =
            new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET");
        when(execution.toCredential(credential)).thenReturn(exchangeCredential);
        when(positionSnapshotQuery.query(8L, exchangeCredential)).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("2.00"),
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, null, null, 10, null, null)));

        consumer.dispatch(List.of(new DualHedgeCloseReservationConsumer.ClaimedClose(
            record, "LONG", "claim-token", new BigDecimal("2.00"))));

        verify(execution).closeReservedByRuntime(record, "LONG", "claim-token", 4L);
    }

    @Test
    void doesNotDispatchWhenExchangeQuantityDiffersFromTheReservedPositionState() {
        QuantExecutionRecord record = reservation();
        record.setClaimToken("claim-token");
        QuantCredential credential = new QuantCredential();
        credential.setId(8L);
        credential.setRunMode("TESTNET");
        credential.setCredentialRuntimeVersion(4L);
        when(credentials.selectById(8L)).thenReturn(credential);
        when(leases.acquireOrRenew(7L, 8L, "BTCUSDT", 4L)).thenReturn(true);
        ExchangeGateway.Credential exchangeCredential =
            new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET");
        when(execution.toCredential(credential)).thenReturn(exchangeCredential);
        when(positionSnapshotQuery.query(8L, exchangeCredential)).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("1.99"),
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, null, null, 10, null, null)));

        consumer.dispatch(List.of(new DualHedgeCloseReservationConsumer.ClaimedClose(
            record, "LONG", "claim-token", new BigDecimal("2.00"))));

        verify(execution, never()).closeReservedByRuntime(any(), anyString(), anyString(), any());
    }

    private static QuantStrategyHedgeRound round() {
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setId(10L);
        round.setCredentialId(8L);
        round.setStrategyId(9L);
        round.setInstanceId(7L);
        round.setSymbol("BTCUSDT");
        round.setStatus("CLOSING");
        round.setLongLegStatus("CLOSING");
        round.setShortLegStatus("OPEN");
        round.setLongPositionId(501L);
        round.setShortPositionId(502L);
        return round;
    }

    private static QuantStrategyPositionState positionState() {
        QuantStrategyPositionState state = new QuantStrategyPositionState();
        state.setInstanceId(7L);
        state.setLegKey("LONG");
        state.setDirection("LONG");
        state.setStatus("EXIT_PENDING");
        state.setPositionId(501L);
        state.setPositionCycleKey("cycle-long");
        state.setPositionQty(new BigDecimal("2.00"));
        state.setPendingAction("FIRST_TAKE_PROFIT");
        state.setPendingIdempotencyKey("close-key");
        state.setPendingClientOrderId("close-client");
        state.setRecoveryRequired(false);
        state.setUnsafeRecovery(false);
        return state;
    }

    private static QuantExecutionRecord reservation() {
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setId(90L);
        record.setCredentialId(8L);
        record.setStrategyId(9L);
        record.setStrategyInstanceId(7L);
        record.setOperationType("CLOSE");
        record.setSymbol("BTCUSDT");
        record.setPositionId(501L);
        record.setPositionCycleKey("cycle-long");
        record.setTargetQuantity(BigDecimal.ONE);
        record.setIdempotencyKey("close-key");
        record.setClientOrderId("close-client");
        record.setExecutionStatus("RESERVED");
        return record;
    }
}
