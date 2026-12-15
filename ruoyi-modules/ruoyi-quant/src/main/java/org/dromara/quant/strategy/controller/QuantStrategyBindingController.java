package org.dromara.quant.strategy.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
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
import org.springframework.transaction.annotation.Transactional;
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
    private final org.dromara.quant.strategy.service.StrategySymbolAdmissionService symbolAdmissionService;
    private final org.dromara.quant.strategy.service.StrategySymbolBindingPersistenceService symbolBindingPersistenceService;

    private void checkStrategy(Long strategyId) {
        strategyService.checkAccess(strategyMapper.selectById(strategyId));
    }

    /**
     * 批量替换策略账户绑定，校验账户归属后一次提交。
     */
    @Transactional(rollbackFor = Exception.class)
    @SaCheckPermission("quant:strategy:edit")
    @PutMapping("/{strategyId}/accounts")
    public R<Void> replaceAccounts(@PathVariable Long strategyId, @RequestBody StrategyAccountBatchRequest request) {
        checkStrategy(strategyId);
        List<Long> ids = request == null || request.credentialIds() == null ? List.of() : request.credentialIds().stream().distinct().toList();
        Long userId = LoginHelper.getUserId();
        for (Long id : ids) {
            QuantCredential credential = credentialMapper.selectById(id);
            if (credential == null || (!LoginHelper.isSuperAdmin(userId) && !userId.equals(credential.getUserId()))) {
                throw new IllegalArgumentException("无权绑定该交易账户");
            }
        }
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

    private java.util.Map<Long, QuantSymbol> normalizeSymbolBindings(Long strategyId, QuantStrategy strategy,
                                                                         List<QuantStrategySymbol> items,
                                                                         List<QuantStrategySymbol> existing) {
        var incomingIds = new java.util.HashSet<Long>();
        var symbolsById = new java.util.HashMap<Long, QuantSymbol>();
        for (QuantStrategySymbol item : items) {
            if (item == null || item.getSymbolId() == null || !incomingIds.add(item.getSymbolId())) {
                throw new IllegalArgumentException("交易对配置为空或包含重复交易对");
            }
            QuantSymbol symbol = quantSymbolMapper.selectById(item.getSymbolId());
            if (symbol == null || !"0".equals(symbol.getStatus())) {
                throw new IllegalArgumentException("交易对不存在或不可交易: " + item.getSymbolId());
            }
            symbolsById.put(symbol.getId(), symbol);
            item.setStrategyId(strategyId);
            if (item.getIntervalCode() == null || item.getIntervalCode().isBlank()) item.setIntervalCode(strategy.getDefaultInterval());
            if (item.getOpenRatio() == null) item.setOpenRatio(strategy.getDefaultOpenRatio());
            if (item.getStopLossRatio() == null) item.setStopLossRatio(strategy.getDefaultStopLossRatio());
            if (item.getHardStopMarginLossRatio() == null) item.setHardStopMarginLossRatio(strategy.getHardStopMarginLossRatio());
            if (item.getLeverage() == null) item.setLeverage(strategy.getDefaultLeverage());
            if (item.getMarginMode() == null || item.getMarginMode().isBlank()) item.setMarginMode(strategy.getDefaultMarginMode());
            if (item.getParamsJson() == null || item.getParamsJson().isBlank()) item.setParamsJson(strategy.getParamsJson());
            if (item.getStatus() == null || item.getStatus().isBlank()) item.setStatus("0");
            QuantStrategySymbol old = existing.stream()
                .filter(existingItem -> java.util.Objects.equals(existingItem.getSymbolId(), item.getSymbolId()))
                .findFirst().orElse(null);
            if (item.getRuntimeEnabled() == null) {
                item.setRuntimeEnabled(old == null ? Boolean.TRUE : old.getRuntimeEnabled());
            }
        }
        return symbolsById;
    }

    private List<QuantCredential> resolveCredentials(List<Long> credentialIds) {
        Long userId = LoginHelper.getUserId();
        var credentials = new java.util.ArrayList<QuantCredential>();
        for (Long credentialId : credentialIds == null ? List.<Long>of() : credentialIds.stream().filter(java.util.Objects::nonNull).distinct().toList()) {
            QuantCredential credential = credentialMapper.selectById(credentialId);
            if (credential == null || (!LoginHelper.isSuperAdmin(userId) && !userId.equals(credential.getUserId()))) {
                throw new ServiceException("策略账户不存在或无权访问: " + credentialId);
            }
            credentials.add(credential);
        }
        return credentials;
    }

    /**
     * 添加/编辑交易对时执行只读准入校验，不保存配置也不修改交易所设置。
     */
    @SaCheckPermission("quant:strategy:edit")
    @PostMapping("/{strategyId}/symbols/preflight")
    public R<Void> preflightSymbols(@PathVariable Long strategyId, @RequestBody StrategySymbolAdmissionRequest request) {
        checkStrategy(strategyId);
        QuantStrategy strategy = strategyMapper.selectById(strategyId);
        if (strategy == null) {
            throw new IllegalArgumentException("策略不存在");
        }
        if ("1".equals(strategy.getStatus())) {
            throw new ServiceException("运行中的策略必须先停止，才能修改交易对配置");
        }
        List<QuantStrategySymbol> items = request == null || request.items() == null ? List.of() : request.items();
        var existing = symbolMapper.selectList(new LambdaQueryWrapper<QuantStrategySymbol>()
            .eq(QuantStrategySymbol::getStrategyId, strategyId));
        var symbolsById = normalizeSymbolBindings(strategyId, strategy, items, existing);
        List<Long> credentialIds = request == null || request.credentialIds() == null
            ? accountMapper.selectList(new LambdaQueryWrapper<QuantStrategyAccount>()
                .eq(QuantStrategyAccount::getStrategyId, strategyId).eq(QuantStrategyAccount::getStatus, "0"))
                .stream().map(QuantStrategyAccount::getCredentialId).toList()
            : request.credentialIds();
        symbolAdmissionService.validate(strategy, items, resolveCredentials(credentialIds), symbolsById);
        return R.ok();
    }

    /**
     * 批量保存交易对覆盖配置，空字段继承策略公共默认值。
     */
    @SaCheckPermission("quant:strategy:edit")
    @PutMapping("/{strategyId}/symbols")
    public R<Void> replaceSymbols(@PathVariable Long strategyId, @RequestBody StrategySymbolBatchRequest request) {
        checkStrategy(strategyId);
        QuantStrategy strategy = strategyMapper.selectById(strategyId);
        if (strategy == null) {
            throw new IllegalArgumentException("策略不存在");
        }
        if ("1".equals(strategy.getStatus())) {
            throw new ServiceException("运行中的策略必须先停止，才能修改交易对配置");
        }
        List<QuantStrategySymbol> items = request == null || request.items() == null ? List.of() : request.items();
        var existing = symbolMapper.selectList(new LambdaQueryWrapper<QuantStrategySymbol>()
            .eq(QuantStrategySymbol::getStrategyId, strategyId));
        var symbolsById = normalizeSymbolBindings(strategyId, strategy, items, existing);
        if (!items.isEmpty()) {
            var accountBindings = accountMapper.selectList(new LambdaQueryWrapper<QuantStrategyAccount>()
                .eq(QuantStrategyAccount::getStrategyId, strategyId).eq(QuantStrategyAccount::getStatus, "0"));
            List<Long> credentialIds = accountBindings.stream().map(QuantStrategyAccount::getCredentialId).toList();
            symbolAdmissionService.validate(strategy, items, resolveCredentials(credentialIds), symbolsById);
        }

        symbolBindingPersistenceService.replace(strategyId, items);
        // 配置保存仅执行只读准入校验；交易所杠杆/保证金模式由运行准备流程负责，不在编辑时修改。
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
    public R<Void> bindAccount(@PathVariable Long strategyId, @RequestBody QuantStrategyAccount entity) {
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
        accountMapper.insert(entity);
        return R.ok();
    }

    /**
     * 解除策略交易凭证绑定。
     */
    @SaCheckPermission("quant:strategy:edit")
    @DeleteMapping("/{strategyId}/accounts/{credentialId}")
    public R<Void> unbindAccount(@PathVariable Long strategyId, @PathVariable Long credentialId) {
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
        runtimeService.setStrategySymbolRuntimeEnabled(strategySymbolId, enabled);
        return R.ok();
    }

    /**
     * 绑定策略交易对。
     */
    @SaCheckPermission("quant:strategy:edit")
    @PostMapping("/{strategyId}/symbols")
    public R<Void> bindSymbol(@PathVariable Long strategyId, @RequestBody QuantStrategySymbol entity) {
        checkStrategy(strategyId);
        entity.setId(null);
        entity.setStrategyId(strategyId);
        if (entity.getStatus() == null) {
            entity.setStatus("0");
        }
        if (entity.getRuntimeEnabled() == null) entity.setRuntimeEnabled(Boolean.TRUE);
        symbolMapper.insert(entity);
        return R.ok();
    }

    /**
     * 解除策略交易对绑定。
     */
    @SaCheckPermission("quant:strategy:edit")
    @DeleteMapping("/{strategyId}/symbols/{symbolId}")
    public R<Void> unbindSymbol(@PathVariable Long strategyId, @PathVariable Long symbolId) {
        checkStrategy(strategyId);
        symbolMapper.delete(new LambdaQueryWrapper<QuantStrategySymbol>().eq(QuantStrategySymbol::getStrategyId, strategyId).eq(QuantStrategySymbol::getSymbolId, symbolId));
        return R.ok();
    }
}
