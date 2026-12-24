package org.dromara.quant.exchange;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

class QuantityNormalizerTest {
    private ExchangeGateway.SymbolRule rule(String lotMax, String marketMax) {
        return new ExchangeGateway.SymbolRule("TACUSDT", "USDT", 8, 8, new BigDecimal("0.00000001"),
            new BigDecimal("1"), new BigDecimal("1"), new BigDecimal(lotMax), new BigDecimal(marketMax),
            new BigDecimal("5"), "TRADING");
    }

    @Test
    void partialCloseChoosesLargestExecutableQuantityThatPreservesMinimumRemainder() {
        var rule = splitRule("2", "2", "4", "4");
        assertEquals(0, new BigDecimal("6").compareTo(QuantityNormalizer.executablePartialCloseQuantity(
            new BigDecimal("9"), BigDecimal.TEN, rule)));
        assertEquals(0, BigDecimal.TEN.compareTo(QuantityNormalizer.executablePartialCloseQuantity(
            BigDecimal.TEN, BigDecimal.TEN, rule)));
        assertEquals(0, new BigDecimal("4").compareTo(QuantityNormalizer.executablePartialCloseQuantity(
            new BigDecimal("5.5"), BigDecimal.TEN, rule)));
        assertEquals(BigDecimal.ZERO, QuantityNormalizer.executablePartialCloseQuantity(
            new BigDecimal("3"), BigDecimal.TEN, rule));
    }

    @Test
    void partialCloseDoesNotLeaveAnOffGridRemainderOrMaskMalformedGrid() {
        assertEquals(BigDecimal.ZERO, QuantityNormalizer.executablePartialCloseQuantity(
            new BigDecimal("3.5"), new BigDecimal("7"), splitRule("2", "2", "3", "3")));
        assertThrows(IllegalArgumentException.class, () -> QuantityNormalizer.executablePartialCloseQuantity(
            new BigDecimal("3"), new BigDecimal("7"), splitRule("2", "4", "3", "4")));
    }

    private ExchangeGateway.SymbolRule splitRule(String lot, String market, String lotMin, String marketMin) {
        return new ExchangeGateway.SymbolRule("TACUSDT", "USDT", 2, 2, new BigDecimal("0.01"),
            new BigDecimal(lot), new BigDecimal(market), new BigDecimal("100"), new BigDecimal("100"),
            BigDecimal.ONE, "TRADING", BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal(lotMin), new BigDecimal(marketMin));
    }

    @Test
    void protectionPriceRoundsTowardEarlierTriggerForEachSideAndOrderType() {
        var rule = new ExchangeGateway.SymbolRule("TACUSDT", "USDT", 2, 8, new BigDecimal("0.01"),
            BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("1000"), new BigDecimal("1000"),
            new BigDecimal("5"), "TRADING");
        BigDecimal raw = new BigDecimal("100.003");
        assertEquals(0, new BigDecimal("100.01").compareTo(QuantityNormalizer.protectionPrice(raw, rule, "LONG", "STOP_MARKET")));
        assertEquals(0, new BigDecimal("100.00").compareTo(QuantityNormalizer.protectionPrice(raw, rule, "SHORT", "STOP_MARKET")));
        assertEquals(0, new BigDecimal("100.00").compareTo(QuantityNormalizer.protectionPrice(raw, rule, "LONG", "TAKE_PROFIT_MARKET")));
        assertEquals(0, new BigDecimal("100.01").compareTo(QuantityNormalizer.protectionPrice(raw, rule, "SHORT", "TAKE_PROFIT_MARKET")));
    }

    @Test
    void priceAndProtectionPriceUseTheExchangeMinPriceAnchorAndBounds() {
        var rule = new ExchangeGateway.SymbolRule("TACUSDT", "USDT", 8, 8, new BigDecimal("0.10"),
            BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("1000"), new BigDecimal("1000"), new BigDecimal("5"), "TRADING",
            new BigDecimal("0.05"), new BigDecimal("10"), BigDecimal.ONE, BigDecimal.ONE);

        assertEquals(new BigDecimal("1.15"), QuantityNormalizer.price(new BigDecimal("1.19"), rule));
        assertEquals(new BigDecimal("1.15"), QuantityNormalizer.protectionPrice(new BigDecimal("1.11"), rule, "LONG", "STOP_MARKET"));
        assertEquals(new BigDecimal("1.05"), QuantityNormalizer.protectionPrice(new BigDecimal("1.11"), rule, "SHORT", "STOP_MARKET"));
        assertThrows(IllegalArgumentException.class, () -> QuantityNormalizer.price(new BigDecimal("10.01"), rule));
        assertThrows(IllegalArgumentException.class, () -> QuantityNormalizer.protectionPrice(new BigDecimal("0.04"), rule, "LONG", "STOP_MARKET"));
    }

    @Test
    void zeroPriceTickDisablesAlignmentButKeepsPriceBounds() {
        var rule = new ExchangeGateway.SymbolRule("TACUSDT", "USDT", 8, 8, BigDecimal.ZERO,
            BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("1000"), new BigDecimal("1000"), new BigDecimal("5"), "TRADING",
            new BigDecimal("0.05"), new BigDecimal("10"), BigDecimal.ONE, BigDecimal.ONE);

        assertEquals(new BigDecimal("1.123"), QuantityNormalizer.price(new BigDecimal("1.123"), rule));
        assertEquals(new BigDecimal("1.123"), QuantityNormalizer.protectionPrice(new BigDecimal("1.123"), rule, "LONG", "STOP_MARKET"));
        assertThrows(IllegalArgumentException.class, () -> QuantityNormalizer.price(new BigDecimal("10.01"), rule));
    }

    @Test
    void zeroLotStepDisablesOnlyLotAlignment() {
        var rule = new ExchangeGateway.SymbolRule("TACUSDT", "USDT", 8, 8, new BigDecimal("0.01"),
            BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("1000"), new BigDecimal("1000"), new BigDecimal("5"), "TRADING",
            BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("0.05"), BigDecimal.ZERO);

        assertEquals(new BigDecimal("0.137"), QuantityNormalizer.quantity(new BigDecimal("0.137"), rule));
    }

    @Test
    void marketStepRemainsEnforcedWhenLotStepIsDisabled() {
        var rule = new ExchangeGateway.SymbolRule("TACUSDT", "USDT", 8, 8, new BigDecimal("0.01"),
            BigDecimal.ZERO, new BigDecimal("0.02"), new BigDecimal("1000"), new BigDecimal("500"),
            new BigDecimal("5"), "TRADING", BigDecimal.ZERO, BigDecimal.ZERO,
            new BigDecimal("0.05"), new BigDecimal("0.03"));

        assertEquals(0, new BigDecimal("0.15").compareTo(
            QuantityNormalizer.quantity(new BigDecimal("0.159"), rule, "MARKET")));
    }

    @Test
    void bothMarketQuantityStepsCanBeDisabledWhileBoundsRemainActive() {
        var rule = new ExchangeGateway.SymbolRule("TACUSDT", "USDT", 8, 8, new BigDecimal("0.01"),
            BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("1000"), new BigDecimal("500"),
            new BigDecimal("5"), "TRADING", BigDecimal.ZERO, BigDecimal.ZERO,
            new BigDecimal("0.05"), BigDecimal.ZERO);

        assertEquals(new BigDecimal("0.137"),
            QuantityNormalizer.quantity(new BigDecimal("0.137"), rule, "MARKET"));
    }

    @Test
    void quantityMustMeetLotAndMarketMinimumQuantityFilters() {
        var rule = new ExchangeGateway.SymbolRule("TACUSDT", "USDT", 8, 8, new BigDecimal("0.01"),
            new BigDecimal("0.01"), new BigDecimal("0.02"), new BigDecimal("1000"), new BigDecimal("500"),
            new BigDecimal("5"), "TRADING", BigDecimal.ZERO, BigDecimal.ZERO,
            new BigDecimal("0.05"), new BigDecimal("0.09"));

        assertEquals(0, new BigDecimal("0.15").compareTo(QuantityNormalizer.quantity(new BigDecimal("0.159"), rule, "MARKET")));
        assertThrows(IllegalArgumentException.class, () -> QuantityNormalizer.quantity(new BigDecimal("0.08"), rule, "MARKET"));
        assertThrows(IllegalArgumentException.class, () -> QuantityNormalizer.quantity(new BigDecimal("0.04"), rule));
    }

    @Test
    void marketQuantityFindsIntersectionForDifferentlyAnchoredFilters() {
        var rule = new ExchangeGateway.SymbolRule("TACUSDT", "USDT", 8, 8, new BigDecimal("0.01"),
            new BigDecimal("0.02"), new BigDecimal("0.03"), new BigDecimal("1000"), new BigDecimal("500"),
            new BigDecimal("5"), "TRADING", BigDecimal.ZERO, BigDecimal.ZERO,
            new BigDecimal("0.03"), new BigDecimal("0.04"));

        assertEquals(0, new BigDecimal("0.13").compareTo(
            QuantityNormalizer.quantity(new BigDecimal("0.159"), rule, "MARKET")));
    }

    @Test
    void disabledMarketLotStepUsesLotGridButKeepsMarketQuantityBounds() {
        var rule = new ExchangeGateway.SymbolRule("TACUSDT", "USDT", 8, 8, new BigDecimal("0.01"),
            new BigDecimal("0.02"), BigDecimal.ZERO, new BigDecimal("1000"), new BigDecimal("0.14"),
            new BigDecimal("5"), "TRADING", BigDecimal.ZERO, BigDecimal.ZERO,
            new BigDecimal("0.05"), new BigDecimal("0.09"));

        assertEquals(0, new BigDecimal("0.13").compareTo(
            QuantityNormalizer.quantity(new BigDecimal("0.139"), rule, "MARKET")));
        assertThrows(IllegalArgumentException.class,
            () -> QuantityNormalizer.quantity(new BigDecimal("0.159"), rule, "MARKET"));
    }

    @Test
    void marketLotFilterWithDisabledMinimumKeepsZeroGridAnchor() {
        var rule = new ExchangeGateway.SymbolRule("TACUSDT", "USDT", 8, 8, new BigDecimal("0.01"),
            new BigDecimal("0.01"), new BigDecimal("0.02"), new BigDecimal("1000"), new BigDecimal("500"),
            new BigDecimal("5"), "TRADING", BigDecimal.ZERO, BigDecimal.ZERO,
            new BigDecimal("0.05"), BigDecimal.ZERO);

        assertEquals(0, new BigDecimal("0.14").compareTo(
            QuantityNormalizer.quantity(new BigDecimal("0.159"), rule, "MARKET")));
    }

    @Test
    void rejectsMarketLotFiltersWithoutACommonStepAlignedQuantity() {
        var rule = new ExchangeGateway.SymbolRule("TACUSDT", "USDT", 8, 8, new BigDecimal("0.01"),
            new BigDecimal("0.02"), new BigDecimal("0.04"), new BigDecimal("1000"), new BigDecimal("500"),
            new BigDecimal("5"), "TRADING", BigDecimal.ZERO, BigDecimal.ZERO,
            new BigDecimal("0.05"), new BigDecimal("0.06"));

        assertThrows(IllegalArgumentException.class, () -> QuantityNormalizer.quantity(new BigDecimal("1"), rule, "MARKET"));
    }

    @Test
    void rejectsUnknownProtectionOrderType() {
        var rule = rule("1000", "500");
        assertThrows(IllegalArgumentException.class,
            () -> QuantityNormalizer.protectionPrice(BigDecimal.ONE, rule, "LONG", "LIMIT"));
    }

    @Test
    void rejectsLimitQuantityAboveLotSizeMaximum() {
        var rule = rule("1000", "500");
        var error = assertThrows(IllegalArgumentException.class,
            () -> QuantityNormalizer.quantity(new BigDecimal("1001"), rule));
        assertTrue(error.getMessage().contains("TACUSDT"));
        assertTrue(error.getMessage().contains("1000"));
    }

    @Test
    void marketQuantityUsesSmallerPositiveMaximumFromBothFilters() {
        var rule = rule("1000", "500");
        var error = assertThrows(IllegalArgumentException.class,
            () -> QuantityNormalizer.quantity(new BigDecimal("501"), rule, "MARKET"));
        assertTrue(error.getMessage().contains("500"));
    }

    @Test
    void marketQuantityUsesLotMaximumWhenMarketMaximumIsNotConfigured() {
        var rule = rule("1000", "0");
        assertEquals(0, new BigDecimal("999").compareTo(
            QuantityNormalizer.quantity(new BigDecimal("999"), rule, "MARKET")));
        assertThrows(IllegalArgumentException.class,
            () -> QuantityNormalizer.quantity(new BigDecimal("1001"), rule, "MARKET"));
    }

    @Test
    void floorsQuantityBeforeApplyingMaximumCheck() {
        var rule = rule("1000.5", "1000.5");
        assertEquals(0, new BigDecimal("1000").compareTo(
            QuantityNormalizer.quantity(new BigDecimal("1000.9"), rule, "MARKET")));
    }

    @Test
    void missingMaximumDoesNotRejectValidQuantity() {
        var rule = new ExchangeGateway.SymbolRule("TACUSDT", "USDT", 8, 8, new BigDecimal("0.00000001"),
            BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("5"), "TRADING");
        assertEquals(0, BigDecimal.TEN.compareTo(QuantityNormalizer.quantity(BigDecimal.TEN, rule, "MARKET")));
    }
}
