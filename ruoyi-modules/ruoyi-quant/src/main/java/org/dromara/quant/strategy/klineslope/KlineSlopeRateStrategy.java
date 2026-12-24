package org.dromara.quant.strategy.klineslope;

import org.dromara.quant.strategy.EntrySignal;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.StrategyDescriptor;
import org.dromara.quant.strategy.spi.StepProtectionStrategy;
import org.dromara.quant.strategy.spi.StrategyMarketDataCapability;
import org.dromara.quant.strategy.StrategyMarketDataRequirement;
import org.dromara.quant.strategy.StrategyMarketDataSnapshot;
import org.dromara.quant.strategy.spi.telemetry.StrategySlopeEvaluation;
import org.dromara.quant.strategy.spi.telemetry.StrategySlopeTelemetryCapability;

import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.market.OneMinuteMovingAverage;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 实时 K 线斜率 + 回报率阶梯止盈策略。
 *
 * <p>职责严格限制为“计算信号/保护意图”，不直接访问 Binance、数据库、Mapper、邮件或线程池。</p>
 * <p>开仓：按 SLOPE_LOOKBACK_BARS 选择历史 K 线 Open，与当前实时价格计算角度，绝对角度达到 entryAngleDegrees 时顺势开仓。</p>
 * <p>本地止损：杠杆后回报率 &lt;= -localStopLossRate 时市价全平；同一保护同时可挂 Binance STOP_MARKET。</p>
 * <p>首次止盈：杠杆后回报率达到 firstProfitTakingRate 时，平初始总仓位的 firstClosePositionRate。</p>
 * <p>阶梯止盈：持仓后最高回报率达到第 n 个 stepRatio 阶梯时立即启用，回撤到第 n-1 阶梯平掉全部剩余仓位；不依赖首次止盈成交。</p>
 * <p>默认止损和交易对绑定止损不属于 params，由 Runtime 冻结并交给 ProtectionOrderService，各层同时生效。</p>
 * <p>默认参数：首次平仓 50%、首次止盈回报率 10%、本地兜底止损 5%、阶梯间隔 10%；均可通过 params 覆盖。</p>
 * <p>本地持续判断相同条件；触发后由 Runtime 在确认窗口后精确撤单、对账并补平，避免双重减仓。</p>
 * <p>“同账户 + 同交易对 + 同一根 K 线只开一次”由 StrategyEntryGuardService 在 Runtime 层保证。</p>
 */
@Slf4j
@Component
public final class KlineSlopeRateStrategy extends StepProtectionStrategy implements StrategyMarketDataCapability, StrategySlopeTelemetryCapability, org.dromara.quant.strategy.spi.ExclusiveSymbolStrategy {
    private static final long SLOPE_LOG_INTERVAL_MILLIS = 5_000L;
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> NEXT_SLOPE_LOG_AT = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> NEXT_MA_DIRECTION_LOG_AT = new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * 斜率参考 K 线根数：1 表示往前第 1 根，2 表示往前第 2 根，3 表示往前第 3 根，最大是3。
     */
    public static final int SLOPE_LOOKBACK_BARS = 1;

    @Override
    public Map<String, Object> snapshotPositionParams(Map<String, Object> params) {
        Map<String, Object> snapshot = super.snapshotPositionParams(params);
        snapshot.put(PROTECTION_POLICY_VERSION_KEY, 4);
        return snapshot;
    }

    @Override
    public int referenceKlineLookbackBars(Map<String, Object> params) {
        return SLOPE_LOOKBACK_BARS;
    }

    @Override
    public StrategySlopeEvaluation evaluateSlope(StrategyContext context, Map<String, Object> params) {
        return calculateSlope(context, params);
    }
    /**
     * 策略插件唯一编码。
     */
    public static final String CODE = "kline_slope_rate";
    private static final StrategyMarketDataRequirement MARKET_DATA_REQUIREMENT =
        new StrategyMarketDataRequirement("1m", List.of(5, 7), 7, true);
    /**
     * 策略插件版本。
     */
    private static final String VERSION = "1.0";
    /**
     * 默认斜率开仓角度阈值，单位为度。
     */
    private static final double DEFAULT_ENTRY_ANGLE_DEGREES = 60.0d;

    /**
     * 计算策略实际使用的斜率数据；无足够行情数据时返回 null。
     * FIXED: 阈值判断使用 &gt;=，与“达到即开仓”语义一致。
     */
    public static SlopeEvaluation calculateSlope(StrategyContext context, Map<String, Object> params) {
        if (context == null || context.currentPrice() == null || context.previousKlineOpenPrice() == null || context.currentPrice().signum() <= 0 || context.previousKlineOpenPrice().signum() <= 0) {
            return null;
        }
        BigDecimal threshold = decimal(params, "entryAngleDegrees", null, BigDecimal.valueOf(DEFAULT_ENTRY_ANGLE_DEGREES));
        BigDecimal exactSlopePercent = context.currentPrice().subtract(context.previousKlineOpenPrice())
            .multiply(BigDecimal.valueOf(100)).divide(context.previousKlineOpenPrice(), java.math.MathContext.DECIMAL128);
        BigDecimal slopePercent = exactSlopePercent.setScale(2, RoundingMode.HALF_EVEN);
        double rawDegrees = Math.toDegrees(Math.atan(exactSlopePercent.doubleValue()));
        BigDecimal displayDegrees = BigDecimal.valueOf(rawDegrees).setScale(2, RoundingMode.HALF_UP);
        return new SlopeEvaluation(context.currentPrice(), context.previousKlineOpenPrice(), slopePercent, displayDegrees, rawDegrees, threshold,
            Math.abs(rawDegrees) >= threshold.doubleValue());
    }

    /**
     * 返回当前策略插件的编码、版本和展示名称。
     * FIXED: 统一对外示例为 localStopLossRate；runtime 仍兼容旧名 stopLossRatio。
     */
    @Override
    public StrategyDescriptor descriptor() {
        Map<String, Object> example = new java.util.LinkedHashMap<>();
        example.put("entryAngleDegrees", 60.0d);
        example.put("firstProfitTakingRate", 0.10d);
        example.put("firstClosePositionRate", 0.50d);
        example.put("stepRatio", 0.10d);
        example.put("localStopLossRate", 0.05d);
        example.put("entryMaDirectionFilterEnabled", true);
        return new StrategyDescriptor(CODE, VERSION, "实时K线斜率阶梯止盈", example);
    }

    /**
     * 校验策略参数是否合法；不合法时抛出参数异常。
     */
    @Override
    public void validateConfig(Map<String, Object> params) {
        double angle = decimal(params, "entryAngleDegrees", null, BigDecimal.valueOf(DEFAULT_ENTRY_ANGLE_DEGREES)).doubleValue();
        if (!Double.isFinite(angle) || angle <= 0 || angle >= 90) {
            throw new IllegalArgumentException("entryAngleDegrees 必须 > 0 且 < 90");
        }
        requireRate(params, "firstClosePositionRate", "FirstClosePositionRate", DEFAULT_FIRST_CLOSE_POSITION_RATE);
        requireRate(params, "firstProfitTakingRate", "FirstProfitTakingRate", DEFAULT_FIRST_PROFIT_TAKING_RATE);
        // 旧版本曾使用 stopLossRatio 表示程序止损；新版本明确命名 localStopLossRate，避免和策略表硬止损混淆。
        localStopLossRate(params);
        requireRate(params, "stepRatio", "StepRatio", DEFAULT_STEP_RATIO);
        Object maFilter = params == null ? null : params.get("entryMaDirectionFilterEnabled");
        if (maFilter != null && !(maFilter instanceof Boolean)
            && !"true".equalsIgnoreCase(String.valueOf(maFilter))
            && !"false".equalsIgnoreCase(String.valueOf(maFilter))) {
            throw new IllegalArgumentException("entryMaDirectionFilterEnabled 必须为 true 或 false");
        }
    }

    @Override
    public StrategyMarketDataRequirement marketDataRequirement(Map<String, Object> params) {
        return MARKET_DATA_REQUIREMENT;
    }

    @Override
    public boolean requiresEntryMarketData(Map<String, Object> params) {
        return entryMaDirectionFilterEnabled(params);
    }

    @Override
    public String entryMarketDataRejectionReason(Map<String, Object> params, StrategyMarketDataSnapshot marketData,
                                                 EntrySignal.Direction candidateDirection) {
        if (!requiresEntryMarketData(params) || candidateDirection == null) {
            return null;
        }
        StrategyMarketDataSnapshot snapshot = marketData == null ? StrategyMarketDataSnapshot.EMPTY : marketData;
        if (!snapshot.ready(MARKET_DATA_REQUIREMENT)) {
            return "SNAPSHOT_NOT_READY";
        }
        int comparison = snapshot.ma5().compareTo(snapshot.ma7());
        if (comparison == 0) {
            return "MA5_MA7_EQUAL";
        }
        boolean directionApproved = OneMinuteMovingAverage.directionApproved(
            candidateDirection == EntrySignal.Direction.LONG, snapshot.ma5(), snapshot.ma7());
        return directionApproved ? null : "MA5_MA7_DIRECTION_MISMATCH";
    }

    @Override
    public Optional<EntrySignal> evaluateEntry(StrategyContext context, Map<String, Object> params,
                                               StrategyMarketDataSnapshot marketData) {
        StrategyMarketDataSnapshot snapshot = marketData == null ? StrategyMarketDataSnapshot.EMPTY : marketData;
        if (requiresEntryMarketData(params) && !snapshot.ready(MARKET_DATA_REQUIREMENT)) {
            return Optional.empty();
        }
        return evaluateEntry(context, params, snapshot.ma5(), snapshot.ma7());
    }

    /**
     * 根据当前市场上下文计算是否产生开仓信号。
     */
    @Override
    public Optional<EntrySignal> evaluateEntry(StrategyContext context) {
        return evaluateEntry(context, Map.of());
    }

    /**
     * 根据当前市场上下文计算是否产生开仓信号。
     */
    @Override
    public Optional<EntrySignal> evaluateEntry(StrategyContext context, Map<String, Object> params) {
        return evaluateEntry(context, params, null, null);
    }

    /**
     * 根据斜率和最近已收盘的 1 分钟 K 线 5MA/7MA 计算开仓信号。
     * 均线不包含当前未收盘 K 线；缺少完整窗口或均线方向不一致时不允许开仓。
     */
    public Optional<EntrySignal> evaluateEntry(StrategyContext context, Map<String, Object> params, BigDecimal ma5, BigDecimal ma7) {
        return evaluateEntry(context, params, ma5, ma7, calculateSlope(context, params));
    }

    /**
     * 使用已计算的斜率结果继续完成均线方向过滤，避免 Runtime 为调整门禁顺序重复计算斜率。
     */
    public Optional<EntrySignal> evaluateEntry(StrategyContext context, Map<String, Object> params, BigDecimal ma5, BigDecimal ma7,
                                               SlopeEvaluation evaluation) {
        if (evaluation == null) {
            return Optional.empty();
        }
//        if("ERAUSDT".equalsIgnoreCase(context.symbol())){
//            log.info("计算交易对：" + context.symbol());
//        }
//        log.info("计算交易对：" + context.symbol());
        double degrees = evaluation.rawDegrees();
        if (Math.abs(degrees) > 58 && shouldLogSlope(context.symbol(), System.currentTimeMillis())) {
            if (!entryMaDirectionFilterEnabled(params)) {
                log.warn("  ***  策略实时斜率 时间：{} 交易对：{} 上根K线开盘价：{} 当前价：{} 坡度百分：{} 度数：{}° MA5/MA7：均线方向过滤未启用",
                    context.eventTime().atZone(ZoneId.of("Asia/Shanghai")).toLocalDateTime(), context.symbol(),
                    evaluation.referenceOpenPrice(), evaluation.currentPrice(), evaluation.slopePercent(),
                    BigDecimal.valueOf(degrees).setScale(2, RoundingMode.HALF_UP));
            } else if (!evaluation.entryApproved()) {
                log.warn("  ***  策略实时斜率 时间：{} 交易对：{} 上根K线开盘价：{} 当前价：{} 坡度百分：{} 度数：{}° MA5/MA7：未评估（斜率未达到开仓阈值）",
                    context.eventTime().atZone(ZoneId.of("Asia/Shanghai")).toLocalDateTime(), context.symbol(),
                    evaluation.referenceOpenPrice(), evaluation.currentPrice(), evaluation.slopePercent(),
                    BigDecimal.valueOf(degrees).setScale(2, RoundingMode.HALF_UP));
            } else {
                log.warn("  ***  策略实时斜率 时间：{} 交易对：{} 上根K线开盘价：{} 当前价：{} 坡度百分：{} 度数：{}° 1分钟MA5：{} MA7：{}",
                    context.eventTime().atZone(ZoneId.of("Asia/Shanghai")).toLocalDateTime(), context.symbol(),
                    evaluation.referenceOpenPrice(), evaluation.currentPrice(), evaluation.slopePercent(),
                    BigDecimal.valueOf(degrees).setScale(2, RoundingMode.HALF_UP), ma5, ma7);
            }
        }
        if (!evaluation.entryApproved()) {
            return Optional.empty();
        }
        EntrySignal.Direction direction = degrees > 0 ? EntrySignal.Direction.LONG : EntrySignal.Direction.SHORT;
        Optional<EntrySignal> signal = Optional.of(new EntrySignal(direction,
            "K线斜率角度=" + evaluation.degrees() + "°, 阈值=" + evaluation.entryThreshold() + "°"));
        if (signal.isEmpty() || !entryMaDirectionFilterEnabled(params)) {
            return signal;
        }
        if (ma5 == null || ma7 == null) {
            return Optional.empty();
        }
        EntrySignal entry = signal.get();
        int comparison = ma5.compareTo(ma7);
        boolean directionApproved = OneMinuteMovingAverage.directionApproved(entry.direction() == EntrySignal.Direction.LONG, ma5, ma7);
        if (!directionApproved) {
            if (shouldLogMaDirection(context.symbol(), System.currentTimeMillis())) {
                String directionText = entry.direction() == EntrySignal.Direction.LONG ? "LONG" : "SHORT";
                log.warn("策略开仓条件未通过 时间：{} 交易对：{} 方向：{} 斜率角度：{}° 阈值：{}° MA5：{} MA7：{} 原因：MA5_MA7_DIRECTION_MISMATCH",
                    context.eventTime().atZone(ZoneId.of("Asia/Shanghai")).toLocalDateTime(), context.symbol(), directionText,
                    evaluation.degrees(), evaluation.entryThreshold(), ma5, ma7);
            }
            return Optional.empty();
        }
        String maReason = comparison > 0 ? "1分钟5MA高于7MA" : "1分钟5MA低于7MA";
        return Optional.of(new EntrySignal(entry.direction(), entry.reason() + "，" + maReason + "，均线方向过滤通过"));
    }

    private static boolean entryMaDirectionFilterEnabled(Map<String, Object> params) {
        Object value = params == null ? null : params.get("entryMaDirectionFilterEnabled");
        return value == null || Boolean.parseBoolean(String.valueOf(value));
    }

    static boolean shouldLogSlope(String symbol, long nowMillis) {
        java.util.concurrent.atomic.AtomicBoolean allowed = new java.util.concurrent.atomic.AtomicBoolean();
        NEXT_SLOPE_LOG_AT.compute(symbol, (ignored, nextAt) -> {
            if (nextAt == null || nowMillis >= nextAt) {
                allowed.set(true);
                return nowMillis + SLOPE_LOG_INTERVAL_MILLIS;
            }
            return nextAt;
        });
        return allowed.get();
    }

    private static boolean shouldLogMaDirection(String symbol, long nowMillis) {
        java.util.concurrent.atomic.AtomicBoolean allowed = new java.util.concurrent.atomic.AtomicBoolean();
        NEXT_MA_DIRECTION_LOG_AT.compute(symbol, (ignored, nextAt) -> {
            if (nextAt == null || nowMillis >= nextAt) {
                allowed.set(true);
                return nowMillis + SLOPE_LOG_INTERVAL_MILLIS;
            }
            return nextAt;
        });
        return allowed.get();
    }

    /**
     * 斜率计算结果，供运行时交易决策和终端 SSE 共用。
     */
    public record SlopeEvaluation(BigDecimal currentPrice, BigDecimal referenceOpenPrice, BigDecimal slopePercent, BigDecimal degrees, double rawDegrees, BigDecimal entryThreshold,
                                  boolean entryApproved) implements StrategySlopeEvaluation {
    }
}
