package org.dromara.quant.exchange;

import java.util.Locale;

/**
 * 量化模块统一的交易对格式校验与规范化入口。
 *
 * <p>这里只校验应用层交易对标识格式，不代表交易所一定已上架该交易对；
 * 交易所存在性和交易规则由 ExchangeGateway 负责核实。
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

    /**
     * 在外部输入边界完成格式校验并统一大写。
     */
    public static String normalize(String symbol) {
        if (!isValid(symbol)) {
            throw new IllegalArgumentException("交易对格式无效");
        }
        return symbol.trim().toUpperCase(Locale.ROOT);
    }
}
