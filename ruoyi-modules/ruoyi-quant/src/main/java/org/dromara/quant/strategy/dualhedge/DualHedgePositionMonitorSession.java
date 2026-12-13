package org.dromara.quant.strategy.dualhedge;

import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.strategy.StrategyRuntimeInstanceContext;
import org.dromara.quant.strategy.hedge.service.DualHedgePositionExitMonitor;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 独立于 COMPUTE 租约的持仓行情监督会话；只允许生成平仓意图。
 */
@Slf4j
@Component
public final class DualHedgePositionMonitorSession {
    private final DualHedgeMarketDataSubscription marketDataSubscription;
    private final DualHedgePositionExitMonitor exitMonitor;

    public DualHedgePositionMonitorSession(DualHedgeMarketDataSubscription marketDataSubscription,
                                           DualHedgePositionExitMonitor exitMonitor) {
        this.marketDataSubscription = marketDataSubscription;
        this.exitMonitor = exitMonitor;
    }

    public boolean hasOpenPositions(Long instanceId) {
        return exitMonitor.hasOpenPositions(instanceId);
    }

    public boolean start(StrategyRuntimeInstanceContext context, String runMode, String symbol) {
        Objects.requireNonNull(context, "context");
        if (!exitMonitor.hasOpenPositions(context.instanceId())) {
            return false;
        }
        AtomicBoolean healthy = new AtomicBoolean();
        marketDataSubscription.subscribeSnapshots(context, runMode, symbol,
            snapshot -> {
                if (healthy.get()) {
                    try {
                        exitMonitor.onMarketSnapshot(context.instanceId(), snapshot);
                    } catch (RuntimeException ex) {
                        log.warn("双向策略实时持仓退出评估失败，保留原持仓事实 instanceId={} symbol={}",
                            context.instanceId(), snapshot.symbol(), ex);
                    }
                }
            }, healthy::set);
        return true;
    }
}
