package org.dromara.quant.exchange;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TradingSymbolValidatorTest {

    @Test
    void acceptsUnicodeLettersAndDigits() {
        assertTrue(TradingSymbolValidator.isValid("牛来USDT"));
        assertEquals("牛来USDT", TradingSymbolValidator.normalize(" 牛来USDT "));
    }

    @Test
    void normalizesAsciiSymbolsToUppercase() {
        assertEquals("BTCUSDT", TradingSymbolValidator.normalize(" btcusdt "));
    }

    @Test
    void rejectsWhitespacePunctuationAndInvalidLengths() {
        assertFalse(TradingSymbolValidator.isValid("BTC USDT"));
        assertFalse(TradingSymbolValidator.isValid("BTC-USDT"));
        assertFalse(TradingSymbolValidator.isValid("A"));
        assertFalse(TradingSymbolValidator.isValid("A".repeat(33)));
        assertThrows(IllegalArgumentException.class, () -> TradingSymbolValidator.normalize("BTC-USDT"));
    }
}
