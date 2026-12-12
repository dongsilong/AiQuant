package org.dromara.quant.exchange;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TradingSymbolValidatorTest {

    @Test
    void acceptsAsciiAndUnicodeTradingSymbols() {
        assertTrue(TradingSymbolValidator.isValid("BTCUSDT"));
        assertTrue(TradingSymbolValidator.isValid("牛来USDT"));
        assertTrue(TradingSymbolValidator.isValid(" BTCUSDT "));
    }

    @Test
    void rejectsInvalidTradingSymbols() {
        assertFalse(TradingSymbolValidator.isValid(null));
        assertFalse(TradingSymbolValidator.isValid(""));
        assertFalse(TradingSymbolValidator.isValid("  "));
        assertFalse(TradingSymbolValidator.isValid("A"));
        assertFalse(TradingSymbolValidator.isValid("BTC-USDT"));
        assertFalse(TradingSymbolValidator.isValid("BTC USDT"));
        assertFalse(TradingSymbolValidator.isValid("123456789012345678901234567890123"));
    }
}
