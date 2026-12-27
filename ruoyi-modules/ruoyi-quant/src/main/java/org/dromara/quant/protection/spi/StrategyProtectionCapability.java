package org.dromara.quant.protection.spi;

import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.strategy.ProtectionSignal;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import org.dromara.quant.protection.domain.QuantProtectionOrder;

import java.math.BigDecimal;

/**
 * 策略可调用的公共持仓保护能力。
 *
 * <p>策略只提供持仓和策略保护参数；保护单身份、创建、撤销、交易所核实和恢复由公共保护服务负责。</p>
 */
public interface StrategyProtectionCapability {
    record CloseDecisionMark(BigDecimal price, java.time.Instant observedAt) { }

    /** Optional local MARK evidence at the rejection decision. Never queries the exchange or changes dispatch. */
    default CloseDecisionMark recentCloseDecisionMark(String runMode, String symbol) { return null; }

    /** Local evidence only: no protection order prepared and no non-pristine/owned target or active dispatch. */
    default boolean provesPristineHedgeProtection(Long credentialId, Long positionId, String cycleKey, String symbol, String side) { return false; }

    /** No competing native reduction; at most the exact, retained native whole-leg hard stop. */
    default boolean provesIndependentFirstProfitSafe(Long credentialId, Long instanceId, Long positionId, String cycleKey,
                                                       String symbol, String side, BigDecimal currentQuantity) { return false; }

    /** Strict read-only fresh MARK for the exceptional recovery of a never-dispatched hard-stop close. */
    default CloseDecisionMark freshHedgeRecoveryMark(String runMode, String symbol) { return null; }


    QuantProtectionOrder ensureMarginHardStop(
        Long credentialId, QuantPosition position, BigDecimal marginLossRatio, boolean live
    );

    /**
     * 根据策略生成的 TP/SL 目标统一同步交易所保护单；旧保护、新保护和恢复核验均由公共服务处理。
     */
    void syncStrategyProtections(
        Long credentialId, QuantPosition position, BigDecimal initialPositionQuantity,
        List<ProtectionSignal> desiredSignals, boolean live
    );

    void syncStrategyProtections(
        Long credentialId, QuantPosition position, BigDecimal initialPositionQuantity,
        List<ProtectionSignal> desiredSignals, BigDecimal firstRemaining, boolean live
    );

    void syncStrategyProtections(
        Long credentialId, QuantPosition position, BigDecimal initialPositionQuantity,
        List<ProtectionSignal> desiredSignals, BigDecimal firstRemaining,
        BigDecimal firstLocalExecuted, boolean live
    );

    /** True only if this pass verified every supplied executable protection target. */
    boolean syncStrategyProtections(
        Long credentialId, QuantPosition position, BigDecimal initialPositionQuantity,
        List<ProtectionSignal> desiredSignals, BigDecimal firstRemaining,
        BigDecimal firstLocalExecuted, boolean live, boolean enforceExecutableSplit
    );

    /** Calculate the executable dual-leg half-profit fallback from the already-confirmed remaining target. */
    BigDecimal executableFirstProfitFallbackQuantity(Long credentialId, QuantPosition position,
        BigDecimal initialQuantity, BigDecimal accounted, BigDecimal left);

    boolean isHardStopWorking(Long credentialId, QuantPosition position);

    boolean isStrategyProtectionWorking(Long credentialId, QuantPosition position, String protectionType, boolean live);

    /** 清理并核实重复的活动硬止损；未确认唯一安全状态时返回 false。 */
    boolean reconcileDuplicateHardStops(Long credentialId, QuantPosition position, boolean live);

    boolean isSingleHardStopWorking(Long credentialId, QuantPosition position);

    boolean hasUnresolvedOrdersForStrategy(Long strategyId);

    boolean hasUnresolvedOrdersForInstances(Set<Long> instanceIds);

    boolean recoverDispatchBeforeStrategyStart(Long credentialId, String symbol);
    /** Read-only exchange proof for obsolete TESTNET native close-all intents, never sends an order. */
    default void recoverRetiredNativeWholeLegStops() { }


    boolean prepareEntryProtectionCleanup(Long credentialId, String symbol, boolean live);

    boolean prepareLocalExit(Long credentialId, QuantPosition position, String protectionType);

    boolean quiesceCycleProtections(Long credentialId, QuantPosition position);

    /** 仅撤销已绑定到精准双向持仓、方向和周期的本系统保护委托。 */
    boolean quiesceHedgeStopCloseProtections(Long credentialId, Long positionId, String cycleKey, String symbol, String positionSide);

    enum HedgeFirstProfitQuiescence { NONE, QUIESCED, PENDING }

    HedgeFirstProfitQuiescence quiesceHedgeFirstTakeProfit(Long credentialId, Long positionId, String cycleKey, String symbol, String positionSide);

    BigDecimal firstTakeProfitExecutedQuantity(Long credentialId, QuantPosition position);

    /** Verify already-accounted native TESTNET fills cover the exchange-normalized target exactly. */
    boolean provesRoundedNativeHedgeFirstTakeProfit(Long credentialId, QuantPosition position,
        LocalDateTime openedAt, BigDecimal initialQuantity, BigDecimal frozenTarget, BigDecimal accounted);

    boolean isFirstTakeProfitFilled(Long credentialId, QuantPosition position, BigDecimal initialQuantity);

    org.dromara.quant.protection.ProtectionOrderJournalService.ConfirmedProtectionFill confirmedFillSince(
        Long credentialId, QuantPosition position, LocalDateTime previousUpdatedAt, BigDecimal expectedQuantity
    );

    /** 补查同一周期已提交保护单的终态事实，再核验精确子单成交。 */
    org.dromara.quant.protection.ProtectionOrderJournalService.ConfirmedProtectionFill recoverConfirmedFillSince(
        Long credentialId, QuantPosition position, LocalDateTime previousUpdatedAt, BigDecimal expectedQuantity
    );

    /** 同周期硬止损已被明确拒绝且没有交易所订单身份。 */
    boolean hasRejectedHardStop(Long credentialId, Long positionId, String cycleKey);

    int confirmedStep(Long credentialId, QuantPosition position);

    int confirmedProtectionStep(Long credentialId, QuantPosition position, String protectionType);

    /** 查询指定方向是否仍存在活动的交易所保护单或旧版普通条件单；查询不完整时必须抛错。 */
    boolean hasActiveProtectionOrdersForPositionSide(Long credentialId, String symbol, String positionSide);

    /** Exceptional no-native-protection recovery must also block ordinary active orders of the same leg. */
    default boolean hasAnyActiveOrderForPositionSide(Long credentialId, String symbol, String positionSide) { return true; }

    boolean cancelActiveProtectionOrders(Long credentialId, Long positionId, boolean live);

    boolean cancelActiveProtectionOrders(Long credentialId, Long positionId, String cycleKey, boolean live);

    boolean cancelActiveProtectionOrdersForSymbol(Long credentialId, String symbol, boolean live);
}
