package org.dromara.quant.protection;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.LiveOrderDispatcher;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.protection.StrategyProtectionExecutionVerifier;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.util.UUID;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@org.junit.jupiter.api.Tag("dev")
class ProtectionOrderServiceTest {
    private final ExchangeGateway gateway = mock(ExchangeGateway.class);
    private final QuantProtectionOrderMapper mapper = mock(QuantProtectionOrderMapper.class);
    private final TradeExecutionApplicationService execution = mock(TradeExecutionApplicationService.class);
    private final QuantPositionMapper positionMapper = mock(QuantPositionMapper.class);
    private final org.dromara.quant.order.mapper.QuantOrderMapper orderMapper =
        mock(org.dromara.quant.order.mapper.QuantOrderMapper.class);
    private final ProtectionOrderService service = new ProtectionOrderService(gateway, mapper, execution);
    private final LiveOrderDispatcher dispatcher = mock(LiveOrderDispatcher.class);
    private final LiveOrderDispatcher.EntryProtectionCleanupLease cleanupLease = mock(LiveOrderDispatcher.EntryProtectionCleanupLease.class);
    private final LiveOrderDispatcher.EntryProtectionCleanupScope cleanupScope = mock(LiveOrderDispatcher.EntryProtectionCleanupScope.class);
    private final QuantPosition position = new QuantPosition();
    private final QuantCredential credential = new QuantCredential();

    @BeforeEach
    void setup() {
        service.setLiveOrderDispatcher(dispatcher);
        when(dispatcher.tryAcquireEntryProtectionCleanup(1L, "BTCUSDT")).thenReturn(cleanupLease);
        when(cleanupLease.activate()).thenReturn(cleanupScope);
        service.setQuantPositionMapper(positionMapper);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "orderMapper", orderMapper);
        service.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));
        when(dispatcher.begin(any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.<Long>nullable(Long.class),
            org.mockito.ArgumentMatchers.<Long>nullable(Long.class))).thenAnswer(call -> new LiveOrderDispatcher.Ticket(call.getArgument(0), call.getArgument(1),
            call.getArgument(2)));
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(),
            "test"), QuantProtectionOrder.class);
        position.setId(10L);
        position.setCredentialId(1L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide("LONG");
        when(positionMapper.selectById(10L)).thenReturn(position);
        when(gateway.queryProtectionOrders(any(), any())).thenReturn(List.of());
        position.setEntryPrice(new BigDecimal("100"));
        position.setQuantity(BigDecimal.ONE);
        position.setMargin(new BigDecimal("10"));
        position.setLeverage(10);
        credential.setId(1L);
        var symbol = new org.dromara.quant.market.domain.QuantSymbol();
        when(execution.requireSymbol("BTCUSDT")).thenReturn(symbol);
        when(execution.symbolRule(symbol)).thenReturn(new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"), new BigDecimal("0.001"), new BigDecimal("0" +
            ".001"), BigDecimal.ONE, "TRADING"));
        when(execution.requireCredential(1L)).thenReturn(credential);
        when(execution.toCredential(credential)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE"));
        when(gateway.queryTradingRuleForProtection(any(), any())).thenReturn(new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"), new BigDecimal("0.001"),
            new BigDecimal("0.001"), BigDecimal.ONE, "TRADING"));
        when(gateway.queryPositionMode(any())).thenReturn(new ExchangeGateway.PositionMode(false));
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenAnswer(call -> {
            BigDecimal quantity = position.getQuantity().abs();
            if ("SHORT".equalsIgnoreCase(position.getPositionSide())) {
                quantity = quantity.negate();
            }
            return List.of(positionSnapshot(quantity, position.getPositionSide()));
        });
        doAnswer(invocation -> {
            invocation.<QuantProtectionOrder>getArgument(0).setId(8L);
            return 1;
        }).when(mapper).insert(any(QuantProtectionOrder.class));
        when(mapper.updateById(any(QuantProtectionOrder.class))).thenReturn(1);
        when(mapper.update(any(QuantProtectionOrder.class), any())).thenReturn(1);
    }

    @Test
    void triggeredProtectionWithUnboundStrategyChildRemainsIncomplete() throws Exception {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionId(10L);
        local.setPositionCycleKey("cycle-a");
        var journal = mock(ProtectionOrderJournalService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "protectionJournal", journal);
        Instant createdAt = Instant.now();
        var actual = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED",
            "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), createdAt,
            BigDecimal.ONE, false, false, 77L, BigDecimal.TEN, createdAt, createdAt);
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 77L, "child-client", "SELL", "MARKET", "FILLED",
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, createdAt, BigDecimal.TEN, "BOTH", true, createdAt, false);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(actual);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(77L), isNull())).thenReturn(child);
        when(mapper.selectList(any())).thenReturn(List.of());
        when(journal.bindChild(any(), any(), any(), any(), any())).thenReturn(false);

        var method = ProtectionOrderService.class.getDeclaredMethod("readProtectionSnapshot",
            ExchangeGateway.Credential.class, QuantProtectionOrder.class);
        method.setAccessible(true);
        var failure = assertThrows(InvocationTargetException.class,
            () -> method.invoke(service, new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE"), local));

        assertInstanceOf(IllegalStateException.class, failure.getCause());
        verify(journal).bindChild(any(), eq(local), eq(actual), eq(child), eq(BigDecimal.ZERO));
    }

    @Test
    void orphanFirstTakeProfitRemainsBlockedWhileExchangePositionIsOpen() {
        QuantProtectionOrder orphan = new QuantProtectionOrder();
        orphan.setCredentialId(1L);
        orphan.setSymbol("BTCUSDT");
        orphan.setPositionSide("LONG");
        orphan.setClientOrderId("QFTP_orphan");
        orphan.setProtectionType("EXCHANGE_CONDITIONAL");
        orphan.setOrderType("TAKE_PROFIT_MARKET");
        orphan.setQuantity(BigDecimal.ONE);
        orphan.setStatus("NEW");
        when(mapper.selectList(any())).thenReturn(List.of(orphan));
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of(positionSnapshot(BigDecimal.ONE, "LONG")));

        assertFalse(service.cancelOrphanProtectionOrders(1L, "BTCUSDT", "LONG", true));

        verify(orderMapper, never()).selectList(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void orphanFirstTakeProfitWithUnknownDirectionRemainsBlocked() {
        QuantProtectionOrder orphan = new QuantProtectionOrder();
        orphan.setCredentialId(1L);
        orphan.setSymbol("BTCUSDT");
        orphan.setPositionSide("BOTH");
        orphan.setClientOrderId("QFTP_orphan");
        orphan.setProtectionType("EXCHANGE_CONDITIONAL");
        orphan.setOrderType("TAKE_PROFIT_MARKET");
        orphan.setQuantity(BigDecimal.ONE);
        orphan.setStatus("NEW");
        when(mapper.selectList(any())).thenReturn(List.of(orphan));

        assertFalse(service.cancelOrphanProtectionOrders(1L, "BTCUSDT", "LONG", true));

        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void orphanCleanupBlocksWhenExchangeQftpHasNoLocalLedgerRecord() {
        when(mapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 96L, "QFTP_exchange_only", "NEW",
                "SELL", "LONG", "TAKE_PROFIT_MARKET", BigDecimal.ONE, new BigDecimal("105"),
                Instant.now(), BigDecimal.ZERO, false, false)));

        assertFalse(service.cancelOrphanProtectionOrders(1L, "BTCUSDT", "LONG", true));

        verify(gateway).queryProtectionOrders(any(), eq("BTCUSDT"));
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void orphanCleanupDoesNotBlockOnOtherHedgeLegExchangeQftp() {
        when(mapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 97L, "QFTP_short", "NEW",
                "BUY", "SHORT", "TAKE_PROFIT_MARKET", BigDecimal.ONE, new BigDecimal("95"),
                Instant.now(), BigDecimal.ZERO, false, false)));

        assertTrue(service.cancelOrphanProtectionOrders(1L, "BTCUSDT", "LONG", true));

        verify(gateway).queryProtectionOrders(any(), eq("BTCUSDT"));
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void orphanCleanupBlocksExchangeQftpWithUnknownPositionSide() {
        when(mapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 98L, "QFTP_unknown_side", "NEW",
                "SELL", "BOTH", "TAKE_PROFIT_MARKET", BigDecimal.ONE, new BigDecimal("105"),
                Instant.now(), BigDecimal.ZERO, false, false)));

        assertFalse(service.cancelOrphanProtectionOrders(1L, "BTCUSDT", "LONG", true));

        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void symbolScopedCleanupBlocksWhenUnownedExchangeAlgoProtectionRemains() {
        when(mapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 94L, "QSTOP_unowned", "NEW",
                "SELL", "LONG", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"),
                Instant.now(), BigDecimal.ZERO, false, false)));

        assertFalse(service.cancelActiveProtectionOrdersForSymbol(1L, "BTCUSDT", true));

        verify(gateway).queryProtectionOrders(any(), eq("BTCUSDT"));
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void symbolScopedCleanupIgnoresUnrelatedManualAlgoProtection() {
        when(mapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 95L, "manual-algo", "NEW",
                "SELL", "LONG", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"),
                Instant.now(), BigDecimal.ZERO, false, false)));

        assertTrue(service.cancelActiveProtectionOrdersForSymbol(1L, "BTCUSDT", true));

        verify(gateway, times(2)).queryProtectionOrders(any(), eq("BTCUSDT"));
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void closedLegCleanupBlocksWhenUnownedSystemProtectionRemainsOnSameExchangeSide() {
        when(mapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 91L, "QHARD_unowned", "NEW",
                "SELL", "LONG", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"),
                Instant.now(), BigDecimal.ZERO, false, false)));

        assertFalse(service.cancelActiveProtectionOrders(1L, 10L, "cycle", true));

        verify(gateway).queryProtectionOrders(any(), eq("BTCUSDT"));
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void closedLegCleanupBlocksWhenSystemProtectionSideIsAmbiguous() {
        when(mapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 93L, "QFTP_unowned", "NEW",
                "SELL", "BOTH", "TAKE_PROFIT_MARKET", BigDecimal.ONE, new BigDecimal("101"),
                Instant.now(), BigDecimal.ZERO, false, false)));

        assertFalse(service.cancelActiveProtectionOrders(1L, 10L, "cycle", true));

        verify(gateway).queryProtectionOrders(any(), eq("BTCUSDT"));
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void closedLegCleanupDoesNotBlockOnOtherHedgeLegSystemProtection() {
        when(mapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 92L, "QHARD_short", "NEW",
                "BUY", "SHORT", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("101"),
                Instant.now(), BigDecimal.ZERO, false, false)));

        assertTrue(service.cancelActiveProtectionOrders(1L, 10L, "cycle", true));

        verify(gateway).queryProtectionOrders(any(), eq("BTCUSDT"));
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void cancelRaceThatTriggersProtectionVerifiesChildFillAndReleasesSameDispatchTicket() {
        QuantProtectionOrder local = order();
        local.setPositionSide("LONG");
        local.setPositionCycleKey("cycle");
        when(mapper.selectList(any())).thenReturn(List.of(local));
        ExchangeGateway.ProtectionOrderSnapshot triggered = new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 55L, local.getClientOrderId(), "FINISHED", "SELL", "LONG", "STOP_MARKET",
            BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ONE, false, false,
            77L, new BigDecimal("98"), Instant.now(), Instant.now());
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(triggered, triggered);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(77L), isNull())).thenReturn(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 77L, local.getClientOrderId(), "SELL", "MARKET", "FILLED",
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, Instant.now(), new BigDecimal("98"),
                "LONG", false, Instant.now(), false));

        assertFalse(service.cancelActiveProtectionOrders(1L, 10L, "cycle", true));

        assertEquals("FINISHED", local.getStatus());
        assertEquals(BigDecimal.ONE, local.getExecutedQuantity());
        verify(dispatcher).acknowledged(any(LiveOrderDispatcher.Ticket.class), eq(55L));
        verify(dispatcher, never()).unknown(any());
    }

    @Test
    void cancelRaceWithTerminalPartialProtectionFillPersistsPartialFillBeforeReleasingTicket() {
        QuantProtectionOrder local = order();
        local.setPositionSide("LONG");
        local.setPositionCycleKey("cycle");
        when(mapper.selectList(any())).thenReturn(List.of(local));
        ExchangeGateway.ProtectionOrderSnapshot triggered = new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 55L, local.getClientOrderId(), "FINISHED", "SELL", "LONG", "STOP_MARKET",
            BigDecimal.ONE, new BigDecimal("99"), Instant.now(), new BigDecimal("0.4"), false, false,
            77L, new BigDecimal("98"), Instant.now(), Instant.now());
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(triggered, triggered);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(77L), isNull())).thenReturn(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 77L, local.getClientOrderId(), "SELL", "MARKET", "CANCELED",
                BigDecimal.ZERO, BigDecimal.ONE, new BigDecimal("0.4"), Instant.now(), new BigDecimal("98"),
                "LONG", false, Instant.now(), false));

        assertFalse(service.cancelActiveProtectionOrders(1L, 10L, "cycle", true));

        assertEquals("PARTIALLY_FILLED", local.getStatus());
        assertEquals(new BigDecimal("0.4"), local.getExecutedQuantity());
        verify(dispatcher).acknowledged(any(LiveOrderDispatcher.Ticket.class), eq(55L));
        verify(dispatcher, never()).unknown(any());
    }

    @Test
    void cancelRaceWithNonTerminalProtectionChildKeepsDispatchTicketUnknown() {
        QuantProtectionOrder local = order();
        local.setPositionSide("LONG");
        local.setPositionCycleKey("cycle");
        when(mapper.selectList(any())).thenReturn(List.of(local));
        ExchangeGateway.ProtectionOrderSnapshot triggered = new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 55L, local.getClientOrderId(), "FINISHED", "SELL", "LONG", "STOP_MARKET",
            BigDecimal.ONE, new BigDecimal("99"), Instant.now(), new BigDecimal("0.4"), false, false,
            77L, new BigDecimal("98"), Instant.now(), Instant.now());
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(triggered, triggered);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(77L), isNull())).thenReturn(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 77L, local.getClientOrderId(), "SELL", "MARKET", "PARTIALLY_FILLED",
                BigDecimal.ZERO, BigDecimal.ONE, new BigDecimal("0.4"), Instant.now(), new BigDecimal("98"),
                "LONG", false, Instant.now(), false));

        assertFalse(service.cancelActiveProtectionOrders(1L, 10L, "cycle", true));

        assertEquals("WORKING", local.getStatus());
        verify(dispatcher, never()).acknowledged(any(), any());
        verify(dispatcher).unknown(any(LiveOrderDispatcher.Ticket.class));
    }

    @Test
    void wrongBinanceAlgoIdMustNotConfirmOrReleaseAnUncertainProtection() {
        QuantProtectionOrder local = order();
        local.setStatus("UNKNOWN");
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(56L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        assertFalse(service.isStrategyProtectionWorking(1L, position, "FIRST_TP", true));
        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void unresolvedProtectionDispatchCheckUsesProtectionTicketsOnly() {
        when(dispatcher.activeProtectionDispatches(1L, "BTCUSDT")).thenReturn(List.of(
            new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "cancel-key", "PROTECT_CANCEL", "QHARD_test", "UNKNOWN", 55L)));

        assertTrue(service.hasUnresolvedProtectionDispatches(1L, "BTCUSDT"));

        verify(dispatcher).activeProtectionDispatches(1L, "BTCUSDT");
    }

    @Test
    void uncertainExchangeStateMustNotBeReportedAsWorking() {
        QuantProtectionOrder local = order();
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("timeout"));
        assertFalse(service.isStrategyProtectionWorking(1L, position, "FIRST_TP", true));
    }

    @Test
    void hedgeProtectionWithMatchingPositionSideIsReportedAsWorkingWithoutReduceOnly() {
        QuantProtectionOrder local = order();
        local.setProtectionType("HARD_STOP");
        local.setPositionSide("LONG");
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "NEW", "SELL", "LONG",
                "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ZERO,
                false, false));

        assertTrue(service.isStrategyProtectionWorking(1L, position, "HARD_STOP", true));
    }

    @Test
    void acceptedProtectionWithInconclusiveLookupRemainsPendingInsteadOfBeingReportedAsCreateFailure() {
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(55L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), eq(55L), any(), eq("BTCUSDT"), any())).thenReturn(null);

        var failure = assertThrows(ProtectionOrderService.ProtectionConfirmationPendingException.class,
            () -> service.placeMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        assertTrue(failure.getMessage().contains("暂未返回精确记录"));
        var intent = org.mockito.ArgumentCaptor.forClass(QuantProtectionOrder.class);
        verify(mapper, atLeastOnce()).updateById(intent.capture());
        assertEquals("UNKNOWN", intent.getValue().getStatus());
        verify(gateway, times(1)).placeProtectionOrder(any());
        verify(dispatcher).acknowledged(any(LiveOrderDispatcher.Ticket.class), eq(55L));
    }

    @Test
    void liveAlgoOrderClaimsDispatchBeforeCallingBinanceAndAcksAfterPersistence() {
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            verify(dispatcher).begin(eq(1L), eq("BTCUSDT"), anyString(), eq("PROTECT_CREATE"), anyString(), isNull(), isNull());
            verify(mapper).insert(any(QuantProtectionOrder.class));
            return new ExchangeGateway.ProtectionOrderResult(55L, call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW");
        });
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> snapshot(55L, call.getArgument(2), BigDecimal.ONE, "NEW", null));
        assertEquals("WORKING", service.placeMarginHardStop(1L, position, new BigDecimal("0.1"), true).getStatus());
        verify(dispatcher).acknowledged(any(LiveOrderDispatcher.Ticket.class), eq(55L));
        verify(dispatcher, never()).unknown(any());
    }

    @Test
    void hedgeModeProtectionRequestUsesTheExactPositionLeg() {
        when(gateway.queryPositionMode(any())).thenReturn(new ExchangeGateway.PositionMode(true));
        when(gateway.placeProtectionOrder(any())).thenThrow(new IllegalStateException("capture request boundary"));

        assertThrows(IllegalStateException.class,
            () -> service.placeMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        verify(gateway).placeProtectionOrder(argThat(request -> "LONG".equals(request.positionSide())
            && "SELL".equals(request.side())));
    }

    @Test
    void testnetProtectionAlsoUsesPersistentDispatchAndExactConfirmation() {
        when(execution.toCredential(credential)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(55L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> snapshot(55L, call.getArgument(2), BigDecimal.ONE, "NEW", null));

        assertEquals("WORKING", service.placeMarginHardStop(1L, position, new BigDecimal("0.1"), true).getStatus());

        verify(dispatcher).begin(eq(1L), eq("BTCUSDT"), anyString(), eq("PROTECT_CREATE"), anyString(), isNull(), isNull());
        verify(dispatcher).acknowledged(any(LiveOrderDispatcher.Ticket.class), eq(55L));
    }

    @Test
    void v3HardStopUsesMarkRoiAndPersistsMarkWorkingType() {
        position.setProtectionPolicyVersion(3);
        var requestedStopPrice = new java.util.concurrent.atomic.AtomicReference<BigDecimal>();
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            ExchangeGateway.ProtectionOrderRequest request = call.getArgument(0);
            requestedStopPrice.set(request.stopPrice());
            return new ExchangeGateway.ProtectionOrderResult(55L, request.clientOrderId(), "NEW");
        });
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 55L, call.getArgument(2), "NEW", "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE,
            requestedStopPrice.get(), Instant.now(), null, true, false));

        var protection = service.placeMarginHardStop(1L, position, new BigDecimal("0.1"), true);

        assertEquals(0, new BigDecimal("99.01").compareTo(protection.getStopPrice()));
        assertEquals("MARK_PRICE", protection.getWorkingType());
        verify(gateway).placeProtectionOrder(argThat(request -> "MARK_PRICE".equals(request.workingType())
            && new BigDecimal("99.01").compareTo(request.stopPrice()) == 0));
    }

    @Test
    void unknownLiveAlgoPlacementKeepsDispatchGuardOccupied() {
        when(gateway.placeProtectionOrder(any())).thenThrow(new IllegalStateException("Binance timeout"));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("query unavailable"));
        assertThrows(IllegalStateException.class, () -> service.placeMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(dispatcher).unknown(any(LiveOrderDispatcher.Ticket.class));
        verify(dispatcher, never()).acknowledged(any(), any());
    }

    @Test
    void blockedDispatchIsRecordedAsNotSentAndDoesNotPretendAnExchangeRequestWasSent() {
        doThrow(new LiveOrderDispatcher.DispatchBlockedException("同账户交易对存在未完成交易所操作，订单未发送")).when(dispatcher).begin(eq(1L), eq("BTCUSDT"), anyString(), eq("PROTECT_CREATE"), anyString(), isNull(),
            isNull());
        var error = assertThrows(LiveOrderDispatcher.DispatchBlockedException.class,
            () -> service.placeMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        var intent = org.mockito.ArgumentCaptor.forClass(QuantProtectionOrder.class);
        verify(mapper).insert(intent.capture());
        assertEquals("NOT_SENT", intent.getValue().getStatus());
        assertTrue(error.getMessage().contains("未发送"));
        verify(gateway, never()).placeProtectionOrder(any());
        verify(dispatcher, never()).unknown(any());
    }

    @Test
    void dispatchTicketPersistenceFailureIsRecordedAsNotSent() {
        doThrow(new IllegalStateException("dispatch ticket persistence failed")).when(dispatcher)
            .begin(eq(1L), eq("BTCUSDT"), anyString(), eq("PROTECT_CREATE"), anyString(), isNull(), isNull());

        var error = assertThrows(org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException.class,
            () -> service.placeMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        var intent = org.mockito.ArgumentCaptor.forClass(QuantProtectionOrder.class);
        verify(mapper).insert(intent.capture());
        assertEquals("NOT_SENT", intent.getValue().getStatus());
        assertTrue(error.getMessage().contains("未发送"));
        verify(gateway, never()).placeProtectionOrder(any());
        verify(dispatcher, never()).unknown(any());
    }

    @Test
    void concurrentProtectionIntentChangeReleasesOnlyItsOwnDispatchTicket() {
        when(mapper.update(any(QuantProtectionOrder.class), any())).thenReturn(0);

        assertThrows(IllegalStateException.class,
            () -> service.placeMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        verify(dispatcher).notSent(any(LiveOrderDispatcher.Ticket.class));
        verify(dispatcher, never()).unknown(any(LiveOrderDispatcher.Ticket.class));
        verify(gateway, never()).placeProtectionOrder(any());
        verify(mapper, never()).updateById(any(QuantProtectionOrder.class));
    }

    @Test
    void notSentProtectionIntentIsNeverCanceledAtExchangeDuringCleanup() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder neverSent = order();
        neverSent.setStatus("NOT_SENT");
        neverSent.setExchangeOrderId(null);
        when(mapper.selectList(any())).thenReturn(List.of(neverSent));

        assertTrue(service.quiesceCycleProtections(1L, position));

        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(dispatcher, never()).begin(any(), any(), any(), any(), any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"PREPARED", "REJECTED"})
    void preparedProtectionIntentWithoutDispatchTicketIsRecoveredWithoutExchangeLookup(String status) {
        position.setProtectionCycleKey("cycle");
        when(execution.toCredential(credential)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"));
        QuantProtectionOrder prepared = order();
        prepared.setStatus(status);
        prepared.setExchangeOrderId(null);
        when(mapper.selectList(any())).thenReturn(List.of(prepared));

        assertTrue(service.quiesceCycleProtections(1L, position));

        assertEquals("NOT_SENT", prepared.getStatus());
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(dispatcher, never()).begin(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void preparedProtectionWithCreateTicketAndNullLookupRemainsBlocked() {
        QuantProtectionOrder prepared = order();
        prepared.setStatus("PREPARED");
        prepared.setExchangeOrderId(null);
        when(mapper.selectList(any())).thenReturn(List.of(prepared));
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", prepared.getClientOrderId(), "PROTECT_CREATE")).thenReturn("create-ticket");

        assertFalse(service.quiesceCycleProtections(1L, position));

        assertEquals("PREPARED", prepared.getStatus());
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void preparedRecoveryLosingConditionalStateTransitionRemainsBlocked() {
        QuantProtectionOrder prepared = order();
        prepared.setStatus("PREPARED");
        prepared.setExchangeOrderId(null);
        when(mapper.selectList(any())).thenReturn(List.of(prepared));
        when(mapper.update(any(QuantProtectionOrder.class), any())).thenReturn(0);

        assertFalse(service.quiesceCycleProtections(1L, position));

        assertEquals("PREPARED", prepared.getStatus());
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
    }

    @Test
    void createDispatchLosingConditionalStateTransitionNeverCallsExchange() {
        when(mapper.update(any(QuantProtectionOrder.class), any())).thenReturn(0);

        assertThrows(IllegalStateException.class, () -> service.placeMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        verify(gateway, never()).placeProtectionOrder(any());
        verify(dispatcher).notSent(any(LiveOrderDispatcher.Ticket.class));
        verify(dispatcher, never()).unknown(any());
        verify(mapper, never()).updateById(any(QuantProtectionOrder.class));
    }

    @Test
    void startupRecoveryKeepsUnknownCreateTicketBlockedWhenExactLookupReportsAbsent() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setSymbol("BTCUSDT");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key",
            "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), org.mockito.ArgumentMatchers.<Long>isNull(),
            eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());

        assertFalse(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        assertEquals("UNKNOWN", local.getStatus());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void unresolvedCreateTicketIsNotRetriedWhenExactLookupReportsAbsent() {
        QuantProtectionOrder local = order();
        local.setProtectionType("FIRST_TP");
        local.setStatus("UNKNOWN");
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE")).thenReturn("original-create-ticket");
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());

        assertThrows(IllegalStateException.class, () -> service.syncStrategyProtections(1L, position, BigDecimal.ONE,
            List.of(new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "STOP_MARKET", BigDecimal.ONE,
                org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("99"), "test")), true));

        assertEquals("UNKNOWN", local.getStatus());
        verify(dispatcher, never()).begin(any(), any(), any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void unknownHardStopCreateWithUnresolvedTicketIsNotReplacedWhenExactLookupReportsAbsent() {
        QuantProtectionOrder local = order();
        local.setProtectionType("HARD_STOP");
        local.setStatus("UNKNOWN");
        local.setQuantity(BigDecimal.ONE);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), any(), eq(local.getClientOrderId()), any(), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE"))
            .thenReturn("original-hard-stop-create-ticket");

        assertThrows(IllegalStateException.class,
            () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        assertEquals("UNKNOWN", local.getStatus());
        verify(dispatcher).activeProtectionTicket(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE");
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(dispatcher, never()).begin(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void missingDispatcherBlocksLiveAlgoOrderBeforeRemoteCall() {
        var unsafe = new ProtectionOrderService(gateway, mapper, execution);
        unsafe.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));
        unsafe.setQuantPositionMapper(positionMapper);
        assertThrows(IllegalStateException.class, () -> unsafe.placeMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void protectionModeMustMatchCredentialEnvironment() {
        when(execution.toCredential(credential)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", "PAPER"));

        assertThrows(IllegalStateException.class, () -> service.placeMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        verify(dispatcher, never()).begin(any(), any(), any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void lostProtectionTargetLeaseAfterDispatchReservationDoesNotSendOrMarkOutcomeUnknown() {
        ProtectionTargetCoordinator coordinator = mock(ProtectionTargetCoordinator.class);
        ProtectionTargetCoordinator.Lease lease = mock(ProtectionTargetCoordinator.Lease.class);
        when(coordinator.acquire(any(), any(), any())).thenReturn(lease);
        when(lease.state()).thenReturn(new ProtectionTargetCoordinator.State(0, 0, 0, null, null, null, null, null, null));
        doNothing().doThrow(new IllegalStateException("lease lost")).when(lease).check();
        var coordinatedService = new ProtectionOrderService(gateway, mapper, execution, coordinator);
        coordinatedService.setLiveOrderDispatcher(dispatcher);
        when(mapper.selectList(any())).thenReturn(List.of());

        assertThrows(IllegalStateException.class, () -> coordinatedService.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        verify(dispatcher).begin(eq(1L), eq("BTCUSDT"), anyString(), eq("PROTECT_CREATE"), anyString(), isNull(), isNull());
        verify(dispatcher).notSent(any(LiveOrderDispatcher.Ticket.class));
        verify(dispatcher, never()).unknown(any(LiveOrderDispatcher.Ticket.class));
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void unresolvedLiveCancelChecksExactBinanceFactWithoutResending() {
        var local = order();
        local.setPositionSide("LONG");
        when(mapper.selectOne(any())).thenReturn(local);
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", "QFTP_test", "PROTECT_CANCEL")).thenReturn("pending-protection-cancel");
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "QFTP_test", BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "pending-protection-cancel", "QFTP_test", 55L)).thenReturn(true);
        assertTrue(service.cancelStrategyProtection(1L, position, "FIRST_TP"));
        verify(gateway, atLeastOnce()).queryProtectionOrder(any(), eq(55L), eq("QFTP_test"), eq("BTCUSDT"), any());
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "pending-protection-cancel", "QFTP_test", 55L);
    }

    @Test
    void unresolvedLiveCancelRetriesSameAlgoWhenExchangeStillReportsWorking() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setProtectionType("FIRST_TP");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "pending-protection-cancel",
            "PROTECT_CANCEL", local.getClientOrderId(), "UNKNOWN", 55L);
        when(mapper.selectOne(any())).thenReturn(local);
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CANCEL"))
            .thenReturn("pending-protection-cancel");
        when(dispatcher.activeProtectionCancels(1L, "BTCUSDT")).thenReturn(List.of(active));
        when(gateway.queryProtectionOrder(any(), any(), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO),
                snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "pending-protection-cancel", local.getClientOrderId(), 55L))
            .thenReturn(true);

        assertTrue(service.cancelStrategyProtection(1L, position, "FIRST_TP"));

        verify(gateway).cancelProtectionOrder(argThat(request -> local.getClientOrderId().equals(request.clientOrderId())
            && Long.valueOf(55L).equals(request.orderId())));
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "pending-protection-cancel", local.getClientOrderId(), 55L);
        assertEquals("CANCELED", local.getStatus());
    }

    @Test
    void exactRecoveredLiveAlgoPlacementUnblocksOnlyMatchingProtectionTicket() {
        QuantProtectionOrder local = order();
        local.setStatus("UNKNOWN");
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq("QFTP_test"), eq("BTCUSDT"), any())).thenReturn(snapshot(55L, "QFTP_test", BigDecimal.ONE, "NEW", null));
        when(dispatcher.recoverVerifiedProtection(1L, "BTCUSDT", "QFTP_test", "PROTECT_CREATE", 55L)).thenReturn(true);
        assertSame(local, service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(dispatcher).recoverVerifiedProtection(1L, "BTCUSDT", "QFTP_test", "PROTECT_CREATE", 55L);
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void intentIsDurableBeforeSendingProtectionOrder() {
        when(execution.toCredential(credential)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", "PAPER"));
        when(gateway.placeProtectionOrder(any())).thenAnswer(invocation -> {
            verify(mapper).insert(any(QuantProtectionOrder.class));
            return new ExchangeGateway.ProtectionOrderResult(55L, invocation.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW");
        });
        doAnswer(invocation -> {
            invocation.<QuantProtectionOrder>getArgument(0).setId(7L);
            return 1;
        }).when(mapper).insert(any(QuantProtectionOrder.class));
        // PAPER bypasses symbol rules; persistence ordering is shared with LIVE.
        service.placeMarginHardStop(1L, position, new BigDecimal("0.1"), false);
    }

    @Test
    void timeoutKeepsSameIntentForRecoveryInsteadOfCreatingAnotherOrder() {
        QuantProtectionOrder intent = order();
        intent.setStatus("UNKNOWN");
        intent.setExchangeOrderId(null);
        when(mapper.selectOne(any())).thenReturn(intent);
        when(gateway.queryProtectionOrders(any(), any())).thenReturn(List.of());
        assertThrows(IllegalStateException.class, () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void oldHardStopIsConfirmedCanceledBeforeReplacementWhenQuantityChanges() {
        QuantProtectionOrder old = order();
        old.setQuantity(new BigDecimal("2"));
        position.setProtectionPolicyVersion(3);
        when(mapper.selectOne(any())).thenReturn(old);
        when(gateway.queryProtectionOrder(any(), eq(55L), any(), any(), any())).thenReturn(snapshot(55L, old.getClientOrderId(), new BigDecimal("2"), "NEW", null), snapshot(55L,
            old.getClientOrderId(), new BigDecimal("2"), "CANCELED", BigDecimal.ZERO));
        final ExchangeGateway.ProtectionOrderRequest[] request = new ExchangeGateway.ProtectionOrderRequest[1];
        when(gateway.placeProtectionOrder(any())).thenAnswer(invocation -> {
            request[0] = invocation.getArgument(0);
            return new ExchangeGateway.ProtectionOrderResult(66L, request[0].clientOrderId(), "NEW");
        });
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), any(), any())).thenAnswer(invocation -> snapshot(66L, request[0].clientOrderId(), BigDecimal.ONE, "NEW", null));
        QuantProtectionOrder replacement = service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);
        assertEquals("CANCELED", old.getStatus());
        assertEquals(BigDecimal.ONE, replacement.getQuantity());
        var sequence = inOrder(gateway);
        sequence.verify(gateway).queryProtectionOrder(any(), eq(55L), any(), any(), any());
        sequence.verify(gateway).cancelProtectionOrder(any());
        sequence.verify(gateway).placeProtectionOrder(any());
        sequence.verify(gateway).queryProtectionOrder(any(), eq(66L), any(), any(), any());
    }

    @Test
    void hardStopReplacementWaitsForLocalPersistenceAfterExchangeCancellation() {
        var old = scopedStop("HARD_STOP", "99");
        old.setClientOrderId("QHARD_old");
        old.setQuantity(new BigDecimal("2"));
        old.setExchangeOrderId(55L);
        position.setProtectionPolicyVersion(3);

        var updates = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> {
            if (updates.incrementAndGet() == 2) {
                throw new IllegalStateException("simulated local transaction rollback");
            }
            return 1;
        }).when(mapper).updateById(any(QuantProtectionOrder.class));

        when(mapper.selectOne(any())).thenReturn(old);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(old.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, old.getClientOrderId(), new BigDecimal("2"), "NEW", BigDecimal.ZERO),
                snapshot(55L, old.getClientOrderId(), new BigDecimal("2"), "CANCELED", BigDecimal.ZERO),
                snapshot(55L, old.getClientOrderId(), new BigDecimal("2"), "CANCELED", BigDecimal.ZERO),
                snapshot(55L, old.getClientOrderId(), new BigDecimal("2"), "CANCELED", BigDecimal.ZERO));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), eq("BTCUSDT"), any()))
            .thenAnswer(call -> snapshot(66L, call.getArgument(2), BigDecimal.ONE, "NEW", BigDecimal.ZERO));

        assertThrows(IllegalStateException.class,
            () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        // The exchange cancellation succeeded, but the local update did not commit.
        // Restore the entity to its persisted WORKING state before the next recovery pass.
        old.setStatus("WORKING");
        verify(gateway, never()).placeProtectionOrder(any());
        verify(dispatcher).unknown(any(LiveOrderDispatcher.Ticket.class));

        QuantProtectionOrder replacement = service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);

        assertEquals(66L, replacement.getExchangeOrderId());
        assertEquals("CANCELED", old.getStatus());
        verify(gateway, times(2)).cancelProtectionOrder(any());
        verify(gateway, times(1)).placeProtectionOrder(any());
        var sequence = inOrder(gateway);
        sequence.verify(gateway).queryProtectionOrder(any(), eq(55L), eq(old.getClientOrderId()), eq("BTCUSDT"), any());
        sequence.verify(gateway).cancelProtectionOrder(any());
        sequence.verify(gateway).queryProtectionOrder(any(), eq(55L), eq(old.getClientOrderId()), eq("BTCUSDT"), any());
        sequence.verify(gateway).queryProtectionOrder(any(), eq(55L), eq(old.getClientOrderId()), eq("BTCUSDT"), any());
        sequence.verify(gateway).placeProtectionOrder(any());
        sequence.verify(gateway).queryProtectionOrder(any(), eq(66L), any(), eq("BTCUSDT"), any());
        sequence.verify(gateway).cancelProtectionOrder(any());
        sequence.verify(gateway).queryProtectionOrder(any(), eq(55L), eq(old.getClientOrderId()), eq("BTCUSDT"), any());
    }

    @Test
    void unknownAcceptedOrderIsRecoveredWithoutResubmission() {
        QuantProtectionOrder local = order();
        local.setStatus("UNKNOWN");
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        assertSame(local, service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        assertEquals("WORKING", local.getStatus());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void acceptedOrderIdWithTemporarilyMissingHistoryRemainsPendingWithoutResubmission() {
        QuantProtectionOrder local = order();
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(55L);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), eq(55L), any(), any(), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());

        assertThrows(ProtectionOrderService.ProtectionConfirmationPendingException.class,
            () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        assertEquals("UNKNOWN", local.getStatus());
        assertEquals(55L, local.getExchangeOrderId());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void explicitlyAbsentIntentRetriesThePersistedClientId() {
        QuantProtectionOrder local = order();
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException()).thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        when(gateway.placeProtectionOrder(any())).thenReturn(new ExchangeGateway.ProtectionOrderResult(55L, local.getClientOrderId(), "NEW"));
        service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);
        verify(gateway).placeProtectionOrder(argThat(request -> local.getClientOrderId().equals(request.clientOrderId())));
        verify(mapper, never()).insert(any(QuantProtectionOrder.class));
    }

    @Test
    void canceledFirstTpAndManualReductionDoNotConfirmTakeProfit() {
        when(mapper.selectOne(any())).thenReturn(order());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "QFTP_test", BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        position.setQuantity(new BigDecimal("0.5"));
        assertFalse(service.isFirstTakeProfitFilled(1L, position, BigDecimal.ONE));
    }

    @Test
    void onlyFinishedProtectionWithRealExecutedQuantityConfirmsTakeProfit() {
        QuantProtectionOrder target = order();
        target.setQuantity(new BigDecimal("0.5"));
        when(mapper.selectOne(any())).thenReturn(target);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "QFTP_test", new BigDecimal("0.5"), "FINISHED", new BigDecimal("0.5")));
        position.setQuantity(new BigDecimal("0.5"));
        assertTrue(service.isFirstTakeProfitFilled(1L, position, BigDecimal.ONE));
    }

    @Test
    void triggeringFirstTpMustBlockLocalFallback() {
        QuantProtectionOrder local = order();
        local.setProtectionType("FIRST_TP");
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "QFTP_test", BigDecimal.ONE, "TRIGGERING", null));
        assertThrows(IllegalStateException.class, () -> service.isStrategyProtectionWorking(1L, position, "FIRST_TP", true));
    }

    @Test
    void failedCancellationAndEmptyOpenListCannotAuthorizePartialFallback() {
        when(mapper.selectOne(any())).thenReturn(order());
        doThrow(new IllegalStateException("already triggered")).when(gateway).cancelProtectionOrder(any());
        when(gateway.queryProtectionOrders(any(), any())).thenReturn(List.of());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "QFTP_test", BigDecimal.ONE, "FINISHED", new BigDecimal("0.5")));
        assertFalse(service.cancelStrategyProtection(1L, position, "FIRST_TP"));
    }

    @Test
    void finishedFirstTpWaitsUntilPositionReflectsExecutedQuantity() {
        when(mapper.selectOne(any())).thenReturn(order());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "QFTP_test", new BigDecimal("0.5"), "FINISHED", new BigDecimal("0.5")));
        assertFalse(service.isFirstTakeProfitFilled(1L, position, BigDecimal.ONE));
    }

    @Test
    void hardStopReconcilesStalePreviousReferenceOnlyAfterExactExchangeTerminalConfirmation() {
        position.setProtectionCycleKey("cycle-test");
        QuantProtectionOrder previous = order();
        previous.setId(77L);
        previous.setCredentialId(1L);
        previous.setPositionId(10L);
        previous.setPositionCycleKey("cycle-test");
        previous.setPositionSide("LONG");
        previous.setProtectionType("HARD_STOP");
        previous.setClientOrderId("QHARD_stale");
        previous.setExchangeOrderId(44L);
        previous.setStopPrice(new BigDecimal("99"));
        previous.setStatus("CANCELED");
        previous.setExecutedQuantity(BigDecimal.ZERO);

        ProtectionTargetCoordinator coordinator = mock(ProtectionTargetCoordinator.class);
        ProtectionTargetCoordinator.Lease lease = mock(ProtectionTargetCoordinator.Lease.class);
        when(coordinator.acquire(eq(1L), any(QuantPosition.class), eq("HARD_STOP"))).thenReturn(lease);
        var targetState = new java.util.concurrent.atomic.AtomicReference<>(
            new ProtectionTargetCoordinator.State(2, 0, 0, 77L, null, 77L, BigDecimal.ONE, new BigDecimal("99"), "STOP_MARKET"));
        when(lease.state()).thenAnswer(call -> targetState.get());
        doAnswer(call -> {
            var old = targetState.get();
            Long orderId = call.<QuantProtectionOrder>getArgument(0).getId();
            targetState.set(new ProtectionTargetCoordinator.State(old.version(), old.stepIndex(), old.confirmedStep(),
                java.util.Objects.equals(old.currentOrderId(), orderId) ? null : old.currentOrderId(), old.pendingOrderId(),
                java.util.Objects.equals(old.previousOrderId(), orderId) ? null : old.previousOrderId(), old.quantity(), old.triggerPrice(), old.orderType()));
            return null;
        }).when(lease).markOrderTerminal(any(QuantProtectionOrder.class));
        doAnswer(call -> {
            assertNull(targetState.get().pendingOrderId());
            assertNull(targetState.get().previousOrderId());
            QuantProtectionOrder candidate = call.getArgument(0);
            candidate.setTargetVersion(targetState.get().version() + 1);
            java.util.function.Consumer<QuantProtectionOrder> insert = call.getArgument(3);
            insert.accept(candidate);
            return null;
        }).when(lease).prepare(any(QuantProtectionOrder.class), anyInt(),
            org.mockito.ArgumentMatchers.<QuantProtectionOrder>nullable(QuantProtectionOrder.class), any());

        var coordinatedService = new ProtectionOrderService(gateway, mapper, execution, coordinator);
        coordinatedService.setLiveOrderDispatcher(dispatcher);
        coordinatedService.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));
        when(mapper.selectById(77L)).thenReturn(previous);
        when(mapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryProtectionOrder(any(), eq(44L), eq("QHARD_stale"), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(44L, "QHARD_stale", BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        var submittedRequest = new java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest>();
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            ExchangeGateway.ProtectionOrderRequest request = call.getArgument(0);
            submittedRequest.set(request);
            return new ExchangeGateway.ProtectionOrderResult(55L, request.clientOrderId(), "NEW");
        });
        when(gateway.queryProtectionOrder(any(), eq(55L), any(), eq("BTCUSDT"), any())).thenAnswer(call -> {
            ExchangeGateway.ProtectionOrderRequest request = submittedRequest.get();
            return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, request.clientOrderId(), "NEW", "SELL", "BOTH",
                request.orderType(), request.quantity(), request.stopPrice(), Instant.now(), BigDecimal.ZERO, true, false);
        });

        QuantProtectionOrder replacement = coordinatedService.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);

        assertEquals(8L, replacement.getId());
        assertNull(targetState.get().currentOrderId());
        assertNull(targetState.get().previousOrderId());
        verify(lease).markOrderTerminal(previous);
        verify(gateway).placeProtectionOrder(any());
    }

    @Test
    void fixedHardStopDoesNotMoveWithMarginFluctuation() {
        QuantProtectionOrder local = order();
        local.setPositionSide("LONG");
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        position.setMargin(new BigDecimal("12"));
        assertSame(local, service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway).queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any());
    }

    @Test
    void triggeredProtectionPersistsTerminalChildExecutionBeforeBlockingFurtherSync() {
        QuantProtectionOrder local = order();
        local.setProtectionType("HARD_STOP");
        local.setClientOrderId("QHARD_test");
        local.setPositionSide("LONG");
        local.setPositionCycleKey("cycle-test");
        local.setQuantity(new BigDecimal("2"));
        ProtectionTargetCoordinator coordinator = mock(ProtectionTargetCoordinator.class);
        ProtectionTargetCoordinator.Lease lease = mock(ProtectionTargetCoordinator.Lease.class);
        when(coordinator.acquire(eq(1L), any(QuantPosition.class), eq("HARD_STOP"))).thenReturn(lease);
        when(lease.state()).thenReturn(new ProtectionTargetCoordinator.State(2, 0, 0, null, null, 7L,
            BigDecimal.ONE, new BigDecimal("99"), "STOP_MARKET"));
        var coordinatedService = new ProtectionOrderService(gateway, mapper, execution, coordinator);
        coordinatedService.setLiveOrderDispatcher(dispatcher);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, "QHARD_test", "TRIGGERED", "SELL", "BOTH", "STOP_MARKET",
                BigDecimal.ONE, new BigDecimal("99"), Instant.now(), null, true, false, 91L, new BigDecimal("98")));
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(91L), isNull())).thenReturn(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 91L, "QHARD_test", "SELL", "MARKET", "FILLED",
                BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, Instant.now(), new BigDecimal("98"),
                "BOTH", true, Instant.now(), false));

        assertThrows(ProtectionOrderService.ProtectionExecutionPendingException.class,
            () -> coordinatedService.isStrategyProtectionWorking(1L, position, "HARD_STOP", true));

        assertEquals("FINISHED", local.getStatus());
        assertEquals(BigDecimal.ONE, local.getExecutedQuantity());
        verify(mapper).updateById(local);
        verify(lease).markOrderTerminal(local);
    }

    private record TriggeredRecoveryFixture(ProtectionOrderService service, QuantProtectionOrder local,
                                            ProtectionTargetCoordinator.Lease lease) { }

    private TriggeredRecoveryFixture triggeredRecoveryFixture(String childClientOrderId, String childStatus, String childExecutedQuantity) {
        return triggeredRecoveryFixture(childClientOrderId, childStatus, childExecutedQuantity, "601369", "300685", "300684");
    }

    private TriggeredRecoveryFixture triggeredRecoveryFixture(String childClientOrderId, String childStatus, String childExecutedQuantity,
                                                              String localQuantity, String algoQuantity, String priorExecutedQuantity) {
        return triggeredRecoveryFixture(childClientOrderId, childStatus, childExecutedQuantity, localQuantity, algoQuantity,
            priorExecutedQuantity, "BOTH", true, true);
    }

    private TriggeredRecoveryFixture triggeredRecoveryFixture(String childClientOrderId, String childStatus, String childExecutedQuantity,
                                                              String localQuantity, String algoQuantity, String priorExecutedQuantity,
                                                              String exchangePositionSide, boolean algoReduceOnly, boolean childReduceOnly) {
        String clientId = "QHARD_triggered";
        QuantProtectionOrder local = order();
        local.setId(7L);
        local.setCredentialId(1L);
        local.setPositionId(10L);
        local.setPositionCycleKey("cycle-triggered");
        local.setCreatedAtEpochMillis(1_795_170_673_115L);
        local.setSymbol("JCTUSDT");
        local.setClientOrderId(clientId);
        local.setExchangeOrderId(null);
        local.setProtectionType("HARD_STOP");
        local.setPositionSide("SHORT");
        local.setOrderType("STOP_MARKET");
        local.setQuantity(new BigDecimal(localQuantity));
        local.setStopPrice(new BigDecimal("0.0051900"));
        local.setExecutedQuantity(BigDecimal.ZERO);

        QuantProtectionOrder firstTp = new QuantProtectionOrder();
        firstTp.setId(6L);
        firstTp.setCredentialId(1L);
        firstTp.setPositionId(10L);
        firstTp.setPositionCycleKey("cycle-triggered");
        firstTp.setSymbol("JCTUSDT");
        firstTp.setPositionSide("SHORT");
        firstTp.setStatus("FINISHED");
        firstTp.setExecutedQuantity(new BigDecimal(priorExecutedQuantity));
        when(mapper.selectOne(any())).thenReturn(local);
        when(mapper.selectList(any())).thenReturn(List.of(firstTp));
        when(dispatcher.activeDispatch(1L, "JCTUSDT")).thenReturn(
            new LiveOrderDispatcher.ActiveDispatch(1L, "JCTUSDT", "cancel-key", "PROTECT_CANCEL", clientId, "UNKNOWN", null));

        Instant algoCreatedAt = Instant.parse("2026-11-20T10:31:13.115Z");
        BigDecimal algoQty = new BigDecimal(algoQuantity);
        var algo = new ExchangeGateway.ProtectionOrderSnapshot("JCTUSDT", 1000000282028535L, clientId, "FINISHED",
            "BUY", exchangePositionSide, "STOP_MARKET", algoQty, new BigDecimal("0.0051900"), Instant.now(),
            algoQty, algoReduceOnly, false, 271997586L, new BigDecimal("0.0052680"), algoCreatedAt);
        when(gateway.queryProtectionOrder(any(), org.mockito.ArgumentMatchers.nullable(Long.class), eq(clientId), eq("JCTUSDT"), org.mockito.ArgumentMatchers.nullable(Long.class))).thenReturn(algo, algo);
        var child = new ExchangeGateway.OrderSnapshot("JCTUSDT", 271997586L, childClientOrderId, "BUY", "MARKET", childStatus,
            BigDecimal.ZERO, algoQty, new BigDecimal(childExecutedQuantity), Instant.now(), new BigDecimal("0.0052680"),
            exchangePositionSide, childReduceOnly, Instant.now(), false);
        when(gateway.queryOrder(any(), eq("JCTUSDT"), eq(271997586L), isNull())).thenReturn(child);

        ProtectionTargetCoordinator coordinator = mock(ProtectionTargetCoordinator.class);
        ProtectionTargetCoordinator.Lease lease = mock(ProtectionTargetCoordinator.Lease.class);
        when(coordinator.acquire(eq(1L), any(QuantPosition.class), eq("HARD_STOP"))).thenReturn(lease);
        when(lease.state()).thenReturn(new ProtectionTargetCoordinator.State(2, 0, 0, 7L, null, null,
            algoQty, new BigDecimal("0.0051900"), "STOP_MARKET"));
        var coordinatedService = new ProtectionOrderService(gateway, mapper, execution, coordinator);
        coordinatedService.setLiveOrderDispatcher(dispatcher);
        ProtectionOrderJournalService journal = mock(ProtectionOrderJournalService.class);
        when(journal.priorProtectionExecutedAfter(eq(1L), same(local), any(), eq(algoCreatedAt)))
            .thenReturn(new BigDecimal(priorExecutedQuantity));
        when(journal.bindChild(any(), same(local), any(), any(), any())).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(coordinatedService, "protectionJournal", journal);
        when(dispatcher.recoveredFromExchange(1L, "JCTUSDT", "cancel-key", clientId, 1000000282028535L)).thenReturn(true);
        return new TriggeredRecoveryFixture(coordinatedService, local, lease);
    }

    @Test
    void priorProtectionFillBeforeCurrentAlgoCreationIsNotCounted() {
        var quantOrders = mock(org.dromara.quant.order.mapper.QuantOrderMapper.class);
        var journal = new ProtectionOrderJournalService(mapper, quantOrders, mock(org.dromara.quant.execution.StrategyOrderIntentService.class));
        QuantProtectionOrder current = new QuantProtectionOrder();
        current.setId(2L);
        current.setCredentialId(1L);
        current.setPositionId(20L);
        current.setPositionCycleKey("cycle-pippin");
        current.setSymbol("PIPPINUSDT");
        current.setPositionSide("SHORT");
        QuantProtectionOrder prior = new QuantProtectionOrder();
        prior.setId(1L);
        prior.setCredentialId(1L);
        prior.setPositionId(20L);
        prior.setPositionCycleKey("cycle-pippin");
        prior.setSymbol("PIPPINUSDT");
        prior.setPositionSide("SHORT");
        prior.setClientOrderId("QFTP_child");
        prior.setStatus("FINISHED");
        prior.setExecutedQuantity(new BigDecimal("118565"));
        org.dromara.quant.order.domain.QuantOrder childOrder = new org.dromara.quant.order.domain.QuantOrder();
        childOrder.setExchangeOrderId(1267534745L);
        childOrder.setClientOrderId("QFTP_child");
        childOrder.setIdempotencyKey("PROTECTION_CHILD:1:1267534745");
        childOrder.setStatus("FILLED");
        childOrder.setOriginalQuantity(new BigDecimal("118565"));
        childOrder.setExecutedQuantity(new BigDecimal("118565"));
        childOrder.setReduceOnly(false);
        childOrder.setClosePosition(false);
        childOrder.setSide("BUY");
        childOrder.setPositionSide("SHORT");
        childOrder.setExchangeCreatedAt(java.time.LocalDateTime.of(2026, 11, 20, 10, 30, 26, 59_000_000));
        when(quantOrders.selectList(any())).thenReturn(List.of(childOrder));

        BigDecimal executed = journal.priorProtectionExecutedAfter(1L, current, List.of(prior),
            Instant.parse("2026-11-20T10:31:13.115Z"));

        assertEquals(0, executed.compareTo(BigDecimal.ZERO));
    }

    @Test
    void onlyVerifiedProtectionChildCreatedAfterCurrentAlgoExplainsQuantityReduction() {
        var quantOrders = mock(org.dromara.quant.order.mapper.QuantOrderMapper.class);
        var journal = new ProtectionOrderJournalService(mapper, quantOrders, mock(org.dromara.quant.execution.StrategyOrderIntentService.class));
        QuantProtectionOrder current = new QuantProtectionOrder();
        current.setId(2L);
        current.setCredentialId(1L);
        current.setPositionId(20L);
        current.setPositionCycleKey("cycle-pippin");
        current.setSymbol("PIPPINUSDT");
        current.setPositionSide("SHORT");
        QuantProtectionOrder prior = new QuantProtectionOrder();
        prior.setId(1L);
        prior.setCredentialId(1L);
        prior.setPositionId(20L);
        prior.setPositionCycleKey("cycle-pippin");
        prior.setSymbol("PIPPINUSDT");
        prior.setPositionSide("SHORT");
        prior.setStatus("FINISHED");
        prior.setExecutedQuantity(new BigDecimal("300684"));
        org.dromara.quant.order.domain.QuantOrder childOrder = new org.dromara.quant.order.domain.QuantOrder();
        childOrder.setExchangeOrderId(1267534745L);
        childOrder.setIdempotencyKey("PROTECTION_CHILD:1:1267534745");
        childOrder.setStatus("FILLED");
        childOrder.setOriginalQuantity(new BigDecimal("300684"));
        childOrder.setExecutedQuantity(new BigDecimal("300684"));
        childOrder.setReduceOnly(true);
        childOrder.setClosePosition(false);
        childOrder.setSide("BUY");
        childOrder.setPositionSide("SHORT");
        childOrder.setExchangeCreatedAt(java.time.LocalDateTime.of(2026, 11, 20, 10, 31, 14));
        when(quantOrders.selectList(any())).thenReturn(List.of(childOrder));

        BigDecimal executed = journal.priorProtectionExecutedAfter(1L, current, List.of(prior),
            Instant.parse("2026-11-20T10:31:13.115Z"));

        assertEquals(0, executed.compareTo(new BigDecimal("300684")));
    }

    @Test
    void journalAcceptsExactAlgoQuantityEvenWhenPriorProtectionFillExists() {
        var quantOrders = mock(org.dromara.quant.order.mapper.QuantOrderMapper.class);
        var journal = new ProtectionOrderJournalService(mapper, quantOrders, mock(org.dromara.quant.execution.StrategyOrderIntentService.class));
        QuantProtectionOrder local = new QuantProtectionOrder();
        local.setId(2L);
        local.setCredentialId(1L);
        local.setStrategyId(11L);
        local.setStrategyInstanceId(12L);
        local.setPositionId(20L);
        local.setPositionCycleKey("cycle-pippin");
        local.setSymbol("PIPPINUSDT");
        local.setPositionSide("SHORT");
        local.setClientOrderId("QSTEP_test");
        local.setProtectionType("STEP_TP");
        local.setOrderType("STOP_MARKET");
        local.setQuantity(new BigDecimal("118565"));
        local.setStopPrice(new BigDecimal("0.005"));
        ExchangeGateway.ProtectionOrderSnapshot actual = new ExchangeGateway.ProtectionOrderSnapshot(
            "PIPPINUSDT", 33L, "QSTEP_test", "FINISHED", "BUY", "SHORT", "STOP_MARKET",
            new BigDecimal("118565"), new BigDecimal("0.005"), Instant.now(), new BigDecimal("118565"),
            false, false, 44L, new BigDecimal("0.0049"), Instant.parse("2026-11-20T10:31:13.115Z"));
        ExchangeGateway.OrderSnapshot child = new ExchangeGateway.OrderSnapshot(
            "PIPPINUSDT", 44L, "QSTEP_test", "BUY", "MARKET", "FILLED", BigDecimal.ZERO,
            new BigDecimal("118565"), new BigDecimal("118565"), Instant.now(), new BigDecimal("0.0049"),
            "SHORT", false, Instant.now(), false);
        when(quantOrders.selectOne(any())).thenReturn(null);
        when(quantOrders.insert(any(org.dromara.quant.order.domain.QuantOrder.class))).thenReturn(1);

        assertTrue(journal.bindChild(new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET"),
            local, actual, child, new BigDecimal("118565")));
        var savedChild = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.order.domain.QuantOrder.class);
        verify(quantOrders).insert(savedChild.capture());
        assertEquals(java.time.LocalDateTime.ofInstant(child.createTime(), java.time.ZoneOffset.UTC), savedChild.getValue().getExchangeCreatedAt());
    }

    @Test
    void triggeredProtectionDoesNotReleaseDispatchWhenChildCannotBeBoundToStrategyCycle() {
        var fixture = triggeredRecoveryFixture("QHARD_triggered", "FILLED", "118565", "118565", "118565", "0");
        fixture.local().setStatus("UNKNOWN");
        ProtectionOrderJournalService journal = (ProtectionOrderJournalService)
            org.springframework.test.util.ReflectionTestUtils.getField(fixture.service(), "protectionJournal");
        when(journal.bindChild(any(), same(fixture.local()), any(), any(), any())).thenReturn(false);

        assertFalse(fixture.service().recoverDispatchBeforeStrategyStart(1L, "JCTUSDT"));

        assertEquals("UNKNOWN", fixture.local().getStatus());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
        verify(mapper, never()).updateById(argThat((QuantProtectionOrder order) -> "FINISHED".equals(order.getStatus())));
    }

    @Test
    void exactAlgoQuantityIsNotReducedAgainByPriorFinishedProtectionFills() {
        var fixture = triggeredRecoveryFixture("QHARD_triggered", "FILLED", "118565", "118565", "118565", "118565");

        assertTrue(fixture.service().recoverDispatchBeforeStrategyStart(1L, "JCTUSDT"));

        assertEquals("FINISHED", fixture.local().getStatus());
        assertEquals(new BigDecimal("118565"), fixture.local().getExecutedQuantity());
        verify(dispatcher).recoveredFromExchange(1L, "JCTUSDT", "cancel-key", "QHARD_triggered", 1000000282028535L);
    }

    @Test
    void fullyFilledTriggeredAlgoPersistsChildExecutionAndReleasesExactDispatchGate() {
        var fixture = triggeredRecoveryFixture("QHARD_triggered", "FILLED", "300685");

        assertTrue(fixture.service().recoverDispatchBeforeStrategyStart(1L, "JCTUSDT"));

        assertEquals(1000000282028535L, fixture.local().getExchangeOrderId());
        assertEquals("FINISHED", fixture.local().getStatus());
        assertEquals(new BigDecimal("300685"), fixture.local().getExecutedQuantity());
        verify(mapper).updateById(fixture.local());
        verify(fixture.lease()).markOrderTerminal(fixture.local());
        verify(dispatcher).recoveredFromExchange(1L, "JCTUSDT", "cancel-key", "QHARD_triggered", 1000000282028535L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "BOTH,true,true,true",
        "SHORT,false,false,true",
        "SHORT,true,false,false",
        "SHORT,false,true,false",
        "LONG,false,false,false"
    })
    void triggeredProtectionRequiresReduceOnlySemanticsConsistentWithPositionMode(String exchangePositionSide,
                                                                                   boolean algoReduceOnly,
                                                                                   boolean childReduceOnly,
                                                                                   boolean expectedRecovered) {
        var fixture = triggeredRecoveryFixture("QHARD_triggered", "FILLED", "300685",
            "601369", "300685", "300684", exchangePositionSide, algoReduceOnly, childReduceOnly);

        assertEquals(expectedRecovered, fixture.service().recoverDispatchBeforeStrategyStart(1L, "JCTUSDT"));

        if (expectedRecovered) {
            assertEquals("FINISHED", fixture.local().getStatus());
            verify(dispatcher).recoveredFromExchange(1L, "JCTUSDT", "cancel-key", "QHARD_triggered", 1000000282028535L);
        } else {
            verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
        }
    }

    @Test
    void strategyProtectionVerifierMustVerifyItsChildBeforeRecovery() {
        var fixture = triggeredRecoveryFixture("QHARD_triggered", "FILLED", "300685",
            "601369", "300685", "300684", "SHORT", false, false);
        fixture.local().setStrategyId(11L);
        fixture.local().setStrategyInstanceId(12L);
        var strategy = new org.dromara.quant.strategy.domain.QuantStrategy();
        strategy.setId(11L);
        strategy.setPluginCode("dual_hedge_slope");
        var strategyMapper = mock(org.dromara.quant.strategy.mapper.QuantStrategyMapper.class);
        when(strategyMapper.selectById(11L)).thenReturn(strategy);
        var verifier = mock(StrategyProtectionExecutionVerifier.class);
        when(verifier.supports(strategy)).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(fixture.service(), "strategyMapper", strategyMapper);
        org.springframework.test.util.ReflectionTestUtils.setField(fixture.service(), "strategyProtectionExecutionVerifiers", List.of(verifier));

        assertTrue(fixture.service().recoverDispatchBeforeStrategyStart(1L, "JCTUSDT"));

        verify(verifier).verifyProtectionChildExecution(eq(1L), any(ExchangeGateway.Credential.class),
            eq(strategy), same(fixture.local()), any(ExchangeGateway.OrderSnapshot.class));
    }

    @Test
    void triggeredAlgoWithWrongChildIdentityRemainsBlocked() {
        var fixture = triggeredRecoveryFixture("another-client-id", "FILLED", "300685");

        assertFalse(fixture.service().recoverDispatchBeforeStrategyStart(1L, "JCTUSDT"));

        verify(mapper, never()).updateById(fixture.local());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
    }

    @Test
    void reducedAlgoQuantityWithoutPriorProtectionFillEvidenceRemainsBlocked() {
        var fixture = triggeredRecoveryFixture("QHARD_triggered", "FILLED", "300685");
        when(mapper.selectList(any())).thenReturn(List.of());

        assertFalse(fixture.service().recoverDispatchBeforeStrategyStart(1L, "JCTUSDT"));

        verify(mapper, never()).updateById(fixture.local());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
    }

    @Test
    void triggeredAlgoWithPartialChildFillRemainsBlocked() {
        var fixture = triggeredRecoveryFixture("QHARD_triggered", "PARTIALLY_FILLED", "100000");

        assertFalse(fixture.service().recoverDispatchBeforeStrategyStart(1L, "JCTUSDT"));

        verify(mapper, never()).updateById(fixture.local());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
    }

    @Test
    void definitelyNotSentStepTargetReusesItsPersistedClientAlgoId() {
        position.setProtectionCycleKey("cycle-test");
        QuantProtectionOrder notSent = order();
        notSent.setId(77L);
        notSent.setCredentialId(1L);
        notSent.setPositionCycleKey("cycle-test");
        notSent.setPositionSide("LONG");
        notSent.setProtectionType("STEP_TP");
        notSent.setOrderType("STOP_MARKET");
        notSent.setClientOrderId("QSTEP_retry");
        notSent.setExchangeOrderId(null);
        notSent.setQuantity(BigDecimal.ONE);
        notSent.setStopPrice(new BigDecimal("99"));
        notSent.setStepIndex(1);
        notSent.setTargetVersion(1L);
        notSent.setExecutedQuantity(BigDecimal.ZERO);
        notSent.setStatus("NOT_SENT");

        java.util.concurrent.atomic.AtomicInteger queryCount = new java.util.concurrent.atomic.AtomicInteger();
        when(mapper.selectList(any())).thenAnswer(call -> switch (queryCount.getAndIncrement()) {
            case 1 -> List.of(notSent);
            default -> List.of();
        });
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(66L, "QSTEP_retry", BigDecimal.ONE, "NEW", null));

        service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(new org.dromara.quant.strategy.ProtectionSignal("STEP_TP", "STOP_MARKET",
            BigDecimal.ONE, org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("99"), "test", 1)), true);

        verify(gateway).placeProtectionOrder(argThat(request -> "QSTEP_retry".equals(request.clientOrderId())));
        verify(mapper, never()).insert(any(QuantProtectionOrder.class));
        verify(mapper, atLeastOnce()).updateById(same(notSent));
    }

    @Test
    void stepStopNeverMovesBackwards() {
        QuantProtectionOrder local = order();
        local.setPositionSide("LONG");
        local.setProtectionType("STEP_TP");
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(new org.dromara.quant.strategy.ProtectionSignal("STEP_TP", "STOP_MARKET", BigDecimal.ONE,
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("98"), "test")), true);
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway).queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any());
    }

    @Test
    void shortStepStopNeverMovesBackwards() {
        position.setPositionSide("SHORT");
        QuantProtectionOrder local = order();
        local.setPositionSide("SHORT");
        local.setProtectionType("STEP_TP");
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "NEW",
            "BUY", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ZERO, true, false));
        service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(new org.dromara.quant.strategy.ProtectionSignal("STEP_TP", "STOP_MARKET", BigDecimal.ONE,
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("100"), "test")), true);
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway).queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any());
    }

    @Test
    void localStopFailureDoesNotSkipStepProtectionAndKeepsFailureVisible() {
        QuantProtectionOrder unknownLocalStop = order();
        unknownLocalStop.setProtectionType("LOCAL_STOP");
        unknownLocalStop.setStatus("UNKNOWN");
        when(mapper.selectOne(any())).thenReturn(unknownLocalStop).thenReturn(null);
        when(mapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("LOCAL_STOP status unknown")).thenAnswer(call -> new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 56L, call.getArgument(2), "NEW", "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), null));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(56L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));

        assertThrows(IllegalStateException.class, () -> service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(new org.dromara.quant.strategy.ProtectionSignal(
            "LOCAL_STOP", "STOP_MARKET", BigDecimal.ONE, org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("95"), "test"),
            new org.dromara.quant.strategy.ProtectionSignal("STEP_TP", "STOP_MARKET", BigDecimal.ONE, org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT,
                new BigDecimal("99"), "test", 2)), true));

        verify(gateway).placeProtectionOrder(argThat(request -> request.clientOrderId().startsWith("QSTEP_")));
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
    }

    @Test
    void explicitlyAbsentFirstTpDoesNotAbortPositionRecovery() {
        when(mapper.selectOne(any())).thenReturn(order());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());
        assertFalse(service.isFirstTakeProfitFilled(1L, position, BigDecimal.ONE));
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void protectionUsesActualEnvironmentRuleInsteadOfLocalSymbolRule() {
        when(gateway.queryTradingRuleForProtection(any(), any())).thenReturn(new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.1"), BigDecimal.ONE, BigDecimal.ONE,
            BigDecimal.ONE, "TRADING"));
        position.setQuantity(new BigDecimal("11233"));
        when(gateway.placeProtectionOrder(any())).thenAnswer(i -> new ExchangeGateway.ProtectionOrderResult(55L,
            i.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(i -> snapshot(55L, i.getArgument(2), new BigDecimal("5616"), "NEW", null));
        service.syncStrategyProtections(1L, position, position.getQuantity(), List.of(new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "STOP_MARKET", new BigDecimal(
            "0.5"), org.dromara.quant.strategy.ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("99"), "test")), true);
        verify(gateway).placeProtectionOrder(argThat(r -> r.quantity().compareTo(new BigDecimal("5616")) == 0));
        verify(execution, never()).requireSymbol(any());
        verify(gateway, times(1)).queryTradingRuleForProtection(any(), eq("BTCUSDT"));
    }

    @Test
    void absentRetryPersistsNormalizedQuantityBeforeResendingSameId() {
        QuantProtectionOrder local = order();
        local.setStatus("UNKNOWN");
        local.setQuantity(new BigDecimal("1.5"));
        local.setPositionSide("LONG");
        local.setExchangeOrderId(null);
        position.setQuantity(new BigDecimal("2"));
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryTradingRuleForProtection(any(), any())).thenReturn(new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE,
            BigDecimal.ONE, "TRADING"));
        when(mapper.updateById(any(QuantProtectionOrder.class))).thenReturn(1);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException()).thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        when(gateway.placeProtectionOrder(any())).thenAnswer(i -> {
            assertEquals(0, local.getQuantity().compareTo(BigDecimal.ONE));
            verify(mapper, atLeastOnce()).updateById(local);
            throw new IllegalStateException("timeout after submit");
        });
        assertThrows(IllegalStateException.class, () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(gateway).placeProtectionOrder(argThat(r -> r.clientOrderId().equals(local.getClientOrderId()) && r.quantity().compareTo(BigDecimal.ONE) == 0));
        assertEquals("UNKNOWN", local.getStatus());
    }

    @Test
    void definiteRejectionIsNotRecordedAsUnknown() {
        when(gateway.placeProtectionOrder(any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-4023, "step"));
        assertThrows(IllegalStateException.class, () -> service.placeMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(mapper, atLeastOnce()).updateById(argThat((QuantProtectionOrder o) -> "REJECTED".equals(o.getStatus())));
    }

    @Test
    void duplicateClientIdMustConfirmOriginalIntentWithoutAnotherSubmission() {
        when(gateway.placeProtectionOrder(any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ExchangeRequestException("PLACE_PROTECTION_ORDER", 400, -4116,
            "ClientOrderId is duplicated"));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(invocation -> snapshot(55L, invocation.getArgument(2), BigDecimal.ONE, "NEW", null));
        var result = service.placeMarginHardStop(1L, position, new BigDecimal("0.1"), true);
        assertEquals("WORKING", result.getStatus());
        assertEquals(55L, result.getExchangeOrderId());
        verify(gateway, times(1)).placeProtectionOrder(any());
        verify(mapper, times(1)).insert(any(QuantProtectionOrder.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void duplicateSubmissionWithUnconfirmedFieldsMustRemainUnknown(boolean queryFails) {
        when(gateway.placeProtectionOrder(any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ExchangeRequestException("PLACE_PROTECTION_ORDER", 400, -4116,
            "ClientOrderId is duplicated"));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            if (queryFails) {
                throw new IllegalStateException("query timeout");
            }
            return snapshot(55L, invocation.getArgument(2), new BigDecimal("2"), "NEW", null);
        });
        assertThrows(IllegalStateException.class, () -> service.placeMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(mapper, atLeastOnce()).update(argThat((QuantProtectionOrder o) -> "UNKNOWN".equals(o.getStatus())),
            argThat((com.baomidou.mybatisplus.core.conditions.Wrapper<QuantProtectionOrder> wrapper) ->
                wrapper.getSqlSegment().contains("status") && wrapper.getSqlSegment().contains("IN")));
        verify(gateway, times(1)).placeProtectionOrder(any());
    }

    @Test
    void recoveredIntentDuplicateSubmissionMustQuerySameClientId() {
        var local = order();
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException()).thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        when(gateway.placeProtectionOrder(any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ExchangeRequestException("PLACE_PROTECTION_ORDER", 400, -4116,
            "ClientOrderId is duplicated"));
        assertEquals(local, service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        assertEquals("WORKING", local.getStatus());
        verify(gateway, times(1)).placeProtectionOrder(argThat(r -> r.clientOrderId().equals(local.getClientOrderId())));
        verify(mapper, never()).insert(any(QuantProtectionOrder.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"TESTNET", "LIVE"})
    void hardStopUsesSameCalculationAndActualEnvironment(String mode) {
        position.setMargin(new BigDecimal("30")); // 追加保证金不改变冻结杠杆回报率触发价。
        when(execution.toCredential(credential)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", mode));
        when(gateway.placeProtectionOrder(any())).thenAnswer(invocation -> new ExchangeGateway.ProtectionOrderResult(55L,
            invocation.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(invocation -> snapshot(55L, invocation.getArgument(2), BigDecimal.ONE, "NEW", null));
        var result = service.placeMarginHardStop(1L, position, new BigDecimal("0.1"), true);
        assertEquals("WORKING", result.getStatus());
        verify(gateway).placeProtectionOrder(argThat(r -> mode.equals(r.credential().runMode()) && r.live() && r.quantity().compareTo(BigDecimal.ONE) == 0 && r.stopPrice().compareTo(new BigDecimal("99")) == 0));
    }

    @Test
    void partialFinishedFirstProfitCannotEnableStep() {
        when(mapper.selectOne(any())).thenReturn(order());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "QFTP_test", BigDecimal.ONE, "FINISHED", new BigDecimal("0.2")));
        position.setQuantity(new BigDecimal("0.8"));
        assertFalse(service.isFirstTakeProfitFilled(1L, position, BigDecimal.ONE));
    }

    @Test
    void explicitlyAbsentFirstProfitIsMarkedMissingAndKeepsConfirmedExecution() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder local = order();
        local.setProtectionType("FIRST_TP");
        local.setOrderType("TAKE_PROFIT_MARKET");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        local.setCreatedAtEpochMillis(Instant.now().minusSeconds(60).toEpochMilli());
        local.setExecutedQuantity(new BigDecimal("0.15"));
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), isNull(), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());

        assertEquals(0, new BigDecimal("0.15").compareTo(service.firstTakeProfitExecutedQuantity(1L, position)));
        assertEquals(0, new BigDecimal("0.15").compareTo(service.firstTakeProfitExecutedQuantity(1L, position)));

        assertEquals("MISSING", local.getStatus());
        assertEquals(0, new BigDecimal("0.15").compareTo(local.getExecutedQuantity()));
        verify(dispatcher).activeProtectionTicket(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE");
        verify(gateway, times(1)).queryProtectionOrder(any(), isNull(), eq(local.getClientOrderId()), eq("BTCUSDT"), any());
        verify(mapper).updateById(local);
    }

    @Test
    void explicitlyAbsentFirstProfitRemainsUnknownWhileCreateTicketIsActive() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder local = order();
        local.setProtectionType("FIRST_TP");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        local.setCreatedAtEpochMillis(Instant.now().minusSeconds(60).toEpochMilli());
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE"))
            .thenReturn("pending-create-ticket");
        when(gateway.queryProtectionOrder(any(), isNull(), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());

        assertThrows(ProtectionOrderService.ProtectionExecutionPendingException.class,
            () -> service.firstTakeProfitExecutedQuantity(1L, position));

        assertEquals("UNKNOWN", local.getStatus());
        verify(mapper, never()).updateById(any(QuantProtectionOrder.class));
    }

    @Test
    void explicitlyAbsentFirstProfitCannotContinueWhenMissingStateCannotBePersisted() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder local = order();
        local.setProtectionType("FIRST_TP");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        local.setCreatedAtEpochMillis(Instant.now().minusSeconds(60).toEpochMilli());
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), isNull(), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());
        when(mapper.updateById(local)).thenReturn(0);

        assertThrows(IllegalStateException.class, () -> service.firstTakeProfitExecutedQuantity(1L, position));

        verify(mapper).updateById(local);
    }

    @Test
    void firstProfitProgressAccumulatesDistinctOrdersButNotRepeatedQueries() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder one = order();
        one.setClientOrderId("one");
        one.setExecutedQuantity(BigDecimal.ZERO);
        QuantProtectionOrder two = order();
        two.setId(8L);
        two.setClientOrderId("two");
        two.setExchangeOrderId(56L);
        two.setExecutedQuantity(BigDecimal.ZERO);
        when(mapper.selectList(any())).thenReturn(List.of(one, two));
        when(gateway.queryProtectionOrder(any(), eq(55L), any(), any(), any())).thenReturn(snapshot(55L, "one", BigDecimal.ONE, "CANCELED", new BigDecimal("0.2")));
        when(gateway.queryProtectionOrder(any(), eq(56L), any(), any(), any())).thenReturn(snapshot(56L, "two", BigDecimal.ONE, "FINISHED", new BigDecimal("0.3")));
        assertEquals(0, new BigDecimal("0.5").compareTo(service.firstTakeProfitExecutedQuantity(1L, position)));
        assertEquals(0, new BigDecimal("0.5").compareTo(service.firstTakeProfitExecutedQuantity(1L, position)));
    }

    @Test
    void firstProfitSyncReusesItsVerifiedActiveSnapshotInsteadOfQueryingTheSameAlgoTwice() {
        position.setProtectionPolicyVersion(2);
        var existing = scopedStop("FIRST_TP", "101");
        existing.setOrderType("TAKE_PROFIT_MARKET");
        existing.setQuantity(BigDecimal.ONE);
        existing.setExecutedQuantity(BigDecimal.ZERO);
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(existing)));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(existing.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, existing.getClientOrderId(), "NEW",
                "SELL", "BOTH", "TAKE_PROFIT_MARKET", BigDecimal.ONE, new BigDecimal("101"), Instant.now(), BigDecimal.ZERO, true, false));
        when(dispatcher.recoverVerifiedProtection(1L, "BTCUSDT", existing.getClientOrderId(), "PROTECT_CREATE", 55L)).thenReturn(true);

        service.syncStrategyProtections(1L, position, BigDecimal.ONE,
            List.of(new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET", BigDecimal.ONE,
                org.dromara.quant.strategy.ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("101"), "first profit")),
            null, BigDecimal.ZERO, true);

        verify(gateway, times(1)).queryProtectionOrder(any(), eq(55L), eq(existing.getClientOrderId()), eq("BTCUSDT"), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void concurrentFirstProfitChecksShareOneExchangeQuery() throws Exception {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder local = order();
        local.setExecutedQuantity(BigDecimal.ZERO);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        var queryStarted = new java.util.concurrent.CountDownLatch(1);
        var releaseQuery = new java.util.concurrent.CountDownLatch(1);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> {
            queryStarted.countDown();
            assertTrue(releaseQuery.await(3, java.util.concurrent.TimeUnit.SECONDS));
            return snapshot(55L, call.getArgument(2), BigDecimal.ONE, "NEW", BigDecimal.ZERO);
        });

        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> service.firstTakeProfitExecutedQuantity(1L, position));
            assertTrue(queryStarted.await(3, java.util.concurrent.TimeUnit.SECONDS));
            var secondThread = new java.util.concurrent.atomic.AtomicReference<Thread>();
            var secondStarted = new java.util.concurrent.CountDownLatch(1);
            var second = executor.submit(() -> {
                secondThread.set(Thread.currentThread());
                secondStarted.countDown();
                return service.firstTakeProfitExecutedQuantity(1L, position);
            });
            assertTrue(secondStarted.await(3, java.util.concurrent.TimeUnit.SECONDS));
            long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
            while (secondThread.get().getState() != Thread.State.WAITING && System.nanoTime() < waitDeadline) {
                Thread.yield();
            }
            assertEquals(Thread.State.WAITING, secondThread.get().getState());
            releaseQuery.countDown();

            assertEquals(0, BigDecimal.ZERO.compareTo(first.get(3, java.util.concurrent.TimeUnit.SECONDS)));
            assertEquals(0, BigDecimal.ZERO.compareTo(second.get(3, java.util.concurrent.TimeUnit.SECONDS)));
            verify(mapper, times(1)).selectList(any());
            verify(gateway, times(1)).queryProtectionOrder(any(), any(), any(), any(), any());
        } finally {
            releaseQuery.countDown();
            executor.shutdownNow();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"NOT_SENT", "PREPARED", "REJECTED"})
    void firstProfitNeverSentIntentsContributeZeroWithoutExchangeLookup(String status) {
        QuantProtectionOrder local = order();
        local.setStatus(status);
        local.setExchangeOrderId(null);
        local.setExecutedQuantity(BigDecimal.ZERO);
        when(mapper.selectList(any())).thenReturn(List.of(local));

        assertEquals(0, BigDecimal.ZERO.compareTo(service.firstTakeProfitExecutedQuantity(1L, position)));

        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"UNKNOWN", "DISPATCHING", "PENDING"})
    void firstProfitUncertainIntentsWithNullLookupRemainPending(String status) {
        QuantProtectionOrder local = order();
        local.setStatus(status);
        local.setExchangeOrderId(null);
        when(mapper.selectList(any())).thenReturn(List.of(local));

        assertThrows(ProtectionOrderService.ProtectionExecutionPendingException.class,
            () -> service.firstTakeProfitExecutedQuantity(1L, position));

        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void firstTakeProfitFallbackCancelsStaleStepButPreservesHardStop() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder first = order();
        first.setCredentialId(1L);
        first.setProtectionType("FIRST_TP");
        first.setOrderType("TAKE_PROFIT_MARKET");
        first.setPositionCycleKey("cycle");
        first.setPositionSide("LONG");
        first.setStopPrice(new BigDecimal("101"));
        QuantProtectionOrder step = order();
        step.setId(8L);
        step.setExchangeOrderId(56L);
        step.setClientOrderId("QSTEP_test");
        step.setCredentialId(1L);
        step.setProtectionType("STEP_TP");
        step.setPositionCycleKey("cycle");
        step.setPositionSide("LONG");
        step.setStopPrice(new BigDecimal("100"));
        QuantProtectionOrder hard = order();
        hard.setId(9L);
        hard.setExchangeOrderId(57L);
        hard.setClientOrderId("QHARD_test");
        hard.setCredentialId(1L);
        hard.setProtectionType("HARD_STOP");
        hard.setPositionCycleKey("cycle");
        hard.setPositionSide("LONG");
        hard.setStopPrice(new BigDecimal("99"));
        List<QuantProtectionOrder> orders = List.of(first, step, hard);
        java.util.Map<String, String> exchangeStatuses = new java.util.HashMap<>();
        orders.forEach(order -> exchangeStatuses.put(order.getClientOrderId(), "NEW"));
        when(mapper.selectList(any())).thenReturn(orders);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> {
            QuantProtectionOrder local = orders.stream()
                .filter(order -> order.getClientOrderId().equals(call.getArgument(2))).findFirst().orElseThrow();
            String status = exchangeStatuses.get(local.getClientOrderId());
            return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", local.getExchangeOrderId(), local.getClientOrderId(),
                status, "SELL", "BOTH", local.getOrderType(), BigDecimal.ONE, local.getStopPrice(), Instant.now(),
                BigDecimal.ZERO, true, false, null, null);
        });
        doAnswer(call -> {
            ExchangeGateway.CancelProtectionOrderRequest request = call.getArgument(0);
            exchangeStatuses.put(request.clientOrderId(), "CANCELED");
            return null;
        }).when(gateway).cancelProtectionOrder(any());

        assertTrue(service.prepareLocalExit(1L, position, "FIRST_TP"));

        verify(gateway).cancelProtectionOrder(argThat(request -> first.getClientOrderId().equals(request.clientOrderId())));
        verify(gateway).cancelProtectionOrder(argThat(request -> step.getClientOrderId().equals(request.clientOrderId())));
        verify(gateway, never()).cancelProtectionOrder(argThat(request -> hard.getClientOrderId().equals(request.clientOrderId())));
        assertEquals("WORKING", hard.getStatus());
    }

    @Test
    void provenMissingProtectionDoesNotBlockLocalExitWhenNoTicketOrChildExists() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionCycleKey("cycle");
        when(mapper.selectList(any())).thenReturn(List.of(local));
        var orderMapper = mock(org.dromara.quant.order.mapper.QuantOrderMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "orderMapper", orderMapper);
        when(orderMapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());

        assertTrue(service.prepareLocalExit(1L, position, "HARD_STOP"));

        assertEquals("MISSING", local.getStatus());
        assertEquals(BigDecimal.ZERO, local.getExecutedQuantity());
        verify(mapper).update(any(QuantProtectionOrder.class), any());
        verify(gateway).queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any());
        verify(dispatcher, never()).unknown(any());
    }

    @Test
    void provenMissingProtectionKeepsLocalExitBlockedWhileCreateTicketIsUnknown() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionCycleKey("cycle");
        when(mapper.selectList(any())).thenReturn(List.of(local));
        var orderMapper = mock(org.dromara.quant.order.mapper.QuantOrderMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "orderMapper", orderMapper);
        when(orderMapper.selectList(any())).thenReturn(List.of());
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE"))
            .thenReturn("unresolved-create");
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());

        assertFalse(service.prepareLocalExit(1L, position, "HARD_STOP"));

        assertEquals("WORKING", local.getStatus());
        verify(mapper, never()).update(any(QuantProtectionOrder.class), any());
        verify(gateway).queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any());
    }

    @Test
    void provenMissingProtectionKeepsLocalExitBlockedWhileCancelTicketIsUnknown() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionCycleKey("cycle");
        when(mapper.selectList(any())).thenReturn(List.of(local));
        var orderMapper = mock(org.dromara.quant.order.mapper.QuantOrderMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "orderMapper", orderMapper);
        when(orderMapper.selectList(any())).thenReturn(List.of());
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CANCEL"))
            .thenReturn("unresolved-cancel");
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());

        assertFalse(service.prepareLocalExit(1L, position, "HARD_STOP"));

        assertEquals("WORKING", local.getStatus());
        verify(mapper, never()).update(any(QuantProtectionOrder.class), any());
        verify(gateway).queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any());
    }

    @Test
    void provenMissingProtectionKeepsLocalExitBlockedWhenChildJournalExists() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionCycleKey("cycle");
        when(mapper.selectList(any())).thenReturn(List.of(local));
        var orderMapper = mock(org.dromara.quant.order.mapper.QuantOrderMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "orderMapper", orderMapper);
        when(orderMapper.selectList(any())).thenReturn(List.of(new org.dromara.quant.order.domain.QuantOrder()));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());

        assertFalse(service.prepareLocalExit(1L, position, "HARD_STOP"));

        assertEquals("WORKING", local.getStatus());
        verify(mapper, never()).update(any(QuantProtectionOrder.class), any());
        verify(gateway).queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any());
    }

    @Test
    void cancellationTimeoutCannotAuthorizeLocalClose() {
        position.setProtectionCycleKey("cycle");
        when(mapper.selectList(any())).thenReturn(List.of(order()));
        doThrow(new IllegalStateException("timeout")).when(gateway).cancelProtectionOrder(any());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "one", BigDecimal.ONE, "NEW", BigDecimal.ZERO));
        assertFalse(service.quiesceCycleProtections(1L, position));
    }

    @Test
    void terminalPartialFillIsPreservedBeforeLocalSupplement() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder one = order();
        one.setStatus("WORKING");
        one.setPositionSide(position.getPositionSide());
        one.setPositionCycleKey(position.getProtectionCycleKey());
        when(mapper.selectList(any())).thenReturn(List.of(one));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "QFTP_test", BigDecimal.ONE, "CANCELED", new BigDecimal("0.2")));
        assertTrue(service.quiesceCycleProtections(1L, position));
        assertEquals(0, new BigDecimal("0.2").compareTo(one.getExecutedQuantity()));
    }

    @Test
    void finishedAlgoWithActiveChildOrderMustNotAuthorizeLocalFallback() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder triggered = order();
        triggered.setStatus("TRIGGERED");
        when(mapper.selectList(any())).thenReturn(List.of(triggered));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, "one", "FINISHED", "SELL", "BOTH",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ZERO, true, false, 99L, null));
        when(gateway.queryOrder(any(), any(), eq(99L), any())).thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 99L, "child", "SELL", "MARKET", "NEW", BigDecimal.ZERO,
            BigDecimal.ONE, BigDecimal.ZERO, Instant.now()));
        assertThrows(ProtectionOrderService.ProtectionExecutionPendingException.class, () -> service.quiesceCycleProtections(1L, position));
    }

    @Test
    void unknownCancellationAndAbsentOpenListMustRetainCleanup() {
        when(mapper.selectList(any())).thenReturn(List.of(order()));
        doThrow(new IllegalStateException("timeout")).when(gateway).cancelProtectionOrder(any());
        when(gateway.queryProtectionOrders(any(), any())).thenReturn(List.of());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("timeout"));
        assertFalse(service.cancelActiveProtectionOrders(1L, position.getId(), "cycle", true));
        verify(gateway, never()).queryProtectionOrders(any(), any());
    }

    @Test
    void missingLocalProtectionRecoversMatchingUnknownCancelOnlyFromExactTerminalFact() {
        QuantProtectionOrder local = order();
        local.setPositionSide("LONG");
        local.setStatus("MISSING");
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CANCEL")).thenReturn("pending-protection-cancel");
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "pending-protection-cancel", local.getClientOrderId(), 55L)).thenReturn(true);

        assertTrue(service.cancelActiveProtectionOrders(1L, position.getId(), "cycle", true));

        assertEquals("CANCELED", local.getStatus());
        assertEquals(55L, local.getExchangeOrderId());
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "pending-protection-cancel", local.getClientOrderId(), 55L);
    }

    @Test
    void legacyMissingProtectionWithoutCancelTicketStillNeedsExactTerminalProof() {
        var local = order();
        local.setStatus("MISSING");
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(null);

        assertFalse(service.cancelActiveProtectionOrders(1L, 10L, true));

        verify(gateway).queryProtectionOrder(any(), eq(local.getExchangeOrderId()), eq(local.getClientOrderId()), eq("BTCUSDT"), any());
        verify(dispatcher).unknown(any(LiveOrderDispatcher.Ticket.class));
        verify(dispatcher, never()).acknowledged(any(), any());
    }

    @Test
    void blockedCancelDispatchReturnsPendingWithoutSendingBinanceRequest() {
        when(execution.toCredential(credential)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"));
        QuantProtectionOrder local = order();
        when(mapper.selectList(any())).thenReturn(List.of(local));
        doThrow(new LiveOrderDispatcher.DispatchBlockedException("同账户交易对存在未完成交易所操作，订单未发送"))
            .when(dispatcher).begin(eq(1L), eq("BTCUSDT"), anyString(), eq("PROTECT_CANCEL"), eq(local.getClientOrderId()), isNull(), isNull());

        assertFalse(service.cancelActiveProtectionOrders(1L, position.getId(), "cycle", true));

        assertEquals("WORKING", local.getStatus());
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(dispatcher, never()).unknown(any());
    }

    @Test
    void startupRecoversOnlyExactUnfilledProtectionCancelBeforeAllowingStrategy() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setStatus("CANCELED");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "cancel-key", "PROTECT_CANCEL", local.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "cancel-key", local.getClientOrderId(), 55L)).thenReturn(true);

        assertTrue(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        verify(mapper).updateById(local);
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "cancel-key", local.getClientOrderId(), 55L);
        verify(gateway, times(2)).queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any());
    }

    @Test
    void startupRemainsBlockedWhenExactProtectionCancelCannotBeConfirmed() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(
            new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "cancel-key", "PROTECT_CANCEL", local.getClientOrderId(), "UNKNOWN", null));
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("timeout"));

        assertFalse(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
    }

    @Test
    void hardStopReplacementRecoveryReusesConfirmedReplacementAndRetriesOnlyOldCancel() {
        var old = scopedStop("HARD_STOP", "99");
        old.setId(7L);
        old.setClientOrderId("QHARD_old");
        old.setExchangeOrderId(55L);
        old.setStatus("UNKNOWN");
        var replacement = scopedStop("HARD_STOP", "99");
        replacement.setId(8L);
        replacement.setClientOrderId("QHARD_replacement");
        replacement.setExchangeOrderId(66L);
        replacement.setStatus("WORKING");
        when(mapper.selectOne(any())).thenReturn(old);
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(old, replacement)));
        when(gateway.queryProtectionOrder(any(), eq(66L), eq(replacement.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(66L, replacement.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO));
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", old.getClientOrderId(), "PROTECT_CANCEL"))
            .thenReturn("old-cancel-key");
        when(dispatcher.activeProtectionCancels(1L, "BTCUSDT")).thenReturn(List.of(
            new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "old-cancel-key", "PROTECT_CANCEL",
                old.getClientOrderId(), "UNKNOWN", 55L)));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(old.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, old.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO),
                snapshot(55L, old.getClientOrderId(), BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "old-cancel-key", old.getClientOrderId(), 55L))
            .thenReturn(true);

        QuantProtectionOrder result = service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);

        assertSame(replacement, result);
        assertEquals("CANCELED", old.getStatus());
        assertEquals("WORKING", replacement.getStatus());
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway).cancelProtectionOrder(argThat(request -> Long.valueOf(55L).equals(request.orderId())
            && old.getClientOrderId().equals(request.clientOrderId())));
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "old-cancel-key", old.getClientOrderId(), 55L);
    }

    @Test
    void hardStopReplacementKeepsDispatchBlockedWhenOldAlgoIsPartiallyFilled() {
        var old = scopedStop("HARD_STOP", "99");
        old.setId(7L);
        old.setClientOrderId("QHARD_old");
        old.setExchangeOrderId(55L);
        old.setStatus("UNKNOWN");
        var replacement = scopedStop("HARD_STOP", "99");
        replacement.setId(8L);
        replacement.setClientOrderId("QHARD_replacement");
        replacement.setExchangeOrderId(66L);
        replacement.setStatus("WORKING");
        when(mapper.selectOne(any())).thenReturn(old);
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(old, replacement)));
        when(gateway.queryProtectionOrder(any(), eq(66L), eq(replacement.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(66L, replacement.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO));
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", old.getClientOrderId(), "PROTECT_CANCEL"))
            .thenReturn("old-cancel-key");
        when(dispatcher.activeProtectionCancels(1L, "BTCUSDT")).thenReturn(List.of(
            new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "old-cancel-key", "PROTECT_CANCEL",
                old.getClientOrderId(), "UNKNOWN", 55L)));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(old.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, old.getClientOrderId(), BigDecimal.ONE, "PARTIALLY_FILLED", new BigDecimal("0.2")),
                snapshot(55L, old.getClientOrderId(), BigDecimal.ONE, "PARTIALLY_FILLED", new BigDecimal("0.2")));

        assertThrows(IllegalStateException.class,
            () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        assertEquals("UNKNOWN", old.getStatus());
        assertEquals("WORKING", replacement.getStatus());
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
    }

    @Test
    void unresolvedCancelDoesNotRetryOrReleaseWhenActiveAlgoIdentityDiffers() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "cancel-identity-mismatch",
            "PROTECT_CANCEL", local.getClientOrderId(), "UNKNOWN", 55L);
        when(mapper.selectOne(any())).thenReturn(local);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        var mismatchedActive = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L,
            local.getClientOrderId(), "NEW", "SELL", "BOTH", "STOP_MARKET",
            new BigDecimal("2"), local.getStopPrice(), Instant.now(), BigDecimal.ZERO,
            true, false, null, null);
        var mismatchedTerminal = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L,
            local.getClientOrderId(), "CANCELED", "SELL", "BOTH", "STOP_MARKET",
            new BigDecimal("2"), local.getStopPrice(), Instant.now(), BigDecimal.ZERO,
            true, false, null, null);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(mismatchedActive, mismatchedTerminal);

        assertFalse(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        assertEquals("UNKNOWN", local.getStatus());
        verify(gateway, never()).cancelProtectionOrder(any());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
    }

    @Test
    void unresolvedCancelRetriesSameExactOrderOnlyAfterExchangeConfirmsItIsStillWorking() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setStatus("WORKING");
        when(mapper.selectOne(any())).thenReturn(local);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(
            new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "cancel-key", "PROTECT_CANCEL", local.getClientOrderId(), "UNKNOWN", null));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO),
                snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "cancel-key", local.getClientOrderId(), 55L)).thenReturn(true);

        assertEquals(1, service.recoverUnresolvedProtectionDispatches(1L, "BTCUSDT"));

        var request = org.mockito.ArgumentCaptor.forClass(ExchangeGateway.CancelProtectionOrderRequest.class);
        verify(gateway).cancelProtectionOrder(request.capture());
        assertEquals(55L, request.getValue().orderId());
        assertEquals(local.getClientOrderId(), request.getValue().clientOrderId());
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "cancel-key", local.getClientOrderId(), 55L);
    }


    @Test
    void accountProtectionRecoveryContinuesAfterOneSymbolLookupThrows() {
        var first = new LiveOrderDispatcher.ActiveDispatch(1L, "AAAUSDT", "create-key", "PROTECT_CREATE", "algo-create", "UNKNOWN", null);
        var second = new LiveOrderDispatcher.ActiveDispatch(1L, "BBBUSDT", "cancel-key", "PROTECT_CANCEL", "algo-cancel", "UNKNOWN", null);
        when(dispatcher.activeProtectionDispatches(1L, null)).thenReturn(List.of(first, second));
        when(mapper.selectOne(any())).thenThrow(new IllegalStateException("simulated local lookup failure")).thenReturn(null);

        assertEquals(0, service.recoverUnresolvedProtectionDispatches(1L, null));

        verify(mapper, times(2)).selectOne(any());
    }


    @Test
    void accountProtectionCancelRecoveryContinuesAfterOneSymbolLookupThrows() {
        var first = new LiveOrderDispatcher.ActiveDispatch(1L, "AAAUSDT", "cancel-key-a", "PROTECT_CANCEL", "algo-a", "UNKNOWN", null);
        var second = new LiveOrderDispatcher.ActiveDispatch(1L, "BBBUSDT", "cancel-key-b", "PROTECT_CANCEL", "algo-b", "UNKNOWN", null);
        when(dispatcher.activeProtectionCancels(1L, null)).thenReturn(List.of(first, second));
        when(mapper.selectOne(any())).thenThrow(new IllegalStateException("simulated local lookup failure")).thenReturn(null);

        assertEquals(0, service.recoverUnresolvedProtectionCancels(1L, null));

        verify(mapper, times(2)).selectOne(any());
    }

    @Test
    void startupRecoversExactProtectionCreateTicketAfterPersistingExchangeOrder() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", 55L);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active, (LiveOrderDispatcher.ActiveDispatch) null);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        when(dispatcher.recoverVerifiedProtection(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE", 55L)).thenReturn(true);

        assertTrue(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        assertEquals("WORKING", local.getStatus());
        verify(dispatcher).recoverVerifiedProtection(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE", 55L);
    }

    @Test
    void startupRecoveryConfirmsThePersistentProtectionTargetBeforeReturningSuccess() {
        var fixture = targetFixture();
        var local = order();
        local.setId(8L);
        local.setCredentialId(1L);
        local.setPositionId(fixture.position().getId());
        local.setPositionCycleKey(fixture.position().getProtectionCycleKey());
        local.setPositionSide(fixture.position().getPositionSide());
        local.setSymbol(fixture.position().getSymbol());
        local.setProtectionType("HARD_STOP");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(55L);
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE",
            local.getClientOrderId(), "UNKNOWN", 55L);
        try (var lease = fixture.coordinator().acquire(1L, fixture.position(), "HARD_STOP")) {
            lease.prepare(local, 0, null, ignored -> { });
        }
        var serviceWithTargets = new ProtectionOrderService(gateway, mapper, execution, fixture.coordinator());
        serviceWithTargets.setLiveOrderDispatcher(dispatcher);
        serviceWithTargets.setQuantPositionMapper(positionMapper);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active, (LiveOrderDispatcher.ActiveDispatch) null);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO));
        when(dispatcher.recoverVerifiedProtection(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE", 55L)).thenReturn(true);

        assertTrue(serviceWithTargets.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        try (var lease = fixture.coordinator().acquire(1L, fixture.position(), "HARD_STOP")) {
            assertEquals(8L, lease.state().currentOrderId());
            assertNull(lease.state().pendingOrderId());
            assertNull(lease.state().previousOrderId());
        }
        assertEquals("WORKING", local.getStatus());
        verify(gateway, never()).placeProtectionOrder(any());
        verify(dispatcher).recoverVerifiedProtection(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE", 55L);
    }

    @Test
    void startupRecoveryKeepsTicketAndPendingWhenLocalConfirmationWriteFailsThenConverges() {
        var fixture = targetFixture();
        var firstRead = order();
        firstRead.setId(8L);
        firstRead.setCredentialId(1L);
        firstRead.setPositionId(fixture.position().getId());
        firstRead.setPositionCycleKey(fixture.position().getProtectionCycleKey());
        firstRead.setPositionSide(fixture.position().getPositionSide());
        firstRead.setSymbol(fixture.position().getSymbol());
        firstRead.setProtectionType("HARD_STOP");
        firstRead.setStatus("UNKNOWN");
        var secondRead = order();
        secondRead.setId(8L);
        secondRead.setCredentialId(1L);
        secondRead.setPositionId(fixture.position().getId());
        secondRead.setPositionCycleKey(fixture.position().getProtectionCycleKey());
        secondRead.setPositionSide(fixture.position().getPositionSide());
        secondRead.setSymbol(fixture.position().getSymbol());
        secondRead.setProtectionType("HARD_STOP");
        secondRead.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE",
            firstRead.getClientOrderId(), "UNKNOWN", 55L);
        try (var lease = fixture.coordinator().acquire(1L, fixture.position(), "HARD_STOP")) {
            lease.prepare(firstRead, 0, null, ignored -> { });
        }
        var serviceWithTargets = new ProtectionOrderService(gateway, mapper, execution, fixture.coordinator());
        serviceWithTargets.setLiveOrderDispatcher(dispatcher);
        serviceWithTargets.setQuantPositionMapper(positionMapper);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active, active, (LiveOrderDispatcher.ActiveDispatch) null);
        when(mapper.selectOne(any())).thenReturn(firstRead, secondRead);
        when(mapper.updateById(any(QuantProtectionOrder.class))).thenReturn(0, 1);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(firstRead.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, firstRead.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO));
        when(dispatcher.recoverVerifiedProtection(1L, "BTCUSDT", firstRead.getClientOrderId(), "PROTECT_CREATE", 55L)).thenReturn(true);

        assertFalse(serviceWithTargets.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));
        try (var lease = fixture.coordinator().acquire(1L, fixture.position(), "HARD_STOP")) {
            assertNull(lease.state().currentOrderId());
            assertEquals(8L, lease.state().pendingOrderId());
        }
        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());

        assertTrue(serviceWithTargets.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));
        try (var lease = fixture.coordinator().acquire(1L, fixture.position(), "HARD_STOP")) {
            assertEquals(8L, lease.state().currentOrderId());
            assertNull(lease.state().pendingOrderId());
        }
        verify(dispatcher).recoverVerifiedProtection(1L, "BTCUSDT", firstRead.getClientOrderId(), "PROTECT_CREATE", 55L);
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void startupRecoveryKeepsTerminalProtectionTicketAndPendingWhenLocalWriteFailsThenClearsBoth() {
        var fixture = targetFixture();
        var firstRead = order();
        firstRead.setId(8L);
        firstRead.setCredentialId(1L);
        firstRead.setPositionId(fixture.position().getId());
        firstRead.setPositionCycleKey(fixture.position().getProtectionCycleKey());
        firstRead.setPositionSide(fixture.position().getPositionSide());
        firstRead.setSymbol(fixture.position().getSymbol());
        firstRead.setProtectionType("HARD_STOP");
        firstRead.setStatus("UNKNOWN");
        var secondRead = order();
        secondRead.setId(8L);
        secondRead.setCredentialId(1L);
        secondRead.setPositionId(fixture.position().getId());
        secondRead.setPositionCycleKey(fixture.position().getProtectionCycleKey());
        secondRead.setPositionSide(fixture.position().getPositionSide());
        secondRead.setSymbol(fixture.position().getSymbol());
        secondRead.setProtectionType("HARD_STOP");
        secondRead.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE",
            firstRead.getClientOrderId(), "UNKNOWN", 55L);
        try (var lease = fixture.coordinator().acquire(1L, fixture.position(), "HARD_STOP")) {
            lease.prepare(firstRead, 0, null, ignored -> { });
        }
        var serviceWithTargets = new ProtectionOrderService(gateway, mapper, execution, fixture.coordinator());
        serviceWithTargets.setLiveOrderDispatcher(dispatcher);
        serviceWithTargets.setQuantPositionMapper(positionMapper);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active, active, (LiveOrderDispatcher.ActiveDispatch) null);
        when(mapper.selectOne(any())).thenReturn(firstRead, secondRead);
        when(mapper.updateById(any(QuantProtectionOrder.class))).thenReturn(0, 1);
        var canceled = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, firstRead.getClientOrderId(), "CANCELED",
            "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ZERO, null, false);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(firstRead.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(canceled, canceled);
        when(dispatcher.recoverVerifiedProtection(1L, "BTCUSDT", firstRead.getClientOrderId(), "PROTECT_CREATE", 55L)).thenReturn(true);

        assertFalse(serviceWithTargets.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));
        try (var lease = fixture.coordinator().acquire(1L, fixture.position(), "HARD_STOP")) {
            assertNull(lease.state().currentOrderId());
            assertEquals(8L, lease.state().pendingOrderId());
        }
        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());

        assertTrue(serviceWithTargets.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));
        try (var lease = fixture.coordinator().acquire(1L, fixture.position(), "HARD_STOP")) {
            assertNull(lease.state().currentOrderId());
            assertNull(lease.state().pendingOrderId());
            assertNull(lease.state().previousOrderId());
        }
        verify(dispatcher).recoverVerifiedProtection(1L, "BTCUSDT", firstRead.getClientOrderId(), "PROTECT_CREATE", 55L);
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void startupRecoveryRetriesDispatchTicketReleaseAfterTerminalTargetWasAlreadyCleared() {
        var fixture = targetFixture();
        var local = order();
        local.setId(8L);
        local.setCredentialId(1L);
        local.setPositionId(fixture.position().getId());
        local.setPositionCycleKey(fixture.position().getProtectionCycleKey());
        local.setPositionSide(fixture.position().getPositionSide());
        local.setSymbol(fixture.position().getSymbol());
        local.setProtectionType("HARD_STOP");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(55L);
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE",
            local.getClientOrderId(), "UNKNOWN", 55L);
        try (var lease = fixture.coordinator().acquire(1L, fixture.position(), "HARD_STOP")) {
            lease.prepare(local, 0, null, ignored -> { });
        }
        var serviceWithTargets = new ProtectionOrderService(gateway, mapper, execution, fixture.coordinator());
        serviceWithTargets.setLiveOrderDispatcher(dispatcher);
        serviceWithTargets.setQuantPositionMapper(positionMapper);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active, active, active, null);
        when(mapper.selectOne(any())).thenReturn(local);
        when(mapper.updateById(any(QuantProtectionOrder.class))).thenReturn(1);
        var canceled = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "CANCELED",
            "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ZERO, null, false);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any())).thenReturn(canceled);
        when(dispatcher.recoverVerifiedProtection(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE", 55L))
            .thenThrow(new IllegalStateException("dispatch ticket release transaction failed"))
            .thenReturn(true);

        assertFalse(serviceWithTargets.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));
        try (var lease = fixture.coordinator().acquire(1L, fixture.position(), "HARD_STOP")) {
            assertNull(lease.state().currentOrderId());
            assertNull(lease.state().pendingOrderId());
            assertNull(lease.state().previousOrderId());
        }
        verify(dispatcher, times(1)).recoverVerifiedProtection(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE", 55L);

        assertTrue(serviceWithTargets.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));
        try (var lease = fixture.coordinator().acquire(1L, fixture.position(), "HARD_STOP")) {
            assertNull(lease.state().currentOrderId());
            assertNull(lease.state().pendingOrderId());
            assertNull(lease.state().previousOrderId());
        }
        verify(dispatcher, times(2)).recoverVerifiedProtection(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE", 55L);
        verify(gateway, times(2)).queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void privateStreamRecoveryChecksActiveProtectionCreateTicket() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", 55L);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active, (LiveOrderDispatcher.ActiveDispatch) null);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        when(dispatcher.recoverVerifiedProtection(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE", 55L)).thenReturn(true);

        assertEquals(1, service.recoverUnresolvedProtectionDispatches(1L, "BTCUSDT"));

        verify(dispatcher).recoverVerifiedProtection(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE", 55L);
    }

    @Test
    void startupKeepsProtectionCreateTicketBlockedWhenLocalClientAlgoIdDiffers() {
        QuantProtectionOrder local = order();
        local.setClientOrderId("QHARD_other");
        local.setStatus("UNKNOWN");
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(
            new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", "QHARD_expected", "UNKNOWN", 55L));
        when(mapper.selectOne(any())).thenReturn(local);

        assertFalse(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
    }

    @Test
    void startupKeepsProtectionCreateTicketBlockedWhenExactLocalIntentIsMissing() {
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", "QHARD_missing", "UNKNOWN", 55L);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(null);

        assertFalse(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
    }

    @Test
    void startupKeepsProtectionCreateTicketBlockedWhenExactOrderCannotBeConfirmed() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setStatus("UNKNOWN");
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(
            new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", 55L));
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("timeout"));

        assertFalse(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
    }

    @Test
    void startupDoesNotReleaseTerminalCreateTicketWhenLocalFactPersistenceFails() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setStatus("UNKNOWN");
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(
            new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", 55L));
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        when(mapper.updateById(local)).thenReturn(0);

        assertFalse(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
    }

    @Test
    void firstProfitReplacementWaitsForOldFillReconciliation() {
        QuantProtectionOrder old = order();
        old.setProtectionType("FIRST_TP");
        old.setPositionSide("LONG");
        when(mapper.selectOne(any())).thenReturn(old);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, old.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO), snapshot(55L,
            old.getClientOrderId(), BigDecimal.ONE, "CANCELED", new BigDecimal("0.2")));
        assertThrows(ProtectionOrderService.ProtectionExecutionPendingException.class, () -> service.syncStrategyProtections(1L, position, BigDecimal.ONE,
            List.of(new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "STOP_MARKET", new BigDecimal("0.5"),
                org.dromara.quant.strategy.ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("99"), "test")), true));
        verify(gateway, never()).placeProtectionOrder(any());
        assertEquals(0, new BigDecimal("0.2").compareTo(old.getExecutedQuantity()));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"LIVE", "TESTNET"})
    void confirmedHardStopCoversIdenticalLocalMirror(String mode) {
        when(execution.toCredential(credential)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", mode));
        var hard = scopedStop("HARD_STOP", "99");
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(hard)));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, hard.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO));

        service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(stopSignal("LOCAL_STOP", "99")), true);

        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway).queryProtectionOrder(any(), eq(55L), eq(hard.getClientOrderId()), eq("BTCUSDT"), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"LONG", "SHORT"})
    void confirmedStepReplacesWeakerStopsAndIsReusedForHardStop(String direction) {
        position.setPositionSide(direction);
        var step = scopedStop("STEP_TP", "100");
        step.setStepIndex(1);
        var hard = scopedStop("HARD_STOP", "LONG".equals(direction) ? "99" : "101");
        hard.setId(9L);
        hard.setExchangeOrderId(56L);
        hard.setClientOrderId("QHARD_old");
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, "WORKING".equals(hard.getStatus()) ? List.of(step, hard) : List.of(step)));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> {
            var local = Long.valueOf(55L).equals(call.getArgument(1)) ? step : hard;
            return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", local.getExchangeOrderId(), local.getClientOrderId(),
                "CANCELED".equals(local.getStatus()) ? "CANCELED" : "NEW", "SHORT".equals(direction) ? "BUY" : "SELL", "BOTH", "STOP_MARKET",
                BigDecimal.ONE, local.getStopPrice(), Instant.now(), BigDecimal.ZERO, true, false);
        });
        doAnswer(call -> {
            hard.setStatus("CANCELED");
            return null;
        }).when(gateway).cancelProtectionOrder(any());

        service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(stopSignal("STEP_TP", "100")), true);
        assertSame(step, service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        verify(gateway).cancelProtectionOrder(argThat(request -> hard.getClientOrderId().equals(request.clientOrderId())));
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void unknownCoverCannotRemoveExistingHardStop() {
        var step = scopedStop("STEP_TP", "100");
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(step)));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(null);

        assertThrows(IllegalStateException.class, () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        verify(gateway).queryProtectionOrder(any(), eq(55L), eq(step.getClientOrderId()), eq("BTCUSDT"), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"cycle", "direction", "quantity", "price", "account", "position", "symbol"})
    void differentScopeOrInsufficientProtectionCannotCoverHardStop(String mismatch) {
        var step = scopedStop("STEP_TP", "100");
        switch (mismatch) {
            case "cycle" -> step.setPositionCycleKey("old-cycle");
            case "direction" -> step.setPositionSide("SHORT");
            case "quantity" -> step.setQuantity(new BigDecimal("0.5"));
            case "price" -> step.setStopPrice(new BigDecimal("98"));
            case "account" -> step.setCredentialId(2L);
            case "position" -> step.setPositionId(20L);
            case "symbol" -> step.setSymbol("ETHUSDT");
        }
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(step)));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), any(), any())).thenAnswer(call -> snapshot(66L, call.getArgument(2), BigDecimal.ONE, "NEW", BigDecimal.ZERO));

        assertNotSame(step, service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        verify(gateway).placeProtectionOrder(any());
        verify(gateway).queryProtectionOrder(any(), eq(66L), anyString(), eq("BTCUSDT"), any());
    }

    @Test
    void reusedStepCannotBeRemovedWithoutReplacementProtection() {
        var step = scopedStop("STEP_TP", "100");
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(step)));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 55L, step.getClientOrderId(), "NEW", "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE,
            new BigDecimal("100"), Instant.now(), BigDecimal.ZERO, true, false));

        assertSame(step, service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        assertThrows(IllegalStateException.class, () -> service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(), true));

        verify(gateway).queryProtectionOrder(any(), eq(55L), eq(step.getClientOrderId()), eq("BTCUSDT"), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void failedStepConfirmationKeepsExistingHardStop() {
        var hard = scopedStop("HARD_STOP", "99");
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(hard)));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), any(), any())).thenReturn(null);

        assertThrows(IllegalStateException.class, () -> service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(stopSignal("STEP_TP", "100")), true));

        verify(gateway).queryProtectionOrder(any(), eq(66L), anyString(), eq("BTCUSDT"), any());
        assertEquals("WORKING", hard.getStatus());
    }

    @Test
    void firstProfitRemainsIndependentOfFullPositionStop() {
        var hard = scopedStop("HARD_STOP", "99");
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(hard)));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), any(), any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 66L, call.getArgument(2), "NEW", "SELL", "BOTH", "TAKE_PROFIT_MARKET", new BigDecimal("0.5"), new BigDecimal("101"), Instant.now(), BigDecimal.ZERO, true, false));
        var first = new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET", new BigDecimal("0.5"),
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("101"), "first profit");

        service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(first), true);

        verify(gateway).placeProtectionOrder(argThat(request -> "TAKE_PROFIT_MARKET".equals(request.orderType()) && new BigDecimal("0.5").compareTo(request.quantity()) == 0));
        verify(gateway).queryProtectionOrder(any(), eq(66L), anyString(), eq("BTCUSDT"), any());
    }

    @Test
    void entryCleanupDoesNotCancelProtectionWhileEitherSideIsOpen() {
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of(new ExchangeGateway.PositionSnapshot(
            "BTCUSDT", "SHORT", BigDecimal.ONE, new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, null, BigDecimal.TEN, 10, null, null)));
        Boolean ready = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "prepareEntryProtectionCleanup", 1L, "BTCUSDT", true);
        assertFalse(ready);
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
    }

    @Test
    void entryCleanupPreservesManualOrdersButBlocksUnownedSystemIds() {
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(mapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), any())).thenReturn(List.of(snapshot(55L, "manual-order", BigDecimal.ONE, "NEW", BigDecimal.ZERO)));
        assertEquals(Boolean.TRUE, org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "prepareEntryProtectionCleanup", 1L, "BTCUSDT", true));
        when(gateway.queryProtectionOrders(any(), any())).thenReturn(List.of(snapshot(55L, "QHARD_unowned", BigDecimal.ONE, "NEW", BigDecimal.ZERO)));
        assertEquals(Boolean.FALSE, org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "prepareEntryProtectionCleanup", 1L, "BTCUSDT", true));
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
    }

    @Test
    void localFirstProfitFallbackRetainsWorkingStops() {
        var hard = scopedStop("HARD_STOP", "99");
        when(mapper.selectList(any())).thenReturn(List.of(hard));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, hard.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO));
        assertEquals(Boolean.TRUE, org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "prepareLocalExit", 1L, position, "FIRST_TP"));
        verify(gateway).queryProtectionOrder(any(), eq(55L), eq(hard.getClientOrderId()), eq("BTCUSDT"), any());
    }

    @Test
    void localHardStopFallbackCancelsOnlyItsMatchingExchangeProtection() {
        var hard = scopedStop("HARD_STOP", "99");
        var first = scopedStop("FIRST_TP", "101");
        when(mapper.selectList(any())).thenReturn(List.of(hard, first));
        when(gateway.queryProtectionOrder(any(), any(), eq(hard.getClientOrderId()), any(), any())).thenReturn(
            snapshot(55L, hard.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO),
            snapshot(55L, hard.getClientOrderId(), BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        when(gateway.queryProtectionOrder(any(), any(), eq(first.getClientOrderId()), any(), any())).thenReturn(
            snapshot(56L, first.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO));

        assertTrue(service.prepareLocalExit(1L, position, "HARD_STOP"));

        verify(gateway).cancelProtectionOrder(argThat(request -> hard.getClientOrderId().equals(request.clientOrderId())));
        verify(gateway, never()).cancelProtectionOrder(argThat(request -> first.getClientOrderId().equals(request.clientOrderId())));
    }

    @Test
    void localStepTakeProfitFallbackCancelsStepOrderAndRetainsHardStop() {
        var hard = scopedStop("HARD_STOP", "99");
        var step = scopedStop("STEP_TP", "101");
        when(mapper.selectList(any())).thenReturn(List.of(hard, step));
        when(gateway.queryProtectionOrder(any(), any(), eq(hard.getClientOrderId()), any(), any())).thenReturn(
            snapshot(55L, hard.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO));
        when(gateway.queryProtectionOrder(any(), any(), eq(step.getClientOrderId()), any(), any())).thenReturn(
            snapshot(56L, step.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO),
            snapshot(56L, step.getClientOrderId(), BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));

        assertTrue(service.prepareLocalExit(1L, position, "STEP_TP"));

        verify(gateway).cancelProtectionOrder(argThat(request -> step.getClientOrderId().equals(request.clientOrderId())));
        verify(gateway, never()).cancelProtectionOrder(argThat(request -> hard.getClientOrderId().equals(request.clientOrderId())));
    }

    @Test
    void entryCleanupStopsBeforeReadingProtectionsWhenCrossNodeGateIsOccupied() {
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(null);
        when(dispatcher.tryAcquireEntryProtectionCleanup(1L, "BTCUSDT")).thenReturn(null);

        assertFalse(service.prepareEntryProtectionCleanup(1L, "BTCUSDT", true));

        verify(gateway, never()).queryProtectionOrders(any(), eq("BTCUSDT"));
        verify(gateway, never()).cancelProtectionOrder(any());
        verify(cleanupLease, never()).complete();
    }

    @Test
    void entryCleanupRechecksFlatnessAfterAcquiringCrossNodeGate() {
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of(),
            List.of(positionSnapshot(BigDecimal.ONE, "LONG")));
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(null);

        assertFalse(service.prepareEntryProtectionCleanup(1L, "BTCUSDT", true));

        verify(gateway, times(2)).queryPositions(any(), eq("BTCUSDT"));
        verify(gateway, never()).queryProtectionOrders(any(), eq("BTCUSDT"));
        verify(gateway, never()).cancelProtectionOrder(any());
        verify(cleanupLease, never()).complete();
    }

    @Test
    void entryCleanupDoesNotTreatImportedManualLedgerAsSystemOwnership() {
        var manual = order();
        manual.setProtectionType("EXCHANGE_CONDITIONAL");
        manual.setClientOrderId("manual-order");
        when(mapper.selectList(any())).thenReturn(List.of(manual));
        when(gateway.queryPositions(any(), any())).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), any())).thenReturn(List.of(snapshot(55L, "manual-order", BigDecimal.ONE, "NEW", BigDecimal.ZERO)));
        assertEquals(Boolean.TRUE, org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "prepareEntryProtectionCleanup", 1L, "BTCUSDT", true));
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
    }

    @Test
    void unifiedPolicyNeverReplacesHardStopWithStep() {
        var step = scopedStop("STEP_TP", "100");
        position.setProtectionPolicyVersion(2);
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(step)));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), any(), any())).thenAnswer(call -> snapshot(66L, call.getArgument(2), BigDecimal.ONE, "NEW", BigDecimal.ZERO));
        var hard = service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);
        assertEquals("HARD_STOP", hard.getProtectionType());
        verify(gateway).placeProtectionOrder(any());
        verify(gateway).queryProtectionOrder(any(), eq(66L), anyString(), eq("BTCUSDT"), any());
    }

    @Test
    void localExitWaitsForProtectionChildTerminalWithoutCancelingStops() {
        var hard = scopedStop("HARD_STOP", "99");
        when(mapper.selectList(any())).thenReturn(List.of(hard));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 55L, hard.getClientOrderId(), "TRIGGERED", "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE,
            new BigDecimal("99"), Instant.now(), BigDecimal.ZERO, true, false, 777L, null));
        when(gateway.queryOrder(any(), any(), eq(777L), any())).thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 777L,
            "child", "SELL", "MARKET", "PARTIALLY_FILLED", BigDecimal.ZERO, BigDecimal.ONE, new BigDecimal("0.2"), Instant.now()));
        assertEquals(Boolean.FALSE, org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "prepareLocalExit", 1L, position, "HARD_STOP"));
        verify(gateway).queryProtectionOrder(any(), eq(55L), eq(hard.getClientOrderId()), eq("BTCUSDT"), any());
    }

    @Test
    void hardStopReplacementDoesNotRecordTriggeredOldAlgoAsCanceled() {
        var old = scopedStop("HARD_STOP", "99");
        old.setClientOrderId("QHARD_old");
        old.setQuantity(BigDecimal.ONE);
        old.setExchangeOrderId(55L);
        when(mapper.selectOne(any())).thenReturn(old);
        when(mapper.selectList(any())).thenAnswer(call -> {
            var query = call.<com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<QuantProtectionOrder>>getArgument(0);
            if (query.getParamNameValuePairs().values().contains("NOT_SENT")) {
                return List.of();
            }
            return "CANCELED".equals(old.getStatus()) ? List.of() : List.of(old);
        });
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(
            List.of(positionSnapshot(new BigDecimal("0.8"), "LONG")),
            List.of(positionSnapshot(new BigDecimal("0.8"), "LONG")));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(old.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, old.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO),
                new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, old.getClientOrderId(), "FINISHED",
                    "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ONE,
                    true, false, 99L, new BigDecimal("98"), Instant.now(), Instant.now()));
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(99L), isNull()))
            .thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 99L, old.getClientOrderId(), "SELL", "MARKET", "FILLED",
                null, BigDecimal.ONE, BigDecimal.ONE, Instant.now(), new BigDecimal("98"), "BOTH", true, Instant.now(), false));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), eq("BTCUSDT"), any()))
            .thenAnswer(call -> snapshot(66L, call.getArgument(2), new BigDecimal("0.8"), "NEW", BigDecimal.ZERO));

        assertThrows(IllegalStateException.class,
            () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        assertEquals("WORKING", old.getStatus());
        verify(gateway).cancelProtectionOrder(any());
        verify(dispatcher).unknown(any(LiveOrderDispatcher.Ticket.class));
        verify(dispatcher, never()).acknowledged(any(LiveOrderDispatcher.Ticket.class), any());
    }

    @Test
    void canceledAlgoWithChildOrderIdIsNotAcceptedAsAnUnfilledCancellation() {
        var local = scopedStop("HARD_STOP", "99");
        local.setCredentialId(1L);
        local.setStatus("WORKING");
        ExchangeGateway.ProtectionOrderSnapshot canceledWithChild = new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 55L, local.getClientOrderId(), "CANCELED", "SELL", "BOTH", "STOP_MARKET",
            BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ZERO, true, false,
            99L, new BigDecimal("98"), Instant.now(), Instant.now());
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(canceledWithChild, canceledWithChild);

        assertFalse(service.cancelActiveProtectionOrders(1L, 10L, "current-cycle", true));

        assertEquals("WORKING", local.getStatus());
        verify(dispatcher, never()).acknowledged(any(), any());
        verify(dispatcher).unknown(any(LiveOrderDispatcher.Ticket.class));
    }

    @Test
    void cancelRaceWithFinishedAlgoKeepsDispatchUnknownInsteadOfRecordingCancellation() {
        var local = scopedStop("HARD_STOP", "99");
        local.setCredentialId(1L);
        local.setStatus("WORKING");
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED",
                "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ONE,
                true, false, 99L, new BigDecimal("98"), Instant.now(), Instant.now()));
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(99L), isNull()))
            .thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 99L, local.getClientOrderId(), "SELL", "MARKET", "FILLED",
                null, BigDecimal.ONE, BigDecimal.ONE, Instant.now(), new BigDecimal("98"), "BOTH", true, Instant.now(), false));

        assertFalse(service.cancelStrategyProtection(1L, position, "HARD_STOP"));

        assertEquals("FINISHED", local.getStatus());
        verify(gateway).cancelProtectionOrder(any());
        verify(dispatcher).acknowledged(any(LiveOrderDispatcher.Ticket.class), eq(55L));
        verify(dispatcher, never()).unknown(any(LiveOrderDispatcher.Ticket.class));
    }

    @Test
    void runtimeCancelThatRecoversTriggeredPartialFillDoesNotContinueWithOldPositionSnapshot() {
        var local = scopedStop("HARD_STOP", "99");
        local.setCredentialId(1L);
        local.setStatus("WORKING");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "cancel-race-runtime", "PROTECT_CANCEL",
            local.getClientOrderId(), "UNKNOWN", 55L);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(mapper.selectOne(any())).thenReturn(local);
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CANCEL"))
            .thenReturn("cancel-race-runtime");
        when(dispatcher.activeProtectionCancels(1L, "BTCUSDT")).thenReturn(List.of(active));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO),
                new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED",
                    "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(),
                    new BigDecimal("0.2"), true, false, 99L, new BigDecimal("98"), Instant.now(), Instant.now()));
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(99L), isNull()))
            .thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 99L, local.getClientOrderId(), "SELL", "MARKET", "CANCELED",
                null, BigDecimal.ONE, new BigDecimal("0.2"), Instant.now(), new BigDecimal("98"), "BOTH", true, Instant.now(), false));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "cancel-race-runtime", local.getClientOrderId(), 55L))
            .thenReturn(true);

        assertFalse(service.cancelActiveProtectionOrders(1L, 10L, "current-cycle", true));

        assertEquals("PARTIALLY_FILLED", local.getStatus());
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "cancel-race-runtime", local.getClientOrderId(), 55L);
        verify(dispatcher, never()).unknown(any());
    }

    @Test
    void unresolvedCancelThatTriggersDuringRetryPersistsPartialChildBeforeReleasingDispatch() {
        var local = scopedStop("HARD_STOP", "99");
        local.setCredentialId(1L);
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "cancel-race-key", "PROTECT_CANCEL",
            local.getClientOrderId(), "UNKNOWN", 55L);
        when(mapper.selectOne(any())).thenReturn(local);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO),
                new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED",
                    "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(),
                    new BigDecimal("0.2"), true, false, 99L, new BigDecimal("98"), Instant.now(), Instant.now()));
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(99L), isNull()))
            .thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 99L, local.getClientOrderId(), "SELL", "MARKET", "CANCELED",
                null, BigDecimal.ONE, new BigDecimal("0.2"), Instant.now(), new BigDecimal("98"), "BOTH", true, Instant.now(), false));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "cancel-race-key", local.getClientOrderId(), 55L)).thenReturn(true);

        assertTrue(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        assertEquals("PARTIALLY_FILLED", local.getStatus());
        assertEquals(0, new BigDecimal("0.2").compareTo(local.getExecutedQuantity()));
        verify(gateway).cancelProtectionOrder(argThat(request -> Long.valueOf(55L).equals(request.orderId())
            && local.getClientOrderId().equals(request.clientOrderId())));
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "cancel-race-key", local.getClientOrderId(), 55L);
    }

    @Test
    void unresolvedCancelWithPartialAlgoQuantityButMissingChildRemainsBlocked() {
        var local = scopedStop("HARD_STOP", "99");
        local.setCredentialId(1L);
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "cancel-partial-unknown", "PROTECT_CANCEL",
            local.getClientOrderId(), "UNKNOWN", 55L);
        when(mapper.selectOne(any())).thenReturn(local);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO),
                new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "CANCELED",
                    "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(),
                    new BigDecimal("0.2"), true, false));
        
        assertFalse(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        assertEquals("UNKNOWN", local.getStatus());
        verify(gateway).cancelProtectionOrder(any());
        verify(gateway, never()).queryOrder(any(), any(), any(), any());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
    }

    @Test
    void unresolvedCancelRecoveryVerifiesTriggeredChildBeforeReleasingDispatch() {
        var local = scopedStop("HARD_STOP", "99");
        local.setCredentialId(1L);
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "cancel-key", "PROTECT_CANCEL",
            local.getClientOrderId(), "UNKNOWN", 55L);
        when(mapper.selectOne(any())).thenReturn(local);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED",
                "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ONE,
                true, false, 99L, new BigDecimal("98"), Instant.now(), Instant.now()));
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(99L), isNull()))
            .thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 99L, local.getClientOrderId(), "SELL", "MARKET", "FILLED",
                null, BigDecimal.ONE, BigDecimal.ONE, Instant.now(), new BigDecimal("98"), "BOTH", true, Instant.now(), false));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "cancel-key", local.getClientOrderId(), 55L)).thenReturn(true);

        assertTrue(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        assertEquals("FINISHED", local.getStatus());
        assertEquals(0, BigDecimal.ONE.compareTo(local.getExecutedQuantity()));
        verify(gateway, times(2)).queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any());
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "cancel-key", local.getClientOrderId(), 55L);
    }

    @Test
    void unresolvedCancelThatTriggeredDoesNotSatisfyRequireUnfilledCleanup() {
        var local = scopedStop("HARD_STOP", "99");
        local.setCredentialId(1L);
        local.setStatus("UNKNOWN");
        var recoveredLocal = scopedStop("HARD_STOP", "99");
        recoveredLocal.setCredentialId(1L);
        recoveredLocal.setStatus("UNKNOWN");
        var persistedLocal = scopedStop("HARD_STOP", "99");
        persistedLocal.setCredentialId(1L);
        persistedLocal.setStatus("FINISHED");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "cancel-key", "PROTECT_CANCEL",
            local.getClientOrderId(), "UNKNOWN", 55L);
        when(mapper.selectOne(any())).thenReturn(local, recoveredLocal, persistedLocal);
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CANCEL"))
            .thenReturn("cancel-key");
        when(dispatcher.activeProtectionCancels(1L, "BTCUSDT")).thenReturn(List.of(active));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED",
                "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ONE,
                true, false, 99L, new BigDecimal("98"), Instant.now(), Instant.now()));
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(99L), isNull()))
            .thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 99L, local.getClientOrderId(), "SELL", "MARKET", "FILLED",
                null, BigDecimal.ONE, BigDecimal.ONE, Instant.now(), new BigDecimal("98"), "BOTH", true, Instant.now(), false));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "cancel-key", local.getClientOrderId(), 55L)).thenReturn(true);

        assertFalse(service.cancelStrategyProtection(1L, position, "HARD_STOP"));

        assertEquals("UNKNOWN", local.getStatus());
        assertEquals("FINISHED", recoveredLocal.getStatus());
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "cancel-key", local.getClientOrderId(), 55L);
    }

    @Test
    void alreadyFinishedProtectionIsNotSubmittedForCancellationAgain() {
        var local = scopedStop("HARD_STOP", "99");
        local.setCredentialId(1L);
        local.setStatus("FINISHED");
        when(mapper.selectOne(any())).thenReturn(local);

        assertFalse(service.cancelStrategyProtection(1L, position, "HARD_STOP"));

        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(dispatcher, never()).begin(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void hardStopReplacementUsesFreshExchangePositionQuantityInsteadOfStaleLocalProjection() {
        var old = scopedStop("HARD_STOP", "99");
        old.setClientOrderId("QHARD_old");
        old.setQuantity(BigDecimal.ONE);
        old.setExchangeOrderId(55L);
        position.setQuantity(BigDecimal.ONE);
        when(mapper.selectOne(any())).thenReturn(old);
        when(mapper.selectList(any())).thenAnswer(call -> {
            var query = call.<com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<QuantProtectionOrder>>getArgument(0);
            if (query.getParamNameValuePairs().values().contains("NOT_SENT")) {
                return List.of();
            }
            return "CANCELED".equals(old.getStatus()) ? List.of() : List.of(old);
        });
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(
            List.of(positionSnapshot(new BigDecimal("0.8"), "LONG")),
            List.of(positionSnapshot(new BigDecimal("0.8"), "LONG")),
            List.of(positionSnapshot(new BigDecimal("0.8"), "LONG")));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(old.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, old.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO),
                snapshot(55L, old.getClientOrderId(), BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), eq("BTCUSDT"), any()))
            .thenAnswer(call -> snapshot(66L, call.getArgument(2), new BigDecimal("0.8"), "NEW", BigDecimal.ZERO));

        QuantProtectionOrder replacement = service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);

        assertEquals(0, new BigDecimal("0.8").compareTo(replacement.getQuantity()));
        verify(gateway).placeProtectionOrder(argThat(request -> new BigDecimal("0.8").compareTo(request.quantity()) == 0));
        assertEquals("CANCELED", old.getStatus());
    }

    @Test
    void hardStopReplacementDetectsPartialFillDuringOldOrderCancellation() {
        var old = scopedStop("HARD_STOP", "99");
        old.setClientOrderId("QHARD_old");
        old.setQuantity(BigDecimal.ONE);
        old.setExchangeOrderId(55L);
        when(mapper.selectOne(any())).thenReturn(old);
        when(mapper.selectList(any())).thenAnswer(call -> {
            var query = call.<com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<QuantProtectionOrder>>getArgument(0);
            if (query.getParamNameValuePairs().values().contains("NOT_SENT")) {
                return List.of();
            }
            return "CANCELED".equals(old.getStatus()) ? List.of() : List.of(old);
        });
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(
            List.of(positionSnapshot(new BigDecimal("0.8"), "LONG")),
            List.of(positionSnapshot(new BigDecimal("0.8"), "LONG")),
            List.of(positionSnapshot(new BigDecimal("0.6"), "LONG")));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(old.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, old.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO),
                snapshot(55L, old.getClientOrderId(), BigDecimal.ONE, "CANCELED", new BigDecimal("0.2")));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), eq("BTCUSDT"), any()))
            .thenAnswer(call -> snapshot(66L, call.getArgument(2), new BigDecimal("0.8"), "NEW", BigDecimal.ZERO));

        assertThrows(IllegalStateException.class,
            () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        assertEquals("CANCELED", old.getStatus());
        assertEquals(0, new BigDecimal("0.2").compareTo(old.getExecutedQuantity()));
        verify(gateway).placeProtectionOrder(argThat(request -> new BigDecimal("0.8").compareTo(request.quantity()) == 0));
        verify(dispatcher).acknowledged(any(LiveOrderDispatcher.Ticket.class), eq(55L));
    }

    @Test
    void hardStopReplacementKeepsOldProtectionWhenPositionChangesAfterReplacementAcceptance() {
        var old = scopedStop("HARD_STOP", "99");
        old.setClientOrderId("QHARD_old");
        old.setQuantity(BigDecimal.ONE);
        old.setExchangeOrderId(55L);
        position.setQuantity(BigDecimal.ONE);
        when(mapper.selectOne(any())).thenReturn(old);
        when(mapper.selectList(any())).thenAnswer(call -> {
            var query = call.<com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<QuantProtectionOrder>>getArgument(0);
            return query.getParamNameValuePairs().values().contains("NOT_SENT") ? List.of() : List.of(old);
        });
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(
            List.of(positionSnapshot(new BigDecimal("0.8"), "LONG")),
            List.of(positionSnapshot(new BigDecimal("0.6"), "LONG")));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(old.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, old.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), eq("BTCUSDT"), any()))
            .thenAnswer(call -> snapshot(66L, call.getArgument(2), new BigDecimal("0.8"), "NEW", BigDecimal.ZERO));

        IllegalStateException mismatch = assertThrows(IllegalStateException.class,
            () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        assertTrue(mismatch.getMessage().contains("protectionQuantity=0.8"));
        assertTrue(mismatch.getMessage().contains("exchangePositionQuantity=0.6"));
        assertTrue(mismatch.getMessage().contains("clientAlgoId=QHARD_"));
        assertEquals("WORKING", old.getStatus());
        verify(gateway).placeProtectionOrder(argThat(request -> new BigDecimal("0.8").compareTo(request.quantity()) == 0));
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
    }

    @Test
    void hardStopReplacementDoesNotCreateOrderWhenExchangePositionSnapshotIsFlat() {
        var old = scopedStop("HARD_STOP", "99");
        old.setClientOrderId("QHARD_old");
        old.setExchangeOrderId(55L);
        when(mapper.selectOne(any())).thenReturn(old);
        when(mapper.selectList(any())).thenReturn(List.of(old));
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());

        assertThrows(IllegalStateException.class,
            () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
    }

    @Test
    void replacesHardStopWithRemainingPositionQuantityAfterPartialExit() {
        position.setQuantity(new BigDecimal("0.8"));
        var old = scopedStop("HARD_STOP", "99");
        old.setClientOrderId("QHARD_old");
        old.setQuantity(BigDecimal.ONE);
        java.util.concurrent.atomic.AtomicInteger oldOrderQueries = new java.util.concurrent.atomic.AtomicInteger();
        when(mapper.selectList(any())).thenAnswer(call -> "WORKING".equals(old.getStatus()) ? List.of(old) : List.of());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> {
            String clientOrderId = call.getArgument(2);
            if (old.getClientOrderId().equals(clientOrderId)) {
                boolean firstQuery = oldOrderQueries.getAndIncrement() == 0;
                return snapshot(55L, clientOrderId, BigDecimal.ONE, firstQuery ? "NEW" : "CANCELED", BigDecimal.ZERO);
            }
            return snapshot(66L, clientOrderId, new BigDecimal("0.8"), "NEW", BigDecimal.ZERO);
        });
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));

        QuantProtectionOrder replacement = service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);

        assertEquals(0, new BigDecimal("0.8").compareTo(replacement.getQuantity()));
        verify(gateway).placeProtectionOrder(argThat(request -> new BigDecimal("0.8").compareTo(request.quantity()) == 0));
        assertEquals("CANCELED", old.getStatus());
    }

    @Test
    void replacesStepTakeProfitWithRemainingPositionQuantityAfterPartialExit() {
        position.setQuantity(new BigDecimal("0.8"));
        var old = scopedStop("STEP_TP", "105");
        old.setClientOrderId("QSTEP_old");
        old.setQuantity(BigDecimal.ONE);
        old.setStepIndex(1);
        java.util.concurrent.atomic.AtomicInteger oldOrderQueries = new java.util.concurrent.atomic.AtomicInteger();
        when(mapper.selectList(any())).thenAnswer(call -> "WORKING".equals(old.getStatus()) ? List.of(old) : List.of());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> {
            String clientOrderId = call.getArgument(2);
            boolean previous = old.getClientOrderId().equals(clientOrderId);
            boolean firstQuery = !previous || oldOrderQueries.getAndIncrement() == 0;
            return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", previous ? 55L : 66L, clientOrderId,
                previous && !firstQuery ? "CANCELED" : "NEW", "SELL", "BOTH", "STOP_MARKET",
                previous ? BigDecimal.ONE : new BigDecimal("0.8"), new BigDecimal("105"), Instant.now(), BigDecimal.ZERO, true, false);
        });
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));

        service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(stopSignal("STEP_TP", "105")), null, true);

        var sequence = org.mockito.Mockito.inOrder(gateway);
        sequence.verify(gateway).cancelProtectionOrder(argThat(request -> old.getClientOrderId().equals(request.clientOrderId())));
        sequence.verify(gateway).placeProtectionOrder(argThat(request -> new BigDecimal("0.8").compareTo(request.quantity()) == 0));
        assertEquals("CANCELED", old.getStatus());
    }

    @Test
    void unifiedStopPriceRoundsLongUpAndKeepsLegacyFloor() {
        position.setEntryPrice(new BigDecimal("100.003"));
        position.setLeverage(5);
        position.setProtectionPolicyVersion(2);
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 66L, call.getArgument(2), "NEW", "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99.01"), Instant.now(), BigDecimal.ZERO, true, false));
        var hard = service.ensureMarginHardStop(1L, position, new BigDecimal("0.05"), true);
        assertEquals(0, new BigDecimal("99.01").compareTo(hard.getStopPrice()));
    }

    @Test
    void entryCleanupWaitsForOrdinaryOpenOrdersWithoutCancelingManualOrders() {
        when(gateway.queryPositions(any(), any())).thenReturn(List.of());
        when(gateway.queryOrders(any(), any())).thenReturn(List.of(new ExchangeGateway.OrderSnapshot("BTCUSDT", 123L, "manual-limit",
            "BUY", "LIMIT", "NEW", new BigDecimal("100"), BigDecimal.ONE, BigDecimal.ZERO, Instant.now())));
        assertEquals(Boolean.FALSE, org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "prepareEntryProtectionCleanup", 1L, "BTCUSDT", true));
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(gateway, never()).cancelOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"0.3", "0.8"})
    void unifiedFirstProfitDeductsFreshExchangeAndLocalFills(String exchangeFilled) {
        var old = scopedStop("FIRST_TP", "101");
        position.setProtectionPolicyVersion(2);
        position.setQuantity(new BigDecimal("1.5"));
        old.setOrderType("TAKE_PROFIT_MARKET");
        old.setStatus("FINISHED");
        old.setQuantity(new BigDecimal(exchangeFilled));
        old.setExecutedQuantity(new BigDecimal(exchangeFilled));
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(old)));
        when(gateway.queryProtectionOrder(any(), eq(55L), any(), any(), any())).thenReturn(new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 55L, old.getClientOrderId(), "FINISHED", "SELL", "BOTH", "TAKE_PROFIT_MARKET", old.getQuantity(),
            new BigDecimal("101"), Instant.now(), new BigDecimal(exchangeFilled), true, false));
        var replacementQuantity = new java.util.concurrent.atomic.AtomicReference<BigDecimal>();
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            ExchangeGateway.ProtectionOrderRequest request = call.getArgument(0);
            replacementQuantity.set(request.quantity());
            return new ExchangeGateway.ProtectionOrderResult(66L, request.clientOrderId(), "NEW");
        });
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), any(), any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 66L, call.getArgument(2), "NEW", "SELL", "BOTH", "TAKE_PROFIT_MARKET", replacementQuantity.get(),
            new BigDecimal("101"), Instant.now(), BigDecimal.ZERO, true, false));
        var first = new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET", new BigDecimal("0.5"),
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("101"), "first profit");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "syncStrategyProtections", 1L, position, new BigDecimal("2"),
            List.of(first), new BigDecimal("0.8"), new BigDecimal("0.2"), true);
        verify(gateway).placeProtectionOrder(argThat(request -> new BigDecimal("0.8").compareTo(request.quantity()) == 0));
        verify(gateway).queryProtectionOrder(any(), eq(55L), eq(old.getClientOrderId()), eq("BTCUSDT"), any());
        verify(gateway).queryProtectionOrder(any(), eq(66L), any(), eq("BTCUSDT"), any());
    }

    @Test
    void protectionIdentityMismatchDiagnosticIdentifiesTheExactParameter() {
        QuantProtectionOrder local = order();
        local.setPositionSide("LONG");
        var actual = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "CANCELED", "SELL", "BOTH",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("98"), Instant.now(), BigDecimal.ZERO, true, false);

        String mismatchReason = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service, "protectionIdentityMismatchReason", local, actual);

        assertEquals("TRIGGER_PRICE", mismatchReason);
    }

    @Test
    void terminalUnfilledProtectionMayIgnoreOnlyPositionModeMetadataMismatch() {
        var rejected = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, "QFTP_test", "REJECTED", "SELL", "BOTH",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ZERO, null, false);

        boolean safe = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
            "isTerminalUnfilledModeMetadataMismatch", "POSITION_MODE", rejected, true, true, true);

        assertTrue(safe);
    }

    @Test
    void staleActiveProtectionSnapshotCannotOverwriteConcurrentTerminalState() {
        QuantProtectionOrder local = order();
        local.setStatus("WORKING");
        var active = snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any())).thenReturn(active);
        when(mapper.update(any(QuantProtectionOrder.class), any())).thenReturn(0);

        assertThrows(IllegalStateException.class, () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service, "confirmOnExchange", 1L, local, false));

        org.mockito.ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<QuantProtectionOrder>> wrapper =
            org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(mapper).update(any(QuantProtectionOrder.class), wrapper.capture());
        assertTrue(wrapper.getValue().getSqlSegment().contains("status IN"));
        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
    }

    @Test
    void createRecoveryReleasesOnlyTerminalUnfilledPositionModeMetadataMismatch() {
        QuantProtectionOrder local = order();
        local.setPositionSide("LONG");
        local.setStatus("UNKNOWN");
        var rejected = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "REJECTED", "SELL", "BOTH",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ZERO, null, false);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any())).thenReturn(rejected);

        assertFalse((Boolean) org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
            "confirmOnExchange", 1L, local, false));

        verify(dispatcher).recoverVerifiedProtection(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE", 55L);
    }

    @Test
    void createRecoveryDoesNotReleaseTerminalWithNonModeIdentityMismatch() {
        QuantProtectionOrder local = order();
        local.setPositionSide("LONG");
        local.setStatus("UNKNOWN");
        var rejected = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "REJECTED", "SELL", "BOTH",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("98"), Instant.now(), BigDecimal.ZERO, null, false);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any())).thenReturn(rejected);

        assertFalse((Boolean) org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
            "confirmOnExchange", 1L, local, false));

        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
    }

    @Test
    void createRecoveryDoesNotReleaseRejectedTerminalWithUnknownExecutionQuantity() {
        QuantProtectionOrder local = order();
        local.setPositionSide("LONG");
        local.setStatus("UNKNOWN");
        var rejected = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "REJECTED", "SELL", "BOTH",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), null, null, false);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any())).thenReturn(rejected);

        assertFalse((Boolean) org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
            "confirmOnExchange", 1L, local, false));

        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
    }

    @Test
    void createRecoveryNeverTreatsFinishedAlgoAsUnfilledTerminal() {
        QuantProtectionOrder local = order();
        local.setPositionSide("LONG");
        local.setStatus("UNKNOWN");
        var finished = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED", "SELL", "LONG",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ONE, false, false);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any())).thenReturn(finished);

        assertThrows(ProtectionOrderService.ProtectionExecutionPendingException.class,
            () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "confirmOnExchange", 1L, local, false));

        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
    }

    @Test
    void activeOrPartiallyFilledProtectionMustNotIgnorePositionModeMismatch() {
        var active = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, "QFTP_test", "NEW", "SELL", "BOTH",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ZERO, null, false);
        var partiallyFilled = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, "QFTP_test", "CANCELED", "SELL", "BOTH",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), new BigDecimal("0.1"), null, false);

        boolean activeSafe = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
            "isTerminalUnfilledModeMetadataMismatch", "POSITION_MODE", active, true, true, true);
        boolean partialSafe = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
            "isTerminalUnfilledModeMetadataMismatch", "POSITION_MODE", partiallyFilled, true, true, true);

        assertFalse(activeSafe);
        assertFalse(partialSafe);
    }

    @Test
    void manualRecheckKeepsCancelGuardWhenBinanceTriggerPriceDoesNotMatchLocalIntent() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "cancel-key", "PROTECT_CANCEL", local.getClientOrderId(), "UNKNOWN", 55L);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        var mismatched = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "CANCELED", "SELL", "BOTH",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("98"), Instant.now(), BigDecimal.ZERO, true, false);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(mismatched, mismatched);

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "cancel-key", local.getClientOrderId()));

        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
    }

    @Test
    void manualRecheckRecoversConfigAppliedTicketOnlyAfterExactExchangeSettingsMatch() {
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "config-key", "CONFIG_SETTINGS",
            "SETTINGS:ISOLATED:10", "CONFIG_APPLIED", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(dispatcher.matchesConfigurationIntent(1L, "BTCUSDT", "ISOLATED", 10)).thenReturn(true);
        when(gateway.querySymbolTradingSettings(any(), eq("BTCUSDT")))
            .thenReturn(new org.dromara.quant.exchange.ExchangeAccountPort.SymbolTradingSettings("BTCUSDT", "ISOLATED", 10));
        when(dispatcher.recoveredConfigurationFromExchange(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10", "ISOLATED", 10))
            .thenReturn(true);

        assertTrue(service.recheckProtectionDispatch(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10"));

        verify(gateway, times(2)).querySymbolTradingSettings(any(), eq("BTCUSDT"));
        verify(dispatcher).recoveredConfigurationFromExchange(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10", "ISOLATED", 10);
    }

    @Test
    void manualRecheckRetriesOnceAfterSchedulerConfirmsReadWasNotSent() {
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "config-key", "CONFIG_SETTINGS",
            "SETTINGS:ISOLATED:10", "CONFIG_APPLIED", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(dispatcher.matchesConfigurationIntent(1L, "BTCUSDT", "ISOLATED", 10)).thenReturn(true);
        when(gateway.querySymbolTradingSettings(any(), eq("BTCUSDT")))
            .thenThrow(new org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException(1L))
            .thenReturn(new org.dromara.quant.exchange.ExchangeAccountPort.SymbolTradingSettings("BTCUSDT", "ISOLATED", 10));
        when(dispatcher.recoveredConfigurationFromExchange(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10", "ISOLATED", 10))
            .thenReturn(true);

        assertTrue(service.recheckProtectionDispatch(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10"));

        verify(gateway, times(3)).querySymbolTradingSettings(any(), eq("BTCUSDT"));
        verify(dispatcher).recoveredConfigurationFromExchange(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10", "ISOLATED", 10);
    }

    @Test
    void manualRecheckKeepsUnknownConfigurationBlockedWithoutExchangeWrites() {
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "config-key", "CONFIG_SETTINGS",
            "SETTINGS:ISOLATED:10", "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);

        assertThrows(IllegalStateException.class,
            () -> service.recheckProtectionDispatch(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10"));

        verify(gateway, never()).querySymbolTradingSettings(any(), any());
        verify(gateway, never()).queryPositions(any(), any());
        verify(gateway, never()).setMarginType(any(), any(), any());
        verify(gateway, never()).setLeverage(any(), any(), anyInt());
        verify(dispatcher, never()).recoveredConfigurationFromExchange(any(), any(), any(), any(), any(), anyInt());
    }

    @Test
    void manualRecheckRejectsUnknownBeforeCheckingIntentOrCallingExchange() {
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "config-key", "CONFIG_SETTINGS",
            "SETTINGS:ISOLATED:10", "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);

        assertThrows(IllegalStateException.class,
            () -> service.recheckProtectionDispatch(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10"));
        verify(dispatcher, never()).matchesConfigurationIntent(any(), any(), any(), anyInt());

        verify(gateway, never()).querySymbolTradingSettings(any(), any());
        verify(gateway, never()).setMarginType(any(), any(), any());
        verify(gateway, never()).setLeverage(any(), any(), anyInt());
        verify(dispatcher, never()).recoveredConfigurationFromExchange(any(), any(), any(), any(), any(), anyInt());
    }

    @Test
    void manualRecheckDoesNotRewriteConfigurationWhenConfigAppliedReadbackDiffers() {
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "config-key", "CONFIG_SETTINGS",
            "SETTINGS:ISOLATED:10", "CONFIG_APPLIED", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(dispatcher.matchesConfigurationIntent(1L, "BTCUSDT", "ISOLATED", 10)).thenReturn(true);
        when(gateway.querySymbolTradingSettings(any(), eq("BTCUSDT")))
            .thenReturn(new org.dromara.quant.exchange.ExchangeAccountPort.SymbolTradingSettings("BTCUSDT", "CROSSED", 5));

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10"));

        verify(gateway).querySymbolTradingSettings(any(), eq("BTCUSDT"));
        verify(gateway, never()).queryPositions(any(), any());
        verify(gateway, never()).setMarginType(any(), any(), any());
        verify(gateway, never()).setLeverage(any(), any(), anyInt());
        verify(dispatcher, never()).recoveredConfigurationFromExchange(any(), any(), any(), any(), any(), anyInt());
    }

    @Test
    void manualRecheckNeverReplaysUnknownConfigurationEvenWhenExchangeDiffers() {
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "config-key", "CONFIG_SETTINGS",
            "SETTINGS:ISOLATED:10", "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);

        assertThrows(IllegalStateException.class,
            () -> service.recheckProtectionDispatch(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10"));

        verify(gateway, never()).querySymbolTradingSettings(any(), any());
        verify(gateway, never()).setMarginType(any(), any(), any());
        verify(gateway, never()).setLeverage(any(), any(), anyInt());
        verify(dispatcher, never()).recoveredConfigurationFromExchange(any(), any(), any(), any(), any(), anyInt());
    }

    @Test
    void startupKeepsDispatchingConfigurationBlockedWithoutAssumingRequestHasFinished() {
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "config-key", "CONFIG_SETTINGS",
            "SETTINGS:ISOLATED:10", "DISPATCHING", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);

        assertFalse(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        verify(gateway, never()).querySymbolTradingSettings(any(), any());
        verify(gateway, never()).setMarginType(any(), any(), any());
        verify(gateway, never()).setLeverage(any(), any(), anyInt());
        verify(dispatcher, never()).recoveredConfigurationFromExchange(any(), any(), any(), any(), any(), anyInt());
    }

    @Test
    void startupRecoveryFindsAcceptedProtectionByClientIdWhenExchangeOrderIdPersistenceFailed() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setSymbol("BTCUSDT");
        local.setPositionSide("LONG");
        local.setPositionCycleKey("cycle-accepted-without-local-order-id");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        local.setTargetVersion(4L);
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE",
            local.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active, null);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), org.mockito.ArgumentMatchers.<Long>isNull(),
            eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO));
        when(dispatcher.recoverVerifiedProtection(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE", 55L))
            .thenReturn(true);

        assertTrue(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));

        verify(gateway).queryProtectionOrder(any(), org.mockito.ArgumentMatchers.<Long>isNull(),
            eq(local.getClientOrderId()), eq("BTCUSDT"), any());
        verify(gateway, never()).placeProtectionOrder(any());
        verify(mapper).updateById(local);
        verify(dispatcher).recoverVerifiedProtection(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE", 55L);
        assertEquals(55L, local.getExchangeOrderId());
        assertEquals(4L, local.getTargetVersion());
        assertEquals("WORKING", local.getStatus());
    }

    @Test
    void manualRecheckRecoversFullyFilledTriggeredProtectionCreate() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setPositionCycleKey("cycle-1");
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", 55L);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        var algo = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED", "SELL", "BOTH",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ONE, true, false, 77L, new BigDecimal("99"));
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 77L, local.getClientOrderId(), "SELL", "MARKET", "FILLED",
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, Instant.now(), new BigDecimal("99"), "BOTH", true, Instant.now(), false);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(algo, algo);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(77L), isNull())).thenReturn(child, child);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "create-key", local.getClientOrderId(), 55L)).thenReturn(true);

        assertTrue(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));

        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "create-key", local.getClientOrderId(), 55L);
        assertEquals("FINISHED", local.getStatus());
        assertEquals(0, BigDecimal.ONE.compareTo(local.getExecutedQuantity()));
    }

    @Test
    void manualRecheckReleasesDispatchAfterTerminalPartialChildAndPersistsPartialProtectionState() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setPositionCycleKey("cycle-1");
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", 55L);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        var algo = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED", "SELL", "BOTH",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), new BigDecimal("0.2"), true, false, 77L, new BigDecimal("99"));
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 77L, local.getClientOrderId(), "SELL", "MARKET", "CANCELED",
            BigDecimal.ZERO, BigDecimal.ONE, new BigDecimal("0.2"), Instant.now(), new BigDecimal("99"), "BOTH", true, Instant.now(), false);
        var journal = mock(ProtectionOrderJournalService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "protectionJournal", journal);
        when(journal.bindChild(any(), same(local), same(algo), same(child), any())).thenReturn(true);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(algo, algo);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(77L), isNull())).thenReturn(child, child);

        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "create-key", local.getClientOrderId(), 55L)).thenReturn(true);

        assertTrue(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));

        verify(journal).bindChild(any(), same(local), same(algo), same(child), any());
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "create-key", local.getClientOrderId(), 55L);
        assertEquals("PARTIALLY_FILLED", local.getStatus());
        assertEquals(0, new BigDecimal("0.2").compareTo(local.getExecutedQuantity()));
    }

    @Test
    void manualRecheckKeepsDispatchBlockedWhileTriggeredChildRemainsPartiallyFilled() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setPositionCycleKey("cycle-1");
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", 55L);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        var algo = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED", "SELL", "BOTH",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), new BigDecimal("0.2"), true, false, 77L, new BigDecimal("99"));
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 77L, local.getClientOrderId(), "SELL", "MARKET", "PARTIALLY_FILLED",
            BigDecimal.ZERO, BigDecimal.ONE, new BigDecimal("0.2"), Instant.now(), new BigDecimal("99"), "BOTH", true, Instant.now(), false);
        var journal = mock(ProtectionOrderJournalService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "protectionJournal", journal);
        when(journal.bindChild(any(), same(local), same(algo), same(child), any())).thenReturn(true);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(algo, algo);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(77L), isNull())).thenReturn(child, child);

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));

        verify(journal).bindChild(any(), same(local), same(algo), same(child), any());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
        assertEquals("UNKNOWN", local.getStatus());
    }

    @Test
    void manualRecheckDoesNotReplayUnknownConfigurationWithoutOriginalDispatchEvidence() {
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "config-key", "CONFIG_SETTINGS",
            "SETTINGS:ISOLATED:5", "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(dispatcher.matchesConfigurationIntent(1L, "BTCUSDT", "ISOLATED", 5)).thenReturn(true);
        when(gateway.querySymbolTradingSettings(any(), eq("BTCUSDT")))
            .thenReturn(new org.dromara.quant.exchange.ExchangeAccountPort.SymbolTradingSettings("BTCUSDT", "ISOLATED", 5));
        when(dispatcher.recoveredConfigurationFromExchange(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:5", "ISOLATED", 5))
            .thenReturn(true);

        assertThrows(IllegalStateException.class,
            () -> service.recheckProtectionDispatch(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:5"));

        verify(gateway, never()).setMarginType(any(), any(), any());
        verify(gateway, never()).setLeverage(any(), any(), anyInt());
        verify(dispatcher, never()).recoveredConfigurationFromExchange(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:5", "ISOLATED", 5);
    }

    @Test
    void flatAndIdleCycleKeepsUnknownProtectionCreateBlockedUntilOriginalRequestTerminationIsProven() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionCycleKey("closed-cycle");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        local.setExecutedQuantity(BigDecimal.ZERO);
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(null);
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        QuantPosition closed = new QuantPosition();
        closed.setId(10L);
        closed.setCredentialId(1L);
        closed.setSymbol("BTCUSDT");
        closed.setQuantity(BigDecimal.ZERO);
        when(positionMapper.selectById(10L)).thenReturn(closed);
        when(dispatcher.supersedeProtectionCreate(1L, "BTCUSDT", "create-key", local.getClientOrderId())).thenReturn(true);

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));
        assertEquals("UNKNOWN", local.getStatus());
        verify(dispatcher, never()).supersedeProtectionCreate(any(), any(), any(), any());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void unknownProtectionCreateChecksActiveSiblingOnExchangeButKeepsDispatchBlocked() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionCycleKey("closed-cycle");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        local.setExecutedQuantity(BigDecimal.ZERO);
        QuantProtectionOrder hardStop = scopedStop("HARD_STOP", "99");
        hardStop.setId(9L);
        hardStop.setPositionCycleKey("closed-cycle");
        hardStop.setExchangeOrderId(66L);
        hardStop.setStatus("WORKING");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE",
            local.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        when(mapper.selectList(any())).thenReturn(List.of(local, hardStop));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException())
            .thenReturn(new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 66L, hardStop.getClientOrderId(), "NEW",
                "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ZERO, true, false));

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));

        assertEquals("UNKNOWN", local.getStatus());
        verify(gateway).queryProtectionOrder(any(), eq(66L), eq(hardStop.getClientOrderId()), eq("BTCUSDT"), any());
        verify(dispatcher, never()).supersedeProtectionCreate(any(), any(), any(), any());
        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void exactExchangeAbsenceDoesNotReleaseUnknownProtectionCreateEvenWhenCycleAndExchangeAreFlat() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setPositionCycleKey("closed-cycle");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        local.setExecutedQuantity(BigDecimal.ZERO);
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        QuantPosition closed = new QuantPosition();
        closed.setId(10L);
        closed.setCredentialId(1L);
        closed.setSymbol("BTCUSDT");
        closed.setQuantity(BigDecimal.ZERO);
        when(positionMapper.selectById(10L)).thenReturn(closed);
        when(dispatcher.supersedeProtectionCreate(1L, "BTCUSDT", "create-key", local.getClientOrderId())).thenReturn(true);

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));

        assertEquals("UNKNOWN", local.getStatus());
        verify(dispatcher, never()).supersedeProtectionCreate(any(), any(), any(), any());
        verify(gateway).queryPositions(any(), eq("BTCUSDT"));
        verify(gateway).queryOrders(any(), eq("BTCUSDT"));
        verify(gateway).queryProtectionOrders(any(), eq("BTCUSDT"));
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void exactExchangeAbsenceKeepsUnknownProtectionBlockedWhileLocalCycleIsOpen() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setPositionCycleKey("open-cycle");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        local.setExecutedQuantity(BigDecimal.ZERO);
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());
        QuantPosition open = new QuantPosition();
        open.setId(10L);
        open.setCredentialId(1L);
        open.setSymbol("BTCUSDT");
        open.setQuantity(BigDecimal.ONE);
        when(positionMapper.selectById(10L)).thenReturn(open);

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));

        assertEquals("UNKNOWN", local.getStatus());
        verify(dispatcher, never()).supersedeProtectionCreate(any(), any(), any(), any());
        verify(gateway, never()).queryPositions(any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void activeProtectionRecoveryRejectsMismatchedReduceOnlyIdentity() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "NEW", "SELL", "BOTH",
                "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ZERO, false, false));

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));

        assertEquals("UNKNOWN", local.getStatus());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
    }

    @Test
    void triggeredProtectionWithMissingChildKeepsUnknownCreateBlockedWhenOriginalRequestTerminationIsUnproven() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionCycleKey("closed-cycle");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        local.setExecutedQuantity(BigDecimal.ZERO);
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED", "SELL", "BOTH",
                "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), null, true, false, 77L, new BigDecimal("99")));
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(77L), isNull())).thenReturn(null);
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        QuantPosition closed = new QuantPosition();
        closed.setId(10L);
        closed.setCredentialId(1L);
        closed.setSymbol("BTCUSDT");
        closed.setQuantity(BigDecimal.ZERO);
        when(positionMapper.selectById(10L)).thenReturn(closed);
        when(dispatcher.supersedeProtectionCreate(1L, "BTCUSDT", "create-key", local.getClientOrderId())).thenReturn(true);

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));
        assertEquals("UNKNOWN", local.getStatus());
        verify(dispatcher, never()).supersedeProtectionCreate(any(), any(), any(), any());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void firstProfitFinishingBetweenFactReadAndActiveLookupDoesNotCreateSecondIntent() {
        var old = scopedStop("FIRST_TP", "101");
        old.setOrderType("TAKE_PROFIT_MARKET");
        position.setProtectionPolicyVersion(2);
        when(mapper.selectList(any())).thenAnswer(call -> {
            var query = call.<com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<QuantProtectionOrder>>getArgument(0);
            if (query.getSqlSegment().contains("status IN")) {
                old.setStatus("FINISHED"); // 私有成交事件在精确查询后、活动订单查询前到达。
                old.setExecutedQuantity(BigDecimal.ONE);
            }
            return selectedStops(call, List.of(old));
        });
        when(gateway.queryProtectionOrder(any(), eq(55L), any(), any(), any())).thenReturn(new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 55L, old.getClientOrderId(), "NEW", "SELL", "BOTH", "TAKE_PROFIT_MARKET", BigDecimal.ONE,
            new BigDecimal("101"), Instant.now(), BigDecimal.ZERO));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), any(), any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 66L, call.getArgument(2), "NEW", "SELL", "BOTH", "TAKE_PROFIT_MARKET", BigDecimal.ONE,
            new BigDecimal("101"), Instant.now(), BigDecimal.ZERO));
        var first = new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET", new BigDecimal("0.5"),
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("101"), "first profit");
        assertThrows(IllegalStateException.class, () -> service.syncStrategyProtections(1L, position, new BigDecimal("2"),
            List.of(first), BigDecimal.ONE, BigDecimal.ZERO, true));
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void entryProtectionCleanupKeepsIndependentPreAndPostExchangeVerification() {
        when(mapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(null);

        assertTrue(service.prepareEntryProtectionCleanup(1L, "BTCUSDT", true));

        verify(cleanupLease).complete();
        verify(gateway, times(3)).queryPositions(any(), eq("BTCUSDT"));
        verify(gateway, times(3)).queryOrders(any(), eq("BTCUSDT"));
        verify(gateway, times(2)).queryProtectionOrders(any(), eq("BTCUSDT"));
        verify(dispatcher, times(2)).activeDispatch(1L, "BTCUSDT");
    }

    @Test
    void unresolvedTriggeredPreviousProtectionKeepsTargetReference() throws Exception {
        assertPreviousReferenceBlocksCleanup("FINISHED", BigDecimal.ONE);
    }

    @Test
    void partiallyFilledPreviousProtectionKeepsTargetReference() throws Exception {
        assertPreviousReferenceBlocksCleanup("PARTIALLY_FILLED", new BigDecimal("0.4"));
    }

    @Test
    void canceledPreviousProtectionWithMismatchedPositionSideKeepsTargetReference() throws Exception {
        assertPreviousReferenceIdentityMismatch(true);
    }

    @Test
    void canceledPreviousProtectionWithMismatchedSymbolKeepsTargetReference() throws Exception {
        assertPreviousReferenceIdentityMismatch(false);
    }

    private void assertPreviousReferenceIdentityMismatch(boolean wrongSide) throws Exception {
        var fixture = targetFixture();
        var old = scopedStop("HARD_STOP", "99");
        old.setId(10L);
        old.setCredentialId(1L);
        old.setPositionId(fixture.position().getId());
        old.setPositionCycleKey(fixture.position().getProtectionCycleKey());
        old.setPositionSide(wrongSide ? "SHORT" : fixture.position().getPositionSide());
        old.setSymbol(wrongSide ? "BTCUSDT" : "ETHUSDT");
        old.setStatus("CANCELED");
        old.setExecutedQuantity(BigDecimal.ZERO);
        when(mapper.selectList(any())).thenReturn(List.of());
        when(mapper.selectById(10L)).thenReturn(old);
        var serviceWithTargets = new ProtectionOrderService(gateway, mapper, execution, fixture.coordinator());
        var lease = fixture.coordinator().acquire(1L, fixture.position(), "HARD_STOP");
        seedPreviousTarget(lease, 10L, 11L);
        setTargetLease(serviceWithTargets, lease);
        try {
            var failure = assertThrows(InvocationTargetException.class,
                () -> invokeCancelSuperseded(serviceWithTargets, fixture.position()));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
            assertEquals(10L, lease.state().previousOrderId());
            verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        } finally {
            setTargetLease(serviceWithTargets, null);
            lease.close();
        }
    }

    @Test
    void canceledUnfilledPreviousProtectionReferenceCanBeRecoveredWithoutExchangeCancel() throws Exception {
        var fixture = targetFixture();
        var old = scopedStop("HARD_STOP", "99");
        old.setId(10L);
        old.setCredentialId(1L);
        old.setPositionId(fixture.position().getId());
        old.setPositionCycleKey(fixture.position().getProtectionCycleKey());
        old.setPositionSide(fixture.position().getPositionSide());
        old.setStatus("CANCELED");
        old.setExecutedQuantity(BigDecimal.ZERO);
        when(mapper.selectList(any())).thenReturn(List.of());
        when(mapper.selectById(10L)).thenReturn(old);
        var serviceWithTargets = new ProtectionOrderService(gateway, mapper, execution, fixture.coordinator());
        var lease = fixture.coordinator().acquire(1L, fixture.position(), "HARD_STOP");
        seedPreviousTarget(lease, 10L, 11L);
        setTargetLease(serviceWithTargets, lease);
        try {
            invokeCancelSuperseded(serviceWithTargets, fixture.position());
            assertNull(lease.state().previousOrderId());
            assertEquals(11L, lease.state().pendingOrderId());
            verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        } finally {
            setTargetLease(serviceWithTargets, null);
            lease.close();
        }
    }

    private void assertPreviousReferenceBlocksCleanup(String status, BigDecimal executedQuantity) throws Exception {
        var fixture = targetFixture();
        var old = scopedStop("HARD_STOP", "99");
        old.setId(10L);
        old.setCredentialId(1L);
        old.setPositionId(fixture.position().getId());
        old.setPositionCycleKey(fixture.position().getProtectionCycleKey());
        old.setPositionSide(fixture.position().getPositionSide());
        old.setStatus(status);
        old.setExecutedQuantity(executedQuantity);
        when(mapper.selectList(any())).thenReturn(List.of());
        when(mapper.selectById(10L)).thenReturn(old);
        var serviceWithTargets = new ProtectionOrderService(gateway, mapper, execution, fixture.coordinator());
        var lease = fixture.coordinator().acquire(1L, fixture.position(), "HARD_STOP");
        seedPreviousTarget(lease, 10L, 11L);
        setTargetLease(serviceWithTargets, lease);
        try {
            var failure = assertThrows(InvocationTargetException.class,
                () -> invokeCancelSuperseded(serviceWithTargets, fixture.position()));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
            assertEquals(10L, lease.state().previousOrderId());
            assertEquals(11L, lease.state().pendingOrderId());
            verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        } finally {
            setTargetLease(serviceWithTargets, null);
            lease.close();
        }
    }

    private void seedPreviousTarget(ProtectionTargetCoordinator.Lease lease, long oldId, long replacementId) {
        var old = order();
        old.setId(oldId);
        lease.prepare(old, 0, null, ignored -> { });
        lease.confirmed(old, 0);
        var replacement = order();
        replacement.setId(replacementId);
        lease.prepare(replacement, 0, old, ignored -> { });
        assertEquals(oldId, lease.state().previousOrderId());
    }

    private void invokeCancelSuperseded(ProtectionOrderService targetService, QuantPosition targetPosition)
        throws NoSuchMethodException, InvocationTargetException, IllegalAccessException {
        var method = ProtectionOrderService.class.getDeclaredMethod("cancelSuperseded",
            Long.class, Long.class, String.class, String.class, String.class, String.class, Long.class, boolean.class);
        method.setAccessible(true);
        method.invoke(targetService, 1L, targetPosition.getId(), targetPosition.getProtectionCycleKey(),
            targetPosition.getSymbol(), targetPosition.getPositionSide(), "HARD_STOP", 11L, true);
    }

    private void setTargetLease(ProtectionOrderService targetService, ProtectionTargetCoordinator.Lease lease) throws Exception {
        Field field = ProtectionOrderService.class.getDeclaredField("targetLease");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        ThreadLocal<ProtectionTargetCoordinator.Lease> target = (ThreadLocal<ProtectionTargetCoordinator.Lease>) field.get(targetService);
        if (lease == null) {
            target.remove();
        } else {
            target.set(lease);
        }
    }

    private TargetFixture targetFixture() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
            + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE ALIAS UTC_TIMESTAMP AS $$ java.time.LocalDateTime utcTimestamp() { return java.time.LocalDateTime.ofInstant(java.time.Instant.now(), java.time.ZoneOffset.UTC); } $$");
        jdbc.execute("CREATE TABLE quant_protection_target (target_key VARCHAR(64) PRIMARY KEY, credential_id BIGINT NOT NULL, position_id BIGINT NOT NULL, position_cycle_key "
            + "VARCHAR(36) NOT NULL, position_side VARCHAR(8) NOT NULL, protection_type VARCHAR(24) NOT NULL, target_version BIGINT DEFAULT 0 NOT NULL, step_index INT DEFAULT 0 "
            + "NOT NULL, confirmed_step INT DEFAULT 0 NOT NULL, quantity DECIMAL(32,16), trigger_price DECIMAL(32,16), order_type VARCHAR(32), current_order_id BIGINT, "
            + "pending_order_id BIGINT, previous_order_id BIGINT, owner_token VARCHAR(36), lease_until TIMESTAMP, updated_at TIMESTAMP)");
        try {
            var configuration = new org.apache.ibatis.session.Configuration();
            configuration.addMapper(org.dromara.quant.protection.mapper.ProtectionTargetMapper.class);
            try (var input = org.apache.ibatis.io.Resources.getResourceAsStream("mapper/quant/ProtectionTargetMapper.xml")) {
                new org.apache.ibatis.builder.xml.XMLMapperBuilder(input, configuration,
                    "mapper/quant/ProtectionTargetMapper.xml", configuration.getSqlFragments()).parse();
            }
            var factoryBean = new org.mybatis.spring.SqlSessionFactoryBean();
            factoryBean.setDataSource(source);
            factoryBean.setConfiguration(configuration);
            var session = new org.mybatis.spring.SqlSessionTemplate(java.util.Objects.requireNonNull(factoryBean.getObject()));
            var mapper = session.getMapper(org.dromara.quant.protection.mapper.ProtectionTargetMapper.class);
            var coordinator = new ProtectionTargetCoordinator(mapper, new DataSourceTransactionManager(source));
            var targetPosition = new QuantPosition();
            targetPosition.setId(10L);
            targetPosition.setSymbol("BTCUSDT");
            targetPosition.setPositionSide("LONG");
            targetPosition.setProtectionCycleKey(UUID.randomUUID().toString());
            return new TargetFixture(coordinator, targetPosition);
        } catch (Exception ex) {
            throw new IllegalStateException("Cannot initialize MyBatis transactional protection fixture", ex);
        }
    }

    private record TargetFixture(ProtectionTargetCoordinator coordinator, QuantPosition position) {
    }

    private List<QuantProtectionOrder> selectedStops(org.mockito.invocation.InvocationOnMock call, List<QuantProtectionOrder> rows) {
        var query = call.<com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<QuantProtectionOrder>>getArgument(0);
        String sql = query.getSqlSegment();
        var values = query.getParamNameValuePairs().values();
        return rows.stream().filter(row -> values.contains(row.getProtectionType()))
            .filter(row -> !sql.contains("status IN") || values.contains(row.getStatus()))
            .filter(row -> !sql.contains("id <>") || !values.contains(row.getId())).toList();
    }

    private QuantProtectionOrder scopedStop(String type, String price) {
        position.setProtectionCycleKey("current-cycle");
        var result = order();
        result.setCredentialId(1L);
        result.setProtectionType(type);
        result.setPositionSide(position.getPositionSide());
        result.setPositionCycleKey("current-cycle");
        result.setStopPrice(new BigDecimal(price));
        return result;
    }

    private org.dromara.quant.strategy.ProtectionSignal stopSignal(String type, String price) {
        return new org.dromara.quant.strategy.ProtectionSignal(type, "STOP_MARKET", BigDecimal.ONE,
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal(price), "test", "STEP_TP".equals(type) ? 1 : 0);
    }

    @Test
    void staleConfigurationRecoveryMustNotApplySettingsAfterNewDispatchOwnsAccountSymbolGuard() {
        var oldDispatch = new LiveOrderDispatcher.ActiveDispatch(
            1L, "BTCUSDT", "old-config-key", "CONFIG_SETTINGS", "SETTINGS:ISOLATED:10", "UNKNOWN", null);
        var newDispatch = new LiveOrderDispatcher.ActiveDispatch(
            1L, "BTCUSDT", "new-config-key", "CONFIG_SETTINGS", "SETTINGS:CROSSED:5", "DISPATCHING", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(oldDispatch, newDispatch);
        when(dispatcher.matchesConfigurationIntent(1L, "BTCUSDT", "ISOLATED", 10)).thenReturn(true);
        when(gateway.querySymbolTradingSettings(any(), eq("BTCUSDT"))).thenReturn(
            new ExchangeGateway.SymbolTradingSettings("BTCUSDT", "CROSSED", 5),
            new ExchangeGateway.SymbolTradingSettings("BTCUSDT", "ISOLATED", 10));
        // The first read returns the old ticket; the pre-write ownership check sees the new ticket.
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(
            List.of(positionSnapshot(BigDecimal.ZERO, "BOTH")));
        when(dispatcher.recoveredConfigurationFromExchange(1L, "BTCUSDT", "old-config-key",
            "SETTINGS:ISOLATED:10", "ISOLATED", 10)).thenReturn(false);

        assertFalse(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        verify(gateway, never()).setMarginType(any(), any(), any());
        verify(gateway, never()).setLeverage(any(), any(), anyInt());
        verify(dispatcher, never()).recoveredConfigurationFromExchange(1L, "BTCUSDT", "old-config-key",
            "SETTINGS:ISOLATED:10", "ISOLATED", 10);
        verify(dispatcher, never()).recoveredConfigurationFromExchange(1L, "BTCUSDT", "new-config-key",
            "SETTINGS:CROSSED:5", "CROSSED", 5);
    }

    private ExchangeGateway.PositionSnapshot positionSnapshot(BigDecimal quantity, String side) {
        return new ExchangeGateway.PositionSnapshot("BTCUSDT", side, quantity, new BigDecimal("100"), null, null, null,
            null, 10, null, null, Instant.now());
    }

    private ExchangeGateway.ProtectionOrderSnapshot snapshot(Long id, String clientId, BigDecimal qty, String status, BigDecimal filled) {
        return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", id, clientId, status, "SELL", "BOTH", "STOP_MARKET", qty, new BigDecimal("99"), Instant.now(), filled,
            true, false);
    }

    private QuantProtectionOrder order() {
        QuantProtectionOrder order = new QuantProtectionOrder();
        order.setId(7L);
        order.setCredentialId(1L);
        order.setPositionId(10L);
        order.setPositionSide(position.getPositionSide());
        order.setPositionCycleKey(position.getProtectionCycleKey());
        order.setSymbol("BTCUSDT");
        order.setClientOrderId("QFTP_test");
        order.setExchangeOrderId(55L);
        order.setQuantity(BigDecimal.ONE);
        order.setStopPrice(new BigDecimal("99"));
        order.setOrderType("STOP_MARKET");
        order.setStatus("WORKING");
        return order;
    }
}
