package org.dromara.quant.strategy.macross;

import org.dromara.quant.strategy.EntrySignal;
import org.dromara.quant.strategy.ExitSignal;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.StrategyDescriptor;
import org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy;
import org.dromara.quant.strategy.spi.RealtimeCrossoverPolicy;
import org.dromara.quant.strategy.spi.StepProtectionStrategy;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Optional;

/** 盘中 SMA5/SMA60 交叉入场，主周期收盘确认趋势退出。 */
@Component
public final class MaCrossStepStrategy extends StepProtectionStrategy implements RealtimeCrossoverPolicy, ExclusiveSymbolStrategy {
    public static final String CODE = "ma_cross_step";
    private static final int HISTORY = 63;
    private static final Map<String, Object> PARAMETERS = Map.of(
        "localStopLossRate", DEFAULT_LOCAL_STOP_LOSS_RATE,
        "firstProfitTakingRate", DEFAULT_FIRST_PROFIT_TAKING_RATE,
        "firstClosePositionRate", DEFAULT_FIRST_CLOSE_POSITION_RATE,
        "stepRatio", DEFAULT_STEP_RATIO);

    @Override
    public StrategyDescriptor descriptor() {
        return new StrategyDescriptor(CODE, "1.0", "MA5/MA60 双均线趋势过滤阶梯止盈", PARAMETERS);
    }

    @Override
    public void validateConfig(Map<String, Object> params) {
        for (var entry : params.entrySet()) {
            Object expected = PARAMETERS.get(entry.getKey());
            if (expected == null || entry.getValue() == null
                || ((BigDecimal) expected).compareTo(new BigDecimal(entry.getValue().toString())) != 0) {
                throw new IllegalArgumentException("双均线策略固定参数不匹配：" + entry.getKey());
            }
        }
    }

    @Override
    public boolean usesMarkPricePeak() {
        return true;
    }

    @Override
    public BigDecimal positionPerformanceReturnRate(String direction, BigDecimal mark, BigDecimal entryPrice, int leverage) {
        BigDecimal move = "SHORT".equals(direction) ? entryPrice.subtract(mark) : mark.subtract(entryPrice);
        return move.multiply(BigDecimal.valueOf(leverage)).divide(mark, 16, RoundingMode.DOWN);
    }

    @Override
    public int stepFromMarkPeak(BigDecimal peakPercent) {
        return peakPercent.movePointLeft(2).divideToIntegralValue(DEFAULT_STEP_RATIO).intValue();
    }

    @Override
    public int reachedProtectionStep(StrategyContext context, Map<String, Object> params) {
        BigDecimal mark = context.markPrice();
        if (mark == null || mark.signum() <= 0) {
            return context.highestStep();
        }
        // 与标记价保护单同口径，按当前名义价值计算 ROE，不能用合约成交价提前升阶。
        BigDecimal rate = positionPerformanceReturnRate(context.direction(), mark, context.entryPrice(), leverage(context));
        int reached = rate.divideToIntegralValue(DEFAULT_STEP_RATIO).intValue();
        return Math.max(context.highestStep(), reached);
    }

    @Override
    public void validateInterval(String interval) {
        if (!"15m".equals(interval) && !"1h".equals(interval)) {
            throw new IllegalArgumentException("双均线策略仅支持 15m 或 1h");
        }
    }

    @Override
    public int requiredCloses() {
        return HISTORY;
    }

    @Override
    public Window newWindow(String interval) {
        validateInterval(interval);
        return new Averages("15m".equals(interval) ? 900 : 3600);
    }

    @Override
    public Optional<EntrySignal> evaluateEntry(StrategyContext context) {
        // 单点上下文无法证明交叉，只有连续成交能触发入场。
        return Optional.empty();
    }

    private static final class Averages implements Window {
        private final long seconds;
        private final Deque<BigDecimal> closes = new ArrayDeque<>(HISTORY);
        private Instant lastOpen;
        private Long lastSequence;
        private Integer previousSign;
        private BigDecimal fastSum;
        private BigDecimal slowSum;
        private BigDecimal pastSum;
        private int closeSide;

        private Averages(long seconds) {
            this.seconds = seconds;
        }

        @Override
        public void close(Instant openTime, BigDecimal close) {
            if (lastOpen != null && !openTime.isAfter(lastOpen)) {
                return;
            }
            if (lastOpen != null && !lastOpen.plusSeconds(seconds).equals(openTime)) {
                closes.clear();
                resetTrade();
            }
            lastOpen = openTime;
            closes.addLast(close);
            if (closes.size() > HISTORY) {
                closes.removeFirst();
            }
            if (closes.size() < 60) {
                return;
            }
            fastSum = BigDecimal.ZERO;
            slowSum = BigDecimal.ZERO;
            pastSum = BigDecimal.ZERO;
            BigDecimal closedSum = BigDecimal.ZERO;
            int age = closes.size();
            for (BigDecimal value : closes) {
                if (age <= 4) fastSum = fastSum.add(value);
                if (age <= 59) slowSum = slowSum.add(value);
                if (age <= 60) closedSum = closedSum.add(value);
                if (age >= 4) pastSum = pastSum.add(value);
                age--;
            }
            closeSide = close.multiply(BigDecimal.valueOf(60)).compareTo(closedSum);
        }

        @Override
        public void resetTrade() {
            previousSign = null;
            lastSequence = null;
        }

        @Override
        public Optional<EntrySignal> trade(Instant candle, BigDecimal price, Long sequence) {
            if (closes.size() < HISTORY || !lastOpen.plusSeconds(seconds).equals(candle) || sequence == null) {
                resetTrade();
                return Optional.empty();
            }
            if (lastSequence != null && sequence <= lastSequence) {
                return Optional.empty();
            }
            // 交叉、方向和价格位置都用 60 倍均线比较，避免除法舍入改变相等边界。
            BigDecimal slow = slowSum.add(price);
            int sign = fastSum.add(price).multiply(BigDecimal.valueOf(12)).compareTo(slow);
            Integer before = previousSign;
            boolean continuous = lastSequence != null && sequence == lastSequence + 1;
            previousSign = sign;
            lastSequence = sequence;
            if (!continuous || before == null || sign == 0 || before == sign
                || slow.compareTo(pastSum) != sign || price.multiply(BigDecimal.valueOf(60)).compareTo(slow) != sign) {
                return Optional.empty();
            }
            return Optional.of(sign > 0
                ? new EntrySignal(EntrySignal.Direction.LONG, "实时金叉，MA60 上行且成交价高于 MA60")
                : new EntrySignal(EntrySignal.Direction.SHORT, "实时死叉，MA60 下行且成交价低于 MA60"));
        }

        @Override
        public Optional<ExitSignal> closeExit(String direction) {
            if (closes.size() >= 60 && (closeSide < 0 && "LONG".equals(direction) || closeSide > 0 && "SHORT".equals(direction))) {
                return Optional.of(new ExitSignal("MA60_EXIT", BigDecimal.ONE, "收盘价越过 MA60，趋势失效"));
            }
            return Optional.empty();
        }
    }
}
