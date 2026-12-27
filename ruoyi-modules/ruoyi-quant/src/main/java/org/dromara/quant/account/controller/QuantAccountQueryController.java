package org.dromara.quant.account.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaMode;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.dromara.common.core.domain.PageResult;
import org.dromara.common.core.domain.R;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.common.mybatis.core.page.PageQuery;
import org.dromara.common.satoken.utils.LoginHelper;
import org.dromara.quant.account.domain.QuantAccountSnapshot;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.account.domain.QuantTrade;
import org.dromara.quant.account.domain.vo.QuantTradeVo;
import org.dromara.quant.account.mapper.QuantAccountSnapshotMapper;
import org.dromara.quant.account.mapper.QuantTradeMapper;
import org.dromara.quant.account.mapper.QuantTradeTimeMapper;
import org.dromara.quant.account.service.TerminalPositionLadderService;
import org.dromara.quant.account.service.TerminalProtectionOrderDisplayService;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.notification.QuantTradeNotificationService;
import org.dromara.quant.reconcile.TradingReconciliationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.core.task.TaskExecutor;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 账户、持仓、委托实时查询门面，以及本地成交账本同步入口。
 */
@RestController
@RequiredArgsConstructor
@Slf4j
@RequestMapping("/quant")
public class QuantAccountQueryController {
    /**
     * 交易凭证 Mapper。
     */
    @Autowired
    private QuantProperties quantProperties;

    private ZoneId quantTimeZone() {
        return ZoneId.of(quantProperties.getTimeZone());
    }

    private final QuantCredentialMapper credentialMapper;
    /**
     * 交易所统一网关。
     */
    private final ExchangeGateway gateway;
    /**
     * 成交 Mapper。
     */
    private final QuantTradeMapper tradeMapper;
    /**
     * 已持久化的账户权益快照。
     */
    private final QuantAccountSnapshotMapper accountSnapshotMapper;
    private final QuantOrderMapper orderMapper;
    private final TradingReconciliationService reconciliationService;
    private final QuantTradeNotificationService notificationService;
    private final TerminalPositionLadderService terminalPositionLadderService;
    private final TerminalProtectionOrderDisplayService terminalProtectionOrderDisplayService;
    @Autowired
    @Qualifier("quantTradingSyncExecutor")
    private TaskExecutor tradingSyncExecutor;
    private final Set<Long> activeManualSyncCredentials = ConcurrentHashMap.newKeySet();

    /**
     * 查询指定凭证的账户资金快照。
     */
    @SaCheckPermission(value = {"quant:account:list", "quant:terminal:list"}, mode = SaMode.OR)
    @GetMapping("/account/{credentialId}")
    public R<ExchangeGateway.AccountSnapshot> account(@PathVariable Long credentialId) {
        long startedAt = System.nanoTime();
        long credentialStartedAt = startedAt;
        try {
            ExchangeGateway.Credential credential = credential(credentialId);
            long credentialElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - credentialStartedAt);
            long exchangeStartedAt = System.nanoTime();
            try {
                return R.ok(gateway.queryAccount(credential));
            } finally {
                long totalElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
                long exchangeElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - exchangeStartedAt);
                log.info("交易终端账户接口耗时 credentialId={} credentialMs={} exchangeMs={} totalMs={}",
                    credentialId, credentialElapsedMs, exchangeElapsedMs, totalElapsedMs);
            }
        } catch (RuntimeException ex) {
            log.warn("交易终端账户接口失败 credentialId={} totalMs={}", credentialId,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt), ex);
            throw ex;
        }
    }

    /**
     * 查询北京时间当日最早的有效账户权益快照作为收益率基线。
     * 基线时间随结果返回，调用方不得将非零点快照解释为零点权益。
     */
    @SaCheckPermission(value = {"quant:account:list", "quant:terminal:list"}, mode = SaMode.OR)
    @GetMapping("/account/{credentialId}/daily-baseline")
    public R<DailyAccountBaseline> dailyBaseline(@PathVariable Long credentialId) {
        long startedAt = System.nanoTime();
        long credentialStartedAt = startedAt;
        try {
            credentialEntity(credentialId);
            long credentialElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - credentialStartedAt);
            long queryStartedAt = System.nanoTime();
            try {
                LocalDateTime dayStart = LocalDate.now(quantTimeZone()).atStartOfDay(quantTimeZone()).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
                QuantAccountSnapshot baseline = accountSnapshotMapper.selectOne(new LambdaQueryWrapper<QuantAccountSnapshot>()
                    .select(QuantAccountSnapshot::getMarginBalance, QuantAccountSnapshot::getObservedAt)
                    .eq(QuantAccountSnapshot::getCredentialId, credentialId)
                    .ge(QuantAccountSnapshot::getObservedAt, dayStart)
                    .lt(QuantAccountSnapshot::getObservedAt, dayStart.plusDays(1))
                    .isNotNull(QuantAccountSnapshot::getMarginBalance)
                    .gt(QuantAccountSnapshot::getMarginBalance, java.math.BigDecimal.ZERO)
                    .orderByAsc(QuantAccountSnapshot::getObservedAt)
                    .last("LIMIT 1"));
                return R.ok(baseline == null ? null : new DailyAccountBaseline(baseline.getMarginBalance(), baseline.getObservedAt().atOffset(ZoneOffset.UTC).atZoneSameInstant(quantTimeZone()).toOffsetDateTime()));
            } finally {
                long totalElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
                long queryElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - queryStartedAt);
                log.info("交易终端当日基准接口耗时 credentialId={} credentialMs={} databaseMs={} totalMs={}",
                    credentialId, credentialElapsedMs, queryElapsedMs, totalElapsedMs);
            }
        } catch (RuntimeException ex) {
            log.warn("交易终端当日基准接口失败 credentialId={} totalMs={}", credentialId,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt), ex);
            throw ex;
        }
    }

    /**
     * 当日账户权益基线及其观测时间。
     */
    public record DailyAccountBaseline(java.math.BigDecimal equity, java.time.OffsetDateTime observedAt) {
    }

    /**
     * 查询指定凭证的当前持仓。
     */
    @SaCheckPermission(value = {"quant:position:list", "quant:terminal:list"}, mode = SaMode.OR)
    @GetMapping("/position/{credentialId}")
    public ResponseEntity<R<List<ExchangeGateway.PositionSnapshot>>> positions(@PathVariable Long credentialId, @RequestParam(required = false) String symbol) {
        return positionResponse(credentialId, symbol, Function.identity());
    }

    /** Fast first paint only. Missing/stale cache is null; never implies a flat account. */
    @SaCheckPermission("quant:terminal:list")
    @GetMapping(value = "/terminal/position/{credentialId}", params = "displayOnly=true")
    public R<TerminalDisplaySnapshot> terminalDisplaySnapshot(@PathVariable Long credentialId) {
        long startedAt = System.nanoTime();
        QuantCredential entity = credentialEntity(credentialId);
        var snapshot = reconciliationService.cachedAccountDisplay(entity).orElse(null);
        if (snapshot == null) {
            log.info("交易终端展示快照本地读取未命中 credentialId={} reason=NOT_AVAILABLE_OR_STALE totalMs={}", credentialId,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
            return R.ok((TerminalDisplaySnapshot) null);
        }
        List<TerminalPositionLadderService.Position> projected;
        try {
            projected = terminalPositionLadderService.project(credentialId, snapshot.positions());
        } catch (org.springframework.dao.DataAccessException unavailable) {
            projected = TerminalPositionLadderService.withoutLadders(snapshot.positions());
        }
        // A private-stream event or a refreshed snapshot may race the ladder projection.
        if (!reconciliationService.cachedAccountDisplay(entity).filter(snapshot::equals).isPresent()) {
            log.info("交易终端展示快照本地读取未命中 credentialId={} reason=SUPERSEDED totalMs={}", credentialId,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
            return R.ok((TerminalDisplaySnapshot) null);
        }
        log.info("交易终端展示快照本地读取耗时 credentialId={} totalMs={} positionCount={}", credentialId,
            java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt), projected.size());
        return R.ok(new TerminalDisplaySnapshot(snapshot.account(), projected, snapshot.verifiedAt().toString(), true));
    }

    public record TerminalDisplaySnapshot(ExchangeGateway.AccountSnapshot account,
                                          List<TerminalPositionLadderService.Position> positions,
                                          String verifiedAt, boolean displayOnly) { }

    /** 交易终端唯一持仓决策核验入口：保留交易所仓位事实，只附加已验证的策略阶梯。 */
    @SaCheckPermission("quant:terminal:list")
    @GetMapping("/terminal/position/{credentialId}")
    public ResponseEntity<R<List<TerminalPositionLadderService.Position>>> terminalPositions(
            @PathVariable Long credentialId, @RequestParam(required = false) String symbol) {
        return positionResponse(credentialId, symbol, snapshots -> {
            try {
                return terminalPositionLadderService.project(credentialId, snapshots);
            } catch (org.springframework.dao.DataAccessException ex) {
                log.warn("交易终端阶梯投影暂不可用，保留交易所持仓 credentialId={}", credentialId, ex);
                return TerminalPositionLadderService.withoutLadders(snapshots);
            }
        });
    }

    private <T> ResponseEntity<R<List<T>>> positionResponse(Long credentialId, String symbol,
            Function<List<ExchangeGateway.PositionSnapshot>, List<T>> projection) {
        long startedAt = System.nanoTime();
        long credentialStartedAt = startedAt;
        try {
            ExchangeGateway.Credential credential = credential(credentialId);
            long credentialElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - credentialStartedAt);
            long exchangeStartedAt = System.nanoTime();
            try {
                return ResponseEntity.ok(R.ok(projection.apply(gateway.queryPositions(credential, symbol))));
            } catch (org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException deferred) {
                long retryAfterMillis = deferred.retryAfterMillis();
                ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE);
                if (retryAfterMillis > 0L) {
                    long retryAfterSeconds = Math.max(1L, (retryAfterMillis + 999L) / 1_000L);
                    response.header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
                }
                return response.body(R.fail(HttpStatus.SERVICE_UNAVAILABLE.value(), "交易所查询请求暂被本地调度器延后，请稍后重试"));
            } finally {
                long totalElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
                long exchangeElapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - exchangeStartedAt);
                log.info("交易终端持仓接口耗时 credentialId={} symbol={} credentialMs={} exchangeMs={} totalMs={}",
                    credentialId, symbol, credentialElapsedMs, exchangeElapsedMs, totalElapsedMs);
            }
        } catch (RuntimeException ex) {
            log.warn("交易终端持仓接口失败 credentialId={} symbol={} totalMs={}", credentialId, symbol,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt), ex);
            throw ex;
        }
    }

    /**
     * 查询指定凭证的当前/历史订单。
     */
    @SaCheckPermission(value = {"quant:order:list", "quant:terminal:list"}, mode = SaMode.OR)
    @GetMapping("/order/{credentialId}")
    public R<List<ExchangeGateway.OrderSnapshot>> orders(@PathVariable Long credentialId, @RequestParam(required = false) String symbol) {
        return R.ok(gateway.queryOrders(credential(credentialId), symbol));
    }

    /** 按客户、交易对、方向和状态分页查询本地订单，并返回关联成交数。 */
    @SaCheckPermission("quant:order:list")
    @GetMapping({"/order/page", "/order/ledger/page"})
    public R<PageResult<Map<String, Object>>> orderPage(@RequestParam(required = false) Long credentialId,
                                                        @RequestParam(required = false) String symbol,
                                                        @RequestParam(required = false) String side,
                                                        @RequestParam(required = false) String status,
                                                        PageQuery pageQuery) {
        List<QuantCredential> credentials;
        if (credentialId != null) {
            credentials = List.of(credentialEntity(credentialId));
        } else {
            LambdaQueryWrapper<QuantCredential> credentialQuery = new LambdaQueryWrapper<QuantCredential>()
                .select(QuantCredential::getId, QuantCredential::getUserId, QuantCredential::getAccountName, QuantCredential::getEffectiveTime);
            if (!LoginHelper.isSuperAdmin(LoginHelper.getUserId())) credentialQuery.eq(QuantCredential::getUserId, LoginHelper.getUserId());
            credentials = credentialMapper.selectList(credentialQuery);
        }
        if (credentials.isEmpty()) return R.ok(PageResult.build(List.of(), 0L));
        List<Long> credentialIds = credentials.stream().map(QuantCredential::getId).toList();
        String normalizedSymbol = StringUtils.isBlank(symbol) ? null : symbol.trim().toUpperCase(java.util.Locale.ROOT);
        String normalizedSide = StringUtils.isBlank(side) ? null : side.trim().toUpperCase(java.util.Locale.ROOT);
        String normalizedStatus = StringUtils.isBlank(status) ? null : status.trim().toUpperCase(java.util.Locale.ROOT);
        LambdaQueryWrapper<QuantOrder> orderQuery = new LambdaQueryWrapper<QuantOrder>()
            .and(scope -> {
                for (int i = 0; i < credentials.size(); i++) {
                    QuantCredential credential = credentials.get(i);
                    if (i == 0) {
                        scope.nested(account -> {
                            account.eq(QuantOrder::getCredentialId, credential.getId());
                            if (credential.getEffectiveTime() != null) {
                                account.apply("(exchange_created_at >= {0} OR (exchange_created_at IS NULL AND idempotency_key NOT LIKE 'EXCHANGE_ORDER:%' AND created_at >= {0}))", credential.getEffectiveTime());
                            }
                        });
                    } else {
                        scope.or(account -> {
                            account.eq(QuantOrder::getCredentialId, credential.getId());
                            if (credential.getEffectiveTime() != null) {
                                account.apply("(exchange_created_at >= {0} OR (exchange_created_at IS NULL AND idempotency_key NOT LIKE 'EXCHANGE_ORDER:%' AND created_at >= {0}))", credential.getEffectiveTime());
                            }
                        });
                    }
                }
            })
            .eq(normalizedSymbol != null, QuantOrder::getSymbol, normalizedSymbol)
            .eq(normalizedSide != null, QuantOrder::getSide, normalizedSide)
            .eq(normalizedStatus != null, QuantOrder::getStatus, normalizedStatus)
            .orderByDesc(QuantOrder::getUpdatedAt).orderByDesc(QuantOrder::getId);
        Page<QuantOrder> page = orderMapper.selectPage(pageQuery.build(), orderQuery);
        Map<Long, QuantCredential> credentialById = credentials.stream().collect(Collectors.toMap(QuantCredential::getId, Function.identity()));
        List<Long> orderIds = page.getRecords().stream().map(QuantOrder::getExchangeOrderId).filter(java.util.Objects::nonNull).distinct().toList();
        Map<String, Long> fillCounts = orderIds.isEmpty() ? Map.of() : tradeMapper.countFillsByOrder(credentialIds, orderIds)
            .stream().collect(Collectors.toMap(fill -> fill.credentialId() + ":" + fill.symbol() + ":" + fill.exchangeOrderId(),
                QuantTradeMapper.OrderFillCount::fillCount));
        List<Map<String, Object>> rows = page.getRecords().stream().map(item -> {
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("id", String.valueOf(item.getId()));
            row.put("credentialId", String.valueOf(item.getCredentialId()));
            row.put("customerName", credentialById.get(item.getCredentialId()) == null ? null : credentialById.get(item.getCredentialId()).getAccountName());
            row.put("symbol", item.getSymbol());
            row.put("orderId", item.getExchangeOrderId() == null ? null : String.valueOf(item.getExchangeOrderId()));
            row.put("clientOrderId", item.getClientOrderId());
            row.put("side", item.getSide());
            row.put("type", item.getOrderType());
            row.put("status", item.getStatus());
            row.put("positionSide", item.getPositionSide());
            row.put("reduceOnly", item.getReduceOnly());
            row.put("price", item.getPrice());
            row.put("averagePrice", item.getAveragePrice());
            row.put("originalQuantity", item.getOriginalQuantity());
            row.put("executedQuantity", item.getExecutedQuantity());
            row.put("tradeCount", fillCounts.getOrDefault(item.getCredentialId() + ":" + item.getSymbol() + ":" + item.getExchangeOrderId(), 0L));
            row.put("updateTime", item.getUpdatedAt() == null ? null : item.getUpdatedAt().toInstant(ZoneOffset.UTC));
            return row;
        }).toList();
        return R.ok(PageResult.build(rows, page.getTotal()));
    }

    /** 同步交易所订单和成交事实；保持订单管理原有权限入口。 */
    @SaCheckPermission(value = {"quant:order:sync", "quant:trade:sync"}, mode = SaMode.AND)
    @PostMapping("/order/{credentialId}/sync")
    public R<String> syncOrders(
        @PathVariable Long credentialId,
        @RequestParam(required = false) String symbol,
        @RequestParam(defaultValue = "3d") String historyRange) {
        submitManualTradingSync(credentialId, symbol, historyRange);
        return R.ok("同步任务已提交");
    }

    /**
     * 只读查询交易所当前条件单，包含止盈止损，复用账户访问权限校验。
     */
    @SaCheckPermission(value = {"quant:order:list", "quant:terminal:list"}, mode = SaMode.OR)
    @GetMapping("/order/{credentialId}/protection")
    public R<List<TerminalProtectionOrderDisplayService.View>> protectionOrders(@PathVariable Long credentialId,
            @RequestParam(required = false) String symbol) {
        var snapshots = gateway.queryProtectionOrders(credential(credentialId), symbol);
        try {
            return R.ok(terminalProtectionOrderDisplayService.project(credentialId, snapshots));
        } catch (org.springframework.dao.DataAccessException ex) {
            log.warn("条件单用途暂不可用，保留交易所活动条件单 credentialId={}", credentialId, ex);
            return R.ok(TerminalProtectionOrderDisplayService.withoutPurpose(snapshots));
        }
    }

    /**
     * 分页查询指定凭证的成交记录。
     */
    @SaCheckPermission("quant:trade:list")
    @GetMapping("/trade/{credentialId}/page")
    public R<PageResult<QuantTradeVo>> tradePage(@PathVariable Long credentialId, @RequestParam(required = false) String symbol, @RequestParam(required = false) String side,
                                                 @RequestParam(required = false) String from, @RequestParam(required = false) String to,
                                                 @RequestParam(required = false) Long orderId, PageQuery pageQuery) {
        QuantCredential credential = credentialEntity(credentialId);
        LambdaQueryWrapper<QuantTrade> lqw = new LambdaQueryWrapper<QuantTrade>();
        lqw.eq(QuantTrade::getCredentialId, credentialId);
        lqw.ge(credential.getEffectiveTime() != null, QuantTrade::getTradeTime, credential.getEffectiveTime());
        lqw.eq(StringUtils.isNotBlank(symbol), QuantTrade::getSymbol, symbol);
        lqw.eq(orderId != null, QuantTrade::getExchangeOrderId, orderId);
        lqw.eq(StringUtils.isNotBlank(side), QuantTrade::getSide, side);
        lqw.ge(StringUtils.isNotBlank(from), QuantTrade::getTradeTime, StringUtils.isBlank(from) ? null : tradeDateBoundary(from, false, quantTimeZone()));
        lqw.lt(StringUtils.isNotBlank(to), QuantTrade::getTradeTime, StringUtils.isBlank(to) ? null : tradeDateBoundary(to, true, quantTimeZone()));
        lqw.orderByDesc(QuantTrade::getTradeTime).orderByDesc(QuantTrade::getId);
        Page<QuantTrade> page = tradeMapper.selectPage(pageQuery.build(), lqw);
        List<QuantTradeVo> rows = page.getRecords().stream().map(item -> toVo(item, credential)).toList();
        return R.ok(PageResult.build(rows, page.getTotal()));
    }

    /**
     * 分页查询当前用户有权访问的全部凭证成交记录；可选按凭证筛选。
     */
    @SaCheckPermission("quant:trade:list")
    @GetMapping("/trade/page")
    public R<PageResult<QuantTradeVo>> tradePageForAccessibleAccounts(@RequestParam(required = false) Long credentialId,
                                                                      @RequestParam(required = false) String symbol,
                                                                      @RequestParam(required = false) String side,
                                                                      @RequestParam(required = false) String from,
                                                                      @RequestParam(required = false) String to,
                                                                      @RequestParam(required = false) Long orderId,
                                                                      PageQuery pageQuery) {
        List<QuantCredential> credentials;
        if (credentialId != null) {
            credentials = List.of(credentialEntity(credentialId));
        } else {
            LambdaQueryWrapper<QuantCredential> credentialQuery = new LambdaQueryWrapper<QuantCredential>()
                .select(QuantCredential::getId, QuantCredential::getUserId, QuantCredential::getAccountName, QuantCredential::getEffectiveTime);
            if (!LoginHelper.isSuperAdmin(LoginHelper.getUserId())) {
                credentialQuery.eq(QuantCredential::getUserId, LoginHelper.getUserId());
            }
            credentials = credentialMapper.selectList(credentialQuery);
        }
        if (credentials.isEmpty()) {
            return R.ok(PageResult.build(List.of(), 0L));
        }

        List<Long> credentialIds = credentials.stream().map(QuantCredential::getId).toList();
        Map<Long, QuantCredential> credentialById = credentials.stream()
            .collect(Collectors.toMap(QuantCredential::getId, Function.identity()));
        LambdaQueryWrapper<QuantTrade> tradeQuery = new LambdaQueryWrapper<QuantTrade>()
            .and(scope -> {
                for (int i = 0; i < credentials.size(); i++) {
                    QuantCredential credential = credentials.get(i);
                    if (i == 0) {
                        scope.nested(account -> {
                            account.eq(QuantTrade::getCredentialId, credential.getId());
                            if (credential.getEffectiveTime() != null) account.ge(QuantTrade::getTradeTime, credential.getEffectiveTime());
                        });
                    } else {
                        scope.or(account -> {
                            account.eq(QuantTrade::getCredentialId, credential.getId());
                            if (credential.getEffectiveTime() != null) account.ge(QuantTrade::getTradeTime, credential.getEffectiveTime());
                        });
                    }
                }
            })
            .eq(StringUtils.isNotBlank(symbol), QuantTrade::getSymbol, symbol)
            .eq(StringUtils.isNotBlank(side), QuantTrade::getSide, side)
            .eq(orderId != null, QuantTrade::getExchangeOrderId, orderId)
            .ge(StringUtils.isNotBlank(from), QuantTrade::getTradeTime, StringUtils.isBlank(from) ? null : tradeDateBoundary(from, false, quantTimeZone()))
            .lt(StringUtils.isNotBlank(to), QuantTrade::getTradeTime, StringUtils.isBlank(to) ? null : tradeDateBoundary(to, true, quantTimeZone()))
            .orderByDesc(QuantTrade::getTradeTime).orderByDesc(QuantTrade::getId);
        Page<QuantTrade> page = tradeMapper.selectPage(pageQuery.build(), tradeQuery);
        List<QuantTradeVo> rows = page.getRecords().stream()
            .map(item -> toVo(item, credentialById.get(item.getCredentialId())))
            .toList();
        return R.ok(PageResult.build(rows, page.getTotal()));
    }

    /**
     * 同步交易所成交和订单事实；与订单管理共用同一协调流程。
     */
    @SaCheckPermission(value = {"quant:order:sync", "quant:trade:sync"}, mode = SaMode.AND)
    @PostMapping("/trade/{credentialId}/sync")
    public R<String> syncTrades(
        @PathVariable Long credentialId,
        @RequestParam(required = false) String symbol,
        @RequestParam(defaultValue = "3d") String historyRange) {
        submitManualTradingSync(credentialId, symbol, historyRange);
        return R.ok("同步任务已提交");
    }

    private void submitManualTradingSync(Long credentialId, String symbol, String historyRange) {
        TradingReconciliationService.ManualTradingHistoryRange selectedRange;
        try {
            selectedRange = TradingReconciliationService.ManualTradingHistoryRange.fromCode(historyRange);
        } catch (IllegalArgumentException ex) {
            throw new ServiceException("同步时间范围仅支持 3 天、7 天、1 个月或 3 个月");
        }
        QuantCredential credential = credentialEntity(credentialId);
        if (!activeManualSyncCredentials.add(credentialId)) {
            throw new ServiceException("该交易账户已有订单与成交同步正在执行，请勿重复提交");
        }
        try {
            tradingSyncExecutor.execute(() -> {
                try {
                    TradingReconciliationService.TradingDataSyncResult result =
                        reconciliationService.syncTradingData(credential, symbol, selectedRange);
                    try {
                        notificationService.notifyOrderTradeSyncResult(credential, symbol,
                            result.symbolCount(), result.orderCount(), result.tradeCount(), selectedRange);
                    } catch (RuntimeException notificationFailure) {
                        log.error("订单与成交同步成功，但成功通知投递失败 credentialId={}", credentialId, notificationFailure);
                    }
                } catch (RuntimeException failure) {
                    log.error("后台订单与成交历史同步失败 credentialId={}", credentialId, failure);
                    try {
                        notificationService.notifyOrderTradeSyncFailure(credential, symbol, selectedRange, failure);
                    } catch (RuntimeException notificationFailure) {
                        log.error("订单与成交同步失败通知投递异常 credentialId={}", credentialId, notificationFailure);
                    }
                } finally {
                    activeManualSyncCredentials.remove(credentialId);
                }
            });
        } catch (RuntimeException rejected) {
            activeManualSyncCredentials.remove(credentialId);
            log.error("提交订单与成交后台同步任务失败 credentialId={}", credentialId, rejected);
            throw new ServiceException("后台同步任务提交失败，请稍后重试");
        }
    }

    static LocalDateTime tradeDateBoundary(String date, boolean nextDay, ZoneId zone) {
        LocalDate target = LocalDate.parse(date);
        if (nextDay) {
            target = target.plusDays(1);
        }
        return target.atStartOfDay(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    private ExchangeGateway.Credential credential(Long id) {
        QuantCredential entity = credentialEntity(id);
        return new ExchangeGateway.Credential(entity.getApiKey(), entity.getSecretKey(), entity.getSignatureType(), entity.getRunMode());
    }

    private QuantCredential credentialEntity(Long id) {
        QuantCredential entity = credentialMapper.selectById(id);
        if (entity == null) {
            throw new ServiceException("凭证不存在");
        }
        if (!LoginHelper.isSuperAdmin(LoginHelper.getUserId()) && !LoginHelper.getUserId().equals(entity.getUserId())) {
            throw new ServiceException("无权访问该交易账户");
        }
        return entity;
    }

    private QuantTradeVo toVo(QuantTrade entity, QuantCredential credential) {
        QuantTradeVo vo = new QuantTradeVo();
        vo.setId(entity.getId());
        vo.setCredentialId(entity.getCredentialId());
        vo.setCustomerName(credential.getAccountName());
        vo.setUserId(credential.getUserId());
        vo.setSymbol(entity.getSymbol());
        vo.setSide(entity.getSide());
        vo.setQuantity(entity.getQuantity());
        vo.setPrice(entity.getPrice());
        vo.setCommission(entity.getCommission());
        vo.setRealizedPnl(entity.getRealizedPnl());
        vo.setTradeTime(QuantTradeTimeMapper.toOffsetDateTime(entity.getTradeTime()));
        vo.setExchangeTradeId(entity.getExchangeTradeId());
        vo.setExchangeOrderId(entity.getExchangeOrderId());
        return vo;
    }
}
