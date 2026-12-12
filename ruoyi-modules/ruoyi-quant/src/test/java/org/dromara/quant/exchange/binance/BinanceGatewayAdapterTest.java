package org.dromara.quant.exchange.binance;

import org.dromara.quant.exchange.ExchangeGateway;

import org.junit.jupiter.api.Test;
import com.binance.connector.client.common.ApiException;
import com.binance.connector.client.derivatives_trading_usds_futures.rest.model.QueryAllAlgoOrdersResponseInner;

import java.util.List;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class BinanceGatewayAdapterTest {
    static final class ActualQuantityAlgoOrder extends QueryAllAlgoOrdersResponseInner {
        public String getActualQty() { return "0.25"; }
    }

    @Test
    void preservesSdkDecimalValuesOnlyWhenDoubleConversionIsExact() {
        assertEquals(0.1d, BinanceGatewayAdapter.exactSdkDecimal(new java.math.BigDecimal("0.1"), "数量"));
        assertEquals(0.00000123d, BinanceGatewayAdapter.exactSdkDecimal(new java.math.BigDecimal("0.00000123"), "价格"));
        assertThrows(IllegalArgumentException.class,
            () -> BinanceGatewayAdapter.exactSdkDecimal(new java.math.BigDecimal("9007199254740993"), "数量"));
        assertThrows(IllegalArgumentException.class,
            () -> BinanceGatewayAdapter.exactSdkDecimal(new java.math.BigDecimal("0.123456789012345678"), "保护触发价格"));
        assertThrows(IllegalArgumentException.class,
            () -> BinanceGatewayAdapter.exactSdkDecimal(new java.math.BigDecimal("1E-400"), "数量"));
    }

    @Test
    void rejectsMissingRequiredOrderDecimalsButAcceptsLegitimateZero() {
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.decimalRequired(null, "price"));
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.decimalRequired("", "origQty"));
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.decimalRequired(" ", "executedQty"));
        assertEquals(0, java.math.BigDecimal.ZERO.compareTo(BinanceGatewayAdapter.decimalRequired("0", "price")));
        assertEquals(new java.math.BigDecimal("0.00000001"),
            BinanceGatewayAdapter.decimalRequired("0.00000001", "origQty"));
    }

    @Test
    void requiresCompleteDecimalFactsForOpenPositionsButAllowsEmptyPositionFields() {
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.positionSnapshot(
            "BTCUSDT", "LONG", "0.1", null, "100", "0", "90", null, 10, Instant.EPOCH));
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.positionSnapshot(
            "BTCUSDT", "LONG", "0.1", "100", null, "0", "90", null, 10, Instant.EPOCH));
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.positionSnapshot(
            "BTCUSDT", "LONG", "0.1", "100", "101", null, "90", null, 10, Instant.EPOCH));
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.positionSnapshot(
            "BTCUSDT", "LONG", "0.1", "100", "101", "0", null, null, 10, Instant.EPOCH));

        var open = BinanceGatewayAdapter.positionSnapshot(
            "BTCUSDT", "LONG", "0.1", "100", "101", "0", "90", null, 10, Instant.EPOCH);
        assertEquals(new java.math.BigDecimal("0.1"), open.quantity());
        assertEquals(java.math.BigDecimal.ZERO, open.unrealizedPnl());
        assertNull(open.margin());

        var flat = BinanceGatewayAdapter.positionSnapshot(
            "BTCUSDT", "LONG", "0", null, null, null, null, null, 10, Instant.EPOCH);
        assertEquals(java.math.BigDecimal.ZERO, flat.quantity());
        assertNull(flat.entryPrice());
        assertNull(flat.markPrice());
        assertNull(flat.unrealizedPnl());
        assertNull(flat.liquidationPrice());
    }

    @Test
    void preservesOptionalQuantityForClosePositionAlgoOrders() {
        assertNull(BinanceGatewayAdapter.protectionQuantity(null, Boolean.TRUE));
        assertNull(BinanceGatewayAdapter.protectionQuantity("", Boolean.TRUE));
        assertEquals(new java.math.BigDecimal("0.25"),
            BinanceGatewayAdapter.protectionQuantity("0.25", Boolean.TRUE));
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.protectionQuantity(null, Boolean.FALSE));
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.protectionQuantity(null, null));
        assertEquals(0, java.math.BigDecimal.ZERO.compareTo(BinanceGatewayAdapter.protectionQuantity("0", Boolean.FALSE)));
    }

    @Test
    void preservesMissingAveragePriceAsUnknownInsteadOfInventingZero() {
        assertNull(BinanceGatewayAdapter.averagePrice(null));
        assertNull(BinanceGatewayAdapter.averagePrice(""));
        assertEquals(new java.math.BigDecimal("12.3400"), BinanceGatewayAdapter.averagePrice("12.3400"));
    }

    @Test
    void preservesMissingAlgoBooleanMetadataInsteadOfInventingFalse() {
        var adapter = new BinanceGatewayAdapter(new org.dromara.quant.config.QuantProperties());
        var missing = new QueryAllAlgoOrdersResponseInner();
        var explicitFalse = new QueryAllAlgoOrdersResponseInner().reduceOnly(false).closePosition(false);
        var explicitTrue = new QueryAllAlgoOrdersResponseInner().reduceOnly(true).closePosition(true);

        Boolean missingReduceOnly = org.springframework.test.util.ReflectionTestUtils.invokeMethod(adapter, "nullableBoolean", missing, "getReduceOnly");
        Boolean falseReduceOnly = org.springframework.test.util.ReflectionTestUtils.invokeMethod(adapter, "nullableBoolean", explicitFalse, "getReduceOnly");
        Boolean trueClosePosition = org.springframework.test.util.ReflectionTestUtils.invokeMethod(adapter, "nullableBoolean", explicitTrue, "getClosePosition");

        assertNull(missingReduceOnly);
        assertEquals(Boolean.FALSE, falseReduceOnly);
        assertEquals(Boolean.TRUE, trueClosePosition);
    }

    @Test
    void protectionSnapshotPreservesWorkingTypeAndLegacyConstructorDefaultsItToNull() {
        var current = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 1L, "QHARD_current", "NEW", "SELL", "LONG",
            "STOP_MARKET", new java.math.BigDecimal("1"), new java.math.BigDecimal("100"), Instant.EPOCH,
            java.math.BigDecimal.ZERO, Boolean.FALSE, Boolean.FALSE, null, null, Instant.EPOCH, null, "MARK_PRICE");
        var legacy = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 1L, "QHARD_legacy", "NEW", "SELL", "LONG",
            "STOP_MARKET", new java.math.BigDecimal("1"), new java.math.BigDecimal("100"), Instant.EPOCH);

        assertEquals("MARK_PRICE", current.workingType());
        assertNull(legacy.workingType());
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
        assertEquals(1, BinanceGatewayAdapter.restRequestWeight(new okhttp3.Request.Builder()
            .url("https://fapi.binance.com/fapi/v1/order").build()));
        assertEquals(20, BinanceGatewayAdapter.restRequestWeight(new okhttp3.Request.Builder()
            .url("https://fapi.binance.com/fapi/v1/aggTrades?symbol=BTCUSDT").build()));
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
    void rejectsTradeRowsMissingRequiredDecimalFields() {
        var valid = new com.binance.connector.client.derivatives_trading_usds_futures.rest.model.AccountTradeListResponseInner()
            .symbol("BTCUSDT").id(123L).orderId(456L).side("SELL").qty("0.5").price("100")
            .commission("0.01").commissionAsset("USDT").realizedPnl("0").time(1_762_000_000_000L);
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.tradeSnapshot(
            new com.binance.connector.client.derivatives_trading_usds_futures.rest.model.AccountTradeListResponseInner()
                .symbol("BTCUSDT").id(123L).orderId(456L).side("SELL").price("100").commission("0.01").realizedPnl("0")));
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.tradeSnapshot(
            new com.binance.connector.client.derivatives_trading_usds_futures.rest.model.AccountTradeListResponseInner()
                .symbol("BTCUSDT").id(123L).orderId(456L).side("SELL").qty("0.5").commission("0.01").realizedPnl("0")));
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.tradeSnapshot(
            new com.binance.connector.client.derivatives_trading_usds_futures.rest.model.AccountTradeListResponseInner()
                .symbol("BTCUSDT").id(123L).orderId(456L).side("SELL").qty("0.5").price("100").realizedPnl("0")));
        assertThrows(IllegalStateException.class, () -> BinanceGatewayAdapter.tradeSnapshot(
            new com.binance.connector.client.derivatives_trading_usds_futures.rest.model.AccountTradeListResponseInner()
                .symbol("BTCUSDT").id(123L).orderId(456L).side("SELL").qty("0.5").price("100").commission("0.01")));
        assertEquals(0, java.math.BigDecimal.ZERO.compareTo(BinanceGatewayAdapter.tradeSnapshot(valid).realizedPnl()));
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
    void treatsOnlyUntriggeredTerminalAlgoOrderWithoutChildAsZeroFill() {
        assertEquals(java.math.BigDecimal.ZERO, BinanceGatewayAdapter.protectionExecutedQuantity("CANCELED", null, null, null));
        assertEquals(java.math.BigDecimal.ZERO, BinanceGatewayAdapter.protectionExecutedQuantity("EXPIRED", null, null, null));
        assertNull(BinanceGatewayAdapter.protectionExecutedQuantity("FINISHED", null, null, null));
        assertEquals(new java.math.BigDecimal("0.25"), BinanceGatewayAdapter.protectionExecutedQuantity("FINISHED", new java.math.BigDecimal("0.25"), 77L, 1_760_760_000_500L));
        assertNull(BinanceGatewayAdapter.protectionExecutedQuantity("CANCELED", null, 77L, null));
        assertNull(BinanceGatewayAdapter.protectionExecutedQuantity("CANCELED", null, null, 1_760_760_000_500L));
        assertNull(BinanceGatewayAdapter.protectionExecutedQuantity("EXPIRED", null, null, 1L));
    }

    @Test
    void mapsOnlyExactRecentAlgoHistoryRecordAndConfirmsUntriggeredTerminalAsZeroFill() {
        QueryAllAlgoOrdersResponseInner other = new QueryAllAlgoOrdersResponseInner().symbol("BTCUSDT").algoId(11L).clientAlgoId("OTHER")
            .algoStatus("CANCELED").updateTime(1_760_760_000_000L);
        QueryAllAlgoOrdersResponseInner match = new QueryAllAlgoOrdersResponseInner().symbol("BTCUSDT").algoId(12L).clientAlgoId("QFTP_exact")
            .orderType("TAKE_PROFIT_MARKET").side("SELL").positionSide("BOTH").quantity("5").triggerPrice("100")
            .algoStatus("CANCELED").createTime(1_760_759_990_000L).updateTime(1_760_760_001_000L)
            .reduceOnly(true).closePosition(false);

        var snapshot = BinanceGatewayAdapter.findExactAlgoHistory(List.of(other, match), "BTCUSDT", null, "QFTP_exact");

        assertNotNull(snapshot);
        assertEquals(12L, snapshot.algoId());
        assertEquals("QFTP_exact", snapshot.clientAlgoId());
        assertEquals("CANCELED", snapshot.status());
        assertEquals(0, snapshot.executedQuantity().compareTo(java.math.BigDecimal.ZERO));
        assertEquals(Instant.ofEpochMilli(1_760_759_990_000L), snapshot.createTime());
        assertNull(snapshot.triggerTime());
        assertNull(BinanceGatewayAdapter.findExactAlgoHistory(List.of(match), "BTCUSDT", null, "QFTP_other"));

        QueryAllAlgoOrdersResponseInner triggeredButUnknownFill = new QueryAllAlgoOrdersResponseInner().symbol("BTCUSDT").algoId(15L)
            .clientAlgoId("QFTP_triggered_unknown_fill").orderType("STOP_MARKET").side("SELL").positionSide("BOTH")
            .quantity("1").triggerPrice("100").algoStatus("CANCELED").createTime(1_760_759_990_000L)
            .updateTime(1_760_760_001_000L).triggerTime(1_760_760_000_500L);
        var triggeredSnapshot = BinanceGatewayAdapter.findExactAlgoHistory(List.of(triggeredButUnknownFill), "BTCUSDT", 15L,
            "QFTP_triggered_unknown_fill");
        assertNotNull(triggeredSnapshot);
        assertNull(triggeredSnapshot.executedQuantity());
        assertEquals(Instant.ofEpochMilli(1_760_760_000_500L), triggeredSnapshot.triggerTime());
    }

    @Test
    void historicalAlgoSnapshotPreservesUnknownPositionModeMetadata() {
        QueryAllAlgoOrdersResponseInner terminal = new QueryAllAlgoOrdersResponseInner().symbol("BTCUSDT").algoId(14L)
            .clientAlgoId("QHARD_unknown_mode").orderType("STOP_MARKET").side("SELL").positionSide("BOTH")
            .quantity("1").triggerPrice("99").algoStatus("CANCELED").createTime(1_760_759_990_000L)
            .updateTime(1_760_760_001_000L);

        var snapshot = BinanceGatewayAdapter.findExactAlgoHistory(List.of(terminal), "BTCUSDT", 14L, "QHARD_unknown_mode");

        assertNotNull(snapshot);
        assertNull(snapshot.reduceOnly());
        assertNull(snapshot.closePosition());
    }

    @Test
    void mapsActualAlgoQuantityFromHistoricalTriggeredOrderWithoutInventingZero() {
        ActualQuantityAlgoOrder triggered = new ActualQuantityAlgoOrder();
        triggered.symbol("BTCUSDT").algoId(13L)
            .clientAlgoId("QHARD_triggered").orderType("STOP_MARKET").side("SELL").positionSide("BOTH")
            .quantity("1").triggerPrice("99").algoStatus("FINISHED")
            .createTime(1_760_759_990_000L).updateTime(1_760_760_001_000L).triggerTime(1_760_760_000_500L)
            .reduceOnly(true).closePosition(false);

        var snapshot = BinanceGatewayAdapter.findExactAlgoHistory(List.of(triggered), "BTCUSDT", 13L, "QHARD_triggered");

        assertNotNull(snapshot);
        assertEquals(0, new java.math.BigDecimal("0.25").compareTo(snapshot.executedQuantity()));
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
