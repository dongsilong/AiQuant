package org.dromara.quant.strategy.klineslope;

import org.dromara.quant.strategy.EntryEvaluation;
import org.dromara.quant.strategy.EntryMarketData;
import org.dromara.quant.strategy.EntrySignal;
import org.dromara.quant.strategy.ExitSignal;
import org.dromara.quant.strategy.ProtectionSignal;
import org.dromara.quant.strategy.StrategyContext;
import org.dromara.quant.strategy.StrategyDescriptor;
import org.dromara.quant.strategy.StrategyMarketTelemetry;
import org.dromara.quant.strategy.StrategyParameterDescriptor;
import org.dromara.quant.strategy.StrategyPlugin;
import org.dromara.quant.util.LeveragedPriceReturn;

import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.market.OneMinuteMovingAverage;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
public final class KlineSlopeRateStrategy implements StrategyPlugin {
    private static final long SLOPE_LOG_INTERVAL_MILLIS = 5_000L;
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> NEXT_SLOPE_LOG_AT = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> NEXT_MA_DIRECTION_LOG_AT = new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * 斜率参考 K 线根数：1 表示往前第 1 根，2 表示往前第 2 根，3 表示往前第 3 根，最大是3。
     */
    public static final int SLOPE_LOOKBACK_BARS = 1;
    /**
     * 策略插件唯一编码。
     */
    public static final String CODE = "kline_slope_rate";
    /** 仅由服务端在新持仓周期参数快照中写入；无标识的历史持仓保持原规则。 */
    public static final String PROTECTION_POLICY_VERSION_KEY = "_quantProtectionPolicyVersion";

    @Override
    public Map<String, Object> freezePositionParams(Map<String, Object> params) {
        Map<String, Object> frozen = new java.util.LinkedHashMap<>(params == null ? Map.of() : params);
        frozen.put(PROTECTION_POLICY_VERSION_KEY, 3);
        return frozen;
    }

    @Override
    public Map<String, Object> currentPositionParams(Map<String, Object> params) {
        Map<String, Object> current = new java.util.LinkedHashMap<>(params == null ? Map.of() : params);
        current.remove(PROTECTION_POLICY_VERSION_KEY);
        return current;
    }

    @Override
    public boolean supportsFrozenPositionParams(Map<String, Object> params) {
        Object version = params == null ? null : params.get(PROTECTION_POLICY_VERSION_KEY);
        return version == null || "2".equals(String.valueOf(version)) || "3".equals(String.valueOf(version));
    }

    @Override
    public Integer protectionPolicyVersion(Map<String, Object> params) {
        if (markPriceProtection(params)) {
            return 3;
        }
        return unifiedProtection(params) ? 2 : null;
    }

    @Override
    public BigDecimal frozenStopLossRatio(Map<String, Object> params) {
        // 本地兜底止损由冻结的策略参数快照负责；固定硬止损比例由 Runtime 的策略止损配置独立冻结。
        return null;
    }

    @Override
    public BigDecimal protectionStopPrice(BigDecimal entryPrice, String direction, BigDecimal stopLossRatio,
        int leverage, Map<String, Object> params) {
        return markPriceProtection(params)
            ? priceForMarkReturn(entryPrice, direction, stopLossRatio.negate(), leverage)
            : priceForReturn(entryPrice, direction, stopLossRatio.negate(), leverage);
    }

    /** 判断冻结快照是否启用统一保护规则；运行时不会直接信任客户端提供的版本标识。 */
    public static boolean unifiedProtection(Map<String, Object> params) {
        return params != null && ("2".equals(String.valueOf(params.get(PROTECTION_POLICY_VERSION_KEY)))
            || "3".equals(String.valueOf(params.get(PROTECTION_POLICY_VERSION_KEY))));
    }

    /** V3 将交易所保护单触发价统一换算为 MARK_PRICE ROI 口径；V2 历史周期继续使用 CONTRACT_PRICE。 */
    public static boolean markPriceProtection(Map<String, Object> params) {
        return params != null && "3".equals(String.valueOf(params.get(PROTECTION_POLICY_VERSION_KEY)));
    }

    /** 新周期硬止损比例与策略参数共用校验、默认值及历史别名。 */
    public static BigDecimal localStopLossRate(Map<String, Object> params) {
        return rate(params, "localStopLossRate", "LocalStopLossRate", DEFAULT_LOCAL_STOP_LOSS_RATE);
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
     * 策略插件版本。
     */
    private static final String VERSION = "1.0";
    /**
     * 默认斜率开仓角度阈值，单位为度。
     */
    private static final double DEFAULT_ENTRY_ANGLE_DEGREES = 60.0d;
    /**
     * 默认首次止盈平仓比例：平初始仓位的 50%。
     */
    private static final BigDecimal DEFAULT_FIRST_CLOSE_POSITION_RATE = new BigDecimal("0.50");
    /**
     * 默认首次止盈杠杆回报率：10%。
     */
    private static final BigDecimal DEFAULT_FIRST_PROFIT_TAKING_RATE = new BigDecimal("0.10");
    /**
     * 默认本地兜底止损杠杆回报率：亏损 5%。
     */
    private static final BigDecimal DEFAULT_LOCAL_STOP_LOSS_RATE = new BigDecimal("0.05");
    /**
     * 默认阶梯间隔：每 10% 杠杆回报率一个阶梯。
     */
    private static final BigDecimal DEFAULT_STEP_RATIO = new BigDecimal("0.10");

    /**
     * 判断当前持仓是否具备策略/保护计算所需的有效字段。
     */
    private static boolean validPosition(StrategyContext c) {
        return c != null && c.entryPrice() != null && c.entryPrice().signum() > 0 && c.currentPrice() != null && c.currentPrice().signum() > 0 && c.quantity() != null && c.quantity().signum() > 0 && c.direction() != null;
    }

    /**
     * 读取有效杠杆倍数；缺失时按 1 倍处理。
     */
    private static int leverage(StrategyContext c) {
        return c.leverage() == null || c.leverage() <= 0 ? 1 : c.leverage();
    }

    /**
     * 根据开仓后最有利价格计算最大杠杆回报率。
     */
    private static BigDecimal maxFavorableReturn(StrategyContext c) {
        BigDecimal favorable = "SHORT".equalsIgnoreCase(c.direction()) ? c.lowestPriceSinceEntry() : c.highestPriceSinceEntry();
        if (favorable == null) {
            favorable = c.currentPrice();
        }
        return leveragedReturn(c.direction(), favorable, c.entryPrice(), leverage(c));
    }

    /**
     * 按 LONG/SHORT 方向计算价格收益率，并乘以杠杆得到策略使用的回报率。
     */
    public static BigDecimal leveragedReturn(String direction, BigDecimal currentPrice, BigDecimal entryPrice, int leverage) {
        return LeveragedPriceReturn.leveragedReturn(direction, currentPrice, entryPrice, leverage);
    }

    /**
     * 将目标 CONTRACT_PRICE 杠杆回报率换算为价格触发点。
     */
    public static BigDecimal priceForReturn(BigDecimal entryPrice, String direction, BigDecimal returnRate, int leverage) {
        return LeveragedPriceReturn.priceForReturn(entryPrice, direction, returnRate, leverage);
    }

    /**
     * 按 StrategyPositionReturnRate 的 MARK_PRICE ROI 口径反算条件单触发价。
     * ROI = L * (P-E) / P（空头方向相反），returnRate 使用小数比例。
     */
    public static BigDecimal priceForMarkReturn(BigDecimal entryPrice, String direction, BigDecimal returnRate, int leverage) {
        return LeveragedPriceReturn.priceForMarkReturn(entryPrice, direction, returnRate, leverage);
    }

    private static BigDecimal protectionPrice(BigDecimal entryPrice, String direction, BigDecimal returnRate, int leverage, Map<String, Object> params) {
        return markPriceProtection(params) ? priceForMarkReturn(entryPrice, direction, returnRate, leverage)
            : priceForReturn(entryPrice, direction, returnRate, leverage);
    }

    /**
     * 本地退出与交易所保护共享单调台阶，历史高水位不因回撤降低。
     */
    public static int reachedStep(StrategyContext context, Map<String, Object> params) {
        if (!validPosition(context)) {
            return Math.max(0, context == null ? 0 : context.highestStep());
        }
        BigDecimal step = rate(params, "stepRatio", "StepRatio", DEFAULT_STEP_RATIO);
        BigDecimal favorable = maxFavorableReturn(context).max(leveragedReturn(context.direction(), context.currentPrice(), context.entryPrice(), leverage(context)));
        return Math.max(Math.max(0, context.highestStep()), rateStep(favorable, step));
    }

    /**
     * 根据回报率和阶梯间隔计算当前阶梯序号。
     */

    private static int rateStep(BigDecimal value, BigDecimal step) {
        if (value == null || step == null || step.signum() <= 0 || value.signum() <= 0) {
            return 0;
        }
        return value.divide(step, 0, RoundingMode.FLOOR).intValue();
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
    private static void requireRate(Map<String, Object> params, String key, String legacy, BigDecimal fallback, String... aliases) {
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
    private static BigDecimal decimal(Map<String, Object> params, String key, String legacy, BigDecimal fallback, String... aliases) {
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
     * 计算策略实际使用的斜率数据；无足够行情数据时返回 null。
     * 开仓阈值使用严格大于，角度恰好等于阈值时不产生信号。
     */
    public static SlopeEvaluation calculateSlope(StrategyContext context, Map<String, Object> params) {
        if (context == null || context.currentPrice() == null || context.previousKlineOpenPrice() == null || context.currentPrice().signum() <= 0 || context.previousKlineOpenPrice().signum() <= 0) {
            return null;
        }
        BigDecimal threshold = decimal(params, "entryAngleDegrees", null, BigDecimal.valueOf(DEFAULT_ENTRY_ANGLE_DEGREES));
        BigDecimal slopePercent = context.currentPrice().subtract(context.previousKlineOpenPrice()).multiply(BigDecimal.valueOf(100)).divide(context.previousKlineOpenPrice(), 2,
            RoundingMode.HALF_EVEN);
        double rawDegrees = Math.toDegrees(Math.atan(slopePercent.doubleValue()));
        BigDecimal displayDegrees = BigDecimal.valueOf(rawDegrees).setScale(2, RoundingMode.HALF_UP);
        return new SlopeEvaluation(context.currentPrice(), context.previousKlineOpenPrice(), slopePercent, displayDegrees, rawDegrees, threshold,
            Math.abs(rawDegrees) > threshold.doubleValue());
    }

    /**
     * 读取并校验首次分批止盈的平仓比例参数。
     */
    public static BigDecimal firstClosePositionRate(Map<String, Object> params) {
        return rate(params, "firstClosePositionRate", "FirstClosePositionRate", DEFAULT_FIRST_CLOSE_POSITION_RATE);
    }

    @Override
    public boolean requiresInitialTakeProfitQuantity() {
        return true;
    }

    @Override
    public BigDecimal initialTakeProfitQuantityRate(Map<String, Object> params) {
        return firstClosePositionRate(params);
    }

    /**
     * 斜率策略需要额外订阅 1 分钟行情，用于 MA 展示和开仓方向过滤。
     */
    @Override
    public int requiredPrimaryMarketHistoryBars(String interval, Map<String, Object> params) {
        return "1m".equalsIgnoreCase(interval) ? 8 : SLOPE_LOOKBACK_BARS + 1;
    }

    @Override
    public boolean requiresPrimaryMarketReference() {
        return true;
    }

    public List<String> requiredAdditionalMarketIntervals(Map<String, Object> params) {
        return List.of("1m");
    }

    /**
     * MA方向过滤默认启用；显式关闭时不阻断开仓。
     */
    @Override
    public boolean requiresEntryMarketData(Map<String, Object> params) {
        Object value = params == null ? null : params.get("entryMaDirectionFilterEnabled");
        return value == null || Boolean.parseBoolean(String.valueOf(value));
    }

    @Override
    public boolean supportsMarketTelemetry() {
        return true;
    }

    @Override
    public boolean requiresEntryProtectionCleanup() {
        return true;
    }

    @Override
    public boolean requiresPostOpenLocalProtectionCheck() {
        return true;
    }

    @Override
    public StrategyMarketTelemetry evaluateMarketTelemetry(StrategyContext context, Map<String, Object> params) {
        SlopeEvaluation evaluation = calculateSlope(context, params);
        return evaluation == null ? null : new StrategyMarketTelemetry(
            evaluation.currentPrice(), evaluation.referenceOpenPrice(), evaluation.slopePercent(),
            evaluation.degrees(), evaluation.rawDegrees(), evaluation.entryThreshold(), evaluation.entryApproved());
    }

    @Override
    public Map<String, Object> decisionContext(StrategyContext context, Map<String, Object> params,
                                               Map<String, Object> marketIndicators) {
        Map<String, Object> extension = new LinkedHashMap<>();
        extension.put("entryMaDirectionFilterEnabled", entryMaDirectionFilterEnabled(params));
        extension.put("slopeLookbackBars", SLOPE_LOOKBACK_BARS);
        if (marketIndicators != null) {
            extension.putAll(marketIndicators);
        }
        if (context != null) {
            extension.put("firstTakeProfitTriggered", context.firstTakeProfitTriggered());
            extension.put("highestStep", context.highestStep());
            extension.put("highestPriceSinceEntry", context.highestPriceSinceEntry());
            extension.put("lowestPriceSinceEntry", context.lowestPriceSinceEntry());
        }
        return extension;
    }

    /**
     * 斜率达到开仓阈值后才要求 MA 行情；MA 未就绪时返回等待状态，不放行开仓。
     */
    @Override
    public EntryEvaluation evaluateEntry(StrategyContext context, Map<String, Object> params, EntryMarketData marketData) {
        StrategyMarketTelemetry telemetry = marketData.telemetry() == null
            ? evaluateMarketTelemetry(context, params) : marketData.telemetry();
        if (telemetry == null || !telemetry.entryApproved()) {
            return EntryEvaluation.noSignal();
        }
        SlopeEvaluation slope = new SlopeEvaluation(telemetry.currentPrice(), telemetry.referenceOpenPrice(),
            telemetry.slopePercent(), telemetry.degrees(), telemetry.rawDegrees(), telemetry.entryThreshold(),
            telemetry.entryApproved());
        if (!requiresEntryMarketData(params)) {
            return evaluateEntry(context, params, null, null, slope)
                .map(EntryEvaluation::signalReady).orElseGet(EntryEvaluation::noSignal);
        }
        if (!marketData.ready()) {
            return EntryEvaluation.waitingMarketData(marketData.unavailableReason());
        }
        return evaluateEntry(context, params, marketData.indicators().get("ma5"),
            marketData.indicators().get("ma7"), slope)
            .map(EntryEvaluation::signalReady).orElseGet(EntryEvaluation::noSignal);
    }

    /**
     * 返回当前策略插件的编码、版本和展示名称。
     * FIXED: 统一对外示例为 localStopLossRate；runtime 仍兼容旧名 stopLossRatio。
     */
    @Override
    public StrategyDescriptor descriptor() {
        Map<String, Object> example = new java.util.LinkedHashMap<>();
        example.put("entryAngleDegrees", BigDecimal.valueOf(DEFAULT_ENTRY_ANGLE_DEGREES));
        example.put("firstProfitTakingRate", DEFAULT_FIRST_PROFIT_TAKING_RATE);
        example.put("firstClosePositionRate", DEFAULT_FIRST_CLOSE_POSITION_RATE);
        example.put("stepRatio", DEFAULT_STEP_RATIO);
        example.put("localStopLossRate", DEFAULT_LOCAL_STOP_LOSS_RATE);
        example.put("entryMaDirectionFilterEnabled", true);
        return new StrategyDescriptor(CODE, VERSION, "实时K线斜率阶梯止盈", example);
    }

    /**
     * 声明斜率策略参数的类型、默认值和与 validateConfig 一致的输入范围。
     */
    @Override
    public List<StrategyParameterDescriptor> parameterDescriptors() {
        return List.of(
            new StrategyParameterDescriptor("entryAngleDegrees", "开仓斜率角度", "number",
                BigDecimal.valueOf(DEFAULT_ENTRY_ANGLE_DEGREES), false, BigDecimal.ZERO, BigDecimal.valueOf(90),
                true, true, List.of(), "斜率角度阈值，必须大于 0 且小于 90 度。"),
            new StrategyParameterDescriptor("firstProfitTakingRate", "首次止盈回报率", "number",
                DEFAULT_FIRST_PROFIT_TAKING_RATE, false, BigDecimal.ZERO, BigDecimal.ONE,
                true, true, List.of(), "达到该杠杆回报率后触发首次分批止盈，必须大于 0 且小于 1。"),
            new StrategyParameterDescriptor("firstClosePositionRate", "首次止盈平仓比例", "number",
                DEFAULT_FIRST_CLOSE_POSITION_RATE, false, BigDecimal.ZERO, BigDecimal.ONE,
                true, true, List.of(), "首次止盈平掉初始仓位的比例，必须大于 0 且小于 1。"),
            new StrategyParameterDescriptor("stepRatio", "移动止盈阶梯间隔", "number",
                DEFAULT_STEP_RATIO, false, BigDecimal.ZERO, BigDecimal.ONE,
                true, true, List.of(), "移动止盈每级回报率间隔，必须大于 0 且小于 1。"),
            new StrategyParameterDescriptor("localStopLossRate", "本地兜底止损回报率", "number",
                DEFAULT_LOCAL_STOP_LOSS_RATE, false, BigDecimal.ZERO, BigDecimal.ONE,
                true, true, List.of(), "本地兜底止损的杠杆回报率，必须大于 0 且小于 1。"),
            new StrategyParameterDescriptor("entryMaDirectionFilterEnabled", "启用 MA5/MA7 方向过滤", "boolean",
                true, false, null, null, false, false, List.of(),
                "默认启用；LONG 要求 MA5 大于 MA7，SHORT 要求 MA5 小于 MA7。")
        );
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
        requireRate(params, "localStopLossRate", "LocalStopLossRate", DEFAULT_LOCAL_STOP_LOSS_RATE);
        requireRate(params, "stepRatio", "StepRatio", DEFAULT_STEP_RATIO);
        Object maFilter = params == null ? null : params.get("entryMaDirectionFilterEnabled");
        if (maFilter != null && !(maFilter instanceof Boolean)
            && !"true".equalsIgnoreCase(String.valueOf(maFilter))
            && !"false".equalsIgnoreCase(String.valueOf(maFilter))) {
            throw new IllegalArgumentException("entryMaDirectionFilterEnabled 必须为 true 或 false");
        }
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
        BigDecimal localStop = rate(params, "localStopLossRate", "LocalStopLossRate", DEFAULT_LOCAL_STOP_LOSS_RATE);
        BigDecimal firstProfit = rate(params, "firstProfitTakingRate", "FirstProfitTakingRate", DEFAULT_FIRST_PROFIT_TAKING_RATE);
        BigDecimal firstClose = rate(params, "firstClosePositionRate", "FirstClosePositionRate", DEFAULT_FIRST_CLOSE_POSITION_RATE);
        BigDecimal step = rate(params, "stepRatio", "StepRatio", DEFAULT_STEP_RATIO);
        BigDecimal currentReturn = leveragedReturn(context.direction(), context.currentPrice(), context.entryPrice(), leverage(context));

        if (currentReturn.compareTo(localStop.negate()) <= 0) {
            return List.of(new ExitSignal(EXIT_LOCAL_STOP, BigDecimal.ONE, "本地兜底止损触发，止损阈值=-" + percent(localStop) + "，触发时回报率=" + percent(currentReturn), false, PROTECTION_LOCAL_STOP,
                ExitSignal.QuantityBase.CURRENT));
        }
        int stepIndex = reachedStep(context, params);
        if (stepIndex > 0) {
            BigDecimal maxReturn = maxFavorableReturn(context);
            BigDecimal locked = step.multiply(BigDecimal.valueOf(Math.max(0, stepIndex - 1L)));
            if (currentReturn.compareTo(locked) <= 0) {
                return List.of(new ExitSignal(EXIT_STEP_TP, BigDecimal.ONE, "阶梯追踪止盈触发，阶梯实际最高回报率=" + percent(maxReturn) + "，触发时回报率=" + percent(currentReturn) + "，回撤保护比例=" + percent(locked), false, PROTECTION_STEP_TP,
                    ExitSignal.QuantityBase.CURRENT));
            }
        }
        if (!context.firstTakeProfitTriggered() && currentReturn.compareTo(firstProfit) >= 0) {
            return List.of(new ExitSignal(EXIT_FIRST_TP, firstClose, "首次止盈触发，首次止盈阈值=" + percent(firstProfit) + "，触发时回报率=" + percent(currentReturn) + "，计划平初始仓位比例=" + percent(firstClose), true, PROTECTION_FIRST_TP,
                ExitSignal.QuantityBase.INITIAL));
        }
        return List.of();
    }

    @Override
    public boolean supportsProtectionSteps() {
        return true;
    }

    @Override
    public int evaluateProtectionStep(StrategyContext context, Map<String, Object> params) {
        return reachedStep(context, params);
    }

    @Override
    public BigDecimal maximumFavorableReturnRate(StrategyContext context, Map<String, Object> params) {
        if (!validPosition(context)) {
            return null;
        }
        return maxFavorableReturn(context);
    }

    @Override
    public boolean syncProtectionsOnStepAdvance() {
        return true;
    }

    /**
     * 根据当前持仓状态计算交易所侧应存在的保护单意图。
     */
    @Override
    public List<ProtectionSignal> evaluateProtection(StrategyContext context, Map<String, Object> params) {
        return evaluateProtection(context, params, null, null, null);
    }

    @Override
    public List<ProtectionSignal> evaluateProtection(StrategyContext context, Map<String, Object> params,
        BigDecimal hardStopRatio, BigDecimal frozenHardStopPrice, BigDecimal frozenSymbolStopLossRatio) {
        if (!validPosition(context)) {
            return List.of();
        }
        BigDecimal localStop = rate(params, "localStopLossRate", "LocalStopLossRate", DEFAULT_LOCAL_STOP_LOSS_RATE);
        BigDecimal firstProfit = rate(params, "firstProfitTakingRate", "FirstProfitTakingRate", DEFAULT_FIRST_PROFIT_TAKING_RATE);
        BigDecimal firstClose = rate(params, "firstClosePositionRate", "FirstClosePositionRate", DEFAULT_FIRST_CLOSE_POSITION_RATE);
        BigDecimal step = rate(params, "stepRatio", "StepRatio", DEFAULT_STEP_RATIO);
        int leverage = leverage(context);
        List<ProtectionSignal> result = new ArrayList<>();
        if (hardStopRatio != null && hardStopRatio.signum() > 0) {
            BigDecimal trigger = unifiedProtection(params) && frozenHardStopPrice != null ? frozenHardStopPrice
                : protectionPrice(context.entryPrice(), context.direction(), hardStopRatio.negate(), leverage, params);
            result.add(new ProtectionSignal("HARD_STOP", "STOP_MARKET", BigDecimal.ONE, ProtectionSignal.QuantityBase.CURRENT,
                trigger, "固定硬止损"));
        }
        if (frozenSymbolStopLossRatio != null && frozenSymbolStopLossRatio.signum() > 0 && !unifiedProtection(params)) {
            result.add(new ProtectionSignal("SYMBOL_STOP", "STOP_MARKET", BigDecimal.ONE, ProtectionSignal.QuantityBase.CURRENT,
                priceForReturn(context.entryPrice(), context.direction(), frozenSymbolStopLossRatio.negate(), leverage), "交易对绑定止损"));
        }
        if (!unifiedProtection(params)) {
            result.add(new ProtectionSignal(PROTECTION_LOCAL_STOP, "STOP_MARKET", BigDecimal.ONE, ProtectionSignal.QuantityBase.CURRENT, protectionPrice(context.entryPrice(),
                context.direction(), localStop.negate(), leverage, params), "Binance 本地止损镜像"));
        }

        if (!context.firstTakeProfitTriggered()) {
            result.add(new ProtectionSignal(PROTECTION_FIRST_TP, "TAKE_PROFIT_MARKET", firstClose, ProtectionSignal.QuantityBase.INITIAL, protectionPrice(context.entryPrice(),
                context.direction(), firstProfit, leverage, params), "Binance 首次分批止盈"));
        }
        int stepIndex = reachedStep(context, params);
        if (stepIndex > 0) {
            BigDecimal maxReturn = maxFavorableReturn(context);
            BigDecimal locked = step.multiply(BigDecimal.valueOf(Math.max(0, stepIndex - 1L)));
            result.add(new ProtectionSignal(PROTECTION_STEP_TP, "STOP_MARKET", BigDecimal.ONE, ProtectionSignal.QuantityBase.CURRENT, protectionPrice(context.entryPrice(),
                context.direction(), locked, leverage, params), "Binance 阶梯追踪止盈，第" + stepIndex + "阶，最高回报率=" + percent(maxReturn) + "，锁定回报率=" + percent(locked), stepIndex));
        }
        result.sort(java.util.Comparator.comparingInt(signal -> switch (signal.type()) {
            case "HARD_STOP" -> 0;
            case PROTECTION_LOCAL_STOP -> 1;
            case PROTECTION_STEP_TP -> 2;
            case PROTECTION_FIRST_TP -> 3;
            case "SYMBOL_STOP" -> 4;
            default -> 5;
        }));
        return result;
    }

    @Override
    public List<ExitSignal> evaluateProtectionExit(StrategyContext context, Map<String, Object> params,
        List<ProtectionSignal> normalizedSignals) {
        if (!validPosition(context)) {
            return List.of();
        }
        BigDecimal triggerPrice = markPriceProtection(params) ? context.markPrice() : context.currentPrice();
        if (triggerPrice == null) {
            return List.of();
        }
        boolean shortPosition = "SHORT".equalsIgnoreCase(context.direction());
        for (ProtectionSignal signal : normalizedSignals) {
            BigDecimal trigger = signal.triggerPrice();
            boolean profit = "TAKE_PROFIT_MARKET".equals(signal.orderType());
            boolean triggered = shortPosition == profit ? triggerPrice.compareTo(trigger) <= 0 : triggerPrice.compareTo(trigger) >= 0;
            if (!triggered) {
                continue;
            }
            String type = switch (signal.type()) {
                case PROTECTION_LOCAL_STOP -> EXIT_LOCAL_STOP;
                case PROTECTION_FIRST_TP -> EXIT_FIRST_TP;
                case PROTECTION_STEP_TP -> EXIT_STEP_TP;
                default -> signal.type() + "_LOSS";
            };
            boolean firstTakeProfit = PROTECTION_FIRST_TP.equals(signal.type());
            return List.of(new ExitSignal(type, signal.quantityRate(), "本地镜像保护触发，规范化价格=" + trigger,
                firstTakeProfit, signal.type(), firstTakeProfit ? ExitSignal.QuantityBase.INITIAL : ExitSignal.QuantityBase.CURRENT));
        }
        return List.of();
    }

    /**
     * 斜率计算结果，供运行时交易决策和终端 SSE 共用。
     */
    public record SlopeEvaluation(BigDecimal currentPrice, BigDecimal referenceOpenPrice, BigDecimal slopePercent, BigDecimal degrees, double rawDegrees, BigDecimal entryThreshold,
                                  boolean entryApproved) {
    }
}
