package org.dromara.quant.strategy.dualhedge.runtime.service;

import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import org.dromara.quant.account.mapper.QuantTradeMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.decision.TradeDecisionLogService;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.OrderLedgerService;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.dromara.quant.reconcile.TradingReconciliationService;
import org.dromara.quant.strategy.dualhedge.runtime.domain.QuantStrategyHedgeRound;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class DualHedgeOrderFactRecoveryServiceTest {
    private final StrategyHedgeRoundService roundService = mock(StrategyHedgeRoundService.class);
    private final ExecutionRecordService executionRecordService = mock(ExecutionRecordService.class);
    private final TradeExecutionApplicationService tradeExecutionService = mock(TradeExecutionApplicationService.class);
    private final QuantOrderMapper orderMapper = mock(QuantOrderMapper.class);
    private final QuantTradeMapper tradeMapper = mock(QuantTradeMapper.class);
    private final OrderLedgerService orderLedgerService = mock(OrderLedgerService.class);
    private final ExchangeGateway gateway = mock(ExchangeGateway.class);
    private final QuantCredentialMapper credentialMapper = mock(QuantCredentialMapper.class);
    private final QuantPositionMapper positionMapper = mock(QuantPositionMapper.class);
    private final QuantProtectionOrderMapper protectionOrderMapper = mock(QuantProtectionOrderMapper.class);
    private final StrategyPositionStateService positionStateService = mock(StrategyPositionStateService.class);
    private final TradingReconciliationService tradingReconciliationService = mock(TradingReconciliationService.class);
    private final TradeDecisionLogService decisionLogs = mock(TradeDecisionLogService.class);
    private final org.dromara.quant.runtime.service.StrategyCloseLifecycleService closeLifecycleService =
        mock(org.dromara.quant.runtime.service.StrategyCloseLifecycleService.class);
    private final DualHedgeLegClosePersistenceService closePersistenceService = mock(DualHedgeLegClosePersistenceService.class);
    private final DualHedgeOrderFactRecoveryService service = new DualHedgeOrderFactRecoveryService(
        roundService, executionRecordService, tradeExecutionService, orderMapper, tradeMapper, orderLedgerService, gateway,
        credentialMapper, positionMapper, protectionOrderMapper, positionStateService, tradingReconciliationService,
        decisionLogs, closeLifecycleService, closePersistenceService);
    private final ExchangeGateway.Credential credential =
        new ExchangeGateway.Credential("api", "secret", "HMAC", "TESTNET");

    @Test
    void summarizesVerifiedFirstTakeProfitAsNetRemainingQuantity() throws Exception {
        var round = round();
        var protection = protection("FIRST_TP", "QFTP_test", 1006409L, "TAKE_PROFIT_MARKET", "UNKNOWN");
        protection.setQuantity(new BigDecimal("3204.5"));
        var child = protectionChild(6409L, "QFTP_test", "FILLED", "3204.5", "3204.5");
        var trade = trade(6409L, "SHORT", "BUY");
        trade.setQuantity(new BigDecimal("3204.5"));
        when(protectionOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(protection));
        when(positionMapper.selectById(901L)).thenReturn(localPosition(901L, "SHORT"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(child));
        when(tradeMapper.selectList(any(Wrapper.class))).thenReturn(List.of(trade));

        Object summary = summarizeProtectionExecutions(round, "SHORT");

        assertTrue((Boolean) summaryValue(summary, "complete"));
        BigDecimal executed = (BigDecimal) summaryValue(summary, "totalExecutedQuantity");
        assertEquals(0, new BigDecimal("3204.5").compareTo(executed));
        assertEquals(0, new BigDecimal("3204.5").compareTo(
            (BigDecimal) summaryValue(summary, "firstTakeProfitExecutedQuantity")));
        assertEquals(0, new BigDecimal("3204.5").compareTo(new BigDecimal("6409").subtract(executed)));
    }

    @Test
    void zeroExecutedProtectionChildWithRecordedTradesKeepsExecutionFactsIncomplete() throws Exception {
        var round = round();
        var protection = protection("HARD_STOP", "QHARD_test", 1006409L, "STOP_MARKET", "CANCELED");
        var child = protectionChild(6409L, "QHARD_test", "CANCELED", "0", "6409");
        var trade = trade(6409L, "SHORT", "BUY");
        trade.setQuantity(BigDecimal.ONE);
        when(protectionOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(protection));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(child));
        when(tradeMapper.selectList(any(Wrapper.class))).thenReturn(List.of(trade));

        Object summary = summarizeProtectionExecutions(round, "SHORT");

        assertFalse((Boolean) summaryValue(summary, "complete"));
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) summaryValue(summary, "totalExecutedQuantity")));
        verify(tradeMapper).selectList(any(Wrapper.class));
    }

    @Test
    void unknownProtectionWithoutChildOrderKeepsExecutionFactsIncomplete() throws Exception {
        var round = round();
        var protection = protection("HARD_STOP", "QHARD_test", 1006409L, "STOP_MARKET", "UNKNOWN");
        when(protectionOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(protection));
        when(positionMapper.selectById(901L)).thenReturn(localPosition(901L, "SHORT"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        Object summary = summarizeProtectionExecutions(round, "SHORT");

        assertFalse((Boolean) summaryValue(summary, "complete"));
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) summaryValue(summary, "totalExecutedQuantity")));
        verify(gateway).queryProtectionOrder(credential, 1006409L, "QHARD_test", "BTCUSDT", protection.getCreatedAtEpochMillis());
        verify(tradeMapper, never()).selectList(any(Wrapper.class));
    }

    @Test
    void terminalLocalProtectionWithTriggeredExchangeEvidenceAndMissingChildRemainsIncomplete() throws Exception {
        var round = round();
        var protection = protection("HARD_STOP", "QHARD_triggered", 1006409L, "STOP_MARKET", "CANCELED");
        when(protectionOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(protection));
        when(positionMapper.selectById(901L)).thenReturn(localPosition(901L, "SHORT"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(gateway.queryProtectionOrder(eq(credential), eq(1006409L), eq("QHARD_triggered"), eq("BTCUSDT"), anyLong()))
            .thenReturn(new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 1006409L, "QHARD_triggered",
                "CANCELED", "BUY", "SHORT", "STOP_MARKET", new BigDecimal("6409"),
                new BigDecimal("900"), Instant.now(), null, true, false, 777L, null,
                Instant.now(), Instant.now(), "CONTRACT_PRICE"));

        Object summary = summarizeProtectionExecutions(round, "SHORT");

        assertFalse((Boolean) summaryValue(summary, "complete"));
        verify(gateway).queryProtectionOrder(eq(credential), eq(1006409L), eq("QHARD_triggered"), eq("BTCUSDT"), anyLong());
        verify(tradeMapper, never()).selectList(any(Wrapper.class));
    }

    @Test
    void unknownProtectionWithoutChildOrderAcceptsExactExchangeConfirmedNoFillTerminalState() throws Exception {
        var round = round();
        var hardStop = protection("HARD_STOP", "QHARD_test", 1006409L, "STOP_MARKET", "UNKNOWN");
        var firstTakeProfit = protection("FIRST_TP", "QFTP_test", 1006410L, "TAKE_PROFIT_MARKET", "UNKNOWN");
        when(protectionOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(hardStop, firstTakeProfit));
        when(positionMapper.selectById(901L)).thenReturn(localPosition(901L, "SHORT"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(gateway.queryProtectionOrder(eq(credential), eq(1006409L), eq("QHARD_test"), eq("BTCUSDT"), anyLong()))
            .thenReturn(protectionSnapshot(1006409L, "QHARD_test", "STOP_MARKET", "CANCELED"));
        when(gateway.queryProtectionOrder(eq(credential), eq(1006410L), eq("QFTP_test"), eq("BTCUSDT"), anyLong()))
            .thenReturn(protectionSnapshot(1006410L, "QFTP_test", "TAKE_PROFIT_MARKET", "EXPIRED"));

        Object summary = summarizeProtectionExecutions(round, "SHORT");

        assertTrue((Boolean) summaryValue(summary, "complete"));
        assertEquals(0, BigDecimal.ZERO.compareTo((BigDecimal) summaryValue(summary, "totalExecutedQuantity")));
        verify(gateway, times(2)).queryProtectionOrder(eq(credential), anyLong(), anyString(), eq("BTCUSDT"), anyLong());
    }

    @Test
    void summarizesUnknownHardStopAndFirstProfitAlongsideVerifiedFilledStepProfit() throws Exception {
        var round = round();
        var hardStop = protection("HARD_STOP", "QHARD_test", 1006409L, "STOP_MARKET", "UNKNOWN");
        var firstTakeProfit = protection("FIRST_TP", "QFTP_test", 1006410L, "TAKE_PROFIT_MARKET", "UNKNOWN");
        var stepTakeProfit = protection("STEP_TP", "QSTEP_test", 1006411L, "STOP_MARKET", "UNKNOWN");
        for (var protection : List.of(hardStop, firstTakeProfit, stepTakeProfit)) {
            protection.setQuantity(new BigDecimal("6.374"));
        }
        var child = protectionChild(6411L, "QSTEP_test", "FILLED", "6.374", "6.374");
        var trade = trade(6411L, "SHORT", "BUY");
        trade.setQuantity(new BigDecimal("6.374"));
        when(protectionOrderMapper.selectList(any(Wrapper.class)))
            .thenReturn(List.of(hardStop, firstTakeProfit, stepTakeProfit));
        when(positionMapper.selectById(901L)).thenReturn(localPosition(901L, "SHORT"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(), List.of(), List.of(child));
        when(tradeMapper.selectList(any(Wrapper.class))).thenReturn(List.of(trade));
        when(gateway.queryProtectionOrder(eq(credential), eq(1006409L), eq("QHARD_test"), eq("BTCUSDT"), anyLong()))
            .thenReturn(new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 1006409L, "QHARD_test",
                "CANCELED", "BUY", "SHORT", "STOP_MARKET", new BigDecimal("6.374"),
                new BigDecimal("900"), Instant.now(), BigDecimal.ZERO, true, false,
                null, null, Instant.now(), null, "CONTRACT_PRICE"));
        when(gateway.queryProtectionOrder(eq(credential), eq(1006410L), eq("QFTP_test"), eq("BTCUSDT"), anyLong()))
            .thenReturn(new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 1006410L, "QFTP_test",
                "EXPIRED", "BUY", "SHORT", "TAKE_PROFIT_MARKET", new BigDecimal("6.374"),
                new BigDecimal("950"), Instant.now(), BigDecimal.ZERO, true, false,
                null, null, Instant.now(), null, "CONTRACT_PRICE"));

        Object summary = summarizeProtectionExecutions(round, "SHORT");

        assertTrue((Boolean) summaryValue(summary, "complete"));
        assertEquals(0, new BigDecimal("6.374").compareTo(
            (BigDecimal) summaryValue(summary, "totalExecutedQuantity")));
        assertEquals(0, BigDecimal.ZERO.compareTo(
            (BigDecimal) summaryValue(summary, "firstTakeProfitExecutedQuantity")));
        assertEquals(0, BigDecimal.ZERO.compareTo(
            (BigDecimal) summaryValue(summary, "hardStopExecutedQuantity")));
        verify(gateway, times(2)).queryProtectionOrder(eq(credential), anyLong(), anyString(), eq("BTCUSDT"), anyLong());
    }

    @Test
    void recoversProtectiveFullCloseWhenVerifiedFlatSnapshotOmitsZeroPositionRows() {
        QuantStrategyHedgeRound round = round();
        stubPositions(List.of());

        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setInstanceId(2L);
        state.setLegKey("SHORT");
        state.setStrategyCycleKey("round-1");
        state.setPositionCycleKey(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "SHORT"));
        state.setPositionId(901L);
        state.setDirection("SHORT");
        state.setPositionQty(new BigDecimal("2"));
        state.setStatus("OPEN");
        state.setRecoveryRequired(false);
        state.setUnsafeRecovery(false);
        when(positionStateService.findByInstanceAndLeg(2L, "SHORT")).thenReturn(state);

        var protection = protection("STEP_TP", "QSTEP_test", 1006409L, "STOP_MARKET", "UNKNOWN");
        protection.setQuantity(new BigDecimal("2"));
        var child = protectionChild(6409L, "QSTEP_test", "FILLED", "2", "2");
        var entryTrade = trade(102L, "SHORT", "SELL");
        var protectionTrade = trade(6409L, "SHORT", "BUY");
        var flatPosition = localPosition(901L, "SHORT");
        flatPosition.setQuantity(BigDecimal.ZERO);

        when(executionRecordService.find(3L, "round-1:LONG:OPEN"))
            .thenReturn(execution("round-1:LONG:OPEN", "FAILED"));
        when(executionRecordService.find(3L, "round-1:SHORT:OPEN"))
            .thenReturn(execution("round-1:SHORT:OPEN", "CONFIRMED"));
        when(gateway.queryOrder(credential, "BTCUSDT", 102L, "client-short"))
            .thenReturn(order(102L, "client-short", "SELL", "SHORT"));
        when(orderLedgerService.syncSnapshot(eq(3L), eq("BTCUSDT"), any(ExchangeGateway.OrderSnapshot.class)))
            .thenAnswer(invocation -> ledgerOrder(invocation.getArgument(2)));
        when(orderMapper.mergeExchangeFactIfMonotonic(any())).thenReturn(1);
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(), List.of(), List.of(child));
        when(tradeMapper.selectList(any(Wrapper.class))).thenReturn(
            List.of(entryTrade), List.of(entryTrade), List.of(protectionTrade));
        when(protectionOrderMapper.selectList(any(Wrapper.class))).thenReturn(
            List.of(), List.of(), List.of(protection));
        when(positionMapper.selectById(901L)).thenReturn(flatPosition);

        var result = service.inspect(round, credential);

        assertEquals(DualHedgeLegStateResolver.CLOSED, result.shortLegStatus());
        assertEquals(StrategyHedgeRoundService.STATUS_CLOSING, result.roundStatus());
        verify(closeLifecycleService).notifyStrategyOrderClose(
            eq(state), any(QuantCredential.class), eq(1L), eq(2L), eq("BTCUSDT"),
            eq(new BigDecimal("2")), eq("EXCHANGE_PROTECTION"),
            contains("双开策略恢复确认保护单成交并关闭持仓"));
        verify(closePersistenceService).persistRecoveredClosed(eq(state), eq(flatPosition), eq(round), eq("SHORT"));
        verify(gateway, never()).placeOrder(any());
        verify(gateway, never()).cancelOrder(any());
    }

    @Test
    void recoversProtectivePartialCloseAndQueuesNotificationForRemainingLeg() {
        QuantStrategyHedgeRound round = round();
        stubPositions(List.of(position("SHORT", "1")));

        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setInstanceId(2L);
        state.setLegKey("SHORT");
        state.setStrategyCycleKey("round-1");
        state.setPositionCycleKey(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "SHORT"));
        state.setPositionId(901L);
        state.setDirection("SHORT");
        state.setPositionQty(new BigDecimal("2"));
        state.setStatus("OPEN");
        state.setRecoveryRequired(false);
        state.setUnsafeRecovery(false);
        when(positionStateService.findByInstanceAndLeg(2L, "SHORT")).thenReturn(state);

        var protection = protection("STEP_TP", "QSTEP_test", 1006409L, "STOP_MARKET", "UNKNOWN");
        protection.setQuantity(new BigDecimal("2"));
        var child = protectionChild(6409L, "QSTEP_test", "FILLED", "2", "1");
        var entryTrade = trade(102L, "SHORT", "SELL");
        var protectionTrade = trade(6409L, "SHORT", "BUY");
        protectionTrade.setQuantity(BigDecimal.ONE);
        var remainingPosition = localPosition(901L, "SHORT");
        remainingPosition.setQuantity(BigDecimal.ONE);

        when(executionRecordService.find(3L, "round-1:LONG:OPEN"))
            .thenReturn(execution("round-1:LONG:OPEN", "FAILED"));
        when(executionRecordService.find(3L, "round-1:SHORT:OPEN"))
            .thenReturn(execution("round-1:SHORT:OPEN", "CONFIRMED"));
        when(gateway.queryOrder(credential, "BTCUSDT", 102L, "client-short"))
            .thenReturn(order(102L, "client-short", "SELL", "SHORT"));
        when(orderLedgerService.syncSnapshot(eq(3L), eq("BTCUSDT"), any(ExchangeGateway.OrderSnapshot.class)))
            .thenAnswer(invocation -> ledgerOrder(invocation.getArgument(2)));
        when(orderMapper.mergeExchangeFactIfMonotonic(any())).thenReturn(1);
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(), List.of(), List.of(child));
        when(tradeMapper.selectList(any(Wrapper.class))).thenReturn(
            List.of(entryTrade), List.of(entryTrade), List.of(protectionTrade));
        when(protectionOrderMapper.selectList(any(Wrapper.class))).thenReturn(
            List.of(), List.of(), List.of(protection));
        when(positionMapper.selectOne(any(Wrapper.class))).thenReturn(remainingPosition);

        var result = service.inspect(round, credential);

        assertEquals(DualHedgeLegStateResolver.OPEN, result.shortLegStatus());
        verify(closeLifecycleService).notifyStrategyOrderClose(
            eq(state), any(QuantCredential.class), eq(1L), eq(2L), eq("BTCUSDT"),
            eq(BigDecimal.ONE), eq("EXCHANGE_PROTECTION"),
            contains("双开策略恢复确认保护单部分成交"));
        verify(gateway, never()).placeOrder(any());
    }

    private static Object summaryValue(Object summary, String accessor) throws Exception {
        var method = summary.getClass().getDeclaredMethod(accessor);
        method.setAccessible(true);
        return method.invoke(summary);
    }

    private Object summarizeProtectionExecutions(QuantStrategyHedgeRound round, String leg) throws Exception {
        var method = DualHedgeOrderFactRecoveryService.class
            .getDeclaredMethod("summarizeProtectionExecutions", QuantStrategyHedgeRound.class, String.class,
                ExchangeGateway.Credential.class);
        method.setAccessible(true);
        return method.invoke(service, round, leg, credential);
    }

    private static org.dromara.quant.protection.domain.QuantProtectionOrder protection(
        String type, String clientOrderId, long algoOrderId, String orderType, String status) {
        var protection = new org.dromara.quant.protection.domain.QuantProtectionOrder();
        protection.setId(algoOrderId);
        protection.setCredentialId(3L);
        protection.setStrategyId(1L);
        protection.setStrategyInstanceId(2L);
        protection.setPositionId(901L);
        protection.setPositionCycleKey(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "SHORT"));
        protection.setSymbol("BTCUSDT");
        protection.setPositionSide("SHORT");
        protection.setExchangeOrderId(algoOrderId);
        protection.setClientOrderId(clientOrderId);
        protection.setProtectionType(type);
        protection.setOrderType(orderType);
        protection.setQuantity(new BigDecimal("6409"));
        protection.setExecutedQuantity(BigDecimal.ZERO);
        protection.setCreatedAtEpochMillis(1796409223001L);
        protection.setStatus(status);
        return protection;
    }

    private static ExchangeGateway.ProtectionOrderSnapshot protectionSnapshot(
        Long algoId, String clientAlgoId, String type, String status) {
        return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", algoId, clientAlgoId, status,
            "BUY", "SHORT", type, new BigDecimal("6409"), new BigDecimal("900"),
            Instant.now(), BigDecimal.ZERO, true, false, null, null, Instant.now(), null, "CONTRACT_PRICE");
    }

    private static org.dromara.quant.order.domain.QuantOrder protectionChild(
        long exchangeOrderId, String clientOrderId, String status, String executed, String original) {
        var order = new org.dromara.quant.order.domain.QuantOrder();
        order.setId(exchangeOrderId);
        order.setCredentialId(3L);
        order.setStrategyId(1L);
        order.setStrategyInstanceId(2L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(exchangeOrderId);
        order.setClientOrderId(clientOrderId);
        order.setSide("BUY");
        order.setPositionSide("SHORT");
        order.setStatus(status);
        order.setReduceOnly(true);
        order.setClosePosition(false);
        order.setOriginalQuantity(new BigDecimal(original));
        order.setExecutedQuantity(new BigDecimal(executed));
        return order;
    }

    @Test
    void persistsVerifiedPartialEntryExposureForProtectionManagement() {
        QuantStrategyHedgeRound round = round();
        stubPositions(List.of(position("LONG", "2"), position("SHORT", "0")));
        when(executionRecordService.find(3L, "round-1:LONG:OPEN"))
            .thenReturn(execution("round-1:LONG:OPEN", "CONFIRMED"));
        when(executionRecordService.find(3L, "round-1:SHORT:OPEN"))
            .thenReturn(execution("round-1:SHORT:OPEN", "FAILED"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        var entryTrade = trade(101L, "LONG", "BUY");
        when(tradeMapper.selectList(any(Wrapper.class))).thenReturn(List.of(entryTrade), List.of(entryTrade));
        when(gateway.queryOrder(credential, "BTCUSDT", 101L, "client-long"))
            .thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 101L, "client-long", "BUY", "MARKET",
                "PARTIALLY_FILLED", BigDecimal.ZERO, new BigDecimal("4"), new BigDecimal("2"),
                Instant.now(), new BigDecimal("100"), "LONG", false, Instant.now(), false));
        when(orderLedgerService.syncSnapshot(eq(3L), eq("BTCUSDT"), any(ExchangeGateway.OrderSnapshot.class)))
            .thenAnswer(invocation -> ledgerOrder(invocation.getArgument(2)));
        when(orderMapper.mergeExchangeFactIfMonotonic(any())).thenReturn(1);
        when(positionMapper.selectOne(any(Wrapper.class))).thenReturn(localPosition(201L, "LONG"));

        var result = service.inspect(round, credential);

        assertEquals(DualHedgeLegStateResolver.PARTIALLY_FILLED, result.longLegStatus());
        assertEquals(StrategyHedgeRoundService.LEG_PARTIALLY_FILLED, round.getLongLegStatus());
        assertEquals(StrategyHedgeRoundService.STATUS_DEGRADED, round.getStatus());
        var recoveredState = org.mockito.ArgumentCaptor.forClass(
            org.dromara.quant.runtime.domain.QuantStrategyPositionState.class);
        verify(positionStateService).insertNew(recoveredState.capture());
        assertEquals("OPEN", recoveredState.getValue().getStatus());
        assertEquals(0, new BigDecimal("2").compareTo(recoveredState.getValue().getPositionQty()));
        var strategyContext = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(decisionLogs).order(eq(3L), any(ExchangeGateway.OrderSnapshot.class), strategyContext.capture());
        assertEquals("round-1", strategyContext.getValue().get("hedgeRoundKey"));
        assertEquals("LONG", strategyContext.getValue().get("positionSide"));
        assertEquals(0, new BigDecimal("2").compareTo(recoveredState.getValue().getInitialPositionQty()));
    }

    @Test
    void increasesInitialPositionQuantityWhenPartialEntryReceivesMoreFills() {
        QuantStrategyHedgeRound round = round();
        stubPositions(List.of(position("LONG", "3"), position("SHORT", "0")));
        when(executionRecordService.find(3L, "round-1:LONG:OPEN"))
            .thenReturn(execution("round-1:LONG:OPEN", "CONFIRMED"));
        when(executionRecordService.find(3L, "round-1:SHORT:OPEN"))
            .thenReturn(execution("round-1:SHORT:OPEN", "FAILED"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        var entryTrade = trade(101L, "LONG", "BUY");
        entryTrade.setQuantity(new BigDecimal("3"));
        when(tradeMapper.selectList(any(Wrapper.class))).thenReturn(List.of(entryTrade), List.of(entryTrade));
        when(gateway.queryOrder(credential, "BTCUSDT", 101L, "client-long"))
            .thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 101L, "client-long", "BUY", "MARKET",
                "PARTIALLY_FILLED", BigDecimal.ZERO, new BigDecimal("4"), new BigDecimal("3"),
                Instant.now(), new BigDecimal("100"), "LONG", false, Instant.now(), false));
        when(orderLedgerService.syncSnapshot(eq(3L), eq("BTCUSDT"), any(ExchangeGateway.OrderSnapshot.class)))
            .thenAnswer(invocation -> ledgerOrder(invocation.getArgument(2)));
        when(orderMapper.mergeExchangeFactIfMonotonic(any())).thenReturn(1);
        var existingState = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        existingState.setId(501L);
        existingState.setVersion(4);
        existingState.setInstanceId(2L);
        existingState.setLegKey("LONG");
        existingState.setDirection("LONG");
        existingState.setStatus("OPEN");
        existingState.setStrategyCycleKey("round-1");
        existingState.setPositionCycleKey(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"));
        existingState.setPositionId(201L);
        existingState.setEntryPrice(new BigDecimal("100"));
        existingState.setPositionQty(new BigDecimal("2"));
        existingState.setInitialPositionQty(new BigDecimal("2"));
        when(positionStateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(existingState);
        QuantPosition updatedLocalPosition = localPosition(201L, "LONG");
        updatedLocalPosition.setQuantity(new BigDecimal("3"));
        when(positionMapper.selectOne(any(Wrapper.class))).thenReturn(updatedLocalPosition);

        service.inspect(round, credential);

        assertEquals(0, new BigDecimal("3").compareTo(existingState.getPositionQty()));
        assertEquals(0, new BigDecimal("3").compareTo(existingState.getInitialPositionQty()));
        verify(positionStateService).save(existingState);
    }

    @Test
    void duplicateEntryTradeIdsCannotVerifyPartialExposure() {
        QuantStrategyHedgeRound round = round();
        stubPositions(List.of(position("LONG", "2"), position("SHORT", "0")));
        when(executionRecordService.find(3L, "round-1:LONG:OPEN"))
            .thenReturn(execution("round-1:LONG:OPEN", "CONFIRMED"));
        when(executionRecordService.find(3L, "round-1:SHORT:OPEN"))
            .thenReturn(execution("round-1:SHORT:OPEN", "FAILED"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        var duplicateTradeA = trade(101L, "LONG", "BUY");
        duplicateTradeA.setQuantity(BigDecimal.ONE);
        var duplicateTradeB = trade(101L, "LONG", "BUY");
        duplicateTradeB.setQuantity(BigDecimal.ONE);
        when(tradeMapper.selectList(any(Wrapper.class)))
            .thenReturn(List.of(duplicateTradeA, duplicateTradeB));
        when(gateway.queryOrder(credential, "BTCUSDT", 101L, "client-long"))
            .thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 101L, "client-long", "BUY", "MARKET",
                "PARTIALLY_FILLED", BigDecimal.ZERO, new BigDecimal("4"), new BigDecimal("2"),
                Instant.now(), new BigDecimal("100"), "LONG", false, Instant.now(), false));
        when(orderLedgerService.syncSnapshot(eq(3L), eq("BTCUSDT"), any(ExchangeGateway.OrderSnapshot.class)))
            .thenAnswer(invocation -> ledgerOrder(invocation.getArgument(2)));
        when(orderMapper.mergeExchangeFactIfMonotonic(any())).thenReturn(1);

        var result = service.inspect(round, credential);

        assertEquals(DualHedgeLegStateResolver.FILLED_POSITION_UNVERIFIED, result.longLegStatus());
        verify(positionStateService, never()).insertNew(any());
        verify(positionStateService, never()).save(any());
    }

    @Test
    void calculatesSymmetricEntryPriceGapPercentage() {
        var longPosition = positionWithEntryPrice("LONG", "100");
        var shortPosition = positionWithEntryPrice("SHORT", "100.2");

        BigDecimal gap = DualHedgeOrderFactRecoveryService.entryPriceGapPercent(longPosition, shortPosition);

        assertEquals(0, gap.compareTo(new BigDecimal("0.19980020")));
    }

    @Test
    void returnsNoGapWhenEitherEntryPriceIsUnavailable() {
        assertNull(DualHedgeOrderFactRecoveryService.entryPriceGapPercent(
            positionWithEntryPrice("LONG", "100"), null));
        assertNull(DualHedgeOrderFactRecoveryService.entryPriceGapPercent(
            positionWithEntryPrice("LONG", "100"), positionWithEntryPrice("SHORT", "0")));
    }

    @Test
    void abortsRoundWhenRecoveryConfirmsNeitherLegWasDispatched() {
        QuantStrategyHedgeRound round = round();

        DualHedgeOrderFactRecoveryService.updateRoundStatus(round,
            DualHedgeLegStateResolver.NOT_DISPATCHED, DualHedgeLegStateResolver.NOT_DISPATCHED);

        assertEquals(StrategyHedgeRoundService.STATUS_ABORTED, round.getStatus());
    }

    @Test
    void oneClosedLegKeepsRoundClosingWhileOtherLegRemainsOpen() {
        QuantStrategyHedgeRound round = round();
        round.setStatus(StrategyHedgeRoundService.STATUS_OPEN);

        DualHedgeOrderFactRecoveryService.updateRoundStatus(round,
            DualHedgeLegStateResolver.CLOSED, DualHedgeLegStateResolver.OPEN);

        assertEquals(StrategyHedgeRoundService.STATUS_CLOSING, round.getStatus());
    }

    @Test
    void bothClosedLegFactsAdvanceClosingRoundToClosed() {
        QuantStrategyHedgeRound round = round();
        round.setStatus(StrategyHedgeRoundService.STATUS_CLOSING);

        DualHedgeOrderFactRecoveryService.updateRoundStatus(round,
            DualHedgeLegStateResolver.CLOSED, DualHedgeLegStateResolver.CLOSED);

        assertEquals(StrategyHedgeRoundService.STATUS_CLOSED, round.getStatus());
    }

    @Test
    void restoresExitPendingLegOnlyWhenExactCloseOrderAndAllCloseFillsProveFlat() {
        QuantStrategyHedgeRound round = round();
        round.setStatus(StrategyHedgeRoundService.STATUS_CLOSING);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_NOT_STARTED);
        round.setShortClientOrderId(null);
        round.setShortOrderId(null);
        stubPositions(List.of());

        String closeKey = "DUAL_HEDGE:round-1:LONG:EXIT:HARD_STOP";
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setInstanceId(2L);
        state.setLegKey("LONG");
        state.setStrategyCycleKey("round-1");
        state.setPositionCycleKey(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"));
        state.setPositionId(201L);
        state.setDirection("LONG");
        state.setPositionQty(new BigDecimal("2"));
        state.setStatus("EXIT_PENDING");
        state.setPendingAction("HARD_STOP");
        state.setPendingIdempotencyKey(closeKey);
        state.setPendingClientOrderId("client-close-long");
        state.setPendingOrderId(301L);
        state.setPendingOrderTime(System.currentTimeMillis());
        state.setPendingTargetQuantity(new BigDecimal("2"));
        when(positionStateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(state);
        QuantPosition alreadyFlatLocalPosition = localPosition(201L, "LONG");
        alreadyFlatLocalPosition.setQuantity(BigDecimal.ZERO);
        when(positionMapper.selectById(201L)).thenReturn(alreadyFlatLocalPosition);

        QuantExecutionRecord closeExecution = new QuantExecutionRecord();
        closeExecution.setCredentialId(3L);
        closeExecution.setStrategyId(1L);
        closeExecution.setStrategyInstanceId(2L);
        closeExecution.setOperationType("CLOSE");
        closeExecution.setSymbol("BTCUSDT");
        closeExecution.setIdempotencyKey(closeKey);
        closeExecution.setClientOrderId("client-close-long");
        closeExecution.setExchangeOrderId(301L);
        closeExecution.setExecutionStatus("CONFIRMED");
        when(executionRecordService.find(3L, closeKey)).thenReturn(closeExecution);
        when(executionRecordService.find(3L, "round-1:SHORT:OPEN"))
            .thenReturn(execution("round-1:SHORT:OPEN", "FAILED"));
        when(gateway.queryOrder(credential, "BTCUSDT", 301L, "client-close-long"))
            .thenReturn(order(301L, "client-close-long", "SELL", "LONG"));
        when(orderLedgerService.syncSnapshot(eq(3L), eq("BTCUSDT"), any(ExchangeGateway.OrderSnapshot.class)))
            .thenAnswer(invocation -> {
                var synced = ledgerOrder(invocation.getArgument(2));
                synced.setStrategyId(1L);
                synced.setStrategyInstanceId(2L);
                return synced;
            });
        when(tradeMapper.selectList(any(Wrapper.class))).thenReturn(List.of(trade(301L, "LONG", "SELL")));

        var result = service.inspect(round, credential);

        assertEquals(DualHedgeLegStateResolver.CLOSED, result.longLegStatus());
        assertEquals(DualHedgeLegStateResolver.NOT_DISPATCHED, result.shortLegStatus());
        verify(closeLifecycleService).notifyRecoveredCloseByOrder(
            eq(state), any(QuantCredential.class), eq(1L), eq("BTCUSDT"),
            argThat(order -> order != null && Long.valueOf(301L).equals(order.orderId())),
            contains("HARD_STOP"));
        verify(closePersistenceService).persistRecoveredClosed(eq(state), any(QuantPosition.class), eq(round), eq("LONG"));
        verify(gateway, never()).placeOrder(any());
        verify(gateway, never()).cancelOrder(any());
    }

    @Test
    void restoresCanceledPartialCloseToVerifiedRemainingOpenQuantity() {
        QuantStrategyHedgeRound round = round();
        round.setStatus(StrategyHedgeRoundService.STATUS_OPEN);
        stubPositions(List.of(position("LONG", "1"), position("SHORT", "0")));
        String closeKey = "DUAL_HEDGE:round-1:LONG:EXIT:FIRST_TAKE_PROFIT";
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setInstanceId(2L);
        state.setLegKey("LONG");
        state.setStrategyCycleKey("round-1");
        state.setPositionCycleKey(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"));
        state.setPositionId(201L);
        state.setDirection("LONG");
        state.setPositionQty(new BigDecimal("2"));
        state.setStatus("EXIT_PENDING");
        state.setPendingAction("FIRST_TAKE_PROFIT");
        state.setPendingIdempotencyKey(closeKey);
        state.setPendingClientOrderId("client-close-long");
        state.setPendingOrderId(301L);
        state.setPendingOrderTime(System.currentTimeMillis());
        state.setPendingTargetQuantity(new BigDecimal("2"));
        when(positionStateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(state);
        when(positionStateService.findByInstanceAndLeg(2L, "SHORT")).thenReturn(null);
        when(positionMapper.selectById(201L)).thenReturn(localPosition(201L, "LONG"));
        QuantExecutionRecord closeExecution = new QuantExecutionRecord();
        closeExecution.setCredentialId(3L);
        closeExecution.setStrategyId(1L);
        closeExecution.setStrategyInstanceId(2L);
        closeExecution.setOperationType("CLOSE");
        closeExecution.setSymbol("BTCUSDT");
        closeExecution.setIdempotencyKey(closeKey);
        closeExecution.setClientOrderId("client-close-long");
        closeExecution.setExchangeOrderId(301L);
        closeExecution.setExecutionStatus("CONFIRMED");
        when(executionRecordService.find(3L, closeKey)).thenReturn(closeExecution);
        when(executionRecordService.find(3L, "round-1:SHORT:OPEN"))
            .thenReturn(execution("round-1:SHORT:OPEN", "FAILED"));
        ExchangeGateway.OrderSnapshot canceledPartial = new ExchangeGateway.OrderSnapshot(
            "BTCUSDT", 301L, "client-close-long", "SELL", "MARKET", "CANCELED",
            BigDecimal.ZERO, new BigDecimal("2"), BigDecimal.ONE, Instant.now(),
            new BigDecimal("100"), "LONG", false, Instant.now(), false);
        when(gateway.queryOrder(credential, "BTCUSDT", 301L, "client-close-long")).thenReturn(canceledPartial);
        when(orderLedgerService.syncSnapshot(eq(3L), eq("BTCUSDT"), any(ExchangeGateway.OrderSnapshot.class)))
            .thenAnswer(invocation -> {
                var synced = ledgerOrder(invocation.getArgument(2));
                synced.setStrategyId(1L);
                synced.setStrategyInstanceId(2L);
                return synced;
            });
        var partialTrade = trade(301L, "LONG", "SELL");
        partialTrade.setQuantity(BigDecimal.ONE);
        when(tradeMapper.selectList(any(Wrapper.class))).thenReturn(List.of(partialTrade));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        var result = service.inspect(round, credential);

        assertEquals(DualHedgeLegStateResolver.OPEN, result.longLegStatus());
        assertTrue(result.longExchangeOrderFound());
        assertEquals(101L, round.getLongOrderId());
        assertEquals("client-long", round.getLongClientOrderId());
        verify(closeLifecycleService).notifyRecoveredCloseByOrder(
            eq(state), any(QuantCredential.class), eq(1L), eq("BTCUSDT"),
            argThat(order -> order != null && Long.valueOf(301L).equals(order.orderId())),
            contains("FIRST_TAKE_PROFIT"));
        verify(closePersistenceService).persistRecoveredPartialClose(
            eq(state), any(QuantPosition.class), eq(round), eq("LONG"),
            eq(BigDecimal.ONE), eq(BigDecimal.ONE));
        verify(closePersistenceService, never()).persistRecoveredClosed(any(), any(), any(), anyString());
        verify(gateway, never()).placeOrder(any());
        verify(gateway, never()).cancelOrder(any());
    }

    @Test
    void pendingCloseWithPartialTargetCannotRecoverWholeLegAsClosed() {
        QuantStrategyHedgeRound round = round();
        round.setStatus(StrategyHedgeRoundService.STATUS_CLOSING);
        stubPositions(List.of(position("LONG", "0"), position("SHORT", "0")));
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setInstanceId(2L);
        state.setLegKey("LONG");
        state.setStrategyCycleKey("round-1");
        state.setPositionCycleKey(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"));
        state.setPositionId(201L);
        state.setDirection("LONG");
        state.setPositionQty(new BigDecimal("2"));
        state.setStatus("EXIT_PENDING");
        state.setPendingAction("FIRST_TAKE_PROFIT");
        state.setPendingIdempotencyKey("partial-close");
        state.setPendingOrderTime(System.currentTimeMillis());
        state.setPendingTargetQuantity(BigDecimal.ONE);
        when(positionStateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(state);
        when(executionRecordService.find(3L, "round-1:SHORT:OPEN"))
            .thenReturn(execution("round-1:SHORT:OPEN", "FAILED"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        var result = service.inspect(round, credential);

        assertEquals(DualHedgeLegStateResolver.CONFLICT, result.longLegStatus());
        verify(gateway, never()).queryOrder(eq(credential), eq("BTCUSDT"), isNull(), anyString());
        verify(closePersistenceService, never()).persistClosed(any(), any());
    }

    @Test
    void failedExecutionWithoutExchangeOrderOrPositionIsNotDispatchedNotConflict() {
        QuantStrategyHedgeRound round = round();
        stubPositions(List.of());
        when(executionRecordService.find(3L, "round-1:LONG:OPEN"))
            .thenReturn(execution("round-1:LONG:OPEN", "FAILED"));
        when(executionRecordService.find(3L, "round-1:SHORT:OPEN"))
            .thenReturn(execution("round-1:SHORT:OPEN", "UNKNOWN"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(gateway.queryOrder(eq(credential), eq("BTCUSDT"), anyLong(), anyString())).thenReturn(null);

        var result = service.inspect(round, credential);

        assertEquals(DualHedgeLegStateResolver.NOT_DISPATCHED, result.longLegStatus());
        assertEquals(DualHedgeLegStateResolver.UNKNOWN, result.shortLegStatus());
        assertEquals(StrategyHedgeRoundService.STATUS_DEGRADED, result.roundStatus());
        verify(gateway, never()).placeOrder(any());
        verify(gateway, never()).cancelOrder(any());
    }

    @Test
    void keepsRoundDegradedWhenAcceptedLongHasNotDispatchedShortAfterRestart() {
        QuantStrategyHedgeRound round = round();
        round.setStatus(StrategyHedgeRoundService.STATUS_OPENING);
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_ACCEPTED);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_NOT_STARTED);

        String longStatus = DualHedgeLegStateResolver.resolve(true, "CONFIRMED", "NEW",
            BigDecimal.ZERO, new BigDecimal("2"), BigDecimal.ZERO, true, false);
        String shortStatus = DualHedgeLegStateResolver.resolve(false, null, null,
            BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, true, false);

        assertEquals(DualHedgeLegStateResolver.ACCEPTED, longStatus);
        assertEquals(DualHedgeLegStateResolver.NOT_DISPATCHED, shortStatus);

        DualHedgeOrderFactRecoveryService.updateRoundStatus(round, longStatus, shortStatus);

        assertEquals(StrategyHedgeRoundService.STATUS_DEGRADED, round.getStatus());
        assertNotEquals(StrategyHedgeRoundService.STATUS_ABORTED, round.getStatus());
    }

    @Test
    void abortsOpeningRoundWhenBothLegsAreProvenNotDispatchedAfterRestart() {
        QuantStrategyHedgeRound round = round();
        round.setStatus(StrategyHedgeRoundService.STATUS_OPENING);
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_NOT_STARTED);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_NOT_STARTED);

        DualHedgeOrderFactRecoveryService.updateRoundStatus(round,
            DualHedgeLegStateResolver.NOT_DISPATCHED, DualHedgeLegStateResolver.NOT_DISPATCHED);

        assertEquals(StrategyHedgeRoundService.STATUS_ABORTED, round.getStatus());
    }

    @Test
    void abortsRoundWhenBothLegsAreTerminalWithoutExposure() {
        QuantStrategyHedgeRound round = round();

        DualHedgeOrderFactRecoveryService.updateRoundStatus(round,
            DualHedgeLegStateResolver.REJECTED, DualHedgeLegStateResolver.CANCELED);

        assertEquals(StrategyHedgeRoundService.STATUS_ABORTED, round.getStatus());
    }

    @Test
    void unknownLegsRemainUnknownAndNeverTriggerOrderMutation() {
        QuantStrategyHedgeRound round = round();
        stubPositions(List.of());
        when(executionRecordService.find(3L, "round-1:LONG:OPEN")).thenReturn(execution("round-1:LONG:OPEN", "UNKNOWN"));
        when(executionRecordService.find(3L, "round-1:SHORT:OPEN")).thenReturn(execution("round-1:SHORT:OPEN", "UNKNOWN"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(gateway.queryOrder(eq(credential), eq("BTCUSDT"), isNull(), anyString())).thenReturn(null);

        var result = service.inspect(round, credential);

        assertEquals(DualHedgeLegStateResolver.UNKNOWN, result.longLegStatus());
        assertEquals(DualHedgeLegStateResolver.UNKNOWN, result.shortLegStatus());
        assertEquals(StrategyHedgeRoundService.STATUS_DEGRADED, result.roundStatus());
        verify(roundService).save(round);
        verifyNoInteractions(orderLedgerService);
        verify(gateway, never()).placeOrder(any());
        verify(gateway, never()).cancelOrder(any());
    }

    @Test
    void marksLegsOpenOnlyWhenFilledOrdersMatchBothCurrentPositions() {
        QuantStrategyHedgeRound round = round();
        stubPositions(List.of(
            position("LONG", "2"), position("SHORT", "2")));
        when(executionRecordService.find(3L, "round-1:LONG:OPEN")).thenReturn(execution("round-1:LONG:OPEN", "CONFIRMED"));
        when(executionRecordService.find(3L, "round-1:SHORT:OPEN")).thenReturn(execution("round-1:SHORT:OPEN", "CONFIRMED"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(tradeMapper.selectList(any(Wrapper.class))).thenReturn(
            List.of(trade(101L, "LONG", "BUY")), List.of(trade(101L, "LONG", "BUY")),
            List.of(trade(102L, "SHORT", "SELL")), List.of(trade(102L, "SHORT", "SELL")));
        when(gateway.queryOrder(credential, "BTCUSDT", 101L, "client-long")).thenReturn(order(101L, "client-long", "BUY", "LONG"));
        when(gateway.queryOrder(credential, "BTCUSDT", 102L, "client-short")).thenReturn(order(102L, "client-short", "SELL", "SHORT"));
        when(orderLedgerService.syncSnapshot(eq(3L), eq("BTCUSDT"), any(ExchangeGateway.OrderSnapshot.class)))
            .thenAnswer(invocation -> ledgerOrder(invocation.getArgument(2)));
        when(orderMapper.mergeExchangeFactIfMonotonic(any())).thenReturn(1);
        when(positionStateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(null);
        when(positionStateService.findByInstanceAndLeg(2L, "SHORT")).thenReturn(null);
        when(positionMapper.selectOne(any(Wrapper.class))).thenReturn(localPosition(201L, "LONG"), localPosition(202L, "SHORT"));

        var result = service.inspect(round, credential);

        assertEquals(DualHedgeLegStateResolver.OPEN, result.longLegStatus());
        assertEquals(DualHedgeLegStateResolver.OPEN, result.shortLegStatus());
        assertEquals(StrategyHedgeRoundService.STATUS_OPEN, result.roundStatus());
        assertEquals(201L, round.getLongPositionId());
        assertEquals(202L, round.getShortPositionId());
        verify(roundService, times(4)).save(round);
        verify(tradingReconciliationService).refreshSymbolPosition(any(QuantCredential.class), eq("BTCUSDT"), eq(credential));
        verify(orderLedgerService).syncSnapshot(eq(3L), eq("BTCUSDT"),
            argThat(snapshot -> snapshot != null && Long.valueOf(101L).equals(snapshot.orderId())));
        verify(orderLedgerService).syncSnapshot(eq(3L), eq("BTCUSDT"),
            argThat(snapshot -> snapshot != null && Long.valueOf(102L).equals(snapshot.orderId())));
        verify(executionRecordService).markRecovered(any(QuantExecutionRecord.class), eq(101L), eq("FILLED"));
        verify(executionRecordService).markRecovered(any(QuantExecutionRecord.class), eq(102L), eq("FILLED"));
        verify(orderMapper, times(2)).mergeExchangeFactIfMonotonic(any());
        var recoveredStates = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.runtime.domain.QuantStrategyPositionState.class);
        verify(positionStateService, times(2)).insertNew(recoveredStates.capture());
        assertEquals(List.of("LONG", "SHORT"), recoveredStates.getAllValues().stream()
            .map(org.dromara.quant.runtime.domain.QuantStrategyPositionState::getLegKey).toList());
        assertEquals(List.of("OPEN", "OPEN"), recoveredStates.getAllValues().stream()
            .map(org.dromara.quant.runtime.domain.QuantStrategyPositionState::getStatus).toList());
        assertEquals(List.of("round-1", "round-1"), recoveredStates.getAllValues().stream()
            .map(org.dromara.quant.runtime.domain.QuantStrategyPositionState::getStrategyCycleKey).toList());
        assertEquals(List.of(
            org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"),
            org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "SHORT")),
            recoveredStates.getAllValues().stream()
                .map(org.dromara.quant.runtime.domain.QuantStrategyPositionState::getPositionCycleKey).toList());
        assertEquals(List.of(true, true), recoveredStates.getAllValues().stream()
            .map(org.dromara.quant.runtime.domain.QuantStrategyPositionState::getUnsafeRecovery).toList());
        assertEquals(List.of(201L, 202L), recoveredStates.getAllValues().stream()
            .map(org.dromara.quant.runtime.domain.QuantStrategyPositionState::getPositionId).toList());
    }

    @Test
    void reusesClosedLegStateForANewConfirmedRound() {
        QuantStrategyHedgeRound round = round();
        round.setHedgeRoundKey("round-2");
        round.setLongIdempotencyKey("round-2:LONG:OPEN");
        round.setShortIdempotencyKey("round-2:SHORT:OPEN");
        stubPositions(List.of(
            position("LONG", "2"), position("SHORT", "2")));
        when(executionRecordService.find(3L, "round-2:LONG:OPEN")).thenReturn(execution("round-2:LONG:OPEN", "CONFIRMED"));
        when(executionRecordService.find(3L, "round-2:SHORT:OPEN")).thenReturn(execution("round-2:SHORT:OPEN", "CONFIRMED"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(tradeMapper.selectList(any(Wrapper.class))).thenReturn(
            List.of(trade(101L, "LONG", "BUY")), List.of(trade(101L, "LONG", "BUY")),
            List.of(trade(102L, "SHORT", "SELL")), List.of(trade(102L, "SHORT", "SELL")));
        when(gateway.queryOrder(credential, "BTCUSDT", 101L, "client-long")).thenReturn(order(101L, "client-long", "BUY", "LONG"));
        when(gateway.queryOrder(credential, "BTCUSDT", 102L, "client-short")).thenReturn(order(102L, "client-short", "SELL", "SHORT"));
        when(orderLedgerService.syncSnapshot(eq(3L), eq("BTCUSDT"), any(ExchangeGateway.OrderSnapshot.class)))
            .thenAnswer(invocation -> ledgerOrder(invocation.getArgument(2)));
        when(orderMapper.mergeExchangeFactIfMonotonic(any())).thenReturn(1);
        var closedLong = closedLeg("LONG");
        var closedShort = closedLeg("SHORT");
        when(positionStateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(closedLong);
        when(positionStateService.findByInstanceAndLeg(2L, "SHORT")).thenReturn(closedShort);
        when(positionMapper.selectOne(any(Wrapper.class))).thenReturn(localPosition(301L, "LONG"), localPosition(302L, "SHORT"));

        var result = service.inspect(round, credential);

        assertEquals(DualHedgeLegStateResolver.OPEN, result.longLegStatus());
        assertEquals(DualHedgeLegStateResolver.OPEN, result.shortLegStatus());
        assertEquals(StrategyHedgeRoundService.STATUS_OPEN, result.roundStatus());
        verify(orderLedgerService).syncSnapshot(eq(3L), eq("BTCUSDT"),
            argThat(snapshot -> snapshot != null && Long.valueOf(101L).equals(snapshot.orderId())));
        verify(orderLedgerService).syncSnapshot(eq(3L), eq("BTCUSDT"),
            argThat(snapshot -> snapshot != null && Long.valueOf(102L).equals(snapshot.orderId())));
        verify(executionRecordService).markRecovered(any(QuantExecutionRecord.class), eq(101L), eq("FILLED"));
        verify(executionRecordService).markRecovered(any(QuantExecutionRecord.class), eq(102L), eq("FILLED"));
        verify(orderMapper, times(2)).mergeExchangeFactIfMonotonic(any());
        var recoveredStates = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.runtime.domain.QuantStrategyPositionState.class);
        verify(positionStateService, times(2)).replaceClosedForNewCycle(any(), recoveredStates.capture());
        verify(positionStateService, never()).save(any());
        assertEquals(List.of("LONG", "SHORT"), recoveredStates.getAllValues().stream()
            .map(org.dromara.quant.runtime.domain.QuantStrategyPositionState::getLegKey).toList());
        assertEquals(List.of("OPEN", "OPEN"), recoveredStates.getAllValues().stream()
            .map(org.dromara.quant.runtime.domain.QuantStrategyPositionState::getStatus).toList());
        assertEquals(List.of("round-2", "round-2"), recoveredStates.getAllValues().stream()
            .map(org.dromara.quant.runtime.domain.QuantStrategyPositionState::getStrategyCycleKey).toList());
        assertEquals(List.of(
            org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-2", "LONG"),
            org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-2", "SHORT")),
            recoveredStates.getAllValues().stream()
                .map(org.dromara.quant.runtime.domain.QuantStrategyPositionState::getPositionCycleKey).toList());
        assertEquals(List.of(true, true), recoveredStates.getAllValues().stream()
            .map(org.dromara.quant.runtime.domain.QuantStrategyPositionState::getUnsafeRecovery).toList());
        assertEquals(List.of(301L, 302L), recoveredStates.getAllValues().stream()
            .map(org.dromara.quant.runtime.domain.QuantStrategyPositionState::getPositionId).toList());
    }

    @Test
    void doesNotRegressExistingClosingLegState() {
        QuantStrategyHedgeRound round = round();
        stubPositions(List.of(
            position("LONG", "2"), position("SHORT", "2")));
        when(executionRecordService.find(3L, "round-1:LONG:OPEN")).thenReturn(execution("round-1:LONG:OPEN", "CONFIRMED"));
        when(executionRecordService.find(3L, "round-1:SHORT:OPEN")).thenReturn(execution("round-1:SHORT:OPEN", "CONFIRMED"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(tradeMapper.selectList(any(Wrapper.class))).thenReturn(
            List.of(trade(101L, "LONG", "BUY")), List.of(trade(101L, "LONG", "BUY")),
            List.of(trade(102L, "SHORT", "SELL")), List.of(trade(102L, "SHORT", "SELL")));
        when(gateway.queryOrder(credential, "BTCUSDT", 101L, "client-long")).thenReturn(order(101L, "client-long", "BUY", "LONG"));
        when(gateway.queryOrder(credential, "BTCUSDT", 102L, "client-short")).thenReturn(order(102L, "client-short", "SELL", "SHORT"));
        when(orderLedgerService.syncSnapshot(eq(3L), eq("BTCUSDT"), any(ExchangeGateway.OrderSnapshot.class)))
            .thenAnswer(invocation -> ledgerOrder(invocation.getArgument(2)));
        when(orderMapper.mergeExchangeFactIfMonotonic(any())).thenReturn(1);
        var closing = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        closing.setInstanceId(2L);
        closing.setLegKey("LONG");
        closing.setStrategyCycleKey("round-1");
        closing.setStatus("CLOSING");
        when(positionStateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(closing);

        assertThrows(IllegalStateException.class, () -> service.inspect(round, credential));

        assertEquals("CLOSING", closing.getStatus());
        verify(positionStateService, never()).save(any());
        verify(roundService).save(round);
        assertEquals(StrategyHedgeRoundService.STATUS_DEGRADED, round.getStatus());
    }

    @Test
    void filledOrdersWithoutCompleteTradeFactsDoNotCreateStrategyPositionState() {
        QuantStrategyHedgeRound round = round();
        stubPositions(List.of(
            position("LONG", "2"), position("SHORT", "2")));
        when(executionRecordService.find(3L, "round-1:LONG:OPEN")).thenReturn(execution("round-1:LONG:OPEN", "CONFIRMED"));
        when(executionRecordService.find(3L, "round-1:SHORT:OPEN")).thenReturn(execution("round-1:SHORT:OPEN", "CONFIRMED"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(tradeMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(gateway.queryOrder(credential, "BTCUSDT", 101L, "client-long")).thenReturn(order(101L, "client-long", "BUY", "LONG"));
        when(gateway.queryOrder(credential, "BTCUSDT", 102L, "client-short")).thenReturn(order(102L, "client-short", "SELL", "SHORT"));
        when(orderLedgerService.syncSnapshot(eq(3L), eq("BTCUSDT"), any(ExchangeGateway.OrderSnapshot.class)))
            .thenAnswer(invocation -> ledgerOrder(invocation.getArgument(2)));
        when(orderMapper.mergeExchangeFactIfMonotonic(any())).thenReturn(1);

        var result = service.inspect(round, credential);
        var secondResult = service.inspect(round, credential);

        assertEquals(DualHedgeLegStateResolver.FILLED_POSITION_UNVERIFIED, result.longLegStatus());
        assertEquals(DualHedgeLegStateResolver.FILLED_POSITION_UNVERIFIED, result.shortLegStatus());
        assertEquals(DualHedgeLegStateResolver.FILLED_POSITION_UNVERIFIED, secondResult.longLegStatus());
        assertEquals(DualHedgeLegStateResolver.FILLED_POSITION_UNVERIFIED, secondResult.shortLegStatus());
        verify(tradingReconciliationService).recoverOrderTrades(eq(3L), eq(credential),
            argThat(order -> order != null && Long.valueOf(101L).equals(order.orderId())));
        verify(tradingReconciliationService).recoverOrderTrades(eq(3L), eq(credential),
            argThat(order -> order != null && Long.valueOf(102L).equals(order.orderId())));
        verify(positionStateService, never()).save(any());
    }

    @Test
    void persistsVerifiedLongLegBeforeShortLegCycleConflictAndKeepsRoundRecoverable() {
        QuantStrategyHedgeRound round = round();
        stubPositions(List.of(
            position("LONG", "2"), position("SHORT", "2")));
        when(executionRecordService.find(3L, "round-1:LONG:OPEN")).thenReturn(execution("round-1:LONG:OPEN", "CONFIRMED"));
        when(executionRecordService.find(3L, "round-1:SHORT:OPEN")).thenReturn(execution("round-1:SHORT:OPEN", "CONFIRMED"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(tradeMapper.selectList(any(Wrapper.class))).thenReturn(
            List.of(trade(101L, "LONG", "BUY")), List.of(trade(101L, "LONG", "BUY")),
            List.of(trade(102L, "SHORT", "SELL")), List.of(trade(102L, "SHORT", "SELL")));
        when(gateway.queryOrder(credential, "BTCUSDT", 101L, "client-long"))
            .thenReturn(order(101L, "client-long", "BUY", "LONG"));
        when(gateway.queryOrder(credential, "BTCUSDT", 102L, "client-short"))
            .thenReturn(order(102L, "client-short", "SELL", "SHORT"));
        when(orderLedgerService.syncSnapshot(eq(3L), eq("BTCUSDT"), any(ExchangeGateway.OrderSnapshot.class)))
            .thenAnswer(invocation -> ledgerOrder(invocation.getArgument(2)));
        when(orderMapper.mergeExchangeFactIfMonotonic(any())).thenReturn(1);
        var staleShort = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        staleShort.setId(502L);
        staleShort.setVersion(4);
        staleShort.setInstanceId(2L);
        staleShort.setLegKey("SHORT");
        staleShort.setStatus("OPEN");
        staleShort.setStrategyCycleKey("round-1");
        staleShort.setPositionCycleKey(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("previous-round", "SHORT"));
        staleShort.setDirection("SHORT");
        staleShort.setEntryPrice(new BigDecimal("100"));
        when(positionStateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(null);
        when(positionStateService.findByInstanceAndLeg(2L, "SHORT")).thenReturn(staleShort);
        when(positionMapper.selectOne(any(Wrapper.class)))
            .thenReturn(localPosition(201L, "LONG"), localPosition(202L, "SHORT"));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> service.inspect(round, credential));

        assertTrue(failure.getMessage().contains("持仓周期冲突"));
        var recoveredLong = org.mockito.ArgumentCaptor.forClass(
            org.dromara.quant.runtime.domain.QuantStrategyPositionState.class);
        verify(positionStateService).insertNew(recoveredLong.capture());
        assertEquals("LONG", recoveredLong.getValue().getLegKey());
        verify(positionStateService, never()).replaceClosedForNewCycle(any(), any());
        verify(roundService, times(2)).save(round);
        assertEquals(201L, round.getLongPositionId());
        assertEquals(StrategyHedgeRoundService.STATUS_DEGRADED, round.getStatus());
        assertEquals(StrategyHedgeRoundService.LEG_OPEN, round.getLongLegStatus());
        assertEquals(StrategyHedgeRoundService.LEG_OPEN, round.getShortLegStatus());
    }

    @Test
    void persistsVerifiedShortLegWhenLongLegCycleConflictsAndKeepsRoundRecoverable() {
        QuantStrategyHedgeRound round = round();
        stubPositions(List.of(
            position("LONG", "2"), position("SHORT", "2")));
        when(executionRecordService.find(3L, "round-1:LONG:OPEN")).thenReturn(execution("round-1:LONG:OPEN", "CONFIRMED"));
        when(executionRecordService.find(3L, "round-1:SHORT:OPEN")).thenReturn(execution("round-1:SHORT:OPEN", "CONFIRMED"));
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(tradeMapper.selectList(any(Wrapper.class))).thenReturn(
            List.of(trade(101L, "LONG", "BUY")), List.of(trade(101L, "LONG", "BUY")),
            List.of(trade(102L, "SHORT", "SELL")), List.of(trade(102L, "SHORT", "SELL")));
        when(gateway.queryOrder(credential, "BTCUSDT", 101L, "client-long"))
            .thenReturn(order(101L, "client-long", "BUY", "LONG"));
        when(gateway.queryOrder(credential, "BTCUSDT", 102L, "client-short"))
            .thenReturn(order(102L, "client-short", "SELL", "SHORT"));
        when(orderLedgerService.syncSnapshot(eq(3L), eq("BTCUSDT"), any(ExchangeGateway.OrderSnapshot.class)))
            .thenAnswer(invocation -> ledgerOrder(invocation.getArgument(2)));
        when(orderMapper.mergeExchangeFactIfMonotonic(any())).thenReturn(1);
        var staleLong = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        staleLong.setId(501L);
        staleLong.setVersion(4);
        staleLong.setInstanceId(2L);
        staleLong.setLegKey("LONG");
        staleLong.setStatus("OPEN");
        staleLong.setStrategyCycleKey("round-1");
        staleLong.setPositionCycleKey(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("previous-round", "LONG"));
        staleLong.setDirection("LONG");
        staleLong.setEntryPrice(new BigDecimal("100"));
        when(positionStateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(staleLong);
        when(positionStateService.findByInstanceAndLeg(2L, "SHORT")).thenReturn(null);
        when(positionMapper.selectOne(any(Wrapper.class)))
            .thenReturn(localPosition(201L, "LONG"), localPosition(202L, "SHORT"));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> service.inspect(round, credential));

        assertTrue(failure.getMessage().contains("持仓周期冲突"));
        var recoveredShort = org.mockito.ArgumentCaptor.forClass(
            org.dromara.quant.runtime.domain.QuantStrategyPositionState.class);
        verify(positionStateService).insertNew(recoveredShort.capture());
        assertEquals("SHORT", recoveredShort.getValue().getLegKey());
        verify(positionStateService, never()).replaceClosedForNewCycle(any(), any());
        verify(roundService, times(2)).save(round);
        assertEquals(202L, round.getShortPositionId());
        assertEquals(StrategyHedgeRoundService.STATUS_DEGRADED, round.getStatus());
        assertEquals(StrategyHedgeRoundService.LEG_OPEN, round.getLongLegStatus());
        assertEquals(StrategyHedgeRoundService.LEG_OPEN, round.getShortLegStatus());
    }

    @Test
    void restoresRoundClosedWhenBothLegStatesAndLocalAndExchangePositionsProveFlat() {
        QuantStrategyHedgeRound round = round();
        round.setStatus(StrategyHedgeRoundService.STATUS_CLOSING);
        stubPositions(List.of(position("LONG", "0"), position("SHORT", "0")));
        var closedLong = closedLeg("LONG");
        var closedShort = closedLeg("SHORT");
        closedLong.setStrategyCycleKey("round-1");
        closedLong.setPositionCycleKey(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "LONG"));
        closedLong.setPositionId(201L);
        closedShort.setStrategyCycleKey("round-1");
        closedShort.setPositionCycleKey(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", "SHORT"));
        closedShort.setPositionId(202L);
        when(positionStateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(closedLong);
        when(positionStateService.findByInstanceAndLeg(2L, "SHORT")).thenReturn(closedShort);
        QuantPosition flatLong = localPosition(201L, "LONG");
        flatLong.setQuantity(BigDecimal.ZERO);
        QuantPosition flatShort = localPosition(202L, "SHORT");
        flatShort.setQuantity(BigDecimal.ZERO);
        when(positionMapper.selectById(201L)).thenReturn(flatLong);
        when(positionMapper.selectById(202L)).thenReturn(flatShort);

        var result = service.inspect(round, credential);

        assertEquals(DualHedgeLegStateResolver.CLOSED, result.longLegStatus());
        assertEquals(DualHedgeLegStateResolver.CLOSED, result.shortLegStatus());
        assertEquals(StrategyHedgeRoundService.STATUS_CLOSED, result.roundStatus());
        assertEquals(StrategyHedgeRoundService.LEG_CLOSED, round.getLongLegStatus());
        assertEquals(StrategyHedgeRoundService.LEG_CLOSED, round.getShortLegStatus());
        verifyNoInteractions(gateway);
        verify(positionStateService, never()).markClosed(any());
        verify(roundService).save(round);
    }

    @Test
    void preservesRoundClosedLegWhileCandleFenceRecoveryFlagsRemainSet() {
        QuantStrategyHedgeRound round = round();
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_CLOSED);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_CLOSED);
        stubPositions(List.of(position("LONG", "0"), position("SHORT", "0")));
        var closed = closedLeg("LONG");
        closed.setPositionId(201L);
        closed.setRecoveryRequired(true);
        closed.setUnsafeRecovery(true);
        var closedShort = closedLeg("SHORT");
        closedShort.setPositionId(202L);
        closedShort.setRecoveryRequired(true);
        closedShort.setUnsafeRecovery(true);
        when(positionStateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(closed);
        when(positionStateService.findByInstanceAndLeg(2L, "SHORT")).thenReturn(closedShort);
        QuantPosition flat = localPosition(201L, "LONG");
        flat.setQuantity(BigDecimal.ZERO);
        QuantPosition flatShort = localPosition(202L, "SHORT");
        flatShort.setQuantity(BigDecimal.ZERO);
        when(positionMapper.selectById(201L)).thenReturn(flat);
        when(positionMapper.selectById(202L)).thenReturn(flatShort);

        var result = service.inspect(round, credential);

        assertEquals(DualHedgeLegStateResolver.CLOSED, result.longLegStatus());
        assertEquals(StrategyHedgeRoundService.LEG_CLOSED, round.getLongLegStatus());
        assertTrue(Boolean.TRUE.equals(closed.getRecoveryRequired()));
        assertTrue(Boolean.TRUE.equals(closed.getUnsafeRecovery()));
        verify(gateway, never()).queryOrder(any(), anyString(), any(), anyString());
    }

    @Test
    void flatSnapshotCannotRecoverClosedLegWhenSafetyRecoveryFlagsRemainSet() {
        QuantStrategyHedgeRound round = round();
        stubPositions(List.of());
        var uncertainClosed = closedLeg("LONG");
        uncertainClosed.setPositionId(201L);
        uncertainClosed.setRecoveryRequired(true);
        uncertainClosed.setUnsafeRecovery(true);
        when(positionStateService.findByInstanceAndLeg(2L, "LONG")).thenReturn(uncertainClosed);
        QuantPosition flatLong = localPosition(201L, "LONG");
        flatLong.setQuantity(BigDecimal.ZERO);
        when(positionMapper.selectById(201L)).thenReturn(flatLong);
        when(orderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(gateway.queryOrder(eq(credential), eq("BTCUSDT"), any(), anyString())).thenReturn(null);

        var result = service.inspect(round, credential);

        assertNotEquals(DualHedgeLegStateResolver.CLOSED, result.longLegStatus());
        assertEquals(DualHedgeLegStateResolver.UNKNOWN, result.longLegStatus());
        assertEquals(StrategyHedgeRoundService.STATUS_DEGRADED, result.roundStatus());
        verify(positionStateService, never()).markClosed(any());
    }

    @Test
    void releasesOnlyLegReservationsWhoseRecoveryProvesTheyWereNotDispatched() {
        QuantStrategyHedgeRound round = round();
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_NOT_STARTED);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_NOT_STARTED);
        stubPositions(List.of());

        service.inspect(round, credential);

        verify(tradeExecutionService).releaseUnsubmittedOpenReservation(3L, "round-1:LONG:OPEN");
        verify(tradeExecutionService).releaseUnsubmittedOpenReservation(3L, "round-1:SHORT:OPEN");
    }

    @Test
    void recoveryKeepsUnknownLegReservationAndReleasesOnlyNotDispatchedLeg() {
        QuantStrategyHedgeRound round = round();
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_DISPATCHING);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_NOT_STARTED);
        var unknown = new org.dromara.quant.execution.domain.QuantExecutionRecord();
        unknown.setOperationType("OPEN");
        unknown.setSymbol("BTCUSDT");
        unknown.setStrategyId(1L);
        unknown.setStrategyInstanceId(2L);
        unknown.setClientOrderId("client-long");
        unknown.setExecutionStatus("UNKNOWN");
        when(executionRecordService.find(3L, "round-1:LONG:OPEN")).thenReturn(unknown);
        stubPositions(List.of());

        service.inspect(round, credential);

        verify(tradeExecutionService, never())
            .releaseUnsubmittedOpenReservation(3L, "round-1:LONG:OPEN");
        verify(tradeExecutionService)
            .releaseUnsubmittedOpenReservation(3L, "round-1:SHORT:OPEN");
    }

    @Test
    void refusesSignalReadyRoundWithoutQueryingExchange() {
        QuantStrategyHedgeRound round = round();
        round.setStatus(StrategyHedgeRoundService.STATUS_SIGNAL_READY);

        assertThrows(IllegalStateException.class, () -> service.inspect(round, credential));

        verifyNoInteractions(gateway, executionRecordService, roundService);
    }

    private static org.dromara.quant.runtime.domain.QuantStrategyPositionState closedLeg(String leg) {
        var state = new org.dromara.quant.runtime.domain.QuantStrategyPositionState();
        state.setId("LONG".equals(leg) ? 501L : 502L);
        state.setVersion(4);
        state.setInstanceId(2L);
        state.setLegKey(leg);
        state.setDirection(leg);
        state.setStatus("CLOSED");
        state.setPositionQty(BigDecimal.ZERO);
        state.setStrategyCycleKey("round-1");
        state.setPositionCycleKey(org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey.of("round-1", leg));
        state.setRecoveryRequired(false);
        state.setUnsafeRecovery(false);
        return state;
    }

    private void stubPositions(List<ExchangeGateway.PositionSnapshot> snapshots) {
        QuantCredential localCredential = new QuantCredential();
        localCredential.setId(3L);
        localCredential.setRunMode("TESTNET");
        when(credentialMapper.selectById(3L)).thenReturn(localCredential);
        when(tradingReconciliationService.refreshSymbolPosition(eq(localCredential), eq("BTCUSDT"), eq(credential)))
            .thenReturn(snapshots);
    }

    private static QuantStrategyHedgeRound round() {
        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setId(11L);
        round.setVersion(0);
        round.setHedgeRoundKey("round-1");
        round.setStrategyId(1L);
        round.setInstanceId(2L);
        round.setCredentialId(3L);
        round.setSymbol("BTCUSDT");
        round.setEntryEquitySnapshot(new BigDecimal("1000"));
        round.setTargetMarginPerLeg(new BigDecimal("100"));
        round.setLeverage(10);
        round.setSignalEventTime(java.time.LocalDateTime.now());
        round.setStatus(StrategyHedgeRoundService.STATUS_OPENING);
        round.setLongLegStatus(StrategyHedgeRoundService.LEG_DISPATCHING);
        round.setShortLegStatus(StrategyHedgeRoundService.LEG_DISPATCHING);
        round.setLongIdempotencyKey("round-1:LONG:OPEN");
        round.setShortIdempotencyKey("round-1:SHORT:OPEN");
        round.setLongClientOrderId("client-long");
        round.setShortClientOrderId("client-short");
        round.setLongOrderId(101L);
        round.setShortOrderId(102L);
        return round;
    }

    private static QuantExecutionRecord execution(String key, String status) {
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setCredentialId(3L);
        record.setStrategyId(1L);
        record.setStrategyInstanceId(2L);
        record.setOperationType("OPEN");
        record.setSymbol("BTCUSDT");
        record.setIdempotencyKey(key);
        record.setClientOrderId(key.endsWith(":LONG:OPEN") ? "client-long" : "client-short");
        record.setExchangeOrderId(key.endsWith(":LONG:OPEN") ? 101L : 102L);
        record.setExecutionStatus(status);
        return record;
    }

    private static org.dromara.quant.order.domain.QuantOrder ledgerOrder(ExchangeGateway.OrderSnapshot snapshot) {
        var order = new org.dromara.quant.order.domain.QuantOrder();
        order.setId(snapshot.orderId());
        order.setCredentialId(3L);
        order.setSymbol(snapshot.symbol());
        order.setExchangeOrderId(snapshot.orderId());
        order.setClientOrderId(snapshot.clientOrderId());
        order.setPositionSide(snapshot.positionSide());
        return order;
    }

    private static org.dromara.quant.account.domain.QuantTrade trade(Long orderId, String positionSide, String side) {
        var trade = new org.dromara.quant.account.domain.QuantTrade();
        trade.setCredentialId(3L);
        trade.setSymbol("BTCUSDT");
        trade.setExchangeOrderId(orderId);
        trade.setExchangeTradeId(orderId + 1000L);
        trade.setPositionSide(positionSide);
        trade.setSide(side);
        trade.setQuantity(new BigDecimal("2"));
        trade.setPrice(new BigDecimal("100"));
        trade.setCommission(BigDecimal.ZERO);
        trade.setCommissionAsset("USDT");
        trade.setRealizedPnl(BigDecimal.ZERO);
        trade.setTradeTime(java.time.LocalDateTime.now());
        return trade;
    }

    private static ExchangeGateway.OrderSnapshot order(Long id, String clientId, String side, String positionSide) {
        return new ExchangeGateway.OrderSnapshot("BTCUSDT", id, clientId, side, "MARKET", "FILLED",
            BigDecimal.ZERO, new BigDecimal("2"), new BigDecimal("2"), Instant.now(),
            new BigDecimal("100"), positionSide, false, Instant.now(), false);
    }

    private static QuantPosition localPosition(Long id, String side) {
        QuantPosition position = new QuantPosition();
        position.setId(id);
        position.setCredentialId(3L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide(side);
        position.setQuantity(new BigDecimal("2"));
        position.setEntryPrice(new BigDecimal("100"));
        return position;
    }

    private static ExchangeGateway.PositionSnapshot positionWithEntryPrice(String side, String entryPrice) {
        return new ExchangeGateway.PositionSnapshot("BTCUSDT", side, BigDecimal.ONE,
            new BigDecimal(entryPrice), new BigDecimal(entryPrice), BigDecimal.ZERO, null, BigDecimal.ZERO,
            10, null, null, Instant.now());
    }

    private static ExchangeGateway.PositionSnapshot position(String side, String quantity) {
        return new ExchangeGateway.PositionSnapshot("BTCUSDT", side, new BigDecimal(quantity),
            new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, null, BigDecimal.ZERO,
            10, null, null, Instant.now());
    }
}
