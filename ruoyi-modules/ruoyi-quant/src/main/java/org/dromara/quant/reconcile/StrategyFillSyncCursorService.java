package org.dromara.quant.reconcile;

import lombok.RequiredArgsConstructor;
import org.dromara.quant.reconcile.mapper.StrategyFillSyncCursorMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/** Advances complete fill-history intervals monotonically across concurrent reconciliation nodes. */
@Service
@RequiredArgsConstructor
public class StrategyFillSyncCursorService {
    private final StrategyFillSyncCursorMapper mapper;

    /** 调用方必须与完整补采成交的落库共用事务，修复失败时一起回滚。 */
    public void repairFutureAfterCollection(Long credentialId, String symbol, LocalDateTime expected,
                                            LocalDateTime completeFrom, LocalDateTime completeTo) {
        if (expected == null || completeFrom == null || completeTo == null || !completeFrom.isBefore(completeTo)
            || !expected.isAfter(completeTo)
            || mapper.repairFuture(credentialId, symbol, expected, completeFrom, completeTo) != 1) {
            throw new IllegalStateException("未来成交游标已被并发修改或补采区间无效，拒绝覆盖");
        }
    }

    /** 只有目标时间落在连续完整采集区间内，才可证明成交历史完整。 */
    public boolean isCompleteThrough(Long credentialId, String symbol, LocalDateTime requiredThrough) {
        if (credentialId == null || credentialId <= 0 || symbol == null || symbol.isBlank() || requiredThrough == null) {
            throw new IllegalArgumentException("成交历史完整性核验缺少账户、交易对或目标时间");
        }
        String normalizedSymbol = symbol.trim().toUpperCase(java.util.Locale.ROOT);
        LocalDateTime from = mapper.selectLastCompleteFrom(credentialId, normalizedSymbol);
        LocalDateTime to = mapper.selectLastCompleteTo(credentialId, normalizedSymbol);
        return from != null && to != null && !requiredThrough.isBefore(from) && !requiredThrough.isAfter(to);
    }

    /** 只允许重叠或首尾连续的完整区间向后扩展；存在缺口时失败关闭。 */
    public void advanceInterval(Long credentialId, String symbol, LocalDateTime completeFrom, LocalDateTime completeTo) {
        if (credentialId == null || credentialId <= 0 || symbol == null || symbol.isBlank()
            || completeFrom == null || completeTo == null || !completeFrom.isBefore(completeTo)) {
            throw new IllegalArgumentException("成交历史游标推进缺少有效的连续采集区间");
        }
        String normalizedSymbol = symbol.trim().toUpperCase(java.util.Locale.ROOT);
        if (mapper.advanceIfContinuous(credentialId, normalizedSymbol, completeFrom, completeTo) > 0) {
            return;
        }
        LocalDateTime currentTo = mapper.selectLastCompleteTo(credentialId, normalizedSymbol);
        if (currentTo != null && !currentTo.isBefore(completeTo)) {
            return;
        }
        if (currentTo == null) {
            try {
                if (mapper.insertCursor(credentialId, normalizedSymbol, completeFrom, completeTo) == 1) {
                    return;
                }
            } catch (DuplicateKeyException concurrentInsert) {
                // Another reconciler created the interval; continue with a guarded contiguous update.
            }
        }
        if (mapper.advanceIfContinuous(credentialId, normalizedSymbol, completeFrom, completeTo) > 0) {
            return;
        }
        currentTo = mapper.selectLastCompleteTo(credentialId, normalizedSymbol);
        if (currentTo == null || currentTo.isBefore(completeTo)) {
            throw new IllegalStateException("成交历史采集区间与已保存游标不连续，拒绝推进: credentialId="
                + credentialId + ", symbol=" + normalizedSymbol);
        }
    }
}
