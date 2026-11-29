package org.dromara.quant.account.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TradeCycleQueryServiceTest {

    @Test
    void acceptsUnicodeAndAsciiTradingSymbols() {
        assertTrue(TradeCycleQueryService.isValidSymbol("牛来USDT"));
        assertTrue(TradeCycleQueryService.isValidSymbol("BTCUSDT"));
    }

    @Test
    void rejectsBlankShortOverlongAndPunctuatedSymbols() {
        assertFalse(TradeCycleQueryService.isValidSymbol(null));
        assertFalse(TradeCycleQueryService.isValidSymbol(""));
        assertFalse(TradeCycleQueryService.isValidSymbol("  "));
        assertFalse(TradeCycleQueryService.isValidSymbol("A"));
        assertFalse(TradeCycleQueryService.isValidSymbol("BTC-USDT"));
        assertFalse(TradeCycleQueryService.isValidSymbol("123456789012345678901234567890123"));
    }
}
