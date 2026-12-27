package org.dromara.quant.strategy.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.common.core.utils.StreamUtils;
import org.dromara.common.core.domain.R;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.common.satoken.utils.LoginHelper;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.strategy.domain.*;
import org.dromara.quant.strategy.mapper.QuantStrategyAccountMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyUserMapper;
import org.dromara.quant.strategy.service.QuantStrategyService;
import org.dromara.quant.runtime.StrategyRuntimeService;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 策略与账户、交易对绑定管理。
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/quant/strategy")
public class QuantStrategyBindingController {
    /**
     * 账户相关 Mapper。
     */
    private final QuantStrategyAccountMapper accountMapper;
    /**
     * 交易对 Mapper。
     */
    private final QuantStrategySymbolMapper symbolMapper;
    /**
     * 交易凭证 Mapper。
     */
    private final QuantCredentialMapper credentialMapper;
    private final QuantStrategyMapper strategyMapper;
    private final QuantSymbolMapper quantSymbolMapper;
    private final QuantStrategyUserMapper userMapper;
    private final QuantStrategyService strategyService;
    private final StrategyRuntimeService runtimeService;
    private final TradeExecutionApplicationService executionService;

    private void checkStrategy(Long strategyId) {
        strategyService.checkAccess(strategyMapper.selectById(strategyId));
    }

    /**
     * 策略交易对配置提交后，异步准备已变更杠杆/保证金模式的账户交易对。
     */
    private void prepareTradingSettingsAfterCommit(Long strategyId, java.util.Set<Long> symbolIds) {
        if (symbolIds.isEmpty()) {
            return;
        }
        java.util.Set<Long> changedIds = java.util.Set.copyOf(symbolIds);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                QuantStrategy strategy = strategyMapper.selectById(strategyId);
                if (strategy == null) {
                    return;
                }
                var accounts = accountMapper.selectList(new LambdaQueryWrapper<QuantStrategyAccount>()
                    .eq(QuantStrategyAccount::getStrategyId, strategyId).eq(QuantStrategyAccount::getStatus, "0"));
                var symbols = symbolMapper.selectList(new LambdaQueryWrapper<QuantStrategySymbol>()
                    .eq(QuantStrategySymbol::getStrategyId, strategyId).eq(QuantStrategySymbol::getStatus, "0")
                    .in(QuantStrategySymbol::getSymbolId, changedIds));
                if (accounts.isEmpty() || symbols.isEmpty()) return;
                var credentialsById = StreamUtils.toIdentityMap(credentialMapper.selectByIds(
                    accounts.stream().map(QuantStrategyAccount::getCredentialId).distinct().toList()), QuantCredential::getId);
                var symbolsById = StreamUtils.toIdentityMap(quantSymbolMapper.selectByIds(
                    symbols.stream().map(QuantStrategySymbol::getSymbolId).distinct().toList()), QuantSymbol::getId);
                for (QuantStrategyAccount account : accounts) {
                    QuantCredential credential = credentialsById.get(account.getCredentialId());
                    if (credential == null || !"0".equals(credential.getStatus())) {
                        continue;
                    }
                    String expectedConnectionStatus = "PAPER".equalsIgnoreCase(credential.getRunMode()) ? "PAPER" : "NORMAL";
                    if (!expectedConnectionStatus.equalsIgnoreCase(credential.getConnectionStatus() == null ? "" : credential.getConnectionStatus())) {
                        continue;
                    }
                    for (QuantStrategySymbol binding : symbols) {
                        if (Boolean.FALSE.equals(binding.getRuntimeEnabled())) {
                            continue;
                        }
                        QuantSymbol symbol = symbolsById.get(binding.getSymbolId());
                        if (symbol == null || !"0".equals(symbol.getStatus())) {
                            continue;
                        }
                        Integer leverage = binding.getLeverage() == null ? strategy.getDefaultLeverage() : binding.getLeverage();
                        String marginMode = binding.getMarginMode() == null || binding.getMarginMode().isBlank()
                            ? strategy.getDefaultMarginMode() : binding.getMarginMode();
                        if (leverage == null || leverage < 1 || marginMode == null || marginMode.isBlank()) {
                            continue;
                        }
                        Long credentialId = account.getCredentialId();
                        String symbolCode = symbol.getSymbol();
                        int targetLeverage = leverage;
                        String targetMarginMode = marginMode;
                        Thread.ofVirtual().name("quant-strategy-config-preparation").start(
                            () -> {
                                if (!strategyService.hasOtherEnabledBinding(strategyId, credentialId, binding.getSymbolId())) {
                                    executionService.prepareOpenForRuntime(credentialId, symbolCode, targetLeverage, targetMarginMode);
                                }
                            });
                    }
                }
            }
        });
    }

    /**
     * 批量替换策略账户绑定，校验账户归属后一次提交。
     */
    @Transactional(rollbackFor = Exception.class)
    @SaCheckPermission("quant:strategy:edit")
    @PutMapping("/{strategyId}/accounts")
    public R<Void> replaceAccounts(@PathVariable Long strategyId, @RequestBody StrategyAccountBatchRequest request) {
        strategyService.lockConfiguration();
        checkStrategy(strategyId);
        List<Long> ids = request == null || request.credentialIds() == null ? List.of() : request.credentialIds().stream().distinct().toList();
        Long userId = LoginHelper.getUserId();
        java.util.Map<Long, QuantCredential> credentialsById = ids.isEmpty() ? java.util.Map.of()
            : StreamUtils.toIdentityMap(credentialMapper.selectByIds(ids), QuantCredential::getId);
        for (Long id : ids) {
            QuantCredential credential = credentialsById.get(id);
            if (credential == null || (!LoginHelper.isSuperAdmin(userId) && !userId.equals(credential.getUserId()))) {
                throw new IllegalArgumentException("无权绑定该交易账户");
            }
        }
        strategyService.assertNoConflictsIfEnabled(strategyId, ids, strategyService.activeSymbolIds(strategyId));
        accountMapper.delete(new LambdaQueryWrapper<QuantStrategyAccount>().eq(QuantStrategyAccount::getStrategyId, strategyId));
        for (Long id : ids) {
            QuantStrategyAccount item = new QuantStrategyAccount();
            item.setStrategyId(strategyId);
            item.setCredentialId(id);
            item.setStatus("0");
            accountMapper.insert(item);
        }
        return R.ok();
    }

    /**
     * 查询策略绑定的用户列表。
     */
    @SaCheckPermission("quant:strategy:edit")
    @GetMapping("/{strategyId}/users")
    public R<List<QuantStrategyUser>> users(@PathVariable Long strategyId) {
        checkStrategy(strategyId);
        return R.ok(userMapper.selectList(new LambdaQueryWrapper<QuantStrategyUser>().eq(QuantStrategyUser::getStrategyId, strategyId)));
    }

    /**
     * 整体替换策略的用户绑定关系。
     */
    @Transactional(rollbackFor = Exception.class)
    @SaCheckPermission("quant:strategy:edit")
    @PutMapping("/{strategyId}/users")
    public R<Void> replaceUsers(@PathVariable Long strategyId, @RequestBody StrategyUserBatchRequest request) {
        checkStrategy(strategyId);
        List<Long> ids = request == null || request.userIds() == null ? List.of() : request.userIds().stream().distinct().toList();
        userMapper.delete(new LambdaQueryWrapper<QuantStrategyUser>().eq(QuantStrategyUser::getStrategyId, strategyId));
        for (Long userId : ids) {
            QuantStrategyUser item = new QuantStrategyUser();
            item.setStrategyId(strategyId);
            item.setUserId(userId);
            item.setStatus("0");
            userMapper.insert(item);
        }
        return R.ok();
    }

    /**
     * 批量保存交易对覆盖配置，空字段继承策略公共默认值。
     */
    @Transactional(rollbackFor = Exception.class)
    @SaCheckPermission("quant:strategy:edit")
    @PutMapping("/{strategyId}/symbols")
    public R<Void> replaceSymbols(@PathVariable Long strategyId, @RequestBody StrategySymbolBatchRequest request) {
        strategyService.lockConfiguration();
        checkStrategy(strategyId);
        QuantStrategy strategy = strategyMapper.selectById(strategyId);
        if (strategy == null) {
            throw new IllegalArgumentException("策略不存在");
        }
        if ("1".equals(strategy.getStatus())) {
            throw new ServiceException("运行中的策略必须先停止，才能修改交易对配置");
        }
        List<QuantStrategySymbol> items = request == null || request.items() == null ? List.of() : request.items();
        var changedTradingSymbols = new java.util.HashSet<Long>();
        var existing = symbolMapper.selectList(new LambdaQueryWrapper<QuantStrategySymbol>().eq(QuantStrategySymbol::getStrategyId, strategyId));
        var incomingIds = items.stream().map(QuantStrategySymbol::getSymbolId).filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet());
        var removedBindings = existing.stream().filter(old -> !incomingIds.contains(old.getSymbolId()))
            .map(QuantStrategySymbol::getId).collect(java.util.stream.Collectors.toSet());
        strategyService.assertBindingChangeSafe(strategy, removedBindings);
        for (QuantStrategySymbol old : existing) {
            if (!incomingIds.contains(old.getSymbolId())) {
                symbolMapper.deleteById(old.getId());
            }
        }
        var existingBySymbol = StreamUtils.toIdentityMap(existing, QuantStrategySymbol::getSymbolId);
        java.util.Map<Long, QuantSymbol> symbolsById = incomingIds.isEmpty() ? java.util.Map.of()
            : StreamUtils.toIdentityMap(quantSymbolMapper.selectByIds(incomingIds), QuantSymbol::getId);
        for (QuantStrategySymbol item : items) {
            QuantSymbol symbol = symbolsById.get(item.getSymbolId());
            if (symbol == null || !"0".equals(symbol.getStatus())) {
                throw new IllegalArgumentException("交易对不存在或不可交易: " + item.getSymbolId());
            }
            item.setStrategyId(strategyId);
            if (item.getIntervalCode() == null || item.getIntervalCode().isBlank()) {
                item.setIntervalCode(strategy.getDefaultInterval());
            }
            strategyService.validatePluginInterval(strategy, item.getIntervalCode());
            if (item.getOpenRatio() == null) {
                item.setOpenRatio(strategy.getDefaultOpenRatio());
            }
            if (item.getStopLossRatio() == null) {
                item.setStopLossRatio(strategy.getDefaultStopLossRatio());
            }
            if (item.getHardStopMarginLossRatio() == null) {
                item.setHardStopMarginLossRatio(strategy.getHardStopMarginLossRatio());
            }
            if (item.getLeverage() == null) {
                item.setLeverage(strategy.getDefaultLeverage());
            }
            if (item.getMarginMode() == null || item.getMarginMode().isBlank()) {
                item.setMarginMode(strategy.getDefaultMarginMode());
            }
            if (item.getParamsJson() == null || item.getParamsJson().isBlank()) {
                item.setParamsJson(strategy.getParamsJson());
            }
            if (item.getStatus() == null || item.getStatus().isBlank()) {
                item.setStatus("0");
            }
            QuantStrategySymbol old = existingBySymbol.get(item.getSymbolId());
            // 编辑其他交易对参数时，未提交运行开关就保留原值，避免意外恢复已暂停的交易对。
            if (item.getRuntimeEnabled() == null) item.setRuntimeEnabled(old == null ? Boolean.TRUE : old.getRuntimeEnabled());
            if ("0".equals(item.getStatus()) && !Boolean.FALSE.equals(item.getRuntimeEnabled())
                && (old == null || !java.util.Objects.equals(old.getLeverage(), item.getLeverage())
                    || !java.util.Objects.equals(old.getMarginMode(), item.getMarginMode()))) {
                changedTradingSymbols.add(item.getSymbolId());
            }
            strategyService.validateBindingConfig(strategy, item);
            if (old != null && !java.util.Objects.equals(old.getIntervalCode(), item.getIntervalCode())) {
                strategyService.assertBindingChangeSafe(strategy, java.util.Set.of(old.getId()));
            }
            if (old == null) {
                item.setId(null);
                symbolMapper.insert(item);
            } else {
                item.setId(old.getId());
                symbolMapper.updateById(item);
            }
        }
        prepareTradingSettingsAfterCommit(strategyId, changedTradingSymbols);
        return R.ok();
    }

    /**
     * 查询策略账户绑定。
     */
    @SaCheckPermission("quant:strategy:list")
    @GetMapping("/{strategyId}/accounts")
    public R<List<QuantStrategyAccount>> accounts(@PathVariable Long strategyId) {
        checkStrategy(strategyId);
        return R.ok(accountMapper.selectList(new LambdaQueryWrapper<QuantStrategyAccount>().eq(QuantStrategyAccount::getStrategyId, strategyId)));
    }

    /**
     * 绑定策略交易凭证。
     */
    @SaCheckPermission("quant:strategy:edit")
    @PostMapping("/{strategyId}/accounts")
    @Transactional(rollbackFor = Exception.class)
    public R<Void> bindAccount(@PathVariable Long strategyId, @RequestBody QuantStrategyAccount entity) {
        strategyService.lockConfiguration();
        checkStrategy(strategyId);
        QuantCredential credential = credentialMapper.selectById(entity.getCredentialId());
        Long userId = LoginHelper.getUserId();
        if (credential == null || (!LoginHelper.isSuperAdmin(userId) && !userId.equals(credential.getUserId()))) {
            throw new IllegalArgumentException("无权绑定该交易账户");
        }
        entity.setId(null);
        entity.setStrategyId(strategyId);
        if (entity.getStatus() == null) {
            entity.setStatus("0");
        }
        if ("0".equals(entity.getStatus())) strategyService.assertNoConflictsIfEnabled(strategyId,
            List.of(entity.getCredentialId()), strategyService.activeSymbolIds(strategyId));
        accountMapper.insert(entity);
        return R.ok();
    }

    /**
     * 解除策略交易凭证绑定。
     */
    @SaCheckPermission("quant:strategy:edit")
    @DeleteMapping("/{strategyId}/accounts/{credentialId}")
    @Transactional(rollbackFor = Exception.class)
    public R<Void> unbindAccount(@PathVariable Long strategyId, @PathVariable Long credentialId) {
        strategyService.lockConfiguration();
        checkStrategy(strategyId);
        accountMapper.delete(new LambdaQueryWrapper<QuantStrategyAccount>().eq(QuantStrategyAccount::getStrategyId, strategyId).eq(QuantStrategyAccount::getCredentialId,
            credentialId));
        return R.ok();
    }

    /**
     * 查询策略交易对绑定。
     */
    @SaCheckPermission("quant:strategy:list")
    @GetMapping("/{strategyId}/symbols")
    public R<List<QuantStrategySymbol>> symbols(@PathVariable Long strategyId) {
        checkStrategy(strategyId);
        return R.ok(symbolMapper.selectList(new LambdaQueryWrapper<QuantStrategySymbol>().eq(QuantStrategySymbol::getStrategyId, strategyId)));
    }

    /**
     * 单独暂停或恢复某个策略交易对，不改变策略整体状态和绑定有效性。
     * 暂停操作会等待该实例正在进行的开仓决策/派单临界区完成后再返回。
     */
    @SaCheckPermission("quant:strategy:edit")
    @PostMapping("/{strategyId}/symbols/{strategySymbolId}/runtime")
    public R<Void> setSymbolRuntimeEnabled(@PathVariable Long strategyId,
                                           @PathVariable Long strategySymbolId,
                                           @RequestParam boolean enabled) {
        checkStrategy(strategyId);
        QuantStrategySymbol binding = symbolMapper.selectById(strategySymbolId);
        if (binding == null || !strategyId.equals(binding.getStrategyId())) {
            throw new ServiceException("策略交易对绑定不存在或不属于当前策略");
        }
        if (enabled && "0".equals(binding.getStatus())) strategyService.assertNoConflictsIfEnabled(strategyId,
            strategyService.activeCredentialIds(strategyId), List.of(binding.getSymbolId()));
        runtimeService.setStrategySymbolRuntimeEnabled(strategySymbolId, enabled);
        return R.ok();
    }

    /**
     * 绑定策略交易对。
     */
    @SaCheckPermission("quant:strategy:edit")
    @PostMapping("/{strategyId}/symbols")
    @Transactional(rollbackFor = Exception.class)
    public R<Void> bindSymbol(@PathVariable Long strategyId, @RequestBody QuantStrategySymbol entity) {
        strategyService.lockConfiguration();
        checkStrategy(strategyId);
        QuantStrategy strategy = strategyMapper.selectById(strategyId);
        if (entity.getIntervalCode() == null || entity.getIntervalCode().isBlank()) {
            entity.setIntervalCode(strategy.getDefaultInterval());
        }
        strategyService.validatePluginInterval(strategy, entity.getIntervalCode());
        strategyService.validateBindingConfig(strategy, entity);
        entity.setId(null);
        entity.setStrategyId(strategyId);
        if (entity.getStatus() == null) {
            entity.setStatus("0");
        }
        if (entity.getRuntimeEnabled() == null) entity.setRuntimeEnabled(Boolean.TRUE);
        if ("0".equals(entity.getStatus())) strategyService.assertNoConflictsIfEnabled(strategyId,
            strategyService.activeCredentialIds(strategyId), List.of(entity.getSymbolId()));
        symbolMapper.insert(entity);
        return R.ok();
    }

    /**
     * 解除策略交易对绑定。
     */
    @SaCheckPermission("quant:strategy:edit")
    @Transactional(rollbackFor = Exception.class)
    @DeleteMapping("/{strategyId}/symbols/{symbolId}")
    public R<Void> unbindSymbol(@PathVariable Long strategyId, @PathVariable Long symbolId) {
        strategyService.lockConfiguration();
        checkStrategy(strategyId);
        QuantStrategy strategy = strategyMapper.selectById(strategyId);
        var bindingIds = symbolMapper.selectList(new LambdaQueryWrapper<QuantStrategySymbol>()
            .eq(QuantStrategySymbol::getStrategyId, strategyId).eq(QuantStrategySymbol::getSymbolId, symbolId))
            .stream().map(QuantStrategySymbol::getId).collect(java.util.stream.Collectors.toSet());
        strategyService.assertBindingChangeSafe(strategy, bindingIds);
        symbolMapper.delete(new LambdaQueryWrapper<QuantStrategySymbol>().eq(QuantStrategySymbol::getStrategyId, strategyId).eq(QuantStrategySymbol::getSymbolId, symbolId));
        return R.ok();
    }
}
