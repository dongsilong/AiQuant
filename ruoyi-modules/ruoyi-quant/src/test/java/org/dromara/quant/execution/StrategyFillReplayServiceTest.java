package org.dromara.quant.execution;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyFillReplayServiceTest {
    private final QuantOrderMapper orders = mock(QuantOrderMapper.class);
    private final StrategyPositionProjectionMapper mapper = mock(StrategyPositionProjectionMapper.class);
    private final StrategyPositionProjectionService projector = mock(StrategyPositionProjectionService.class);
    private final StrategyFillReplayService replay = new StrategyFillReplayService(orders, mapper, projector);

    private static final Instant HISTORY_FROM = Instant.parse("2026-10-14T00:00:00Z");
    private static final Instant HISTORY_TO = Instant.parse("2026-10-15T00:00:00Z");

    private StrictBinanceTradeCollector.VerifiedHistory history(String symbol, List<ExchangeGateway.TradeSnapshot> trades) {
        return new StrictBinanceTradeCollector.VerifiedHistory(symbol, HISTORY_FROM, HISTORY_TO, trades);
    }

    private ExchangeGateway.TradeSnapshot trade(long id) {
        return trade(id, null);
    }

    private ExchangeGateway.TradeSnapshot trade(long id, String positionSide) {
        return new ExchangeGateway.TradeSnapshot("BTCUSDT", id, 99L, "BUY", BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO,
            Instant.parse("2026-10-14T02:00:00Z").plusSeconds(id), "USDT", positionSide);
    }

    private QuantOrder verifiedOrder() {
        var order = new QuantOrder();
        order.setCredentialId(1L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(99L);
        order.setClientOrderId("client-99");
        order.setSide("BUY");
        order.setPositionSide("LONG");
        order.setStrategyId(20L);
        order.setStrategyInstanceId(30L);
        return order;
    }

    private Map<String, Object> verifiedOrigin() {
        return Map.of("strategy_id", 20L, "strategy_instance_id", 30L, "position_side", "LONG", "fill_role", "OPEN", "exchange_side", "BUY", "client_order_id", "client-99");
    }

    @Test
    void replayNormalizesUnicodeTradingSymbolForIntentAndOrderLookup() {
        var unicodeTrade = new ExchangeGateway.TradeSnapshot("牛来USDT", 7L, 99L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            BigDecimal.ZERO, BigDecimal.ZERO, Instant.parse("2026-10-14T02:00:00Z"), "USDT");
        var order = verifiedOrder();
        order.setSymbol("牛来USDT");
        when(mapper.verifiedIntent(1L, "牛来USDT", 99L)).thenReturn(verifiedOrigin());
        when(orders.selectOne(any())).thenReturn(order);

        var result = replay.replayInstance(1L, "牛来USDT", 30L, HISTORY_FROM, HISTORY_TO, history("牛来USDT", List.of(unicodeTrade)));

        assertEquals(1, result.projected());
        verify(mapper).verifiedIntent(1L, "牛来USDT", 99L);
        verify(projector).project(1L, order, unicodeTrade, StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN);
    }

    @Test
    void explicitlyScopedVerifiedEmptyHistoryCanBecomeReady() {
        var result = replay.replayInstance(1L, "BTCUSDT", 30L, HISTORY_FROM, HISTORY_TO, history("BTCUSDT", List.of()));

        assertEquals(0, result.projected());
        assertEquals(0, result.quarantined());
        verify(projector).beginReplay(30L);
        verify(projector).completeReplay(30L, null, null);
        verify(projector, never()).project(anyLong(), any(), any(), any(), any());
    }

    @Test
    void incompleteHistoryFailsBeforeAnyProjectorCall() {
        assertThrows(IllegalStateException.class, () -> replay.replayInstance(1L, "BTCUSDT", 30L, HISTORY_FROM.plusMillis(1), HISTORY_TO, history("BTCUSDT", List.of(trade(1)))));
        verifyNoInteractions(mapper, projector);
    }

    @Test
    void duplicateTradeIdsFailBeforeAnyAttributionOrProjection() {
        assertThrows(IllegalStateException.class, () -> replay.replayInstance(1L, "BTCUSDT", 30L, HISTORY_FROM, HISTORY_TO, history("BTCUSDT", List.of(trade(1), trade(1))) ));
        verifyNoInteractions(mapper, orders, projector);
    }

    @Test
    void firstMissingOriginQuarantinesWithoutProjection() {
        when(orders.selectOne(any())).thenReturn(verifiedOrder());

        var result = replay.replayInstance(1L, "BTCUSDT", 30L, HISTORY_FROM, HISTORY_TO, history("BTCUSDT", List.of(trade(3), trade(2))));

        assertEquals(0, result.projected());
        assertEquals(List.of(2L), result.quarantineTradeIds());
        verify(mapper).verifiedIntent(1L, "BTCUSDT", 99L);
        verify(projector, never()).project(anyLong(), any(), any(), any(), any());
        verify(projector).blockReplay(30L);
    }

    @Test
    void laterMissingOriginPreventsProjectionOfEarlierVerifiedFills() {
        when(mapper.verifiedIntent(1L, "BTCUSDT", 99L)).thenReturn(verifiedOrigin()).thenReturn(null);
        when(orders.selectOne(any())).thenReturn(verifiedOrder());

        var result = replay.replayInstance(1L, "BTCUSDT", 30L, HISTORY_FROM, HISTORY_TO, history("BTCUSDT", List.of(trade(2), trade(3))));

        assertEquals(0, result.projected());
        assertEquals(1, result.quarantined());
        assertEquals(List.of(3L), result.quarantineTradeIds());
        verify(projector, never()).project(anyLong(), any(), any(), any(), any());
        verify(projector).blockReplay(30L);
    }

    @Test
    void mismatchedExchangePositionSideQuarantinesWholeBatchBeforeProjection() {
        var order = verifiedOrder();
        when(mapper.verifiedIntent(1L, "BTCUSDT", 99L)).thenReturn(verifiedOrigin());
        when(orders.selectOne(any())).thenReturn(order);

        var outcome = replay.replayInstance(1L, "BTCUSDT", 30L, HISTORY_FROM, HISTORY_TO, history("BTCUSDT", List.of(trade(2), trade(3, "SHORT"))));

        assertEquals(0, outcome.projected());
        assertEquals(1, outcome.quarantined());
        assertEquals(List.of(3L), outcome.quarantineTradeIds());
        verify(projector, never()).project(anyLong(), any(), any(), any(), any());
        verify(projector).blockReplay(30L);
    }

    @Test
    void mixedStrategyInstancesInOneReplayBatchAreQuarantined() {
        var secondOrder = verifiedOrder();
        secondOrder.setStrategyInstanceId(31L);
        when(mapper.verifiedIntent(1L, "BTCUSDT", 99L)).thenReturn(verifiedOrigin()).thenReturn(
            Map.of("strategy_id", 20L, "strategy_instance_id", 31L, "position_side", "LONG", "fill_role", "OPEN",
                "exchange_side", "BUY", "client_order_id", "client-99"));
        when(orders.selectOne(any())).thenReturn(verifiedOrder(), secondOrder);

        var result = replay.replayInstance(1L, "BTCUSDT", 30L, HISTORY_FROM, HISTORY_TO, history("BTCUSDT", List.of(trade(2), trade(3))));

        assertEquals(0, result.projected());
        assertEquals(List.of(3L), result.quarantineTradeIds());
        verify(projector, never()).project(anyLong(), any(), any(), any(), any());
        verify(projector).blockReplay(30L);
    }

    @Test
    void projectionInvariantFailureBlocksTheInstanceAndDoesNotMarkReady() {
        when(mapper.verifiedIntent(1L, "BTCUSDT", 99L)).thenReturn(verifiedOrigin());
        when(orders.selectOne(any())).thenReturn(verifiedOrder());
        doThrow(new IllegalStateException("inventory cycle mismatch")).when(projector)
            .project(anyLong(), any(), any(), any(), any());

        assertThrows(IllegalStateException.class, () -> replay.replayInstance(1L, "BTCUSDT", 30L, HISTORY_FROM, HISTORY_TO, history("BTCUSDT", List.of(trade(2)))));

        verify(projector).beginReplay(30L);
        verify(projector).blockReplay(30L);
        verify(projector, never()).completeReplay(anyLong(), any(), any());
    }

    @Test
    void malformedFillBlocksExplicitlyScopedInstanceBeforeFailing() {
        var malformed = new ExchangeGateway.TradeSnapshot("BTCUSDT", 9L, 99L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            BigDecimal.ZERO, BigDecimal.ZERO, null, "USDT");

        assertThrows(IllegalStateException.class,
            () -> replay.replayInstance(1L, "BTCUSDT", 30L, HISTORY_FROM, HISTORY_TO, history("BTCUSDT", List.of(malformed))));

        verify(projector).blockReplay(30L);
        verify(projector, never()).beginReplay(anyLong());
        verify(projector, never()).project(anyLong(), any(), any(), any(), any());
    }

    @Test
    void sortedCompleteHistoryProjectsOnlyVerifiedOrderFacts() {
        var order = verifiedOrder();
        when(mapper.verifiedIntent(1L, "BTCUSDT", 99L)).thenReturn(verifiedOrigin());
        when(orders.selectOne(any())).thenReturn(order);

        var outcome = replay.replayInstance(1L, "BTCUSDT", 30L, HISTORY_FROM, HISTORY_TO, history("BTCUSDT", List.of(trade(3), trade(2))));

        assertEquals(2, outcome.projected());
        assertEquals(0, outcome.quarantined());
        var sequence = inOrder(projector);
        sequence.verify(projector).project(1L, order, trade(2), StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN);
        sequence.verify(projector).project(1L, order, trade(3), StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN);
    }
}
