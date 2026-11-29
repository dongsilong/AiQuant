package org.dromara.quant.market;

import java.util.Locale;

/**
 * Canonical validation and normalization for application trading-symbol identifiers.
 * Exchange listing/existence checks remain the responsibility of the exchange adapter.
 */
public final class TradingSymbolValidator {
    private TradingSymbolValidator() {
    }

    public static boolean isValid(String symbol) {
        try {
            normalize(symbol);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    public static String normalize(String symbol) {
        if (symbol == null) {
            throw new IllegalArgumentException("交易对不能为空");
        }
        String normalized = symbol.trim();
        int length = normalized.codePointCount(0, normalized.length());
        if (length < 2 || length > 32 || !normalized.codePoints().allMatch(Character::isLetterOrDigit)) {
            throw new IllegalArgumentException("交易对格式无效");
        }
        return normalized.toUpperCase(Locale.ROOT);
    }
}
