package org.dromara.quant.protection;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.LiveOrderDispatcher;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@org.junit.jupiter.api.Tag("integration")
class SystemStopReplacementCoordinationTest {
    @Mock
    private ExchangeGateway gateway;
    @Mock
    private QuantProtectionOrderMapper protectionMapper;
    @Mock
    private TradeExecutionApplicationService execution;
    @Mock
    private QuantPositionMapper positionMapper;
    @Mock
    private LiveOrderDispatcher dispatcher;

    @Test
    void occupiedAccountSymbolGatePreventsSystemStopReplacementSideEffects() {
        var service = new ProtectionOrderService(gateway, protectionMapper, execution);
        service.setLiveOrderDispatcher(dispatcher);
        service.setQuantPositionMapper(positionMapper);
        service.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));

        var credentialEntity = new QuantCredential();
        credentialEntity.setId(1L);
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE");
        when(execution.requireCredential(1L)).thenReturn(credentialEntity);
        when(execution.toCredential(credentialEntity)).thenReturn(credential);
        when(gateway.queryTradingRuleForProtection(any(), eq("BTCUSDT"))).thenReturn(
            new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"),
                new BigDecimal("0.001"), new BigDecimal("0.001"), BigDecimal.ONE, "TRADING"));

        var position = new QuantPosition();
        position.setId(10L);
        position.setCredentialId(1L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide("LONG");
        position.setEntryPrice(new BigDecimal("100"));
        position.setQuantity(BigDecimal.ONE);
        when(positionMapper.selectById(10L)).thenReturn(position);
        when(gateway.queryPositions(credential, "BTCUSDT")).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE,
                new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO,
                new BigDecimal("10"), 10, null, null, Instant.now())));

        var old = new QuantProtectionOrder();
        old.setId(20L);
        old.setCredentialId(1L);
        old.setPositionId(10L);
        old.setSymbol("BTCUSDT");
        old.setPositionSide("LONG");
        old.setProtectionType("EXCHANGE_CONDITIONAL");
        old.setOrderType("STOP_MARKET");
        old.setWorkingType("MARK_PRICE");
        old.setQuantity(new BigDecimal("2"));
        old.setStopPrice(new BigDecimal("90"));
        old.setExecutedQuantity(BigDecimal.ZERO);
        old.setExchangeOrderId(500L);
        old.setClientOrderId("QHARD_old");
        old.setStatus("WORKING");
        old.setCreatedAtEpochMillis(1000L);
        when(protectionMapper.selectOne(any())).thenReturn(old);

        var exchangeStop = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 500L,
            "QHARD_old", "NEW", "SELL", "LONG", "STOP_MARKET", new BigDecimal("2"),
            new BigDecimal("90"), Instant.now(), BigDecimal.ZERO, Boolean.FALSE, Boolean.FALSE,
            null, null, Instant.now(), null, "MARK_PRICE");
        when(gateway.queryProtectionOrder(credential, 500L, "QHARD_old", "BTCUSDT", 1000L))
            .thenReturn(exchangeStop);
        when(dispatcher.activeProtectionDispatches(1L, "BTCUSDT")).thenReturn(List.of());
        when(dispatcher.tryAcquireEntryProtectionCleanup(1L, "BTCUSDT")).thenReturn(null);

        int replaced = service.reconcileUnownedSystemStopQuantities(1L, credential, "BTCUSDT", List.of(exchangeStop));

        assertEquals(0, replaced);
        verify(dispatcher).tryAcquireEntryProtectionCleanup(1L, "BTCUSDT");
        verify(protectionMapper, never()).insert(any(QuantProtectionOrder.class));
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void changedPositionQuantityUnderReplacementLeaseKeepsOldProtectionAndDoesNotCompleteLease() {
        var service = new ProtectionOrderService(gateway, protectionMapper, execution);
        service.setLiveOrderDispatcher(dispatcher);
        service.setQuantPositionMapper(positionMapper);
        service.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));

        var credentialEntity = new QuantCredential();
        credentialEntity.setId(1L);
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE");
        when(execution.requireCredential(1L)).thenReturn(credentialEntity);
        when(execution.toCredential(credentialEntity)).thenReturn(credential);
        when(gateway.queryTradingRuleForProtection(any(), eq("BTCUSDT"))).thenReturn(
            new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"),
                new BigDecimal("0.001"), new BigDecimal("0.001"), BigDecimal.ONE, "TRADING"));

        var position = new QuantPosition();
        position.setId(10L);
        position.setCredentialId(1L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide("LONG");
        position.setEntryPrice(new BigDecimal("100"));
        position.setQuantity(BigDecimal.ONE);
        when(positionMapper.selectById(10L)).thenReturn(position);
        when(gateway.queryPositions(credential, "BTCUSDT")).thenReturn(
            List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE,
                new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO,
                new BigDecimal("10"), 10, null, null, Instant.now())),
            List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("0.5"),
                new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO,
                new BigDecimal("5"), 10, null, null, Instant.now())));

        var old = new QuantProtectionOrder();
        old.setId(20L);
        old.setCredentialId(1L);
        old.setPositionId(10L);
        old.setSymbol("BTCUSDT");
        old.setPositionSide("LONG");
        old.setProtectionType("EXCHANGE_CONDITIONAL");
        old.setOrderType("STOP_MARKET");
        old.setWorkingType("MARK_PRICE");
        old.setQuantity(new BigDecimal("2"));
        old.setStopPrice(new BigDecimal("90"));
        old.setExecutedQuantity(BigDecimal.ZERO);
        old.setExchangeOrderId(500L);
        old.setClientOrderId("QHARD_old");
        old.setStatus("WORKING");
        old.setCreatedAtEpochMillis(1000L);
        when(protectionMapper.selectOne(any())).thenReturn(old);

        var exchangeStop = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 500L,
            "QHARD_old", "NEW", "SELL", "LONG", "STOP_MARKET", new BigDecimal("2"),
            new BigDecimal("90"), Instant.now(), BigDecimal.ZERO, Boolean.FALSE, Boolean.FALSE,
            null, null, Instant.now(), null, "MARK_PRICE");
        when(gateway.queryProtectionOrder(credential, 500L, "QHARD_old", "BTCUSDT", 1000L))
            .thenReturn(exchangeStop);
        when(dispatcher.activeProtectionDispatches(1L, "BTCUSDT")).thenReturn(List.of());
        var lease = mock(LiveOrderDispatcher.EntryProtectionCleanupLease.class);
        var scope = mock(LiveOrderDispatcher.EntryProtectionCleanupScope.class);
        when(dispatcher.tryAcquireEntryProtectionCleanup(1L, "BTCUSDT")).thenReturn(lease);
        when(lease.activateForProtectionReplacement()).thenReturn(scope);

        int replaced = service.reconcileUnownedSystemStopQuantities(1L, credential, "BTCUSDT", List.of(exchangeStop));

        assertEquals(0, replaced);
        verify(lease).check();
        verify(lease, never()).complete();
        verify(protectionMapper, never()).insert(any(QuantProtectionOrder.class));
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }


    @Test
    void unknownOldStopCancelKeepsReplacementLeaseUntilTerminalVerification() {
        var service = new ProtectionOrderService(gateway, protectionMapper, execution);
        service.setLiveOrderDispatcher(dispatcher);
        service.setQuantPositionMapper(positionMapper);
        service.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));

        var credentialEntity = new QuantCredential();
        credentialEntity.setId(1L);
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE");
        when(execution.requireCredential(1L)).thenReturn(credentialEntity);
        when(execution.toCredential(credentialEntity)).thenReturn(credential);
        when(gateway.queryTradingRuleForProtection(any(), eq("BTCUSDT"))).thenReturn(
            new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"),
                new BigDecimal("0.001"), new BigDecimal("0.001"), BigDecimal.ONE, "TRADING"));

        var position = new QuantPosition();
        position.setId(10L);
        position.setCredentialId(1L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide("LONG");
        position.setEntryPrice(new BigDecimal("100"));
        position.setQuantity(BigDecimal.ONE);
        when(positionMapper.selectById(10L)).thenReturn(position);
        var fullPosition = List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE,
            new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO,
            new BigDecimal("10"), 10, null, null, Instant.now()));
        when(gateway.queryPositions(credential, "BTCUSDT")).thenReturn(fullPosition, fullPosition, fullPosition);

        var old = new QuantProtectionOrder();
        old.setId(20L);
        old.setCredentialId(1L);
        old.setPositionId(10L);
        old.setSymbol("BTCUSDT");
        old.setPositionSide("LONG");
        old.setProtectionType("EXCHANGE_CONDITIONAL");
        old.setOrderType("STOP_MARKET");
        old.setWorkingType("MARK_PRICE");
        old.setQuantity(new BigDecimal("2"));
        old.setStopPrice(new BigDecimal("90"));
        old.setExecutedQuantity(BigDecimal.ZERO);
        old.setExchangeOrderId(500L);
        old.setClientOrderId("QHARD_old");
        old.setStatus("WORKING");
        old.setCreatedAtEpochMillis(1000L);
        when(protectionMapper.selectOne(any())).thenReturn(old, (QuantProtectionOrder) null);
        doAnswer(invocation -> {
            ((QuantProtectionOrder) invocation.getArgument(0)).setId(30L);
            return 1;
        }).when(protectionMapper).insert(any(QuantProtectionOrder.class));
        when(protectionMapper.update(any(QuantProtectionOrder.class), any())).thenReturn(1);

        var cancelSent = new java.util.concurrent.atomic.AtomicBoolean();
        var replacementRequest = new java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest>();
        when(gateway.placeProtectionOrder(any())).thenAnswer(invocation -> {
            var request = invocation.getArgument(0, ExchangeGateway.ProtectionOrderRequest.class);
            replacementRequest.set(request);
            return new ExchangeGateway.ProtectionOrderResult(600L, request.clientOrderId(), "NEW");
        });
        doAnswer(invocation -> {
            cancelSent.set(true);
            throw new IllegalStateException("模拟旧止损撤单请求超时");
        }).when(gateway).cancelProtectionOrder(any());
        when(gateway.queryProtectionOrder(eq(credential), any(), anyString(), eq("BTCUSDT"), anyLong()))
            .thenAnswer(invocation -> {
                String clientId = invocation.getArgument(2);
                if ("QHARD_old".equals(clientId)) {
                    return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 500L, clientId,
                        "NEW", "SELL", "LONG", "STOP_MARKET",
                        new BigDecimal("2"), new BigDecimal("90"), Instant.now(), BigDecimal.ZERO,
                        Boolean.FALSE, Boolean.FALSE, null, null, Instant.now(), null, "MARK_PRICE");
                }
                var request = replacementRequest.get();
                if (request != null && request.clientOrderId().equals(clientId)) {
                    return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 600L, clientId,
                        "NEW", request.side(), request.positionSide(), request.orderType(), request.quantity(),
                        request.stopPrice(), Instant.now(), BigDecimal.ZERO, Boolean.FALSE, Boolean.FALSE,
                        null, null, Instant.now(), null, request.workingType());
                }
                return null;
            });

        when(dispatcher.activeProtectionDispatches(1L, "BTCUSDT")).thenReturn(List.of());
        var createTicket = new LiveOrderDispatcher.Ticket(1L, "BTCUSDT", "replacement-create");
        var cancelTicket = new LiveOrderDispatcher.Ticket(1L, "BTCUSDT", "old-stop-cancel");
        when(dispatcher.begin(eq(1L), eq("BTCUSDT"), anyString(), anyString(), anyString(), isNull(), isNull()))
            .thenReturn(createTicket, cancelTicket);
        var lease = mock(LiveOrderDispatcher.EntryProtectionCleanupLease.class);
        var scope = mock(LiveOrderDispatcher.EntryProtectionCleanupScope.class);
        when(dispatcher.tryAcquireEntryProtectionCleanup(1L, "BTCUSDT")).thenReturn(lease);
        when(lease.activateForProtectionReplacement()).thenReturn(scope);

        int replaced = service.reconcileUnownedSystemStopQuantities(1L, credential, "BTCUSDT", List.of(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 500L, "QHARD_old", "NEW", "SELL", "LONG",
                "STOP_MARKET", new BigDecimal("2"), new BigDecimal("90"), Instant.now(), BigDecimal.ZERO,
                Boolean.FALSE, Boolean.FALSE, null, null, Instant.now(), null, "MARK_PRICE")));

        assertEquals(0, replaced);
        assertTrue(cancelSent.get());
        verify(gateway).placeProtectionOrder(any(ExchangeGateway.ProtectionOrderRequest.class));
        verify(gateway).cancelProtectionOrder(any(ExchangeGateway.CancelProtectionOrderRequest.class));
        verify(dispatcher).acknowledged(createTicket, 600L);
        verify(dispatcher).unknown(cancelTicket);
        verify(dispatcher, never()).acknowledged(eq(cancelTicket), any());
        verify(lease, times(2)).check();
        verify(lease, never()).complete();
    }


    @Test
    void changedPositionQuantityAfterOldStopCancellationKeepsReplacementAndDoesNotCompleteLease() {
        var service = new ProtectionOrderService(gateway, protectionMapper, execution);
        service.setLiveOrderDispatcher(dispatcher);
        service.setQuantPositionMapper(positionMapper);
        service.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));

        var credentialEntity = new QuantCredential();
        credentialEntity.setId(1L);
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE");
        when(execution.requireCredential(1L)).thenReturn(credentialEntity);
        when(execution.toCredential(credentialEntity)).thenReturn(credential);
        when(gateway.queryTradingRuleForProtection(any(), eq("BTCUSDT"))).thenReturn(
            new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"),
                new BigDecimal("0.001"), new BigDecimal("0.001"), BigDecimal.ONE, "TRADING"));

        var position = new QuantPosition();
        position.setId(10L);
        position.setCredentialId(1L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide("LONG");
        position.setEntryPrice(new BigDecimal("100"));
        position.setQuantity(BigDecimal.ONE);
        when(positionMapper.selectById(10L)).thenReturn(position);
        var fullPosition = List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE,
            new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO,
            new BigDecimal("10"), 10, null, null, Instant.now()));
        var reducedPosition = List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", new BigDecimal("0.5"),
            new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO,
            new BigDecimal("5"), 10, null, null, Instant.now()));
        when(gateway.queryPositions(credential, "BTCUSDT")).thenReturn(fullPosition, fullPosition, fullPosition, reducedPosition);

        var old = new QuantProtectionOrder();
        old.setId(20L);
        old.setCredentialId(1L);
        old.setPositionId(10L);
        old.setSymbol("BTCUSDT");
        old.setPositionSide("LONG");
        old.setProtectionType("EXCHANGE_CONDITIONAL");
        old.setOrderType("STOP_MARKET");
        old.setWorkingType("MARK_PRICE");
        old.setQuantity(new BigDecimal("2"));
        old.setStopPrice(new BigDecimal("90"));
        old.setExecutedQuantity(BigDecimal.ZERO);
        old.setExchangeOrderId(500L);
        old.setClientOrderId("QHARD_old");
        old.setStatus("WORKING");
        old.setCreatedAtEpochMillis(1000L);
        when(protectionMapper.selectOne(any())).thenReturn(old, (QuantProtectionOrder) null);
        doAnswer(invocation -> {
            ((QuantProtectionOrder) invocation.getArgument(0)).setId(30L);
            return 1;
        }).when(protectionMapper).insert(any(QuantProtectionOrder.class));
        when(protectionMapper.update(any(QuantProtectionOrder.class), any())).thenReturn(1);

        var cancelSent = new java.util.concurrent.atomic.AtomicBoolean();
        var replacementRequest = new java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest>();
        when(gateway.placeProtectionOrder(any())).thenAnswer(invocation -> {
            var request = invocation.getArgument(0, ExchangeGateway.ProtectionOrderRequest.class);
            replacementRequest.set(request);
            return new ExchangeGateway.ProtectionOrderResult(600L, request.clientOrderId(), "NEW");
        });
        doAnswer(invocation -> {
            cancelSent.set(true);
            return null;
        }).when(gateway).cancelProtectionOrder(any());
        when(gateway.queryProtectionOrder(eq(credential), any(), anyString(), eq("BTCUSDT"), anyLong()))
            .thenAnswer(invocation -> {
                String clientId = invocation.getArgument(2);
                if ("QHARD_old".equals(clientId)) {
                    return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 500L, clientId,
                        cancelSent.get() ? "CANCELED" : "NEW", "SELL", "LONG", "STOP_MARKET",
                        new BigDecimal("2"), new BigDecimal("90"), Instant.now(), BigDecimal.ZERO,
                        Boolean.FALSE, Boolean.FALSE, null, null, Instant.now(), null, "MARK_PRICE");
                }
                var request = replacementRequest.get();
                if (request != null && request.clientOrderId().equals(clientId)) {
                    return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 600L, clientId,
                        "NEW", request.side(), request.positionSide(), request.orderType(), request.quantity(),
                        request.stopPrice(), Instant.now(), BigDecimal.ZERO, Boolean.FALSE, Boolean.FALSE,
                        null, null, Instant.now(), null, request.workingType());
                }
                return null;
            });

        when(dispatcher.activeProtectionDispatches(1L, "BTCUSDT")).thenReturn(List.of());
        var createTicket = new LiveOrderDispatcher.Ticket(1L, "BTCUSDT", "replacement-create");
        var cancelTicket = new LiveOrderDispatcher.Ticket(1L, "BTCUSDT", "old-stop-cancel");
        when(dispatcher.begin(eq(1L), eq("BTCUSDT"), anyString(), anyString(), anyString(), isNull(), isNull()))
            .thenReturn(createTicket, cancelTicket);
        var lease = mock(LiveOrderDispatcher.EntryProtectionCleanupLease.class);
        var scope = mock(LiveOrderDispatcher.EntryProtectionCleanupScope.class);
        when(dispatcher.tryAcquireEntryProtectionCleanup(1L, "BTCUSDT")).thenReturn(lease);
        when(lease.activateForProtectionReplacement()).thenReturn(scope);

        int replaced = service.reconcileUnownedSystemStopQuantities(1L, credential, "BTCUSDT", List.of(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 500L, "QHARD_old", "NEW", "SELL", "LONG",
                "STOP_MARKET", new BigDecimal("2"), new BigDecimal("90"), Instant.now(), BigDecimal.ZERO,
                Boolean.FALSE, Boolean.FALSE, null, null, Instant.now(), null, "MARK_PRICE")));

        assertEquals(0, replaced);
        assertTrue(cancelSent.get());
        verify(gateway).placeProtectionOrder(any(ExchangeGateway.ProtectionOrderRequest.class));
        verify(gateway).cancelProtectionOrder(any(ExchangeGateway.CancelProtectionOrderRequest.class));
        verify(lease, times(2)).check();
        verify(lease, never()).complete();
    }


    @Test
    void recoveryRetriesUnknownProtectionCancelAndReleasesOnlyAfterVerifiedTerminal() {
        var service = new ProtectionOrderService(gateway, protectionMapper, execution);
        service.setLiveOrderDispatcher(dispatcher);

        var credentialEntity = new QuantCredential();
        credentialEntity.setId(1L);
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE");
        when(execution.requireCredential(1L)).thenReturn(credentialEntity);
        when(execution.toCredential(credentialEntity)).thenReturn(credential);

        var old = new QuantProtectionOrder();
        old.setId(20L);
        old.setCredentialId(1L);
        old.setPositionId(10L);
        old.setSymbol("BTCUSDT");
        old.setPositionSide("LONG");
        old.setProtectionType("EXCHANGE_CONDITIONAL");
        old.setOrderType("STOP_MARKET");
        old.setWorkingType("MARK_PRICE");
        old.setQuantity(new BigDecimal("2"));
        old.setStopPrice(new BigDecimal("90"));
        old.setExecutedQuantity(BigDecimal.ZERO);
        old.setExchangeOrderId(500L);
        old.setClientOrderId("QHARD_old");
        old.setStatus("WORKING");
        old.setCreatedAtEpochMillis(1000L);
        when(protectionMapper.selectOne(any())).thenReturn(old);
        when(protectionMapper.update(any(QuantProtectionOrder.class), any())).thenReturn(1);

        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "old-stop-cancel",
            "PROTECT_CANCEL", "QHARD_old", "UNKNOWN", null);
        when(dispatcher.activeProtectionCancels(1L, "BTCUSDT")).thenReturn(List.of(active));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "old-stop-cancel", "QHARD_old", 500L)).thenReturn(true);

        var cancelAttempted = new java.util.concurrent.atomic.AtomicBoolean();
        var activeSnapshot = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 500L, "QHARD_old",
            "NEW", "SELL", "LONG", "STOP_MARKET", new BigDecimal("2"), new BigDecimal("90"),
            Instant.ofEpochMilli(1000L), BigDecimal.ZERO, Boolean.FALSE, Boolean.FALSE,
            null, null, Instant.ofEpochMilli(1000L), null, "MARK_PRICE");
        var canceledSnapshot = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 500L, "QHARD_old",
            "CANCELED", "SELL", "LONG", "STOP_MARKET", new BigDecimal("2"), new BigDecimal("90"),
            Instant.now(), BigDecimal.ZERO, Boolean.FALSE, Boolean.FALSE,
            null, null, Instant.ofEpochMilli(1000L), null, "MARK_PRICE");
        when(gateway.queryProtectionOrder(eq(credential), any(), eq("QHARD_old"), eq("BTCUSDT"), anyLong()))
            .thenAnswer(invocation -> cancelAttempted.get() ? canceledSnapshot : activeSnapshot);
        doAnswer(invocation -> {
            cancelAttempted.set(true);
            throw new IllegalStateException("模拟原撤单请求仍无回执");
        }).when(gateway).cancelProtectionOrder(any());

        int recovered = service.recoverUnresolvedProtectionCancels(1L, "BTCUSDT");

        assertEquals(1, recovered);
        assertTrue(cancelAttempted.get());
        assertEquals("CANCELED", old.getStatus());
        verify(gateway).cancelProtectionOrder(org.mockito.ArgumentMatchers.argThat(request ->
            Long.valueOf(500L).equals(request.orderId())
                && "QHARD_old".equals(request.clientOrderId()) && request.live()));
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "old-stop-cancel", "QHARD_old", 500L);
    }


    @Test
    void successfulSystemStopReplacementCompletesCleanupLease() {
        var service = new ProtectionOrderService(gateway, protectionMapper, execution);
        service.setLiveOrderDispatcher(dispatcher);
        service.setQuantPositionMapper(positionMapper);
        service.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));

        var credentialEntity = new QuantCredential();
        credentialEntity.setId(1L);
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE");
        when(execution.requireCredential(1L)).thenReturn(credentialEntity);
        when(execution.toCredential(credentialEntity)).thenReturn(credential);
        when(gateway.queryTradingRuleForProtection(any(), eq("BTCUSDT"))).thenReturn(
            new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"),
                new BigDecimal("0.001"), new BigDecimal("0.001"), BigDecimal.ONE, "TRADING"));

        var position = new QuantPosition();
        position.setId(10L);
        position.setCredentialId(1L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide("LONG");
        position.setEntryPrice(new BigDecimal("100"));
        position.setQuantity(BigDecimal.ONE);
        when(positionMapper.selectById(10L)).thenReturn(position);
        var fullPosition = List.of(new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE,
            new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ZERO,
            new BigDecimal("10"), 10, null, null, Instant.now()));
        when(gateway.queryPositions(credential, "BTCUSDT")).thenReturn(fullPosition, fullPosition, fullPosition, fullPosition);

        var old = new QuantProtectionOrder();
        old.setId(20L);
        old.setCredentialId(1L);
        old.setPositionId(10L);
        old.setSymbol("BTCUSDT");
        old.setPositionSide("LONG");
        old.setProtectionType("EXCHANGE_CONDITIONAL");
        old.setOrderType("STOP_MARKET");
        old.setWorkingType("MARK_PRICE");
        old.setQuantity(new BigDecimal("2"));
        old.setStopPrice(new BigDecimal("90"));
        old.setExecutedQuantity(BigDecimal.ZERO);
        old.setExchangeOrderId(500L);
        old.setClientOrderId("QHARD_old");
        old.setStatus("WORKING");
        old.setCreatedAtEpochMillis(1000L);
        when(protectionMapper.selectOne(any())).thenReturn(old, (QuantProtectionOrder) null);
        doAnswer(invocation -> {
            ((QuantProtectionOrder) invocation.getArgument(0)).setId(30L);
            return 1;
        }).when(protectionMapper).insert(any(QuantProtectionOrder.class));
        when(protectionMapper.update(any(QuantProtectionOrder.class), any())).thenReturn(1);

        var cancelSent = new java.util.concurrent.atomic.AtomicBoolean();
        var replacementRequest = new java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest>();
        when(gateway.placeProtectionOrder(any())).thenAnswer(invocation -> {
            var request = invocation.getArgument(0, ExchangeGateway.ProtectionOrderRequest.class);
            replacementRequest.set(request);
            return new ExchangeGateway.ProtectionOrderResult(600L, request.clientOrderId(), "NEW");
        });
        doAnswer(invocation -> {
            cancelSent.set(true);
            return null;
        }).when(gateway).cancelProtectionOrder(any());
        when(gateway.queryProtectionOrder(eq(credential), any(), anyString(), eq("BTCUSDT"), anyLong()))
            .thenAnswer(invocation -> {
                String clientId = invocation.getArgument(2);
                if ("QHARD_old".equals(clientId)) {
                    return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 500L, clientId,
                        cancelSent.get() ? "CANCELED" : "NEW", "SELL", "LONG", "STOP_MARKET",
                        new BigDecimal("2"), new BigDecimal("90"), Instant.now(), BigDecimal.ZERO,
                        Boolean.FALSE, Boolean.FALSE, null, null, Instant.now(), null, "MARK_PRICE");
                }
                var request = replacementRequest.get();
                if (request != null && request.clientOrderId().equals(clientId)) {
                    return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 600L, clientId,
                        "NEW", request.side(), request.positionSide(), request.orderType(), request.quantity(),
                        request.stopPrice(), Instant.now(), BigDecimal.ZERO, Boolean.FALSE, Boolean.FALSE,
                        null, null, Instant.now(), null, request.workingType());
                }
                return null;
            });

        when(dispatcher.activeProtectionDispatches(1L, "BTCUSDT")).thenReturn(List.of());
        var createTicket = new LiveOrderDispatcher.Ticket(1L, "BTCUSDT", "replacement-create");
        var cancelTicket = new LiveOrderDispatcher.Ticket(1L, "BTCUSDT", "old-stop-cancel");
        when(dispatcher.begin(eq(1L), eq("BTCUSDT"), anyString(), anyString(), anyString(), isNull(), isNull()))
            .thenReturn(createTicket, cancelTicket);
        var lease = mock(LiveOrderDispatcher.EntryProtectionCleanupLease.class);
        var scope = mock(LiveOrderDispatcher.EntryProtectionCleanupScope.class);
        when(dispatcher.tryAcquireEntryProtectionCleanup(1L, "BTCUSDT")).thenReturn(lease);
        when(lease.activateForProtectionReplacement()).thenReturn(scope);

        int replaced = service.reconcileUnownedSystemStopQuantities(1L, credential, "BTCUSDT", List.of(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 500L, "QHARD_old", "NEW", "SELL", "LONG",
                "STOP_MARKET", new BigDecimal("2"), new BigDecimal("90"), Instant.now(), BigDecimal.ZERO,
                Boolean.FALSE, Boolean.FALSE, null, null, Instant.now(), null, "MARK_PRICE")));

        assertEquals(1, replaced);
        assertTrue(cancelSent.get());
        assertEquals("CANCELED", old.getStatus());
        verify(gateway).placeProtectionOrder(any(ExchangeGateway.ProtectionOrderRequest.class));
        verify(gateway).cancelProtectionOrder(any(ExchangeGateway.CancelProtectionOrderRequest.class));
        verify(dispatcher).acknowledged(createTicket, 600L);
        verify(dispatcher).acknowledged(cancelTicket, 500L);
        verify(lease, times(3)).check();
        verify(lease).complete();
    }


    @Test
    void recoveryRetriesUnknownProtectionCancelAndReleasesOnlyAfterVerifiedTerminal() {
        var service = new ProtectionOrderService(gateway, protectionMapper, execution);
        service.setLiveOrderDispatcher(dispatcher);

        var credentialEntity = new QuantCredential();
        credentialEntity.setId(1L);
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE");
        when(execution.requireCredential(1L)).thenReturn(credentialEntity);
        when(execution.toCredential(credentialEntity)).thenReturn(credential);

        var old = new QuantProtectionOrder();
        old.setId(20L);
        old.setCredentialId(1L);
        old.setPositionId(10L);
        old.setSymbol("BTCUSDT");
        old.setPositionSide("LONG");
        old.setProtectionType("EXCHANGE_CONDITIONAL");
        old.setOrderType("STOP_MARKET");
        old.setWorkingType("MARK_PRICE");
        old.setQuantity(new BigDecimal("2"));
        old.setStopPrice(new BigDecimal("90"));
        old.setExecutedQuantity(BigDecimal.ZERO);
        old.setExchangeOrderId(500L);
        old.setClientOrderId("QHARD_old");
        old.setStatus("WORKING");
        old.setCreatedAtEpochMillis(1000L);
        when(protectionMapper.selectOne(any())).thenReturn(old);
        when(protectionMapper.update(any(QuantProtectionOrder.class), any())).thenReturn(1);

        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "old-stop-cancel",
            "PROTECT_CANCEL", "QHARD_old", "UNKNOWN", null);
        when(dispatcher.activeProtectionCancels(1L, "BTCUSDT")).thenReturn(List.of(active));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "old-stop-cancel", "QHARD_old", 500L)).thenReturn(true);

        var cancelAttempted = new java.util.concurrent.atomic.AtomicBoolean();
        var activeSnapshot = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 500L, "QHARD_old",
            "NEW", "SELL", "LONG", "STOP_MARKET", new BigDecimal("2"), new BigDecimal("90"),
            Instant.ofEpochMilli(1000L), BigDecimal.ZERO, Boolean.FALSE, Boolean.FALSE,
            null, null, Instant.ofEpochMilli(1000L), null, "MARK_PRICE");
        var canceledSnapshot = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 500L, "QHARD_old",
            "CANCELED", "SELL", "LONG", "STOP_MARKET", new BigDecimal("2"), new BigDecimal("90"),
            Instant.now(), BigDecimal.ZERO, Boolean.FALSE, Boolean.FALSE,
            null, null, Instant.ofEpochMilli(1000L), null, "MARK_PRICE");
        when(gateway.queryProtectionOrder(eq(credential), any(), eq("QHARD_old"), eq("BTCUSDT"), anyLong()))
            .thenAnswer(invocation -> cancelAttempted.get() ? canceledSnapshot : activeSnapshot);
        doAnswer(invocation -> {
            cancelAttempted.set(true);
            throw new IllegalStateException("模拟原撤单请求仍无回执");
        }).when(gateway).cancelProtectionOrder(any());

        int recovered = service.recoverUnresolvedProtectionCancels(1L, "BTCUSDT");

        assertEquals(1, recovered);
        assertTrue(cancelAttempted.get());
        assertEquals("CANCELED", old.getStatus());
        verify(gateway).cancelProtectionOrder(org.mockito.ArgumentMatchers.argThat(request ->
            Long.valueOf(500L).equals(request.orderId())
                && "QHARD_old".equals(request.clientOrderId()) && request.live()));
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "old-stop-cancel", "QHARD_old", 500L);
    }

}
