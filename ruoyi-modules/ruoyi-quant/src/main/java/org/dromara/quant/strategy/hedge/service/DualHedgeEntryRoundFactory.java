package org.dromara.quant.strategy.hedge.service;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.market.AccountBalanceCache;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.dualhedge.DualHedgeSignalSession;
import org.dromara.quant.strategy.dualhedge.DualHedgeSlopeSignalEvaluator;
import org.dromara.quant.strategy.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.util.QuantJsonMapper;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 双向策略入场轮次创建；两条腿共享同一权益、行情和参数快照。
 *
 * <p>本服务只保存 SIGNAL_READY 轮次，不派发订单，也不推进执行状态。</p>
 */
@Service
@RequiredArgsConstructor
public class DualHedgeEntryRoundFactory {
    private static final int SNAPSHOT_SCALE = 16;

    private final AccountBalanceCache balanceCache;
    private final QuantStrategyHedgeRoundService roundService;

    public QuantStrategyHedgeRound create(QuantStrategy strategy, QuantStrategyInstance instance,
                                          QuantStrategySymbol strategySymbol,
                                          DualHedgeSignalSession.EvaluatedSnapshot evaluatedSnapshot,
                                          Map<String, Object> params) {
        if (strategy == null || strategy.getId() == null
            || !DualHedgeSlopeSignalEvaluator.CODE.equals(strategy.getPluginCode())
            || instance == null || instance.getId() == null
            || !Objects.equals(strategy.getId(), instance.getStrategyId())
            || instance.getCredentialId() == null
            || strategySymbol == null || strategySymbol.getId() == null
            || !Objects.equals(strategy.getId(), strategySymbol.getStrategyId())
            || !Objects.equals(instance.getStrategySymbolId(), strategySymbol.getId())
            || evaluatedSnapshot == null) {
            throw new IllegalArgumentException("双向策略轮次缺少有效策略、实例、交易对或信号身份");
        }

        var snapshot = evaluatedSnapshot.snapshot();
        var evaluation = evaluatedSnapshot.evaluation();
        if (snapshot == null || evaluation == null || snapshot.symbol() == null || snapshot.symbol().isBlank()
            || !"15m".equalsIgnoreCase(snapshot.interval()) || snapshot.klineOpenTime() == null
            || snapshot.markPrice() == null || snapshot.markPrice().signum() <= 0
            || snapshot.klineOpenPrice() == null || snapshot.klineOpenPrice().signum() <= 0
            || snapshot.markEventTime() == null || snapshot.markReceivedAt() == null
            || snapshot.replay() || snapshot.stale()
            || snapshot.markEventTime().isBefore(snapshot.klineOpenTime())
            || !snapshot.markEventTime().isBefore(snapshot.klineOpenTime().plusSeconds(15 * 60L))
            || evaluation.currentPrice() == null || evaluation.referenceOpenPrice() == null
            || !evaluation.entryApproved()
            || !Objects.equals(snapshot.klineOpenTime(), evaluation.klineOpenTime())
            || snapshot.markPrice().compareTo(evaluation.currentPrice()) != 0
            || snapshot.klineOpenPrice().compareTo(evaluation.referenceOpenPrice()) != 0) {
            throw new IllegalArgumentException("双向策略入场信号未通过同一份有效15m行情快照核验");
        }

        AccountBalanceCache.SnapshotView balanceView = balanceCache.requireSnapshotView(instance.getCredentialId());
        var balance = balanceView.snapshot();
        if (balance == null || !Objects.equals(balance.credentialId(), instance.getCredentialId())
            || !balance.fresh() || balance.equityBalance() == null || balance.equityBalance().signum() <= 0) {
            throw new IllegalStateException("双向策略缺少当前账户可信总权益快照，拒绝创建入场轮次");
        }

        Integer leverage = strategySymbol.getLeverage() == null
            ? strategy.getDefaultLeverage() : strategySymbol.getLeverage();
        if (leverage == null || leverage <= 0) {
            throw new IllegalArgumentException("双向策略杠杆必须配置为正整数");
        }
        BigDecimal marginRatio = DualHedgeSlopeSignalEvaluator.marginRatio(params);
        BigDecimal equity = balance.equityBalance().setScale(SNAPSHOT_SCALE, RoundingMode.HALF_UP);
        BigDecimal marginPerLeg = equity.multiply(marginRatio).setScale(SNAPSHOT_SCALE, RoundingMode.HALF_UP);
        BigDecimal notionalPerLeg = marginPerLeg.multiply(BigDecimal.valueOf(leverage))
            .setScale(SNAPSHOT_SCALE, RoundingMode.HALF_UP);
        String symbol = snapshot.symbol().trim().toUpperCase(java.util.Locale.ROOT);
        LocalDateTime klineOpenTime = LocalDateTime.ofInstant(snapshot.klineOpenTime(), ZoneOffset.UTC);
        String identity = instance.getId() + ":" + instance.getCredentialId() + ":" + symbol + ":" + snapshot.klineOpenTime();
        String roundKey = UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)).toString();
        String longIdempotencyKey = "DHL" + UUID.nameUUIDFromBytes(
            (roundKey + ":LONG:OPEN").getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
        String shortIdempotencyKey = "DHS" + UUID.nameUUIDFromBytes(
            (roundKey + ":SHORT:OPEN").getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");

        QuantStrategyHedgeRound round = new QuantStrategyHedgeRound();
        round.setHedgeRoundKey(roundKey);
        round.setLongIdempotencyKey(longIdempotencyKey);
        round.setShortIdempotencyKey(shortIdempotencyKey);
        round.setLongClientOrderId(longIdempotencyKey);
        round.setShortClientOrderId(shortIdempotencyKey);
        round.setStrategyId(strategy.getId());
        round.setInstanceId(instance.getId());
        round.setCredentialId(instance.getCredentialId());
        round.setSymbol(symbol);
        round.setEntryKlineOpenTime(klineOpenTime);
        round.setEntryAngleDegrees(evaluation.angleDegrees());
        round.setEntryEquitySnapshot(equity);
        round.setMarginRatio(marginRatio);
        round.setLeverage(leverage);
        round.setTargetMarginPerLeg(marginPerLeg);
        round.setTargetNotionalPerLeg(notionalPerLeg);
        try {
            round.setStrategyParamsSnapshot(QuantJsonMapper.writeMap(params));
        } catch (Exception ex) {
            throw new IllegalStateException("双向策略参数快照序列化失败，拒绝创建入场轮次", ex);
        }
        round.setReferencePrice(snapshot.markPrice());
        round.setSignalEventTime(LocalDateTime.ofInstant(snapshot.markEventTime(), ZoneOffset.UTC));

        AccountBalanceCache.SnapshotView latestBalance = balanceCache.requireSnapshotView(instance.getCredentialId());
        if (latestBalance.snapshot() != balanceView.snapshot()
            || latestBalance.revision() != balanceView.revision()
            || latestBalance.generation() != balanceView.generation()
            || latestBalance.snapshotAtNanos() != balanceView.snapshotAtNanos()) {
            throw new IllegalStateException("双向策略创建入场轮次期间账户余额快照发生变化，拒绝保存轮次");
        }
        return roundService.create(round);
    }
}
