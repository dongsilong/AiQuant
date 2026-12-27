package org.dromara.quant.exchange.binance;

import org.dromara.quant.exchange.ExchangeGateway;

import org.junit.jupiter.api.Test;
import com.binance.connector.client.common.ApiException;
import com.binance.connector.client.derivatives_trading_usds_futures.rest.model.QueryAllAlgoOrdersResponseInner;

import java.util.List;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class BinanceGatewayAdapterTest {
    @Test
    void ruleCachesDoNotSerializeLiveAndTestnetAndWarmLookupDoesNotReload() throws Exception {
        var testnet = new BinanceGatewayAdapter.TradingRuleCache();
        var live = new BinanceGatewayAdapter.TradingRuleCache();
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 1, 2, null, null, null, null, "TRADING");
        var both = new java.util.concurrent.CountDownLatch(2);
        java.util.function.Supplier<ExchangeGateway.ExchangeInfo> load = () -> {
            both.countDown();
            try { assertTrue(both.await(3, java.util.concurrent.TimeUnit.SECONDS)); }
            catch (InterruptedException e) { throw new AssertionError(e); }
            return new ExchangeGateway.ExchangeInfo(List.of(rule));
        };
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> testnet.get("TESTNET", "btcusdt", load));
            var b = executor.submit(() -> live.get("LIVE", "BTCUSDT", load));
            assertSame(rule, a.get(5, java.util.concurrent.TimeUnit.SECONDS));
            assertSame(rule, b.get(5, java.util.concurrent.TimeUnit.SECONDS));
        }
        assertSame(rule, testnet.get("TESTNET", "BTCUSDT", () -> { throw new AssertionError("warm rule reloaded"); }));
        assertThrows(org.dromara.quant.exchange.ExchangeMarketPort.UnsupportedTradingSymbolException.class,
            () -> live.get("LIVE", "UNKNOWN", () -> { throw new AssertionError("warm rule reloaded"); }));
    }

    @Test
    void tradingRuleCacheRejectsAnInFlightLoadInvalidatedByExchangeRejection() {
        var cache = new BinanceGatewayAdapter.TradingRuleCache();
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 1, 2, null, null, null, null, "TRADING");
        assertThrows(IllegalStateException.class, () -> cache.get("TESTNET", "BTCUSDT", () -> {
            cache.invalidate();
            return new ExchangeGateway.ExchangeInfo(List.of(rule));
        }));
        assertSame(rule, cache.get("TESTNET", "BTCUSDT", () -> new ExchangeGateway.ExchangeInfo(List.of(rule))));
    }

    @Test
    void tradingRuleCacheCoalescesSameEnvironmentRefresh() throws Exception {
        var cache = new BinanceGatewayAdapter.TradingRuleCache();
        var rule = new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 1, 2, null, null, null, null, "TRADING");
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.Supplier<ExchangeGateway.ExchangeInfo> load = () -> {
            calls.incrementAndGet();
            try { Thread.sleep(30); } catch (InterruptedException e) { throw new AssertionError(e); }
            return new ExchangeGateway.ExchangeInfo(List.of(rule));
        };
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = java.util.stream.IntStream.range(0, 20)
                .mapToObj(i -> executor.submit(() -> cache.get("TESTNET", "BTCUSDT", load))).toList();
            for (var f : futures) assertSame(rule, f.get(5, java.util.concurrent.TimeUnit.SECONDS));
        }
        assertEquals(1, calls.get());
    }

    @Test
    void parsesOnlyActualOrderTradeUpdatesAsTypedFills() {
        var adapter = new BinanceGatewayAdapter(new org.dromara.quant.config.QuantProperties());
        String filled = "{\"e\":\"ORDER_TRADE_UPDATE\",\"E\":1796461200000,\"o\":{\"x\":\"TRADE\",\"s\":\"BTCUSDT\",\"S\":\"BUY\",\"i\":101,\"t\":501,\"l\":\"0.02\",\"z\":\"0.05\",\"L\":\"91000.5\",\"T\":1796461200000,\"ps\":\"LONG\"}}";
        String statusOnly = "{\"e\":\"ORDER_TRADE_UPDATE\",\"E\":1796461200000,\"o\":{\"x\":\"NEW\",\"s\":\"BTCUSDT\",\"S\":\"BUY\",\"i\":101,\"t\":-1,\"l\":\"0\",\"z\":\"0\",\"L\":\"0\",\"T\":1796461200000,\"ps\":\"LONG\"}}";

        var tradeEvent = org.springframework.test.util.ReflectionTestUtils.invokeMethod(adapter, "parseUserDataEvent", filled);
        var statusEvent = org.springframework.test.util.ReflectionTestUtils.invokeMethod(adapter, "parseUserDataEvent", statusOnly);

        var fill = ((ExchangeGateway.UserDataEvent) tradeEvent).fill();
        assertNotNull(fill);
        assertEquals(501L, fill.tradeId());
        assertEquals(101L, fill.orderId());
        assertEquals("BTCUSDT", fill.symbol());
        assertEquals(new java.math.BigDecimal("0.02"), fill.quantity());
        assertEquals(new java.math.BigDecimal("0.05"), fill.cumulativeQuantity());
        assertNull(((ExchangeGateway.UserDataEvent) statusEvent).fill());
    }

    @Test
    void parsesOfficialSdkSymbolConfigurationResponse() {
        var row = new com.binance.connector.client.derivatives_trading_usds_futures.rest.model.SymbolConfigurationResponseInner()
            .symbol("ERAUSDT")
            .marginType("ISOLATED")
            .leverage(10L);

        var settings = BinanceGatewayAdapter.parseSymbolTradingSettings("ERAUSDT", List.of(row));

        assertEquals("ISOLATED", settings.marginMode());
        assertEquals(10, settings.leverage());
    }

    @Test
    void preservesZeroLeverageAsUninitializedExchangeFact() {
        var row = new com.binance.connector.client.derivatives_trading_usds_futures.rest.model.SymbolConfigurationResponseInner()
            .symbol("RIVERUSDT")
            .marginType("ISOLATED")
            .leverage(0L);

        var settings = BinanceGatewayAdapter.parseSymbolTradingSettings("RIVERUSDT", List.of(row));

        assertEquals(0, settings.leverage());
    }

    @Test
    void rejectsSymbolConfigurationLeverageOutsideRangeWithDiagnosticValues() {
        for (long invalidLeverage : List.of(-1L, 126L)) {
            var row = new com.binance.connector.client.derivatives_trading_usds_futures.rest.model.SymbolConfigurationResponseInner()
                .symbol("RIVERUSDT")
                .marginType("ISOLATED")
                .leverage(invalidLeverage);

            var failure = assertThrows(org.dromara.quant.exchange.ExchangeAccountPort.SymbolTradingSettingsException.class,
                () -> BinanceGatewayAdapter.parseSymbolTradingSettings("RIVERUSDT", List.of(row)));

            assertTrue(failure.getMessage().contains("symbol=RIVERUSDT"));
            assertTrue(failure.getMessage().contains("validLeverageRange=[1,125]"));
            assertTrue(failure.getMessage().contains("currentLeverage=" + invalidLeverage));
        }
    }

    @Test
    void rejectsConflictingSymbolConfigurationRowsWithDiagnosticValues() {
        var first = new com.binance.connector.client.derivatives_trading_usds_futures.rest.model.SymbolConfigurationResponseInner()
            .symbol("ERAUSDT")
            .marginType("ISOLATED")
            .leverage(10L);
        var second = new com.binance.connector.client.derivatives_trading_usds_futures.rest.model.SymbolConfigurationResponseInner()
            .symbol("ERAUSDT")
            .marginType("CROSSED")
            .leverage(20L);

        var failure = assertThrows(org.dromara.quant.exchange.ExchangeAccountPort.SymbolTradingSettingsException.class,
            () -> BinanceGatewayAdapter.parseSymbolTradingSettings("ERAUSDT", List.of(first, second)));

        assertTrue(failure.getMessage().contains("firstMarginMode=ISOLATED"));
        assertTrue(failure.getMessage().contains("firstLeverage=10"));
        assertTrue(failure.getMessage().contains("currentMarginMode=CROSSED"));
        assertTrue(failure.getMessage().contains("currentLeverage=20"));
    }

    @Test
    void automaticSdkFallbackKeepsExistingStreamsConnected() {
        var adapter = new BinanceGatewayAdapter(new org.dromara.quant.config.QuantProperties());
        assertEquals("BINANCE_SDK", adapter.websocketTransport());
        var closeCalls = new java.util.concurrent.atomic.AtomicInteger();
        var disconnectCalls = new java.util.concurrent.atomic.AtomicInteger();
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(adapter, "trackWebsocket",
            (Runnable) closeCalls::incrementAndGet, (Runnable) disconnectCalls::incrementAndGet);

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(adapter, "fallbackToRawWebsocketTransport",
            new IllegalStateException("SDK bootstrap failed"));

        assertEquals("RAW_OKHTTP", adapter.websocketTransport());
        assertEquals(0, closeCalls.get());
        assertEquals(0, disconnectCalls.get());
    }

    @Test
    void mapsKnownUsdMarginedFuturesEndpointWeights() {
        assertEquals(1, BinanceGatewayAdapter.restRequestWeight(new okhttp3.Request.Builder()
            .url("https://fapi.binance.com/fapi/v1/openAlgoOrders?symbol=BTCUSDT").build()));
        assertEquals(40, BinanceGatewayAdapter.restRequestWeight(new okhttp3.Request.Builder()
            .url("https://fapi.binance.com/fapi/v1/openAlgoOrders").build()));
        assertEquals(5, BinanceGatewayAdapter.restRequestWeight(new okhttp3.Request.Builder()
            .url("https://fapi.binance.com/fapi/v1/allAlgoOrders?symbol=BTCUSDT").build()));
        assertEquals(5, BinanceGatewayAdapter.restRequestWeight(new okhttp3.Request.Builder()
            .url("https://fapi.binance.com/fapi/v3/positionRisk").build()));
        assertEquals(5, BinanceGatewayAdapter.restRequestWeight(new okhttp3.Request.Builder()
            .url("https://fapi.binance.com/fapi/v1/symbolConfig?symbol=BTCUSDT").build()));
        assertEquals(5, BinanceGatewayAdapter.restRequestWeight(new okhttp3.Request.Builder()
            .url("https://demo-fapi.binance.com/fapi/v1/symbolConfig").build()));
        assertEquals(1, BinanceGatewayAdapter.restRequestWeight(new okhttp3.Request.Builder()
            .url("https://fapi.binance.com/fapi/v1/order").build()));
        assertEquals(20, BinanceGatewayAdapter.restRequestWeight(new okhttp3.Request.Builder()
            .url("https://fapi.binance.com/fapi/v1/aggTrades?symbol=BTCUSDT").build()));
    }

    @Test
    void incomeHistorySdkExposesAndMapsOptionalTradeId() throws Exception {
        Class<?> responseType = Class.forName(
            "com.binance.connector.client.derivatives_trading_usds_futures.rest.model.GetIncomeHistoryResponseInner");
        Object response = responseType.getDeclaredConstructor().newInstance();
        responseType.getMethod("tradeId", String.class).invoke(response, "12345");

        var adapter = new BinanceGatewayAdapter(new org.dromara.quant.config.QuantProperties());
        Long tradeId = org.springframework.test.util.ReflectionTestUtils.invokeMethod(adapter, "tradeId", response);
        assertEquals(12345L, tradeId);

        responseType.getMethod("tradeId", String.class).invoke(response, "");
        assertNull(org.springframework.test.util.ReflectionTestUtils.invokeMethod(adapter, "tradeId", response));

        responseType.getMethod("tradeId", String.class).invoke(response, "not-a-number");
        assertThrows(IllegalStateException.class,
            () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(adapter, "tradeId", response));
    }

    @Test
    void treatsZeroAlgoTriggerTimeAsUnavailable() {
        assertNull(BinanceGatewayAdapter.instantPositiveNullable(null));
        assertNull(BinanceGatewayAdapter.instantPositiveNullable(0L));
        assertEquals(Instant.ofEpochMilli(1_760_760_000_500L),
            BinanceGatewayAdapter.instantPositiveNullable(1_760_760_000_500L));
    }

    @Test
    void preservesMissingExchangeOrderCreateTimeAsNull() {
        assertNull(BinanceGatewayAdapter.instantNullable(null));
        Instant createTime = Instant.parse("2026-10-07T15:51:00Z");
        assertEquals(createTime, BinanceGatewayAdapter.instantNullable(createTime.toEpochMilli()));
    }

    @Test
    void usesCachedClockOffsetDuringTheThirtySecondToFiveMinuteRefreshWindow() {
        long now = 1_800_000_000_000L;

        assertFalse(BinanceGatewayAdapter.isClockOffsetRefreshDue(now - 29_999L, now));
        assertTrue(BinanceGatewayAdapter.isClockOffsetRefreshDue(now - 30_000L, now));
        assertTrue(BinanceGatewayAdapter.isMarketClockOffsetCacheUsable(now - 30_000L, now));
        assertTrue(BinanceGatewayAdapter.isMarketClockOffsetCacheUsable(now - 5 * 60_000L, now));
    }

    @Test
    void refusesClockOffsetCacheOlderThanFiveMinutesOrFromFuture() {
        long now = 1_800_000_000_000L;

        assertFalse(BinanceGatewayAdapter.isMarketClockOffsetCacheUsable(now - 5 * 60_000L - 1L, now));
        assertFalse(BinanceGatewayAdapter.isMarketClockOffsetCacheUsable(now + 1L, now));
    }

    @Test
    void onlyProvesAlgoOrderAbsenceInsideBinanceThreeDayHistoryWindow() {
        long now = 1_800_000_000_000L;
        long threeDays = java.time.Duration.ofDays(3).toMillis();

        assertTrue(BinanceGatewayAdapter.isProtectionHistoryAbsenceProvable(now - threeDays + 1, now));
        assertFalse(BinanceGatewayAdapter.isProtectionHistoryAbsenceProvable(now - threeDays, now));
        assertFalse(BinanceGatewayAdapter.isProtectionHistoryAbsenceProvable(now - threeDays - 1, now));
        assertFalse(BinanceGatewayAdapter.isProtectionHistoryAbsenceProvable(now + 1, now));
        assertFalse(BinanceGatewayAdapter.isProtectionHistoryAbsenceProvable(0, now));
    }

    @Test
    void splitsFullOrderHistoryPagesUntilTheWindowIsComplete() {
        var first = new ExchangeGateway.OrderSnapshot("BTCUSDT", 1L, "a", "BUY", "LIMIT", "FILLED",
            java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, Instant.EPOCH,
            java.math.BigDecimal.ONE, "LONG", false, Instant.ofEpochMilli(1), false);
        var second = new ExchangeGateway.OrderSnapshot("BTCUSDT", 2L, "b", "BUY", "LIMIT", "FILLED",
            java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, Instant.EPOCH,
            java.math.BigDecimal.ONE, "LONG", false, Instant.ofEpochMilli(2), false);
        var result = BinanceGatewayAdapter.collectCompleteOrderHistory(0L, 2L, 1000, (from, to) -> {
            if (from == 0L && to == 2L) return java.util.Collections.nCopies(1000, first);
            if (from == 0L && to == 1L) return List.of(first);
            if (from == 2L && to == 2L) return List.of(second);
            return List.of();
        });
        assertTrue(result.complete());
        assertEquals(List.of(1L, 2L), result.orders().stream().map(ExchangeGateway.OrderSnapshot::orderId).toList());
    }

    @Test
    void rejectsOrderHistoryWhenAOneMillisecondWindowStillHitsThePageLimit() {
        var order = new ExchangeGateway.OrderSnapshot("BTCUSDT", 1L, "a", "BUY", "LIMIT", "FILLED",
            java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, Instant.EPOCH,
            java.math.BigDecimal.ONE, "LONG", false, Instant.EPOCH, false);
        var result = BinanceGatewayAdapter.collectCompleteOrderHistory(1L, 1L, 1000, (from, to) -> java.util.Collections.nCopies(1000, order));
        assertFalse(result.complete());
        assertTrue(result.orders().isEmpty());
    }

    @Test
    void rejectsOrderHistoryRowsWithoutCreateTimeOrWithDuplicateOrderIds() {
        var missingTime = new ExchangeGateway.OrderSnapshot("BTCUSDT", 1L, "a", "BUY", "LIMIT", "NEW",
            java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, java.math.BigDecimal.ZERO, Instant.EPOCH);
        assertFalse(BinanceGatewayAdapter.collectCompleteOrderHistory(0L, 10L, 1000, (from, to) -> List.of(missingTime)).complete());

        var first = new ExchangeGateway.OrderSnapshot("BTCUSDT", 1L, "a", "BUY", "LIMIT", "NEW",
            java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, java.math.BigDecimal.ZERO, Instant.EPOCH,
            java.math.BigDecimal.ONE, "LONG", false, Instant.ofEpochMilli(1), false);
        var duplicate = new ExchangeGateway.OrderSnapshot("BTCUSDT", 1L, "b", "BUY", "LIMIT", "NEW",
            java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, java.math.BigDecimal.ZERO, Instant.EPOCH,
            java.math.BigDecimal.ONE, "LONG", false, Instant.ofEpochMilli(2), false);
        assertFalse(BinanceGatewayAdapter.collectCompleteOrderHistory(0L, 10L, 1000, (from, to) -> List.of(first, duplicate)).complete());
    }

    @Test
    void mapsPositionSideFromBinanceAccountTradeResponse() {
        var raw = new com.binance.connector.client.derivatives_trading_usds_futures.rest.model.AccountTradeListResponseInner()
            .symbol("BTCUSDT").id(123L).orderId(456L).side("SELL").qty("0.5").price("100")
            .commission("0.01").commissionAsset("USDT").realizedPnl("0").time(1_762_000_000_000L)
            .positionSide("SHORT");

        ExchangeGateway.TradeSnapshot snapshot = BinanceGatewayAdapter.tradeSnapshot(raw);

        assertEquals("SHORT", snapshot.positionSide());
        assertEquals(456L, snapshot.orderId());
    }

    @Test
    void localRestDeferralIsClassifiedAsDefinitelyNotSent() {
        var deferred = new org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException(5_000L);
        RuntimeException classified = BinanceGatewayAdapter.classifyOrderDispatchFailure(deferred);

        assertInstanceOf(org.dromara.quant.exchange.ExchangeTradingPort.OrderNotSentException.class, classified);
        assertTrue(classified.getMessage().contains("5000ms"));
    }

    @Test
    void ambiguousRuntimeOrderFailureRemainsAmbiguous() {
        var ambiguous = new IllegalStateException("transport failed after dispatch may have started");

        assertSame(ambiguous, BinanceGatewayAdapter.classifyOrderDispatchFailure(ambiguous));
    }

    @Test
    void exactOrderIdentityRequiresExchangeReturnedFieldsAndMatchingQueryIdentity() {
        assertTrue(BinanceGatewayAdapter.hasExactOrderIdentity("ETHUSDT", 123L, "client-123", 123L, "client-123", "ETHUSDT"));
        assertFalse(BinanceGatewayAdapter.hasExactOrderIdentity("ETHUSDT", 123L, "client-123", null, "client-123", "ETHUSDT"));
        assertFalse(BinanceGatewayAdapter.hasExactOrderIdentity("ETHUSDT", 123L, "client-123", 123L, null, "ETHUSDT"));
        assertFalse(BinanceGatewayAdapter.hasExactOrderIdentity("ETHUSDT", 123L, "client-123", 123L, "client-123", null));
        assertFalse(BinanceGatewayAdapter.hasExactOrderIdentity("ETHUSDT", 123L, "client-123", 124L, "client-123", "ETHUSDT"));
        assertFalse(BinanceGatewayAdapter.hasExactOrderIdentity("ETHUSDT", 123L, "client-123", 123L, "other-client", "ETHUSDT"));
        assertFalse(BinanceGatewayAdapter.hasExactOrderIdentity("ETHUSDT", 123L, "client-123", 123L, "client-123", "BTCUSDT"));
    }
    @Test
    void rateLimitResponseBlocksFurtherRestRequestsAndPreservesRetryAfter() {
        var adapter = new BinanceGatewayAdapter(new org.dromara.quant.config.QuantProperties());
        var apiException = new ApiException(418, "I'm a teapot", java.util.Map.of("retry-after", List.of("5")),
            "{\"code\":-1003,\"msg\":\"Way too many requests\"}");

        RuntimeException mapped = org.springframework.test.util.ReflectionTestUtils.invokeMethod(adapter, "requestFailure", "QUERY_KLINES", apiException);

        var rateLimit = assertInstanceOf(org.dromara.quant.exchange.ExchangeMarketPort.RateLimitException.class, mapped);
        assertTrue(rateLimit.retryAfterMillis() >= 4_000);
        assertTrue(rateLimit.retryAfterMillis() <= 5_000);
        var scheduler = (RestRequestScheduler) org.springframework.test.util.ReflectionTestUtils.getField(adapter, "restScheduler");
        assertThrows(org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException.class, () -> scheduler.acquire(RestRequestScheduler.Kind.BACKGROUND));
    }

    @Test
    void preservesSafeTransportExceptionTypesWithoutLeakingExceptionMessages() {
        var failure = new IllegalStateException("authorization=do-not-log", new java.io.IOException("secret=do-not-log"));
        var adapter = new BinanceGatewayAdapter(new org.dromara.quant.config.QuantProperties());

        RuntimeException mapped = org.springframework.test.util.ReflectionTestUtils.invokeMethod(adapter, "requestFailure", "PLACE_ORDER", failure);

        var diagnostic = assertInstanceOf(org.dromara.quant.exchange.ExchangeTradingPort.ExchangeRequestException.class, mapped);
        assertEquals(IllegalStateException.class.getName(), diagnostic.exceptionType());
        assertEquals(java.io.IOException.class.getName(), diagnostic.rootCauseType());
        assertTrue(diagnostic.getMessage().contains("sdkException=java.lang.IllegalStateException"));
        assertTrue(diagnostic.getMessage().contains("rootCause=java.io.IOException"));
        assertFalse(diagnostic.getMessage().contains("do-not-log"));
    }

    @Test
    void classifiesBinanceInvalidSymbolResponseFromWrappedSdkException() {
        ApiException invalidSymbol = new ApiException(400, "Bad Request", java.util.Map.of(), "{\"code\":-1121,\"msg\":\"Invalid symbol.\"}");
        ApiException otherError = new ApiException(400, "Bad Request", java.util.Map.of(), "{\"code\":-1003,\"msg\":\"Too many requests.\"}");

        assertTrue(BinanceGatewayAdapter.isInvalidSymbolError(new IllegalStateException("SDK", invalidSymbol)));
        assertFalse(BinanceGatewayAdapter.isInvalidSymbolError(new IllegalStateException("SDK", otherError)));
    }

    @Test
    void doesNotExpireExchangeFreshSignalWhenLocalClockIsAhead() {
        Instant localNow = Instant.parse("2026-10-17T16:03:23Z");
        Instant signalDeadline = Instant.parse("2026-10-17T16:03:22.695Z");

        assertFalse(BinanceGatewayAdapter.isOrderDeadlineExpired(signalDeadline, localNow, -3_050));
    }

    @Test
    void expiresSignalThatIsStaleByExchangeTime() {
        Instant localNow = Instant.parse("2026-10-17T16:03:23Z");
        Instant signalDeadline = Instant.parse("2026-10-17T16:03:19Z");

        assertTrue(BinanceGatewayAdapter.isOrderDeadlineExpired(signalDeadline, localNow, -3_050));
    }

    @Test
    void normalizesAlgoStatusesWithoutTreatingUnknownValuesAsKnownStates() {
        assertEquals("NEW", BinanceGatewayAdapter.normalizeAlgoStatus(" new "));
        assertEquals("TRIGGERED", BinanceGatewayAdapter.normalizeAlgoStatus("triggered"));
        assertEquals("FUTURE_STATUS", BinanceGatewayAdapter.normalizeAlgoStatus(" future_status "));
        assertNull(BinanceGatewayAdapter.normalizeAlgoStatus(null));
    }

    @Test
    void treatsUntriggeredTerminalAlgoOrderWithoutActualQuantityAsZeroFill() {
        assertEquals(java.math.BigDecimal.ZERO, BinanceGatewayAdapter.protectionExecutedQuantity("CANCELED", null));
        assertEquals(java.math.BigDecimal.ZERO, BinanceGatewayAdapter.protectionExecutedQuantity("EXPIRED", null));
        assertNull(BinanceGatewayAdapter.protectionExecutedQuantity("FINISHED", null));
        assertEquals(new java.math.BigDecimal("0.25"), BinanceGatewayAdapter.protectionExecutedQuantity("FINISHED", new java.math.BigDecimal("0.25")));
    }

    @Test
    void nullableAlgoBooleanFieldsRemainUnknownWhenBinanceOmitsThem() {
        var response = new QueryAllAlgoOrdersResponseInner();

        assertNull(org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            BinanceGatewayAdapter.class, "nullableBoolean", response, "getReduceOnly"));
        assertNull(org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            BinanceGatewayAdapter.class, "nullableBoolean", response, "getClosePosition"));

        response.reduceOnly(false).closePosition(false);
        assertEquals(Boolean.FALSE, org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            BinanceGatewayAdapter.class, "nullableBoolean", response, "getReduceOnly"));
        assertEquals(Boolean.FALSE, org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            BinanceGatewayAdapter.class, "nullableBoolean", response, "getClosePosition"));
    }

    @Test
    void mapsOnlyExactRecentAlgoHistoryRecordAndConfirmsUntriggeredTerminalAsZeroFill() {
        QueryAllAlgoOrdersResponseInner other = new QueryAllAlgoOrdersResponseInner().symbol("BTCUSDT").algoId(11L).clientAlgoId("OTHER")
            .algoStatus("CANCELED").updateTime(1_760_760_000_000L);
        QueryAllAlgoOrdersResponseInner match = new QueryAllAlgoOrdersResponseInner().symbol("BTCUSDT").algoId(12L).clientAlgoId("QFTP_exact")
            .orderType("TAKE_PROFIT_MARKET").side("SELL").positionSide("BOTH").quantity("5").triggerPrice("100")
            .algoStatus("CANCELED").createTime(1_760_759_990_000L).updateTime(1_760_760_001_000L).triggerTime(1_760_760_000_500L)
            .reduceOnly(true).closePosition(false).workingType("MARK_PRICE");

        var snapshot = BinanceGatewayAdapter.findExactAlgoHistory(List.of(other, match), "BTCUSDT", null, "QFTP_exact");

        assertNotNull(snapshot);
        assertEquals(12L, snapshot.algoId());
        assertEquals("QFTP_exact", snapshot.clientAlgoId());
        assertEquals("CANCELED", snapshot.status());
        assertEquals(0, snapshot.executedQuantity().compareTo(java.math.BigDecimal.ZERO));
        assertEquals(Instant.ofEpochMilli(1_760_759_990_000L), snapshot.createTime());
        assertEquals(Instant.ofEpochMilli(1_760_760_000_500L), snapshot.triggerTime());
        assertEquals("MARK_PRICE", snapshot.workingType());
        assertNull(BinanceGatewayAdapter.findExactAlgoHistory(List.of(match), "BTCUSDT", null, "QFTP_other"));
    }

    @Test
    void splitsSaturatedAlgoHistoryWindowsUntilEveryWindowIsComplete() {
        var queried = new java.util.ArrayList<String>();
        var result = BinanceGatewayAdapter.collectCompleteAlgoHistory(0L, 3L, (start, end) -> {
            queried.add(start + ":" + end);
            if (end - start >= 1) {
                return java.util.Collections.nCopies(1000, new QueryAllAlgoOrdersResponseInner());
            }
            return List.of(new QueryAllAlgoOrdersResponseInner().symbol("BTCUSDT").algoId(start + 1).clientAlgoId("QFTP_" + start));
        });

        assertTrue(result.complete());
        assertEquals(4, result.orders().size());
        assertEquals(List.of("0:3", "0:1", "0:0", "1:1", "2:3", "2:2", "3:3"), queried);
    }

    @Test
    void marksAlgoHistoryIncompleteWhenOneMillisecondWindowStillHitsLimit() {
        var result = BinanceGatewayAdapter.collectCompleteAlgoHistory(100L, 100L, (start, end) ->
            java.util.Collections.nCopies(1000, new QueryAllAlgoOrdersResponseInner()));

        assertFalse(result.complete());
        assertTrue(result.orders().isEmpty());
    }

    @Test
    void splitsAccountTradeHistoryIntoSevenDayApiWindows() {
        long sevenDays = java.time.Duration.ofDays(7).toMillis();
        var queried = new java.util.ArrayList<String>();
        var result = BinanceGatewayAdapter.collectCompleteTradeHistory(0L, sevenDays, (start, end) -> {
            queried.add(start + ":" + end);
            return List.of(trade(end, "BUY"));
        });

        assertTrue(result.complete());
        assertEquals(2, queried.size());
        assertEquals(List.of("0:" + (sevenDays - 1), sevenDays + ":" + sevenDays), queried);
        assertEquals(2, result.trades().size());
    }

    @Test
    void splitsSaturatedTradeHistoryWindowsUntilEachWindowIsBelowLimit() {
        var queried = new java.util.ArrayList<String>();
        var result = BinanceGatewayAdapter.collectCompleteTradeHistory(0L, 3L, (start, end) -> {
            queried.add(start + ":" + end);
            if (end - start >= 1) {
                return java.util.Collections.nCopies(1000, trade(start + 1000, "BUY"));
            }
            return List.of(trade(start + 1, "BUY"));
        });

        assertTrue(result.complete());
        assertEquals(4, result.trades().size());
        assertEquals(7, result.queryCount());
        assertEquals(List.of("0:3", "0:1", "0:0", "1:1", "2:3", "2:2", "3:3"), queried);
    }

    @Test
    void keepsTradeHistoryIncompleteWhenSingleMillisecondWindowIsStillSaturated() {
        var result = BinanceGatewayAdapter.collectCompleteTradeHistory(100L, 100L,
            (start, end) -> java.util.Collections.nCopies(1000, trade(start, "BUY")));

        assertFalse(result.complete());
        assertTrue(result.trades().isEmpty());
    }

    @Test
    void rejectsDuplicateTradeIdsAcrossTradeHistoryWindows() {
        var duplicate = trade(1L, "BUY");
        var result = BinanceGatewayAdapter.collectCompleteTradeHistory(0L, 1L,
            (start, end) -> end - start >= 1 ? java.util.Collections.nCopies(1000, duplicate) : List.of(duplicate));

        assertFalse(result.complete());
        assertTrue(result.trades().isEmpty());
    }

    @Test
    void rejectsTradeHistoryOutsideRequestedSymbolAndTimeRangeOrWithoutOrderIdentity() {
        var valid = trade(10L, "SELL");
        assertTrue(BinanceGatewayAdapter.isTradeHistoryWithinQuery(List.of(valid), "JCTUSDT", 10L, 10L));
        assertFalse(BinanceGatewayAdapter.isTradeHistoryWithinQuery(List.of(valid), "BTCUSDT", 10L, 10L));
        assertFalse(BinanceGatewayAdapter.isTradeHistoryWithinQuery(List.of(trade(11L, "SELL")), "JCTUSDT", 10L, 10L));
        assertFalse(BinanceGatewayAdapter.isTradeHistoryWithinQuery(List.of(
            new ExchangeGateway.TradeSnapshot("JCTUSDT", 10L, null, "SELL",
                java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, java.math.BigDecimal.ZERO,
                java.math.BigDecimal.ZERO, Instant.ofEpochMilli(10L), "USDT", "BOTH")), "JCTUSDT", 10L, 10L));
        assertFalse(BinanceGatewayAdapter.isTradeHistoryWithinQuery(List.of(
            new ExchangeGateway.TradeSnapshot("JCTUSDT", 10L, 20L, "SELL",
                java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, java.math.BigDecimal.ZERO,
                java.math.BigDecimal.ZERO, null, "USDT", "BOTH")), "JCTUSDT", 10L, 10L));
    }

    @Test
    void splitsSaturatedOrderFillHistoryAndRejectsMismatchedOrDuplicateTrades() {
        var queried = new java.util.ArrayList<String>();
        var complete = BinanceGatewayAdapter.collectCompleteOrderTradeHistory(0L, 3L, 77L, (from, to) -> {
            queried.add(from + ":" + to);
            if (to - from >= 1) {
                return java.util.Collections.nCopies(1000, trade(1L, "BUY"));
            }
            return List.of(new ExchangeGateway.TradeSnapshot("JCTUSDT", from + 1, 77L, "BUY",
                java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, java.math.BigDecimal.ZERO,
                java.math.BigDecimal.ZERO, Instant.ofEpochMilli(from), "USDT", "BOTH"));
        });
        assertTrue(complete.complete());
        assertEquals(4, complete.trades().size());
        assertEquals(7, complete.queryCount());
        assertEquals(List.of("0:3", "0:1", "0:0", "1:1", "2:3", "2:2", "3:3"), queried);

        var wrongOrder = BinanceGatewayAdapter.collectCompleteOrderTradeHistory(0L, 1L, 77L,
            (from, to) -> List.of(new ExchangeGateway.TradeSnapshot("JCTUSDT", 1L, 78L, "BUY",
                java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, java.math.BigDecimal.ZERO,
                java.math.BigDecimal.ZERO, Instant.ofEpochMilli(1), "USDT", "BOTH")));
        assertFalse(wrongOrder.complete());
        assertTrue(wrongOrder.trades().isEmpty());

        var duplicate = trade(1L, "BUY");
        var duplicated = BinanceGatewayAdapter.collectCompleteOrderTradeHistory(0L, 1L, 11L,
            (from, to) -> List.of(duplicate, duplicate));
        assertFalse(duplicated.complete());
    }

    @Test
    void splitsOrderFillHistoryIntoSevenDayWindowsAndRejectsOutOfWindowFacts() {
        long sevenDays = java.time.Duration.ofDays(7).toMillis();
        var queried = new java.util.ArrayList<String>();
        var split = BinanceGatewayAdapter.collectCompleteOrderTradeHistory(0L, sevenDays, 77L, (from, to) -> {
            queried.add(from + ":" + to);
            return List.of();
        });
        assertTrue(split.complete());
        assertEquals(List.of("0:" + (sevenDays - 1), sevenDays + ":" + sevenDays), queried);

        var outOfWindow = BinanceGatewayAdapter.collectCompleteOrderTradeHistory(10L, 10L, 77L,
            (from, to) -> List.of(new ExchangeGateway.TradeSnapshot("JCTUSDT", 1L, 77L, "BUY",
                java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, java.math.BigDecimal.ZERO,
                java.math.BigDecimal.ZERO, Instant.ofEpochMilli(11), "USDT", "BOTH")));
        assertFalse(outOfWindow.complete());
        assertTrue(outOfWindow.trades().isEmpty());

        var unknownTime = BinanceGatewayAdapter.collectCompleteOrderTradeHistory(10L, 10L, 77L,
            (from, to) -> List.of(new ExchangeGateway.TradeSnapshot("JCTUSDT", 1L, 77L, "BUY",
                java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, java.math.BigDecimal.ZERO,
                java.math.BigDecimal.ZERO, null, "USDT", "BOTH")));
        assertFalse(unknownTime.complete());
        assertTrue(unknownTime.trades().isEmpty());
    }

    @Test
    void rejectsOrderFillHistoryWhenSingleMillisecondWindowRemainsSaturated() {
        var result = BinanceGatewayAdapter.collectCompleteOrderTradeHistory(100L, 100L, 77L,
            (from, to) -> java.util.Collections.nCopies(1000,
                new ExchangeGateway.TradeSnapshot("JCTUSDT", 1L, 77L, "BUY",
                    java.math.BigDecimal.ONE, java.math.BigDecimal.ONE, java.math.BigDecimal.ZERO,
                    java.math.BigDecimal.ZERO, Instant.ofEpochMilli(100), "USDT", "BOTH")));
        assertFalse(result.complete());
        assertTrue(result.trades().isEmpty());
    }

    private static ExchangeGateway.TradeSnapshot trade(long id, String side) {
        return new ExchangeGateway.TradeSnapshot("JCTUSDT", id, id + 10, side, java.math.BigDecimal.ONE,
            java.math.BigDecimal.ONE, java.math.BigDecimal.ZERO, java.math.BigDecimal.ZERO, Instant.ofEpochMilli(id), null, "BOTH");
    }

    @Test
    void latchesRestClosedWhenHttp418HasNoTrustworthyBanExpiry() {
        var adapter = new BinanceGatewayAdapter(new org.dromara.quant.config.QuantProperties());
        var apiException = new ApiException(418, "I'm a teapot", java.util.Map.of(),
            "{\"code\":-1003,\"msg\":\"Way too many requests\"}");

        RuntimeException mapped = org.springframework.test.util.ReflectionTestUtils.invokeMethod(adapter, "requestFailure", "QUERY_KLINES", apiException);

        var rateLimit = assertInstanceOf(org.dromara.quant.exchange.ExchangeMarketPort.RateLimitException.class, mapped);
        assertEquals(86_400_000L, rateLimit.retryAfterMillis());
        var scheduler = (RestRequestScheduler) org.springframework.test.util.ReflectionTestUtils.getField(adapter, "restScheduler");
        assertTrue(scheduler.isManuallyBlocked());
        assertThrows(org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException.class, () -> scheduler.acquire(RestRequestScheduler.Kind.TRADE));
    }

    @Test
    void defaults429ToBoundedDelayWhenRetryAfterHeaderIsMissing() {
        var adapter = new BinanceGatewayAdapter(new org.dromara.quant.config.QuantProperties());
        var apiException = new ApiException(429, "Too Many Requests", java.util.Map.of(),
            "{\"code\":-1003,\"msg\":\"Too many requests\"}");

        RuntimeException mapped = org.springframework.test.util.ReflectionTestUtils.invokeMethod(adapter, "requestFailure", "QUERY_ACCOUNT", apiException);

        var rateLimit = assertInstanceOf(org.dromara.quant.exchange.ExchangeMarketPort.RateLimitException.class, mapped);
        assertEquals(60_000L, rateLimit.retryAfterMillis());
        var scheduler = (RestRequestScheduler) org.springframework.test.util.ReflectionTestUtils.getField(adapter, "restScheduler");
        assertThrows(org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException.class, () -> scheduler.acquire(RestRequestScheduler.Kind.ACCOUNT));
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void resolvesAcceptedAlgoFromSymbolScopedOpenOrdersOnlyWithFullIdentity(boolean exactMatch) throws Exception {
        var historyRequests = new java.util.concurrent.atomic.AtomicInteger();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/fapi/v1/time", e -> respondJson(e, 200,
            "{\"serverTime\":" + System.currentTimeMillis() + "}"));
        server.createContext("/fapi/v1/algoOrder", e -> respondJson(e, 400,
            "{\"code\":-2013,\"msg\":\"Order does not exist.\"}"));
        server.createContext("/fapi/v1/openAlgoOrders", e -> {
            assertTrue(e.getRequestURI().getQuery().contains("symbol=FRAXUSDT"));
            respondJson(e, 200, """
                [{"algoId":987,"clientAlgoId":"%s","algoStatus":"NEW","symbol":"FRAXUSDT","side":"SELL",
                  "positionSide":"LONG","orderType":"STOP_MARKET","quantity":"19330","triggerPrice":"0.4031",
                  "workingType":"MARK_PRICE","closePosition":false,"reduceOnly":false}]
                """.formatted(exactMatch ? "QHARD_exact" : "QHARD_other"));
        });
        server.createContext("/fapi/v1/allAlgoOrders", e -> {
            historyRequests.incrementAndGet();
            respondJson(e, 200, "[]");
        });
        server.start();
        try {
            var properties = new org.dromara.quant.config.QuantProperties();
            properties.getBinance().setTestnetUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var adapter = new BinanceGatewayAdapter(properties);
            var credential = new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET");
            var actual = adapter.queryProtectionOrder(credential, 987L, "QHARD_exact", "FRAXUSDT");
            if (exactMatch) {
                assertNotNull(actual);
                assertEquals(987L, actual.algoId());
                assertEquals("LONG", actual.positionSide());
                assertEquals("MARK_PRICE", actual.workingType());
                assertEquals(0, historyRequests.get());
            } else {
                assertNull(actual);
                assertEquals(0, historyRequests.get(), "conflicting active identity cannot be treated as absent");
            }
        } finally {
            server.stop(0);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void protectionHistoryCoversClockShiftAndDoesNotProveAbsenceAtRetentionBoundary(boolean atRetentionEdge) throws Exception {
        long now = System.currentTimeMillis();
        long intentAt = atRetentionEdge ? now - java.time.Duration.ofDays(3).toMillis() + 30_000L : now - 5_000L;
        long exchangeCreatedAt = intentAt - 2_200L;
        var actualStart = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE);
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/fapi/v1/time", e -> respondJson(e,200,"{\"serverTime\":" + System.currentTimeMillis() + "}"));
        server.createContext("/fapi/v1/algoOrder", e -> respondJson(e,400,"{\"code\":-2013,\"msg\":\"Order does not exist.\"}"));
        server.createContext("/fapi/v1/openAlgoOrders", e -> respondJson(e,200,"[]"));
        server.createContext("/fapi/v1/allAlgoOrders", e -> {
            var matcher = java.util.regex.Pattern.compile("(?:^|&)startTime=(\\d+)(?:&|$)").matcher(e.getRequestURI().getQuery());
            if (!matcher.find()) { respondJson(e,400,"{}"); return; }
            long from = Long.parseLong(matcher.group(1)); actualStart.set(from);
            String response = !atRetentionEdge && from <= exchangeCreatedAt ? """
                [{"algoId":987,"clientAlgoId":"QHARD_shifted","algoStatus":"CANCELED","symbol":"FRAXUSDT","side":"SELL",
                  "positionSide":"LONG","orderType":"STOP_MARKET","quantity":"19330","triggerPrice":"0.4031",
                  "workingType":"MARK_PRICE","closePosition":false,"reduceOnly":false,"createTime":%d}]
                """.formatted(exchangeCreatedAt) : "[]";
            respondJson(e,200,response);
        });
        server.start();
        try {
            var properties = new org.dromara.quant.config.QuantProperties();
            properties.getBinance().setTestnetUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var adapter = new BinanceGatewayAdapter(properties);
            var credential = new ExchangeGateway.Credential("synthetic", "synthetic", "HMAC", "TESTNET");
            var actual = adapter.queryProtectionOrder(credential, null, "QHARD_shifted", "FRAXUSDT", intentAt);
            assertTrue(actualStart.get() <= exchangeCreatedAt, "history must cover the prior exchange-clock uncertainty");
            if (atRetentionEdge) assertNull(actual, "part of the widened interval is outside guaranteed retention");
            else { assertNotNull(actual); assertEquals(987L,actual.algoId()); assertEquals("CANCELED",actual.status()); }
        } finally { server.stop(0); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"clientOnlyActive","duplicateActive","unavailableActive","malformedActive","duplicateHistory","malformedHistory","conflictingHistoryId","definiteAbsence","knownIdPositiveHistory","knownIdEmptyHistory"})
    void protectionAbsenceRequiresCompleteUnambiguousActiveAndHistoryIdentity(String scenario) throws Exception {
        var activeReads = new java.util.concurrent.atomic.AtomicInteger();
        var historyReads = new java.util.concurrent.atomic.AtomicInteger();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        String row = """
            {"algoId":%d,"clientAlgoId":"QHARD_identity","algoStatus":"%s","symbol":"FRAXUSDT","side":"SELL",
            "positionSide":"LONG","orderType":"STOP_MARKET","quantity":"19330","triggerPrice":"0.4031",
            "workingType":"MARK_PRICE","closePosition":false,"reduceOnly":false}
            """;
        server.createContext("/fapi/v1/time", e -> respondJson(e,200,"{\"serverTime\":"+System.currentTimeMillis()+"}"));
        server.createContext("/fapi/v1/algoOrder",e -> respondJson(e,400,"{\"code\":-2013,\"msg\":\"Order does not exist.\"}"));
        server.createContext("/fapi/v1/openAlgoOrders",e -> {
            activeReads.incrementAndGet();
            switch(scenario) {
                case "clientOnlyActive" -> respondJson(e,200,"["+row.formatted(987,"NEW")+"]");
                case "duplicateActive" -> respondJson(e,200,"["+row.formatted(987,"NEW")+","+row.formatted(988,"NEW")+"]");
                case "unavailableActive", "knownIdPositiveHistory", "knownIdEmptyHistory" -> respondJson(e,400,"{\"code\":-1000,\"msg\":\"Unknown error\"}");
                case "malformedActive" -> respondJson(e,200,"[{\"clientAlgoId\":\"QHARD_identity\",\"algoStatus\":\"NEW\"}]");
                default -> respondJson(e,200,"[]");
            }
        });
        server.createContext("/fapi/v1/allAlgoOrders",e -> {
            historyReads.incrementAndGet();
            switch(scenario) {
                case "duplicateHistory" -> respondJson(e,200,"["+row.formatted(987,"CANCELED")+","+row.formatted(988,"EXPIRED")+"]");
                case "malformedHistory" -> respondJson(e,200,"[{\"algoStatus\":\"CANCELED\",\"symbol\":\"FRAXUSDT\"}]");
                case "conflictingHistoryId" -> respondJson(e,200,"["+row.formatted(988,"CANCELED")+"]");
                case "knownIdPositiveHistory" -> respondJson(e,200,"["+row.formatted(987,"CANCELED")+"]");
                default -> respondJson(e,200,"[]");
            }
        });
        server.start();
        try {
            var properties = new org.dromara.quant.config.QuantProperties();
            properties.getBinance().setTestnetUrl("http://127.0.0.1:"+server.getAddress().getPort());
            var adapter = new BinanceGatewayAdapter(properties);
            var credential = new ExchangeGateway.Credential("synthetic","synthetic","HMAC","TESTNET");
            Long id = scenario.startsWith("knownId") || "conflictingHistoryId".equals(scenario) ? 987L : null;
            if ("definiteAbsence".equals(scenario)) {
                assertThrows(org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException.class,
                    () -> adapter.queryProtectionOrder(credential,id,"QHARD_identity","FRAXUSDT",System.currentTimeMillis()-5000L));
                assertEquals(1,activeReads.get()); assertEquals(1,historyReads.get()); return;
            }
            var actual = adapter.queryProtectionOrder(credential,id,"QHARD_identity","FRAXUSDT",System.currentTimeMillis()-5000L);
            assertEquals(1,activeReads.get());
            if ("clientOnlyActive".equals(scenario)) { assertNotNull(actual); assertEquals(987L,actual.algoId()); assertEquals("NEW",actual.status()); assertEquals(0,historyReads.get()); }
            else if ("knownIdPositiveHistory".equals(scenario)) { assertNotNull(actual); assertEquals(987L,actual.algoId()); assertEquals("CANCELED",actual.status()); }
            else assertNull(actual,"an incomplete or conflicting exchange identity is never a definite absence");
        } finally { server.stop(0); }
    }

    private static void respondJson(com.sun.net.httpserver.HttpExchange exchange, int status, String payload) throws java.io.IOException {
        try (exchange) {
            byte[] body = payload.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    @Test
    void protectionMarkQueryUsesExchangeTimestampAndRejectsMissingOrWrongIdentity() throws Exception {
        var response = new java.util.concurrent.atomic.AtomicReference<>(
            "{\"symbol\":\"BTCUSDT\",\"markPrice\":\"100.02\",\"time\":1750000000000}");
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/fapi/v1/premiumIndex", exchange -> {
            try (exchange) {
                byte[] body = response.get().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var properties = new org.dromara.quant.config.QuantProperties();
            properties.getBinance().setTestnetUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var adapter = new BinanceGatewayAdapter(properties);
            var mark = adapter.queryMarkPriceForProtection("TESTNET", "BTCUSDT");
            assertNull(mark.lastTradePrice());
            assertEquals("100.02", mark.markPrice().toPlainString());
            assertEquals(Instant.ofEpochMilli(1750000000000L), mark.observedAt());

            response.set("{\"symbol\":\"BTCUSDT\",\"markPrice\":\"100.02\"}");
            assertThrows(IllegalStateException.class, () -> adapter.queryMarkPriceForProtection("TESTNET", "BTCUSDT"));
            response.set("{\"symbol\":\"ETHUSDT\",\"markPrice\":\"100.02\",\"time\":1750000000000}");
            assertThrows(IllegalStateException.class, () -> adapter.queryMarkPriceForProtection("TESTNET", "BTCUSDT"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void retriesTransientTlsHandshakeEofAndSucceeds() {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        String result = BinanceGatewayAdapter.executeWithNetworkRetries(() -> {
            if (attempts.incrementAndGet() <= 2) {
                var handshake = new javax.net.ssl.SSLHandshakeException("Remote host terminated the handshake");
                handshake.initCause(new java.io.EOFException("SSL peer shut down incorrectly"));
                throw new IllegalStateException("SDK transport failure", handshake);
            }
            return "ok";
        }, RestRequestScheduler.Kind.ACCOUNT, "TESTNET");

        assertEquals("ok", result);
        assertEquals(3, attempts.get());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 4, 400})
    void historyWarnsOnlyOnFinalFailureAndDoesNotTurnFailuresIntoEmptyResults(int scenario) throws Exception {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/fapi/v1/time", exchange -> {
            try (exchange) {
                byte[] body = ("{\"serverTime\":" + System.currentTimeMillis() + "}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.createContext("/fapi/v1/userTrades", exchange -> {
            try (exchange) {
                int attempt = attempts.incrementAndGet();
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                if (scenario != 400 && attempt <= scenario) {
                    // Truncate a successful HTTP response to cause an SDK-wrapped read failure.
                    exchange.sendResponseHeaders(200, 128);
                    exchange.getResponseBody().write('[');
                    return;
                }
                byte[] body = (scenario == 400 ? "{\"code\":-1121,\"msg\":\"sensitive-body-marker\"}" : "[]")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(scenario == 400 ? 400 : 200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(BinanceGatewayAdapter.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        server.start();
        try {
            var properties = new org.dromara.quant.config.QuantProperties();
            properties.getBinance().setTestnetUrl("http://127.0.0.1:" + server.getAddress().getPort());
            var adapter = new BinanceGatewayAdapter(properties);
            var credential = new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET");
            Instant now = Instant.now();
            var range = new ExchangeGateway.TimeRange(now.minusSeconds(90), now);
            if (scenario == 1) {
                assertTrue(adapter.queryTrades(credential, "BRUSDT", range).isEmpty());
            } else {
                assertThrows(RuntimeException.class, () -> adapter.queryTrades(credential, "BRUSDT", range));
            }
            assertEquals(scenario == 1 ? 2 : scenario == 400 ? 1 : 4, attempts.get());
            var warnings = appender.list.stream()
                .filter(event -> event.getLevel().isGreaterOrEqual(ch.qos.logback.classic.Level.WARN))
                .filter(event -> event.getFormattedMessage().contains("成交历史") || event.getFormattedMessage().contains("准备重试"))
                .toList();
            assertEquals(scenario == 1 ? 0 : 1, warnings.size());
            if (scenario != 1) {
                var warning = warnings.getFirst();
                assertTrue(warning.getFormattedMessage().contains("最终失败 symbol=BRUSDT runMode=TESTNET"));
                assertFalse(warning.getFormattedMessage().contains("sensitive-body-marker"));
                assertNull(warning.getThrowableProxy());
                if (scenario == 400) {
                    assertTrue(warning.getFormattedMessage().contains("httpStatus=400 binanceCode=-1121"));
                }
            }
        } finally {
            server.stop(0);
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void retriesOkHttpInterruptedIoTimeout() {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        String result = BinanceGatewayAdapter.executeWithNetworkRetries(() -> {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("SDK transport timeout",
                    new java.io.InterruptedIOException("timeout"));
            }
            return "ok";
        }, RestRequestScheduler.Kind.ACCOUNT, "LIVE");

        assertEquals("ok", result);
        assertEquals(2, attempts.get());
    }

    @Test
    void retriesHttp2StreamResetIoFailure() {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        String result = BinanceGatewayAdapter.executeWithNetworkRetries(() -> {
            if (attempts.incrementAndGet() == 1) {
                throw new IllegalStateException("SDK HTTP/2 request failure",
                    new java.io.IOException("stream was reset: CANCEL"));
            }
            return "ok";
        }, RestRequestScheduler.Kind.BACKGROUND, "LIVE");

        assertEquals("ok", result);
        assertEquals(2, attempts.get());
    }

    @Test
    void doesNotRetryWhenCallingThreadIsInterrupted() {
        Thread.currentThread().interrupt();
        try {
            assertFalse(BinanceGatewayAdapter.isTransientNetworkFailure(
                new java.io.InterruptedIOException("timeout")));
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void doesNotRetryCertificateValidationFailure() {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var failure = new IllegalStateException("TLS certificate validation failed",
            new java.security.cert.CertificateException("certificate expired"));

        RuntimeException thrown = assertThrows(RuntimeException.class, () ->
            BinanceGatewayAdapter.executeWithNetworkRetries(() -> {
                attempts.incrementAndGet();
                throw failure;
            }, RestRequestScheduler.Kind.ACCOUNT, "TESTNET"));

        assertSame(failure, thrown);
        assertEquals(1, attempts.get());
    }

    @Test
    void retriesTransientNetworkFailureAtMostThreeTimes() {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var failure = new IllegalStateException("connection reset", new java.net.SocketException("Connection reset"));

        RuntimeException thrown = assertThrows(RuntimeException.class, () ->
            BinanceGatewayAdapter.executeWithNetworkRetries(() -> {
                attempts.incrementAndGet();
                throw failure;
            }, RestRequestScheduler.Kind.ACCOUNT, "TESTNET"));

        assertSame(failure, thrown);
        assertEquals(4, attempts.get());
    }

    @Test
    void doesNotRetryLocallyDeferredRestRequest() {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var deferred = new org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException(5_000L);

        RuntimeException thrown = assertThrows(RuntimeException.class, () ->
            BinanceGatewayAdapter.executeWithNetworkRetries(() -> {
                attempts.incrementAndGet();
                throw deferred;
            }, RestRequestScheduler.Kind.ACCOUNT, "TESTNET"));

        assertSame(deferred, thrown);
        assertEquals(1, attempts.get());
    }
}
