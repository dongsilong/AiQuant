package org.dromara.quant.execution;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyFillReplayServiceTest {
    private final QuantOrderMapper orders = mock(QuantOrderMapper.class);
    private final ExchangeGateway.Credential credential = new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET");
    private final ExchangeGateway gateway = mock(ExchangeGateway.class);
    private final QuantStrategyInstanceMapper instances = mock(QuantStrategyInstanceMapper.class);
    private final QuantStrategySymbolMapper strategySymbols = mock(QuantStrategySymbolMapper.class);
    private final QuantSymbolMapper symbols = mock(QuantSymbolMapper.class);
    private final StrictBinanceTradeCollector collector = new StrictBinanceTradeCollector(gateway);
    private final StrategyPositionProjectionMapper mapper = mock(StrategyPositionProjectionMapper.class);
    private final StrategyPositionProjectionService projector = mock(StrategyPositionProjectionService.class);
    private final ExecutionRecordService executions = mock(ExecutionRecordService.class);
    private final StrategyOrderIntentService orderIntents = mock(StrategyOrderIntentService.class);
    private final StrategyFillReplayService replay = new StrategyFillReplayService(
        orders, gateway, instances, strategySymbols, symbols, collector, mapper, projector, executions, orderIntents);

    private static final Instant HISTORY_FROM = Instant.parse("2026-10-14T00:00:00Z");
    private StrategyFillReplayService.ReplayResult replayWithHistory(String symbol, List<ExchangeGateway.TradeSnapshot> trades) {
        when(gateway.queryTrades(eq(credential), eq(symbol), any())).thenAnswer(call -> {
            var range = call.<ExchangeGateway.TimeRange>getArgument(2);
            return trades.stream().filter(trade -> !trade.time().isBefore(range.from()) && !trade.time().isAfter(range.to())).toList();
        });
        return replay.bootstrapInstance(1L, 30L, credential);
    }

    private void prepareInstance(String symbol) {
        prepareInstance(symbol, HISTORY_FROM);
    }

    private void prepareInstance(String symbol, Instant createdAt) {
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setCredentialId(1L);
        instance.setStrategyId(20L);
        instance.setStrategySymbolId(40L);
        instance.setCreatedAt(createdAt == null ? null : LocalDateTime.ofInstant(createdAt, ZoneOffset.UTC));
        QuantStrategySymbol strategySymbol = new QuantStrategySymbol();
        strategySymbol.setSymbolId(50L);
        QuantSymbol quantSymbol = new QuantSymbol();
        quantSymbol.setSymbol(symbol);
        when(instances.selectById(30L)).thenReturn(instance);
        when(strategySymbols.selectById(40L)).thenReturn(strategySymbol);
        when(symbols.selectById(50L)).thenReturn(quantSymbol);
    }

    private ExchangeGateway.TradeSnapshot trade(long id) {
        return trade(id, null);
    }

    private ExchangeGateway.TradeSnapshot trade(long id, String positionSide) {
        return new ExchangeGateway.TradeSnapshot("BTCUSDT", id, 99L, "BUY", BigDecimal.ONE, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO,
            Instant.parse("2026-10-14T02:00:00Z").plusSeconds(id), "USDT", positionSide);
    }

    private ExchangeGateway.TradeSnapshot trade(long id, long orderId, String side) {
        return new ExchangeGateway.TradeSnapshot("BTCUSDT", id, orderId, side, BigDecimal.ONE, BigDecimal.TEN,
            BigDecimal.ZERO, BigDecimal.ZERO, Instant.parse("2026-10-14T02:00:00Z").plusSeconds(id), "USDT", "BOTH");
    }

    private QuantOrder legacyOrder(long orderId, String clientOrderId, String side, boolean reduceOnly) {
        var order = verifiedOrder();
        order.setExchangeOrderId(orderId);
        order.setClientOrderId(clientOrderId);
        order.setSide(side);
        order.setPositionSide("BOTH");
        order.setReduceOnly(reduceOnly);
        return order;
    }

    private QuantExecutionRecord legacyExecution(long orderId, String clientOrderId, String operation) {
        var execution = new QuantExecutionRecord();
        execution.setCredentialId(1L);
        execution.setStrategyId(20L);
        execution.setStrategyInstanceId(30L);
        execution.setSymbol("BTCUSDT");
        execution.setExchangeOrderId(orderId);
        execution.setClientOrderId(clientOrderId);
        execution.setOperationType(operation);
        execution.setExecutionStatus("CONFIRMED");
        return execution;
    }

    private ExchangeGateway.TradeSnapshot trade(long id, long orderId, String side) {
        return new ExchangeGateway.TradeSnapshot("BTCUSDT", id, orderId, side, BigDecimal.ONE, BigDecimal.TEN,
            BigDecimal.ZERO, BigDecimal.ZERO, Instant.parse("2026-10-14T02:00:00Z").plusSeconds(id), "USDT", "BOTH");
    }

    private QuantOrder legacyOrder(long orderId, String clientOrderId, String side, boolean reduceOnly) {
        var order = verifiedOrder();
        order.setExchangeOrderId(orderId);
        order.setClientOrderId(clientOrderId);
        order.setSide(side);
        order.setPositionSide("BOTH");
        order.setReduceOnly(reduceOnly);
        return order;
    }

    private QuantExecutionRecord legacyExecution(long orderId, String clientOrderId, String operation) {
        var execution = new QuantExecutionRecord();
        execution.setCredentialId(1L);
        execution.setStrategyId(20L);
        execution.setStrategyInstanceId(30L);
        execution.setSymbol("BTCUSDT");
        execution.setExchangeOrderId(orderId);
        execution.setClientOrderId(clientOrderId);
        execution.setOperationType(operation);
        execution.setExecutionStatus("CONFIRMED");
        return execution;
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
        return Map.of("strategy_id", 20L, "strategy_instance_id", 30L, "position_side", "LONG", "fill_role", "OPEN",
            "position_cycle_key", "cycle-1", "exchange_side", "BUY", "client_order_id", "client-99");
    }

    @Test
    void replayNormalizesUnicodeTradingSymbolForIntentAndOrderLookup() {
        prepareInstance("牛来USDT");
        var unicodeTrade = new ExchangeGateway.TradeSnapshot("牛来USDT", 7L, 99L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            BigDecimal.ZERO, BigDecimal.ZERO, Instant.parse("2026-10-14T02:00:00Z"), "USDT");
        var order = verifiedOrder();
        order.setSymbol("牛来USDT");
        when(mapper.verifiedIntent(1L, "牛来USDT", 99L)).thenReturn(verifiedOrigin());
        when(orders.selectOne(any())).thenReturn(order);

        var result = replayWithHistory("牛来USDT", List.of(unicodeTrade));

        assertEquals(1, result.projected());
        verify(mapper).verifiedIntent(1L, "牛来USDT", 99L);
        verify(projector).projectHistorical(1L, order, unicodeTrade, StrategyPositionAccounting.PositionSide.LONG,
            StrategyPositionAccounting.Role.OPEN, true);
    }

    @Test
    void explicitlyScopedVerifiedEmptyHistoryCanBecomeReady() {
        prepareInstance("BTCUSDT");
        var result = replayWithHistory("BTCUSDT", List.of());

        assertEquals(0, result.projected());
        assertEquals(0, result.quarantined());
        verify(projector).beginReplay(30L);
        verify(projector).completeReplay(eq(30L), isNull(), isNull(), any());
        verify(projector, never()).projectHistorical(anyLong(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void saturatedHistoryWindowRemainsPendingForRetry() {
        prepareInstance("BTCUSDT");
        when(gateway.queryTrades(eq(credential), eq("BTCUSDT"), any())).thenAnswer(call -> {
            var range = call.<ExchangeGateway.TimeRange>getArgument(2);
            return java.util.Collections.nCopies(1000, trade(1)).stream()
                .filter(trade -> !trade.time().isBefore(range.from()) && !trade.time().isAfter(range.to())).toList();
        });
        assertThrows(IllegalStateException.class, () -> replay.bootstrapInstance(1L, 30L, credential));
        verifyNoInteractions(mapper, orders);
        verify(projector, never()).blockReplay(anyLong());
        verify(projector, never()).beginReplay(anyLong());
    }

    @Test
    void duplicateTradeIdsFailBeforeAnyAttributionOrProjection() {
        prepareInstance("BTCUSDT");
        var conflictingDuplicate = new ExchangeGateway.TradeSnapshot("BTCUSDT", 1L, 99L, "BUY", BigDecimal.ONE,
            new BigDecimal("11"), BigDecimal.ZERO, BigDecimal.ZERO, trade(1).time(), "USDT");
        assertThrows(IllegalStateException.class,
            () -> replayWithHistory("BTCUSDT", List.of(trade(1), conflictingDuplicate)));
        verifyNoInteractions(mapper, orders);
        verify(projector, never()).beginReplay(anyLong());
        verify(projector, never()).blockReplay(anyLong());
    }

    @Test
    void firstMissingOriginQuarantinesWithoutProjection() {
        prepareInstance("BTCUSDT");
        when(orders.selectOne(any())).thenReturn(verifiedOrder());

        var result = replayWithHistory("BTCUSDT", List.of(trade(3), trade(2)));

        assertEquals(0, result.projected());
        assertEquals(List.of(2L), result.quarantineTradeIds());
        verify(mapper).verifiedIntent(1L, "BTCUSDT", 99L);
        verify(projector, never()).projectHistorical(anyLong(), any(), any(), any(), any(), anyBoolean());
        verify(projector).blockReplay(30L);
    }

    @Test
    void laterMissingOriginPreventsProjectionOfEarlierVerifiedFills() {
        prepareInstance("BTCUSDT");
        when(mapper.verifiedIntent(1L, "BTCUSDT", 99L)).thenReturn(verifiedOrigin()).thenReturn(null);
        when(orders.selectOne(any())).thenReturn(verifiedOrder());

        var result = replayWithHistory("BTCUSDT", List.of(trade(2), trade(3)));

        assertEquals(0, result.projected());
        assertEquals(1, result.quarantined());
        assertEquals(List.of(3L), result.quarantineTradeIds());
        verify(projector, never()).projectHistorical(anyLong(), any(), any(), any(), any(), anyBoolean());
        verify(projector).blockReplay(30L);
    }

    @Test
    void mismatchedExchangePositionSideQuarantinesWholeBatchBeforeProjection() {
        prepareInstance("BTCUSDT");
        var order = verifiedOrder();
        when(mapper.verifiedIntent(1L, "BTCUSDT", 99L)).thenReturn(verifiedOrigin());
        when(orders.selectOne(any())).thenReturn(order);

        var outcome = replayWithHistory("BTCUSDT", List.of(trade(2), trade(3, "SHORT")));

        assertEquals(0, outcome.projected());
        assertEquals(1, outcome.quarantined());
        assertEquals(List.of(3L), outcome.quarantineTradeIds());
        verify(projector, never()).projectHistorical(anyLong(), any(), any(), any(), any(), anyBoolean());
        verify(projector).blockReplay(30L);
    }

    @Test
    void mixedStrategyInstancesInOneReplayBatchAreQuarantined() {
        prepareInstance("BTCUSDT");
        var secondOrder = verifiedOrder();
        secondOrder.setStrategyInstanceId(31L);
        when(mapper.verifiedIntent(1L, "BTCUSDT", 99L)).thenReturn(verifiedOrigin()).thenReturn(
            Map.of("strategy_id", 20L, "strategy_instance_id", 31L, "position_side", "LONG", "fill_role", "OPEN",
                "exchange_side", "BUY", "client_order_id", "client-99"));
        when(orders.selectOne(any())).thenReturn(verifiedOrder(), secondOrder);

        var result = replayWithHistory("BTCUSDT", List.of(trade(2), trade(3)));

        assertEquals(0, result.projected());
        assertEquals(List.of(3L), result.quarantineTradeIds());
        verify(projector, never()).projectHistorical(anyLong(), any(), any(), any(), any(), anyBoolean());
        verify(projector).blockReplay(30L);
    }

    @Test
    void fillIntentCannotAttributeAnOrderToAnotherStrategyThanItsInstance() {
        prepareInstance("BTCUSDT");
        var otherStrategyOrder = verifiedOrder();
        otherStrategyOrder.setStrategyId(21L);
        when(mapper.verifiedIntent(1L, "BTCUSDT", 99L)).thenReturn(
            Map.of("strategy_id", 21L, "strategy_instance_id", 30L, "position_side", "LONG",
                "fill_role", "OPEN", "exchange_side", "BUY", "client_order_id", "client-99"));
        when(orders.selectOne(any())).thenReturn(otherStrategyOrder);

        var result = replayWithHistory("BTCUSDT", List.of(trade(2)));

        assertEquals(0, result.projected());
        assertEquals(List.of(2L), result.quarantineTradeIds());
        verify(projector, never()).projectHistorical(anyLong(), any(), any(), any(), any(), anyBoolean());
        verify(projector).blockReplay(30L);
    }

    @Test
    void openLongFillWithSellSideIsQuarantinedBeforeProjection() {
        prepareInstance("BTCUSDT");
        var invalidOrder = verifiedOrder();
        invalidOrder.setSide("SELL");
        when(mapper.verifiedIntent(1L, "BTCUSDT", 99L)).thenReturn(
            Map.of("strategy_id", 20L, "strategy_instance_id", 30L, "position_side", "LONG",
                "fill_role", "OPEN", "exchange_side", "SELL", "client_order_id", "client-99"));
        when(orders.selectOne(any())).thenReturn(invalidOrder);

        var result = replayWithHistory("BTCUSDT", List.of(trade(2)));

        assertEquals(0, result.projected());
        assertEquals(List.of(2L), result.quarantineTradeIds());
        verify(projector, never()).beginReplay(anyLong());
        verify(projector, never()).projectHistorical(anyLong(), any(), any(), any(), any(), anyBoolean());
        verify(projector).blockReplay(30L);
    }

    @Test
    void projectionInvariantFailureBlocksInstanceAndDoesNotMarkReady() {
        prepareInstance("BTCUSDT");
        when(mapper.verifiedIntent(1L, "BTCUSDT", 99L)).thenReturn(verifiedOrigin());
        when(orders.selectOne(any())).thenReturn(verifiedOrder());
        doThrow(new IllegalStateException("inventory cycle mismatch")).when(projector)
            .projectHistorical(anyLong(), any(), any(), any(), any(), anyBoolean());

        assertThrows(IllegalStateException.class, () -> replayWithHistory("BTCUSDT", List.of(trade(2))));

        verify(projector).beginReplay(30L);
        verify(projector).blockReplay(30L);
        verify(projector, never()).completeReplay(anyLong(), any(), any(), any());
    }

    @Test
    void malformedFillBlocksExplicitlyScopedInstanceBeforeFailing() {
        prepareInstance("BTCUSDT");
        var malformed = new ExchangeGateway.TradeSnapshot("BTCUSDT", 9L, 99L, "BUY", BigDecimal.ONE, BigDecimal.TEN,
            null, BigDecimal.ZERO, Instant.parse("2026-10-14T02:00:09Z"), null);

        assertThrows(IllegalStateException.class,
            () -> replayWithHistory("BTCUSDT", List.of(malformed)));

        verify(projector).blockReplay(30L);
        verify(projector, never()).beginReplay(anyLong());
        verify(projector, never()).projectHistorical(anyLong(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    void bootstrapCollectsFromPersistedCreationTimeToOneFixedUpperBound() {
        prepareInstance("BTCUSDT");
        when(gateway.queryTrades(eq(credential), eq("BTCUSDT"), any())).thenReturn(List.of());

        var result = replay.bootstrapInstance(1L, 30L, credential);

        assertEquals(0, result.projected());
        var rangeCaptor = org.mockito.ArgumentCaptor.forClass(ExchangeGateway.TimeRange.class);
        verify(gateway).queryTrades(eq(credential), eq("BTCUSDT"), rangeCaptor.capture());
        assertEquals(HISTORY_FROM, rangeCaptor.getValue().from());
        org.junit.jupiter.api.Assertions.assertTrue(rangeCaptor.getValue().to().isAfter(HISTORY_FROM));
        verify(projector).beginReplay(30L);
        verify(projector).completeReplay(eq(30L), isNull(), isNull(), any());
    }

    @Test
    void instanceOlderThanExchangeLookbackIsBlockedWithoutClaimingCompleteHistory() {
        prepareInstance("BTCUSDT", Instant.parse("2026-04-01T00:00:00Z"));

        assertThrows(IllegalArgumentException.class, () -> replay.bootstrapInstance(1L, 30L, credential));

        verifyNoInteractions(gateway, mapper, orders);
        verify(projector).blockReplay(30L);
        verify(projector, never()).beginReplay(anyLong());
    }

    @Test
    void failedHistoricalCollectionRemainsPendingForAutomaticRetry() {
        prepareInstance("BTCUSDT");
        when(gateway.queryTrades(eq(credential), eq("BTCUSDT"), any()))
            .thenThrow(new IllegalArgumentException("history exceeds exchange lookback"));

        assertThrows(IllegalArgumentException.class, () -> replay.bootstrapInstance(1L, 30L, credential));

        verify(projector, never()).beginReplay(anyLong());
        verify(projector, never()).blockReplay(anyLong());
        verify(projector, never()).completeReplay(anyLong(), any(), any(), any());
    }

    @Test
    void legacyTestnetOpenCloseHistoryReconstructsCycleKeysFromConfirmedExecutionRecords() {
        prepareInstance("BTCUSDT");
        var openFirst = trade(101L, 202L, "BUY");
        var closeFirst = trade(102L, 203L, "SELL");
        var openSecond = trade(103L, 204L, "BUY");
        var order202 = legacyOrder(202L, "client-202", "BUY", false);
        var order203 = legacyOrder(203L, "client-203", "SELL", true);
        var order204 = legacyOrder(204L, "client-204", "BUY", false);
        when(orders.selectOne(any())).thenReturn(order202, order203, order204);
        when(executions.findStrategyExecutionByExchangeOrderId(1L, "BTCUSDT", 202L))
            .thenReturn(legacyExecution(202L, "client-202", "OPEN"));
        when(executions.findStrategyExecutionByExchangeOrderId(1L, "BTCUSDT", 203L))
            .thenReturn(legacyExecution(203L, "client-203", "CLOSE"));
        when(executions.findStrategyExecutionByExchangeOrderId(1L, "BTCUSDT", 204L))
            .thenReturn(legacyExecution(204L, "client-204", "OPEN"));

        var result = replayWithHistory("BTCUSDT", List.of(openFirst, closeFirst, openSecond));

        assertEquals(3, result.projected());
        assertEquals(0, result.quarantined());
        verify(orderIntents).recordLegacyVerified(order202,
            executions.findStrategyExecutionByExchangeOrderId(1L, "BTCUSDT", 202L),
            StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN, "LEGACY-202");
        verify(orderIntents).recordLegacyVerified(order203,
            executions.findStrategyExecutionByExchangeOrderId(1L, "BTCUSDT", 203L),
            StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.CLOSE, "LEGACY-202");
        verify(orderIntents).recordLegacyVerified(order204,
            executions.findStrategyExecutionByExchangeOrderId(1L, "BTCUSDT", 204L),
            StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN, "LEGACY-204");
        verify(projector).projectHistorical(1L, order202, openFirst, StrategyPositionAccounting.PositionSide.LONG,
            StrategyPositionAccounting.Role.OPEN, false);
        verify(projector).projectHistorical(1L, order203, closeFirst, StrategyPositionAccounting.PositionSide.LONG,
            StrategyPositionAccounting.Role.CLOSE, false);
        verify(projector).projectHistorical(1L, order204, openSecond, StrategyPositionAccounting.PositionSide.LONG,
            StrategyPositionAccounting.Role.OPEN, true);
    }

    @Test
    void legacyTestnetOpenCloseHistoryReconstructsCycleKeysFromConfirmedExecutionRecords() {
        prepareInstance("BTCUSDT");
        var openFirst = trade(101L, 202L, "BUY");
        var closeFirst = trade(102L, 203L, "SELL");
        var openSecond = trade(103L, 204L, "BUY");
        var order202 = legacyOrder(202L, "client-202", "BUY", false);
        var order203 = legacyOrder(203L, "client-203", "SELL", true);
        var order204 = legacyOrder(204L, "client-204", "BUY", false);
        when(orders.selectOne(any())).thenReturn(order202, order203, order204);
        when(executions.findStrategyExecutionByExchangeOrderId(1L, "BTCUSDT", 202L))
            .thenReturn(legacyExecution(202L, "client-202", "OPEN"));
        when(executions.findStrategyExecutionByExchangeOrderId(1L, "BTCUSDT", 203L))
            .thenReturn(legacyExecution(203L, "client-203", "CLOSE"));
        when(executions.findStrategyExecutionByExchangeOrderId(1L, "BTCUSDT", 204L))
            .thenReturn(legacyExecution(204L, "client-204", "OPEN"));

        var result = replayWithHistory("BTCUSDT", List.of(openFirst, closeFirst, openSecond));

        assertEquals(3, result.projected());
        assertEquals(0, result.quarantined());
        verify(orderIntents).recordLegacyVerified(order202,
            executions.findStrategyExecutionByExchangeOrderId(1L, "BTCUSDT", 202L),
            StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN, "LEGACY-202");
        verify(orderIntents).recordLegacyVerified(order203,
            executions.findStrategyExecutionByExchangeOrderId(1L, "BTCUSDT", 203L),
            StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.CLOSE, "LEGACY-202");
        verify(orderIntents).recordLegacyVerified(order204,
            executions.findStrategyExecutionByExchangeOrderId(1L, "BTCUSDT", 204L),
            StrategyPositionAccounting.PositionSide.LONG, StrategyPositionAccounting.Role.OPEN, "LEGACY-204");
        verify(projector).projectHistorical(1L, order202, openFirst, StrategyPositionAccounting.PositionSide.LONG,
            StrategyPositionAccounting.Role.OPEN, false);
        verify(projector).projectHistorical(1L, order203, closeFirst, StrategyPositionAccounting.PositionSide.LONG,
            StrategyPositionAccounting.Role.CLOSE, false);
        verify(projector).projectHistorical(1L, order204, openSecond, StrategyPositionAccounting.PositionSide.LONG,
            StrategyPositionAccounting.Role.OPEN, true);
    }

    @Test
    void legacyInstanceWithoutCreationTimeIsBlockedBeforeCollectionOrProjection() {
        prepareInstance("BTCUSDT", null);

        assertThrows(IllegalStateException.class,
            () -> replayWithHistory("BTCUSDT", List.of()));

        verify(projector).blockReplay(30L);
        verify(projector, never()).beginReplay(anyLong());
        verifyNoInteractions(mapper, orders);
    }

    @Test
    void completeHistoryReplaySupportsMoreThanOneThousandFills() {
        prepareInstance("BTCUSDT");
        when(mapper.verifiedIntent(1L, "BTCUSDT", 99L)).thenReturn(verifiedOrigin());
        when(orders.selectOne(any())).thenReturn(verifiedOrder());
        List<ExchangeGateway.TradeSnapshot> fills = java.util.stream.LongStream.rangeClosed(1, 1001)
            .mapToObj(this::trade).toList();

        var result = replayWithHistory("BTCUSDT", fills);

        assertEquals(1001, result.projected());
        assertEquals(0, result.quarantined());
        verify(projector, times(1001)).projectHistorical(anyLong(), any(), any(), any(), any(), anyBoolean());
        verify(projector).completeReplay(eq(30L),
            eq(LocalDateTime.ofInstant(fills.getLast().time(), ZoneOffset.UTC)), eq(1001L), any());
    }

    @Test
    void sortedCompleteHistoryProjectsOnlyVerifiedOrderFacts() {
        prepareInstance("BTCUSDT");
        var order = verifiedOrder();
        when(mapper.verifiedIntent(1L, "BTCUSDT", 99L)).thenReturn(verifiedOrigin());
        when(orders.selectOne(any())).thenReturn(order);

        var outcome = replayWithHistory("BTCUSDT", List.of(trade(3), trade(2)));

        assertEquals(2, outcome.projected());
        assertEquals(0, outcome.quarantined());
        var sequence = inOrder(projector);
        sequence.verify(projector).projectHistorical(1L, order, trade(2), StrategyPositionAccounting.PositionSide.LONG,
            StrategyPositionAccounting.Role.OPEN, false);
        sequence.verify(projector).projectHistorical(1L, order, trade(3), StrategyPositionAccounting.PositionSide.LONG,
            StrategyPositionAccounting.Role.OPEN, true);
    }
}
