package org.dromara.quant.execution;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.order.domain.QuantOrder;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class StrategyOrderIntentServiceTest {
    private final StrategyOrderIntentMapper mapper = mock(StrategyOrderIntentMapper.class);
    private final StrategyOrderIntentService service = new StrategyOrderIntentService(mapper);

    private ExchangeGateway.OrderRequest request(String side, String position, boolean reduce) {
        return new ExchangeGateway.OrderRequest(null, "BTCUSDT", side, "MARKET", BigDecimal.ONE, null, reduce, position, "cid-1", true);
    }

    private ExchangeGateway.OrderResult result() {
        return new ExchangeGateway.OrderResult(77L, "cid-1", "NEW");
    }

    private Map<String, Object> preDispatch() {
        return Map.of("credential_id", 1L, "symbol", "BTCUSDT", "idempotency_key", "key-1", "strategy_id", 2L,
            "strategy_instance_id", 3L, "operation_type", "OPEN", "position_side", "LONG",
            "exchange_side", "BUY", "client_order_id", "cid-1", "position_cycle_key", "cycle-1");
    }

    @Test
    void matchedHedgePositionAndExplicitOperationCanBeRecorded() {
        when(mapper.pendingByClient(1L, "BTCUSDT", "cid-1")).thenReturn(preDispatch());
        when(mapper.insert(anyLong(), anyString(), anyLong(), anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(1);
        service.record(1L, 2L, 3L, "OPEN", request("BUY", "LONG", false), result());
        verify(mapper).insert(1L, "BTCUSDT", 77L, 2L, 3L, "LONG", "OPEN", "cycle-1", "BUY", "cid-1");
    }

    @Test
    void oneWayBothUsesPersistedLogicalPositionSideAndCycleKey() {
        when(mapper.pendingByClient(1L, "BTCUSDT", "cid-1")).thenReturn(preDispatch());
        when(mapper.insert(anyLong(), anyString(), anyLong(), anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(1);
        service.record(1L, 2L, 3L, "OPEN", request("BUY", "BOTH", false), result());
        verify(mapper).insert(1L, "BTCUSDT", 77L, 2L, 3L, "LONG", "OPEN", "cycle-1", "BUY", "cid-1");
    }

    @Test
    void recoveredOrderPromotesOnlyItsExactPersistedPreDispatchIntent() {
        QuantOrder order = new QuantOrder();
        order.setId(10L);
        order.setExchangeOrderId(77L);
        order.setSymbol("BTCUSDT");
        order.setClientOrderId("cid-1");
        order.setSide("BUY");
        order.setPositionSide("LONG");
        order.setReduceOnly(false);
        when(mapper.pendingByClient(1L, "BTCUSDT", "cid-1")).thenReturn(preDispatch());
        when(mapper.find(1L, "BTCUSDT", 77L)).thenReturn(null, Map.of(
            "strategy_id", 2L, "strategy_instance_id", 3L, "fill_role", "OPEN",
            "position_side", "LONG", "position_cycle_key", "cycle-1",
            "exchange_side", "BUY", "client_order_id", "cid-1"));
        when(mapper.promote(1L, "BTCUSDT", "key-1", "cid-1", 77L)).thenReturn(1);
        when(mapper.bindRecoveredOrder(10L, 1L, "BTCUSDT", 77L, "cid-1", 2L, 3L, "LONG", false)).thenReturn(1);

        org.junit.jupiter.api.Assertions.assertTrue(service.promoteRecoveredOrder(1L, order));

        verify(mapper).promote(1L, "BTCUSDT", "key-1", "cid-1", 77L);
        verify(mapper).bindRecoveredOrder(10L, 1L, "BTCUSDT", 77L, "cid-1", 2L, 3L, "LONG", false);
        org.junit.jupiter.api.Assertions.assertEquals(2L, order.getStrategyId());
        org.junit.jupiter.api.Assertions.assertEquals(3L, order.getStrategyInstanceId());
    }

    @Test
    void verifiedTerminalProtectionChildKeepsTheExchangeHedgeReduceOnlyFlag() {
        QuantOrder order = new QuantOrder();
        order.setId(10L);
        order.setCredentialId(1L);
        order.setExchangeOrderId(77L);
        order.setStrategyId(2L);
        order.setStrategyInstanceId(3L);
        order.setSymbol("VVVUSDT");
        order.setClientOrderId("old-child");
        order.setIdempotencyKey("PROTECTION_CHILD:19:77");
        order.setSide("BUY");
        order.setPositionSide("SHORT");
        order.setReduceOnly(false);
        when(mapper.pendingByClient(1L, "VVVUSDT", "old-child")).thenReturn(null);
        when(mapper.find(1L, "VVVUSDT", 77L)).thenReturn(Map.of(
            "strategy_id", 2L, "strategy_instance_id", 3L, "fill_role", "CLOSE",
            "position_side", "SHORT", "position_cycle_key", "old-cycle",
            "exchange_side", "BUY", "client_order_id", "old-child"));
        when(mapper.countVerifiedTerminalProtectionChild(10L)).thenReturn(0, 1);

        assertThrows(IllegalStateException.class, () -> service.promoteRecoveredOrder(1L, order));
        org.junit.jupiter.api.Assertions.assertTrue(service.promoteRecoveredOrder(1L, order));
        org.junit.jupiter.api.Assertions.assertFalse(order.getReduceOnly());
        verify(mapper, never()).bindRecoveredOrder(10L, 1L, "VVVUSDT", 77L, "old-child", 2L, 3L, "SHORT", true);
    }

    @Test
    void recoveredOrderWithoutPreDispatchIntentRemainsUnattributed() {
        QuantOrder order = new QuantOrder();
        order.setId(10L);
        order.setExchangeOrderId(77L);
        order.setStrategyId(2L);
        order.setStrategyInstanceId(3L);
        order.setSymbol("BTCUSDT");
        order.setClientOrderId("cid-1");
        order.setSide("BUY");
        when(mapper.pendingByClient(1L, "BTCUSDT", "cid-1")).thenReturn(null);
        when(mapper.find(1L, "BTCUSDT", 77L)).thenReturn(null);

        org.junit.jupiter.api.Assertions.assertFalse(service.promoteRecoveredOrder(1L, order));

        verify(mapper, never()).promote(anyLong(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void recoveredHedgeOrderUsesExactRoundExecutionAndPendingCycleFacts() {
        QuantOrder order = new QuantOrder();
        order.setId(10L);
        order.setExchangeOrderId(77L);
        order.setStrategyId(2L);
        order.setStrategyInstanceId(3L);
        order.setSymbol("BTCUSDT");
        order.setClientOrderId("cid-1");
        order.setSide("BUY");
        order.setPositionSide("LONG");
        order.setReduceOnly(false);
        when(mapper.pendingByClient(1L, "BTCUSDT", "cid-1")).thenReturn(null);
        when(mapper.find(1L, "BTCUSDT", 77L)).thenReturn(null, Map.of(
            "strategy_id", 2L, "strategy_instance_id", 3L, "fill_role", "OPEN",
            "position_side", "LONG", "position_cycle_key", "cycle-1",
            "exchange_side", "BUY", "client_order_id", "cid-1"));
        when(mapper.promoteRecoveredHedgeOpen(10L, 1L, "BTCUSDT", 77L, "cid-1")).thenReturn(1);
        when(mapper.bindRecoveredOrder(10L, 1L, "BTCUSDT", 77L, "cid-1", 2L, 3L, "LONG", false)).thenReturn(1);

        org.junit.jupiter.api.Assertions.assertTrue(service.promoteRecoveredOrder(1L, order));

        verify(mapper).promoteRecoveredHedgeOpen(10L, 1L, "BTCUSDT", 77L, "cid-1");
        verify(mapper).bindRecoveredOrder(10L, 1L, "BTCUSDT", 77L, "cid-1", 2L, 3L, "LONG", false);
    }

    @Test
    void recoveredOrderDirectionConflictCannotPromotePreDispatchIntent() {
        QuantOrder order = new QuantOrder();
        order.setId(10L);
        order.setExchangeOrderId(77L);
        order.setStrategyId(2L);
        order.setStrategyInstanceId(3L);
        order.setSymbol("BTCUSDT");
        order.setClientOrderId("cid-1");
        order.setSide("SELL");
        order.setPositionSide("LONG");
        order.setReduceOnly(false);
        when(mapper.pendingByClient(1L, "BTCUSDT", "cid-1")).thenReturn(preDispatch());

        assertThrows(IllegalStateException.class, () -> service.promoteRecoveredOrder(1L, order));
        verify(mapper, never()).promote(anyLong(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void wrongCloseDirectionIsRejectedWithoutAcceptedIntentWrite() {
        when(mapper.pendingByClient(1L, "BTCUSDT", "cid-1")).thenReturn(preDispatch());
        assertThrows(IllegalStateException.class, () -> service.record(1L, 2L, 3L, "CLOSE", request("BUY", "LONG", true), result()));
        verify(mapper, never()).insert(anyLong(), anyString(), anyLong(), anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void missingCycleKeyCannotCreateAcceptedOrderIntent() {
        when(mapper.pendingByClient(1L, "BTCUSDT", "cid-1")).thenReturn(Map.of(
            "strategy_id", 2L, "strategy_instance_id", 3L, "symbol", "BTCUSDT",
            "operation_type", "OPEN", "position_side", "LONG", "exchange_side", "BUY", "client_order_id", "cid-1"));
        assertThrows(IllegalStateException.class, () -> service.record(1L, 2L, 3L, "OPEN", request("BUY", "LONG", false), result()));
        verify(mapper, never()).insert(anyLong(), anyString(), anyLong(), anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void conflictingDuplicateFailsClosed() {
        when(mapper.pendingByClient(1L, "BTCUSDT", "cid-1")).thenReturn(preDispatch());
        when(mapper.insert(anyLong(), anyString(), anyLong(), anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(), anyString()))
            .thenThrow(new DuplicateKeyException("collision"));
        when(mapper.find(1L, "BTCUSDT", 77L)).thenReturn(Map.of("strategy_id", 2L, "strategy_instance_id", 3L,
            "fill_role", "OPEN", "position_side", "LONG", "position_cycle_key", "other-cycle",
            "exchange_side", "BUY", "client_order_id", "cid-1"));
        assertThrows(IllegalStateException.class, () -> service.record(1L, 2L, 3L, "OPEN", request("BUY", "LONG", false), result()));
    }

    @Test
    void verifiedProtectionChildPersistsLogicalPositionSideEvenWhenExchangePositionSideIsBoth() {
        // Real MyBatis selectOne returns null for a missing row; Mockito returns an empty Map by default.
        when(mapper.find(1L, "BTCUSDT", 91L)).thenReturn(null);
        when(mapper.insert(anyLong(), anyString(), anyLong(), anyLong(), anyLong(), anyString(), anyString(),
            anyString(), anyString(), anyString())).thenReturn(1);
        service.recordVerifiedProtectionChild(1L, 2L, 3L, "BTCUSDT", "cycle-1",
            "LONG", "SELL", 91L, "child-client");
        verify(mapper).insert(1L, "BTCUSDT", 91L, 2L, 3L, "LONG", "CLOSE",
            "cycle-1", "SELL", "child-client");
        verify(mapper, never()).pendingByClient(anyLong(), anyString(), anyString());
    }

    @Test
    void exactExistingProtectionChildIsReusedWithoutDuplicateInsert() {
        when(mapper.find(1L, "BTCUSDT", 91L)).thenReturn(Map.of(
            "strategy_id", 2L, "strategy_instance_id", 3L, "fill_role", "CLOSE",
            "position_side", "LONG", "position_cycle_key", "cycle-1",
            "exchange_side", "SELL", "client_order_id", "child-client"));
        service.recordVerifiedProtectionChild(1L, 2L, 3L, "BTCUSDT", "cycle-1",
            "LONG", "SELL", 91L, "child-client");
        verify(mapper, never()).insert(anyLong(), anyString(), anyLong(), anyLong(), anyLong(), anyString(),
            anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void conflictingExistingProtectionChildFailsBeforeAnyInsert() {
        when(mapper.find(1L, "BTCUSDT", 91L)).thenReturn(Map.of(
            "strategy_id", 2L, "strategy_instance_id", 3L, "fill_role", "CLOSE",
            "position_side", "LONG", "position_cycle_key", "other-cycle",
            "exchange_side", "SELL", "client_order_id", "child-client"));
        assertThrows(IllegalStateException.class, () -> service.recordVerifiedProtectionChild(
            1L, 2L, 3L, "BTCUSDT", "cycle-1", "LONG", "SELL", 91L, "child-client"));
        verify(mapper, never()).insert(anyLong(), anyString(), anyLong(), anyLong(), anyLong(), anyString(),
            anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void exactConcurrentProtectionChildInsertRaceIsIdempotent() {
        when(mapper.find(1L, "BTCUSDT", 91L)).thenReturn(null, Map.of(
            "strategy_id", 2L, "strategy_instance_id", 3L, "fill_role", "CLOSE",
            "position_side", "LONG", "position_cycle_key", "cycle-1",
            "exchange_side", "SELL", "client_order_id", "child-client"));
        when(mapper.insert(anyLong(), anyString(), anyLong(), anyLong(), anyLong(), anyString(), anyString(),
            anyString(), anyString(), anyString())).thenThrow(new DuplicateKeyException("same key concurrent insert"));
        service.recordVerifiedProtectionChild(1L, 2L, 3L, "BTCUSDT", "cycle-1",
            "LONG", "SELL", 91L, "child-client");
        verify(mapper, times(2)).find(1L, "BTCUSDT", 91L);
        verify(mapper).insert(1L, "BTCUSDT", 91L, 2L, 3L, "LONG", "CLOSE", "cycle-1", "SELL", "child-client");
    }

    @Test
    void conflictingProtectionChildReplayIsRejected() {
        when(mapper.insert(anyLong(), anyString(), anyLong(), anyLong(), anyLong(), anyString(), anyString(),
            anyString(), anyString(), anyString())).thenThrow(new DuplicateKeyException("collision"));
        when(mapper.find(1L, "BTCUSDT", 91L)).thenReturn(null, Map.of(
            "strategy_id", 2L, "strategy_instance_id", 3L, "fill_role", "CLOSE",
            "position_side", "LONG", "position_cycle_key", "other-cycle",
            "exchange_side", "SELL", "client_order_id", "child-client"));
        assertThrows(IllegalStateException.class, () -> service.recordVerifiedProtectionChild(
            1L, 2L, 3L, "BTCUSDT", "cycle-1", "LONG", "SELL", 91L, "child-client"));
    }

    @Test
    void protectionChildCannotBeAttributedFromAnInconsistentCloseSide() {
        assertThrows(IllegalStateException.class, () -> service.recordVerifiedProtectionChild(
            1L, 2L, 3L, "BTCUSDT", "cycle-1", "LONG", "BUY", 91L, "child-client"));
        verifyNoInteractions(mapper);
    }


}
