package org.dromara.quant.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaMode;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import org.dromara.common.core.domain.PageResult;
import org.dromara.common.core.domain.R;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.common.mybatis.core.page.PageQuery;
import org.dromara.common.satoken.utils.LoginHelper;
import org.dromara.quant.account.mapper.QuantTradeMapper;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.notification.domain.QuantNotification;
import org.dromara.quant.notification.mapper.QuantNotificationMapper;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.coordination.mapper.StrategyRuntimeLeaseMapper;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.dromara.quant.strategy.service.QuantStrategyService;
import org.dromara.quant.strategy.StrategyPlugin;
import org.dromara.quant.strategy.StrategyPluginRegistry;
import org.dromara.quant.strategy.spi.StrategyPositionPerformancePolicy;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;

/**
 * 提供量化运行概况及策略实例等管理查询接口。
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/quant")
public class QuantAdminController {
    private final QuantCredentialMapper credentialMapper;
    private final QuantProperties quantProperties;
    private final QuantSymbolMapper symbolMapper;
    private final QuantStrategyMapper strategyMapper;
    private final QuantStrategySymbolMapper strategySymbolMapper;
    private final QuantStrategyInstanceMapper instanceMapper;
    private final QuantStrategyPositionStateMapper positionStateMapper;
    private final QuantPositionMapper positionMapper;
    private final QuantOrderMapper orderMapper;
    private final QuantTradeMapper tradeMapper;
    private final QuantExecutionRecordMapper executionMapper;
    private final QuantNotificationMapper notificationMapper;
    private final QuantStrategyService strategyService;
    private final StrategyRuntimeLeaseMapper runtimeLeaseMapper;
    private final StrategyPluginRegistry pluginRegistry;

    private static Map<String, Object> map() {
        return new LinkedHashMap<>();
    }

    private static String directionLabel(String direction) {
        if ("LONG".equalsIgnoreCase(direction)) {
            return "做多";
        }
        if ("SHORT".equalsIgnoreCase(direction)) {
            return "做空";
        }
        return direction == null || direction.isBlank() ? "-" : direction;
    }

    private static String positionStatusLabel(String status) {
        if ("OPEN".equalsIgnoreCase(status)) {
            return "持仓中";
        }
        if ("OPEN_PENDING".equalsIgnoreCase(status)) {
            return "开仓中";
        }
        if ("EXIT_PENDING".equalsIgnoreCase(status)) {
            return "平仓中";
        }
        if ("CLOSED".equalsIgnoreCase(status)) {
            return "已平仓";
        }
        return status == null || status.isBlank() ? "-" : status;
    }

    /**
     * 汇总当前量化模块的运行概况。
     */
    @SaCheckPermission(value = {"quant:dashboard:list", "quant:terminal:list"}, mode = SaMode.OR)
    @GetMapping("/dashboard/overview")
    public R<Map<String, Object>> overview() {
        List<Long> credentialIds = accessibleCredentialIds();
        Map<String, Object> result = map();
        result.put("credentialCount", credentialIds.size());
        result.put("positionCount", credentialIds.isEmpty() ? 0L :
            positionMapper.selectCount(new LambdaQueryWrapper<org.dromara.quant.position.domain.QuantPosition>().in(org.dromara.quant.position.domain.QuantPosition::getCredentialId, credentialIds).ne(org.dromara.quant.position.domain.QuantPosition::getQuantity, java.math.BigDecimal.ZERO)));
        result.put("orderCount", credentialIds.isEmpty() ? 0L :
            orderMapper.selectCount(new LambdaQueryWrapper<org.dromara.quant.order.domain.QuantOrder>().in(org.dromara.quant.order.domain.QuantOrder::getCredentialId,
                credentialIds)));
        result.put("tradeCount", credentialIds.isEmpty() ? 0L :
            tradeMapper.selectCount(new LambdaQueryWrapper<org.dromara.quant.account.domain.QuantTrade>().in(org.dromara.quant.account.domain.QuantTrade::getCredentialId,
                credentialIds)));
        result.put("runningInstanceCount", credentialIds.isEmpty() ? 0L :
            instanceMapper.selectCount(new LambdaQueryWrapper<QuantStrategyInstance>().in(QuantStrategyInstance::getCredentialId, credentialIds).in(QuantStrategyInstance::getStatus, List.of("RUNNING", "STARTED"))));
        result.put("unknownExecutionCount", credentialIds.isEmpty() ? 0L :
            executionMapper.selectCount(new LambdaQueryWrapper<QuantExecutionRecord>().in(QuantExecutionRecord::getCredentialId, credentialIds).eq(QuantExecutionRecord::getExecutionStatus, "UNKNOWN")));
        result.put("pendingNotificationCount", credentialIds.isEmpty() ? 0L :
            notificationMapper.selectCount(new LambdaQueryWrapper<QuantNotification>().in(QuantNotification::getCredentialId, credentialIds).in(QuantNotification::getStatus,
                List.of("PENDING", "RETRY"))));
        return R.ok(result);
    }

    /**
     * 按账户和状态分页查询策略实例。
     */
    @SaCheckPermission("quant:strategy:list")
    @GetMapping("/strategy/instances")
    public R<PageResult<Map<String, Object>>> strategyInstances(PageQuery query, @RequestParam(required = false) Long credentialId, @RequestParam(required = false) String status) {
        List<Long> ids = scopedIds(credentialId);
        if (ids.isEmpty()) {
            return R.ok(emptyPage());
        }
        List<Long> strategyIds = strategyService.accessibleStrategyIds();
        if (strategyIds != null && strategyIds.isEmpty()) {
            return R.ok(emptyPage());
        }
        LambdaQueryWrapper<QuantStrategySymbol> symbolQuery = new LambdaQueryWrapper<QuantStrategySymbol>()
            .select(QuantStrategySymbol::getId).eq(QuantStrategySymbol::getStatus, "0");
        symbolQuery.in(strategyIds != null, QuantStrategySymbol::getStrategyId, strategyIds);
        List<Long> activeStrategySymbolIds = strategySymbolMapper.selectList(symbolQuery).stream().map(QuantStrategySymbol::getId).toList();
        if (activeStrategySymbolIds.isEmpty()) {
            return R.ok(emptyPage());
        }
        Page<QuantStrategyInstance> page = instanceMapper.selectPage(query.build(), new LambdaQueryWrapper<QuantStrategyInstance>().in(QuantStrategyInstance::getCredentialId,
            ids).in(strategyIds != null, QuantStrategyInstance::getStrategyId, strategyIds).in(QuantStrategyInstance::getStrategySymbolId, activeStrategySymbolIds).eq(status != null && !status.isBlank(), QuantStrategyInstance::getStatus, status).orderByDesc(QuantStrategyInstance::getStrategyId, QuantStrategyInstance::getCredentialId, QuantStrategyInstance::getStatus, QuantStrategyInstance::getStrategySymbolId, QuantStrategyInstance::getLastSignalAt, QuantStrategyInstance::getId));
        Map<Long, QuantCredential> credentials = credentials(page.getRecords().stream().map(QuantStrategyInstance::getCredentialId).distinct().toList());
        Map<Long, QuantStrategy> strategies = strategies(page.getRecords().stream().map(QuantStrategyInstance::getStrategyId).distinct().toList());
        Map<Long, QuantStrategySymbol> strategySymbols = strategySymbols(page.getRecords().stream().map(QuantStrategyInstance::getStrategySymbolId).distinct().toList());
        Map<Long, QuantSymbol> symbols = symbols(strategySymbols.values().stream().map(QuantStrategySymbol::getSymbolId).distinct().toList());
        List<Long> eligibleRuntimeIds = page.getRecords().stream()
            .filter(item -> "RUNNING".equals(item.getStatus()))
            .filter(item -> {
                QuantStrategy strategy = strategies.get(item.getStrategyId());
                return strategy != null && "1".equals(strategy.getStatus());
            })
            .map(QuantStrategyInstance::getId).distinct().toList();
        Set<Long> activeRuntimeIds = eligibleRuntimeIds.isEmpty() ? Set.of()
            : new HashSet<>(runtimeLeaseMapper.findActiveInstanceIds(eligibleRuntimeIds));
        List<Map<String, Object>> rows = page.getRecords().stream().map(item -> {
            Map<String, Object> row = map();
            row.put("id", item.getId());
            row.put("strategyId", item.getStrategyId());
            row.put("strategyName", strategies.get(item.getStrategyId()) == null ? null : strategies.get(item.getStrategyId()).getStrategyName());
            row.put("credentialId", item.getCredentialId());
            row.put("accountName", credentials.get(item.getCredentialId()) == null ? null : credentials.get(item.getCredentialId()).getAccountName());
            row.put("strategySymbolId", item.getStrategySymbolId());
            QuantStrategySymbol binding = strategySymbols.get(item.getStrategySymbolId());
            row.put("symbol", binding == null || symbols.get(binding.getSymbolId()) == null ? null : symbols.get(binding.getSymbolId()).getSymbol());
            row.put("runtimeEnabled", binding == null || !Boolean.FALSE.equals(binding.getRuntimeEnabled()));
            boolean strategyEnabled = strategies.get(item.getStrategyId()) != null && "1".equals(strategies.get(item.getStrategyId()).getStatus());
            row.put("strategyEnabled", strategyEnabled);
            row.put("runtimeActive", activeRuntimeIds.contains(item.getId()));
            row.put("status", item.getStatus());
            row.put("lastSignalAt", item.getLastSignalAt());
            row.put("lastError", item.getLastError());
            return row;
        }).toList();
        return R.ok(PageResult.build(rows, page.getTotal()));
    }

    /**
     * 查询策略实例维护的持仓状态，不以该结果替代交易所持仓事实。
     */
    @SaCheckPermission("quant:strategy:list")
    @GetMapping("/strategy/position-states")
    public R<PageResult<Map<String, Object>>> strategyPositionStates(PageQuery query, @RequestParam(required = false) Long credentialId,
                                                                     @RequestParam(required = false) String status) {
        List<Long> ids = scopedIds(credentialId);
        if (ids.isEmpty()) {
            return R.ok(emptyPage());
        }
        List<Long> strategyIds = strategyService.accessibleStrategyIds();
        if (strategyIds != null && strategyIds.isEmpty()) {
            return R.ok(emptyPage());
        }
        List<QuantStrategyInstance> instances =
            instanceMapper.selectList(new LambdaQueryWrapper<QuantStrategyInstance>()
                .select(QuantStrategyInstance::getId, QuantStrategyInstance::getStrategyId, QuantStrategyInstance::getStrategySymbolId,
                    QuantStrategyInstance::getCredentialId)
                .in(QuantStrategyInstance::getCredentialId, ids).in(strategyIds != null, QuantStrategyInstance::getStrategyId, strategyIds));
        if (instances.isEmpty()) {
            return R.ok(emptyPage());
        }
        List<Long> activePositionIds =
            positionMapper.selectList(new LambdaQueryWrapper<org.dromara.quant.position.domain.QuantPosition>()
                .select(org.dromara.quant.position.domain.QuantPosition::getId)
                .in(org.dromara.quant.position.domain.QuantPosition::getCredentialId, ids)
                .gt(org.dromara.quant.position.domain.QuantPosition::getQuantity, java.math.BigDecimal.ZERO))
                .stream().map(org.dromara.quant.position.domain.QuantPosition::getId).toList();
        if (activePositionIds.isEmpty()) {
            return R.ok(emptyPage());
        }
        Map<Long, QuantStrategyInstance> instanceMap = instances.stream().collect(java.util.stream.Collectors.toMap(QuantStrategyInstance::getId, v -> v));
        Page<QuantStrategyPositionState> page = positionStateMapper.selectPage(query.build(),
            new LambdaQueryWrapper<QuantStrategyPositionState>().in(QuantStrategyPositionState::getInstanceId, instanceMap.keySet()).in(QuantStrategyPositionState::getPositionId
                , activePositionIds).eq(status != null && !status.isBlank(), QuantStrategyPositionState::getStatus, status).in(status == null || status.isBlank(),
                QuantStrategyPositionState::getStatus, List.of("OPEN", "OPEN_PENDING", "EXIT_PENDING")).orderByDesc(QuantStrategyPositionState::getUpdatedAt, QuantStrategyPositionState::getId));
        List<QuantStrategyInstance> pageInstances = page.getRecords().stream().map(QuantStrategyPositionState::getInstanceId)
            .distinct().map(instanceMap::get).filter(Objects::nonNull).toList();
        Map<Long, QuantStrategy> strategyMap = strategies(pageInstances.stream().map(QuantStrategyInstance::getStrategyId).distinct().toList());
        Map<Long, QuantStrategySymbol> strategySymbolMap = strategySymbols(pageInstances.stream().map(QuantStrategyInstance::getStrategySymbolId).distinct().toList());
        Map<Long, QuantSymbol> positionSymbols = symbols(strategySymbolMap.values().stream().map(QuantStrategySymbol::getSymbolId).distinct().toList());
        List<Map<String, Object>> rows = page.getRecords().stream().map(item -> {
            Map<String, Object> row = map();
            QuantStrategyInstance instance = instanceMap.get(item.getInstanceId());
            QuantStrategy strategy = instance == null ? null : strategyMap.get(instance.getStrategyId());
            QuantStrategySymbol binding = instance == null ? null : strategySymbolMap.get(instance.getStrategySymbolId());
            QuantSymbol symbol = binding == null ? null : positionSymbols.get(binding.getSymbolId());
            row.put("id", item.getId());
            row.put("instanceId", item.getInstanceId());
            row.put("positionId", item.getPositionId());
            row.put("positionCycleKey", item.getPositionCycleKey());
            row.put("instanceName", (strategy == null ? "策略" : strategy.getStrategyName()) + (symbol == null ? "" : " / " + symbol.getSymbol()));
            row.put("pluginCode", strategy == null ? null : strategy.getPluginCode());
            row.put("credentialId", instance == null ? null : instance.getCredentialId());
            row.put("symbol", symbol == null ? null : symbol.getSymbol());
            row.put("status", item.getStatus());
            row.put("statusLabel", positionStatusLabel(item.getStatus()));
            row.put("direction", item.getDirection());
            row.put("directionLabel", directionLabel(item.getDirection()));
            row.put("entryPrice", item.getEntryPrice());
            row.put("positionQty", item.getPositionQty());
            row.put("initialPositionQty", item.getInitialPositionQty());
            row.put("initialMargin", item.getInitialMargin());
            row.put("frozenLeverage", item.getFrozenLeverage());
            row.put("highestPriceSinceEntry", item.getHighestPriceSinceEntry());
            row.put("lowestPriceSinceEntry", item.getLowestPriceSinceEntry());
            row.put("maximumReturnRate", item.getMaximumReturnRate());
            java.math.BigDecimal favorablePrice = "SHORT".equalsIgnoreCase(item.getDirection())
                ? item.getLowestPriceSinceEntry() : item.getHighestPriceSinceEntry();
            java.math.BigDecimal ladderMaximumReturnRate = null;
            StrategyPlugin plugin = strategy == null ? null
                : pluginRegistry.find(strategy.getPluginCode()).orElse(null);
            java.util.Map<String, Object> frozen = java.util.Map.of();
            boolean validFrozen = true;
            try { frozen = org.dromara.quant.util.QuantJsonMapper.readMapOrThrow(item.getStrategyParamsSnapshot()); }
            catch (IllegalArgumentException invalid) { validFrozen = false; }
            if (validFrozen && plugin instanceof StrategyPositionPerformancePolicy markPolicy && markPolicy.usesMarkPricePeak(frozen)) {
                ladderMaximumReturnRate = item.getMaximumReturnRate();
            } else if (validFrozen && plugin instanceof StrategyPositionPerformancePolicy performancePolicy
                && item.getEntryPrice() != null && item.getEntryPrice().signum() > 0 && favorablePrice != null
                && item.getFrozenLeverage() != null && item.getFrozenLeverage() > 0) {
                java.math.BigDecimal returnRate = performancePolicy.positionPerformanceReturnRate(
                    item.getDirection(), favorablePrice, item.getEntryPrice(), item.getFrozenLeverage(), frozen);
                if (returnRate != null) {
                    ladderMaximumReturnRate = returnRate.max(java.math.BigDecimal.ZERO)
                        .multiply(java.math.BigDecimal.valueOf(100));
                }
            }
            row.put("ladderMaximumReturnRate", ladderMaximumReturnRate);
            row.put("highestStep", item.getHighestStep());
            row.put("confirmedProtectionStep", item.getConfirmedProtectionStep());
            row.put("stopLossPrice", item.getStopLossPrice());
            row.put("firstTakeProfitTriggered", item.getFirstTakeProfitTriggered());
            row.put("pendingAction", item.getPendingAction());
            row.put("recoveryRequired", item.getRecoveryRequired());
            row.put("recoveryRequiredLabel", Boolean.TRUE.equals(item.getRecoveryRequired()) ? "是" : "否");
            row.put("unsafeRecovery", item.getUnsafeRecovery());
            row.put("updatedAt", item.getUpdatedAt());
            return row;
        }).toList();
        return R.ok(PageResult.build(rows, page.getTotal()));
    }

    /**
     * 按筛选条件分页查询执行记录。
     */
    @SaCheckPermission("quant:execution:list")
    @GetMapping("/execution/page")
    public R<PageResult<Map<String, Object>>> execution(PageQuery query, @RequestParam(required = false) Long credentialId,
                                                        @RequestParam(required = false) String executionStatus, @RequestParam(required = false) String symbol,
                                                        @RequestParam(required = false) String exchangeOrderStatus,
                                                        @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") java.time.LocalDateTime startTime, @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") java.time.LocalDateTime endTime) {
        ZoneId displayZone = ZoneId.of(quantProperties.getTimeZone());
        LocalDateTime displayUntil = endTime == null ? LocalDateTime.now(displayZone) : endTime;
        LocalDateTime displayFrom = startTime == null ? displayUntil.minusHours(24) : startTime;
        if (displayFrom.isAfter(displayUntil)) {
            throw new ServiceException("开始时间不能晚于结束时间");
        }
        LocalDateTime from = displayFrom.atZone(displayZone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        LocalDateTime until = displayUntil.atZone(displayZone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        List<Long> ids = scopedIds(credentialId);
        if (ids.isEmpty()) {
            return R.ok(emptyPage());
        }
        Page<QuantExecutionRecord> page = executionMapper.selectPage(query.build(),
            new LambdaQueryWrapper<QuantExecutionRecord>().in(QuantExecutionRecord::getCredentialId, ids).eq(executionStatus != null && !executionStatus.isBlank(),
                QuantExecutionRecord::getExecutionStatus, executionStatus).eq(symbol != null && !symbol.isBlank(), QuantExecutionRecord::getSymbol, symbol == null ? null :
                symbol.trim().toUpperCase(Locale.ROOT)).eq(exchangeOrderStatus != null && !exchangeOrderStatus.isBlank(), QuantExecutionRecord::getExchangeOrderStatus,
                exchangeOrderStatus == null ? null : exchangeOrderStatus.trim().toUpperCase(Locale.ROOT)).ge(QuantExecutionRecord::getCreatedAt, from).le(QuantExecutionRecord::getCreatedAt, until).orderByDesc(QuantExecutionRecord::getCreatedAt));
        Map<Long, QuantCredential> credentialMap = credentials(page.getRecords().stream().map(QuantExecutionRecord::getCredentialId).distinct().toList());
        List<Map<String, Object>> rows = page.getRecords().stream().map(item -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", item.getId());
            row.put("credentialId", item.getCredentialId());
            row.put("accountName", credentialMap.get(item.getCredentialId()) == null ? null : credentialMap.get(item.getCredentialId()).getAccountName());
            row.put("symbol", item.getSymbol());
            row.put("executionStatus", item.getExecutionStatus());
            row.put("exchangeOrderStatus", item.getExchangeOrderStatus());
            row.put("exchangeOrderId", item.getExchangeOrderId());
            row.put("errorMessage", org.dromara.quant.decision.TradeDecisionLogService.safeReason(new ServiceException(item.getErrorMessage() == null ? "" :
                item.getErrorMessage())));
            row.put("operationType", item.getOperationType());
            row.put("idempotencyKey", item.getIdempotencyKey());
            row.put("createdAt", item.getCreatedAt() == null ? null : item.getCreatedAt().atOffset(ZoneOffset.UTC));
            row.put("updatedAt", item.getUpdatedAt() == null ? null : item.getUpdatedAt().atOffset(ZoneOffset.UTC));
            return row;
        }).toList();
        return R.ok(PageResult.build(rows, page.getTotal()));
    }

    private List<Long> accessibleCredentialIds() {
        Long userId = LoginHelper.getUserId();
        var query = new LambdaQueryWrapper<QuantCredential>().select(QuantCredential::getId);
        if (!LoginHelper.isSuperAdmin(userId)) {
            query.eq(QuantCredential::getUserId, userId);
        }
        return credentialMapper.selectList(query).stream().map(QuantCredential::getId).toList();
    }

    private List<Long> scopedIds(Long credentialId) {
        List<Long> ids = accessibleCredentialIds();
        if (credentialId == null) {
            return ids;
        }
        if (!ids.contains(credentialId)) {
            throw new ServiceException("无权访问该交易账户");
        }
        return List.of(credentialId);
    }

    private Map<Long, QuantCredential> credentials(List<Long> ids) {
        if (ids.isEmpty()) {
            return Collections.emptyMap();
        }
        return credentialMapper.selectList(new LambdaQueryWrapper<QuantCredential>()
            .select(QuantCredential::getId, QuantCredential::getAccountName).in(QuantCredential::getId, ids))
            .stream().collect(java.util.stream.Collectors.toMap(QuantCredential::getId, v -> v));
    }

    private Map<Long, QuantStrategy> strategies(List<Long> ids) {
        if (ids.isEmpty()) {
            return Collections.emptyMap();
        }
        return strategyMapper.selectList(new LambdaQueryWrapper<QuantStrategy>().in(QuantStrategy::getId, ids)).stream().collect(java.util.stream.Collectors.toMap(QuantStrategy::getId, v -> v));
    }

    private Map<Long, QuantStrategySymbol> strategySymbols(List<Long> ids) {
        if (ids.isEmpty()) {
            return Collections.emptyMap();
        }
        return strategySymbolMapper.selectList(new LambdaQueryWrapper<QuantStrategySymbol>().in(QuantStrategySymbol::getId, ids)).stream().collect(java.util.stream.Collectors.toMap(QuantStrategySymbol::getId, v -> v));
    }

    private Map<Long, QuantSymbol> symbols(List<Long> ids) {
        if (ids.isEmpty()) {
            return Collections.emptyMap();
        }
        return symbolMapper.selectList(new LambdaQueryWrapper<QuantSymbol>().in(QuantSymbol::getId, ids)).stream().collect(java.util.stream.Collectors.toMap(QuantSymbol::getId,
            v -> v));
    }

    private <T> PageResult<T> emptyPage() {
        return PageResult.build(new ArrayList<>(), 0);
    }
}
