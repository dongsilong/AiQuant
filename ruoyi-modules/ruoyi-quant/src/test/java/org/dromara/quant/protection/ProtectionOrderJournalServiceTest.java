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
        boolean reduceOnly = "BOTH".equalsIgnoreCase(positionSide);
        return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 81L, "QFTP_test", "FINISHED", "SELL", positionSide,
            "TAKE_PROFIT_MARKET", BigDecimal.ONE, BigDecimal.TEN, Instant.now(), BigDecimal.ONE, reduceOnly, false, 91L, BigDecimal.TEN);
    }

    private ExchangeGateway.OrderSnapshot child(Long id) {
        return child(id, "BOTH", true);
    }

    private ExchangeGateway.OrderSnapshot child(Long id, String positionSide, boolean reduceOnly) {
        return new ExchangeGateway.OrderSnapshot("BTCUSDT", id, "child-client", "SELL", "MARKET", "FILLED", BigDecimal.ZERO,
            BigDecimal.ONE, BigDecimal.ONE, Instant.now(), BigDecimal.TEN, positionSide, reduceOnly, Instant.now(), false);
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
        assertTrue(saved.getValue().getReduceOnly());
        verifyNoInteractions(protections);
        verify(intents).recordVerifiedProtectionChild(1L, 2L, 3L, "BTCUSDT", "cycle-a", "LONG", "SELL", 91L, "child-client");
    }

    @Test
    void testnetProtectionChildAlsoRecordsImmutableCloseRole() {
        when(orders.insert(any(QuantOrder.class))).thenReturn(1);
        var testnet = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");

        assertTrue(journal.bindChild(testnet, local(), actual("BOTH"), child(91L), BigDecimal.ZERO));

        verify(intents).recordVerifiedProtectionChild(1L, 2L, 3L, "BTCUSDT", "cycle-a", "LONG", "SELL", 91L, "child-client");
    }

    @Test
    void preexistingExchangeOrderIsLinkedToExactProtectionParent() {
        var existing = new QuantOrder();
        existing.setId(12L);
        existing.setCredentialId(1L);
        existing.setSymbol("BTCUSDT");
        existing.setExchangeOrderId(91L);
        existing.setClientOrderId("child-client");
        existing.setIdempotencyKey("EXCHANGE_ORDER:BTCUSDT:91");
        existing.setPositionSide("BOTH");
        when(orders.selectOne(any())).thenReturn(existing);
        when(orders.updateById(any(QuantOrder.class))).thenReturn(1);

        assertTrue(journal.bindChild(credential, local(), actual("BOTH"), child(91L), BigDecimal.ZERO));

        var saved = org.mockito.ArgumentCaptor.forClass(QuantOrder.class);
        verify(orders).updateById(saved.capture());
        assertEquals("PROTECTION_CHILD:71:91", saved.getValue().getIdempotencyKey());
        assertEquals("BINANCE_REST", saved.getValue().getReduceOnlySource());
    }

    @Test
    void hedgeChildAlsoRecordsImmutableCloseRole() {
        when(orders.insert(any(QuantOrder.class))).thenReturn(1);
        assertTrue(journal.bindChild(credential, local(), actual("LONG"), child(91L, "LONG", false), BigDecimal.ZERO));
        var saved = org.mockito.ArgumentCaptor.forClass(QuantOrder.class);
        verify(orders).insert(saved.capture());
        assertEquals("LONG", saved.getValue().getPositionSide());
        assertFalse(saved.getValue().getReduceOnly());
        assertEquals("BINANCE_REST", saved.getValue().getReduceOnlySource());
        assertFalse(saved.getValue().getClosePosition());
        verify(intents).recordVerifiedProtectionChild(1L, 2L, 3L, "BTCUSDT", "cycle-a", "LONG", "SELL", 91L, "child-client");
    }

    @Test
    void hedgeChildRejectsReduceOnlyWhenExchangeReportsItAsEnabled() {
        when(orders.insert(any(QuantOrder.class))).thenReturn(1);
        assertThrows(IllegalStateException.class,
            () -> journal.bindChild(credential, local(), actual("LONG"), child(91L, "LONG", true), BigDecimal.ZERO));
        verifyNoInteractions(orders);
    }

    @Test
    void priorHedgeTerminalProtectionFillContributesToReducedAlgoQuantity() {
        var current = local();
        current.setId(80L);
        var prior = local();
        prior.setId(71L);
        prior.setClientOrderId("QFTP_previous");
        prior.setStatus("PARTIALLY_FILLED");
        prior.setExecutedQuantity(new BigDecimal("0.5"));
        var child = new QuantOrder();
        child.setExchangeOrderId(91L);
        child.setExchangeCreatedAt(java.time.LocalDateTime.ofInstant(Instant.parse("2026-12-01T00:00:02Z"), java.time.ZoneOffset.UTC));
        child.setStatus("CANCELED");
        child.setOriginalQuantity(BigDecimal.ONE);
        child.setExecutedQuantity(new BigDecimal("0.5"));
        child.setClientOrderId("QFTP_previous");
        child.setReduceOnly(false);
        child.setClosePosition(false);
        child.setSide("SELL");
        child.setPositionSide("LONG");
        when(orders.selectList(any())).thenReturn(List.of(child));

        BigDecimal executed = journal.priorProtectionExecutedAfter(1L, current, List.of(prior),
            Instant.parse("2026-12-01T00:00:01Z"));

        assertEquals(0, new BigDecimal("0.5").compareTo(executed));
    }

    @Test
    void legacyHedgeProtectionChildWithSyntheticReduceOnlyStillCountsVerifiedFill() {
        var current = local();
        current.setId(80L);
        var prior = local();
        prior.setId(71L);
        prior.setClientOrderId("QFTP_previous");
        prior.setStatus("PARTIALLY_FILLED");
        prior.setExecutedQuantity(new BigDecimal("0.5"));
        var child = new QuantOrder();
        child.setExchangeOrderId(91L);
        child.setIdempotencyKey("PROTECTION_CHILD:71:91");
        child.setExchangeCreatedAt(java.time.LocalDateTime.ofInstant(Instant.parse("2026-12-01T00:00:02Z"), java.time.ZoneOffset.UTC));
        child.setStatus("CANCELED");
        child.setOriginalQuantity(BigDecimal.ONE);
        child.setExecutedQuantity(new BigDecimal("0.5"));
        child.setClientOrderId("QFTP_previous");
        child.setReduceOnly(true);
        child.setClosePosition(false);
        child.setSide("SELL");
        child.setPositionSide("LONG");
        when(orders.selectList(any())).thenReturn(List.of(child));

        BigDecimal executed = journal.priorProtectionExecutedAfter(1L, current, List.of(prior),
            Instant.parse("2026-12-01T00:00:01Z"));

        assertEquals(0, new BigDecimal("0.5").compareTo(executed));
    }

    @Test
    void reducedAlgoQuantityIsAcceptedOnlyWhenExactChildProvesFullFill() {
        var parent = local();
        parent.setQuantity(new BigDecimal("2"));
        when(orders.insert(any(QuantOrder.class))).thenReturn(1);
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
            BigDecimal.ZERO, new BigDecimal("118316"), new BigDecimal("118316"), Instant.now(), BigDecimal.TEN, "BOTH", true, Instant.now(), false);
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
    void rejectsChildFillQuantityThatConflictsWithAlgoExecutionBeforeWritingJournal() {
        var algo = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 81L, "QFTP_test", "FINISHED", "SELL", "BOTH",
            "TAKE_PROFIT_MARKET", BigDecimal.ONE, BigDecimal.TEN, Instant.now(), new BigDecimal("0.2"),
            true, false, 91L, BigDecimal.TEN);
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 91L, "child-client", "SELL", "MARKET", "CANCELED",
            BigDecimal.ZERO, BigDecimal.ONE, new BigDecimal("0.5"), Instant.now(), BigDecimal.TEN, "BOTH", true, Instant.now(), false);

        assertThrows(IllegalStateException.class,
            () -> journal.bindChild(credential, local(), algo, child, BigDecimal.ZERO));

        verifyNoInteractions(orders, intents);
    }

    @Test
    void terminalPartialChildPersistsItsExecutedQuantityWithoutPromotingItToFullFill() {
        var algo = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 81L, "QFTP_test", "FINISHED", "SELL", "BOTH",
            "TAKE_PROFIT_MARKET", BigDecimal.ONE, BigDecimal.TEN, Instant.now(), new BigDecimal("0.5"), true, false, 91L, BigDecimal.TEN);
        var partialChild = new ExchangeGateway.OrderSnapshot("BTCUSDT", 91L, "child-client", "SELL", "MARKET", "CANCELED",
            BigDecimal.ZERO, BigDecimal.ONE, new BigDecimal("0.5"), Instant.now(), BigDecimal.TEN, "BOTH", true, Instant.now(), false);
        when(orders.insert(any(QuantOrder.class))).thenReturn(1);

        assertTrue(journal.bindChild(credential, local(), algo, partialChild, BigDecimal.ZERO));

        var saved = org.mockito.ArgumentCaptor.forClass(QuantOrder.class);
        verify(orders).insert(saved.capture());
        assertEquals("CANCELED", saved.getValue().getStatus());
        assertEquals(0, new BigDecimal("1").compareTo(saved.getValue().getOriginalQuantity()));
        assertEquals(0, new BigDecimal("0.5").compareTo(saved.getValue().getExecutedQuantity()));
    }

    @Test
    void priorTerminalPartialProtectionFillExplainsReducedAlgoQuantity() {
        var current = local();
        current.setId(80L);
        var prior = local();
        prior.setId(71L);
        prior.setClientOrderId("QFTP_previous");
        prior.setStatus("PARTIALLY_FILLED");
        prior.setExecutedQuantity(new BigDecimal("0.5"));
        var child = new QuantOrder();
        child.setExchangeOrderId(91L);
        child.setExchangeCreatedAt(java.time.LocalDateTime.ofInstant(Instant.parse("2026-12-01T00:00:02Z"), java.time.ZoneOffset.UTC));
        child.setStatus("CANCELED");
        child.setOriginalQuantity(BigDecimal.ONE);
        child.setExecutedQuantity(new BigDecimal("0.5"));
        child.setClientOrderId("QFTP_previous");
        child.setReduceOnly(true);
        child.setClosePosition(false);
        child.setSide("SELL");
        child.setPositionSide("BOTH");
        when(orders.selectList(any())).thenReturn(List.of(child));

        BigDecimal executed = journal.priorProtectionExecutedAfter(1L, current, List.of(prior),
            Instant.parse("2026-12-01T00:00:01Z"));

        assertEquals(0, new BigDecimal("0.5").compareTo(executed));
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
    void reducedAlgoQuantityIsProvenByPriorProtectionFillsEvenWhenCurrentChildPartiallyFilled() {
        var parent = local();
        parent.setQuantity(new BigDecimal("2"));
        var partialChild = new ExchangeGateway.OrderSnapshot("BTCUSDT", 91L, "child-client", "SELL", "MARKET", "CANCELED",
            BigDecimal.ZERO, BigDecimal.ONE, new BigDecimal("0.5"), Instant.now(), BigDecimal.TEN, "BOTH", true, Instant.now(), false);
        when(orders.insert(any(QuantOrder.class))).thenReturn(1);

        assertTrue(journal.bindChild(credential, parent, actual("BOTH"), partialChild, BigDecimal.ONE));

        var saved = org.mockito.ArgumentCaptor.forClass(QuantOrder.class);
        verify(orders).insert(saved.capture());
        assertEquals("CANCELED", saved.getValue().getStatus());
        assertEquals(0, new BigDecimal("0.5").compareTo(saved.getValue().getExecutedQuantity()));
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
