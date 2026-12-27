package org.dromara.quant.exchange;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;

/**
 * 按交易所 PRICE_FILTER/LOT_SIZE 归一化；过滤器数值为0表示对应限制关闭。
 */
public final class QuantityNormalizer {
    private QuantityNormalizer() {
    }

    /** 根据 PRICE_FILTER 的 minPrice 锚点向下规范化价格。 */
    public static BigDecimal price(BigDecimal value, ExchangeGateway.SymbolRule rule) {
        validatePriceInput(value, rule);
        validatePriceRange(value, rule);
        BigDecimal normalized = rule.priceTickSize().signum() > 0
            ? align(value, rule.priceTickSize(), positiveOrZero(rule.minPrice()), RoundingMode.FLOOR)
            : value.stripTrailingZeros();
        validatePriceRange(normalized, rule);
        if (normalized.signum() <= 0) {
            throw new IllegalArgumentException("价格按交易所步进归一化后不大于零");
        }
        return normalized;
    }

    /**
     * 按持仓方向和条件单类型取整，使触发价朝更早触发的方向靠拢。
     * STOP_MARKET：LONG 向上、SHORT 向下；TAKE_PROFIT_MARKET：LONG 向下、SHORT 向上。
     */
    public static BigDecimal protectionPrice(BigDecimal value, ExchangeGateway.SymbolRule rule, String direction) {
        return protectionPrice(value, rule, direction, "STOP_MARKET");
    }

    public static BigDecimal protectionPrice(BigDecimal value, ExchangeGateway.SymbolRule rule, String direction, String orderType) {
        validatePriceInput(value, rule);
        validatePriceRange(value, rule);
        boolean isLong = "LONG".equalsIgnoreCase(direction);
        boolean isShort = "SHORT".equalsIgnoreCase(direction);
        if (!isLong && !isShort) {
            throw new IllegalArgumentException("保护价格缺少明确持仓方向");
        }
        boolean stopMarket = "STOP_MARKET".equalsIgnoreCase(orderType);
        boolean takeProfitMarket = "TAKE_PROFIT_MARKET".equalsIgnoreCase(orderType);
        if (!stopMarket && !takeProfitMarket) {
            throw new IllegalArgumentException("不支持的保护订单类型: " + orderType);
        }
        boolean roundUp = stopMarket == isLong;
        BigDecimal normalized = rule.priceTickSize().signum() > 0
            ? align(value, rule.priceTickSize(), positiveOrZero(rule.minPrice()), roundUp ? RoundingMode.CEILING : RoundingMode.FLOOR)
            : value.stripTrailingZeros();
        validatePriceRange(normalized, rule);
        if (normalized.signum() <= 0) {
            throw new IllegalArgumentException("保护触发价按交易所步进归一化后不大于零");
        }
        return normalized;
    }

    /**
     * 市价子订单必须同时满足 LOT_SIZE 与 MARKET_LOT_SIZE。
     * 按两个过滤器各自的 minQty/stepSize 求交集；没有共同合法数量时失败关闭。
     */
    public static BigDecimal quantity(BigDecimal value, ExchangeGateway.SymbolRule rule, String orderType) {
        if (rule == null || !"MARKET".equalsIgnoreCase(orderType)) {
            return quantity(value, rule);
        }
        BigDecimal lot = rule.stepSize();
        BigDecimal market = rule.marketStepSize();
        if (lot != null && lot.signum() < 0 || market != null && market.signum() < 0) {
            throw new IllegalArgumentException("交易对数量步长规则无效");
        }
        BigDecimal marketMinimum = positiveOrZero(rule.marketMinQuantity());
        BigDecimal marketMaximum = positiveOrZero(rule.marketMaxQuantity());
        if (lot == null || lot.signum() <= 0) {
            BigDecimal minQuantity = maxPositive(rule.minQuantity(), marketMinimum);
            BigDecimal maxQuantity = minPositive(rule.maxQuantity(), marketMaximum);
            if (value == null || value.signum() <= 0 || minQuantity.signum() > 0 && value.compareTo(minQuantity) < 0) {
                throw new IllegalArgumentException("订单数量低于交易所最小允许数量 " + minQuantity.toPlainString());
            }
            BigDecimal normalized = market != null && market.signum() > 0
                ? align(value, market, marketMinimum, RoundingMode.FLOOR)
                : value.stripTrailingZeros();
            validateNormalizedQuantity(normalized, minQuantity, rule);
            if (maxQuantity.signum() > 0 && normalized.compareTo(maxQuantity) > 0) {
                throw new IllegalArgumentException("交易对 " + rule.symbol() + " 数量 " + normalized.toPlainString()
                    + " 超过最大允许数量 " + maxQuantity.toPlainString());
            }
            return normalized;
        }
        if (market == null || market.signum() <= 0) {
            BigDecimal normalized = quantity(value, rule);
            if (marketMinimum.signum() > 0 && normalized.compareTo(marketMinimum) < 0
                || marketMaximum.signum() > 0 && normalized.compareTo(marketMaximum) > 0) {
                throw new IllegalArgumentException("订单数量不满足 MARKET_LOT_SIZE 最小/最大数量限制");
            }
            return normalized;
        }
        BigDecimal lotMinimum = positiveOrZero(rule.minQuantity());
        int scale = Math.max(0, Math.max(Math.max(lot.scale(), market.scale()),
            Math.max(lotMinimum.scale(), marketMinimum.scale())));
        BigInteger lotStep = lot.movePointRight(scale).toBigIntegerExact();
        BigInteger marketStep = market.movePointRight(scale).toBigIntegerExact();
        BigInteger lotAnchor = lotMinimum.movePointRight(scale).toBigIntegerExact();
        BigInteger marketAnchor = marketMinimum.movePointRight(scale).toBigIntegerExact();
        BigInteger gcd = lotStep.gcd(marketStep);
        BigInteger difference = marketAnchor.subtract(lotAnchor);
        if (difference.remainder(gcd).signum() != 0) {
            throw new IllegalArgumentException("交易对 " + rule.symbol() + " 的 LOT_SIZE 与 MARKET_LOT_SIZE 没有共同有效数量步进");
        }
        BigInteger marketModulus = marketStep.divide(gcd);
        BigInteger offset = marketModulus.equals(BigInteger.ONE) ? BigInteger.ZERO
            : difference.divide(gcd).multiply(lotStep.divide(gcd).modInverse(marketModulus)).mod(marketModulus);
        BigInteger commonStep = lotStep.divide(gcd).multiply(marketStep);
        BigInteger firstCommon = lotAnchor.add(lotStep.multiply(offset));
        BigInteger minAnchor = lotAnchor.max(marketAnchor);
        if (firstCommon.compareTo(minAnchor) < 0) {
            BigInteger distance = minAnchor.subtract(firstCommon);
            firstCommon = firstCommon.add(distance.add(commonStep).subtract(BigInteger.ONE).divide(commonStep).multiply(commonStep));
        }
        BigDecimal minQuantity = new BigDecimal(minAnchor, scale);
        BigDecimal maxQuantity = minPositive(rule.maxQuantity(), rule.marketMaxQuantity());
        if (value == null || value.compareTo(minQuantity) < 0) {
            throw new IllegalArgumentException("订单数量低于交易所最小允许数量 " + minQuantity.toPlainString());
        }
        BigInteger input = value.movePointRight(scale).toBigInteger();
        if (input.compareTo(firstCommon) < 0) {
            throw new IllegalArgumentException("订单数量无法满足 LOT_SIZE 与 MARKET_LOT_SIZE 的共同步进");
        }
        BigInteger normalizedUnits = firstCommon.add(input.subtract(firstCommon).divide(commonStep).multiply(commonStep));
        BigDecimal normalized = new BigDecimal(normalizedUnits, scale).stripTrailingZeros();
        validateNormalizedQuantity(normalized, minQuantity, rule);
        if (maxQuantity != null && maxQuantity.signum() > 0 && normalized.compareTo(maxQuantity) > 0) {
            throw new IllegalArgumentException("交易对 " + rule.symbol() + " 数量 " + normalized.toPlainString()
                + " 超过最大允许数量 " + maxQuantity.toPlainString());
        }
        return normalized;
    }

    /**
     * A discretionary partial close must leave either no position or an independently executable remainder.
     * Preserve the largest executable quantity not exceeding the requested target; never round the remainder away.
     */
    public static BigDecimal executablePartialCloseQuantity(BigDecimal requested, BigDecimal positionQuantity,
                                                            ExchangeGateway.SymbolRule rule) {
        if (requested == null || requested.signum() < 0 || positionQuantity == null || positionQuantity.signum() <= 0
            || rule == null || negative(rule.stepSize()) || negative(rule.marketStepSize())
            || negative(rule.minQuantity()) || negative(rule.marketMinQuantity())
            || negative(rule.maxQuantity()) || negative(rule.marketMaxQuantity())) {
            throw new IllegalArgumentException("部分平仓数量或交易所过滤规则无效");
        }
        BigDecimal minimum = positiveOrZero(rule.minQuantity()).max(positiveOrZero(rule.marketMinQuantity()));
        BigDecimal maximum = minPositive(rule.maxQuantity(), rule.marketMaxQuantity());
        if (maximum.signum() > 0 && maximum.compareTo(minimum) < 0) {
            throw new IllegalArgumentException("市价数量上下限不相容");
        }
        if (maximum.signum() > 0 && partialCandidate(maximum, rule).signum() == 0) {
            throw new IllegalArgumentException("市价数量限制内不存在可执行数量");
        }
        BigDecimal requestedCap = requested.min(positionQuantity);
        if (maximum.signum() > 0) requestedCap = requestedCap.min(maximum);
        BigDecimal close = partialCandidate(requestedCap, rule);
        if (close.signum() == 0) return close;
        BigDecimal remainder = positionQuantity.subtract(close);
        if (remainder.signum() == 0) return close;

        // All valid candidates differ by the common step. Derive the smallest positive valid quantity
        // from the already normalized candidate; no exhaustive search or guessed filter anchor.
        BigDecimal step = commonMarketStep(positiveOrZero(rule.stepSize()), positiveOrZero(rule.marketStepSize()));
        BigDecimal smallest = minimum;
        if (step.signum() > 0) {
            smallest = close.subtract(close.subtract(minimum).divide(step, 0, RoundingMode.FLOOR).multiply(step));
            if (smallest.signum() == 0) smallest = step;
        }
        if (remainder.compareTo(smallest) < 0) {
            close = partialCandidate(requestedCap.min(positionQuantity.subtract(smallest)), rule);
            if (close.signum() == 0) return close;
            remainder = positionQuantity.subtract(close);
        }
        if (maximum.signum() > 0 && remainder.compareTo(maximum) > 0) return BigDecimal.ZERO;
        return remainder.signum() == 0 || partialCandidate(remainder, rule).compareTo(remainder) == 0
            ? close : BigDecimal.ZERO;
    }

    private static boolean negative(BigDecimal value) {
        return value != null && value.signum() < 0;
    }

    private static BigDecimal commonMarketStep(BigDecimal lot, BigDecimal market) {
        if (lot.signum() == 0) return market;
        if (market.signum() == 0) return lot;
        int scale = Math.max(0, Math.max(lot.scale(), market.scale()));
        BigInteger a = lot.movePointRight(scale).toBigIntegerExact();
        BigInteger b = market.movePointRight(scale).toBigIntegerExact();
        return new BigDecimal(a.divide(a.gcd(b)).multiply(b), scale);
    }

    private static BigDecimal partialCandidate(BigDecimal candidate, ExchangeGateway.SymbolRule rule) {
        if (candidate.signum() <= 0) return BigDecimal.ZERO;
        try {
            return quantity(candidate, rule, "MARKET");
        } catch (IllegalArgumentException ex) {
            String message = ex.getMessage();
            if (message != null && (message.startsWith("订单数量低于交易所最小允许数量")
                || message.startsWith("订单数量无法满足 LOT_SIZE 与 MARKET_LOT_SIZE 的共同步进")
                || message.startsWith("订单数量按步进取整后低于最小允许数量")
                || message.startsWith("订单数量不满足 MARKET_LOT_SIZE")
                    && candidate.compareTo(positiveOrZero(rule.marketMinQuantity()).add(positiveOrZero(rule.stepSize()))) < 0)) {
                return BigDecimal.ZERO;
            }
            throw ex;
        }
    }

    /** Match a fully filled close against precisely the same normalizer used to submit it. */
    public static boolean matchesFilledMarketClose(String symbol, String type, String status, BigDecimal target,
            BigDecimal original, BigDecimal executed, ExchangeGateway.SymbolRule rule) {
        if (rule == null || symbol == null || !symbol.equalsIgnoreCase(rule.symbol())
            || !"MARKET".equalsIgnoreCase(type) || !"FILLED".equalsIgnoreCase(status)
            || target == null || original == null || original.signum() <= 0 || original.compareTo(target) >= 0
            || executed == null || executed.compareTo(original) != 0) {
            return false;
        }
        try {
            return original.compareTo(quantity(target, rule, "MARKET")) == 0;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    /** 按 LOT_SIZE 的 minQty 锚点向下截断，并校验最小/最大数量。 */
    public static BigDecimal quantity(BigDecimal value, ExchangeGateway.SymbolRule rule) {
        if (value == null || rule == null || rule.stepSize() == null || rule.stepSize().signum() < 0) {
            throw new IllegalArgumentException("交易对缺少有效数量规则");
        }
        BigDecimal minQuantity = positiveOrZero(rule.minQuantity());
        if (value.signum() <= 0 || minQuantity.signum() > 0 && value.compareTo(minQuantity) < 0) {
            throw new IllegalArgumentException("订单数量低于交易所最小允许数量 " + minQuantity.toPlainString());
        }
        BigDecimal normalized = rule.stepSize().signum() > 0
            ? align(value, rule.stepSize(), minQuantity, RoundingMode.FLOOR)
            : value.stripTrailingZeros();
        validateNormalizedQuantity(normalized, minQuantity, rule);
        if (rule.maxQuantity() != null && rule.maxQuantity().signum() > 0 && normalized.compareTo(rule.maxQuantity()) > 0) {
            throw new IllegalArgumentException("交易对 " + rule.symbol() + " 数量 " + normalized.toPlainString()
                + " 超过最大允许数量 " + rule.maxQuantity().toPlainString());
        }
        return normalized;
    }

    private static void validateNormalizedQuantity(BigDecimal normalized, BigDecimal minimum, ExchangeGateway.SymbolRule rule) {
        if (rule.minNotional() == null || rule.minNotional().signum() <= 0) {
            throw new IllegalArgumentException("交易对缺少有效最小数量或最小名义价值规则");
        }
        // minQty 可以为零，此时向下取整到零仍表示数量不足，不能误判为交易规则缺失。
        if (normalized.signum() <= 0 || normalized.compareTo(minimum) < 0) {
            throw new IllegalArgumentException("订单数量按步进取整后低于最小允许数量");
        }
    }

    /** 校验订单名义价值是否满足最小要求。 */
    public static void requireNotional(BigDecimal price, BigDecimal quantity, ExchangeGateway.SymbolRule rule) {
        if (price == null || quantity == null || rule == null || rule.minNotional() == null
            || price.multiply(quantity).compareTo(rule.minNotional()) < 0) {
            throw new IllegalArgumentException("订单名义价值低于交易所最小限制");
        }
    }

    private static void validatePriceInput(BigDecimal value, ExchangeGateway.SymbolRule rule) {
        if (value == null || value.signum() <= 0 || rule == null || rule.priceTickSize() == null || rule.priceTickSize().signum() < 0) {
            throw new IllegalArgumentException("交易对缺少有效价格精度或价格");
        }
    }

    private static void validatePriceRange(BigDecimal price, ExchangeGateway.SymbolRule rule) {
        BigDecimal minPrice = positiveOrZero(rule.minPrice());
        BigDecimal maxPrice = positiveOrZero(rule.maxPrice());
        if (minPrice.signum() > 0 && price.compareTo(minPrice) < 0
            || maxPrice.signum() > 0 && price.compareTo(maxPrice) > 0) {
            throw new IllegalArgumentException("交易对 " + rule.symbol() + " 价格 " + price.toPlainString() + " 超出 PRICE_FILTER 范围");
        }
    }

    private static BigDecimal align(BigDecimal value, BigDecimal step, BigDecimal anchor, RoundingMode roundingMode) {
        return value.subtract(anchor).divide(step, 0, roundingMode).multiply(step).add(anchor).stripTrailingZeros();
    }

    private static BigDecimal positiveOrZero(BigDecimal value) {
        return value != null && value.signum() > 0 ? value : BigDecimal.ZERO;
    }

    private static BigDecimal maxPositive(BigDecimal first, BigDecimal second) {
        boolean firstValid = first != null && first.signum() > 0;
        boolean secondValid = second != null && second.signum() > 0;
        if (!firstValid) return secondValid ? second : BigDecimal.ZERO;
        return !secondValid || first.compareTo(second) >= 0 ? first : second;
    }

    private static BigDecimal minPositive(BigDecimal first, BigDecimal second) {
        boolean firstValid = first != null && first.signum() > 0;
        boolean secondValid = second != null && second.signum() > 0;
        if (!firstValid) return secondValid ? second : BigDecimal.ZERO;
        return !secondValid || first.compareTo(second) <= 0 ? first : second;
    }
}
