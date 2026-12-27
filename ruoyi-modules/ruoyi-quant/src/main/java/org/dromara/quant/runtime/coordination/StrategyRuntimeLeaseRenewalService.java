package org.dromara.quant.runtime.coordination;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.strategy.StrategyRuntimeExtensionCoordinator;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 独立续期活动策略 Runtime 的数据库租约并维护本地 epoch 快照。
 */
@Slf4j
@RequiredArgsConstructor
@Component
public class StrategyRuntimeLeaseRenewalService {
    private final StrategyRuntimeLeaseService leaseService;
    private final StrategyRuntimeExtensionCoordinator runtimeExtensionCoordinator;
    /** Dedicated executor prevents slow account renewals from serializing unrelated strategy leases. */
    private final ExecutorService leaseRenewalExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public void renew(Collection<ActiveRuntime> activeRuntimes) {
        runtimeExtensionCoordinator.renewActiveRuntimeLeases();
        for (ActiveRuntime runtime : activeRuntimes) {
            if (runtime == null || runtime.isClosed() || "PAPER".equalsIgnoreCase(runtime.credential.getRunMode())
                || !runtime.tryBeginLeaseRenewal()) {
                continue;
            }
            try {
                leaseRenewalExecutor.execute(() -> {
                    try {
                        StrategyRuntimeLeaseService.LeaseSnapshot snapshot = null;
                        runtime.leaseOperationLock.lock();
                        try {
                            if (!runtime.isClosed()) snapshot = leaseService.acquireOrRenewSnapshot(
                                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(),
                                runtime.credential.getCredentialRuntimeVersion());
                            synchronized (runtime) {
                                if (runtime.isClosed()) runtime.updateLeaseSnapshot(null);
                                else if (snapshot != null) runtime.updateLeaseSnapshot(snapshot);
                            }
                        } finally {
                            runtime.leaseOperationLock.unlock();
                        }
                        if (snapshot == null && !runtime.isClosed()) {
                            log.error("策略运行租约续期未能确认 epoch，缓存仅保持至原有效期 instanceId={} credentialId={} symbol={}",
                                runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol());
                        }
                    } catch (RuntimeException ex) {
                        log.error("策略运行租约续期异常，缓存仅保持至原有效期 instanceId={} credentialId={} symbol={}",
                            runtime.instance.getId(), runtime.credential.getId(), runtime.symbol.getSymbol(), ex);
                    } finally {
                        runtime.finishLeaseRenewal();
                    }
                });
            } catch (RuntimeException ex) {
                runtime.finishLeaseRenewal();
                log.error("策略运行租约续期任务无法提交，缓存仅保持至原有效期 instanceId={}", runtime.instance.getId(), ex);
            }
        }
    }

    public void close() {
        leaseRenewalExecutor.shutdownNow();
    }
}
