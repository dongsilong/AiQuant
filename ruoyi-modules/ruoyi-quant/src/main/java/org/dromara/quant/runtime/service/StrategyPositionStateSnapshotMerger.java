package org.dromara.quant.runtime.service;

import org.dromara.quant.runtime.domain.QuantStrategyPositionState;

import java.util.Objects;

/**
 * 合并重新读取的持仓状态与当前周期尚未落库的性能极值。
 *
 * <p>只合并同一持仓周期内的极值；最新持久化状态中的数量、待执行动作和恢复标记始终优先。</p>
 */
public final class StrategyPositionStateSnapshotMerger {
    private StrategyPositionStateSnapshotMerger() {
    }

    public static MergeResult merge(Long instanceId, QuantStrategyPositionState previous, QuantStrategyPositionState latest,
                             boolean extremaPersistencePending, boolean extremaPriceEventPending,
                             boolean maximumReturnRatePersistencePending) {
        if (latest == null) {
            throw new IllegalStateException("策略持仓状态行缺失，禁止按本地旧状态恢复: instanceId=" + instanceId);
        }

        boolean sameCycle = previous != null && previous.getPositionCycleKey() != null
            && previous.getPositionId() != null && Objects.equals(previous.getPositionCycleKey(), latest.getPositionCycleKey())
            && Objects.equals(previous.getPositionId(), latest.getPositionId()) && Objects.equals(previous.getDirection(), latest.getDirection())
            && !"CLOSED".equals(latest.getStatus()) && latest.getPositionQty() != null && latest.getPositionQty().signum() > 0;
        boolean nextExtremaPersistencePending = extremaPersistencePending;
        boolean nextExtremaPriceEventPending = extremaPriceEventPending;
        boolean nextMaximumReturnRatePersistencePending = maximumReturnRatePersistencePending;

        if (extremaPersistencePending && sameCycle) {
            if (previous.getHighestPriceSinceEntry() != null) {
                latest.setHighestPriceSinceEntry(latest.getHighestPriceSinceEntry() == null ? previous.getHighestPriceSinceEntry()
                    : latest.getHighestPriceSinceEntry().max(previous.getHighestPriceSinceEntry()));
            }
            if (previous.getLowestPriceSinceEntry() != null) {
                latest.setLowestPriceSinceEntry(latest.getLowestPriceSinceEntry() == null ? previous.getLowestPriceSinceEntry()
                    : latest.getLowestPriceSinceEntry().min(previous.getLowestPriceSinceEntry()));
            }
            // 加仓/部分成交可能改变成本和杠杆；旧阶梯只有在收益率口径相同时才能继承。
            if (previous.getHighestStep() != null && previous.getEntryPrice() != null && latest.getEntryPrice() != null
                && previous.getEntryPrice().compareTo(latest.getEntryPrice()) == 0
                && Objects.equals(previous.getFrozenLeverage(), latest.getFrozenLeverage())) {
                latest.setHighestStep(Math.max(previous.getHighestStep(), latest.getHighestStep() == null ? 0 : latest.getHighestStep()));
            }
        } else {
            nextExtremaPersistencePending = false;
            nextExtremaPriceEventPending = false;
        }

        if (sameCycle && previous.getMaximumReturnRate() != null) {
            latest.setMaximumReturnRate(latest.getMaximumReturnRate() == null ? previous.getMaximumReturnRate()
                : latest.getMaximumReturnRate().max(previous.getMaximumReturnRate()));
        } else if (!sameCycle) {
            nextMaximumReturnRatePersistencePending = false;
        }

        return new MergeResult(latest, nextExtremaPersistencePending, nextExtremaPriceEventPending,
            nextMaximumReturnRatePersistencePending);
    }

    public record MergeResult(QuantStrategyPositionState state, boolean extremaPersistencePending,
                       boolean extremaPriceEventPending, boolean maximumReturnRatePersistencePending) {
    }
}
