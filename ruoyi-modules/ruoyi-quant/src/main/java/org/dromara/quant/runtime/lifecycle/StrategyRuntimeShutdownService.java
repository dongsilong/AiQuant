package org.dromara.quant.runtime.lifecycle;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.execution.spi.StrategyRuntimeExecutionCapability;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.telemetry.StrategyRuntimeTelemetryService;
import org.dromara.quant.runtime.telemetry.StrategySlopeTelemetryHub;
import org.springframework.stereotype.Component;

/**
 * 负责关闭单个策略运行时并安全释放其订阅和租约资源。
 */
@Slf4j
@RequiredArgsConstructor
@Component
public class StrategyRuntimeShutdownService {
    private final StrategyRuntimeExecutionCapability executionService;
    private final StrategyRuntimeTelemetryService runtimeTelemetryService;
    private final StrategySlopeTelemetryHub slopeTelemetryHub;
    private final StrategyRuntimeLeaseService leaseService;

    public void closeRuntime(ActiveRuntime runtime) {
        if (runtime == null) {
            return;
        }
        executionService.releasePreparationForRuntime(runtime.credential.getId(), runtime.symbol.getSymbol(), runtime);
        java.util.concurrent.Future<?> protectionTask;
        java.util.concurrent.Future<?> exitTask;
        java.util.concurrent.Future<?> manualCloseTask;
        synchronized (runtime) {
            runtime.closed = true;
            if (runtimeTelemetryService.supports(runtime.plugin)) {
                slopeTelemetryHub.unregisterRuntime(runtime.strategy.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                    runtime.strategySymbol.getIntervalCode(), runtime.instance.getId());
            }
            protectionTask = runtime.protectionTask;
            exitTask = runtime.exitTask;
            manualCloseTask = runtime.manualCloseTask;
            if (runtime.subscription != null) {
                try {
                    runtime.subscription.close();
                } catch (Exception ignored) {
                }
                runtime.subscription = null;
            }
            if (runtime.entryMaSubscription != null) {
                try { runtime.entryMaSubscription.close(); } catch (Exception ignored) { }
                runtime.entryMaSubscription = null;
            }
            if (runtime.userSubscription != null) {
                try {
                    runtime.userSubscription.close();
                } catch (Exception ignored) {
                }
                runtime.userSubscription = null;
            }
        }
        // Drain in-flight protection/exit work without the market lock. Keep renewing the
        // lease while waiting so another node cannot take over a still-running task.
        boolean interrupted = false;
        if (protectionTask != null) {
            try {
                interrupted |= awaitTaskWithLeaseRenewal(runtime, protectionTask);
            } catch (java.util.concurrent.CancellationException ex) {
                log.error("保护任务被提前取消，暂不释放租约 instanceId={}", runtime.instance.getId());
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
        }
        if (exitTask != null) {
            try {
                interrupted |= awaitTaskWithLeaseRenewal(runtime, exitTask);
            } catch (java.util.concurrent.CancellationException ex) {
                log.error("平仓任务被提前取消，暂不释放租约 instanceId={}", runtime.instance.getId());
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
        }
        if (manualCloseTask != null) {
            try {
                interrupted |= awaitTaskWithLeaseRenewal(runtime, manualCloseTask);
            } catch (java.util.concurrent.CancellationException ex) {
                log.error("人工平仓任务被提前取消，暂不释放租约 instanceId={}", runtime.instance.getId());
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
        }
        boolean leaseLockAcquired = false;
        try {
            // Never block shutdown indefinitely behind a hung lease-renewal database call.
            leaseLockAcquired = runtime.leaseOperationLock.tryLock(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            interrupted = true;
        }
        if (!leaseLockAcquired) {
            runtime.updateLeaseSnapshot(null);
            log.error("策略运行租约操作仍在途，停止等待并保留租约直至自然过期 instanceId={} credentialId={} symbol={}",
                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        try {
            leaseService.release(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
        } finally {
            runtime.leaseOperationLock.unlock();
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Waits for a trading task while renewing the lease every three seconds. Interruption is
     * remembered but does not abandon an in-flight exchange side effect or release its lease.
     */
    private boolean awaitTaskWithLeaseRenewal(ActiveRuntime runtime, java.util.concurrent.Future<?> task) {
        boolean interrupted = false;
        for (;;) {
            try {
                task.get(3, java.util.concurrent.TimeUnit.SECONDS);
                return interrupted;
            } catch (java.util.concurrent.TimeoutException timeout) {
                if (!"PAPER".equalsIgnoreCase(runtime.credential.getRunMode())) {
                    boolean leaseLockAcquired = false;
                    try {
                        leaseLockAcquired = runtime.leaseOperationLock.tryLock(1, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        interrupted = true;
                    }
                    if (!leaseLockAcquired) {
                        runtime.updateLeaseSnapshot(null);
                        log.error("关闭运行时等待在途交易期间无法取得租约续期锁，继续等待交易结果且不释放租约 instanceId={} credentialId={} symbol={}",
                            runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                        continue;
                    }
                    try {
                        boolean renewed = leaseService.acquireOrRenew(runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), runtime.credential.getCredentialRuntimeVersion());
                        if (!renewed) {
                            runtime.updateLeaseSnapshot(null);
                            log.error("关闭运行时等待在途交易期间租约续期失败，保持关闭并禁止接管假设 instanceId={} credentialId={} symbol={}",
                                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                        }
                    } finally {
                        runtime.leaseOperationLock.unlock();
                    }
                }
            } catch (InterruptedException ex) {
                interrupted = true;
            } catch (java.util.concurrent.ExecutionException ex) {
                return interrupted;
            } catch (java.util.concurrent.CancellationException ex) {
                throw ex;
            }
        }
    }

}
