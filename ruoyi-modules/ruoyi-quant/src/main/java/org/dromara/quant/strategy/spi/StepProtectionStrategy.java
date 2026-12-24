package org.dromara.quant.strategy.spi;

import org.dromara.quant.strategy.ExitSignal;
import org.dromara.quant.strategy.ProtectionSignal;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.StrategyPlugin;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 单向持仓策略共用的冻结参数、首次减仓与阶梯保护规则。 */
public abstract class StepProtectionStrategy implements StrategyPlugin, StrategyPositionLifecyclePolicy,
    StrategyProtectionPolicy, StrategyPositionPerformancePolicy {
    @Override
    public boolean requiresFrozenProtectionFacts() { return true; }

    @Override
    public BigDecimal initialTakeProfitTargetQuantity(BigDecimal initialPositionQty, Map<String, Object> params) {
        return initialPositionQty.multiply(firstClosePositionRate(params));
    }

    @Override
    public Map<String, Object> snapshotPositionParams(Map<String, Object> params) {
        Map<String, Object> snapshot = new java.util.LinkedHashMap<>(params);
        snapshot.remove(PROTECTION_POLICY_VERSION_KEY);
        snapshot.put(PROTECTION_POLICY_VERSION_KEY, 3);
        return snapshot;
    }

    @Override
    public Map<String, Object> legacyPositionParams(Map<String, Object> params) {
        Map<String, Object> legacy = new java.util.LinkedHashMap<>(params);
        legacy.remove(PROTECTION_POLICY_VERSION_KEY);
        return legacy;
    }

    @Override
    public Integer protectionPolicyVersion(Map<String, Object> params) {
        if (params == null || !params.containsKey(PROTECTION_POLICY_VERSION_KEY)) {
            return null;
        }
        String version = String.valueOf(params.get(PROTECTION_POLICY_VERSION_KEY));
        if ("2".equals(version)) return 2;
        if ("3".equals(version)) return 3;
        if ("4".equals(version)) return 4;
        throw new IllegalStateException("不支持的持仓保护规则版本，保留已有保护并等待核实");
    }

    @Override
    public BigDecimal frozenStopLossRatio(Map<String, Object> params) {
        return localStopLossRate(params);
    }

    @Override
    public boolean requiresEntryProtectionCleanup() { return true; }

    @Override
    public boolean evaluateExitAfterOpen() { return true; }

    @Override
    public boolean supportsStepProtection(Map<String, Object> params) { return true; }

    @Override
    public int reachedProtectionStep(StrategyContext context, Map<String, Object> params) {
        return reachedStep(context, params);
    }

    @Override
    public BigDecimal positionPerformanceReturnRate(String direction, BigDecimal favorablePrice,
                                                     BigDecimal entryPrice, int leverage) {
        if (favorablePrice == null || entryPrice == null || entryPrice.signum() <= 0) {
            return null;
        }
        return leveragedReturn(direction, favorablePrice, entryPrice, leverage);
    }

    @Override
    public boolean usesUnifiedProtection(Map<String, Object> params) { return unifiedProtection(params); }

    @Override
    public boolean usesMarkPriceProtection(Map<String, Object> params) { return markPriceProtection(params); }

    @Override
    public BigDecimal protectionPrice(BigDecimal entryPrice, String direction, BigDecimal returnRate, int leverage,
                                      Map<String, Object> params) {
        return markPriceProtection(params)
            ? priceForMarkReturn(entryPrice, direction, returnRate, leverage)
            : priceForReturn(entryPrice, direction, returnRate, leverage);
    }

    @Override
    public boolean supportsSymbolStopLossProtection(Map<String, Object> params) { return !unifiedProtection(params); }

    @Override
    public String protectionExitType(String protectionType) {
        return switch (protectionType) {
            case PROTECTION_LOCAL_STOP -> EXIT_LOCAL_STOP;
            case PROTECTION_FIRST_TP -> EXIT_FIRST_TP;
            case PROTECTION_STEP_TP -> EXIT_STEP_TP;
            default -> protectionType + "_LOSS";
        };
    }

    @Override
    public boolean isFirstTakeProfitProtection(ProtectionSignal signal) {
        return signal != null && PROTECTION_FIRST_TP.equals(signal.type());
    }

    /** 仅由服务端在新持仓周期参数快照中写入；无标识的历史持仓保持原规则。 */
    public static final String PROTECTION_POLICY_VERSION_KEY = "_quantProtectionPolicyVersion";

    /** 判断冻结快照是否启用统一保护规则；运行时不会直接信任客户端提供的版本标识。 */
    public static boolean unifiedProtection(Map<String, Object> params) {
        return params != null && ("2".equals(String.valueOf(params.get(PROTECTION_POLICY_VERSION_KEY)))
            || "3".equals(String.valueOf(params.get(PROTECTION_POLICY_VERSION_KEY))) || markPeakVersion(params));
    }

    /** V3 将交易所保护单触发价统一换算为 MARK_PRICE ROI 口径；V2 历史周期继续使用 CONTRACT_PRICE。 */
    public static boolean markPriceProtection(Map<String, Object> params) {
        return params != null && ("3".equals(String.valueOf(params.get(PROTECTION_POLICY_VERSION_KEY))) || markPeakVersion(params));
    }

    private static boolean markPeakVersion(Map<String, Object> params) {
        return params != null && "4".equals(String.valueOf(params.get(PROTECTION_POLICY_VERSION_KEY)));
    }

    @Override
    public boolean usesMarkPricePeak(Map<String, Object> params) {
        return usesMarkPricePeak() || markPeakVersion(params);
    }

    @Override
    public BigDecimal positionPerformanceReturnRate(String direction, BigDecimal price, BigDecimal entryPrice,
                                                     int leverage, Map<String, Object> params) {
        if (!markPeakVersion(params)) return positionPerformanceReturnRate(direction, price, entryPrice, leverage);
        return markLeveragedReturn(direction, price, entryPrice, leverage);
    }

    @Override
    public int stepFromMarkPeak(BigDecimal peakPercent, Map<String, Object> params) {
        return markPeakVersion(params)
            ? rateStep(peakPercent == null ? null : peakPercent.movePointLeft(2), rate(params, "stepRatio", "StepRatio", DEFAULT_STEP_RATIO))
            : stepFromMarkPeak(peakPercent);
    }


    /** 新周期硬止损比例与策略参数共用校验、默认值及历史别名。 */
    public static BigDecimal localStopLossRate(Map<String, Object> params) {
        return rate(params, "localStopLossRate", "LocalStopLossRate", DEFAULT_LOCAL_STOP_LOSS_RATE, "stopLossRatio", "StopLossRatio");
    }

    /** 本地兜底止损退出类型。 */
    public static final String EXIT_LOCAL_STOP = "LOCAL_STOP_LOSS";
    /**
     * 首次分批止盈退出类型。
     */
    public static final String EXIT_FIRST_TP = "FIRST_TAKE_PROFIT";
    /**
     * 阶梯追踪止盈退出类型。
     */
    public static final String EXIT_STEP_TP = "STEP_TRAILING_TAKE_PROFIT";
    /**
     * 交易所侧本地止损镜像保护类型。
     */
    public static final String PROTECTION_LOCAL_STOP = "LOCAL_STOP";
    /**
     * 交易所侧首次止盈保护类型。
     */
    public static final String PROTECTION_FIRST_TP = "FIRST_TP";
    /**
     * 交易所侧阶梯追踪止盈保护类型。
     */
    public static final String PROTECTION_STEP_TP = "STEP_TP";
    /**
     * 默认首次止盈平仓比例：平初始仓位的 50%。
     */
    protected static final BigDecimal DEFAULT_FIRST_CLOSE_POSITION_RATE = new BigDecimal("0.50");
    /**
     * 默认首次止盈杠杆回报率：10%。
     */
    protected static final BigDecimal DEFAULT_FIRST_PROFIT_TAKING_RATE = new BigDecimal("0.10");
    /**
     * 默认本地兜底止损杠杆回报率：亏损 5%。
     */
    protected static final BigDecimal DEFAULT_LOCAL_STOP_LOSS_RATE = new BigDecimal("0.05");
    /**
     * 默认阶梯间隔：每 10% 杠杆回报率一个阶梯。
     */
    protected static final BigDecimal DEFAULT_STEP_RATIO = new BigDecimal("0.10");

    /**
     * 判断当前持仓是否具备策略/保护计算所需的有效字段。
     */
    private static boolean validPosition(StrategyContext c) {
        return c != null && c.entryPrice() != null && c.entryPrice().signum() > 0 && c.currentPrice() != null && c.currentPrice().signum() > 0 && c.quantity() != null && c.quantity().signum() > 0 && c.direction() != null;
    }

    /**
     * 读取有效杠杆倍数；缺失时按 1 倍处理。
     */
    protected static int leverage(StrategyContext c) {
        return c.leverage() == null || c.leverage() <= 0 ? 1 : c.leverage();
    }

    /**
     * 根据开仓后最有利价格计算最大杠杆回报率。
     */
    private static BigDecimal maxFavorableReturn(StrategyContext c, Map<String, Object> params) {
        BigDecimal favorable = "SHORT".equalsIgnoreCase(c.direction()) ? c.lowestPriceSinceEntry() : c.highestPriceSinceEntry();
        if (favorable == null) {
            favorable = markPriceProtection(params) ? c.entryPrice() : c.currentPrice();
        }
        return leveragedReturn(c.direction(), favorable, c.entryPrice(), leverage(c));
    }

    /**
     * 按 LONG/SHORT 方向计算价格收益率，并乘以杠杆得到策略使用的回报率。
     */
    public static BigDecimal markLeveragedReturn(String direction, BigDecimal price, BigDecimal entryPrice, int leverage) {
        if (price == null || price.signum() <= 0 || entryPrice == null || entryPrice.signum() <= 0) return null;
        BigDecimal delta = "SHORT".equalsIgnoreCase(direction) ? entryPrice.subtract(price) : price.subtract(entryPrice);
        return delta.multiply(BigDecimal.valueOf(Math.max(1, leverage))).divide(price, 16, RoundingMode.DOWN);
    }

    public static BigDecimal leveragedReturn(String direction, BigDecimal currentPrice, BigDecimal entryPrice, int leverage) {
        BigDecimal delta = "SHORT".equalsIgnoreCase(direction) ? entryPrice.subtract(currentPrice) : currentPrice.subtract(entryPrice);
        return delta.divide(entryPrice, 12, RoundingMode.HALF_UP).multiply(BigDecimal.valueOf(Math.max(1, leverage)));
    }

    /**
     * 将目标 CONTRACT_PRICE 杠杆回报率换算为价格触发点。
     */
    public static BigDecimal priceForReturn(BigDecimal entryPrice, String direction, BigDecimal returnRate, int leverage) {
        return StrategyProtectionPolicy.contractPriceForReturn(entryPrice, direction, returnRate, leverage);
    }

    /**
     * 按 StrategyPositionReturnRate 的 MARK_PRICE ROI 口径反算条件单触发价。
     * ROI = L * (P-E) / P（空头方向相反），returnRate 使用小数比例。
     */
    public static BigDecimal priceForMarkReturn(BigDecimal entryPrice, String direction, BigDecimal returnRate, int leverage) {
        return StrategyProtectionPolicy.markPriceForReturn(entryPrice, direction, returnRate, leverage);
    }

    /**
     * 本地退出与交易所保护共享单调台阶，历史高水位不因回撤降低。
     */
    public static int reachedStep(StrategyContext context, Map<String, Object> params) {
        if (!validPosition(context)) {
            return Math.max(0, context == null ? 0 : context.highestStep());
        }
        BigDecimal step = rate(params, "stepRatio", "StepRatio", DEFAULT_STEP_RATIO);
        if (markPeakVersion(params)) {
            BigDecimal mark = context.markPrice();
            BigDecimal favorable = markLeveragedReturn(context.direction(), mark, context.entryPrice(), leverage(context));
            return Math.max(Math.max(0, context.highestStep()), rateStep(favorable, step));
        }
        BigDecimal favorable = maxFavorableReturn(context, params);
        if (!markPriceProtection(params)) {
            favorable = favorable.max(leveragedReturn(context.direction(), context.currentPrice(), context.entryPrice(), leverage(context)));
        }
        return Math.max(Math.max(0, context.highestStep()), rateStep(favorable, step));
    }

    /**
     * 根据回报率和阶梯间隔计算当前阶梯序号。
     */

    private static int rateStep(BigDecimal value, BigDecimal step) {
        if (value == null || step == null || step.signum() <= 0 || value.signum() <= 0) {
            return 0;
        }
        if (value.compareTo(step.multiply(BigDecimal.valueOf(Integer.MAX_VALUE))) >= 0) {
            return Integer.MAX_VALUE;
        }
        return value.divide(step, 0, RoundingMode.FLOOR).intValueExact();
    }

    /**
     * 把小数比例格式化为百分比文本。
     */
    private static String percent(BigDecimal value) {
        return value.multiply(BigDecimal.valueOf(100)).stripTrailingZeros().toPlainString() + "%";
    }

    /**
     * 读取并校验比例型策略参数。
     */
    protected static void requireRate(Map<String, Object> params, String key, String legacy, BigDecimal fallback, String... aliases) {
        rate(params, key, legacy, fallback, aliases);
    }

    /**
     * 读取比例型策略参数并校验必须处于 0~1 之间。
     */
    private static BigDecimal rate(Map<String, Object> params, String key, String legacy, BigDecimal fallback, String... aliases) {
        BigDecimal value = decimal(params, key, legacy, fallback, aliases);
        if (value.signum() <= 0 || value.compareTo(BigDecimal.ONE) >= 0) {
            throw new IllegalArgumentException(key + " 必须 > 0 且 < 1");
        }
        return value;
    }

    /**
     * 按主参数名、兼容别名和默认值读取 BigDecimal 参数。
     */
    protected static BigDecimal decimal(Map<String, Object> params, String key, String legacy, BigDecimal fallback, String... aliases) {
        Object raw = params == null ? null : params.get(key);
        if (raw == null && params != null && legacy != null) {
            raw = params.get(legacy);
        }
        if (raw == null && params != null && aliases != null) {
            for (String alias : aliases) {
                if (params.get(alias) != null) {
                    raw = params.get(alias);
                    break;
                }
            }
        }
        if (raw == null) {
            return fallback;
        }
        try {
            return new BigDecimal(String.valueOf(raw));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("策略参数无效: " + key, ex);
        }
    }

    /**
     * 读取并校验首次分批止盈的平仓比例参数。
     */
    public static BigDecimal firstClosePositionRate(Map<String, Object> params) {
        return rate(params, "firstClosePositionRate", "FirstClosePositionRate", DEFAULT_FIRST_CLOSE_POSITION_RATE);
    }

    /**
     * 根据当前持仓和实时价格计算退出信号。
     */
    @Override
    public List<ExitSignal> evaluateExit(StrategyContext context) {
        return evaluateExit(context, Map.of());
    }

    /**
     * 根据当前持仓和实时价格计算退出信号。
     * FIXED: 首次止盈按初始总仓位比例，不再按当前仓位。
     */
    @Override
    public List<ExitSignal> evaluateExit(StrategyContext context, Map<String, Object> params) {
        if (!validPosition(context)) {
            return List.of();
        }
        BigDecimal localStop = localStopLossRate(params);
        BigDecimal firstProfit = rate(params, "firstProfitTakingRate", "FirstProfitTakingRate", DEFAULT_FIRST_PROFIT_TAKING_RATE);
        BigDecimal firstClose = rate(params, "firstClosePositionRate", "FirstClosePositionRate", DEFAULT_FIRST_CLOSE_POSITION_RATE);
        BigDecimal step = rate(params, "stepRatio", "StepRatio", DEFAULT_STEP_RATIO);
        if (usesMarkPricePeak(params) && (context.markPrice() == null || context.markPrice().signum() <= 0)) {
            return List.of();
        }
        BigDecimal currentReturn = positionPerformanceReturnRate(context.direction(),
            usesMarkPricePeak(params) ? context.markPrice() : context.currentPrice(), context.entryPrice(), leverage(context), params);

        if (currentReturn.compareTo(localStop.negate()) <= 0) {
            return List.of(new ExitSignal(EXIT_LOCAL_STOP, BigDecimal.ONE, "本地兜底止损触发，止损阈值=-" + percent(localStop) + "，触发时回报率=" + percent(currentReturn), false, PROTECTION_LOCAL_STOP,
                ExitSignal.QuantityBase.CURRENT));
        }
        int stepIndex = reachedProtectionStep(context, params);
        if (stepIndex > 0) {
            String peak = usesMarkPricePeak(params) ? "第" + stepIndex + "阶" : "阶梯实际最高回报率=" + percent(maxFavorableReturn(context, params));
            BigDecimal locked = step.multiply(BigDecimal.valueOf(Math.max(0, stepIndex - 1L)));
            if (currentReturn.compareTo(locked) <= 0) {
                return List.of(new ExitSignal(EXIT_STEP_TP, BigDecimal.ONE, "阶梯追踪止盈触发，" + peak + "，触发时回报率=" + percent(currentReturn) + "，回撤保护比例=" + percent(locked), false, PROTECTION_STEP_TP,
                    ExitSignal.QuantityBase.CURRENT));
            }
        }
        if (!context.firstTakeProfitTriggered() && currentReturn.compareTo(firstProfit) >= 0) {
            return List.of(new ExitSignal(EXIT_FIRST_TP, firstClose, "首次止盈触发，首次止盈阈值=" + percent(firstProfit) + "，触发时回报率=" + percent(currentReturn) + "，计划平初始仓位比例=" + percent(firstClose), true, PROTECTION_FIRST_TP,
                ExitSignal.QuantityBase.INITIAL));
        }
        return List.of();
    }

    /**
     * 根据当前持仓状态计算交易所侧应存在的保护单意图。
     */
    @Override
    public List<ProtectionSignal> evaluateProtection(StrategyContext context, Map<String, Object> params) {
        if (!validPosition(context)) {
            return List.of();
        }
        BigDecimal localStop = localStopLossRate(params);
        BigDecimal firstProfit = rate(params, "firstProfitTakingRate", "FirstProfitTakingRate", DEFAULT_FIRST_PROFIT_TAKING_RATE);
        BigDecimal firstClose = rate(params, "firstClosePositionRate", "FirstClosePositionRate", DEFAULT_FIRST_CLOSE_POSITION_RATE);
        BigDecimal step = rate(params, "stepRatio", "StepRatio", DEFAULT_STEP_RATIO);
        int leverage = leverage(context);
        List<ProtectionSignal> result = new ArrayList<>();
        if (!unifiedProtection(params)) {
            result.add(new ProtectionSignal(PROTECTION_LOCAL_STOP, "STOP_MARKET", BigDecimal.ONE, ProtectionSignal.QuantityBase.CURRENT, protectionPrice(context.entryPrice(),
                context.direction(), localStop.negate(), leverage, params), "Binance 本地止损镜像"));
        }

        if (!context.firstTakeProfitTriggered()) {
            result.add(new ProtectionSignal(PROTECTION_FIRST_TP, "TAKE_PROFIT_MARKET", firstClose, ProtectionSignal.QuantityBase.INITIAL, protectionPrice(context.entryPrice(),
                context.direction(), firstProfit, leverage, params), "Binance 首次分批止盈"));
        }
        int stepIndex = reachedProtectionStep(context, params);
        if (stepIndex > 0) {
            String peak = usesMarkPricePeak(params) ? "" : "，最高回报率=" + percent(maxFavorableReturn(context, params));
            BigDecimal locked = step.multiply(BigDecimal.valueOf(Math.max(0, stepIndex - 1L)));
            result.add(new ProtectionSignal(PROTECTION_STEP_TP, "STOP_MARKET", BigDecimal.ONE, ProtectionSignal.QuantityBase.CURRENT, protectionPrice(context.entryPrice(),
                context.direction(), locked, leverage, params), "Binance 阶梯追踪止盈，第" + stepIndex + "阶" + peak + "，锁定回报率=" + percent(locked), stepIndex));
        }
        result.sort(java.util.Comparator.comparingInt(signal -> switch (signal.type()) {
            case PROTECTION_LOCAL_STOP -> 0;
            case PROTECTION_STEP_TP -> 1;
            case PROTECTION_FIRST_TP -> 2;
            default -> 3;
        }));
        return result;
    }
}
