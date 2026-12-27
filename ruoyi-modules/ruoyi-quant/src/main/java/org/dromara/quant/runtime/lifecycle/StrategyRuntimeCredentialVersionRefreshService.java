package org.dromara.quant.runtime.lifecycle;

import org.dromara.quant.runtime.internal.ActiveRuntime;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.strategy.StrategyRuntimeExtensionCoordinator;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * 通过数据库 Runtime 版本变化兜底失效跨节点通知。
 */
@RequiredArgsConstructor
@Component
public class StrategyRuntimeCredentialVersionRefreshService {
    private final QuantCredentialMapper credentialMapper;
    private final StrategyRuntimeExtensionCoordinator runtimeExtensionCoordinator;

    public void refresh(Collection<ActiveRuntime> activeRuntimes, BiConsumer<Long, Boolean> lifecycleAction) {
        runtimeExtensionCoordinator.refreshCredentialVersions();
        Map<Long, Set<Long>> runtimeVersions = new HashMap<>();
        for (ActiveRuntime runtime : activeRuntimes) {
            if (runtime != null && !runtime.isClosed() && runtime.credential.getId() != null) {
                runtimeVersions.computeIfAbsent(runtime.credential.getId(), ignored -> new HashSet<>())
                    .add(runtime.credential.getCredentialRuntimeVersion());
            }
        }
        if (runtimeVersions.isEmpty()) {
            return;
        }
        List<QuantCredential> credentials = credentialMapper.selectList(new LambdaQueryWrapper<QuantCredential>()
            .select(QuantCredential::getId, QuantCredential::getCredentialRuntimeVersion, QuantCredential::getStatus)
            .in(QuantCredential::getId, runtimeVersions.keySet()));
        Map<Long, QuantCredential> latestById = new HashMap<>();
        credentials.forEach(credential -> latestById.put(credential.getId(), credential));
        runtimeVersions.forEach((credentialId, versions) -> {
            QuantCredential latest = latestById.get(credentialId);
            if (latest == null || !versions.contains(latest.getCredentialRuntimeVersion())) {
                lifecycleAction.accept(credentialId, latest != null && "1".equals(latest.getStatus()));
            }
        });
    }
}
