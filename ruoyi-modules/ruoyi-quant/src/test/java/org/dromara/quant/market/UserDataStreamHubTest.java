package org.dromara.quant.market;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@Tag("dev")
class UserDataStreamHubTest {
    @Test
    void deferredKeepAliveDoesNotCloseHealthySession() throws Exception {
        assertThrottledKeepAlivePreservesSession(new org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException(1000));
    }

    @Test
    void exchangeRateLimitedKeepAliveDoesNotCloseHealthySession() throws Exception {
        assertThrottledKeepAlivePreservesSession(new org.dromara.quant.exchange.ExchangeMarketPort.RateLimitException("KEEPALIVE", 429, -1003, "rate limited", 1000));
    }

    private void assertThrottledKeepAlivePreservesSession(RuntimeException keepAliveFailure) throws Exception {
        var gateway = mock(ExchangeGateway.class);
        var execution = mock(TradeExecutionApplicationService.class);
        var positions = mock(AccountPositionCache.class);
        var balances = mock(AccountBalanceCache.class);
        var preparation = mock(org.dromara.quant.execution.TradingPreparationService.class);
        var credential = new QuantCredential();
        credential.setId(70L);
        credential.setRunMode("TESTNET");
        var exchange = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        var session = mock(ExchangeGateway.UserDataStreamSession.class);
        when(execution.toCredential(credential)).thenReturn(exchange);
        when(gateway.subscribeUserData(eq(exchange), any())).thenReturn(session);
        when(session.isConnected()).thenReturn(true);
        when(session.startedAt()).thenReturn(Instant.now());
        doThrow(keepAliveFailure).when(session).keepAlive();
        var hub = new UserDataStreamHub(gateway, execution, positions, balances, preparation);
        try {
            hub.subscribe(credential, ignored -> {
            });
            var streams = (java.util.Map<Long, ?>) org.springframework.test.util.ReflectionTestUtils.getField(hub, "streams");
            Object stream = streams.get(70L);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(stream, "keepAlive");

            verify(session, never()).close();
            verify(positions, never()).disconnect(70L);
            verify(balances, never()).disconnect(70L);
            assertNotNull(org.springframework.test.util.ReflectionTestUtils.getField(stream, "keepaliveRetryTask"));
        } finally {
            hub.destroy();
        }
    }

    @Test
    void missedKeepAliveSafetyDeadlineDisconnectsCachesAndRestartsSession() throws Exception {
        var gateway = mock(ExchangeGateway.class);
        var execution = mock(TradeExecutionApplicationService.class);
        var positions = mock(AccountPositionCache.class);
        var balances = mock(AccountBalanceCache.class);
        var preparation = mock(org.dromara.quant.execution.TradingPreparationService.class);
        var credential = new QuantCredential();
        credential.setId(71L);
        credential.setRunMode("TESTNET");
        var exchange = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        var session = mock(ExchangeGateway.UserDataStreamSession.class);
        when(execution.toCredential(credential)).thenReturn(exchange);
        when(gateway.subscribeUserData(eq(exchange), any())).thenReturn(session);
        when(session.isConnected()).thenReturn(true);
        doThrow(new org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException(1000)).when(session).keepAlive();
        var hub = new UserDataStreamHub(gateway, execution, positions, balances, preparation);
        try {
            hub.subscribe(credential, ignored -> {
            });
            var streams = (java.util.Map<Long, ?>) org.springframework.test.util.ReflectionTestUtils.getField(hub, "streams");
            Object stream = streams.get(71L);
            org.springframework.test.util.ReflectionTestUtils.setField(stream, "lastKeepaliveSuccessAt", Instant.now().minus(java.time.Duration.ofMinutes(56)));
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(stream, "keepAlive");

            verify(session).close();
            verify(positions).disconnect(71L);
            verify(balances).disconnect(71L);
        } finally {
            hub.destroy();
        }
    }

    @Test
    void deferredStreamStartUsesRetryAfterInsteadOfHealthCheckRetryLoop() {
        var gateway = mock(ExchangeGateway.class);
        var execution = mock(TradeExecutionApplicationService.class);
        var credential = new QuantCredential();
        credential.setId(73L);
        credential.setRunMode("TESTNET");
        var exchange = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        when(execution.toCredential(credential)).thenReturn(exchange);
        when(gateway.subscribeUserData(eq(exchange), any())).thenThrow(new org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException(60_000));
        var hub = new UserDataStreamHub(gateway, execution, mock(AccountPositionCache.class), mock(AccountBalanceCache.class),
            mock(org.dromara.quant.execution.TradingPreparationService.class));
        try {
            hub.subscribe(credential, ignored -> {
            });
            hub.healthCheck();

            verify(gateway, times(1)).subscribeUserData(eq(exchange), any());
            var streams = (java.util.Map<Long, ?>) org.springframework.test.util.ReflectionTestUtils.getField(hub, "streams");
            assertNotNull(org.springframework.test.util.ReflectionTestUtils.getField(streams.get(73L), "startRetryTask"));
        } finally {
            hub.destroy();
        }
    }

    @Test
    void rawSessionDoesNotPublishConnectedUntilTransportConfirmsHandshake() throws Exception {
        var gateway = mock(ExchangeGateway.class);
        var execution = mock(TradeExecutionApplicationService.class);
        var credential = new QuantCredential();
        credential.setId(75L);
        credential.setRunMode("TESTNET");
        var exchange = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        when(execution.toCredential(credential)).thenReturn(exchange);
        var receiver = new AtomicReference<Consumer<ExchangeGateway.UserDataEvent>>();
        var connected = new java.util.concurrent.atomic.AtomicBoolean(false);
        when(gateway.subscribeUserData(eq(exchange), any())).thenAnswer(invocation -> {
            receiver.set(invocation.getArgument(1));
            return new ExchangeGateway.UserDataStreamSession("test", Instant.now(), () -> {
            }, () -> {
            }, connected::get);
        });
        var connectedEvent = new java.util.concurrent.CountDownLatch(1);
        var hub = new UserDataStreamHub(gateway, execution, mock(AccountPositionCache.class),
            mock(AccountBalanceCache.class), mock(org.dromara.quant.execution.TradingPreparationService.class));
        try {
            hub.subscribe(credential, event -> {
                if ("CONNECTED".equals(event.eventType())) {
                    connectedEvent.countDown();
                }
            });

            assertFalse(connectedEvent.await(100, java.util.concurrent.TimeUnit.MILLISECONDS),
                "listenKey/session allocation must not be treated as a completed WebSocket handshake");
            connected.set(true);
            receiver.get().accept(new ExchangeGateway.UserDataEvent("CONNECTED", Instant.now(), null));

            assertTrue(connectedEvent.await(2, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            hub.destroy();
        }
    }

    @Test
    void transientListenKeyNetworkFailureSchedulesExponentialRetry() {
        var gateway = mock(ExchangeGateway.class);
        var execution = mock(TradeExecutionApplicationService.class);
        var credential = new QuantCredential();
        credential.setId(76L);
        credential.setRunMode("LIVE");
        var exchange = new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE");
        when(execution.toCredential(credential)).thenReturn(exchange);
        when(gateway.subscribeUserData(eq(exchange), any())).thenThrow(
            new org.dromara.quant.exchange.ExchangeTradingPort.ExchangeRequestException(
                "START_USER_DATA_STREAM", 0, null, "network failure", "com.binance.connector.client.common.ApiException", "java.io.EOFException"));
        var hub = new UserDataStreamHub(gateway, execution, mock(AccountPositionCache.class),
            mock(AccountBalanceCache.class), mock(org.dromara.quant.execution.TradingPreparationService.class));
        var lease = mock(org.dromara.quant.reconcile.LiveUserStreamLeaseService.class);
        when(lease.owns(76L, 1L)).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(hub, "streamLease", lease);
        try {
            hub.registerLeaseOwner(76L, 1L);
            hub.subscribe(credential, ignored -> {
            });

            var streams = (java.util.Map<Long, ?>) org.springframework.test.util.ReflectionTestUtils.getField(hub, "streams");
            Object stream = streams.get(76L);
            assertNotNull(org.springframework.test.util.ReflectionTestUtils.getField(stream, "startRetryTask"));
            assertEquals(1, org.springframework.test.util.ReflectionTestUtils.getField(stream, "startFailureCount"));
            hub.healthCheck();
            verify(gateway, times(1)).subscribeUserData(eq(exchange), any());
        } finally {
            hub.destroy();
        }
    }

    @Test
    void testnetOrderFillEventReachesStrategyListenerAndAccountCaches() throws Exception {
        var gateway = mock(ExchangeGateway.class);
        var execution = mock(TradeExecutionApplicationService.class);
        var positionCache = mock(AccountPositionCache.class);
        var balanceCache = mock(AccountBalanceCache.class);
        var preparation = mock(org.dromara.quant.execution.TradingPreparationService.class);
        var credential = new QuantCredential();
        credential.setId(72L);
        credential.setRunMode("TESTNET");
        var exchange = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        when(execution.toCredential(credential)).thenReturn(exchange);
        var receiver = new AtomicReference<Consumer<ExchangeGateway.UserDataEvent>>();
        when(gateway.subscribeUserData(eq(exchange), any())).thenAnswer(invocation -> {
            receiver.set(invocation.getArgument(1));
            return new ExchangeGateway.UserDataStreamSession("test", Instant.now(), () -> {
            }, () -> {
            }, () -> true);
        });
        var tradeNotifications = mock(org.dromara.quant.notification.QuantTradeNotificationService.class);
        var decisionLogs = mock(org.dromara.quant.decision.TradeDecisionLogService.class);
        var hub = new UserDataStreamHub(gateway, execution, positionCache, balanceCache, preparation);
        org.springframework.test.util.ReflectionTestUtils.setField(hub, "tradeNotifications", tradeNotifications);
        org.springframework.test.util.ReflectionTestUtils.setField(hub, "decisionLogs", decisionLogs);
        var proofFence = new org.dromara.quant.reconcile.TestnetOpeningReadFence();
        org.springframework.test.util.ReflectionTestUtils.setField(hub, "testnetOpeningReadFence", proofFence);
        var forwarded = new java.util.concurrent.CountDownLatch(1);
        try {
            var subscription = hub.subscribe(credential, event -> {
                if ("ORDER_TRADE_UPDATE".equals(event.eventType())) {
                    forwarded.countDown();
                }
            });
            Long before = proofFence.capture(72L);
            assertNotNull(before);
            var fill = new ExchangeGateway.UserDataEvent("ORDER_TRADE_UPDATE", Instant.now(), "{\"e\":\"ORDER_TRADE_UPDATE\",\"o\":{\"X\":\"FILLED\"}}");
            receiver.get().accept(fill);
            assertFalse(proofFence.runIfCurrent(72L, before, () -> { throw new AssertionError("obsolete proof"); }));
            verify(decisionLogs).privateEvent(72L, fill);
            var eventOrder = inOrder(tradeNotifications, positionCache, balanceCache, preparation);
            eventOrder.verify(tradeNotifications).captureCloseSnapshotFromUserDataEvent(72L, exchange, fill);
            eventOrder.verify(positionCache).onEvent(72L, fill);
            eventOrder.verify(balanceCache).onEvent(72L, fill);
            eventOrder.verify(preparation).onEvent(72L, fill);
            var accountUpdate = new ExchangeGateway.UserDataEvent("ACCOUNT_UPDATE", Instant.now(),
                "{\"e\":\"ACCOUNT_UPDATE\",\"a\":{\"m\":\"ORDER\"}}");
            receiver.get().accept(accountUpdate);
            verify(tradeNotifications).captureCloseSnapshotFromUserDataEvent(72L, exchange, accountUpdate);
            assertTrue(forwarded.await(2, java.util.concurrent.TimeUnit.SECONDS), "TESTNET order fill must reach the strategy reconciliation listener");
            verify(gateway, times(1)).subscribeUserData(eq(exchange), any());
            subscription.close();
            assertEquals(null, proofFence.capture(72L));
        } finally {
            hub.destroy();
        }
    }

    @Test
    void subscriptionUpdatesCacheDirectlyAndLastUnsubscribeRemovesIt() throws Exception {
        var gateway = mock(ExchangeGateway.class);
        var execution = mock(TradeExecutionApplicationService.class);
        var cache = mock(AccountPositionCache.class);
        var balanceCache = mock(AccountBalanceCache.class);
        var preparation = mock(org.dromara.quant.execution.TradingPreparationService.class);
        var credential = new QuantCredential();
        credential.setId(1L);
        var exchange = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        when(execution.toCredential(credential)).thenReturn(exchange);
        var receiver = new AtomicReference<Consumer<ExchangeGateway.UserDataEvent>>();
        when(gateway.subscribeUserData(eq(exchange), any())).thenAnswer(invocation -> {
            receiver.set(invocation.getArgument(1));
            return new ExchangeGateway.UserDataStreamSession("test", Instant.now(), () -> {
            }, () -> {
            }, () -> true);
        });
        var hub = new UserDataStreamHub(gateway, execution, cache, balanceCache, preparation);
        try {
            var first = hub.subscribe(credential, event -> {
            });
            var second = hub.subscribe(credential, event -> {
            });
            verify(gateway, times(1)).subscribeUserData(eq(exchange), any());
            var ordered = inOrder(cache, balanceCache, gateway);
            ordered.verify(cache).begin(eq(1L), eq(exchange), any());
            ordered.verify(balanceCache).begin(eq(1L), eq(exchange), any());
            ordered.verify(gateway).subscribeUserData(eq(exchange), any());
            verify(cache).onEvent(eq(1L), argThat(event -> "CONNECTED".equals(event.eventType())));
            verify(balanceCache).onEvent(eq(1L), argThat(event -> "CONNECTED".equals(event.eventType())));
            verify(preparation).onEvent(eq(1L), argThat(event -> "CONNECTED".equals(event.eventType())));
            var event = new ExchangeGateway.UserDataEvent("ACCOUNT_UPDATE", Instant.now(), "{}");
            receiver.get().accept(event);
            // 不等待异步消费队列，接收回调返回时缓存已处理该事件。
            verify(cache).onEvent(1L, event);
            first.close();
            verify(cache, never()).remove(1L);
            verify(balanceCache, never()).remove(1L);
            second.close();
            verify(cache).remove(1L);
            verify(balanceCache).remove(1L);
            verify(preparation).remove(1L);
        } finally {
            hub.destroy();
        }
    }

    @Test
    void expiredLiveStreamReleasesAccountCachesBeforeReplacementCanSubscribe() throws Exception {
        var gateway = mock(ExchangeGateway.class);
        var execution = mock(TradeExecutionApplicationService.class);
        var positions = mock(AccountPositionCache.class);
        var balances = mock(AccountBalanceCache.class);
        var preparation = mock(org.dromara.quant.execution.TradingPreparationService.class);
        var credential = new QuantCredential();
        credential.setId(77L);
        credential.setRunMode("LIVE");
        var exchange = new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE");
        when(execution.toCredential(credential)).thenReturn(exchange);
        var firstSession = mock(ExchangeGateway.UserDataStreamSession.class);
        var secondSession = mock(ExchangeGateway.UserDataStreamSession.class);
        when(firstSession.isConnected()).thenReturn(true);
        when(secondSession.isConnected()).thenReturn(true);
        when(firstSession.startedAt()).thenReturn(Instant.now());
        when(secondSession.startedAt()).thenReturn(Instant.now());
        when(gateway.subscribeUserData(eq(exchange), any())).thenReturn(firstSession, secondSession);

        var oldOwner = new java.util.concurrent.atomic.AtomicBoolean(true);
        var lease = mock(org.dromara.quant.reconcile.LiveUserStreamLeaseService.class);
        when(lease.owns(77L, 1L)).thenAnswer(invocation -> oldOwner.get());
        when(lease.owns(77L, 2L)).thenReturn(true);
        var hub = new UserDataStreamHub(gateway, execution, positions, balances, preparation);
        org.springframework.test.util.ReflectionTestUtils.setField(hub, "streamLease", lease);
        var cleanupStarted = new java.util.concurrent.CountDownLatch(1);
        var allowCleanup = new java.util.concurrent.CountDownLatch(1);
        doAnswer(invocation -> {
            cleanupStarted.countDown();
            if (!allowCleanup.await(2, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IllegalStateException("timed out waiting to finish old stream cleanup");
            }
            return null;
        }).when(positions).remove(77L);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            hub.registerLeaseOwner(77L, 1L);
            hub.subscribe(credential, ignored -> { });

            oldOwner.set(false);
            var healthCheck = executor.submit(hub::healthCheck);
            assertTrue(cleanupStarted.await(2, java.util.concurrent.TimeUnit.SECONDS));
            hub.registerLeaseOwner(77L, 2L);
            var replacementSubscription = executor.submit(() -> hub.subscribe(credential, ignored -> { }));
            Thread.sleep(100);
            assertFalse(replacementSubscription.isDone(),
                "replacement subscription must wait until the expired stream finishes account-cache cleanup");

            allowCleanup.countDown();
            healthCheck.get(2, java.util.concurrent.TimeUnit.SECONDS);
            replacementSubscription.get(2, java.util.concurrent.TimeUnit.SECONDS);

            var ordered = inOrder(positions, balances, gateway);
            ordered.verify(positions).begin(eq(77L), eq(exchange), any());
            ordered.verify(balances).begin(eq(77L), eq(exchange), any());
            ordered.verify(gateway).subscribeUserData(eq(exchange), any());
            ordered.verify(positions).remove(77L);
            ordered.verify(balances).remove(77L);
            ordered.verify(positions).begin(eq(77L), eq(exchange), any());
            ordered.verify(balances).begin(eq(77L), eq(exchange), any());
            ordered.verify(gateway).subscribeUserData(eq(exchange), any());
            verify(gateway, times(2)).subscribeUserData(eq(exchange), any());
            verify(firstSession).close();
            verify(secondSession, never()).close();
        } finally {
            allowCleanup.countDown();
            executor.shutdownNow();
            hub.destroy();
        }
    }

    @Test
    void testnetHealthCheckRecoversRecentCloseSnapshots() {
        var gateway = mock(ExchangeGateway.class);
        var execution = mock(TradeExecutionApplicationService.class);
        var credential = new QuantCredential();
        credential.setId(74L);
        credential.setRunMode("TESTNET");
        var exchange = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        var session = mock(ExchangeGateway.UserDataStreamSession.class);
        when(execution.toCredential(credential)).thenReturn(exchange);
        when(gateway.subscribeUserData(eq(exchange), any())).thenReturn(session);
        when(session.isConnected()).thenReturn(true);
        var tradeNotifications = mock(org.dromara.quant.notification.QuantTradeNotificationService.class);
        var hub = new UserDataStreamHub(gateway, execution, mock(AccountPositionCache.class),
            mock(AccountBalanceCache.class), mock(org.dromara.quant.execution.TradingPreparationService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(hub, "tradeNotifications", tradeNotifications);
        try {
            hub.subscribe(credential, ignored -> {
            });

            hub.healthCheck();

            verify(tradeNotifications).recoverRecentCloseSnapshots(74L, exchange);
        } finally {
            hub.destroy();
        }
    }

    @Test
    void staleLeaseUnregisterCannotRemoveNewEpochRegistration() {
        var gateway = mock(ExchangeGateway.class);
        var execution = mock(TradeExecutionApplicationService.class);
        var lease = mock(org.dromara.quant.reconcile.LiveUserStreamLeaseService.class);
        when(lease.owns(81L, 2L)).thenReturn(true);
        var hub = new UserDataStreamHub(gateway, execution,
            mock(AccountPositionCache.class), mock(AccountBalanceCache.class),
            mock(org.dromara.quant.execution.TradingPreparationService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(hub, "streamLease", lease);
        try {
            hub.registerLeaseOwner(81L, 1L);
            hub.registerLeaseOwner(81L, 2L);
            hub.unregisterLeaseOwner(81L, 1L);

            assertTrue(hub.hasLiveStreamOwnership(81L));
            verify(lease).owns(81L, 2L);
        } finally {
            hub.destroy();
        }
    }

    @Test
    void oldLeaseEpochCallbackCannotPublishAfterNewEpochTakesOwnership() throws Exception {
        var gateway = mock(ExchangeGateway.class);
        var execution = mock(TradeExecutionApplicationService.class);
        var positions = mock(AccountPositionCache.class);
        var balances = mock(AccountBalanceCache.class);
        var preparation = mock(org.dromara.quant.execution.TradingPreparationService.class);
        var lease = mock(org.dromara.quant.reconcile.LiveUserStreamLeaseService.class);
        when(lease.owns(78L, 1L)).thenReturn(true);
        when(lease.owns(78L, 2L)).thenReturn(true);
        var credential = new QuantCredential();
        credential.setId(78L);
        credential.setRunMode("LIVE");
        var exchange = new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE");
        when(execution.toCredential(credential)).thenReturn(exchange);
        var oldCallback = new AtomicReference<Consumer<ExchangeGateway.UserDataEvent>>();
        var newCallback = new AtomicReference<Consumer<ExchangeGateway.UserDataEvent>>();
        var oldSession = mock(ExchangeGateway.UserDataStreamSession.class);
        var newSession = mock(ExchangeGateway.UserDataStreamSession.class);
        when(oldSession.isConnected()).thenReturn(true);
        when(newSession.isConnected()).thenReturn(true);
        when(gateway.subscribeUserData(eq(exchange), any())).thenAnswer(invocation -> {
            Consumer<ExchangeGateway.UserDataEvent> callback = invocation.getArgument(1);
            if (oldCallback.get() == null) {
                oldCallback.set(callback);
                return oldSession;
            }
            newCallback.set(callback);
            return newSession;
        });
        var hub = new UserDataStreamHub(gateway, execution, positions, balances, preparation);
        org.springframework.test.util.ReflectionTestUtils.setField(hub, "streamLease", lease);
        var oldEvents = new java.util.concurrent.atomic.AtomicInteger();
        var newEventReceived = new CountDownLatch(1);
        try {
            hub.registerLeaseOwner(78L, 1L);
            hub.subscribe(credential, event -> {
                if ("ACCOUNT_UPDATE".equals(event.eventType())) {
                    oldEvents.incrementAndGet();
                }
            });

            hub.unregisterLeaseOwner(78L, 1L);
            hub.registerLeaseOwner(78L, 2L);
            hub.subscribe(credential, event -> {
                if ("ACCOUNT_UPDATE".equals(event.eventType())) {
                    newEventReceived.countDown();
                }
            });

            var staleEvent = new ExchangeGateway.UserDataEvent("ACCOUNT_UPDATE", Instant.now(), "{\"old\":true}");
            oldCallback.get().accept(staleEvent);
            assertEquals(0, oldEvents.get());
            verify(positions, never()).onEvent(78L, staleEvent);
            verify(balances, never()).onEvent(78L, staleEvent);
            verify(preparation, never()).onEvent(78L, staleEvent);

            var currentEvent = new ExchangeGateway.UserDataEvent("ACCOUNT_UPDATE", Instant.now(), "{\"new\":true}");
            newCallback.get().accept(currentEvent);
            assertTrue(newEventReceived.await(2, TimeUnit.SECONDS));
            verify(positions).onEvent(78L, currentEvent);
            verify(balances).onEvent(78L, currentEvent);
            verify(preparation).onEvent(78L, currentEvent);
            verify(oldSession).close();
            verify(newSession, never()).close();
        } finally {
            hub.destroy();
        }
    }


    @Test
    void lateOldConsumerFailureCannotInvalidateReplacementAccountCaches() throws Exception {
        var gateway = mock(ExchangeGateway.class);
        var execution = mock(TradeExecutionApplicationService.class);
        var positions = mock(AccountPositionCache.class);
        var balances = mock(AccountBalanceCache.class);
        var preparation = mock(org.dromara.quant.execution.TradingPreparationService.class);
        var lease = mock(org.dromara.quant.reconcile.LiveUserStreamLeaseService.class);
        when(lease.owns(80L, 1L)).thenReturn(true);
        when(lease.owns(80L, 2L)).thenReturn(true);
        var credential = new QuantCredential();
        credential.setId(80L);
        credential.setRunMode("LIVE");
        var exchange = new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE");
        when(execution.toCredential(credential)).thenReturn(exchange);
        var oldCallback = new AtomicReference<Consumer<ExchangeGateway.UserDataEvent>>();
        var newCallback = new AtomicReference<Consumer<ExchangeGateway.UserDataEvent>>();
        var oldSession = mock(ExchangeGateway.UserDataStreamSession.class);
        var newSession = mock(ExchangeGateway.UserDataStreamSession.class);
        when(oldSession.isConnected()).thenReturn(true);
        when(newSession.isConnected()).thenReturn(true);
        when(gateway.subscribeUserData(eq(exchange), any())).thenAnswer(invocation -> {
            Consumer<ExchangeGateway.UserDataEvent> callback = invocation.getArgument(1);
            if (oldCallback.get() == null) {
                oldCallback.set(callback);
                return oldSession;
            }
            newCallback.set(callback);
            return newSession;
        });
        var hub = new UserDataStreamHub(gateway, execution, positions, balances, preparation);
        org.springframework.test.util.ReflectionTestUtils.setField(hub, "streamLease", lease);
        var listenerEntered = new CountDownLatch(1);
        var releaseListener = new CountDownLatch(1);
        var newEventReceived = new CountDownLatch(1);
        try {
            hub.registerLeaseOwner(80L, 1L);
            hub.subscribe(credential, event -> {
                if (!"ACCOUNT_UPDATE".equals(event.eventType())) {
                    return;
                }
                listenerEntered.countDown();
                boolean interrupted = false;
                while (true) {
                    try {
                        releaseListener.await();
                        break;
                    } catch (InterruptedException ex) {
                        interrupted = true;
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
                throw new IllegalStateException("old stream consumer failed after close");
            });

            oldCallback.get().accept(new ExchangeGateway.UserDataEvent("ACCOUNT_UPDATE", Instant.now(), "{}"));
            assertTrue(listenerEntered.await(2, TimeUnit.SECONDS));
            var streams = (java.util.Map<Long, ?>) org.springframework.test.util.ReflectionTestUtils.getField(hub, "streams");
            Object oldStream = streams.get(80L);
            var consumers = (java.util.List<?>) org.springframework.test.util.ReflectionTestUtils.getField(oldStream, "listeners");
            Thread oldWorker = (Thread) org.springframework.test.util.ReflectionTestUtils.getField(consumers.get(0), "worker");

            hub.unregisterLeaseOwner(80L, 1L);
            hub.registerLeaseOwner(80L, 2L);
            hub.subscribe(credential, event -> {
                if ("ACCOUNT_UPDATE".equals(event.eventType())) {
                    newEventReceived.countDown();
                }
            });
            releaseListener.countDown();
            oldWorker.join(2_000L);
            assertFalse(oldWorker.isAlive());

            verify(positions, never()).disconnect(80L);
            verify(balances, never()).disconnect(80L);
            verify(preparation, never()).invalidate(80L);
            verify(oldSession).close();
            verify(newSession, never()).close();

            newCallback.get().accept(new ExchangeGateway.UserDataEvent("ACCOUNT_UPDATE", Instant.now(), "{}"));
            assertTrue(newEventReceived.await(2, TimeUnit.SECONDS));
        } finally {
            releaseListener.countDown();
            hub.destroy();
        }
    }

    @Test
    void leaseDisconnectEventCompletesBeforeReplacementStreamCanSubscribe() throws Exception {
        var gateway = mock(ExchangeGateway.class);
        var execution = mock(TradeExecutionApplicationService.class);
        var lease = mock(org.dromara.quant.reconcile.LiveUserStreamLeaseService.class);
        when(lease.owns(79L, 1L)).thenReturn(true);
        when(lease.owns(79L, 2L)).thenReturn(true);
        var credential = new QuantCredential();
        credential.setId(79L);
        credential.setRunMode("LIVE");
        var exchange = new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE");
        when(execution.toCredential(credential)).thenReturn(exchange);
        var firstSession = mock(ExchangeGateway.UserDataStreamSession.class);
        var secondSession = mock(ExchangeGateway.UserDataStreamSession.class);
        when(firstSession.isConnected()).thenReturn(true);
        when(secondSession.isConnected()).thenReturn(true);
        var sequence = new java.util.concurrent.CopyOnWriteArrayList<String>();
        when(gateway.subscribeUserData(eq(exchange), any())).thenAnswer(invocation -> {
            sequence.add("SUBSCRIBE");
            return sequence.stream().filter("SUBSCRIBE"::equals).count() == 1 ? firstSession : secondSession;
        });
        var positionEvents = mock(org.dromara.quant.reconcile.LivePositionEventCoordinator.class);
        doAnswer(invocation -> {
            ExchangeGateway.UserDataEvent event = invocation.getArgument(1);
            sequence.add(event.eventType());
            return null;
        }).when(positionEvents).onUserDataEvent(eq(79L), any());
        var disconnectStarted = new java.util.concurrent.CountDownLatch(1);
        var allowDisconnectFinish = new java.util.concurrent.CountDownLatch(1);
        doAnswer(invocation -> {
            ExchangeGateway.UserDataEvent event = invocation.getArgument(1);
            sequence.add(event.eventType());
            disconnectStarted.countDown();
            if (!allowDisconnectFinish.await(2, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IllegalStateException("timed out waiting to finish lease disconnect event");
            }
            return null;
        }).when(positionEvents).onUserDataEvent(eq(79L),
            argThat(event -> "DISCONNECTED".equals(event.eventType())));
        var hub = new UserDataStreamHub(gateway, execution, mock(AccountPositionCache.class),
            mock(AccountBalanceCache.class), mock(org.dromara.quant.execution.TradingPreparationService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(hub, "streamLease", lease);
        org.springframework.test.util.ReflectionTestUtils.setField(hub, "positionEvents", positionEvents);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            hub.registerLeaseOwner(79L, 1L);
            hub.subscribe(credential, ignored -> { });

            var unregister = executor.submit(() -> hub.unregisterLeaseOwner(79L, 1L));
            assertTrue(disconnectStarted.await(2, java.util.concurrent.TimeUnit.SECONDS));
            hub.registerLeaseOwner(79L, 2L);
            var replacement = executor.submit(() -> hub.subscribe(credential, ignored -> { }));
            Thread.sleep(100);
            assertFalse(replacement.isDone(),
                "replacement stream must wait until the old lease disconnect event has been published");

            allowDisconnectFinish.countDown();
            unregister.get(2, java.util.concurrent.TimeUnit.SECONDS);
            replacement.get(2, java.util.concurrent.TimeUnit.SECONDS);

            assertEquals(java.util.List.of("SUBSCRIBE", "CONNECTED", "DISCONNECTED", "SUBSCRIBE", "CONNECTED"), sequence);
            verify(firstSession).close();
            verify(secondSession, never()).close();
        } finally {
            allowDisconnectFinish.countDown();
            executor.shutdownNow();
            hub.destroy();
        }
    }
}
