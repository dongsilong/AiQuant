package org.dromara.quant.runtime;

import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.strategy.*;

import java.util.*;

/** 在行情路径使用已核验的运行租约快照。 */
final class StrategyRuntimeLeaseSnapshots {
    private StrategyRuntimeLeaseSnapshots() {
    }

    /**
     * 处理实时事件前确认当前节点仍持有有效租约。
     */
    static void updateLeaseSnapshot(ActiveRuntime runtime, StrategyRuntimeLeaseService.LeaseSnapshot snapshot) {
        runtime.leaseSnapshot = snapshot;
    }

    static boolean isLeaseSnapshotValid(StrategyRuntimeLeaseService.LeaseSnapshot snapshot) {
        return snapshot != null && snapshot.epoch() > 0L && System.nanoTime() - snapshot.validUntilNanos() < 0L;
    }

    private static boolean hasValidLeaseSnapshot(ActiveRuntime runtime) {
        return isLeaseSnapshotValid(runtime.leaseSnapshot);
    }

    static boolean ensureEventLease(ActiveRuntime runtime) {
        // 行情回调只读取本地验证过的租约快照；最终派单仍实时核验数据库所有权。
        return "PAPER".equalsIgnoreCase(runtime.credential.getRunMode()) || hasValidLeaseSnapshot(runtime);
    }
}
