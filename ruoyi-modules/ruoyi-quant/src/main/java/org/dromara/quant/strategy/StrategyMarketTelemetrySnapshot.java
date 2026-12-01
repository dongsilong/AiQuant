package org.dromara.quant.strategy;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * 策略运行期行情遥测快照；字段作为现有斜率遥测 SSE 协议，保持向后兼容。
 */
public record StrategyMarketTelemetrySnapshot(
    Long strategyId,
    Long instanceId,
    Long credentialId,
    String symbol,
    String interval,
    BigDecimal currentPrice,
    BigDecimal referenceOpenPrice,
    BigDecimal slopePercent,
    BigDecimal degrees,
    BigDecimal entryThreshold,
    boolean entryApproved,
    Instant eventTime,
    Instant receivedAt,
    long sequence,
    boolean slopeReady,
    BigDecimal ma5,
    BigDecimal ma7,
    String maTrend,
    boolean maReady,
    String maBlockReason,
    Instant maLastClosedKlineOpenTime,
    Instant maEventTime,
    Instant maReceivedAt,
    long slopeFreshForMillis,
    long maFreshForMillis,
    Instant publishedAt,
    BigDecimal displayCurrentPrice,
    BigDecimal displayReferenceOpenPrice,
    BigDecimal displaySlopePercent,
    BigDecimal displayDegrees,
    Instant displayEventTime,
    Instant displayReceivedAt,
    long displayFreshForMillis,
    String displaySource,
    String dataSource,
    String slopeBlockReason
) {
    public StrategyMarketTelemetrySnapshot(
        Long strategyId, Long instanceId, Long credentialId, String symbol, String interval,
        BigDecimal currentPrice, BigDecimal referenceOpenPrice, BigDecimal slopePercent, BigDecimal degrees,
        BigDecimal entryThreshold, boolean entryApproved, Instant eventTime, Instant receivedAt, long sequence,
        boolean slopeReady, BigDecimal ma5, BigDecimal ma7, String maTrend, boolean maReady, String maBlockReason,
        Instant maLastClosedKlineOpenTime, Instant maEventTime, Instant maReceivedAt,
        long slopeFreshForMillis, long maFreshForMillis, Instant publishedAt,
        BigDecimal displayCurrentPrice, BigDecimal displayReferenceOpenPrice, BigDecimal displaySlopePercent,
        BigDecimal displayDegrees, Instant displayEventTime, Instant displayReceivedAt,
        long displayFreshForMillis, String displaySource
    ) {
        this(strategyId, instanceId, credentialId, symbol, interval, currentPrice, referenceOpenPrice, slopePercent, degrees,
            entryThreshold, entryApproved, eventTime, receivedAt, sequence, slopeReady, ma5, ma7, maTrend, maReady, maBlockReason,
            maLastClosedKlineOpenTime, maEventTime, maReceivedAt, slopeFreshForMillis, maFreshForMillis, publishedAt,
            displayCurrentPrice, displayReferenceOpenPrice, displaySlopePercent, displayDegrees, displayEventTime, displayReceivedAt,
            displayFreshForMillis, displaySource, instanceId == null ? "MONITOR" : "RUNTIME",
            slopeReady ? null : "SLOPE_NOT_READY");
    }

    public StrategyMarketTelemetrySnapshot(
        Long strategyId, Long instanceId, Long credentialId, String symbol, String interval,
        BigDecimal currentPrice, BigDecimal referenceOpenPrice, BigDecimal slopePercent, BigDecimal degrees,
        BigDecimal entryThreshold, boolean entryApproved, Instant eventTime, Instant receivedAt, long sequence,
        boolean slopeReady, BigDecimal ma5, BigDecimal ma7, String maTrend, boolean maReady, String maBlockReason,
        Instant maLastClosedKlineOpenTime, Instant maEventTime, Instant maReceivedAt,
        long slopeFreshForMillis, long maFreshForMillis, Instant publishedAt
    ) {
        this(strategyId, instanceId, credentialId, symbol, interval, currentPrice, referenceOpenPrice, slopePercent, degrees,
            entryThreshold, entryApproved, eventTime, receivedAt, sequence, slopeReady, ma5, ma7, maTrend, maReady,
            maBlockReason, maLastClosedKlineOpenTime, maEventTime, maReceivedAt, slopeFreshForMillis, maFreshForMillis,
            publishedAt, currentPrice, referenceOpenPrice, slopePercent, degrees, eventTime, receivedAt, slopeFreshForMillis,
            "TRADE_KLINE");
    }
}
