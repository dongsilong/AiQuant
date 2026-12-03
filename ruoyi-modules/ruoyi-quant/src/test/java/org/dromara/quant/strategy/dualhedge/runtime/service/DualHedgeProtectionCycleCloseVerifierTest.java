package org.dromara.quant.strategy.dualhedge.runtime.service;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.protection.ProtectionOrderJournalService;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.dromara.quant.reconcile.ExchangeOrderTradeLedgerVerifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DualHedgeProtectionCycleCloseVerifierTest {
    private final ExchangeGateway gateway = mock(ExchangeGateway.class);
    private final QuantProtectionOrderMapper protectionMapper = mock(QuantProtectionOrderMapper.class);
    private final QuantOrderMapper orderMapper = mock(QuantOrderMapper.class);
    private final QuantExecutionRecordMapper executionRecordMapper = mock(QuantExecutionRecordMapper.class);
    private final ExchangeOrderTradeLedgerVerifier ledgerVerifier = mock(ExchangeOrderTradeLedgerVerifier.class);
    private final ProtectionOrderJournalService journal = mock(ProtectionOrderJournalService.class);
    private final org.dromara.quant.strategy.mapper.QuantStrategyMapper strategyMapper =
        mock(org.dromara.quant.strategy.mapper.QuantStrategyMapper.class);
    private final DualHedgeProtectionCycleCloseVerifier service = new DualHedgeProtectionCycleCloseVerifier(
        gateway, protectionMapper, strategyMapper, orderMapper, executionRecordMapper);

    @BeforeEach
    void initialize() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "test"), QuantProtectionOrder.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "test"), QuantOrder.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "test"), QuantExecutionRecord.class);
        when(executionRecordMapper.selectList(any())).thenReturn(List.of());
        ReflectionTestUtils.setField(service, "tradeLedgerVerifier", ledgerVerifier);
        ReflectionTestUtils.setField(service, "protectionJournal", journal);
        var strategy = new org.dromara.quant.strategy.domain.QuantStrategy();
        strategy.setId(11L);
        strategy.setPluginCode("dual_hedge_slope");
        when(strategyMapper.selectById(11L)).thenReturn(strategy);
    }

    @Test
    void supportsOnlyDualHedgePlugin() {
        var dual = new org.dromara.quant.strategy.domain.QuantStrategy();
        dual.setPluginCode("dual_hedge_slope");
        var kline = new org.dromara.quant.strategy.domain.QuantStrategy();
        kline.setPluginCode("kline_slope_rate");

        assertTrue(service.supports(dual));
        assertFalse(service.supports(kline));
    }

    @Test
    void verifiesDualProtectionChildExecutionThroughTradeLedger() {
        var strategy = new org.dromara.quant.strategy.domain.QuantStrategy();
        strategy.setId(11L);
        strategy.setPluginCode("dual_hedge_slope");
        ExchangeGateway.OrderSnapshot child = exchangeOrder();

        service.verifyProtectionChildExecution(7L, credential(), strategy, protection(), child);

        verify(ledgerVerifier).verify(7L, credential(), child, "SELL", "LONG", decimal("1"));
    }

    @Test
    void acceptsOnlyCompleteCycleChildOrderAndTradeLedgerEvidence() {
        QuantProtectionOrder protection = protection();
        QuantOrder child = child();
        ExchangeGateway.OrderSnapshot exchangeOrder = exchangeOrder();
        when(protectionMapper.selectList(any())).thenReturn(List.of(protection));
        when(orderMapper.selectList(any())).thenReturn(List.of(child));
        when(gateway.queryOrder(any(), any(), any(), any())).thenReturn(exchangeOrder);

        assertTrue(service.verifyProtectionCycleClose(7L, credential(), 11L, 12L, 13L,
            "round-long", "BTCUSDT", "LONG", decimal("1")));

        verify(ledgerVerifier).verify(7L, credential(), exchangeOrder, "SELL", "LONG", decimal("1"));
    }

    @Test
    void rejectsMissingProtectionChildOrder() {
        when(protectionMapper.selectList(any())).thenReturn(List.of(protection()));
        when(orderMapper.selectList(any())).thenReturn(List.of());

        assertFalse(service.verifyProtectionCycleClose(7L, credential(), 11L, 12L, 13L,
            "round-long", "BTCUSDT", "LONG", decimal("1")));
    }

    @Test
    void rejectsCycleQuantityThatDoesNotCoverRemainingPosition() {
        when(protectionMapper.selectList(any())).thenReturn(List.of(protection()));
        when(orderMapper.selectList(any())).thenReturn(List.of(child()));
        when(gateway.queryOrder(any(), any(), any(), any())).thenReturn(exchangeOrder());

        assertFalse(service.verifyProtectionCycleClose(7L, credential(), 11L, 12L, 13L,
            "round-long", "BTCUSDT", "LONG", decimal("1.1")));
    }

    @Test
    void acceptsMixedActiveCloseAndProtectionFillsWhenCycleTotalMatches() {
        QuantProtectionOrder protection = protection();
        protection.setExecutedQuantity(decimal("0.5"));
        QuantOrder protectionChild = child();
        protectionChild.setOriginalQuantity(decimal("0.5"));
        protectionChild.setExecutedQuantity(decimal("0.5"));

        QuantExecutionRecord execution = new QuantExecutionRecord();
        execution.setCredentialId(7L);
        execution.setStrategyId(11L);
        execution.setStrategyInstanceId(12L);
        execution.setOperationType("CLOSE");
        execution.setSymbol("BTCUSDT");
        execution.setIdempotencyKey("DUAL_HEDGE:round-long:EXIT:HARD_STOP:1764763200000");
        execution.setClientOrderId("close-202");
        execution.setExchangeOrderId(202L);
        execution.setExecutionStatus("RECOVERED");

        QuantOrder activeClose = child();
        activeClose.setExchangeOrderId(202L);
        activeClose.setClientOrderId("close-202");
        activeClose.setIdempotencyKey(execution.getIdempotencyKey());
        activeClose.setStrategyId(11L);
        activeClose.setStrategyInstanceId(12L);
        activeClose.setOriginalQuantity(decimal("0.5"));
        activeClose.setExecutedQuantity(decimal("0.5"));

        ExchangeGateway.OrderSnapshot protectionFill = exchangeOrder("child-201", 201L, decimal("0.5"));
        ExchangeGateway.OrderSnapshot activeFill = exchangeOrder("close-202", 202L, decimal("0.5"));
        when(protectionMapper.selectList(any())).thenReturn(List.of(protection));
        when(executionRecordMapper.selectList(any())).thenReturn(List.of(execution));
        when(orderMapper.selectList(any())).thenReturn(List.of(protectionChild), List.of(activeClose));
        when(gateway.queryOrder(any(), any(), any(), any())).thenReturn(protectionFill, activeFill);

        assertTrue(service.verifyProtectionCycleClose(7L, credential(), 11L, 12L, 13L,
            "round-long", "BTCUSDT", "LONG", decimal("1")));

        verify(ledgerVerifier).verify(7L, credential(), protectionFill, "SELL", "LONG", decimal("0.5"));
        verify(ledgerVerifier).verify(7L, credential(), activeFill, "SELL", "LONG", decimal("0.5"));
    }

    @Test
    void rejectsManualExternalCloseWithoutCycleBoundExecutionEvidence() {
        QuantProtectionOrder canceledProtection = protection();
        canceledProtection.setStatus("CANCELED");
        canceledProtection.setExecutedQuantity(BigDecimal.ZERO);
        when(protectionMapper.selectList(any())).thenReturn(List.of(canceledProtection));
        when(executionRecordMapper.selectList(any())).thenReturn(List.of());

        assertFalse(service.verifyProtectionCycleClose(7L, credential(), 11L, 12L, 13L,
            "round-long", "BTCUSDT", "LONG", decimal("1")));
    }

    @Test
    void rejectsUnknownActiveCloseExecutionInsteadOfCountingItsFill() {
        QuantProtectionOrder canceledProtection = protection();
        canceledProtection.setStatus("CANCELED");
        canceledProtection.setExecutedQuantity(BigDecimal.ZERO);
        QuantExecutionRecord execution = new QuantExecutionRecord();
        execution.setCredentialId(7L);
        execution.setStrategyId(11L);
        execution.setStrategyInstanceId(12L);
        execution.setOperationType("CLOSE");
        execution.setSymbol("BTCUSDT");
        execution.setIdempotencyKey("DUAL_HEDGE:round-long:EXIT:HARD_STOP:1764763200000");
        execution.setExchangeOrderId(201L);
        execution.setExecutionStatus("UNKNOWN");
        when(protectionMapper.selectList(any())).thenReturn(List.of(canceledProtection));
        when(executionRecordMapper.selectList(any())).thenReturn(List.of(execution));

        assertFalse(service.verifyProtectionCycleClose(7L, credential(), 11L, 12L, 13L,
            "round-long", "BTCUSDT", "LONG", decimal("1")));
    }

    @Test
    void acceptsVerifiedActiveUnfilledProtectionAlongsideTriggeredProtectionFill() {
        QuantProtectionOrder triggered = protection();
        QuantProtectionOrder active = protection();
        active.setId(102L);
        active.setClientOrderId("algo-102");
        active.setStatus("WORKING");
        active.setExecutedQuantity(BigDecimal.ZERO);
        active.setOrderType("STOP_MARKET");
        active.setQuantity(decimal("1"));
        active.setStopPrice(decimal("90"));

        ExchangeGateway.ProtectionOrderSnapshot activeSnapshot = new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 102L, "algo-102", "NEW", "SELL", "LONG", "STOP_MARKET",
            decimal("1"), decimal("90"), Instant.parse("2026-12-03T12:00:02Z"), BigDecimal.ZERO,
            false, false, null, null, Instant.parse("2026-12-03T12:00:00Z"), null);
        when(protectionMapper.selectList(any())).thenReturn(List.of(triggered, active));
        when(orderMapper.selectList(any())).thenReturn(List.of(child()));
        when(gateway.queryOrder(any(), any(), any(), any())).thenReturn(exchangeOrder());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(activeSnapshot);

        assertTrue(service.verifyProtectionCycleClose(7L, credential(), 11L, 12L, 13L,
            "round-long", "BTCUSDT", "LONG", decimal("1")));
    }

    @Test
    void rejectsActiveProtectionWhenExactExchangeQueryFails() {
        QuantProtectionOrder triggered = protection();
        QuantProtectionOrder active = protection();
        active.setId(102L);
        active.setExchangeOrderId(102L);
        active.setClientOrderId("algo-102");
        active.setStatus("WORKING");
        active.setExecutedQuantity(BigDecimal.ZERO);
        active.setOrderType("STOP_MARKET");
        active.setQuantity(decimal("1"));
        active.setStopPrice(decimal("90"));
        when(protectionMapper.selectList(any())).thenReturn(List.of(triggered, active));
        when(orderMapper.selectList(any())).thenReturn(List.of(child()));
        when(gateway.queryOrder(any(), any(), any(), any())).thenReturn(exchangeOrder());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any()))
            .thenThrow(new IllegalStateException("query unavailable"));

        assertFalse(service.verifyProtectionCycleClose(7L, credential(), 11L, 12L, 13L,
            "round-long", "BTCUSDT", "LONG", decimal("1")));
    }

    @Test
    void rejectsActiveProtectionWithUnaccountedExchangeExecutionQuantity() {
        QuantProtectionOrder triggered = protection();
        QuantProtectionOrder active = protection();
        active.setId(102L);
        active.setExchangeOrderId(102L);
        active.setClientOrderId("algo-102");
        active.setStatus("WORKING");
        active.setExecutedQuantity(BigDecimal.ZERO);
        active.setOrderType("STOP_MARKET");
        active.setQuantity(decimal("1"));
        active.setStopPrice(decimal("90"));
        ExchangeGateway.ProtectionOrderSnapshot activeSnapshot = new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 102L, "algo-102", "NEW", "SELL", "LONG", "STOP_MARKET",
            decimal("1"), decimal("90"), Instant.parse("2026-12-03T12:00:02Z"), decimal("0.1"),
            false, false, null, null, Instant.parse("2026-12-03T12:00:00Z"), null);
        when(protectionMapper.selectList(any())).thenReturn(List.of(triggered, active));
        when(orderMapper.selectList(any())).thenReturn(List.of(child()));
        when(gateway.queryOrder(any(), any(), any(), any())).thenReturn(exchangeOrder());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(activeSnapshot);

        assertFalse(service.verifyProtectionCycleClose(7L, credential(), 11L, 12L, 13L,
            "round-long", "BTCUSDT", "LONG", decimal("1")));
    }

    @Test
    void rejectsProtectionEvidenceFromAnotherPositionCycle() {
        QuantProtectionOrder currentCycle = protection();
        currentCycle.setStatus("CANCELED");
        currentCycle.setExecutedQuantity(BigDecimal.ZERO);
        QuantProtectionOrder previousCycle = protection();
        previousCycle.setId(99L);
        previousCycle.setPositionCycleKey("round-old");
        when(protectionMapper.selectList(any())).thenReturn(List.of(currentCycle, previousCycle));
        when(executionRecordMapper.selectList(any())).thenReturn(List.of());

        assertFalse(service.verifyProtectionCycleClose(7L, credential(), 11L, 12L, 13L,
            "round-long", "BTCUSDT", "LONG", decimal("1")));
    }

    @Test
    void rejectsActiveCloseExecutionFromAnotherPositionCycle() {
        QuantProtectionOrder canceledProtection = protection();
        canceledProtection.setStatus("CANCELED");
        canceledProtection.setExecutedQuantity(BigDecimal.ZERO);
        QuantExecutionRecord previousCycleExecution = new QuantExecutionRecord();
        previousCycleExecution.setCredentialId(7L);
        previousCycleExecution.setStrategyId(11L);
        previousCycleExecution.setStrategyInstanceId(12L);
        previousCycleExecution.setOperationType("CLOSE");
        previousCycleExecution.setSymbol("BTCUSDT");
        previousCycleExecution.setIdempotencyKey("DUAL_HEDGE:round-old:EXIT:HARD_STOP:1764763200000");
        previousCycleExecution.setClientOrderId("close-old");
        previousCycleExecution.setExchangeOrderId(202L);
        previousCycleExecution.setExecutionStatus("RECOVERED");
        when(protectionMapper.selectList(any())).thenReturn(List.of(canceledProtection));
        when(executionRecordMapper.selectList(any())).thenReturn(List.of(previousCycleExecution));

        assertFalse(service.verifyProtectionCycleClose(7L, credential(), 11L, 12L, 13L,
            "round-long", "BTCUSDT", "LONG", decimal("1")));
    }

    @Test
    void acceptsCycleCloseProvenByStrategyExecutionRecordAndOrderLedger() {
        QuantProtectionOrder canceledProtection = protection();
        canceledProtection.setStatus("CANCELED");
        canceledProtection.setExecutedQuantity(BigDecimal.ZERO);
        QuantExecutionRecord execution = new QuantExecutionRecord();
        execution.setCredentialId(7L);
        execution.setStrategyId(11L);
        execution.setStrategyInstanceId(12L);
        execution.setOperationType("CLOSE");
        execution.setSymbol("BTCUSDT");
        execution.setIdempotencyKey("DUAL_HEDGE:round-long:EXIT:HARD_STOP:1764763200000");
        execution.setClientOrderId("child-201");
        execution.setExchangeOrderId(201L);
        execution.setExecutionStatus("RECOVERED");
        QuantOrder closeOrder = child();
        closeOrder.setIdempotencyKey(execution.getIdempotencyKey());
        closeOrder.setStrategyId(11L);
        closeOrder.setStrategyInstanceId(12L);
        when(protectionMapper.selectList(any())).thenReturn(List.of(canceledProtection));
        when(executionRecordMapper.selectList(any())).thenReturn(List.of(execution));
        when(orderMapper.selectList(any())).thenReturn(List.of(closeOrder));
        when(gateway.queryOrder(any(), any(), any(), any())).thenReturn(exchangeOrder());

        assertTrue(service.verifyProtectionCycleClose(7L, credential(), 11L, 12L, 13L,
            "round-long", "BTCUSDT", "LONG", decimal("1")));

        verify(ledgerVerifier).verify(7L, credential(), exchangeOrder(), "SELL", "LONG", decimal("1"));
    }

    private static QuantProtectionOrder protection() {
        QuantProtectionOrder value = new QuantProtectionOrder();
        value.setId(101L);
        value.setCredentialId(7L);
        value.setStrategyId(11L);
        value.setStrategyInstanceId(12L);
        value.setPositionId(13L);
        value.setPositionCycleKey("round-long");
        value.setSymbol("BTCUSDT");
        value.setPositionSide("LONG");
        value.setClientOrderId("algo-101");
        value.setStatus("FINISHED");
        value.setExecutedQuantity(decimal("1"));
        return value;
    }

    private static QuantOrder child() {
        QuantOrder value = new QuantOrder();
        value.setCredentialId(7L);
        value.setStrategyId(11L);
        value.setStrategyInstanceId(12L);
        value.setSymbol("BTCUSDT");
        value.setExchangeOrderId(201L);
        value.setClientOrderId("child-201");
        value.setIdempotencyKey("PROTECTION_CHILD:101:201");
        value.setSide("SELL");
        value.setPositionSide("LONG");
        value.setOrderType("MARKET");
        value.setReduceOnly(false);
        value.setClosePosition(false);
        value.setStatus("FILLED");
        value.setOriginalQuantity(decimal("1"));
        value.setExecutedQuantity(decimal("1"));
        value.setExchangeCreatedAt(LocalDateTime.ofInstant(
            Instant.parse("2026-12-03T12:00:01Z"), ZoneOffset.UTC));
        return value;
    }

    private static ExchangeGateway.OrderSnapshot exchangeOrder() {
        return exchangeOrder("child-201", 201L, decimal("1"));
    }

    private static ExchangeGateway.OrderSnapshot exchangeOrder(String clientOrderId, Long orderId, BigDecimal quantity) {
        Instant created = Instant.parse("2026-12-03T12:00:01Z");
        Instant updated = Instant.parse("2026-12-03T12:00:02Z");
        return new ExchangeGateway.OrderSnapshot("BTCUSDT", orderId, clientOrderId, "SELL", "MARKET",
            "FILLED", decimal("100"), quantity, quantity, updated, decimal("100"),
            "LONG", false, created, false);
    }

    private static ExchangeGateway.Credential credential() {
        return new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET");
    }

    private static BigDecimal decimal(String value) {
        return new BigDecimal(value);
    }
}
