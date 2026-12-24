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
            if (!PARAMETERS.containsKey(entry.getKey()) || entry.getValue() == null) {
                throw new IllegalArgumentException("双均线策略参数无效：" + entry.getKey());
            }
            requireRate(params, entry.getKey(), null, (BigDecimal) PARAMETERS.get(entry.getKey()));
        }
    }

    @Override
    public Map<String, Object> snapshotPositionParams(Map<String, Object> params, BigDecimal bindingStopLossRatio,
                                                       BigDecimal defaultStopLossRatio) {
        BigDecimal stop = bindingStopLossRatio != null ? bindingStopLossRatio
            : defaultStopLossRatio != null ? defaultStopLossRatio : localStopLossRate(params);
        if (stop.signum() <= 0 || stop.compareTo(BigDecimal.ONE) >= 0) {
            throw new IllegalArgumentException("双均线策略止损比例必须大于0且小于1");
        }
        Map<String, Object> snapshot = super.snapshotPositionParams(params);
        snapshot.put("localStopLossRate", stop);
        return snapshot;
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
        return stepFromMarkPeak(peakPercent, Map.of());
    }

    @Override
    public int stepFromMarkPeak(BigDecimal peakPercent, Map<String, Object> params) {
        return boundedStep(peakPercent == null ? BigDecimal.ZERO : peakPercent.movePointLeft(2), params);
    }

    @Override
    public int reachedProtectionStep(StrategyContext context, Map<String, Object> params) {
        BigDecimal mark = context.markPrice();
        if (mark == null || mark.signum() <= 0) {
            return context.highestStep();
        }
        // 与标记价保护单同口径，按当前名义价值计算 ROE，不能用合约成交价提前升阶。
        BigDecimal rate = positionPerformanceReturnRate(context.direction(), mark, context.entryPrice(), leverage(context));
        int reached = boundedStep(rate, params);
        return Math.max(context.highestStep(), reached);
    }

    private static int boundedStep(BigDecimal rate, Map<String, Object> params) {
        BigDecimal firstProfit = decimal(params, "firstProfitTakingRate", null, DEFAULT_FIRST_PROFIT_TAKING_RATE);
        BigDecimal step = decimal(params, "stepRatio", null, DEFAULT_STEP_RATIO);
        // A smaller interval must not start laddering before the first profit threshold.
        if (rate.signum() <= 0 || rate.compareTo(firstProfit) < 0) return 0;
        if (step.signum() <= 0 || step.compareTo(BigDecimal.ONE) >= 0) {
            throw new IllegalArgumentException("stepRatio 必须 > 0 且 < 1");
        }
        if (rate.compareTo(step.multiply(BigDecimal.valueOf(Integer.MAX_VALUE))) >= 0) return Integer.MAX_VALUE;
        return rate.divideToIntegralValue(step).intValueExact();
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
        private EntrySignal.Direction eligibleDirection;
        private long entryRevision;
        private BigDecimal fastSum;
        private BigDecimal slowSum;
        private BigDecimal pastSum;
        private int closedCrossSign;
        private int closeSide;
        private RejectedCross rejectedCross;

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
            BigDecimal closedFastSum = BigDecimal.ZERO;
            int age = closes.size();
            for (BigDecimal value : closes) {
                if (age <= 4) fastSum = fastSum.add(value);
                if (age <= 59) slowSum = slowSum.add(value);
                if (age <= 60) closedSum = closedSum.add(value);
                if (age <= 5) closedFastSum = closedFastSum.add(value);
                if (age >= 4) pastSum = pastSum.add(value);
                age--;
            }
            // The last closed MA relation remains the anchor throughout the next candle.
            closedCrossSign = closedFastSum.multiply(BigDecimal.valueOf(12)).compareTo(closedSum);
            closeSide = close.multiply(BigDecimal.valueOf(60)).compareTo(closedSum);
        }

        @Override
        public boolean ready() { return closes.size() >= HISTORY; }

        @Override
        public void resetTrade() {
            rejectedCross = null;
            previousSign = null;
            lastSequence = null;
            eligibleDirection = null;
            entryRevision++;
        }

        @Override
        public long entryRevision() { return entryRevision; }

        @Override
        public boolean entryStillApproved(EntrySignal.Direction direction) {
            return direction != null && direction == eligibleDirection;
        }

        @Override
        public Optional<RejectedCross> rejectedCross() { return Optional.ofNullable(rejectedCross); }

        @Override
        public Optional<EntrySignal> trade(Instant candle, BigDecimal price, Long sequence) {
            rejectedCross = null;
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
            boolean trendApproved = slow.compareTo(pastSum) == sign;
            boolean priceApproved = price.multiply(BigDecimal.valueOf(60)).compareTo(slow) == sign;
            boolean crossesClosedSide = sign != 0 && sign != closedCrossSign;
            EntrySignal.Direction eligible = continuous && crossesClosedSide && trendApproved && priceApproved
                ? (sign > 0 ? EntrySignal.Direction.LONG : EntrySignal.Direction.SHORT) : null;
            if (continuous && before != null && before != sign && crossesClosedSide && eligible == null) {
                // Exact comparisons above remain the trading decision; rounded averages are diagnostics only.
                rejectedCross = new RejectedCross(sign > 0 ? EntrySignal.Direction.LONG : EntrySignal.Direction.SHORT,
                    fastSum.add(price).divide(BigDecimal.valueOf(5), 16, RoundingMode.HALF_UP),
                    slow.divide(BigDecimal.valueOf(60), 16, RoundingMode.HALF_UP),
                    pastSum.divide(BigDecimal.valueOf(60), 16, RoundingMode.HALF_UP), price, trendApproved, priceApproved);
            }
            if (!continuous || eligibleDirection != eligible) {
                entryRevision++;
            }
            eligibleDirection = eligible;
            if (!continuous || before == null || before == sign || eligible == null) {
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
