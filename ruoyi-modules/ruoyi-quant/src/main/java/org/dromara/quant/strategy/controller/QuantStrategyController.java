package org.dromara.quant.strategy.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaMode;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.dromara.common.core.domain.PageResult;
import org.dromara.common.core.domain.R;
import org.dromara.common.mybatis.core.page.PageQuery;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.common.satoken.utils.LoginHelper;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.StrategyPreflightResult;
import org.dromara.quant.strategy.service.QuantStrategyService;
import org.dromara.quant.strategy.service.StrategyPluginVersionAuditService;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * QuantStrategyController 接口控制器。
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/quant/strategy")
public class QuantStrategyController {
    /**
     * 当前领域服务。
     */
    private final QuantStrategyService service;
    private final StrategyPluginVersionAuditService pluginVersionAuditService;

    /**
     * 查询列表数据。
     */
    @SaCheckPermission(value = {"quant:strategy:list", "quant:terminal:list"}, mode = SaMode.OR)
    @GetMapping("/list")
    public R<PageResult<QuantStrategy>> list(PageQuery pageQuery) {
        return R.ok(service.queryPage(pageQuery));
    }

    /**
     * 获取对应业务数据。
     */
    @SaCheckPermission("quant:strategy:query")
    @GetMapping("/{id}")
    public R<QuantStrategy> get(@NotNull @PathVariable Long id) {
        return R.ok(service.get(id));
    }

    /**
     * 新增策略。
     */
    @SaCheckPermission("quant:strategy:add")
    @PostMapping
    public R<QuantStrategy> add(@RequestBody QuantStrategy strategy) {
        return R.ok(service.insert(strategy));
    }

    /**
     * 修改策略。
     */
    @SaCheckPermission("quant:strategy:edit")
    @PutMapping
    public R<QuantStrategy> edit(@RequestBody QuantStrategy strategy) {
        return R.ok(service.update(strategy));
    }

    /**
     * 删除策略记录。
     */
    @SaCheckPermission("quant:strategy:remove")
    @DeleteMapping("/{ids}")
    public R<Void> remove(@PathVariable Long[] ids) {
        service.delete(List.of(ids));
        return R.ok();
    }

    /**
     * 启动组件或底层订阅。
     */
    @SaCheckPermission("quant:strategy:edit")
    @PostMapping("/{id}/start")
    public R<Boolean> start(@PathVariable Long id) {
        return R.ok(service.start(id));
    }

    /**
     * 停止组件或订阅并释放资源。
     */
    @SaCheckPermission("quant:strategy:edit")
    @PostMapping("/{id}/stop")
    public R<Boolean> stop(@PathVariable Long id) {
        return R.ok(service.stop(id));
    }

    /**
     * 启动单个策略实例。
     */
    @SaCheckPermission("quant:strategy:edit")
    @PostMapping("/{strategyId}/instances/{instanceId}/start")
    public R<Boolean> startInstance(@PathVariable Long strategyId, @PathVariable Long instanceId) {
        return R.ok(service.startInstance(strategyId, instanceId));
    }

    /**
     * 停止单个策略实例。
     */
    @SaCheckPermission("quant:strategy:edit")
    @PostMapping("/{strategyId}/instances/{instanceId}/stop")
    public R<Boolean> stopInstance(@PathVariable Long strategyId, @PathVariable Long instanceId) {
        return R.ok(service.stopInstance(strategyId, instanceId));
    }

    /**
     * 查询当前部署中缺失的插件版本及无法确认版本的未完成持仓。
     */
    @SaCheckPermission("quant:strategy:query")
    @GetMapping("/plugin-version/diagnostics")
    public R<List<String>> pluginVersionDiagnostics() {
        assertPluginVersionAuditAdmin();
        return R.ok(pluginVersionAuditService.auditMissingPluginVersions());
    }

    /**
     * 检查指定插件版本是否仍被策略定义或未完成持仓引用。
     */
    @SaCheckPermission("quant:strategy:query")
    @GetMapping("/plugin-version/{pluginCode}/{pluginVersion}/retirement-audit")
    public R<List<String>> pluginVersionRetirementAudit(@PathVariable String pluginCode, @PathVariable String pluginVersion) {
        assertPluginVersionAuditAdmin();
        return R.ok(pluginVersionAuditService.findRetirementBlockers(pluginCode, pluginVersion));
    }

    /**
     * 插件部署/退役前置门禁；存在未完成引用时返回失败，供发布流程调用。
     */
    @SaCheckPermission("quant:strategy:query")
    @PostMapping("/plugin-version/{pluginCode}/{pluginVersion}/retirement-check")
    public R<Boolean> assertPluginVersionCanRetire(@PathVariable String pluginCode, @PathVariable String pluginVersion) {
        assertPluginVersionAuditAdmin();
        pluginVersionAuditService.assertCanRetire(pluginCode, pluginVersion);
        return R.ok(true);
    }

    private void assertPluginVersionAuditAdmin() {
        if (!LoginHelper.isSuperAdmin(LoginHelper.getUserId())) {
            throw new ServiceException("仅超级管理员可执行全局插件版本审计");
        }
    }

    /**
     * 启动前检查账户、交易对和最终运行参数。
     */
    @SaCheckPermission("quant:strategy:query")
    @GetMapping("/{id}/preflight")
    public R<StrategyPreflightResult> preflight(@PathVariable Long id) {
        return R.ok(service.preflight(id));
    }
}
