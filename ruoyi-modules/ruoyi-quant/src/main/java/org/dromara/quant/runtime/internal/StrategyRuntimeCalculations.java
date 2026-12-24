package org.dromara.quant.runtime.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 策略运行时使用的纯计算逻辑。
 */
public final class StrategyRuntimeCalculations {
    private StrategyRuntimeCalculations() {
    }

    public static String effectiveMarginMode(ActiveRuntime runtime) {
        String mode = runtime.strategySymbol.getMarginMode();
        if (mode == null || mode.isBlank()) {
            mode = runtime.strategy.getDefaultMarginMode();
        }
        return mode == null || mode.isBlank() ? "ISOLATED" : mode.toUpperCase(java.util.Locale.ROOT);
    }

    public static BigDecimal calculateReturnRate(String direction, BigDecimal closePrice, BigDecimal entryPrice) {
        if (closePrice == null || entryPrice == null || entryPrice.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal delta = "SHORT".equalsIgnoreCase(direction)
            ? entryPrice.subtract(closePrice) : closePrice.subtract(entryPrice);
        return delta.divide(entryPrice, 12, RoundingMode.HALF_UP);
    }

    public static BigDecimal leveragedReturnRate(ActiveRuntime runtime, String direction,
                                          BigDecimal closePrice, BigDecimal entryPrice) {
        BigDecimal raw = calculateReturnRate(direction, closePrice, entryPrice);
        int leverage = runtime == null || runtime.strategySymbol == null
            || runtime.strategySymbol.getLeverage() == null
            ? (runtime == null || runtime.strategy == null ? 1 : Math.max(1, runtime.strategy.getDefaultLeverage()))
            : Math.max(1, runtime.strategySymbol.getLeverage());
        if (runtime != null && runtime.state != null && runtime.state.getFrozenLeverage() != null) {
            leverage = runtime.state.getFrozenLeverage();
        }
        return raw.multiply(BigDecimal.valueOf(leverage));
    }

    public static BigDecimal calculateProfitAmount(String direction, BigDecimal closePrice,
                                            BigDecimal entryPrice, BigDecimal quantity) {
        if (closePrice == null || entryPrice == null || quantity == null) {
            return null;
        }
        BigDecimal delta = "SHORT".equalsIgnoreCase(direction)
            ? entryPrice.subtract(closePrice) : closePrice.subtract(entryPrice);
        return delta.multiply(quantity);
    }

    public static java.time.Instant klineOpenAt(java.time.Instant eventTime, String intervalCode) {
        if (eventTime == null || intervalCode == null || intervalCode.length() < 2) {
            return null;
        }
        try {
            int amount = Integer.parseInt(intervalCode.substring(0, intervalCode.length() - 1));
            if (amount <= 0) {
                return null;
            }
            char unit = intervalCode.charAt(intervalCode.length() - 1);
            if (unit == 'M') {
                java.time.ZonedDateTime utc = eventTime.atZone(java.time.ZoneOffset.UTC);
                long monthIndex = (long) utc.getYear() * 12 + utc.getMonthValue() - 1;
                long bucket = Math.floorDiv(monthIndex, amount) * amount;
                return java.time.YearMonth.of(Math.toIntExact(Math.floorDiv(bucket, 12)), (int) Math.floorMod(bucket, 12) + 1)
                    .atDay(1).atStartOfDay(java.time.ZoneOffset.UTC).toInstant();
            }
            long secondsPerUnit = switch (unit) {
                case 's' -> 1L;
                case 'm' -> 60L;
                case 'h' -> 3600L;
                case 'd' -> 86_400L;
                case 'w' -> 604_800L;
                default -> 0L;
            };
            if (secondsPerUnit == 0) {
                return null;
            }
            long width = Math.multiplyExact(secondsPerUnit, amount);
            long anchor = unit == 'w' ? 4 * 86_400L : 0L;
            long bucket = Math.floorDiv(eventTime.getEpochSecond() - anchor, width) * width + anchor;
            return java.time.Instant.ofEpochSecond(bucket);
        } catch (RuntimeException invalidInterval) {
            return null;
        }
    }
}
