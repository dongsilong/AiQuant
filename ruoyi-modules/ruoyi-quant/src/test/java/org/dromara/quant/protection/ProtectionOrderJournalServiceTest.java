package org.dromara.quant.protection;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.StrategyOrderIntentService;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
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
class ProtectionOrderJournalServiceTest {
    private final QuantProtectionOrderMapper protections = mock(QuantProtectionOrderMapper.class);
    private final QuantOrderMapper orders = mock(QuantOrderMapper.class);
    private final StrategyOrderIntentService intents = mock(StrategyOrderIntentService.class);
    private final ProtectionOrderJournalService journal = new ProtectionOrderJournalService(protections, orders, intents);
    private final ExchangeGateway.Credential credential = new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE");

    private QuantProtectionOrder local() {
        var local = new QuantProtectionOrder();
        local.setId(71L);
        local.setCredentialId(1L);
        local.setPositionId(51L);
        local.setPositionCycleKey("cycle-a");
        local.setSymbol("BTCUSDT");
        local.setPositionSide("LONG");
        local.setExchangeOrderId(81L);
        local.setClientOrderId("QFTP_test");
        local.setQuantity(BigDecimal.ONE);
        local.setStopPrice(BigDecimal.TEN);
        local.setOrderType("TAKE_PROFIT_MARKET");
        local.setStrategyId(2L);
        local.setStrategyInstanceId(3L);
        return local;
    }

    private ExchangeGateway.ProtectionOrderSnapshot actual(String positionSide) {
        boolean oneWay = "BOTH".equalsIgnoreCase(positionSide);
        return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 81L, "QFTP_test", "FINISHED", "SELL", positionSide,
            "TAKE_PROFIT_MARKET", BigDecimal.ONE, BigDecimal.TEN, Instant.now(), BigDecimal.ONE, oneWay, false, 91L, BigDecimal.TEN);
    }

    private ExchangeGateway.OrderSnapshot child(Long id) {
        return child(id, "BOTH", true);
    }

    private ExchangeGateway.OrderSnapshot child(Long id, String positionSide, Boolean reduceOnly) {
        return new ExchangeGateway.OrderSnapshot("BTCUSDT", id, "child-client", "SELL", "MARKET", "FILLED", BigDecimal.ZERO,
            BigDecimal.ONE, BigDecimal.ONE, Instant.now(), BigDecimal.TEN, positionSide, reduceOnly, Instant.now(), false);
    }

    @Test
    void confirmedFillRequiresExactCycleQuantityAndRealAveragePrice() {
        var protection = local();
        protection.setWorkingType("MARK_PRICE");
        protection.setTriggerMarkPrice(new BigDecimal("102.5"));
        protection.setTriggerMarkPriceAtEpochMillis(Instant.parse("2026-12-06T00:59:59.948Z").toEpochMilli());
        protection.setStatus("FINISHED");
        protection.setExecutedQuantity(BigDecimal.ONE);
        protection.setTriggerTimeEpochMillis(Instant.parse("2026-12-06T01:00:00Z").toEpochMilli());
        var child = new QuantOrder();
        child.setCredentialId(1L);
        child.setSymbol("BTCUSDT");
        child.setExchangeOrderId(91L);
        child.setClientOrderId("child-client");
        child.setIdempotencyKey("PROTECTION_CHILD:71:91");
        child.setStatus("FILLED");
        child.setSide("SELL");
        child.setPositionSide("BOTH");
        child.setReduceOnly(true);
        child.setClosePosition(false);
        child.setOriginalQuantity(BigDecimal.ONE);
        child.setExecutedQuantity(BigDecimal.ONE);
        child.setAveragePrice(new BigDecimal("101.25"));
        child.setUpdatedAt(java.time.LocalDateTime.of(2026, 12, 6, 1, 0));
        child.setExchangeCreatedAt(java.time.LocalDateTime.of(2026, 12, 6, 1, 0));

        when(protections.selectList(any())).thenReturn(List.of(protection));
        when(orders.selectList(any())).thenReturn(List.of(child));

        var fill = journal.confirmedFillSince(1L, 51L, "cycle-a", "BTCUSDT", "LONG",
            java.time.LocalDateTime.of(2026, 12, 6, 0, 59), BigDecimal.ONE);

        assertNotNull(fill);
        assertEquals(BigDecimal.ONE, fill.quantity());
        assertEquals(new BigDecimal("101.2500000000000000"), fill.averagePrice());
        assertEquals(Instant.parse("2026-12-06T01:00:00Z"), fill.eventTime());
        assertEquals(java.util.Map.of(91L, new BigDecimal("102.5")), fill.triggerMarkPricesByOrder());
        protection.setTriggerMarkPriceAtEpochMillis(Instant.parse("2026-12-06T00:59:54Z").toEpochMilli());
        assertTrue(journal.confirmedFillSince(1L, 51L, "cycle-a", "BTCUSDT", "LONG",
            java.time.LocalDateTime.of(2026, 12, 6, 0, 59), BigDecimal.ONE).triggerMarkPricesByOrder().isEmpty());
        protection.setTriggerMarkPriceAtEpochMillis(Instant.parse("2026-12-06T01:00:00.001Z").toEpochMilli());
        assertTrue(journal.confirmedFillSince(1L, 51L, "cycle-a", "BTCUSDT", "LONG",
            java.time.LocalDateTime.of(2026, 12, 6, 0, 59), BigDecimal.ONE).triggerMarkPricesByOrder().isEmpty());
    }

    @Test
    void confirmedFillAcceptsHedgeModeChildWithBinanceResponseFlags() {
        var protection = local();
        protection.setStatus("FINISHED");
        protection.setExecutedQuantity(BigDecimal.ONE);
        protection.setTriggerTimeEpochMillis(Instant.parse("2026-12-06T01:00:00Z").toEpochMilli());
        var child = new QuantOrder();
        child.setCredentialId(1L);
        child.setSymbol("BTCUSDT");
        child.setExchangeOrderId(91L);
        child.setClientOrderId("child-client");
        child.setIdempotencyKey("PROTECTION_CHILD:71:91");
        child.setStatus("FILLED");
        child.setSide("SELL");
        child.setPositionSide("LONG");
        child.setReduceOnly(true);
        child.setClosePosition(null);
        child.setOriginalQuantity(BigDecimal.ONE);
        child.setExecutedQuantity(BigDecimal.ONE);
        child.setAveragePrice(new BigDecimal("101.25"));
        child.setExchangeCreatedAt(java.time.LocalDateTime.of(2026, 12, 6, 1, 1));

        when(protections.selectList(any())).thenReturn(List.of(protection));
        when(orders.selectList(any())).thenReturn(List.of(child));

        var fill = journal.confirmedFillSince(1L, 51L, "cycle-a", "BTCUSDT", "LONG",
            java.time.LocalDateTime.of(2026, 12, 6, 0, 59), BigDecimal.ONE);

        assertNotNull(fill);
        assertEquals(BigDecimal.ONE, fill.quantity());
        assertEquals(List.of(91L), fill.orderIds());
    }

    @Test
    void confirmedFillIncludesTerminalPartialChildExecutionButNotAnActivePartialChild() {
        var protection = local();
        protection.setProtectionType("FIRST_TP");
        protection.setOrderType("TAKE_PROFIT_MARKET");
        protection.setStatus("FINISHED");
        protection.setExecutedQuantity(new BigDecimal("0.4"));
        protection.setTriggerTimeEpochMillis(Instant.parse("2026-12-06T01:00:00Z").toEpochMilli());
        var child = new QuantOrder();
        child.setCredentialId(1L);
        child.setSymbol("BTCUSDT");
        child.setExchangeOrderId(91L);
        child.setClientOrderId("child-client");
        child.setIdempotencyKey("PROTECTION_CHILD:71:91");
        child.setStatus("EXPIRED");
        child.setSide("SELL");
        child.setPositionSide("LONG");
        child.setReduceOnly(false);
        child.setClosePosition(false);
        child.setOriginalQuantity(BigDecimal.ONE);
        child.setExecutedQuantity(new BigDecimal("0.4"));
        child.setAveragePrice(new BigDecimal("101.25"));
        child.setExchangeCreatedAt(java.time.LocalDateTime.of(2026, 12, 6, 1, 1));

        when(protections.selectList(any())).thenReturn(List.of(protection));
        when(orders.selectList(any())).thenReturn(List.of(child));

        var fill = journal.confirmedFillSince(1L, 51L, "cycle-a", "BTCUSDT", "LONG",
            java.time.LocalDateTime.of(2026, 12, 6, 0, 59), new BigDecimal("0.4"));

        assertNotNull(fill);
        assertEquals(0, fill.quantity().compareTo(new BigDecimal("0.4")));
        assertEquals(0, fill.firstTakeProfitQuantity().compareTo(new BigDecimal("0.4")));
        assertEquals(new BigDecimal("101.2500000000000000"), fill.averagePrice());
        assertEquals(List.of(91L), fill.orderIds());

        child.setStatus("PARTIALLY_FILLED");
        assertNull(journal.confirmedFillSince(1L, 51L, "cycle-a", "BTCUSDT", "LONG",
            java.time.LocalDateTime.of(2026, 12, 6, 0, 59), new BigDecimal("0.4")));
    }

    @Test
    void localCloseProofRequiresExactOwnerAndStrictAlgoLifetime() {
        var parent = new QuantProtectionOrder();
        parent.setCredentialId(1L);
        parent.setPositionId(20L);
        parent.setPositionCycleKey("cycle-long");
        parent.setPositionSide("LONG");
        parent.setSymbol("BTCUSDT");
        var created = java.time.Instant.parse("2026-12-20T14:16:42.384Z");
        var trigger = created.plusSeconds(10);

        assertEquals(BigDecimal.ZERO, journal.confirmedLocalCloseBeforeTrigger(parent, created, trigger, null));
        parent.setStrategyId(3L);
        parent.setStrategyInstanceId(4L);
        assertEquals(BigDecimal.ZERO, journal.confirmedLocalCloseBeforeTrigger(parent, created, created, null));
        verifyNoInteractions(protections);

        var from = java.time.LocalDateTime.ofInstant(created, java.time.ZoneOffset.UTC);
        var to = java.time.LocalDateTime.ofInstant(trigger, java.time.ZoneOffset.UTC);
        var filled = new BigDecimal("19235");
        when(orders.findVerifiedLocalClosesBetween(parent, "SELL", from, to)).thenReturn(List.of(java.util.Map.of(
            "original_qty", filled, "target_qty", filled, "executed_qty", filled, "allocated_qty", filled)));

        assertEquals(new BigDecimal("19235"), journal.confirmedLocalCloseBeforeTrigger(parent, created, trigger, null));
        verify(orders).findVerifiedLocalClosesBetween(parent, "SELL", from, to);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void algoPriorReductionUsesExactEnvironmentNormalization(boolean matchingStep) {
        var parent = new QuantProtectionOrder();
        parent.setCredentialId(1L);
        parent.setPositionId(20L);
        parent.setStrategyId(3L);
        parent.setStrategyInstanceId(4L);
        parent.setPositionCycleKey("cycle-long");
        parent.setPositionSide("LONG");
        parent.setSymbol("ONDOUSDT");
        var created = java.time.Instant.parse("2026-12-20T14:16:42.384Z");
        var trigger = created.plusSeconds(10);
        var filled = new BigDecimal("19235");
        when(orders.findVerifiedLocalClosesBetween(eq(parent), eq("SELL"), any(), any()))
            .thenReturn(List.of(java.util.Map.of("original_qty", filled, "target_qty", new BigDecimal("19235.5"),
                "executed_qty", filled, "allocated_qty", filled, "order_type", "MARKET", "order_status", "FILLED")));
        var lot = new BigDecimal("0.1");
        var market = matchingStep ? BigDecimal.ONE : lot;
        var rule = new ExchangeGateway.SymbolRule("ONDOUSDT", "USDT", 4, 1,
            new BigDecimal("0.0001"), lot, market, new BigDecimal("100000"), new BigDecimal("100000"),
            new BigDecimal("5"), "TRADING", BigDecimal.ZERO, BigDecimal.ZERO, lot, market);

        assertEquals(matchingStep ? filled : BigDecimal.ZERO,
            journal.confirmedLocalCloseBeforeTrigger(parent, created, trigger, () -> rule));
    }

    @Test
    void priorProtectionExecutedAfterIncludesExactTerminalPartialChildFill() {
        var current = local();
        current.setId(72L);
        current.setClientOrderId("current-algo");
        var previous = local();
        previous.setStatus("FINISHED");
        previous.setExecutedQuantity(new BigDecimal("0.4"));
        previous.setClientOrderId("previous-algo-client");

        var child = new QuantOrder();
        child.setExchangeOrderId(91L);
        child.setClientOrderId("exchange-generated-child-id");
        child.setIdempotencyKey("PROTECTION_CHILD:71:91");
        child.setStatus("CANCELED");
        child.setPositionSide("LONG");
        child.setReduceOnly(true);
        child.setClosePosition(null);
        child.setOriginalQuantity(BigDecimal.ONE);
        child.setExecutedQuantity(new BigDecimal("0.4"));
        child.setAveragePrice(new BigDecimal("101.25"));
        child.setSide("SELL");
        child.setExchangeCreatedAt(java.time.LocalDateTime.of(2026, 12, 6, 1, 1));
        when(orders.selectList(any())).thenReturn(List.of(child));

        BigDecimal executed = journal.priorProtectionExecutedAfter(1L, current, List.of(previous),
            Instant.parse("2026-12-06T01:00:00Z"));

        assertEquals(0, executed.compareTo(new BigDecimal("0.4")));
    }

    @Test
    void priorProtectionExecutedAfterRejectsChildWithoutExactParentOrderIdentityKey() {
        var current = local();
        current.setId(72L);
        current.setClientOrderId("current-algo");
        var previous = local();
        previous.setStatus("FINISHED");
        previous.setExecutedQuantity(new BigDecimal("0.4"));
        previous.setClientOrderId("previous-algo-client");

        var child = new QuantOrder();
        child.setExchangeOrderId(91L);
        child.setClientOrderId("exchange-generated-child-id");
        child.setIdempotencyKey("PROTECTION_CHILD:999:91");
        child.setStatus("CANCELED");
        child.setPositionSide("LONG");
        child.setReduceOnly(true);
        child.setClosePosition(null);
        child.setOriginalQuantity(BigDecimal.ONE);
        child.setExecutedQuantity(new BigDecimal("0.4"));
        child.setAveragePrice(new BigDecimal("101.25"));
        child.setSide("SELL");
        child.setExchangeCreatedAt(java.time.LocalDateTime.of(2026, 12, 6, 1, 1));
        when(orders.selectList(any())).thenReturn(List.of(child));

        BigDecimal executed = journal.priorProtectionExecutedAfter(1L, current, List.of(previous),
            Instant.parse("2026-12-06T01:00:00Z"));

        assertEquals(0, executed.compareTo(BigDecimal.ZERO));
    }
    @Test
    void confirmedFillReturnsEveryExactChildOrderForAnAggregatedPositionDecrease() {
        var first = local();
        first.setStatus("FINISHED");
        first.setExecutedQuantity(new BigDecimal("0.6"));
        first.setTriggerTimeEpochMillis(Instant.parse("2026-12-06T01:00:00Z").toEpochMilli());

        var second = local();
        second.setId(72L);
        second.setExchangeOrderId(82L);
        second.setClientOrderId("QSTEP_test");
        second.setStatus("FINISHED");
        second.setExecutedQuantity(new BigDecimal("0.4"));
        second.setTriggerTimeEpochMillis(Instant.parse("2026-12-06T01:01:00Z").toEpochMilli());

        var firstChild = new QuantOrder();
        firstChild.setExchangeOrderId(91L);
        firstChild.setIdempotencyKey("PROTECTION_CHILD:71:91");
        firstChild.setStatus("FILLED");
        firstChild.setOriginalQuantity(new BigDecimal("0.6"));
        firstChild.setExecutedQuantity(new BigDecimal("0.6"));
        firstChild.setAveragePrice(new BigDecimal("100"));
        firstChild.setSide("SELL");
        firstChild.setPositionSide("BOTH");
        firstChild.setReduceOnly(true);
        firstChild.setClosePosition(false);
        firstChild.setExchangeCreatedAt(java.time.LocalDateTime.of(2026, 12, 6, 1, 0));

        var secondChild = new QuantOrder();
        secondChild.setExchangeOrderId(92L);
        secondChild.setIdempotencyKey("PROTECTION_CHILD:72:92");
        secondChild.setStatus("FILLED");
        secondChild.setOriginalQuantity(new BigDecimal("0.4"));
        secondChild.setExecutedQuantity(new BigDecimal("0.4"));
        secondChild.setAveragePrice(new BigDecimal("102"));
        secondChild.setSide("SELL");
        secondChild.setPositionSide("BOTH");
        secondChild.setReduceOnly(true);
        secondChild.setClosePosition(false);
        secondChild.setExchangeCreatedAt(java.time.LocalDateTime.of(2026, 12, 6, 1, 1));

        when(protections.selectList(any())).thenReturn(List.of(first, second));
        when(orders.selectList(any())).thenReturn(List.of(firstChild), List.of(secondChild));

        var fill = journal.confirmedFillSince(1L, 51L, "cycle-a", "BTCUSDT", "LONG",
            java.time.LocalDateTime.of(2026, 12, 6, 0, 59), BigDecimal.ONE);

        assertNotNull(fill);
        assertEquals(0, fill.quantity().compareTo(BigDecimal.ONE));
        assertEquals(new BigDecimal("100.8000000000000000"), fill.averagePrice());
        assertEquals(List.of(91L, 92L), fill.orderIds());
        assertEquals(java.util.Map.of(91L, new BigDecimal("0.6"), 92L, new BigDecimal("0.4")),
            fill.executedQuantitiesByOrder());
    }

    @Test
    void confirmedFillDoesNotAttributeQuantityMismatchOrOldFill() {
        var protection = local();
        protection.setStatus("FINISHED");
        protection.setExecutedQuantity(BigDecimal.ONE);
        protection.setTriggerTimeEpochMillis(Instant.parse("2026-12-06T00:58:00Z").toEpochMilli());
        var child = new QuantOrder();
        child.setExchangeOrderId(91L);
        child.setIdempotencyKey("PROTECTION_CHILD:71:91");
        child.setStatus("FILLED");
        child.setSide("SELL");
        child.setPositionSide("BOTH");
        child.setReduceOnly(true);
        child.setClosePosition(false);
        child.setOriginalQuantity(BigDecimal.ONE);
        child.setExecutedQuantity(BigDecimal.ONE);
        child.setAveragePrice(new BigDecimal("101.25"));
        child.setUpdatedAt(java.time.LocalDateTime.of(2026, 12, 6, 0, 58));
        child.setExchangeCreatedAt(java.time.LocalDateTime.of(2026, 12, 6, 0, 58));

        when(protections.selectList(any())).thenReturn(List.of(protection));
        when(orders.selectList(any())).thenReturn(List.of(child));

        assertNull(journal.confirmedFillSince(1L, 51L, "cycle-a", "BTCUSDT", "LONG",
            java.time.LocalDateTime.of(2026, 12, 6, 0, 59), BigDecimal.ONE));
        assertNull(journal.confirmedFillSince(1L, 51L, "cycle-a", "BTCUSDT", "LONG",
            java.time.LocalDateTime.of(2026, 12, 6, 0, 57), new BigDecimal("2")));
    }

    @Test
    void childRetainsFrozenOwnerAfterRuntimeHasMovedToAnotherCycle() {
        when(orders.insert(any(QuantOrder.class))).thenReturn(1);
        assertTrue(journal.bindChild(credential, local(), actual("BOTH"), child(91L), BigDecimal.ZERO));
        var saved = org.mockito.ArgumentCaptor.forClass(QuantOrder.class);
        verify(orders).insert(saved.capture());
        assertEquals(2L, saved.getValue().getStrategyId());
        assertEquals(3L, saved.getValue().getStrategyInstanceId());
        assertEquals(91L, saved.getValue().getExchangeOrderId());
        assertEquals(BigDecimal.TEN, saved.getValue().getAveragePrice());
        assertTrue(saved.getValue().getReduceOnly());
        verifyNoInteractions(protections);
        verify(intents).recordVerifiedProtectionChild(1L, 2L, 3L, "BTCUSDT", "cycle-a", "LONG", "SELL", 91L, "child-client");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"LIVE", "TESTNET"})
    void hedgeChildAlsoRecordsImmutableCloseRole(String runMode) {
        when(orders.insert(any(QuantOrder.class))).thenReturn(1);
        var exchangeCredential = new ExchangeGateway.Credential("test", "test", "HMAC", runMode);
        assertTrue(journal.bindChild(exchangeCredential, local(), actual("LONG"), child(91L, "LONG", false), BigDecimal.ZERO));
        var saved = org.mockito.ArgumentCaptor.forClass(QuantOrder.class);
        verify(orders).insert(saved.capture());
        assertFalse(saved.getValue().getReduceOnly());
        assertFalse(saved.getValue().getClosePosition());
        verify(intents).recordVerifiedProtectionChild(1L, 2L, 3L, "BTCUSDT", "cycle-a", "LONG", "SELL", 91L, "child-client");
    }

    @Test
    void bindsShortHedgeProtectionWhenBinanceReturnsReduceOnlyAndOmitsClosePosition() {
        var parent = local();
        parent.setPositionSide("SHORT");
        parent.setOrderType("STOP_MARKET");
        var algo = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 81L, "QFTP_test", "FINISHED", "BUY", "SHORT",
            "STOP_MARKET", BigDecimal.ONE, BigDecimal.TEN, Instant.now(), BigDecimal.ONE,
            true, null, 91L, BigDecimal.TEN, Instant.now(), Instant.now());
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 91L, "child-client", "BUY", "MARKET", "FILLED",
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, Instant.now(), BigDecimal.TEN,
            "SHORT", true, Instant.now(), null);
        when(orders.insert(any(QuantOrder.class))).thenReturn(1);

        assertTrue(journal.bindChild(credential, parent, algo, child, BigDecimal.ZERO));

        var saved = org.mockito.ArgumentCaptor.forClass(QuantOrder.class);
        verify(orders).insert(saved.capture());
        assertTrue(saved.getValue().getReduceOnly());
        assertFalse(saved.getValue().getClosePosition());
        verify(intents).recordVerifiedProtectionChild(
            1L, 2L, 3L, "BTCUSDT", "cycle-a", "SHORT", "BUY", 91L, "child-client");
    }

    @Test
    void rejectsExplicitCloseAllProtectionForQuantityBasedHedgeLeg() {
        var parent = local();
        parent.setPositionSide("SHORT");
        parent.setOrderType("STOP_MARKET");
        var algo = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 81L, "QFTP_test", "FINISHED", "BUY", "SHORT",
            "STOP_MARKET", BigDecimal.ONE, BigDecimal.TEN, Instant.now(), BigDecimal.ONE,
            true, true, 91L, BigDecimal.TEN, Instant.now(), Instant.now());
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 91L, "child-client", "BUY", "MARKET", "FILLED",
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, Instant.now(), BigDecimal.TEN,
            "SHORT", true, Instant.now(), false);

        assertThrows(IllegalStateException.class,
            () -> journal.bindChild(credential, parent, algo, child, BigDecimal.ZERO));
        verifyNoInteractions(orders, intents);
    }

    @Test
    void promotesAnExchangeOrderPlaceholderToExactProtectionChildIdentity() {
        var existing = new QuantOrder();
        existing.setId(11L);
        existing.setCredentialId(1L);
        existing.setSymbol("BTCUSDT");
        existing.setExchangeOrderId(91L);
        existing.setClientOrderId("child-client");
        existing.setStrategyId(2L);
        existing.setStrategyInstanceId(3L);
        existing.setPositionSide("BOTH");
        existing.setIdempotencyKey("EXCHANGE_ORDER:BTCUSDT:91");
        when(orders.selectOne(any())).thenReturn(existing);
        when(orders.updateById(any(QuantOrder.class))).thenReturn(1);

        assertTrue(journal.bindChild(credential, local(), actual("BOTH"), child(91L), BigDecimal.ZERO));

        var saved = org.mockito.ArgumentCaptor.forClass(QuantOrder.class);
        verify(orders).updateById(saved.capture());
        assertEquals("PROTECTION_CHILD:71:91", saved.getValue().getIdempotencyKey());
        verify(intents).recordVerifiedProtectionChild(
            1L, 2L, 3L, "BTCUSDT", "cycle-a", "LONG", "SELL", 91L, "child-client");
    }

    @Test
    void rejectsExistingOrderWithAnotherLocalIdempotencyIdentity() {
        var existing = new QuantOrder();
        existing.setId(12L);
        existing.setCredentialId(1L);
        existing.setSymbol("BTCUSDT");
        existing.setExchangeOrderId(91L);
        existing.setClientOrderId("child-client");
        existing.setStrategyId(2L);
        existing.setStrategyInstanceId(3L);
        existing.setPositionSide("BOTH");
        existing.setIdempotencyKey("local-close-intent");
        when(orders.selectOne(any())).thenReturn(existing);

        assertThrows(IllegalStateException.class,
            () -> journal.bindChild(credential, local(), actual("BOTH"), child(91L), BigDecimal.ZERO));

        verify(orders, never()).updateById(any(QuantOrder.class));
        verifyNoInteractions(intents);
    }

    @Test
    void reducedAlgoQuantityIsAcceptedOnlyWhenExactChildProvesFullFill() {
        when(orders.insert(any(QuantOrder.class))).thenReturn(1);
        var parent = local();
        parent.setQuantity(new BigDecimal("2"));
        assertTrue(journal.bindChild(credential, parent, actual("BOTH"), child(91L), BigDecimal.ONE));
        verify(orders).insert(any(QuantOrder.class));
        verify(intents).recordVerifiedProtectionChild(1L, 2L, 3L, "BTCUSDT", "cycle-a", "LONG", "SELL", 91L, "child-client");
    }


    @Test
    void priorCycleFillExplainsReducedAlgoQuantityWithoutDoubleCountingParentExecutedQuantity() {
        var parent = local();
        parent.setQuantity(new BigDecimal("236631"));
        parent.setExecutedQuantity(new BigDecimal("118316"));
        var algo = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 81L, "QFTP_test", "FINISHED", "SELL", "BOTH",
            "TAKE_PROFIT_MARKET", new BigDecimal("118316"), BigDecimal.TEN, Instant.now(), new BigDecimal("118316"),
            true, false, 91L, BigDecimal.TEN);
        var filledChild = new ExchangeGateway.OrderSnapshot("BTCUSDT", 91L, "child-client", "SELL", "MARKET", "FILLED",
            BigDecimal.ZERO, new BigDecimal("118316"), new BigDecimal("118316"), Instant.now(), BigDecimal.TEN,
            "BOTH", true, Instant.now(), false);
        when(orders.insert(any(QuantOrder.class))).thenReturn(1);

        assertTrue(journal.bindChild(credential, parent, algo, filledChild, new BigDecimal("118315")));

        verify(orders).insert(any(QuantOrder.class));
    }

    @Test
    void fullAlgoQuantityIsRejectedWhenPriorCycleFillsReduceExpectedRemainingQuantity() {
        var parent = local();
        parent.setQuantity(new BigDecimal("236631"));
        var algo = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 81L, "QFTP_test", "FINISHED", "SELL", "BOTH",
            "TAKE_PROFIT_MARKET", new BigDecimal("236631"), BigDecimal.TEN, Instant.now(), new BigDecimal("236631"),
            true, false, 91L, BigDecimal.TEN);
        var filledChild = new ExchangeGateway.OrderSnapshot("BTCUSDT", 91L, "child-client", "SELL", "MARKET", "FILLED",
            BigDecimal.ZERO, new BigDecimal("236631"), new BigDecimal("236631"), Instant.now(), BigDecimal.TEN);

        assertThrows(IllegalStateException.class,
            () -> journal.bindChild(credential, parent, algo, filledChild, new BigDecimal("118315")));
        verifyNoInteractions(orders);
    }

    @Test
    void reducedAlgoQuantityAcceptsExactTerminalPartialChildAfterPriorProtectionFill() {
        var parent = local();
        parent.setQuantity(new BigDecimal("2"));
        var algo = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 81L, "QFTP_test", "FINISHED", "SELL", "BOTH",
            "TAKE_PROFIT_MARKET", new BigDecimal("1.5"), BigDecimal.TEN, Instant.now(), new BigDecimal("0.4"),
            true, false, 91L, BigDecimal.TEN);
        var partialTerminalChild = new ExchangeGateway.OrderSnapshot("BTCUSDT", 91L, "child-client", "SELL", "MARKET", "EXPIRED",
            BigDecimal.ZERO, new BigDecimal("1.5"), new BigDecimal("0.4"), Instant.now(), BigDecimal.TEN,
            "BOTH", true, Instant.now(), false);
        when(orders.insert(any(QuantOrder.class))).thenReturn(1);

        assertTrue(journal.bindChild(credential, parent, algo, partialTerminalChild, new BigDecimal("0.5")));

        var saved = org.mockito.ArgumentCaptor.forClass(QuantOrder.class);
        verify(orders).insert(saved.capture());
        assertEquals(0, saved.getValue().getExecutedQuantity().compareTo(new BigDecimal("0.4")));
        assertEquals("PROTECTION_CHILD:71:91", saved.getValue().getIdempotencyKey());
    }

    @Test
    void reducedAlgoQuantityIsRejectedWhenPriorCycleFillsDoNotExplainTheRemainder() {
        var parent = local();
        parent.setQuantity(new BigDecimal("2"));
        assertThrows(IllegalStateException.class,
            () -> journal.bindChild(credential, parent, actual("BOTH"), child(91L), BigDecimal.ZERO));
        verifyNoInteractions(orders);
    }

    @Test
    void reducedAlgoQuantityWithoutFilledChildProofIsRejected() {
        var parent = local();
        parent.setQuantity(new BigDecimal("2"));
        var partialChild = new ExchangeGateway.OrderSnapshot("BTCUSDT", 91L, "child-client", "SELL", "MARKET", "CANCELED",
            BigDecimal.ZERO, BigDecimal.ONE, new BigDecimal("0.5"), Instant.now(), BigDecimal.TEN);
        assertThrows(IllegalStateException.class, () -> journal.bindChild(credential, parent, actual("BOTH"), partialChild, BigDecimal.ONE));
        verifyNoInteractions(orders);
    }

    @Test
    void conflictingExistingAttributionCannotBeOverwritten() {
        var existing = new QuantOrder();
        existing.setId(11L);
        existing.setClientOrderId("child-client");
        existing.setStrategyInstanceId(999L);
        when(orders.selectOne(any())).thenReturn(existing);
        assertThrows(IllegalStateException.class, () -> journal.bindChild(credential, local(), actual("BOTH"), child(91L), BigDecimal.ZERO));
        verify(orders, never()).updateById(any(QuantOrder.class));
    }

    @Test
    void wrongChildIdentityCannotReceiveParentAttribution() {
        assertThrows(IllegalStateException.class, () -> journal.bindChild(credential, local(), actual("BOTH"), child(92L), BigDecimal.ZERO));
        verifyNoInteractions(orders);
    }

    @Test
    void unknownHistoricalCycleRemainsUnattributed() {
        var local = local();
        local.setStrategyId(null);
        local.setStrategyInstanceId(null);
        when(protections.cycleOwners(any(), any(), any(), any(), any())).thenReturn(List.of());
        assertFalse(journal.bindChild(credential, local, actual("BOTH"), child(91L), BigDecimal.ZERO));
        verifyNoInteractions(orders);
    }

    @Test
    void ownerIsCapturedOnlyFromExactPositionCycle() {
        var local = local();
        local.setStrategyId(null);
        local.setStrategyInstanceId(null);
        when(protections.cycleOwners(1L, 51L, "cycle-a", "BTCUSDT", "LONG")).thenReturn(List.of(Map.of("strategy_id", 2L, "instance_id", 3L)));
        journal.captureOwner(local);
        assertEquals(2L, local.getStrategyId());
        assertEquals(3L, local.getStrategyInstanceId());
        verifyNoInteractions(orders);
    }
}
