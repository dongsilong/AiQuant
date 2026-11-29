package org.dromara.quant.exchange;

/**
 * 量化模块统一的交易对格式校验规则。
 */
public final class TradingSymbolValidator {
    private static final int MIN_LENGTH = 2;
    private static final int MAX_LENGTH = 32;

    private TradingSymbolValidator() {
    }

    /**
     * 允许 Unicode 字母和数字组成的交易对名称，长度按 Unicode 码点计算。
     * 首尾空白会被忽略；内部空白、标点和控制字符不属于有效交易对字符。
     */
    public static boolean isValid(String symbol) {
        if (symbol == null || symbol.isBlank()) {
            return false;
        }
        String normalized = symbol.trim();
        int length = normalized.codePointCount(0, normalized.length());
        return length >= MIN_LENGTH && length <= MAX_LENGTH
            && normalized.codePoints().allMatch(Character::isLetterOrDigit);
    }
}
