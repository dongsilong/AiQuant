package org.dromara.quant.strategy.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.strategy.domain.QuantStrategyAccount;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategyAccountMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.dromara.quant.runtime.StrategyRuntimeService;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.quant.util.QuantTransactionCallbacks;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 策略实例的生成与生命周期管理。
 */
@RequiredArgsConstructor
@Service
public class StrategyInstanceService {
    /**
     * 账户相关 Mapper。
     */
    private final QuantStrategyAccountMapper accountMapper;
    /**
     * 交易对 Mapper。
     */
    private final QuantStrategySymbolMapper symbolMapper;
    /**
     * 策略实例 Mapper。
     */
    private final QuantStrategyInstanceMapper instanceMapper;
    private final StrategyRuntimeService runtimeService;

    /**
     * 根据绑定关系生成或补齐运行实例。
     */
    @Transactional(rollbackFor = Exception.class)
    public void provision(Long strategyId) {
        List<QuantStrategyAccount> accounts =
            accountMapper.selectList(new LambdaQueryWrapper<QuantStrategyAccount>().eq(QuantStrategyAccount::getStrategyId, strategyId).eq(QuantStrategyAccount::getStatus, "0"));
        List<QuantStrategySymbol> symbols =
            symbolMapper.selectList(new LambdaQueryWrapper<QuantStrategySymbol>().eq(QuantStrategySymbol::getStrategyId, strategyId).eq(QuantStrategySymbol::getStatus, "0"));
        java.util.Set<String> activeBindings = new java.util.HashSet<>();
        for (QuantStrategyAccount account : accounts) {
            for (QuantStrategySymbol symbol : symbols) {
                activeBindings.add(bindingKey(symbol.getId(), account.getCredentialId()));
                QuantStrategyInstance instance = instanceMapper.selectOne(new LambdaQueryWrapper<QuantStrategyInstance>().eq(QuantStrategyInstance::getStrategySymbolId,
                    symbol.getId()).eq(QuantStrategyInstance::getCredentialId, account.getCredentialId()).eq(QuantStrategyInstance::getStrategyId, strategyId));
                if (instance == null) {
                    instance = new QuantStrategyInstance();
                    instance.setStrategyId(strategyId);
                    instance.setStrategySymbolId(symbol.getId());
                    instance.setCredentialId(account.getCredentialId());
                }
                instance.setStatus("RUNNING");
                instance.setLastError(null);
                if (instance.getId() == null) {
                    instanceMapper.insert(instance);
                } else {
                    instanceMapper.updateById(instance);
                }
            }
        }
        // 交易对或账户绑定被删除/停用后保留实例记录用于审计，但不得继续保持可运行状态。
        List<QuantStrategyInstance> instances = instanceMapper.selectList(new LambdaQueryWrapper<QuantStrategyInstance>().eq(QuantStrategyInstance::getStrategyId, strategyId));
        for (QuantStrategyInstance instance : instances) {
            if (!activeBindings.contains(bindingKey(instance.getStrategySymbolId(), instance.getCredentialId())) && !"STOPPED".equals(instance.getStatus())) {
                instance.setStatus("STOPPED");
                instance.setLastError("策略交易对或账户绑定已失效");
                instanceMapper.updateById(instance);
                QuantTransactionCallbacks.afterCommit(() -> runtimeService.invalidateInstance(instance.getId()));
            }
        }
    }

    private String bindingKey(Long strategySymbolId, Long credentialId) {
        return String.valueOf(strategySymbolId) + ':' + credentialId;
    }

    /**
     * 删除策略定义前拒绝仍有未平仓持仓、待确认执行或扩展恢复事实的实例。
     */
    public void assertNoOpenPositionFacts(Long strategyId, String pluginCode) {
        List<QuantStrategyInstance> instances = instanceMapper.selectList(
            new LambdaQueryWrapper<QuantStrategyInstance>().eq(QuantStrategyInstance::getStrategyId, strategyId));
        Set<Long> instanceIds = instances.stream().map(QuantStrategyInstance::getId)
            .filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        // 先同步关闭新信号入口，再检查持仓/执行事实，避免检查与删除之间产生新的开仓。
        for (Long instanceId : instanceIds) {
            runtimeService.invalidateInstance(instanceId);
        }
        if (runtimeService.hasUnresolvedPositionFacts(instanceIds, pluginCode, strategyId)) {
            throw new ServiceException("策略仍存在未平仓持仓或未决执行/恢复事实，禁止删除；请先完成平仓和恢复");
        }
    }

    /**
     * 启动单个策略实例。策略整体启用状态由上层服务校验。
     */
    public void assertBindingChangeSafe(Long strategyId, String pluginCode, Set<Long> strategySymbolIds) {
        if (strategySymbolIds.isEmpty()) return;
        List<QuantStrategyInstance> affected = instanceMapper.selectList(new LambdaQueryWrapper<QuantStrategyInstance>()
            .eq(QuantStrategyInstance::getStrategyId, strategyId)
            .in(QuantStrategyInstance::getStrategySymbolId, strategySymbolIds));
        if (affected.stream().anyMatch(instance -> "RUNNING".equals(instance.getStatus()))) {
            throw new ServiceException("请先停止受影响的策略实例，再修改绑定");
        }
        Set<Long> ids = affected.stream().map(QuantStrategyInstance::getId)
            .filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        for (Long id : ids) runtimeService.invalidateInstance(id);
        if (runtimeService.hasUnresolvedPositionFacts(ids, pluginCode)) {
            throw new ServiceException("受影响的策略绑定存在未平仓、未决执行或保护事实，禁止修改");
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void startInstance(Long strategyId, Long instanceId) {
        QuantStrategyInstance instance = instanceMapper.selectById(instanceId);
        if (instance == null || !strategyId.equals(instance.getStrategyId())) {
            throw new org.dromara.common.core.exception.ServiceException("策略实例不存在或不属于当前策略");
        }
        if (!"RUNNING".equals(instance.getStatus())) {
            instance.setStatus("RUNNING");
            if (instanceMapper.updateById(instance) != 1) {
                throw new org.dromara.common.core.exception.ServiceException("启动策略实例失败");
            }
        }
    }

    /**
     * 删除策略前先独立提交所有实例的停止状态，确保其他节点立即拒绝新开仓。
     * 即使后续因持仓或恢复事实拒绝删除，实例也必须保持 STOPPED。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public void stopForDeletion(Long strategyId) {
        List<QuantStrategyInstance> instances = instanceMapper.selectList(
            new LambdaQueryWrapper<QuantStrategyInstance>().eq(QuantStrategyInstance::getStrategyId, strategyId));
        for (QuantStrategyInstance instance : instances) {
            if (!"STOPPED".equals(instance.getStatus())) {
                instance.setStatus("STOPPED");
                if (instanceMapper.updateById(instance) != 1) {
                    throw new ServiceException("删除策略前停止实例失败");
                }
            }
            QuantTransactionCallbacks.afterCommit(() -> runtimeService.invalidateInstance(instance.getId()));
        }
    }

    /**
     * 停止单个策略实例，不影响同一策略下的其他实例。
     */
    @Transactional(rollbackFor = Exception.class)
    public void stopInstance(Long strategyId, Long instanceId) {
        QuantStrategyInstance instance = instanceMapper.selectById(instanceId);
        if (instance == null || !strategyId.equals(instance.getStrategyId())) {
            throw new org.dromara.common.core.exception.ServiceException("策略实例不存在或不属于当前策略");
        }
        if (!"STOPPED".equals(instance.getStatus())) {
            instance.setStatus("STOPPED");
            if (instanceMapper.updateById(instance) != 1) {
                throw new org.dromara.common.core.exception.ServiceException("停止策略实例失败");
            }
        }
        QuantTransactionCallbacks.afterCommit(() -> runtimeService.invalidateInstance(instanceId));
    }

    /**
     * 停止组件或订阅并释放资源。
     */
    @Transactional(rollbackFor = Exception.class)
    public void stop(Long strategyId) {
        List<QuantStrategyInstance> instances = instanceMapper.selectList(new LambdaQueryWrapper<QuantStrategyInstance>().eq(QuantStrategyInstance::getStrategyId, strategyId));
        for (QuantStrategyInstance instance : instances) {
            instance.setStatus("STOPPED");
            instanceMapper.updateById(instance);
            QuantTransactionCallbacks.afterCommit(() -> runtimeService.invalidateInstance(instance.getId()));
        }
    }
}
