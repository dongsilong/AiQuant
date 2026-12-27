package org.dromara.quant.reconcile;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.account.domain.QuantAccountSnapshot;
import org.dromara.quant.account.domain.QuantTrade;
import org.dromara.quant.account.mapper.QuantAccountSnapshotMapper;
import org.dromara.quant.account.mapper.QuantTradeMapper;
import org.dromara.quant.account.mapper.TradeHistoryMapper;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.AccountPositionSnapshotQuery;
import org.dromara.quant.exchange.ExchangeHistoryCollector;
import org.dromara.quant.exchange.ExchangeMarketPort;
import org.dromara.quant.execution.StrictBinanceTradeCollector;
import org.dromara.quant.execution.StrategyFillJournalService;
import org.dromara.quant.finance.domain.QuantFinancialEvent;
import org.dromara.quant.finance.domain.vo.QuantFinancialEventVo;
import org.dromara.quant.finance.mapper.QuantFinancialEventMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.dromara.quant.reconcile.domain.QuantReconcileRecord;
import org.dromara.quant.reconcile.mapper.LivePositionSnapshotFenceMapper;
import org.dromara.quant.reconcile.mapper.QuantReconcileRecordMapper;
import org.dromara.quant.reconcile.mapper.StrategyFillSyncCursorMapper;
import org.dromara.quant.reconcile.mapper.TradeLedgerRecoveryMapper;
import org.dromara.quant.reconcile.mapper.FinancialEventSyncCursorMapper;
import org.dromara.quant.risk.mapper.OpenCapacityMapper;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 交易所事实与本地交易账本的最终一致性入口。
 * <p>订单使用历史订单接口而非仅当前挂单接口；成交按最近窗口持续同步，避免成交后从 openOrders 中消失导致本地状态停在 NEW。
 */
@Service
@Slf4j
public class TradingReconciliationService {
    /**
     * 交易所统一网关。
     */
    private final ExchangeGateway gateway;
    private final AccountPositionSnapshotQuery positionSnapshotQuery;
    /**
     * 账户快照 Mapper。
     */
    private final QuantAccountSnapshotMapper accountSnapshotMapper;
    /**
     * 持仓 Mapper。
     */
    private final QuantPositionMapper positionMapper;
    /**
     * 订单 Mapper。
     */
    private final QuantOrderMapper orderMapper;
    /**
     * 成交 Mapper。
     */
    private final QuantTradeMapper tradeMapper;
    @org.springframework.beans.factory.annotation.Autowired
    private org.dromara.quant.execution.LedgerChangeHub ledgerChanges;
    /**
     * 保护单 Mapper。
     */
    private final QuantProtectionOrderMapper protectionOrderMapper;
    /**
     * 财务事件 Mapper。
     */
    private final QuantFinancialEventMapper financialEventMapper;
    /**
     * 对账记录 Mapper。
     */
    private final QuantReconcileRecordMapper reconcileMapper;
    private final ReconciliationFailureRecorder failureRecorder;
    private final StrategyPositionStateService strategyPositionStateService;
    private final TransactionTemplate transaction;
    private final ConcurrentHashMap<Long, ReentrantLock> positionLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, CompletableFuture<AccountPositionSnapshot>> positionRefreshes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SymbolPositionQueryKey, CompletableFuture<List<ExchangeGateway.PositionSnapshot>>> symbolPositionRefreshes =
        new ConcurrentHashMap<>();
    private record SymbolPositionQueryKey(Long credentialId, String symbol, ExchangeGateway.Credential exchangeCredential) {
    }
    private record AccountReadKey(Long credentialId, Long runtimeVersion, ExchangeGateway.Credential exchangeCredential) { }
    private static AccountReadKey accountReadKey(QuantCredential credential) {
        return new AccountReadKey(credential.getId(), credential.getCredentialRuntimeVersion(),
            new ExchangeGateway.Credential(credential.getApiKey(), credential.getSecretKey(), credential.getSignatureType(), credential.getRunMode()));
    }
    private final ConcurrentHashMap<AccountReadKey, CompletableFuture<ExchangeGateway.AccountSnapshot>> accountRefreshes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, CachedPositionSnapshot> runtimePositionSnapshots = new ConcurrentHashMap<>();
    private final Set<Long> balanceSnapshotTasks = ConcurrentHashMap.newKeySet();
    /** Retry read-only snapshot refreshes after REST deferral/rate limits; never retry order mutations. */
    private final ScheduledExecutorService positionRetryExecutor = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon().name("quant-position-snapshot-retry").factory());
    private final Map<Long, ScheduledFuture<?>> positionRetryTasks = new HashMap<>();
    private final Set<Long> positionRetryRunning = ConcurrentHashMap.newKeySet();
    private final Map<Long, Integer> positionRetryAttempts = new HashMap<>();
    private final ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicLong> runtimeSnapshotGenerations = new ConcurrentHashMap<>();
    private static final Duration RUNTIME_POSITION_CACHE_AGE = Duration.ofSeconds(20);
    private static final Duration FILL_HISTORY_RECONCILE_WINDOW = Duration.ofDays(6);
    private static final Duration INCOME_HISTORY_RECONCILE_WINDOW = Duration.ofDays(6);
    /** Current wallet snapshots cannot reconstruct balances for historical fills. */
    private static final Duration POST_FILL_BALANCE_CAPTURE_WINDOW = Duration.ofMinutes(2);
    @Autowired
    private TradeHistoryMapper tradeHistoryMapper;
    @Autowired(required = false)
    private org.dromara.quant.execution.TradeCycleProjectionService tradeCycleProjectionService;
    @Autowired(required = false)
    private org.dromara.quant.execution.StrategyTradeFillLifecycleService tradeFillLifecycle;
    private final StrictBinanceTradeCollector tradeCollector;
    private final org.dromara.quant.execution.StrictBinanceIncomeCollector incomeCollector;
    private final StrategyFillJournalService fillJournal;
    @Autowired
    private org.dromara.quant.execution.StrategyOrderIntentService orderIntentService;
    private final StrategyFillSyncCursorMapper fillSyncCursors;
    private final TradeLedgerRecoveryMapper tradeLedgerRecoveryMapper;
    private final TradeHistoryCollectionLeaseService tradeHistoryCollectionLeaseService;
    private final StrategyFillSyncCursorService fillSyncCursorService;
    private final FinancialEventSyncCursorMapper incomeSyncCursors;
    private final FinancialEventSyncCursorService incomeSyncCursorService;
    @Autowired(required = false)
    private LivePositionFreshness positionFreshness;
    @Autowired(required = false)
    private LiveUserStreamLeaseService liveUserStreamLeaseService;
    @Autowired
    private LivePositionSnapshotFenceMapper snapshotFence;
    /**
     * Share quant_credential FOR UPDATE with OpenCapacityService.reserve().
     * This serializes position facts and new capacity reservations across nodes.
     */
    @Autowired
    private OpenCapacityMapper openCapacityMapper;
    /**
     * 创建 TradingReconciliationService 实例并初始化其依赖。
     */
    public TradingReconciliationService(ExchangeGateway gateway, AccountPositionSnapshotQuery positionSnapshotQuery, QuantAccountSnapshotMapper accountSnapshotMapper, QuantPositionMapper positionMapper,
                                        QuantOrderMapper orderMapper, QuantTradeMapper tradeMapper, QuantProtectionOrderMapper protectionOrderMapper,
                                        QuantFinancialEventMapper financialEventMapper, QuantReconcileRecordMapper reconcileMapper, ReconciliationFailureRecorder failureRecorder
        , StrategyPositionStateService strategyPositionStateService, PlatformTransactionManager transactionManager, StrictBinanceTradeCollector tradeCollector,
                                        org.dromara.quant.execution.StrictBinanceIncomeCollector incomeCollector, StrategyFillJournalService fillJournal, StrategyFillSyncCursorMapper fillSyncCursors, StrategyFillSyncCursorService fillSyncCursorService,
                                        FinancialEventSyncCursorMapper incomeSyncCursors, FinancialEventSyncCursorService incomeSyncCursorService,
                                        TradeLedgerRecoveryMapper tradeLedgerRecoveryMapper,
                                        TradeHistoryCollectionLeaseService tradeHistoryCollectionLeaseService) {
        this.gateway = gateway;
        this.positionSnapshotQuery = positionSnapshotQuery;
        this.accountSnapshotMapper = accountSnapshotMapper;
        this.positionMapper = positionMapper;
        this.orderMapper = orderMapper;
        this.tradeMapper = tradeMapper;
        this.protectionOrderMapper = protectionOrderMapper;
        this.financialEventMapper = financialEventMapper;
        this.reconcileMapper = reconcileMapper;
        this.failureRecorder = failureRecorder;
        this.strategyPositionStateService = strategyPositionStateService;
        this.tradeCollector = tradeCollector;
        this.incomeCollector = incomeCollector;
        this.fillJournal = fillJournal;
        this.fillSyncCursors = fillSyncCursors;
        this.fillSyncCursorService = fillSyncCursorService;
        this.incomeSyncCursors = incomeSyncCursors;
        this.incomeSyncCursorService = incomeSyncCursorService;
        this.tradeLedgerRecoveryMapper = tradeLedgerRecoveryMapper;
        this.tradeHistoryCollectionLeaseService = tradeHistoryCollectionLeaseService;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction.setTimeout(30);
    }

    public record TradingDataSyncResult(int symbolCount, int orderCount, int tradeCount) {
    }

    /** 手动订单与成交同步可选的历史范围；月份按 UTC 日历月计算。 */
    public enum ManualTradingHistoryRange {
        THREE_DAYS("3d", 3, false),
        SEVEN_DAYS("7d", 7, false),
        ONE_MONTH("1m", 1, true),
        THREE_MONTHS("3m", 3, true);

        private final String code;
        private final int amount;
        private final boolean calendarMonths;

        ManualTradingHistoryRange(String code, int amount, boolean calendarMonths) {
            this.code = code;
            this.amount = amount;
            this.calendarMonths = calendarMonths;
        }

        public static ManualTradingHistoryRange fromCode(String code) {
            if (code == null || code.isBlank()) {
                return THREE_DAYS;
            }
            return Arrays.stream(values())
                .filter(range -> range.code.equals(code))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("不支持的订单与成交同步范围"));
        }

        private Instant startAt(Instant end) {
            return calendarMonths
                ? end.atZone(ZoneOffset.UTC).minusMonths(amount).toInstant()
                : end.minus(Duration.ofDays(amount));
        }

        public String displayText() {
            return switch (this) {
                case THREE_DAYS -> "最近 3 天";
                case SEVEN_DAYS -> "最近 7 天";
                case ONE_MONTH -> "最近 1 个月";
                case THREE_MONTHS -> "最近 3 个月";
            };
        }

        private String code() {
            return code;
        }
    }

    /**
     * Restore an emptied local fill ledger from Binance historical orders.
     * The account-level marker prevents every scheduler tick from rescanning the same 90-day history.
     */
    public void recoverMissingTradeLedger(QuantCredential credential) {
        if (credential == null || credential.getId() == null) {
            return;
        }
        Long credentialId = credential.getId();
        String recoveryStatus = tradeLedgerRecoveryMapper.selectStatus(credentialId);
        if ("COMPLETED".equals(recoveryStatus)) {
            return;
        }
        List<String> symbols = orderMapper.selectHistoricalSymbolsByCredential(credentialId);
        if (recoveryStatus == null) {
            if (tradeMapper.selectCount(new LambdaQueryWrapper<QuantTrade>()
                .eq(QuantTrade::getCredentialId, credentialId)) > 0 || symbols == null || symbols.isEmpty()) {
                return;
            }
            tradeLedgerRecoveryMapper.insertReady(credentialId);
        }
        if (tradeLedgerRecoveryMapper.claim(credentialId) != 1) {
            return;
        }
        try {
            TradingDataSyncResult result = syncTradingData(credential, null);
            if (tradeLedgerRecoveryMapper.complete(credentialId) != 1) {
                throw new IllegalStateException("成交账本恢复状态未能提交完成 credentialId=" + credentialId);
            }
            log.info("后台订单驱动成交账本恢复完成 credentialId={} knownSymbolCount={} recoveredSymbolCount={} orderCount={} tradeCount={} scope=90D",
                credentialId, symbols == null ? 0 : symbols.size(), result.symbolCount(), result.orderCount(), result.tradeCount());
        } catch (RuntimeException failure) {
            tradeLedgerRecoveryMapper.releaseForRetry(credentialId);
            throw failure;
        }
    }


    /**
     * Manually synchronize historical order and fill facts as one account-symbol unit.
     * Order facts come from allOrders history windows, not the current open-order snapshot.
     * Exchange reads are completed before the short per-symbol write transaction.
     */
    public TradingDataSyncResult syncTradingData(QuantCredential credential, String requestedSymbol) {
        return syncTradingData(credential, requestedSymbol, null);
    }

    /** 手动同步按用户选择的范围拉取；内部自动账本恢复继续使用原有 90 天范围。 */
    public TradingDataSyncResult syncTradingData(QuantCredential credential, String requestedSymbol,
                                                  ManualTradingHistoryRange manualRange) {
        if (credential == null || credential.getId() == null) {
            throw new IllegalArgumentException("交易账户不能为空");
        }

        ExchangeGateway.Credential exchangeCredential = new ExchangeGateway.Credential(
            credential.getApiKey(), credential.getSecretKey(), credential.getSignatureType(), credential.getRunMode());
        String symbolFilter = requestedSymbol == null || requestedSymbol.isBlank()
            ? "" : normalizeTradingSymbol(requestedSymbol);
        Instant historyEnd = Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(credential.getRunMode()));
        String historyRange = manualRange == null ? "90d" : manualRange.code();
        Instant historyStart = manualRange == null
            ? ExchangeHistoryCollector.recent90DaysStart(historyEnd)
            : manualRange.startAt(historyEnd);
        Map<String, List<ExchangeGateway.OrderSnapshot>> ordersBySymbol = collectManualOrderHistory(
            exchangeCredential, credential.getId(), symbolFilter, historyStart, historyEnd, historyRange);
        if (symbolFilter.isEmpty()) {
            LocalDateTime fromTime = LocalDateTime.ofInstant(historyStart, ZoneOffset.UTC);
            for (String symbol : tradeHistoryMapper.selectSymbolsWithMissingOrderFacts(credential.getId(), fromTime)) {
                ordersBySymbol.putIfAbsent(normalizeTradingSymbol(symbol), List.of());
            }
        } else {
            ordersBySymbol.putIfAbsent(symbolFilter, List.of());
        }

        int symbolCount = 0;
        int orderCount = 0;
        int tradeCount = 0;
        for (Map.Entry<String, List<ExchangeGateway.OrderSnapshot>> entry : ordersBySymbol.entrySet()) {
            String symbol = entry.getKey();
            List<ExchangeGateway.OrderSnapshot> orders = entry.getValue();
            try (TradeHistoryCollectionLeaseService.Lease lease = tradeHistoryCollectionLeaseService.acquire(credential.getId(), symbol)) {
                if (lease == null) {
                    throw new IllegalStateException("该交易对已有成交历史同步任务正在执行，请稍后重试");
                }
                if (!orders.isEmpty()) {
                    long perOrderQueryEstimate = 0L;
                    for (ExchangeGateway.OrderSnapshot order : orders) {
                        boolean mayHaveFills = order.executedQuantity() != null && order.executedQuantity().signum() > 0
                            || "FILLED".equalsIgnoreCase(order.status()) || "PARTIALLY_FILLED".equalsIgnoreCase(order.status());
                        if (!mayHaveFills) {
                            continue;
                        }
                        Instant orderStart = order.createTime() == null || order.createTime().isBefore(historyStart)
                            ? historyStart : order.createTime();
                        Instant orderEnd = order.updateTime() == null || order.updateTime().isAfter(historyEnd)
                            ? historyEnd : order.updateTime();
                        if (orderStart.isAfter(orderEnd)) {
                            throw new IllegalStateException("历史订单创建时间晚于更新时间，无法安全查询其成交");
                        }
                        perOrderQueryEstimate += Math.max(1L,
                                (Duration.between(orderStart, orderEnd).toMillis() + Duration.ofDays(7).toMillis() - 1)
                                    / Duration.ofDays(7).toMillis());
                    }
                    long accountQueryEstimate = Math.max(1L,
                        (Duration.between(historyStart, historyEnd).toMillis() + Duration.ofDays(6).toMillis() - 1)
                            / Duration.ofDays(6).toMillis());
                    boolean useAccountWideTradeHistory = perOrderQueryEstimate > accountQueryEstimate;
                    List<ExchangeGateway.TradeSnapshot> trades = useAccountWideTradeHistory
                        ? tradeCollector.collect(exchangeCredential, symbol, historyStart, historyEnd)
                        : tradeCollector.collectByOrders(exchangeCredential, symbol, orders, historyStart, historyEnd);
                    log.info("手动历史成交获取完成 credentialId={} symbol={} orderCount={} tradeCount={} queryMode={} perOrderQueryEstimate={} accountQueryEstimate={}",
                        credential.getId(), symbol, orders.size(), trades.size(),
                        useAccountWideTradeHistory ? "ACCOUNT_TIME_WINDOW" : "PER_ORDER",
                        perOrderQueryEstimate, accountQueryEstimate);

                    int acceptedTradeCount = transaction.execute(status -> {
                        lease.assertOwnedForCommit();
                        syncOrders(credential, orders);
                        int accepted = syncTrades(credential, trades);
                        if (useAccountWideTradeHistory) {
                            LocalDateTime currentCursor = fillSyncCursors.selectLastCompleteTo(credential.getId(), symbol);
                            LocalDateTime historyStartCursor = LocalDateTime.ofInstant(historyStart, ZoneOffset.UTC);
                            LocalDateTime historyEndCursor = LocalDateTime.ofInstant(historyEnd, ZoneOffset.UTC);
                            if (currentCursor == null || !currentCursor.isBefore(historyStartCursor) && !currentCursor.isAfter(historyEndCursor)) {
                                fillSyncCursorService.advanceInterval(credential.getId(), symbol, historyStartCursor, historyEndCursor);
                                log.info("手动完整成交历史同步推进周期成交游标 credentialId={} symbol={} previousCursor={} completedTo={}",
                                    credential.getId(), symbol, currentCursor, historyEndCursor);
                            }
                        }
                        if (tradeCycleProjectionService != null) {
                            tradeCycleProjectionService.markDirty(credential.getId(), symbol);
                        }
                        return accepted;
                    });

                    orderCount += orders.size();
                    tradeCount += acceptedTradeCount;
                }
                int recoveredOrders = backfillMissingOrderFacts(exchangeCredential, credential, symbol, historyStart, lease);
                if (orders.isEmpty() && recoveredOrders == 0) {
                    continue;
                }
                symbolCount++;
                if (recoveredOrders > 0) {
                    orderCount += recoveredOrders;
                    log.info("历史成交缺失订单事实已补齐 credentialId={} symbol={} recoveredOrderCount={}",
                        credential.getId(), symbol, recoveredOrders);
                }
            } catch (RuntimeException failure) {
                String reason = failure.getMessage();
                throw new IllegalStateException("交易对 " + symbol + " 的历史订单/成交同步失败"
                    + (reason == null || reason.isBlank() ? "" : "：" + reason), failure);
            }

            if (tradeCycleProjectionService != null) {
                try {
                    tradeCycleProjectionService.projectNow(credential.getId(), symbol);
                } catch (RuntimeException failure) {
                    String reason = failure.getMessage();
                    throw new IllegalStateException("交易对 " + symbol + " 的订单与成交已提交，但交易记录重建失败"
                        + (reason == null || reason.isBlank() ? "" : "：" + reason) + "；可重试同步重新生成交易记录", failure);
                }
            }
        }

        if (symbolCount == 0) {
            return new TradingDataSyncResult(0, 0, 0);
        }

        if ("LIVE".equalsIgnoreCase(credential.getRunMode())) {
            StrategyFillJournalService.RetryResult retryResult = transaction.execute(status -> {
                StrategyFillJournalService.RetryResult result = fillJournal.retryPendingWithChanges(credential.getId());
                if (tradeCycleProjectionService != null) {
                    result.dirtySymbols().forEach(symbol -> tradeCycleProjectionService.markDirty(credential.getId(), symbol));
                }
                return result;
            });
            if (tradeCycleProjectionService != null) {
                for (String symbol : retryResult.dirtySymbols()) {
                    tradeCycleProjectionService.projectNow(credential.getId(), symbol);
                }
            }
        }

        log.info("手动历史同步完成 credentialId={} symbolCount={} orderCount={} tradeCount={} historyRange={} historyStart={} historyEnd={} mode=ACCOUNT_ORDER_FIRST",
            credential.getId(), symbolCount, orderCount, tradeCount, historyRange, historyStart, historyEnd);
        return new TradingDataSyncResult(symbolCount, orderCount, tradeCount);
    }

    private Map<String, List<ExchangeGateway.OrderSnapshot>> collectManualOrderHistory(ExchangeGateway.Credential credential, Long credentialId,
                                                                                              String symbol, Instant historyStart, Instant historyEnd,
                                                                                              String historyRange) {
        List<ExchangeGateway.OrderSnapshot> history;
        if (symbol == null || symbol.isBlank()) {
            log.info("手动账户级历史订单查询 credentialId={} from={} to={} historyRange={}",
                credentialId, historyStart, historyEnd, historyRange);
            history = ExchangeHistoryCollector.collect(historyStart, historyEnd, range ->
                gateway.queryOrderHistory(credential, null, range, 1000L));
        } else {
            String querySymbol = normalizeTradingSymbol(symbol);
            history = ExchangeHistoryCollector.collect(historyStart, historyEnd, range -> {
                log.info("手动历史订单查询 credentialId={} symbol={} from={} to={}",
                    credentialId, querySymbol, range.from(), range.to());
                return gateway.queryOrderHistory(credential, querySymbol, range, 1000L);
            });
        }
        Map<String, Map<Long, ExchangeGateway.OrderSnapshot>> grouped = new TreeMap<>();
        for (ExchangeGateway.OrderSnapshot order : history) {
            validateSyncOrderSnapshot(order, symbol == null || symbol.isBlank() ? null : symbol);
            String orderSymbol = normalizeTradingSymbol(order.symbol());
            Map<Long, ExchangeGateway.OrderSnapshot> ordersById =
                grouped.computeIfAbsent(orderSymbol, ignored -> new LinkedHashMap<>());
            ExchangeGateway.OrderSnapshot previous = ordersById.putIfAbsent(order.orderId(), order);
            if (previous != null && !previous.equals(order)) {
                throw new IllegalStateException("Binance 历史订单分页返回冲突的订单事实 orderId=" + order.orderId());
            }
        }
        Map<String, List<ExchangeGateway.OrderSnapshot>> result = new TreeMap<>();
        grouped.forEach((orderSymbol, ordersById) -> result.put(orderSymbol, List.copyOf(ordersById.values())));
        log.info("手动历史订单同步范围完成 credentialId={} symbolFilter={} symbolCount={} returnedCount={} historyRange={} from={} to={}",
            credentialId, symbol, result.size(), history.size(), historyRange, historyStart, historyEnd);
        return result;
    }

    private int backfillMissingOrderFacts(ExchangeGateway.Credential exchangeCredential, QuantCredential credential, String symbol,
                                          Instant historyStart, TradeHistoryCollectionLeaseService.Lease lease) {
        final int pageSize = 100;
        LocalDateTime fromTime = LocalDateTime.ofInstant(historyStart, ZoneOffset.UTC);
        long afterOrderId = 0L;
        int recovered = 0;
        while (true) {
            List<Long> missingOrderIds = tradeHistoryMapper.selectOrderIdsMissingOrderFacts(
                credential.getId(), symbol, fromTime, afterOrderId, pageSize);
            if (missingOrderIds == null || missingOrderIds.isEmpty()) {
                return recovered;
            }
            List<ExchangeGateway.OrderSnapshot> recoveredOrders = new ArrayList<>();
            for (Long missingOrderId : missingOrderIds) {
                if (missingOrderId == null || missingOrderId <= afterOrderId) {
                    throw new IllegalStateException("成交缺失订单事实查询返回无效或非递增的订单 ID");
                }
                afterOrderId = missingOrderId;
                ExchangeGateway.OrderSnapshot order = gateway.queryOrder(exchangeCredential, symbol, missingOrderId, null);
                if (order == null) {
                    log.warn("Binance 精确订单查询未返回成交关联订单 credentialId={} symbol={} orderId={}",
                        credential.getId(), symbol, missingOrderId);
                    continue;
                }
                validateSyncOrderSnapshot(order, symbol);
                if (!missingOrderId.equals(order.orderId())) {
                    throw new IllegalStateException("Binance 精确订单查询返回了不匹配的订单 ID");
                }
                recoveredOrders.add(order);
            }
            if (!recoveredOrders.isEmpty()) {
                transaction.executeWithoutResult(status -> {
                    lease.assertOwnedForCommit();
                    syncOrders(credential, recoveredOrders);
                });
                recovered += recoveredOrders.size();
            }
            if (missingOrderIds.size() < pageSize) {
                return recovered;
            }
        }
    }

    private static String normalizeTradingSymbol(String symbol) {
        String normalized = symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT);
        if (!normalized.matches("[\\p{L}\\p{N}_]{2,32}")) {
            throw new IllegalArgumentException("无效的 Binance 交易对");
        }
        return normalized;
    }

    private static void validateSyncOrderSnapshot(ExchangeGateway.OrderSnapshot snapshot, String expectedSymbol) {
        if (snapshot == null || snapshot.orderId() == null || snapshot.orderId() <= 0
            || snapshot.symbol() == null || snapshot.symbol().isBlank()
            || expectedSymbol != null && !expectedSymbol.isBlank() && !expectedSymbol.equalsIgnoreCase(snapshot.symbol())) {
            throw new IllegalStateException("Binance 订单快照缺少有效身份或交易对不匹配，拒绝同步");
        }
    }

    /**
     * Commit an account's verified REST snapshot under a database row lock.
     * Earlier-started requests cannot overwrite later-started snapshots.
     */

    /**
     * 统一保护单持仓方向，兼容单向/双向持仓模式。
     */
    private static String normalizeProtectionSide(String value) {
        if (value == null || value.isBlank() || "BOTH".equalsIgnoreCase(value)) {
            return null;
        }
        if ("LONG".equalsIgnoreCase(value)) {
            return "LONG";
        }
        if ("SHORT".equalsIgnoreCase(value)) {
            return "SHORT";
        }
        return value.toUpperCase();
    }

    /**
     * 判断交易所保护单是否仍处于活动状态。
     */
    private static boolean isOpenProtection(String status) {
        return "NEW".equalsIgnoreCase(status) || "WORKING".equalsIgnoreCase(status) || "ACCEPTED".equalsIgnoreCase(status);
    }

    /**
     * 把非空交易对加入本轮待同步集合。
     */
    private static void addSymbol(Set<String> symbols, String symbol) {
        if (symbol != null && !symbol.isBlank()) {
            symbols.add(symbol);
        }
    }

    /**
     * 值为空时返回默认值。
     */
    private static BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private ReentrantLock positionLock(Long credentialId) {
        return positionLocks.computeIfAbsent(credentialId, ignored -> new ReentrantLock());
    }

    /**
     * 仅在刷新代次未变化且快照完整时提交账户持仓事实。
     */
    private void commitPositionSnapshot(QuantCredential credential, ExchangeGateway.AccountSnapshot account, List<ExchangeGateway.PositionSnapshot> positions,
                                        LocalDateTime fetchStartedAt, long eventGeneration, long runtimeGeneration, String trigger) {
        var accountLock = positionLock(credential.getId());
        accountLock.lock();
        try {
            if (positionFreshness != null && positionFreshness.generation(credential.getId()) != eventGeneration) {
                throw new SnapshotSupersededException();
            }
            if (runtimeSnapshotGeneration(credential.getId()) != runtimeGeneration) {
                throw new SnapshotSupersededException("账户持仓快照已被私有数据流事件取代");
            }
            Runnable commitSnapshot = () -> transaction.executeWithoutResult(status -> {
                if (openCapacityMapper != null) {
                    if (credential.getCredentialRuntimeVersion() != null) {
                        Long version = openCapacityMapper.lockCredentialRuntimeVersion(credential.getId());
                        if (!java.util.Objects.equals(version, credential.getCredentialRuntimeVersion())) {
                            throw new SnapshotSupersededException("账户凭证版本变化，禁止提交旧持仓快照", true);
                        }
                    } else if (openCapacityMapper.lockCredential(credential.getId()).isEmpty()) {
                        throw new IllegalStateException("无法锁定凭证以执行持仓快照对账");
                    }
                }
                lockLivePositionWriter(credential);
                if (snapshotFence != null) {
                    snapshotFence.ensure(credential.getId());
                    LocalDateTime previous = snapshotFence.lockAndRead(credential.getId());
                    if (previous != null && previous.isAfter(fetchStartedAt)) {
                        throw new SnapshotSupersededException("Binance 持仓快照已被更新的账户或交易对快照取代");
                    }
                }
                if (positionFreshness != null && positionFreshness.generation(credential.getId()) != eventGeneration) {
                    throw new SnapshotSupersededException();
                }
                syncAccount(credential, account);
                syncPositions(credential, positions);
                if (snapshotFence != null && snapshotFence.advance(credential.getId(), fetchStartedAt) != 1) {
                    throw new IllegalStateException("持仓快照版本栅栏推进失败");
                }
            });
            if (positionFreshness != null) {
                if (!positionFreshness.runIfGenerationUnchanged(credential.getId(), eventGeneration, commitSnapshot)) {
                    throw new SnapshotSupersededException("持仓快照在原子提交前已被取代");
                }
            } else {
                commitSnapshot.run();
            }
            if (!markPositionVerified(credential.getId(), eventGeneration)) {
                // A private-stream event can race the final commit/verification boundary.
                // The database may contain this older snapshot, but it must never become
                // a fresh runtime cache entry or release the LIVE entry gate.
                throw new SnapshotSupersededException("持仓快照在新鲜度校验前发生变化");
            }
            runtimePositionSnapshots.put(credential.getId(), new CachedPositionSnapshot(eventGeneration, runtimeGeneration, Instant.now(), account, positions, accountReadKey(credential), fetchStartedAt));
        } finally {
            accountLock.unlock();
        }
        long openPositionCount = positions.stream().filter(p -> p.quantity() != null && p.quantity().signum() != 0).count();
        log.info("账户级持仓快照已提交 credentialId={} runMode={} generation={} trigger={} snapshotCount={} openPositionCount={} elapsedMs={}", credential.getId(), credential.getRunMode(),
            eventGeneration, trigger, positions.size(), openPositionCount, java.time.Duration.between(fetchStartedAt, LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai"))).toMillis());
    }


    private void lockLivePositionWriter(QuantCredential credential) {
        if ("LIVE".equalsIgnoreCase(credential.getRunMode())) {
            if (liveUserStreamLeaseService == null) {
                throw new IllegalStateException("LIVE 持仓快照缺少用户数据流租约校验服务");
            }
            liveUserStreamLeaseService.lockCurrentEpoch(credential.getId());
        }
    }

    private long positionGeneration(Long credentialId) {
        return positionFreshness == null ? 0L : positionFreshness.generation(credentialId);
    }

    private long runtimeSnapshotGeneration(Long credentialId) {
        return runtimeSnapshotGenerations.computeIfAbsent(credentialId, ignored -> new java.util.concurrent.atomic.AtomicLong()).get();
    }

    private boolean markPositionVerified(Long credentialId, long generation) {
        return positionFreshness == null || positionFreshness.verifiedIfUnchanged(credentialId, generation);
    }

    /**
     * Startup/triggered position-only refresh. No historical orders or fills
     * are required to persist an authenticated full account position snapshot.
     * Never treat an unavailable exchange response as an empty account.
     */
    public void refreshPositionsOnly(QuantCredential credential) {
        refreshAccountPositionSnapshot(credential, "scheduled-or-event");
    }

    /**
     * Return a recent, complete account snapshot for runtime recovery, fetching and committing one
     * shared snapshot when the cache is missing, stale, or invalidated by a private-stream event.
     */
    public List<ExchangeGateway.PositionSnapshot> runtimePositionSnapshot(QuantCredential credential) {
        if (credential == null || credential.getId() == null) {
            throw new IllegalArgumentException("运行时持仓快照必须提供凭证");
        }
        return loadAccountPositionSnapshot(credential, "runtime-reconcile", true, false).positions();
    }

    /**
     * A recovered terminal open may postdate the cached account view. Refresh and commit before
     * position linkage, sharing any in-flight account refresh and keeping the existing write fence.
     */
    public List<ExchangeGateway.PositionSnapshot> refreshPositionsForOpenRecovery(QuantCredential credential) {
        try {
            return loadAccountPositionSnapshot(credential, "open-recovery", false, false, false).positions();
        } catch (SnapshotSupersededException first) {
            if (first.credentialObsolete()) throw first;
            // Trading stream updates can invalidate a fetch in flight. Start again with current
            // generations (or join another full refresh); never fall back to the pre-open cache.
            log.debug("开仓恢复持仓快照遇到更新的私有流事件，立即重新核验一次 credentialId={}", credential.getId());
            try {
                return loadAccountPositionSnapshot(credential, "open-recovery:retry", false, false, false).positions();
            } catch (SnapshotSupersededException second) {
                if (!second.credentialObsolete()) schedulePositionSnapshotRetry(credential, "open-recovery:superseded", 1_000L);
                throw second;
            }
        }
    }

    /**
     * One-shot read-ahead after the exact TESTNET FILLED order was verified. It is not an account
     * display cache and never writes positions or releases any ticket on its reader thread.
     */
    public static final class PreparedTestnetOpenPositions {
        private final AccountReadKey identity;
        private final long generation, runtimeGeneration, finishedNanos;
        private final Long privateGeneration;
        private final LocalDateTime fetchStartedAt;
        private final ExchangeGateway.AccountSnapshot account;
        private final List<ExchangeGateway.PositionSnapshot> positions;
        private final java.util.concurrent.atomic.AtomicBoolean used = new java.util.concurrent.atomic.AtomicBoolean();
        private PreparedTestnetOpenPositions(AccountReadKey identity, long generation, long runtimeGeneration, Long privateGeneration,
                LocalDateTime fetchStartedAt, ExchangeGateway.AccountSnapshot account, List<ExchangeGateway.PositionSnapshot> positions) {
            this.identity = identity; this.generation = generation; this.runtimeGeneration = runtimeGeneration;
            this.privateGeneration = privateGeneration;
            this.fetchStartedAt = fetchStartedAt; this.account = account; this.positions = List.copyOf(positions);
            this.finishedNanos = System.nanoTime();
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TestnetOpeningReadFence testnetOpeningReadFence;

    private final ConcurrentHashMap<AccountReadKey, CompletableFuture<PreparedTestnetOpenPositions>> openingPositionReads =
        new ConcurrentHashMap<>();

    public PreparedTestnetOpenPositions prepareTestnetOpenPositions(QuantCredential credential) {
        if (credential == null || credential.getId() == null || credential.getCredentialRuntimeVersion() == null
            || !"TESTNET".equalsIgnoreCase(credential.getRunMode()) || TransactionSynchronizationManager.isActualTransactionActive()) return null;
        if (testnetOpeningReadFence == null) return null;
        Long privateGeneration = testnetOpeningReadFence.capture(credential.getId());
        if (privateGeneration == null) return null;
        AccountReadKey identity = accountReadKey(credential);
        var future = new CompletableFuture<PreparedTestnetOpenPositions>();
        var previous = openingPositionReads.putIfAbsent(identity, future);
        if (previous != null) {
            try { return org.dromara.quant.execution.TradeTimingTelemetry.observeRead(credential.getRunMode(),"OPENING_POSITION_SHARED_WAIT",
                "SHARED_WAIT", String.valueOf(credential.getId()), null, () -> awaitRead(previous)); }
            catch (RuntimeException unavailable) { return null; }
        }
        try {
            long generation = positionGeneration(credential.getId());
            long runtimeGeneration = runtimeSnapshotGeneration(credential.getId());
            LocalDateTime started = LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai"));
            var reads = readAccountPositions(identity, true, true);
            var proof = new PreparedTestnetOpenPositions(identity, generation, runtimeGeneration, privateGeneration, started,
                reads.account().value(), reads.positions().value());
            future.complete(proof);
            return proof;
        } catch (RuntimeException unavailable) {
            future.completeExceptionally(unavailable);
            return null; // The original strict recovery read remains the fallback.
        } catch (Error fatal) {
            future.completeExceptionally(fatal);
            throw fatal;
        } finally {
            openingPositionReads.remove(identity, future);
        }
    }

    /** Only a matching non-flat position after the exact full fill can enter the original commit fence. */
    public List<ExchangeGateway.PositionSnapshot> tryCommitTestnetOpenPositions(QuantCredential credential,
            PreparedTestnetOpenPositions proof, ExchangeGateway.OrderSnapshot exact, String leg, Integer leverage) {
        if (credential == null || proof == null || exact == null || leverage == null || leverage <= 0
            || testnetOpeningReadFence == null || !java.util.Objects.equals(proof.privateGeneration, testnetOpeningReadFence.capture(credential.getId()))
            || !"TESTNET".equalsIgnoreCase(credential.getRunMode()) || credential.getCredentialRuntimeVersion() == null
            || !proof.identity.equals(accountReadKey(credential))
            || System.nanoTime() - proof.finishedNanos > TimeUnit.SECONDS.toNanos(1)
            || Duration.between(proof.fetchStartedAt, LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai"))).isNegative()
            || Duration.between(proof.fetchStartedAt, LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai"))).compareTo(Duration.ofSeconds(5)) > 0
            || positionGeneration(credential.getId()) != proof.generation
            || runtimeSnapshotGeneration(credential.getId()) != proof.runtimeGeneration
            || !("LONG".equals(leg) || "SHORT".equals(leg)) || !leg.equals(exact.positionSide())
            || !("LONG".equals(leg) ? "BUY" : "SELL").equalsIgnoreCase(exact.side())
            || !"FILLED".equalsIgnoreCase(exact.status()) || !"MARKET".equalsIgnoreCase(exact.type())
            || Boolean.TRUE.equals(exact.reduceOnly()) || Boolean.TRUE.equals(exact.closePosition())
            || exact.orderId() == null || exact.orderId() <= 0 || exact.clientOrderId() == null || exact.symbol() == null
            || exact.originalQuantity() == null || exact.executedQuantity() == null || exact.executedQuantity().signum() <= 0
            || exact.originalQuantity().compareTo(exact.executedQuantity()) != 0
            || exact.averagePrice() == null || exact.averagePrice().signum() <= 0 || exact.updateTime() == null) return null;
        var matching = proof.positions.stream().filter(p -> exact.symbol().equalsIgnoreCase(p.symbol()) && leg.equals(p.side())).toList();
        if (matching.size() != 1) return null;
        var position = matching.getFirst();
        if (position.quantity() == null || ("LONG".equals(leg) ? position.quantity().signum() <= 0 : position.quantity().signum() >= 0)
            || position.quantity().abs().compareTo(exact.executedQuantity()) != 0
            || position.entryPrice() == null || position.entryPrice().compareTo(exact.averagePrice()) != 0
            || !leverage.equals(position.leverage()) || position.updateTime() == null || position.updateTime().isBefore(exact.updateTime())
            || !proof.used.compareAndSet(false, true)) return null;
        try {
            // Same lock, credential version, private-event generation and cross-node persisted watermark
            // as a direct fresh recovery. Never infer flatness from the pre-read.
            var accountLock = positionLock(credential.getId());
            accountLock.lock();
            try {
                // Do not hold the private-event fence while waiting for another account writer.
                if (System.nanoTime() - proof.finishedNanos > TimeUnit.SECONDS.toNanos(1)
                    || !testnetOpeningReadFence.runIfCurrent(credential.getId(), proof.privateGeneration, () ->
                        commitPositionSnapshot(credential, proof.account, proof.positions, proof.fetchStartedAt,
                            proof.generation, proof.runtimeGeneration, "open-recovery:overlapped"))) return null;
            } finally { accountLock.unlock(); }
            log.info("双向精确开仓成交与持仓查询并行核验成功 credentialId={} symbol={} leg={} orderId={}",
                credential.getId(), exact.symbol(), leg, exact.orderId());
            return proof.positions;
        } catch (SnapshotSupersededException stale) {
            return null;
        }
    }

    /** A read-only terminal view of an already committed full account snapshot. Never fetches REST. */
    public record VerifiedAccountDisplay(ExchangeGateway.AccountSnapshot account,
                                         List<ExchangeGateway.PositionSnapshot> positions, Instant verifiedAt) { }

    public java.util.Optional<VerifiedAccountDisplay> cachedAccountDisplay(QuantCredential credential) {
        if (credential == null || credential.getId() == null || !"0".equals(credential.getStatus())) {
            return java.util.Optional.empty();
        }
        Long id = credential.getId();
        var cached = runtimePositionSnapshots.get(id);
        if (cached == null || !accountReadKey(credential).equals(cached.identity())) return java.util.Optional.empty();
        Duration age = Duration.between(cached.fetchedAt(), Instant.now());
        if (age.isNegative() || age.compareTo(RUNTIME_POSITION_CACHE_AGE) > 0
            || positionGeneration(id) != cached.positionGeneration() || runtimeSnapshotGeneration(id) != cached.runtimeGeneration()
            || ("LIVE".equalsIgnoreCase(credential.getRunMode()) && (positionFreshness == null || !positionFreshness.fresh(id)))
            || runtimePositionSnapshots.get(id) != cached) return java.util.Optional.empty();
        return java.util.Optional.of(new VerifiedAccountDisplay(cached.account(), cached.positions(), cached.fetchedAt()));
    }

    /** Invalidate the in-memory account snapshot after a private-stream event. */
    public void invalidateRuntimePositionSnapshot(Long credentialId) {
        if (credentialId != null) {
            var accountLock = positionLock(credentialId);
            accountLock.lock();
            try {
                runtimeSnapshotGenerations.computeIfAbsent(credentialId, ignored -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
                runtimePositionSnapshots.remove(credentialId);
            } finally {
                accountLock.unlock();
            }
        }
    }

    private List<ExchangeGateway.PositionSnapshot> refreshAccountPositionSnapshot(QuantCredential credential, String trigger) {
        return loadAccountPositionSnapshot(credential, trigger, false, false).positions();
    }

    private AccountPositionSnapshot loadAccountPositionSnapshot(QuantCredential credential, String trigger, boolean reuseFresh, boolean refreshAccount) {
        return loadAccountPositionSnapshot(credential, trigger, reuseFresh, refreshAccount, true);
    }

    private AccountPositionSnapshot loadAccountPositionSnapshot(QuantCredential credential, String trigger,
            boolean reuseFresh, boolean refreshAccount, boolean deferOnSuperseded) {
        if (credential == null || credential.getId() == null) {
            throw new IllegalArgumentException("账户持仓快照必须提供凭证");
        }
        long credentialId = credential.getId();
        AccountReadKey identity = accountReadKey(credential);
        long generation = positionGeneration(credentialId);
        long runtimeGeneration = runtimeSnapshotGeneration(credentialId);
        CachedPositionSnapshot cached = runtimePositionSnapshots.get(credentialId);
        if (reuseFresh && cached != null && identity.equals(cached.identity()) && cached.positionGeneration() == generation
            && cached.runtimeGeneration() == runtimeGeneration
            && Duration.between(cached.fetchedAt(), Instant.now()).compareTo(RUNTIME_POSITION_CACHE_AGE) <= 0
            && (!"LIVE".equalsIgnoreCase(credential.getRunMode()) || positionFreshness == null || positionFreshness.fresh(credentialId))) {
            ExchangeGateway.AccountSnapshot account = refreshAccount
                ? queryAccountSnapshotShared(credential)
                : cached.account();
            AccountPositionSnapshot snapshot = new AccountPositionSnapshot(account, cached.positions(), generation, runtimeGeneration, identity);
            if (positionGeneration(credentialId) == generation && runtimeSnapshotGeneration(credentialId) == runtimeGeneration
                && (!"LIVE".equalsIgnoreCase(credential.getRunMode()) || positionFreshness == null || positionFreshness.fresh(credentialId))) {
                log.debug("复用可信账户持仓快照 credentialId={} trigger={} ageMs={}", credentialId, trigger,
                    Duration.between(cached.fetchedAt(), Instant.now()).toMillis());
                return snapshot;
            }
        }
        CompletableFuture<AccountPositionSnapshot> created = new CompletableFuture<>();
        CompletableFuture<AccountPositionSnapshot> existing = positionRefreshes.putIfAbsent(credentialId, created);
        if (existing != null) {
            long waitStartedAt = System.nanoTime();
            AccountPositionSnapshot snapshot;
            try {
                snapshot = joinPositionRefresh(existing);
            } catch (SnapshotSupersededException ex) {
                // The owner completes the failed future before removing it in finally; a waiting
                // recovery must not rejoin the same already-invalid fetch on its one retry.
                positionRefreshes.remove(credentialId, existing);
                throw ex;
            }
            log.debug("等待共享账户持仓快照 credentialId={} trigger={} waitMs={}", credentialId, trigger,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStartedAt));
            if (!identity.equals(snapshot.identity()) || positionGeneration(credentialId) != snapshot.positionGeneration()
                || runtimeSnapshotGeneration(credentialId) != snapshot.runtimeGeneration()) {
                positionRefreshes.remove(credentialId, existing);
                throw new SnapshotSupersededException("共享账户持仓快照在使用前已失效");
            }
            // The in-flight position refresh already queried the account balance; reuse
            // that same fresh account fact instead of issuing another ACCOUNT request.
            return snapshot;
        }
        try {
            // Another refresh may have completed after the initial cache check but before
            // this thread became the in-flight owner. Reuse that committed position fact
            // instead of issuing a second queryPositions request.
            generation = positionGeneration(credentialId);
            runtimeGeneration = runtimeSnapshotGeneration(credentialId);
            cached = runtimePositionSnapshots.get(credentialId);
            if (reuseFresh && cached != null && identity.equals(cached.identity()) && cached.positionGeneration() == generation
                && cached.runtimeGeneration() == runtimeGeneration
                && Duration.between(cached.fetchedAt(), Instant.now()).compareTo(RUNTIME_POSITION_CACHE_AGE) <= 0
                && (!"LIVE".equalsIgnoreCase(credential.getRunMode()) || positionFreshness == null || positionFreshness.fresh(credentialId))) {
                ExchangeGateway.AccountSnapshot account = refreshAccount
                    ? queryAccountSnapshotShared(credential)
                    : cached.account();
                if (positionGeneration(credentialId) == generation && runtimeSnapshotGeneration(credentialId) == runtimeGeneration
                    && (!"LIVE".equalsIgnoreCase(credential.getRunMode()) || positionFreshness == null || positionFreshness.fresh(credentialId))) {
                    AccountPositionSnapshot snapshot = new AccountPositionSnapshot(account, cached.positions(), generation, runtimeGeneration, identity);
                    log.debug("复用并发刷新已提交的账户持仓快照 credentialId={} trigger={} ageMs={}", credentialId, trigger,
                        Duration.between(cached.fetchedAt(), Instant.now()).toMillis());
                    created.complete(snapshot);
                    return snapshot;
                }
            }
            LocalDateTime fetchStartedAt = LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai"));
            long snapshotStartedAt = System.nanoTime();
            // TESTNET post-FILLED recovery can overlap the two independent authenticated reads.
            // Keep the same generation, credential and watermark fences and commit neither on failure.
            // LIVE recovery keeps its previously validated request order.
            boolean parallel = ("runtime-reconcile".equals(trigger) || "full-reconcile".equals(trigger)
                || "scheduled-or-event".equals(trigger) || "TESTNET".equalsIgnoreCase(credential.getRunMode())
                    && ("open-recovery".equals(trigger) || "open-recovery:retry".equals(trigger)))
                && !TransactionSynchronizationManager.isActualTransactionActive();
            boolean openingProtection = parallel && "TESTNET".equalsIgnoreCase(credential.getRunMode())
                && ("open-recovery".equals(trigger) || "open-recovery:retry".equals(trigger));
            AccountPositionReads reads = readAccountPositions(identity, parallel, openingProtection);
            var account = reads.account().value();
            var snapshots = reads.positions().value();
            long accountQueryMs = reads.account().elapsedMs();
            long positionQueryMs = reads.positions().elapsedMs();
            if (!identity.equals(accountReadKey(credential))) {
                throw new SnapshotSupersededException("账户凭证已变化，丢弃本次账户与持仓查询", true);
            }
            long commitStartedAt = System.nanoTime();
            commitPositionSnapshot(credential, account, snapshots, fetchStartedAt, generation, runtimeGeneration, trigger);
            long commitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - commitStartedAt);
            log.info("账户级持仓快照耗时拆分 credentialId={} runMode={} trigger={} accountQueryMs={} positionQueryMs={} commitMs={} totalMs={}",
                credentialId, credential.getRunMode(), trigger, accountQueryMs, positionQueryMs, commitMs,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - snapshotStartedAt));
            synchronized (positionRetryTasks) {
                positionRetryAttempts.remove(credentialId);
            }
            AccountPositionSnapshot result = new AccountPositionSnapshot(account, snapshots, generation, runtimeGeneration, identity);
            created.complete(result);
            return result;
        } catch (SnapshotSupersededException ex) {
            // 私有流事件/其他更新已使本次快照过期：不能提交旧快照，也不能把它当成交易所故障。
            // 同时安排一个按 credential 合并的只读刷新，避免仅依赖策略行情事件触发恢复，
            // 否则低流动性交易对可能长期停留在 POSITION_FACTS_UNVERIFIED。
            if (deferOnSuperseded && !ex.credentialObsolete()) {
                schedulePositionSnapshotRetry(credential, trigger + ":superseded", 1_000L);
            }
            created.completeExceptionally(ex);
            throw ex;
        } catch (RuntimeException ex) {
            long retryAfterMillis = snapshotRetryAfterMillis(ex);
            if (retryAfterMillis > 0) {
                schedulePositionSnapshotRetry(credential, trigger, retryAfterMillis);
            }
            failureRecorder.record(credentialId, ex.getMessage());
            created.completeExceptionally(ex);
            throw ex;
        } catch (Error error) {
            created.completeExceptionally(error);
            throw error;
        } finally {
            positionRefreshes.remove(credentialId, created);
        }
    }

    private record TimedRead<T>(T value, long elapsedMs) { }
    private record AccountPositionReads(TimedRead<ExchangeGateway.AccountSnapshot> account,
                                        TimedRead<List<ExchangeGateway.PositionSnapshot>> positions) { }

    private static <T> TimedRead<T> timedRead(java.util.function.Supplier<T> read) {
        long start = System.nanoTime();
        return new TimedRead<>(read.get(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }

    private static <T> T awaitRead(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof RuntimeException runtimeFailure) throw runtimeFailure;
            if (failure.getCause() instanceof Error error) throw error;
            throw failure;
        }
    }

    private AccountPositionReads readAccountPositions(AccountReadKey identity,
                                                     boolean parallel, boolean openingProtection) {
        // Use a distinct lane only for authenticated TESTNET opening recovery. The outer
        // opening/refresh single-flight and the original commit fences remain unchanged.
        java.util.function.Supplier<TimedRead<ExchangeGateway.AccountSnapshot>> account =
            () -> timedRead(() -> openingProtection ? java.util.Objects.requireNonNull(
                org.dromara.quant.execution.TradeTimingTelemetry.observeRead(identity.exchangeCredential().runMode(),"OPENING_ACCOUNT", "REQUEST",
                    String.valueOf(identity.credentialId()), null, () -> gateway.queryAccountForOpeningProtection(identity.exchangeCredential())),
                "Binance account snapshot missing")
                : queryAccountSnapshotShared(identity));
        java.util.function.Supplier<TimedRead<List<ExchangeGateway.PositionSnapshot>>> positions =
            () -> timedRead(() -> openingProtection ? List.copyOf(java.util.Objects.requireNonNull(
                org.dromara.quant.execution.TradeTimingTelemetry.observeRead(identity.exchangeCredential().runMode(),"OPENING_POSITIONS", "REQUEST",
                    String.valueOf(identity.credentialId()), null, () -> gateway.queryPositionsForOpeningProtection(identity.exchangeCredential())),
                "Binance full position snapshot missing"))
                : positionSnapshotQuery.query(identity.credentialId(), identity.exchangeCredential()));
        if (!parallel) return new AccountPositionReads(account.get(), positions.get());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var accountFuture = CompletableFuture.supplyAsync(account, executor);
            var positionFuture = CompletableFuture.supplyAsync(positions, executor);
            return new AccountPositionReads(awaitRead(accountFuture), awaitRead(positionFuture));
        }
    }

    private long snapshotRetryAfterMillis(RuntimeException failure) {
        if (failure instanceof ExchangeMarketPort.RequestDeferredException deferred) {
            if ("INTERRUPTED".equals(deferred.reason()) || "MANUAL_BLOCK".equals(deferred.reason())) {
                return 0L;
            }
            return deferred.retryAfterMillis();
        }
        if (failure instanceof ExchangeMarketPort.RateLimitException rateLimited) {
            return rateLimited.retryAfterMillis();
        }
        return 0L;
    }

    /** Coalesce a delayed, read-only account snapshot retry for each credential. */
    private void schedulePositionSnapshotRetry(QuantCredential credential, String trigger, long retryAfterMillis) {
        if (credential == null || credential.getId() == null || "PAPER".equalsIgnoreCase(credential.getRunMode())) {
            return;
        }
        long credentialId = credential.getId();
        synchronized (positionRetryTasks) {
            ScheduledFuture<?> current = positionRetryTasks.get(credentialId);
            if (positionRetryRunning.contains(credentialId) || current != null && !current.isDone()) {
                return;
            }
            int retryAttempt = positionRetryAttempts.merge(credentialId, 1, Integer::sum);
            long backoffMillis = Math.min(30_000L, 1_000L << Math.min(retryAttempt - 1, 5));
            long delay = Math.max(Math.max(1_000L, retryAfterMillis), backoffMillis);
            ScheduledFuture<?> scheduled = positionRetryExecutor.schedule(() -> {
                synchronized (positionRetryTasks) {
                    positionRetryTasks.remove(credentialId);
                    positionRetryRunning.add(credentialId);
                }
                boolean failed = false;
                try {
                    refreshAccountPositionSnapshot(credential, "retry:" + trigger);
                } catch (RuntimeException retryFailure) {
                    if (retryFailure instanceof SnapshotSupersededException superseded && superseded.credentialObsolete()) {
                        synchronized (positionRetryTasks) { positionRetryAttempts.remove(credentialId); }
                        log.info("旧凭证持仓快照重试已终止，等待最新凭证刷新 credentialId={}", credentialId);
                    } else {
                        failed = true;
                        log.warn("账户持仓快照延迟重试仍未成功 credentialId={} trigger={} errorType={}",
                            credentialId, trigger, retryFailure.getClass().getSimpleName());
                    }
                } finally {
                    synchronized (positionRetryTasks) {
                        positionRetryRunning.remove(credentialId);
                    }
                }
                if (failed) {
                    schedulePositionSnapshotRetry(credential, trigger, 1_000L);
                }
            }, delay, TimeUnit.MILLISECONDS);
            positionRetryTasks.put(credentialId, scheduled);
            log.info("已安排账户持仓快照延迟重试 credentialId={} trigger={} retryAfterMs={} retryAttempt={}",
                credentialId, trigger, delay, retryAttempt);
        }
    }

    @PreDestroy
    public void shutdownPositionSnapshotRetries() {
        positionRetryExecutor.shutdownNow();
        synchronized (positionRetryTasks) {
            positionRetryTasks.values().forEach(task -> task.cancel(false));
            positionRetryTasks.clear();
            positionRetryAttempts.clear();
        }
    }

    private ExchangeGateway.AccountSnapshot queryAccountSnapshotShared(QuantCredential credential) {
        return queryAccountSnapshotShared(accountReadKey(credential));
    }

    private ExchangeGateway.AccountSnapshot queryAccountSnapshotShared(AccountReadKey key) {
        CompletableFuture<ExchangeGateway.AccountSnapshot> created = new CompletableFuture<>();
        CompletableFuture<ExchangeGateway.AccountSnapshot> existing = accountRefreshes.putIfAbsent(key, created);
        if (existing != null) {
            try {
                return existing.join();
            } catch (CompletionException ex) {
                if (ex.getCause() instanceof RuntimeException runtimeException) {
                    throw runtimeException;
                }
                throw ex;
            }
        }
        try {
            ExchangeGateway.AccountSnapshot snapshot = java.util.Objects.requireNonNull(
                gateway.queryAccountForPosition(key.exchangeCredential()), "Binance account snapshot missing");
            created.complete(snapshot);
            return snapshot;
        } catch (RuntimeException | Error ex) {
            created.completeExceptionally(ex);
            throw ex;
        } finally {
            accountRefreshes.remove(key, created);
        }
    }

    private AccountPositionSnapshot joinPositionRefresh(CompletableFuture<AccountPositionSnapshot> refresh) {
        try {
            return refresh.join();
        } catch (CompletionException ex) {
            if (ex.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw ex;
        }
    }

    /**
     * Persist one symbol snapshot through the same account lock and cross-node fence as a full snapshot.
     * A symbol snapshot only changes that symbol; it must never be treated as a complete account snapshot.
     */
    public void syncSymbolPositionSnapshot(QuantCredential credential, String symbol, List<ExchangeGateway.PositionSnapshot> snapshots, LocalDateTime fetchStartedAt,
                                           long eventGeneration) {
        if (credential == null || credential.getId() == null) {
            throw new IllegalArgumentException("交易对持仓快照必须提供凭证");
        }
        syncSymbolPositionSnapshot(credential, symbol, snapshots, fetchStartedAt, eventGeneration, runtimeSnapshotGeneration(credential.getId()));
    }

    private void syncSymbolPositionSnapshot(QuantCredential credential, String symbol, List<ExchangeGateway.PositionSnapshot> snapshots, LocalDateTime fetchStartedAt,
                                            long eventGeneration, long runtimeGeneration) {
        if (credential == null || credential.getId() == null || symbol == null || symbol.isBlank() || snapshots == null || fetchStartedAt == null) {
            throw new IllegalArgumentException("必须提供完整的交易对持仓快照元数据");
        }
        long generation = eventGeneration;
        var accountLock = positionLock(credential.getId());
        accountLock.lock();
        try {
            if (positionFreshness != null && positionFreshness.generation(credential.getId()) != generation) {
                throw new SnapshotSupersededException();
            }
            if (runtimeSnapshotGeneration(credential.getId()) != runtimeGeneration) {
                throw new SnapshotSupersededException("Binance 交易对持仓快照已被私有数据流事件取代");
            }
            transaction.executeWithoutResult(status -> {
                if (openCapacityMapper != null && openCapacityMapper.lockCredential(credential.getId()).isEmpty()) {
                    throw new IllegalStateException("无法锁定凭证以获取交易对持仓快照");
                }
                lockLivePositionWriter(credential);
                if (snapshotFence != null) {
                    snapshotFence.ensure(credential.getId());
                    LocalDateTime previous = snapshotFence.lockAndRead(credential.getId());
                    if (previous != null && previous.isAfter(fetchStartedAt)) {
                        throw new SnapshotSupersededException("Binance 交易对持仓快照已被其他节点取代");
                    }
                }
                if (positionFreshness != null && positionFreshness.generation(credential.getId()) != generation) {
                    throw new SnapshotSupersededException();
                }
                syncSymbolPosition(credential, symbol, snapshots);
                if (snapshotFence != null && snapshotFence.advance(credential.getId(), fetchStartedAt) != 1) {
                    throw new IllegalStateException("交易对持仓快照版本栅栏推进失败");
                }
            });
            // A symbol snapshot is a partial account fact. Invalidate the cached full snapshot,
            // but do not advance its generation: the persisted snapshot fence rejects an older
            // in-flight full snapshot without invalidating unrelated account-wide refreshes.
            runtimePositionSnapshots.remove(credential.getId());
        } finally {
            accountLock.unlock();
        }
    }

    /**
     * Fetch and persist a symbol snapshot while serializing same-process requests for this account.
     */
    public List<ExchangeGateway.PositionSnapshot> refreshSymbolPosition(QuantCredential credential, String symbol, ExchangeGateway.Credential exchangeCredential) {
        if (credential == null || credential.getId() == null || symbol == null || symbol.isBlank() || exchangeCredential == null) {
            throw new IllegalArgumentException("必须提供凭证、交易对和交易所凭证");
        }
        String normalizedSymbol = symbol.trim().toUpperCase(Locale.ROOT);
        SymbolPositionQueryKey key = new SymbolPositionQueryKey(credential.getId(), normalizedSymbol, exchangeCredential);
        CompletableFuture<List<ExchangeGateway.PositionSnapshot>> created = new CompletableFuture<>();
        CompletableFuture<List<ExchangeGateway.PositionSnapshot>> running = symbolPositionRefreshes.putIfAbsent(key, created);
        if (running != null) {
            try {
                return running.get(15, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new ExchangeMarketPort.RequestDeferredException();
            } catch (java.util.concurrent.TimeoutException ex) {
                throw new ExchangeMarketPort.RequestDeferredException();
            } catch (java.util.concurrent.ExecutionException ex) {
                if (ex.getCause() instanceof RuntimeException error) {
                    throw error;
                }
                if (ex.getCause() instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException("交易对持仓查询失败");
            }
        }
        try {
            LocalDateTime fetchStartedAt = LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai"));
            long generation = positionGeneration(credential.getId());
            long runtimeGeneration = runtimeSnapshotGeneration(credential.getId());
            final List<ExchangeGateway.PositionSnapshot> snapshots;
            try {
                snapshots = List.copyOf(java.util.Objects.requireNonNull(gateway.queryPositions(exchangeCredential, normalizedSymbol),
                    "Binance symbol position snapshot missing"));
            } catch (SnapshotSupersededException ex) {
                // A newer private-stream fact won the race. Schedule a fresh read-only snapshot
                // rather than leaving the strategy blocked until another market event arrives.
                schedulePositionSnapshotRetry(credential, "symbol:" + normalizedSymbol + ":superseded", 1_000L);
                throw ex;
            } catch (RuntimeException ex) {
                long retryAfterMillis = snapshotRetryAfterMillis(ex);
                if (retryAfterMillis > 0) {
                    schedulePositionSnapshotRetry(credential, "symbol:" + normalizedSymbol, retryAfterMillis);
                }
                throw ex;
            }
            try {
                syncSymbolPositionSnapshot(credential, normalizedSymbol, snapshots, fetchStartedAt, generation, runtimeGeneration);
            } catch (SnapshotSupersededException ex) {
                // Supersession is detected at commit time, after the REST read. Retry the whole
                // read/commit cycle so the latest facts can converge without waiting for market data.
                schedulePositionSnapshotRetry(credential, "symbol:" + normalizedSymbol + ":superseded", 1_000L);
                throw ex;
            }
            created.complete(snapshots);
            return snapshots;
        } catch (RuntimeException | Error ex) {
            created.completeExceptionally(ex);
            throw ex;
        } finally {
            symbolPositionRefreshes.remove(key, created);
        }
    }

    /**
     * 对账指定交易对持仓，保留无法唯一归属的原始策略份额。
     */
    private void syncSymbolPosition(QuantCredential credential, String symbol, List<ExchangeGateway.PositionSnapshot> snapshots) {
        if (snapshots.stream().anyMatch(snapshot -> !symbol.equalsIgnoreCase(snapshot.symbol()))) {
            throw new IllegalStateException("Binance 返回了请求交易对之外的持仓：" + symbol);
        }
        List<ExchangeGateway.PositionSnapshot> symbolFacts = snapshots.stream().filter(snapshot -> symbol.equalsIgnoreCase(snapshot.symbol())).toList();
        long nonZeroCount = symbolFacts.stream().filter(snapshot -> snapshot.quantity() != null && snapshot.quantity().signum() != 0).count();
        if (nonZeroCount > 1) {
            throw new IllegalStateException("同一凭证同一交易对存在多个非零持仓方向，拒绝自动接管: " + symbol);
        }
        syncPositions(credential, symbolFacts, symbol);
    }

    /**
     * Query Binance outside of a transaction; persist complete facts independently per symbol.
     * A failed symbol must not roll back completed history windows for other symbols.
     */
    private void releaseClosedTestnetHedgeCapacity(QuantCredential credential, AccountPositionSnapshot snapshot,
            LocalDateTime readNotBefore, Long privateGeneration) {
        if (!"TESTNET".equalsIgnoreCase(credential.getRunMode()) || !"0".equals(credential.getStatus())
            || credential.getCredentialRuntimeVersion() == null || openCapacityMapper == null || snapshotFence == null
            || testnetOpeningReadFence == null || privateGeneration == null || readNotBefore == null) return;
        Long id = credential.getId();
        CachedPositionSnapshot cached = runtimePositionSnapshots.get(id);
        // The existing TESTNET runtime listener is not installed on a fully stopped strategy.
        // Do not infer private-event freshness from a cached position snapshot or disconnected stream.
        if (!currentCapacitySnapshot(credential, snapshot, cached) || cached.fetchStartedAt().isBefore(readNotBefore)
            || !Objects.equals(privateGeneration, testnetOpeningReadFence.capture(id))) return;
        try {
            Set<Map<String, Object>> candidates = flatHedgeCapacitySlots(id, cached);
            if (candidates.isEmpty()) return;
            var lock = positionLock(id);
            if (!lock.tryLock()) return; // Never wait behind a protection/position refresh.
            try {
                Runnable release = () -> {
                    long started = System.nanoTime();
                    Integer changed = transaction.execute(status -> {
                        if (!currentCapacitySnapshot(credential, snapshot, cached)
                            || !Objects.equals(credential.getCredentialRuntimeVersion(), openCapacityMapper.lockCredentialRuntimeVersion(id))) return 0;
                        LocalDateTime watermark = snapshotFence.lockAndRead(id);
                        if (!Objects.equals(watermark, cached.fetchStartedAt().truncatedTo(java.time.temporal.ChronoUnit.MICROS))
                            || !currentCapacitySnapshot(credential, snapshot, cached)) return 0;
                        Set<Map<String, Object>> current = flatHedgeCapacitySlots(id, cached);
                        current.retainAll(candidates);
                        int count = 0;
                        for (var candidate : current) {
                            count += openCapacityMapper.release(id, (String) candidate.get("idempotency_key"));
                        }
                        if (!currentCapacitySnapshot(credential, snapshot, cached)) throw new SnapshotSupersededException();
                        return count;
                    });
                    if (changed != null && changed > 0) log.info("Closed TESTNET hedge capacity recovered credentialId={} count={} transactionMs={}",
                        id, changed, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                };
                testnetOpeningReadFence.runIfCurrent(id, privateGeneration, () -> {
                    if (positionFreshness == null) release.run();
                    else positionFreshness.runIfGenerationUnchanged(id, cached.positionGeneration(), release);
                });
            } finally {
                lock.unlock();
            }
        } catch (RuntimeException unavailable) {
            log.warn("Closed TESTNET hedge capacity recovery deferred credentialId={} errorType={}", id, unavailable.getClass().getSimpleName());
        }
    }

    private boolean currentCapacitySnapshot(QuantCredential credential, AccountPositionSnapshot snapshot, CachedPositionSnapshot cached) {
        if (cached == null || cached.fetchStartedAt() == null || snapshot.positions() == null || cached.positions() == null) return false;
        Long id = credential.getId();
        Duration age = Duration.between(cached.fetchedAt(), Instant.now());
        return !age.isNegative() && age.compareTo(RUNTIME_POSITION_CACHE_AGE) <= 0
            && cached.identity().equals(snapshot.identity()) && cached.identity().equals(accountReadKey(credential))
            && cached.positionGeneration() == snapshot.positionGeneration() && cached.runtimeGeneration() == snapshot.runtimeGeneration()
            && positionGeneration(id) == cached.positionGeneration() && runtimeSnapshotGeneration(id) == cached.runtimeGeneration()
            && runtimePositionSnapshots.get(id) == cached && cached.positions().equals(snapshot.positions())
            && cached.positions().stream().allMatch(p -> p != null && p.symbol() != null && !p.symbol().isBlank() && p.quantity() != null);
    }

    private Set<Map<String, Object>> flatHedgeCapacitySlots(Long id, CachedPositionSnapshot cached) {
        Set<Map<String, Object>> result = new HashSet<>();
        for (var slot : openCapacityMapper.closedTestnetHedgeCapacitySlots(id)) {
            if (!(slot.get("idempotency_key") instanceof String key) || key.isBlank()
                || !(slot.get("symbol") instanceof String symbol) || symbol.isBlank()) continue;
            if (cached.positions().stream().noneMatch(p -> symbol.equalsIgnoreCase(p.symbol()) && p.quantity().signum() != 0)) {
                result.add(Map.of("idempotency_key", key, "symbol", symbol));
            }
        }
        return result;
    }

    public void reconcileCredential(QuantCredential credential, int historyHours) {
        try {
            ExchangeGateway.Credential exchangeCredential = new ExchangeGateway.Credential(credential.getApiKey(), credential.getSecretKey(),
                credential.getSignatureType(), credential.getRunMode());
            Long capacityPrivateGeneration = "TESTNET".equalsIgnoreCase(credential.getRunMode()) && testnetOpeningReadFence != null
                ? testnetOpeningReadFence.capture(credential.getId()) : null;
            LocalDateTime capacityReadNotBefore = capacityPrivateGeneration == null ? null : LocalDateTime.now(java.time.ZoneId.of("Asia/Shanghai"));
            AccountPositionSnapshot snapshot = loadAccountPositionSnapshot(credential, "full-reconcile", true, true);
            releaseClosedTestnetHedgeCapacity(credential, snapshot, capacityReadNotBefore, capacityPrivateGeneration);
            Instant now = Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(credential.getRunMode()));
            ExchangeGateway.TimeRange range = new ExchangeGateway.TimeRange(now.minus(Duration.ofHours(Math.max(1, historyHours))), now);

            List<ExchangeGateway.OrderSnapshot> openOrders = List.of();
            ExchangeMarketPort.RequestDeferredException deferredAccountRead = null;
            try {
                openOrders = List.copyOf(gateway.queryOrders(exchangeCredential, null));
            } catch (ExchangeMarketPort.RequestDeferredException deferred) {
                deferredAccountRead = deferred;
                log.warn("Binance 活动订单查询被本地 REST 调度器延期；继续推进历史成交游标 credentialId={} kind={} reason={} retryAfterMs={}",
                    credential.getId(), deferred.kind(), deferred.reason(), deferred.retryAfterMillis());
            }
            log.info("周期账户对账历史订单查询 credentialId={} historyHours={} rangeStart={} rangeEnd={} mode=PERIODIC",
                credential.getId(), historyHours, range.from(), range.to());
            List<ExchangeGateway.OrderSnapshot> history = List.of();
            ExchangeMarketPort.RequestDeferredException deferredHistoryRead = null;
            try {
                history = ExchangeHistoryCollector.collect(range.from(), range.to(), pageRange ->
                    gateway.queryOrderHistory(exchangeCredential, null, pageRange, 1000L));
            } catch (ExchangeMarketPort.RequestDeferredException deferred) {
                deferredHistoryRead = deferred;
                log.warn("Binance 历史订单查询被本地 REST 调度器延期；继续核对已有交易对成交事实 credentialId={} kind={} reason={} retryAfterMs={}",
                    credential.getId(), deferred.kind(), deferred.reason(), deferred.retryAfterMillis());
            }

            int fillHistoryBacklogSymbols = syncHistoricalSymbolFacts(credential, exchangeCredential, snapshot.positions(),
                openOrders, history, range);

            int unmatchedProtections = 0;
            boolean protectionSyncDeferred = deferredAccountRead != null;
            ExchangeMarketPort.RequestDeferredException deferredAccountFacts =
                deferredAccountRead != null ? deferredAccountRead : deferredHistoryRead;
            if (deferredAccountRead == null) {
                try {
                    unmatchedProtections = syncAccountProtectionFacts(credential, exchangeCredential, snapshot.positions());
                } catch (ExchangeMarketPort.RequestDeferredException deferred) {
                    protectionSyncDeferred = true;
                    if (deferredAccountFacts == null) {
                        deferredAccountFacts = deferred;
                    }
                    log.warn("账户级保护单查询被本地 REST 调度器延期；本轮订单/成交事实已独立提交 credentialId={} kind={} reason={} retryAfterMs={}",
                        credential.getId(), deferred.kind(), deferred.reason(), deferred.retryAfterMillis());
                }
            }
            final boolean accountOrdersDeferred = deferredAccountRead != null;
            final boolean historyOrdersDeferred = deferredHistoryRead != null;
            final boolean accountProtectionsDeferred = protectionSyncDeferred;
            final int unmatchedProtectionCount = unmatchedProtections;
            final ExchangeMarketPort.RequestDeferredException deferredToRetry = deferredAccountFacts;

            LocalDateTime storedIncomeCursor = incomeSyncCursors.selectLastCompleteTo(credential.getId());
            Instant incomeFrom = initialRetainedHistoryStart(now, storedIncomeCursor);
            Instant incomeTo = range.to();
            if (incomeFrom.isAfter(incomeTo)) {
                throw new IllegalStateException("Binance 收入历史游标位于未来时间，拒绝跳过财务事件：credentialId="
                    + credential.getId() + ", cursor=" + storedIncomeCursor);
            }
            boolean incomeHistoryUnavailable = incomeHistoryCursorOutOfRetention(incomeTo, storedIncomeCursor);
            if (incomeHistoryUnavailable) {
                Instant earliestRetainedIncomeTime = incomeTo.atZone(ZoneOffset.UTC).minusMonths(3).toInstant();
                log.error("Binance 收入历史游标超出最近三个月可查询范围；保留原游标且不查询/推进财务事件 credentialId={} cursor={} earliestRetainedTime={}",
                    credential.getId(), storedIncomeCursor, earliestRetainedIncomeTime);
            }
            boolean incomeHistoryBacklog = !incomeHistoryUnavailable
                && Duration.between(incomeFrom, incomeTo).compareTo(INCOME_HISTORY_RECONCILE_WINDOW) > 0;
            if (incomeHistoryBacklog) {
                incomeTo = incomeFrom.plus(INCOME_HISTORY_RECONCILE_WINDOW);
            }
            List<ExchangeGateway.IncomeSnapshot> income = !incomeHistoryUnavailable && incomeFrom.isBefore(incomeTo)
                ? incomeCollector.collect(exchangeCredential, new ExchangeGateway.TimeRange(incomeFrom, incomeTo))
                : List.of();
            LocalDateTime incomeCursorEnd = LocalDateTime.ofInstant(incomeTo, ZoneOffset.UTC);

            boolean[] financialLedgerConflict = {false};
            Set<String> retryDirtySymbols = new LinkedHashSet<>();
            transaction.executeWithoutResult(status -> {
                if ("LIVE".equalsIgnoreCase(credential.getRunMode())) {
                    StrategyFillJournalService.RetryResult retryResult = fillJournal.retryPendingWithChanges(credential.getId());
                    retryDirtySymbols.addAll(retryResult.dirtySymbols());
                    if (tradeCycleProjectionService != null) {
                        retryResult.dirtySymbols().forEach(symbol -> tradeCycleProjectionService.markDirty(credential.getId(), symbol));
                    }
                }
                try {
                    if (!incomeHistoryUnavailable) {
                        syncFinancialEvents(credential, income);
                    }
                    financialEventMapper.backfillStrategyAttributionFromExactTrades(credential.getId());
                    if (!incomeHistoryUnavailable) {
                        incomeSyncCursorService.advance(credential.getId(), incomeCursorEnd);
                    }
                } catch (FinancialLedgerConflictException ex) {
                    // Preserve already persisted symbol facts and do not advance a conflicting income cursor.
                    financialLedgerConflict[0] = true;
                    log.error("Binance 财务事件账本冲突；已保留本轮成交同步结果且不推进财务游标 credentialId={} cursorEnd={}",
                        credential.getId(), incomeCursorEnd, ex);
                }

                long unattributedFills = "LIVE".equalsIgnoreCase(credential.getRunMode())
                    ? fillJournal.countUnresolved(credential.getId()) : 0L;
                boolean degraded = unmatchedProtectionCount > 0 || unattributedFills > 0 || fillHistoryBacklogSymbols > 0
                    || incomeHistoryBacklog || incomeHistoryUnavailable || financialLedgerConflict[0] || accountOrdersDeferred
                    || historyOrdersDeferred || accountProtectionsDeferred;
                if (degraded) {
                    reconcileMapper.insert(record(credential.getId(), "DEGRADED",
                        "{\"unmatchedLiveProtections\":" + unmatchedProtectionCount + ",\"unattributedFills\":" + unattributedFills
                            + ",\"fillHistoryBacklogSymbols\":" + fillHistoryBacklogSymbols + ",\"incomeHistoryBacklog\":" + incomeHistoryBacklog
                            + ",\"incomeHistoryUnavailable\":" + incomeHistoryUnavailable
                            + ",\"financialLedgerConflict\":" + financialLedgerConflict[0]
                            + ",\"openOrdersSyncDeferred\":" + accountOrdersDeferred
                            + ",\"historyOrdersSyncDeferred\":" + historyOrdersDeferred
                            + ",\"protectionSyncDeferred\":" + accountProtectionsDeferred + "}"));
                } else {
                    reconcileMapper.insert(record(credential.getId(), "SUCCESS", "{}"));
                }
            });

            if (tradeCycleProjectionService != null) {
                for (String symbol : retryDirtySymbols) {
                    tradeCycleProjectionService.projectNow(credential.getId(), symbol);
                }
            }

            if (deferredToRetry != null) {
                throw deferredToRetry;
            }
        } catch (SnapshotSupersededException ex) {
            schedulePositionSnapshotRetry(credential, "full-reconcile:superseded", 1_000L);
            throw ex;
        } catch (RuntimeException ex) {
            failureRecorder.record(credential.getId(), ex.getMessage());
            throw ex;
        }
    }

    public static final class OrderFillFactsPendingException extends IllegalStateException {
        public OrderFillFactsPendingException(Long exchangeOrderId, String detail) {
            super("交易所订单成交事实尚未完整可查 orderId=" + exchangeOrderId + " detail=" + detail);
        }
    }

    /**
     * 对尚未完成策略持仓关联或平仓结算的单笔订单补查精确成交，并复用现有成交账本与归属流水。
     * 网络查询在数据库事务外执行；只有订单成交数量与交易所成交明细完全相等时才落账。
     */
    static boolean recentStrategyEntryNeedsProtection(QuantOrder order, LocalDateTime now) {
        if (order == null || order.getStrategyInstanceId() == null || order.getCreatedAt() == null
            || Boolean.TRUE.equals(order.getReduceOnly()) || Boolean.TRUE.equals(order.getClosePosition())
            || !("LONG".equalsIgnoreCase(order.getPositionSide()) && "BUY".equalsIgnoreCase(order.getSide())
                || "SHORT".equalsIgnoreCase(order.getPositionSide()) && "SELL".equalsIgnoreCase(order.getSide()))) {
            return false;
        }
        LocalDateTime createdAt = order.getCreatedAt();
        // Never promote a historical order merely because it was just imported into the local ledger.
        if (order.getExchangeCreatedAt() != null && order.getExchangeCreatedAt().isBefore(createdAt)) {
            createdAt = order.getExchangeCreatedAt();
        }
        return !createdAt.isBefore(now.minusMinutes(1)) && !createdAt.isAfter(now.plusSeconds(5));
    }

    /** Exact recent native close children unblock remaining-position protection; historical replay stays background. */
    static boolean recentNativeProtectionCloseNeedsVerification(QuantOrder order, LocalDateTime now) {
        if (order == null || !NativeProtectionFillRefetchGuard.isBoundFullChild(order)
            || order.getStrategyInstanceId() == null || order.getExchangeOrderId() == null
            || !order.getIdempotencyKey().endsWith(":" + order.getExchangeOrderId())
            || !"MARKET".equalsIgnoreCase(order.getOrderType())
            || order.getClientOrderId() == null || order.getClientOrderId().isBlank()
            || !("LONG".equalsIgnoreCase(order.getPositionSide()) && "SELL".equalsIgnoreCase(order.getSide())
                || "SHORT".equalsIgnoreCase(order.getPositionSide()) && "BUY".equalsIgnoreCase(order.getSide()))
            || order.getOriginalQuantity() == null || order.getExecutedQuantity() == null
            || order.getExecutedQuantity().signum() <= 0 || order.getOriginalQuantity().compareTo(order.getExecutedQuantity()) != 0
            || order.getCreatedAt() == null || order.getExchangeCreatedAt() == null) return false;
        return !order.getCreatedAt().isBefore(now.minusMinutes(1)) && !order.getCreatedAt().isAfter(now.plusSeconds(5))
            && !order.getExchangeCreatedAt().isBefore(now.minusMinutes(1)) && !order.getExchangeCreatedAt().isAfter(now.plusSeconds(5));
    }

    private static boolean reusableFilledOpenFact(QuantOrder local, String symbol, Long orderId, String clientOrderId,
                                                   ExchangeGateway.OrderSnapshot exact) {
        return reusableFilledOpenFact(local, symbol, orderId, clientOrderId, exact, false);
    }

    private static boolean reusableFilledOpenFact(QuantOrder local, String symbol, Long orderId, String clientOrderId,
                                                   ExchangeGateway.OrderSnapshot exact, boolean allowMissingAcknowledgementFields) {
        return exact != null && clientOrderId != null && orderId.equals(exact.orderId()) && symbol.equalsIgnoreCase(exact.symbol())
            && clientOrderId.equals(exact.clientOrderId()) && "FILLED".equalsIgnoreCase(exact.status())
            && "FILLED".equalsIgnoreCase(local.getStatus()) && "MARKET".equalsIgnoreCase(exact.type())
            && exact.side() != null && exact.side().equalsIgnoreCase(local.getSide())
            && exact.positionSide() != null && exact.positionSide().equalsIgnoreCase(local.getPositionSide())
            && Boolean.FALSE.equals(exact.reduceOnly()) && !Boolean.TRUE.equals(exact.closePosition())
            && exact.originalQuantity() != null && exact.executedQuantity() != null && exact.executedQuantity().signum() > 0
            && local.getOriginalQuantity() != null && local.getExecutedQuantity() != null
            && exact.originalQuantity().compareTo(exact.executedQuantity()) == 0
            && exact.originalQuantity().compareTo(local.getOriginalQuantity()) == 0
            && exact.executedQuantity().compareTo(local.getExecutedQuantity()) == 0
            && exact.averagePrice() != null && exact.averagePrice().signum() > 0
            && (local.getAveragePrice() == null ? allowMissingAcknowledgementFields : exact.averagePrice().compareTo(local.getAveragePrice()) == 0)
            && exact.createTime() != null
            && (local.getExchangeCreatedAt() == null ? allowMissingAcknowledgementFields
                : exact.createTime().equals(local.getExchangeCreatedAt().toInstant(ZoneOffset.UTC)))
            && exact.updateTime() != null && !exact.updateTime().isBefore(exact.createTime());
    }

    /** A TESTNET acceptance row may lack only fields not returned by OrderResult; no known value may disagree. */
    private static boolean matchesTestnetOpeningAcknowledgement(QuantOrder local, String symbol, Long orderId,
                                                                String clientOrderId, ExchangeGateway.OrderSnapshot exact,
                                                                LocalDateTime now) {
        return local != null && recentStrategyEntryNeedsProtection(local, now)
            && exact != null && exact.createTime() != null
            && Objects.equals(clientOrderId, local.getClientOrderId())
            && !exact.createTime().isBefore(now.minusMinutes(1).toInstant(ZoneOffset.UTC))
            && !exact.createTime().isAfter(now.plusSeconds(5).toInstant(ZoneOffset.UTC))
            && reusableFilledOpenFact(local, symbol, orderId, clientOrderId, exact, true);
    }

    public int reconcileOrderFills(QuantCredential credential, String symbol, Long exchangeOrderId) {
        return reconcileOrderFills(credential, symbol, exchangeOrderId, null);
    }

    /** A same-pass terminal opening fact avoids a second signed order query, never trade or position verification. */
    public int reconcileOrderFills(QuantCredential credential, String symbol, Long exchangeOrderId, ExchangeGateway.OrderSnapshot verifiedOpeningOrder) {
        return commitOrderFills(credential, collectOrderFills(credential, symbol, exchangeOrderId, verifiedOpeningOrder, false), false, null);
    }

    /** Immutable read-only facts, intentionally opaque outside the reconciliation service. */
    public static final class PreparedOpeningFills {
        private final AccountReadKey identity;
        private final String symbol;
        private final Long exchangeOrderId;
        private final ExchangeGateway.OrderSnapshot exchangeOrder;
        private final ExchangeGateway.OrderSnapshot orderFact;
        private final List<ExchangeGateway.TradeSnapshot> fills;
        private final boolean acknowledgementEnrichment;

        private PreparedOpeningFills(AccountReadKey identity, String symbol, Long exchangeOrderId,
                                     ExchangeGateway.OrderSnapshot exchangeOrder, ExchangeGateway.OrderSnapshot orderFact,
                                     List<ExchangeGateway.TradeSnapshot> fills, boolean acknowledgementEnrichment) {
            this.identity = identity;
            this.symbol = symbol;
            this.exchangeOrderId = exchangeOrderId;
            this.exchangeOrder = exchangeOrder;
            this.orderFact = orderFact;
            this.fills = List.copyOf(fills);
            this.acknowledgementEnrichment = acknowledgementEnrichment;
        }
    }

    /** Skip pre-read before any REST call if the existing ledger cannot reuse an exact MARKET FILLED fact. */
    public boolean canPrepareOpeningFills(QuantCredential credential, String symbol, Long exchangeOrderId) {
        if (credential == null || credential.getId() == null || credential.getCredentialRuntimeVersion() == null
            || openCapacityMapper == null || symbol == null || exchangeOrderId == null || exchangeOrderId <= 0) return false;
        QuantOrder order = orderMapper.selectOne(new LambdaQueryWrapper<QuantOrder>()
            .eq(QuantOrder::getCredentialId, credential.getId()).eq(QuantOrder::getSymbol, symbol)
            .eq(QuantOrder::getExchangeOrderId, exchangeOrderId));
        boolean testnet = "TESTNET".equalsIgnoreCase(credential.getRunMode());
        return recentStrategyEntryNeedsProtection(order, LocalDateTime.now(ZoneOffset.UTC))
            && "FILLED".equalsIgnoreCase(order.getStatus()) && "MARKET".equalsIgnoreCase(order.getOrderType())
            && order.getClientOrderId() != null && !order.getClientOrderId().startsWith("EXCHANGE:")
            && (order.getAveragePrice() == null ? testnet : order.getAveragePrice().signum() > 0)
            && (testnet || order.getExchangeCreatedAt() != null)
            && order.getOriginalQuantity() != null && order.getExecutedQuantity() != null && order.getExecutedQuantity().signum() > 0
            && order.getOriginalQuantity().compareTo(order.getExecutedQuantity()) == 0;
    }

    /** Only a recent exact opening whose already persisted order agrees may use parallel read preparation. */
    public PreparedOpeningFills prepareOpeningFills(QuantCredential credential, String symbol, Long exchangeOrderId,
                                                     ExchangeGateway.OrderSnapshot verifiedOpeningOrder) {
        if (credential == null || credential.getCredentialRuntimeVersion() == null || openCapacityMapper == null) return null;
        return collectOrderFills(credential, symbol, exchangeOrderId, verifiedOpeningOrder, true);
    }

    public int commitOpeningFills(QuantCredential credential, PreparedOpeningFills prepared, Runnable restoreExactOpening) {
        if (prepared == null || credential == null || !prepared.identity.equals(accountReadKey(credential))
            || credential.getCredentialRuntimeVersion() == null || openCapacityMapper == null) {
            throw new SnapshotSupersededException("开仓成交核验凭证已变更或不完整，拒绝使用预读事实", true);
        }
        return commitOrderFills(credential, prepared, true, java.util.Objects.requireNonNull(restoreExactOpening));
    }

    private PreparedOpeningFills collectOrderFills(QuantCredential credential, String symbol, Long exchangeOrderId,
                                                      ExchangeGateway.OrderSnapshot verifiedOpeningOrder, boolean requireExactOpening) {
        if (credential == null || credential.getId() == null || symbol == null || symbol.isBlank()
            || exchangeOrderId == null || exchangeOrderId <= 0) {
            throw new IllegalArgumentException("订单成交补偿缺少账户、交易对或交易所订单身份");
        }
        QuantOrder order = orderMapper.selectOne(new LambdaQueryWrapper<QuantOrder>()
            .eq(QuantOrder::getCredentialId, credential.getId())
            .eq(QuantOrder::getSymbol, symbol)
            .eq(QuantOrder::getExchangeOrderId, exchangeOrderId));
        if (order == null || order.getExecutedQuantity() == null || order.getExecutedQuantity().signum() <= 0) {
            throw new IllegalStateException("本地订单缺少可验证的累计成交数量");
        }
        ExchangeGateway.Credential exchangeCredential = new ExchangeGateway.Credential(credential.getApiKey(),
            credential.getSecretKey(), credential.getSignatureType(), credential.getRunMode());
        String requestedClientOrderId = order.getClientOrderId();
        if (requestedClientOrderId != null && requestedClientOrderId.startsWith("EXCHANGE:")) {
            requestedClientOrderId = null;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        boolean recentEntry = recentStrategyEntryNeedsProtection(order, now);
        boolean protectionCritical = recentEntry || ("TESTNET".equalsIgnoreCase(credential.getRunMode())
            && recentNativeProtectionCloseNeedsVerification(order, now));
        boolean acknowledgementEnrichment = requireExactOpening && "TESTNET".equalsIgnoreCase(credential.getRunMode())
            && (order.getAveragePrice() == null || order.getExchangeCreatedAt() == null)
            && matchesTestnetOpeningAcknowledgement(order, symbol, exchangeOrderId, requestedClientOrderId, verifiedOpeningOrder, now);
        boolean reuseVerifiedOpen = acknowledgementEnrichment
            || recentEntry && reusableFilledOpenFact(order, symbol, exchangeOrderId, requestedClientOrderId, verifiedOpeningOrder);
        if (requireExactOpening && !reuseVerifiedOpen) return null;
        long orderReadStarted = System.nanoTime();
        String timingClientOrderId = requestedClientOrderId;
        ExchangeGateway.OrderSnapshot exchangeOrder = reuseVerifiedOpen
            ? org.dromara.quant.execution.TradeTimingTelemetry.observeRead(credential.getRunMode(),"EXACT_ORDER", "REUSED", timingClientOrderId,
                exchangeOrderId, () -> verifiedOpeningOrder)
            : protectionCritical
                ? org.dromara.quant.execution.TradeTimingTelemetry.observeRead(credential.getRunMode(),"EXACT_ORDER", "REQUEST", timingClientOrderId,
                    exchangeOrderId, () -> gateway.queryOrderForProtection(exchangeCredential, symbol, exchangeOrderId, timingClientOrderId))
                : gateway.queryOrder(exchangeCredential, symbol, exchangeOrderId, requestedClientOrderId);
        long orderReadMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - orderReadStarted);
        if (reuseVerifiedOpen) {
            log.debug("复用同轮精确开仓终态，仍核对完整成交明细 credentialId={} symbol={} orderId={}", credential.getId(), symbol, exchangeOrderId);
        }
        if (exchangeOrder == null) {
            throw new OrderFillFactsPendingException(exchangeOrderId, "精确订单查询暂未返回记录");
        }
        if (!exchangeOrderId.equals(exchangeOrder.orderId())
            || !symbol.equalsIgnoreCase(exchangeOrder.symbol())
            || requestedClientOrderId != null && !requestedClientOrderId.equals(exchangeOrder.clientOrderId())
            || exchangeOrder.createTime() == null
            || exchangeOrder.executedQuantity() == null || exchangeOrder.executedQuantity().signum() <= 0
            || exchangeOrder.executedQuantity().compareTo(order.getExecutedQuantity()) < 0) {
            throw new IllegalStateException("Binance 精确订单事实与本地成交订单身份、创建时间或累计成交数量不一致，暂缓成交补偿 orderId="
                + exchangeOrderId + " localClientOrderId=" + order.getClientOrderId()
                + " exchangeClientOrderId=" + exchangeOrder.clientOrderId()
                + " localExecutedQuantity=" + order.getExecutedQuantity()
                + " exchangeExecutedQuantity=" + exchangeOrder.executedQuantity());
        }
        boolean terminalProtectionChild = NativeProtectionFillRefetchGuard.isBoundFullChild(order);
        if (terminalProtectionChild) NativeProtectionFillRefetchGuard.verifyOrder(order,exchangeOrder);
        Instant from = exchangeOrder.createTime();
        long clockStarted = System.nanoTime();
        Instant to = Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(credential.getRunMode()));
        long clockMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - clockStarted);
        Duration lifecycle = Duration.between(from, to);
        Instant earliestRetainedFillTime = to.atZone(ZoneOffset.UTC).minusMonths(3).toInstant();
        if (from.isAfter(to) || from.isBefore(earliestRetainedFillTime)) {
            throw new IllegalStateException("订单生命周期超出 Binance 最近三个月成交历史安全查询范围 orderId=" + exchangeOrderId
                + " rangeStart=" + from + " earliestRetainedTime=" + earliestRetainedFillTime
                + " rangeEnd=" + to + " duration=" + lifecycle);
        }
        Instant orderUpdatedAt = exchangeOrder.updateTime() == null ? to : exchangeOrder.updateTime();
        if (orderUpdatedAt.isBefore(from)) {
            throw new IllegalStateException("Binance 精确订单更新时间早于创建时间，无法安全补查成交 orderId=" + exchangeOrderId
                + " createTime=" + from + " updateTime=" + orderUpdatedAt);
        }
        if (orderUpdatedAt.isAfter(to)) {
            orderUpdatedAt = to;
        }
        ExchangeGateway.OrderSnapshot orderFact = new ExchangeGateway.OrderSnapshot(exchangeOrder.symbol(),
            exchangeOrder.orderId(), exchangeOrder.clientOrderId(), exchangeOrder.side(), exchangeOrder.type(), exchangeOrder.status(),
            exchangeOrder.price(), exchangeOrder.originalQuantity(), exchangeOrder.executedQuantity(), orderUpdatedAt,
            exchangeOrder.averagePrice(), exchangeOrder.positionSide(), exchangeOrder.reduceOnly(), from, exchangeOrder.closePosition());
        // Old ledger recovery and bulk scans retain ordinary/background scheduling priority.
        long tradeReadStarted = System.nanoTime();
        Instant verifiedTradeFrom = from;
        Instant verifiedTradeTo = to;
        List<ExchangeGateway.TradeSnapshot> fills = protectionCritical
            ? org.dromara.quant.execution.TradeTimingTelemetry.observeRead(credential.getRunMode(),"EXACT_TRADES", "REQUEST", timingClientOrderId,
                exchangeOrderId, () -> tradeCollector.collectByOrders(exchangeCredential, symbol,
                    List.of(orderFact), verifiedTradeFrom, verifiedTradeTo, protectionCritical))
            : tradeCollector.collectByOrders(exchangeCredential, symbol, List.of(orderFact), from, to, false);
        long tradeReadMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tradeReadStarted);
        BigDecimal total = BigDecimal.ZERO;
        if (terminalProtectionChild) NativeProtectionFillRefetchGuard.verifyTrades(exchangeOrder,fills);
        for (ExchangeGateway.TradeSnapshot fill : fills) {
            if (!exchangeOrderId.equals(fill.orderId()) || !symbol.equalsIgnoreCase(fill.symbol())
                || fill.quantity() == null || fill.quantity().signum() <= 0) {
                throw new IllegalStateException("交易所返回的订单成交明细身份或数量无效");
            }
            total = total.add(fill.quantity());
        }
        if (total.compareTo(exchangeOrder.executedQuantity()) < 0) {
            throw new OrderFillFactsPendingException(exchangeOrderId, "成交明细 " + total + " 尚未覆盖累计成交 " + exchangeOrder.executedQuantity());
        }
        if (total.compareTo(exchangeOrder.executedQuantity()) > 0) {
            throw new IllegalStateException("交易所成交明细合计与 Binance 精确订单累计成交数量不一致");
        }
        if (protectionCritical) {
            log.info("保护关键成交核验耗时 credentialId={} symbol={} orderId={} recentEntry={} preparedRead={} reusedOrder={} orderReadMs={} clockMs={} tradeReadMs={} fillCount={}",
                credential.getId(), symbol, exchangeOrderId, recentEntry, requireExactOpening, reuseVerifiedOpen, orderReadMs, clockMs, tradeReadMs, fills.size());
        }
        return new PreparedOpeningFills(accountReadKey(credential), symbol, exchangeOrderId, exchangeOrder, orderFact, fills, acknowledgementEnrichment);
    }

    private int commitOrderFills(QuantCredential credential, PreparedOpeningFills prepared, boolean fenceCredential, Runnable restoreExactOpening) {
        String symbol = prepared.symbol;
        Long exchangeOrderId = prepared.exchangeOrderId;
        var exchangeOrder = prepared.exchangeOrder;
        var orderFact = prepared.orderFact;
        var fills = prepared.fills;
        transaction.executeWithoutResult(status -> {
            if (fenceCredential && !java.util.Objects.equals(openCapacityMapper.lockCredentialRuntimeVersion(credential.getId()),
                credential.getCredentialRuntimeVersion())) {
                throw new SnapshotSupersededException("开仓成交核验凭证版本变化，拒绝提交预读事实", true);
            }
            if (prepared.acknowledgementEnrichment) {
                QuantOrder current = orderMapper.selectOne(new LambdaQueryWrapper<QuantOrder>()
                    .eq(QuantOrder::getCredentialId, credential.getId()).eq(QuantOrder::getSymbol, symbol)
                    .eq(QuantOrder::getExchangeOrderId, exchangeOrderId).last("FOR UPDATE"));
                if (!"TESTNET".equalsIgnoreCase(credential.getRunMode())
                    || !matchesTestnetOpeningAcknowledgement(current, symbol, exchangeOrderId, exchangeOrder.clientOrderId(),
                        exchangeOrder, LocalDateTime.now(ZoneOffset.UTC))) {
                    throw new IllegalStateException("开仓回执预读事实已变化，拒绝提交");
                }
            }
            if (restoreExactOpening != null) restoreExactOpening.run();
            syncOrders(credential, List.of(orderFact));
            QuantOrder refreshedOrder = orderMapper.selectOne(new LambdaQueryWrapper<QuantOrder>()
                .eq(QuantOrder::getCredentialId, credential.getId())
                .eq(QuantOrder::getSymbol, symbol)
                .eq(QuantOrder::getExchangeOrderId, exchangeOrderId));
            if (refreshedOrder == null || !exchangeOrderId.equals(refreshedOrder.getExchangeOrderId())
                || !symbol.equalsIgnoreCase(refreshedOrder.getSymbol())
                || !Objects.equals(exchangeOrder.clientOrderId(), refreshedOrder.getClientOrderId())
                || refreshedOrder.getExecutedQuantity() == null
                || refreshedOrder.getExecutedQuantity().compareTo(exchangeOrder.executedQuantity()) != 0
                || !Objects.equals(exchangeOrder.status(), refreshedOrder.getStatus())
                || prepared.acknowledgementEnrichment
                    && !reusableFilledOpenFact(refreshedOrder, symbol, exchangeOrderId, exchangeOrder.clientOrderId(), exchangeOrder)) {
                throw new IllegalStateException("Binance 精确订单事实未能单调合并到本地订单账本，暂缓成交归属 orderId="
                    + exchangeOrderId + " localStatus=" + (refreshedOrder == null ? null : refreshedOrder.getStatus())
                    + " exchangeStatus=" + exchangeOrder.status()
                    + " localExecutedQuantity=" + (refreshedOrder == null ? null : refreshedOrder.getExecutedQuantity())
                    + " exchangeExecutedQuantity=" + exchangeOrder.executedQuantity());
            }
            boolean intentReady = orderIntentService != null
                && orderIntentService.promoteRecoveredOrder(credential.getId(), refreshedOrder);
            if (!intentReady) {
                log.warn("精确订单成交已同步，但缺少可验证的不可变策略订单意图；成交保持待归属，不建立策略持仓关联 credentialId={} symbol={} orderId={} clientOrderId={} strategyId={} instanceId={}",
                    credential.getId(), symbol, exchangeOrderId, refreshedOrder.getClientOrderId(),
                    refreshedOrder.getStrategyId(), refreshedOrder.getStrategyInstanceId());
            }
            syncTrades(credential, fills);
        });
        return fills.size();
    }

    /**
     * Binance documents income history as available for the last three months.
     * A missing cursor bootstraps that retained interval, not an unsupported six-month range.
     */
    static Instant initialRetainedHistoryStart(Instant now, LocalDateTime storedCursor) {
        if (now == null) {
            throw new IllegalArgumentException("必须提供交易所对账时间");
        }
        return storedCursor == null ? now.atZone(ZoneOffset.UTC).minusMonths(3).toInstant() : storedCursor.toInstant(ZoneOffset.UTC);
    }

    static boolean incomeHistoryCursorOutOfRetention(Instant now, LocalDateTime storedCursor) {
        if (now == null) {
            throw new IllegalArgumentException("必须提供交易所对账时间");
        }
        return storedCursor != null
            && storedCursor.toInstant(ZoneOffset.UTC).isBefore(now.atZone(ZoneOffset.UTC).minusMonths(3).toInstant());
    }

    /**
     * Collect one bounded history interval and commit it before moving to the next symbol.
     * Six-day windows match the exchange collector's request boundary, so a 180-day bootstrap
     * is spread over multiple reconciliation runs instead of issuing roughly 30 requests per symbol at once.
     */
    private int syncHistoricalSymbolFacts(QuantCredential credential, ExchangeGateway.Credential exchangeCredential,
                                          List<ExchangeGateway.PositionSnapshot> positions,
                                          List<ExchangeGateway.OrderSnapshot> openOrders,
                                          List<ExchangeGateway.OrderSnapshot> history,
                                          ExchangeGateway.TimeRange range) {
        Set<String> symbols = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        positions.forEach(position -> addSymbol(symbols, position.symbol()));
        // Preserve history-before-active ordering for identical order identities.
        Map<String, List<ExchangeGateway.OrderSnapshot>> ordersBySymbol = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (List<ExchangeGateway.OrderSnapshot> batch : List.of(history, openOrders)) {
            for (ExchangeGateway.OrderSnapshot order : batch) {
                String symbol = order.symbol();
                if (symbol != null && !symbol.isBlank()) {
                    symbols.add(symbol);
                    ordersBySymbol.computeIfAbsent(symbol, ignored -> new ArrayList<>()).add(order);
                }
            }
        }
        symbols.addAll(fillSyncCursors.selectSymbols(credential.getId()));
        symbols.addAll(orderMapper.selectHistoricalSymbolsByCredential(credential.getId()));

        int fillHistoryBacklogSymbols = 0;
        for (String symbol : symbols) {
            TradeHistoryCollectionLeaseService.Lease lease = tradeHistoryCollectionLeaseService.acquire(credential.getId(), symbol);
            if (lease == null) {
                fillHistoryBacklogSymbols++;
                log.info("周期成交历史采集跳过：其他节点或手动同步正在处理 credentialId={} symbol={}", credential.getId(), symbol);
                continue;
            }
            try (lease) {
                LocalDateTime storedCursor = fillSyncCursors.selectLastCompleteTo(credential.getId(), symbol);
                Instant from = storedCursor == null ? range.from() : storedCursor.toInstant(ZoneOffset.UTC);
                Instant to = range.to();
                LocalDateTime futureCursor = null;
                if (from.isAfter(to)) {
                    futureCursor = storedCursor;
                    from = range.from().minus(Duration.between(to, from));
                }
                Instant earliestRetainedFillTime = range.to().atZone(ZoneOffset.UTC).minusMonths(3).toInstant();
                boolean fillHistoryUnavailable = from.isBefore(earliestRetainedFillTime);
                if (fillHistoryUnavailable) {
                    log.error("成交历史游标超出 Binance 最近三个月可查询范围；保留原游标并标记对账降级 credentialId={} symbol={} cursor={} earliestRetainedTime={}",
                        credential.getId(), symbol, from, earliestRetainedFillTime);
                } else if (Duration.between(from, to).compareTo(FILL_HISTORY_RECONCILE_WINDOW) > 0) {
                    to = from.plus(FILL_HISTORY_RECONCILE_WINDOW);
                }
                boolean hasBacklog = fillHistoryUnavailable || to.isBefore(range.to());
                List<ExchangeGateway.TradeSnapshot> trades = !fillHistoryUnavailable && from.isBefore(to)
                    ? tradeCollector.collect(exchangeCredential, symbol, from, to)
                    : List.of();
                List<ExchangeGateway.OrderSnapshot> symbolOrders = ordersBySymbol.getOrDefault(symbol, List.of());
                Instant collectedTo = to;
                Instant collectedFrom = from;
                LocalDateTime expectedFutureCursor = futureCursor;
                long collectionStartedAt = System.nanoTime();

                executeSymbolFactsWithLockRetry(credential.getId(), symbol, () -> {
                    lease.assertOwnedForCommit();
                    syncPeriodicOrders(credential, symbol, symbolOrders);
                    syncTrades(credential, trades);
                    if (!fillHistoryUnavailable && collectedFrom.isBefore(collectedTo)) {
                        LocalDateTime cursorEnd = LocalDateTime.ofInstant(collectedTo, ZoneOffset.UTC);
                        if (expectedFutureCursor == null) {
                            fillSyncCursorService.advanceInterval(credential.getId(), symbol,
                                LocalDateTime.ofInstant(collectedFrom, ZoneOffset.UTC), cursorEnd);
                        } else {
                            fillSyncCursorService.repairFutureAfterCollection(credential.getId(), symbol, expectedFutureCursor,
                                LocalDateTime.ofInstant(collectedFrom, ZoneOffset.UTC), cursorEnd);
                        }
                    }
                });
                if (hasBacklog) {
                    fillHistoryBacklogSymbols++;
                }
                log.info("周期交易对订单/成交事实已提交 credentialId={} symbol={} orderCount={} tradeCount={} from={} to={} hasBacklog={} elapsedMs={}",
                    credential.getId(), symbol, symbolOrders.size(), trades.size(), collectedFrom, collectedTo,
                    hasBacklog, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - collectionStartedAt));
            }
        }
        return fillHistoryBacklogSymbols;
    }

    /** Retry only a confirmed rolled-back local facts transaction, never a committed callback or external request. */
    private void executeSymbolFactsWithLockRetry(Long credentialId, String symbol, Runnable work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            transaction.executeWithoutResult(status -> work.run());
            return;
        }
        for (int attempt = 1; ; attempt++) {
            boolean[] rolledBack = {false};
            try {
                transaction.executeWithoutResult(status -> {
                    if (TransactionSynchronizationManager.isSynchronizationActive()) {
                        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                            @Override
                            public void afterCompletion(int completionStatus) {
                                rolledBack[0] = completionStatus == STATUS_ROLLED_BACK;
                            }
                        });
                    }
                    work.run();
                });
                return;
            } catch (RuntimeException failure) {
                if (!rolledBack[0] || attempt >= 3 || !isReconciliationLockFailure(failure)
                    || Thread.currentThread().isInterrupted()) {
                    throw failure;
                }
                long delay = java.util.concurrent.ThreadLocalRandom.current().nextLong(40L * attempt, 100L * attempt + 1L);
                log.warn("交易对事实对账遇到数据库锁竞争，已回滚并重试 credentialId={} symbol={} attempt={} delayMs={}",
                    credentialId, symbol, attempt + 1, delay);
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
            }
        }
    }

    private static boolean isReconciliationLockFailure(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof org.springframework.dao.DeadlockLoserDataAccessException
                || current instanceof org.springframework.dao.CannotAcquireLockException) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return false;
    }

    /**
     * Query all active conditional orders once per account, then persist them by symbol.
     */
    private int syncAccountProtectionFacts(QuantCredential credential, ExchangeGateway.Credential exchangeCredential,
                                           List<ExchangeGateway.PositionSnapshot> positions) {
        List<ExchangeGateway.ProtectionOrderSnapshot> snapshots = List.copyOf(gateway.queryProtectionOrders(exchangeCredential, null));
        Map<String, List<ExchangeGateway.ProtectionOrderSnapshot>> grouped = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (ExchangeGateway.ProtectionOrderSnapshot snapshot : snapshots) {
            if (snapshot == null || snapshot.symbol() == null || snapshot.symbol().isBlank()) {
                throw new IllegalStateException("Binance 账户级保护单快照缺少交易对，无法安全归属");
            }
            grouped.computeIfAbsent(snapshot.symbol(), ignored -> new ArrayList<>()).add(snapshot);
        }
        int unmatchedProtections = 0;
        for (Map.Entry<String, List<ExchangeGateway.ProtectionOrderSnapshot>> entry : grouped.entrySet()) {
            Integer unmatched = transaction.execute(status ->
                syncProtectionOrders(credential, entry.getKey(), positions, entry.getValue()));
            unmatchedProtections += unmatched == null ? 0 : unmatched;
        }
        log.info("周期账户级保护单查询完成 credentialId={} requestCount=1 protectionCount={} symbolCount={} unmatchedCount={}",
            credential.getId(), snapshots.size(), grouped.size(), unmatchedProtections);
        return unmatchedProtections;
    }

    /**
     * 同步账户资产快照。
     */
    private void syncAccount(QuantCredential credential, ExchangeGateway.AccountSnapshot snapshot) {
        LocalDateTime observedAt = LocalDateTime.now(ZoneOffset.UTC).withNano(0);
        QuantAccountSnapshot entity = accountSnapshotMapper.selectOne(new LambdaQueryWrapper<QuantAccountSnapshot>().eq(QuantAccountSnapshot::getCredentialId,
            credential.getId()).eq(QuantAccountSnapshot::getObservedAt, observedAt));
        if (entity == null) {
            entity = new QuantAccountSnapshot();
            entity.setCredentialId(credential.getId());
            entity.setObservedAt(observedAt);
        }
        entity.setWalletBalance(nvl(snapshot.walletBalance()));
        entity.setAvailableBalance(nvl(snapshot.availableBalance()));
        entity.setMarginBalance(nvl(snapshot.marginBalance()));
        entity.setUnrealizedPnl(nvl(snapshot.unrealizedPnl()));
        entity.setRealizedPnl(BigDecimal.ZERO);
        entity.setFundingFee(BigDecimal.ZERO);
        if (entity.getId() == null) {
            accountSnapshotMapper.insert(entity);
        } else {
            accountSnapshotMapper.updateById(entity);
        }
    }

    /**
     * 同步交易所持仓事实。
     */
    private void syncPositions(QuantCredential credential, List<ExchangeGateway.PositionSnapshot> snapshots) {
        syncPositions(credential, snapshots, null);
    }

    /**
     * 按已验证的交易所快照同步持仓，不将单个交易对查询误作全账户事实。
     */
    private void syncPositions(QuantCredential credential, List<ExchangeGateway.PositionSnapshot> snapshots, String scopedSymbol) {
        Set<String> activeKeys = new HashSet<>();
        var symbols = snapshots.stream().filter(s -> s.quantity() != null && s.quantity().signum() != 0)
            .map(ExchangeGateway.PositionSnapshot::symbol).toList();
        Map<String, QuantPosition> indexed = new HashMap<>();
        if (symbols.size() > 1) {
            var rows = positionMapper.selectList(new LambdaQueryWrapper<QuantPosition>()
                .eq(QuantPosition::getCredentialId, credential.getId()).in(QuantPosition::getSymbol, new HashSet<>(symbols)));
            for (var row : rows) {
                String key = row.getSymbol().toUpperCase(Locale.ROOT) + ":" + row.getPositionSide().toUpperCase(Locale.ROOT);
                if (indexed.put(key, row) != null) throw new IllegalStateException("持仓账本存在重复方向记录 " + key);
            }
        }
        for (ExchangeGateway.PositionSnapshot s : snapshots) {
            if (s.quantity() == null || s.quantity().signum() == 0) {
                continue;
            }
            String direction = "BOTH".equalsIgnoreCase(s.side()) ? (s.quantity().signum() >= 0 ? "LONG" : "SHORT") : s.side().toUpperCase(Locale.ROOT);
            String key = s.symbol().toUpperCase(Locale.ROOT) + ":" + direction;
            boolean first = activeKeys.add(key);
            QuantPosition entity = symbols.size() > 1 && first ? indexed.get(key) :
                positionMapper.selectOne(new LambdaQueryWrapper<QuantPosition>().eq(QuantPosition::getCredentialId, credential.getId())
                    .eq(QuantPosition::getSymbol, s.symbol()).eq(QuantPosition::getPositionSide, direction));
            if (entity == null) {
                entity = new QuantPosition();
                entity.setCredentialId(credential.getId());
                entity.setSymbol(s.symbol());
                entity.setPositionSide(direction);
            }
            entity.setQuantity(s.quantity().abs());
            entity.setEntryPrice(nvl(s.entryPrice()));
            entity.setMarkPrice(nvl(s.markPrice()));
            entity.setUnrealizedPnl(nvl(s.unrealizedPnl()));
            entity.setLiquidationPrice(s.liquidationPrice());
            entity.setMargin(s.margin());
            entity.setLeverage(s.leverage());
            entity.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
            if (entity.getId() == null) {
                positionMapper.insert(entity);
            } else {
                positionMapper.updateById(entity);
            }
        }

        var localQuery = new LambdaQueryWrapper<QuantPosition>().eq(QuantPosition::getCredentialId, credential.getId()).and(query -> query.gt(QuantPosition::getQuantity,
            BigDecimal.ZERO).or().inSql(QuantPosition::getId, "SELECT position_id FROM quant_strategy_position_state WHERE status <> 'CLOSED' " + "AND (position_qty > 0 OR " +
            "pending_action IS NOT NULL OR status='PROTECTION_CLEANUP')"));
        if (scopedSymbol != null) {
            localQuery.eq(QuantPosition::getSymbol, scopedSymbol);
        }
        List<QuantPosition> locals = positionMapper.selectList(localQuery);
        for (QuantPosition local : locals) {
            String key = local.getSymbol().toUpperCase(Locale.ROOT) + ":" + local.getPositionSide().toUpperCase(Locale.ROOT);
            if (!activeKeys.contains(key)) {
                BigDecimal previousQuantity = local.getQuantity();
                if (previousQuantity != null && previousQuantity.signum() > 0) {
                    local.setQuantity(BigDecimal.ZERO);
                    local.setUnrealizedPnl(BigDecimal.ZERO);
                    local.setUpdatedAt(LocalDateTime.now(ZoneOffset.UTC));
                    positionMapper.updateById(local);
                }
                strategyPositionStateService.markClosedByPositionId(local.getId());
                if (previousQuantity != null && previousQuantity.signum() > 0) {
                    log.info("Binance持仓快照确认本地仓位归零 credentialId={} positionId={} symbol={} side={} previousQuantity={}", credential.getId(), local.getId(), local.getSymbol(),
                        local.getPositionSide(), previousQuantity);
                }
            }
        }
    }

    /** Grouped periodic facts: avoid re-locking unchanged terminal rows on every history scan. */
    private void syncPeriodicOrders(QuantCredential credential, String symbol,
                                    List<ExchangeGateway.OrderSnapshot> snapshots) {
        if (snapshots.isEmpty()) {
            return;
        }
        Map<Long, Integer> occurrences = new HashMap<>();
        Map<String, Long> clientIdentities = new HashMap<>();
        boolean ambiguousClient = false;
        for (ExchangeGateway.OrderSnapshot snapshot : snapshots) {
            occurrences.merge(snapshot.orderId(), 1, Integer::sum);
            if (snapshot.clientOrderId() != null && !snapshot.clientOrderId().isBlank()) {
                String client = snapshot.clientOrderId().toUpperCase(Locale.ROOT);
                if (clientIdentities.containsKey(client)
                    && !Objects.equals(clientIdentities.get(client), snapshot.orderId())) {
                    // Keep legacy processing order when exchange identities share an unbound client ID.
                    ambiguousClient = true;
                }
                clientIdentities.put(client, snapshot.orderId());
            }
        }
        List<ExchangeGateway.OrderSnapshot> ordered = new ArrayList<>(snapshots);
        if (ambiguousClient) {
            syncOrders(credential, ordered);
            return;
        }
        ordered.sort(Comparator.comparing(ExchangeGateway.OrderSnapshot::orderId,
            Comparator.nullsLast(Comparator.naturalOrder())));
        List<Long> candidateIds = ordered.stream()
            .filter(s -> s.orderId() != null && s.orderId() > 0 && occurrences.get(s.orderId()) == 1
                && isCompleteTerminalOrderFact(s))
            .map(ExchangeGateway.OrderSnapshot::orderId).toList();
        Map<Long, QuantOrder> persisted = new HashMap<>();
        Set<Long> ambiguousIds = new HashSet<>();
        for (int from = 0; from < candidateIds.size(); from += 256) {
            List<Long> ids = candidateIds.subList(from, Math.min(from + 256, candidateIds.size()));
            List<QuantOrder> rows = orderMapper.selectList(new LambdaQueryWrapper<QuantOrder>()
                .eq(QuantOrder::getCredentialId, credential.getId())
                .eq(QuantOrder::getSymbol, symbol).in(QuantOrder::getExchangeOrderId, ids));
            if (rows == null) {
                continue;
            }
            for (QuantOrder row : rows) {
                if (row != null && ids.contains(row.getExchangeOrderId())
                    && Objects.equals(credential.getId(), row.getCredentialId())
                    && symbol.equalsIgnoreCase(row.getSymbol())) {
                    if (persisted.putIfAbsent(row.getExchangeOrderId(), row) != null) {
                        ambiguousIds.add(row.getExchangeOrderId());
                    }
                }
            }
        }
        // No process cache, no cursor shortcuts. Every changed/incomplete fact still uses
        // the original exact identity lookup and atomic monotonic merge, including conflicts.
        List<ExchangeGateway.OrderSnapshot> changed = ordered.stream()
            .filter(s -> ambiguousIds.contains(s.orderId())
                || !sameTerminalOrderFact(credential.getId(), persisted.get(s.orderId()), s))
            .toList();
        syncOrders(credential, changed);
    }

    private static boolean isTerminalOrderFact(ExchangeGateway.OrderSnapshot fact) {
        return fact.status() != null && Set.of("FILLED", "CANCELED", "EXPIRED", "EXPIRED_IN_MATCH", "REJECTED").contains(fact.status());
    }

    private static boolean isCompleteTerminalOrderFact(ExchangeGateway.OrderSnapshot fact) {
        return isTerminalOrderFact(fact) && fact.orderId() != null && fact.orderId() > 0
            && fact.clientOrderId() != null && !fact.clientOrderId().isBlank() && !fact.clientOrderId().startsWith("EXCHANGE:")
            && fact.symbol() != null && !fact.symbol().isBlank() && fact.side() != null && !fact.side().isBlank()
            && fact.positionSide() != null && !fact.positionSide().isBlank() && fact.type() != null && !fact.type().isBlank()
            && fact.price() != null && fact.originalQuantity() != null && fact.executedQuantity() != null
            && fact.originalQuantity().signum() > 0 && fact.executedQuantity().signum() >= 0
            && (fact.executedQuantity().signum() == 0 || fact.averagePrice() != null && fact.averagePrice().signum() > 0)
            && fact.reduceOnly() != null && fact.closePosition() != null && fact.createTime() != null && fact.updateTime() != null;
    }

    private static boolean sameTerminalOrderFact(Long credentialId, QuantOrder row, ExchangeGateway.OrderSnapshot fact) {
        if (row == null || row.getId() == null || !isCompleteTerminalOrderFact(fact)) {
            return false;
        }
        return Objects.equals(credentialId, row.getCredentialId())
            && Objects.equals(fact.orderId(), row.getExchangeOrderId())
            && Objects.equals(fact.symbol(), row.getSymbol())
            && Objects.equals(fact.clientOrderId(), row.getClientOrderId())
            && Objects.equals(fact.side(), row.getSide())
            && Objects.equals(fact.positionSide(), row.getPositionSide())
            && Objects.equals(fact.type(), row.getOrderType())
            && Objects.equals(fact.status(), row.getStatus())
            && sameDecimal(fact.price(), row.getPrice())
            && sameDecimal(fact.averagePrice() != null && fact.averagePrice().signum() > 0 ? fact.averagePrice() : null, row.getAveragePrice())
            && sameDecimal(fact.originalQuantity(), row.getOriginalQuantity())
            && sameDecimal(fact.executedQuantity(), row.getExecutedQuantity())
            && Objects.equals(fact.reduceOnly(), row.getReduceOnly()) && "BINANCE_REST".equals(row.getReduceOnlySource())
            && Objects.equals(fact.closePosition(), row.getClosePosition())
            && Objects.equals(LocalDateTime.ofInstant(fact.createTime(), ZoneOffset.UTC), row.getExchangeCreatedAt())
            && (Objects.equals(LocalDateTime.ofInstant(fact.updateTime(), ZoneOffset.UTC), row.getUpdatedAt())
                || sameTradeTime(row.getUpdatedAt(), fact.updateTime()));
    }

    /**
     * 同步交易所订单事实。
     */
    private void syncOrders(QuantCredential credential, List<ExchangeGateway.OrderSnapshot> snapshots) {
        boolean ledgerChanged = false;
        Set<String> projectionDirtySymbols = new HashSet<>();
        for (ExchangeGateway.OrderSnapshot s : snapshots) {
            String clientOrderId = s.clientOrderId() == null ? "EXCHANGE:" + s.orderId() : s.clientOrderId();
            boolean matchedByExchangeOrderId = false;
            QuantOrder entity = s.orderId() == null ? null :
                orderMapper.selectOne(new LambdaQueryWrapper<QuantOrder>().eq(QuantOrder::getCredentialId, credential.getId()).eq(QuantOrder::getSymbol, s.symbol())
                    .eq(QuantOrder::getExchangeOrderId, s.orderId()));
            matchedByExchangeOrderId = entity != null;
            if (entity == null) {
                // clientOrderId 仅用于认领尚未绑定交易所订单 ID 的本地待确认订单；
                // 已绑定其他 exchangeOrderId 的历史订单绝不能被复用。
                entity = orderMapper.selectOne(new LambdaQueryWrapper<QuantOrder>().eq(QuantOrder::getCredentialId, credential.getId())
                    .eq(QuantOrder::getClientOrderId, clientOrderId).eq(QuantOrder::getSymbol, s.symbol())
                    .isNull(QuantOrder::getExchangeOrderId));
            }
            if (entity != null) {
                List<String> conflictingFields = new ArrayList<>(6);
                if (s.orderId() != null && entity.getExchangeOrderId() != null && !entity.getExchangeOrderId().equals(s.orderId())) {
                    conflictingFields.add("exchangeOrderId(local=" + entity.getExchangeOrderId() + ",exchange=" + s.orderId() + ")");
                }
                if (s.clientOrderId() != null && !s.clientOrderId().isBlank()
                    && entity.getClientOrderId() != null && !entity.getClientOrderId().startsWith("EXCHANGE:")
                    && !entity.getClientOrderId().equals(s.clientOrderId())) {
                    conflictingFields.add("clientOrderId(local=" + entity.getClientOrderId() + ",exchange=" + s.clientOrderId() + ")");
                }
                if (s.side() != null && entity.getSide() != null && !entity.getSide().equalsIgnoreCase(s.side())) {
                    conflictingFields.add("side(local=" + entity.getSide() + ",exchange=" + s.side() + ")");
                }
                if (s.positionSide() != null && entity.getPositionSide() != null && !entity.getPositionSide().isBlank()
                    && !entity.getPositionSide().equalsIgnoreCase(s.positionSide())) {
                    conflictingFields.add("positionSide(local=" + entity.getPositionSide() + ",exchange=" + s.positionSide() + ")");
                }
                if (s.reduceOnly() != null && "BINANCE_REST".equals(entity.getReduceOnlySource())
                    && entity.getReduceOnly() != null && !entity.getReduceOnly().equals(s.reduceOnly())) {
                    conflictingFields.add("reduceOnly(local=" + entity.getReduceOnly() + ",exchange=" + s.reduceOnly() + ")");
                }
                if (s.closePosition() != null && entity.getClosePosition() != null
                    && !entity.getClosePosition().equals(s.closePosition())) {
                    conflictingFields.add("closePosition(local=" + entity.getClosePosition() + ",exchange=" + s.closePosition() + ")");
                }
                if (!conflictingFields.isEmpty()) {
                    throw new IllegalStateException("Binance 订单身份、方向或持仓来源事实与本地账本冲突，拒绝覆盖"
                        + " credentialId=" + credential.getId()
                        + " symbol=" + s.symbol()
                        + " orderId=" + s.orderId()
                        + " clientOrderId=" + s.clientOrderId()
                        + " localOrderId=" + entity.getId()
                        + " matchedBy=" + (matchedByExchangeOrderId ? "EXCHANGE_ORDER_ID" : "CLIENT_ORDER_ID_UNBOUND")
                        + " conflictingFields=[" + String.join(", ", conflictingFields) + "]");
                }
            }
            boolean sourceFactsChanged = entity == null
                || entity.getExchangeOrderId() == null && s.orderId() != null
                || entity.getClientOrderId() == null || entity.getClientOrderId().startsWith("EXCHANGE:")
                    && !clientOrderId.startsWith("EXCHANGE:")
                || entity.getSide() == null && s.side() != null
                || (entity.getPositionSide() == null || entity.getPositionSide().isBlank()) && s.positionSide() != null
                || (s.reduceOnly() != null && (!s.reduceOnly().equals(entity.getReduceOnly())
                    || !"BINANCE_REST".equals(entity.getReduceOnlySource())))
                || s.closePosition() != null && !s.closePosition().equals(entity.getClosePosition())
                || s.executedQuantity() != null && (entity.getExecutedQuantity() == null
                    || entity.getExecutedQuantity().compareTo(s.executedQuantity()) != 0);
            boolean visibleChanged = sourceFactsChanged || !Objects.equals(s.status(), entity.getStatus())
                || !sameDecimal(s.averagePrice(), entity.getAveragePrice());
            if (entity == null) {
                entity = new QuantOrder();
                entity.setCredentialId(credential.getId());
                entity.setClientOrderId(clientOrderId);
                entity.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
                entity.setIdempotencyKey("EXCHANGE_ORDER:" + s.symbol() + ":" + s.orderId());
            }
            entity.setClientOrderId(clientOrderId);
            if (s.createTime() != null) {
                entity.setExchangeCreatedAt(LocalDateTime.ofInstant(s.createTime(), ZoneOffset.UTC));
            }
            entity.setSymbol(s.symbol());
            entity.setExchangeOrderId(s.orderId());
            entity.setSide(s.side());
            entity.setPositionSide(s.positionSide());
            if (s.reduceOnly() != null) {
                entity.setReduceOnly(s.reduceOnly());
                entity.setReduceOnlySource("BINANCE_REST");
            } else if (entity.getReduceOnlySource() == null || "LEGACY_UNKNOWN".equals(entity.getReduceOnlySource())) {
                entity.setReduceOnlySource("UNAVAILABLE");
            }
            entity.setClosePosition(s.closePosition());
            entity.setOrderType(s.type());
            entity.setStatus(s.status());
            entity.setPrice(s.price());
            entity.setAveragePrice(s.averagePrice() != null && s.averagePrice().signum() > 0 ? s.averagePrice() : null);
            entity.setOriginalQuantity(nvl(s.originalQuantity()));
            entity.setExecutedQuantity(nvl(s.executedQuantity()));
            entity.setUpdatedAt(s.updateTime() == null ? LocalDateTime.now(ZoneOffset.UTC) : LocalDateTime.ofInstant(s.updateTime(), ZoneOffset.UTC));
            int persisted;
            if (entity.getId() == null) {
                persisted = orderMapper.insert(entity);
                if (persisted != 1) {
                    throw new IllegalStateException("Binance 订单事实未写入本地订单账本 orderId=" + s.orderId());
                }
            } else {
                // 订单历史与活动订单列表可能返回较旧快照。更新必须走 SQL 原子单调合并，
                // 不能用 updateById 把已成交数量或终态回滚；返回 0 表示事实冲突/过期，保留现有账本。
                persisted = orderMapper.mergeExchangeFactIfMonotonic(entity);
            }
            ledgerChanged |= persisted == 1 && visibleChanged;
            if (persisted == 1 && sourceFactsChanged) {
                projectionDirtySymbols.add(s.symbol().toUpperCase(Locale.ROOT));
            }
        }
        if (ledgerChanged && ledgerChanges != null) {
            ledgerChanges.committed(org.dromara.quant.execution.LedgerChangeHub.Kind.ORDER, credential.getId());
        }
        if (tradeCycleProjectionService != null) {
            projectionDirtySymbols.forEach(symbol -> tradeCycleProjectionService.markDirty(credential.getId(), symbol));
        }
    }

    /**
     * 同步交易所成交事实。已落库的交易所事实不可被重放覆盖；仅允许补齐此前缺失且可证明的策略归属。
     */
    private record TradePage(Map<Long, QuantOrder> orders, Map<Long, QuantTrade> trades,
                             Map<Long, List<QuantTrade>> byOrder) { }

    /** 仅合并同交易对、成交身份唯一的页。重复成交仍按输入顺序读取前一笔写入的结果。 */
    private TradePage loadTradePage(Long credentialId, List<ExchangeGateway.TradeSnapshot> snapshots) {
        if (snapshots.size() < 2 || snapshots.getFirst() == null) return null;
        String symbol = snapshots.getFirst().symbol();
        Set<Long> tradeIds = new HashSet<>();
        Set<Long> orderIds = new HashSet<>();
        for (var fill : snapshots) {
            if (fill == null || symbol == null || !symbol.equals(fill.symbol()) || fill.tradeId() == null
                || !tradeIds.add(fill.tradeId())) return null;
            if (fill.orderId() != null) orderIds.add(fill.orderId());
        }
        Map<Long, QuantOrder> orders = new HashMap<>();
        if (!orderIds.isEmpty()) {
            for (var row : orderMapper.selectList(new LambdaQueryWrapper<QuantOrder>()
                .eq(QuantOrder::getCredentialId, credentialId).eq(QuantOrder::getSymbol, symbol).in(QuantOrder::getExchangeOrderId, orderIds))) {
                if (orders.put(row.getExchangeOrderId(), row) != null) throw new IllegalStateException("成交关联的订单身份不唯一");
            }
        }
        Map<Long, QuantTrade> trades = new HashMap<>();
        Map<Long, List<QuantTrade>> byOrder = new HashMap<>();
        var query = new LambdaQueryWrapper<QuantTrade>().eq(QuantTrade::getCredentialId, credentialId).eq(QuantTrade::getSymbol, symbol);
        if (tradeFillLifecycle != null && !orderIds.isEmpty()) {
            query.and(w -> w.in(QuantTrade::getExchangeTradeId, tradeIds).or().in(QuantTrade::getExchangeOrderId, orderIds));
        } else {
            query.in(QuantTrade::getExchangeTradeId, tradeIds);
        }
        for (var row : tradeMapper.selectList(query)) {
            if (trades.put(row.getExchangeTradeId(), row) != null) throw new IllegalStateException("成交账本身份不唯一");
            if (tradeFillLifecycle != null) byOrder.computeIfAbsent(row.getExchangeOrderId(), ignored -> new ArrayList<>()).add(row);
        }
        return new TradePage(orders, trades, byOrder);
    }

    private int syncTrades(QuantCredential credential, List<ExchangeGateway.TradeSnapshot> snapshots) {
        var page = loadTradePage(credential.getId(), snapshots);
        Map<Long, RecentFilledOrder> recentFilledOrders = new LinkedHashMap<>();
        Map<FillIdentity, java.math.BigDecimal> cumulativeFillQuantities = tradeFillLifecycle == null
            ? Map.of() : cumulativeFillQuantities(credential, snapshots, page);
        int acceptedTradeCount = 0;
        Instant postFillBalanceCutoff = Instant.now().minus(POST_FILL_BALANCE_CAPTURE_WINDOW);
        boolean live = "LIVE".equalsIgnoreCase(credential.getRunMode());
        boolean projectionDirty = false;
        for (ExchangeGateway.TradeSnapshot s : snapshots) {
            // Pagination identity is mandatory, but incomplete money facts must still reach the
            // raw-fill journal so incomplete facts are retained for review without fabricating a trade row.
            if (s == null || s.symbol() == null || s.symbol().isBlank() || s.tradeId() == null || s.tradeId() <= 0 || s.time() == null) {
                throw new IllegalStateException("Binance 成交缺少稳定的交易对/成交/时间标识，拒绝推进历史游标");
            }
            QuantOrder sourceOrder = s.orderId() == null ? null : page != null ? page.orders().get(s.orderId()) : orderMapper.selectOne(new LambdaQueryWrapper<QuantOrder>()
                .eq(QuantOrder::getCredentialId, credential.getId())
                .eq(QuantOrder::getSymbol, s.symbol())
                .eq(QuantOrder::getExchangeOrderId, s.orderId()));

            List<String> incompleteFields = new ArrayList<>(7);
            if (s.orderId() == null || s.orderId() <= 0) incompleteFields.add("orderId");
            if (!java.util.Set.of("BUY", "SELL").contains(s.side() == null ? "" : s.side().toUpperCase(Locale.ROOT))) incompleteFields.add("side");
            if (s.quantity() == null || s.quantity().signum() <= 0) incompleteFields.add("quantity");
            if (s.price() == null || s.price().signum() <= 0) incompleteFields.add("price");
            if (s.commission() == null || s.commission().signum() < 0) incompleteFields.add("commission");
            if (s.realizedPnl() == null) incompleteFields.add("realizedPnl");
            if (s.commissionAsset() == null || !s.commissionAsset().matches("[A-Za-z0-9]{2,20}")) incompleteFields.add("commissionAsset");
            boolean completeFacts = incompleteFields.isEmpty();
            if (!completeFacts) {
                String status = fillJournal.attribute(s, sourceOrder, credential.getId());
                if ("CONFLICT".equals(status)) {
                    log.error("Binance 成交的不完整不可变事实与已持久化的原始事实冲突 credentialId={} runMode={} symbol={} exchangeTradeId={} orderId={} missingFields={}",
                        credential.getId(), credential.getRunMode(), s.symbol(), s.tradeId(), s.orderId(), incompleteFields);
                } else {
                    log.warn("Binance 成交的不完整不可变事实已保留待核查；未伪造本地数值型成交记录 credentialId={} runMode={} symbol={} exchangeTradeId={} orderId={} missingFields={} journalStatus={}",
                        credential.getId(), credential.getRunMode(), s.symbol(), s.tradeId(), s.orderId(), incompleteFields, status);
                }
                continue;
            }

            if (!live) {
                String journalStatus = fillJournal.attributeIfPresent(s, sourceOrder, credential.getId());
                if ("CONFLICT".equals(journalStatus)) {
                    log.error("完整的 TESTNET 成交与较早的交易所原始事实冲突；未写入本地成交记录 credentialId={} symbol={} exchangeTradeId={} orderId={}",
                        credential.getId(), s.symbol(), s.tradeId(), s.orderId());
                    continue;
                }
            }

            // First persist/check the raw exchange fact WITHOUT allocating it. Only after the local
            // trade identity is verified may strategy attribution mutate the allocation ledger.
            if (live) {
                String rawStatus = fillJournal.attribute(s, null, credential.getId());
                if ("CONFLICT".equals(rawStatus)) {
                    log.error("LIVE 成交日志已隔离冲突的原始事实；未修改本地成交账本 credentialId={} symbol={} exchangeTradeId={}",
                        credential.getId(), s.symbol(), s.tradeId());
                    continue;
                }
            }
            QuantTrade entity = page == null ? null : page.trades().get(s.tradeId());
            // Existing rows that may be enriched must use the current locked facts, never a stale page image.
            if (page == null || entity != null && (entity.getCommissionAsset() == null
                || s.positionSide() != null && (entity.getPositionSide() == null || entity.getPositionSide().isBlank())
                || !live && sourceOrder != null && sourceOrder.getStrategyId() != null && sourceOrder.getStrategyInstanceId() != null
                    && (entity.getStrategyId() == null || entity.getStrategyInstanceId() == null))) {
                entity = tradeMapper.selectOne(new LambdaQueryWrapper<QuantTrade>()
                    .eq(QuantTrade::getCredentialId, credential.getId())
                    .eq(QuantTrade::getSymbol, s.symbol())
                    .eq(QuantTrade::getExchangeTradeId, s.tradeId())
                    .last(page != null, "FOR UPDATE"));
            }

            if (entity == null) {
                entity = new QuantTrade();
                entity.setCredentialId(credential.getId());
                entity.setSymbol(s.symbol());
                entity.setExchangeTradeId(s.tradeId());
                entity.setExchangeOrderId(s.orderId());
                entity.setSide(s.side());
                entity.setPositionSide(s.positionSide() == null ? null : s.positionSide().toUpperCase(Locale.ROOT));
                entity.setQuantity(s.quantity());
                entity.setPrice(s.price());
                entity.setCommission(s.commission());
                entity.setCommissionAsset(s.commissionAsset());
                entity.setRealizedPnl(s.realizedPnl());
                // Funding income is stored separately in quant_financial_event. Zero is only
                // an initial display default; a replay must never erase a previously stored value.
                entity.setFundingFee(BigDecimal.ZERO);
                entity.setTradeTime(LocalDateTime.ofInstant(s.time(), ZoneOffset.UTC));
                if (!live) {
                    mergeStrategyAttribution(entity, sourceOrder);
                }
                try {
                    if (tradeMapper.insert(entity) != 1) {
                        throw new IllegalStateException("Binance成交事实未写入本地成交账本");
                    }
                    projectionDirty = true;
                } catch (DuplicateKeyException concurrentInsert) {
                    // Binance trade IDs are scoped by symbol; use the exact ledger identity
                    // with a locking/current read so a concurrent winner remains visible
                    // even under MySQL REPEATABLE READ.
                    QuantTrade raced = tradeMapper.selectOne(new LambdaQueryWrapper<QuantTrade>()
                        .eq(QuantTrade::getCredentialId, credential.getId())
                        .eq(QuantTrade::getSymbol, s.symbol())
                        .eq(QuantTrade::getExchangeTradeId, s.tradeId())
                        .last("FOR UPDATE"));
                    if (raced == null) {
                        throw concurrentInsert;
                    }
                    if (!sameText(raced.getSymbol(), s.symbol())) {
                        String conflict = "同一账户的 Binance 成交 ID 已绑定其他交易对；保留已有成交账本，隔离当前原始成交：exchangeTradeId="
                            + s.tradeId() + ", storedSymbol=" + raced.getSymbol() + ", incomingSymbol=" + s.symbol();
                        if (!live) {
                            throw new IllegalStateException(conflict, concurrentInsert);
                        }
                        fillJournal.quarantineConflict(credential.getId(), s.symbol(), s.tradeId(), conflict);
                        log.error("Binance 成交 ID 与账户级唯一键中的已有交易对冲突；当前原始成交已隔离 credentialId={} exchangeTradeId={} storedSymbol={} incomingSymbol={}",
                            credential.getId(), s.tradeId(), raced.getSymbol(), s.symbol());
                        continue;
                    }
                    boolean attributionChanged;
                    boolean commissionAssetChanged;
                    boolean positionSideChanged;
                    try {
                        assertImmutableTradeFacts(raced, s);
                        if (live) {
                            assertStrategyAttributionCompatible(raced, sourceOrder);
                            attributionChanged = false;
                        } else {
                            attributionChanged = mergeStrategyAttribution(raced, sourceOrder);
                        }
                        commissionAssetChanged = mergeCommissionAsset(raced, s);
                        positionSideChanged = mergePositionSide(raced, s);
                    } catch (IllegalStateException conflict) {
                        if (!live) {
                            throw conflict;
                        }
                        fillJournal.quarantineConflict(credential.getId(), s.symbol(), s.tradeId(), conflict.getMessage());
                        log.error("并发写入的本地成交与 Binance 成交冲突；已隔离原始事实 credentialId={} symbol={} exchangeTradeId={}",
                            credential.getId(), s.symbol(), s.tradeId());
                        continue;
                    }
                    if ((attributionChanged || commissionAssetChanged || positionSideChanged) && tradeMapper.updateById(raced) != 1) {
                        throw new IllegalStateException("无法安全补充并发 Binance 成交的归属信息", concurrentInsert);
                    }
                    entity = raced;
                    projectionDirty |= attributionChanged || commissionAssetChanged || positionSideChanged;
                    log.debug("并发对账已写入相同成交事实，跳过重复插入 credentialId={} symbol={} exchangeTradeId={}",
                        credential.getId(), s.symbol(), s.tradeId());
                }
            } else {
                boolean attributionChanged;
                boolean commissionAssetChanged;
                boolean positionSideChanged;
                try {
                    assertImmutableTradeFacts(entity, s);
                    if (live) {
                        assertStrategyAttributionCompatible(entity, sourceOrder);
                        attributionChanged = false;
                    } else {
                        attributionChanged = mergeStrategyAttribution(entity, sourceOrder);
                    }
                    commissionAssetChanged = mergeCommissionAsset(entity, s);
                    positionSideChanged = mergePositionSide(entity, s);
                } catch (IllegalStateException conflict) {
                    if (!live) {
                        throw conflict;
                    }
                    fillJournal.quarantineConflict(credential.getId(), s.symbol(), s.tradeId(), conflict.getMessage());
                    log.error("已持久化的本地成交与 Binance 成交冲突；已隔离原始事实 credentialId={} symbol={} exchangeTradeId={}",
                        credential.getId(), s.symbol(), s.tradeId());
                    continue;
                }
                if ((attributionChanged || commissionAssetChanged || positionSideChanged) && tradeMapper.updateById(entity) != 1) {
                    throw new IllegalStateException("无法安全补充 Binance 成交的归属信息：credentialId="
                        + credential.getId() + ", symbol=" + s.symbol() + ", exchangeTradeId=" + s.tradeId());
                }
                projectionDirty |= attributionChanged || commissionAssetChanged || positionSideChanged;
            }

            boolean strategyAttributionConfirmed = !live && sourceOrder != null
                && sourceOrder.getStrategyId() != null && sourceOrder.getStrategyInstanceId() != null
                && Objects.equals(entity.getStrategyId(), sourceOrder.getStrategyId())
                && Objects.equals(entity.getStrategyInstanceId(), sourceOrder.getStrategyInstanceId());
            if (live && sourceOrder != null && sourceOrder.getStrategyId() != null && sourceOrder.getStrategyInstanceId() != null) {
                String status = fillJournal.attribute(s, sourceOrder, credential.getId());
                if ("ATTRIBUTED".equals(status)) {
                    strategyAttributionConfirmed = true;
                    // attribute() has already CAS-persisted ownership with the allocation and journal.
                    // Refresh only this in-memory entity for downstream lifecycle callbacks; do not issue a second UPDATE.
                    if (mergeStrategyAttribution(entity, sourceOrder)) {
                        projectionDirty = true;
                    }
                } else if ("CONFLICT".equals(status)) {
                    log.error("本地事实核验后，LIVE 成交归属出现冲突；主成交账本保留未确认的策略归属 credentialId={} symbol={} exchangeTradeId={}",
                        credential.getId(), s.symbol(), s.tradeId());
                }
            }
            if (strategyAttributionConfirmed && tradeFillLifecycle != null) {
                tradeFillLifecycle.onReconciledFill(credential.getId(), credential.getRunMode(), s,
                    cumulativeFillQuantities.get(new FillIdentity(s.symbol().toUpperCase(Locale.ROOT), s.tradeId())), sourceOrder);
            }
            acceptedTradeCount++;
            // Only fills observed in the recent window can have a meaningful post-fill
            // wallet snapshot. Replaying historical fills and reading today's balance would
            // write a false historical fact into quant_order.
            if (sourceOrder != null && sourceOrder.getId() != null && !s.time().isBefore(postFillBalanceCutoff)) {
                recentFilledOrders.merge(sourceOrder.getId(), new RecentFilledOrder(sourceOrder, s.time()),
                    (current, incoming) -> incoming.fillTime().isAfter(current.fillTime()) ? incoming : current);
            }
        }
        if (projectionDirty && ledgerChanges != null) {
            ledgerChanges.committed(org.dromara.quant.execution.LedgerChangeHub.Kind.TRADE, credential.getId());
        }
        if (!recentFilledOrders.isEmpty()) {
            RecentFilledOrder latestFill = recentFilledOrders.values().stream()
                .max(java.util.Comparator.comparing(RecentFilledOrder::fillTime)).orElseThrow();
            Runnable capture = () -> capturePostFillBalance(credential, latestFill);
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        capture.run();
                    }
                });
            } else {
                capture.run();
            }
        }
        if (projectionDirty && tradeCycleProjectionService != null && !snapshots.isEmpty()) {
            tradeCycleProjectionService.markDirty(credential.getId(), snapshots.getFirst().symbol());
        }
        return acceptedTradeCount;
    }

    /** Compute the order cumulative quantity at each historical fill, excluding replayed ledger rows. */
    private Map<FillIdentity, BigDecimal> cumulativeFillQuantities(QuantCredential credential,
                                                                   List<ExchangeGateway.TradeSnapshot> snapshots, TradePage page) {
        Map<String, List<ExchangeGateway.TradeSnapshot>> byOrder = new LinkedHashMap<>();
        for (ExchangeGateway.TradeSnapshot snapshot : snapshots) {
            if (snapshot != null && snapshot.symbol() != null && snapshot.orderId() != null && snapshot.tradeId() != null
                && snapshot.time() != null && snapshot.quantity() != null && snapshot.quantity().signum() > 0) {
                String key = snapshot.symbol().toUpperCase(Locale.ROOT) + ":" + snapshot.orderId();
                byOrder.computeIfAbsent(key, ignored -> new ArrayList<>()).add(snapshot);
            }
        }
        Map<FillIdentity, BigDecimal> result = new HashMap<>();
        for (List<ExchangeGateway.TradeSnapshot> orderFills : byOrder.values()) {
            ExchangeGateway.TradeSnapshot first = orderFills.getFirst();
            Map<Long, ExchangeGateway.TradeSnapshot> incoming = new HashMap<>();
            orderFills.forEach(fill -> incoming.put(fill.tradeId(), fill));
            List<FillQuantityPoint> orderedFills = new ArrayList<>();
            var storedFills = page != null ? page.byOrder().getOrDefault(first.orderId(), List.of())
                : tradeMapper.selectList(new LambdaQueryWrapper<QuantTrade>()
                    .eq(QuantTrade::getCredentialId, credential.getId())
                    .eq(QuantTrade::getSymbol, first.symbol())
                    .eq(QuantTrade::getExchangeOrderId, first.orderId()));
            storedFills.stream().filter(stored -> !incoming.containsKey(stored.getExchangeTradeId())
                    && stored.getQuantity() != null && stored.getTradeTime() != null)
                .map(stored -> new FillQuantityPoint(stored.getExchangeTradeId(), stored.getQuantity(),
                    stored.getTradeTime().toInstant(ZoneOffset.UTC), false)).forEach(orderedFills::add);
            incoming.values().stream().map(fill -> new FillQuantityPoint(fill.tradeId(), fill.quantity(), fill.time(), true))
                .forEach(orderedFills::add);
            orderedFills.sort(Comparator.comparing(FillQuantityPoint::time).thenComparing(FillQuantityPoint::tradeId));
            BigDecimal cumulative = BigDecimal.ZERO;
            for (FillQuantityPoint fill : orderedFills) {
                cumulative = cumulative.add(fill.quantity());
                if (fill.incoming()) {
                    result.put(new FillIdentity(first.symbol().toUpperCase(Locale.ROOT), fill.tradeId()), cumulative);
                }
            }
        }
        return result;
    }

    private record FillQuantityPoint(Long tradeId, BigDecimal quantity, Instant time, boolean incoming) {
    }

    private record FillIdentity(String symbol, Long tradeId) {
    }

    private static void assertImmutableTradeFacts(QuantTrade stored, ExchangeGateway.TradeSnapshot incoming) {
        List<String> conflictingFields = new ArrayList<>();
        if (!Objects.equals(stored.getExchangeOrderId(), incoming.orderId())) conflictingFields.add("exchangeOrderId");
        if (!sameText(stored.getSymbol(), incoming.symbol())) conflictingFields.add("symbol");
        if (stored.getPositionSide() != null && incoming.positionSide() != null
            && !sameText(stored.getPositionSide(), incoming.positionSide())) conflictingFields.add("positionSide");
        if (!sameText(stored.getSide(), incoming.side())) conflictingFields.add("side");
        if (!sameDecimal(stored.getQuantity(), incoming.quantity())) conflictingFields.add("quantity");
        if (!sameDecimal(stored.getPrice(), incoming.price())) conflictingFields.add("price");
        if (!sameDecimal(stored.getCommission(), incoming.commission())) conflictingFields.add("commission");
        if (stored.getCommissionAsset() != null && incoming.commissionAsset() != null
            && !sameText(stored.getCommissionAsset(), incoming.commissionAsset())) conflictingFields.add("commissionAsset");
        if (!sameDecimal(stored.getRealizedPnl(), incoming.realizedPnl())) conflictingFields.add("realizedPnl");
        if (!sameTradeTime(stored.getTradeTime(), incoming.time())) conflictingFields.add("tradeTime");
        if (!conflictingFields.isEmpty()) {
            String timeDetails = "";
            if (conflictingFields.contains("tradeTime")) {
                LocalDateTime incomingTradeTimeUtc = incoming.time() == null
                    ? null : LocalDateTime.ofInstant(incoming.time(), ZoneOffset.UTC);
                String deltaSeconds = stored.getTradeTime() == null || incomingTradeTimeUtc == null ? "unknown"
                    : String.valueOf(Duration.between(stored.getTradeTime(), incomingTradeTimeUtc).getSeconds());
                timeDetails = ", persistedTradeTime=" + stored.getTradeTime()
                    + ", incomingTradeTimeUtc=" + incomingTradeTimeUtc
                    + ", timeDeltaSeconds=" + deltaSeconds;
            }
            throw new IllegalStateException("已持久化的本地成交与 Binance 不可变成交事实冲突，拒绝覆盖：symbol="
                + incoming.symbol() + ", exchangeTradeId=" + incoming.tradeId() + ", exchangeOrderId=" + incoming.orderId()
                + ", conflictingFields=" + String.join(",", conflictingFields) + timeDetails);
        }
    }

    /**
     * Validate existing ownership without writing it before strategy fill allocation is confirmed.
     */
    private static void assertStrategyAttributionCompatible(QuantTrade trade, QuantOrder sourceOrder) {
        if (sourceOrder == null || sourceOrder.getStrategyId() == null || sourceOrder.getStrategyInstanceId() == null) {
            return;
        }
        if (trade.getStrategyId() != null && !trade.getStrategyId().equals(sourceOrder.getStrategyId())
            || trade.getStrategyInstanceId() != null && !trade.getStrategyInstanceId().equals(sourceOrder.getStrategyInstanceId())) {
            throw new IllegalStateException("Binance 成交的策略归属与已持久化的所有权信息冲突：exchangeOrderId="
                + sourceOrder.getExchangeOrderId());
        }
    }

    /**
     * Enrich absent strategy ownership only from the exact local order. Existing non-null ownership is immutable.
     */
    private static boolean mergeStrategyAttribution(QuantTrade trade, QuantOrder sourceOrder) {
        if (sourceOrder == null || sourceOrder.getStrategyId() == null || sourceOrder.getStrategyInstanceId() == null) {
            return false;
        }
        if (trade.getStrategyId() != null && !trade.getStrategyId().equals(sourceOrder.getStrategyId())
            || trade.getStrategyInstanceId() != null && !trade.getStrategyInstanceId().equals(sourceOrder.getStrategyInstanceId())) {
            throw new IllegalStateException("Binance 成交的策略归属与已持久化的所有权信息冲突：exchangeOrderId="
                + sourceOrder.getExchangeOrderId());
        }
        boolean changed = false;
        if (trade.getStrategyId() == null) {
            trade.setStrategyId(sourceOrder.getStrategyId());
            changed = true;
        }
        if (trade.getStrategyInstanceId() == null) {
            trade.setStrategyInstanceId(sourceOrder.getStrategyInstanceId());
            changed = true;
        }
        return changed;
    }

    private static boolean mergePositionSide(QuantTrade trade, ExchangeGateway.TradeSnapshot incoming) {
        if (incoming.positionSide() == null || incoming.positionSide().isBlank()) {
            return false;
        }
        String positionSide = incoming.positionSide().trim().toUpperCase(Locale.ROOT);
        if (trade.getPositionSide() != null && !trade.getPositionSide().isBlank()) {
            if (!trade.getPositionSide().equalsIgnoreCase(positionSide)) {
                throw new IllegalStateException("Binance成交持仓方向与本地不可变事实冲突");
            }
            return false;
        }
        trade.setPositionSide(positionSide);
        return true;
    }

    private static boolean mergeCommissionAsset(QuantTrade trade, ExchangeGateway.TradeSnapshot incoming) {
        if (incoming.commissionAsset() == null || incoming.commissionAsset().isBlank()) {
            return false;
        }
        if (trade.getCommissionAsset() != null && !trade.getCommissionAsset().equalsIgnoreCase(incoming.commissionAsset())) {
            throw new IllegalStateException("Binance成交手续费资产与本地不可变事实冲突");
        }
        if (trade.getCommissionAsset() == null) {
            trade.setCommissionAsset(incoming.commissionAsset().toUpperCase(Locale.ROOT));
            return true;
        }
        return false;
    }

    private static boolean sameText(String left, String right) {
        return left == null ? right == null : right != null && left.equalsIgnoreCase(right);
    }

    private static boolean sameDecimal(BigDecimal left, BigDecimal right) {
        return left == null ? right == null : right != null && left.compareTo(right) == 0;
    }

    private static boolean sameTradeTime(LocalDateTime stored, Instant incoming) {
        if (stored == null || incoming == null) {
            return stored == null && incoming == null;
        }
        // Match MySQL DATETIME(0) fractional-second rounding during persistence.
        LocalDateTime incomingUtc = LocalDateTime.ofInstant(incoming, ZoneOffset.UTC);
        LocalDateTime persistedPrecision = incomingUtc.truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        if (incomingUtc.getNano() >= 500_000_000) {
            persistedPrecision = persistedPrecision.plusSeconds(1);
        }
        return stored.equals(persistedPrecision);
    }

    /** Capture one best-effort wallet snapshot for the latest recent fill in this batch. */
    private void capturePostFillBalance(QuantCredential credential, RecentFilledOrder candidate) {
        QuantOrder order = candidate.order();
        Long orderId = order.getId();
        if (orderId == null || !balanceSnapshotTasks.add(orderId)) {
            return;
        }
        Thread.startVirtualThread(() -> {
            try {
                LocalDateTime requestedAt = LocalDateTime.now(ZoneOffset.UTC);
                LocalDateTime latestFillTime = LocalDateTime.ofInstant(candidate.fillTime(), ZoneOffset.UTC);
                if (orderMapper.claimPostFillBalanceSnapshot(orderId, requestedAt, latestFillTime) != 1) {
                    return;
                }
                ExchangeGateway.Credential exchangeCredential = new ExchangeGateway.Credential(credential.getApiKey(), credential.getSecretKey(),
                    credential.getSignatureType(), credential.getRunMode());
                ExchangeGateway.AccountSnapshot snapshot = gateway.queryAccountFresh(exchangeCredential);
                if (snapshot == null || snapshot.walletBalance() == null) {
                    return;
                }
                orderMapper.savePostFillBalanceSnapshot(orderId, snapshot.walletBalance(), LocalDateTime.now(ZoneOffset.UTC));
            } catch (RuntimeException ex) {
                // Balance is informational; an unavailable snapshot must never affect order or position handling.
                log.debug("成交后账户余额核实失败 credentialId={} orderId={} errorType={}",
                    credential.getId(), orderId, ex.getClass().getSimpleName());
            } finally {
                balanceSnapshotTasks.remove(orderId);
            }
        });
    }

    /** Share the collector's canonical identity so collection and persistence deduplicate identically. */
    static String financialEventIdentityKey(ExchangeGateway.IncomeSnapshot event) {
        return org.dromara.quant.execution.StrictBinanceIncomeCollector.identityKey(event);
    }

    private QuantTrade findFinancialEventTrade(Long credentialId, String symbol, Long exchangeTradeId) {
        if (exchangeTradeId == null || exchangeTradeId <= 0 || symbol == null || symbol.isBlank()) {
            return null;
        }
        return tradeMapper.selectOne(new LambdaQueryWrapper<QuantTrade>()
            .eq(QuantTrade::getCredentialId, credentialId)
            .eq(QuantTrade::getSymbol, symbol)
            .eq(QuantTrade::getExchangeTradeId, exchangeTradeId));
    }

    private static final class FinancialLedgerConflictException extends IllegalStateException {
        private FinancialLedgerConflictException(String message) {
            super(message);
        }
    }

    /**
     * 同步交易所财务流水到独立账本；只使用 Binance 明确提供的 tradeId 关联成交和策略归属。
     */
    private void syncFinancialEvents(QuantCredential credential, List<ExchangeGateway.IncomeSnapshot> snapshots) {
        for (ExchangeGateway.IncomeSnapshot s : snapshots) {
            if (s.transactionId() == null) {
                continue;
            }
            // Missing financial facts are unknown, not zero/current-time defaults.
            if (s.incomeType() == null || s.incomeType().isBlank() || s.amount() == null || s.asset() == null || s.asset().isBlank() || s.time() == null) {
                throw new IllegalStateException("Binance 财务事件缺少必要事实：credentialId="
                    + credential.getId() + ", transactionId=" + s.transactionId());
            }
            LocalDateTime eventTime = LocalDateTime.ofInstant(s.time(), ZoneOffset.UTC);
            String identityKey = financialEventIdentityKey(s);
            QuantFinancialEventVo vo = financialEventMapper.selectVoOne(new LambdaQueryWrapper<QuantFinancialEvent>()
                .eq(QuantFinancialEvent::getCredentialId, credential.getId())
                .eq(QuantFinancialEvent::getEventIdentityKey, identityKey));
            QuantFinancialEvent entity = null;
            if (vo != null) {
                entity = new QuantFinancialEvent();
                entity.setId(vo.getId());
                entity.setCredentialId(vo.getCredentialId());
                entity.setStrategyId(vo.getStrategyId());
                entity.setStrategyInstanceId(vo.getStrategyInstanceId());
                entity.setSymbol(vo.getSymbol());
                entity.setEventType(vo.getEventType());
                entity.setAmount(vo.getAmount());
                entity.setAsset(vo.getAsset());
                entity.setExchangeTransactionId(vo.getExchangeTransactionId());
                entity.setExchangeTradeId(vo.getExchangeTradeId());
                entity.setInfo(vo.getInfo());
                entity.setEventTime(vo.getEventTime());
                entity.setCreatedAt(vo.getCreatedAt());

                // The exchange financial fact is immutable. An optional tradeId may enrich
                // a legacy row, but conflicting links or strategy owners must never be overwritten.
                boolean updateRequired = false;
                List<String> conflictingFields = new ArrayList<>();
                if (entity.getExchangeTradeId() != null && s.tradeId() != null
                    && !entity.getExchangeTradeId().equals(s.tradeId())) {
                    conflictingFields.add("exchangeTradeId");
                } else if (entity.getExchangeTradeId() == null && s.tradeId() != null) {
                    entity.setExchangeTradeId(s.tradeId());
                    updateRequired = true;
                }
                Long linkedTradeId = entity.getExchangeTradeId() == null ? s.tradeId() : entity.getExchangeTradeId();
                QuantTrade linkedTrade = findFinancialEventTrade(credential.getId(), s.symbol(), linkedTradeId);
                if (linkedTrade != null) {
                    if ((entity.getStrategyId() != null && linkedTrade.getStrategyId() != null
                            && !entity.getStrategyId().equals(linkedTrade.getStrategyId()))
                        || (entity.getStrategyInstanceId() != null && linkedTrade.getStrategyInstanceId() != null
                            && !entity.getStrategyInstanceId().equals(linkedTrade.getStrategyInstanceId()))) {
                        conflictingFields.add("strategyAttribution");
                    } else {
                        if (entity.getStrategyId() == null && linkedTrade.getStrategyId() != null) {
                            entity.setStrategyId(linkedTrade.getStrategyId());
                            updateRequired = true;
                        }
                        if (entity.getStrategyInstanceId() == null && linkedTrade.getStrategyInstanceId() != null) {
                            entity.setStrategyInstanceId(linkedTrade.getStrategyInstanceId());
                            updateRequired = true;
                        }
                    }
                }

                boolean sameTime = entity.getEventTime() != null
                    && entity.getEventTime().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
                        .equals(eventTime.truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
                if (!Objects.equals(entity.getSymbol(), s.symbol())) conflictingFields.add("symbol");
                if (!Objects.equals(entity.getEventType(), s.incomeType())) conflictingFields.add("eventType");
                if (entity.getAmount() == null || entity.getAmount().compareTo(s.amount()) != 0) conflictingFields.add("amount");
                if (!Objects.equals(entity.getAsset(), s.asset())) conflictingFields.add("asset");
                if (!Objects.equals(entity.getInfo(), s.info())) conflictingFields.add("info");
                if (!sameTime) conflictingFields.add("eventTime");
                if (!conflictingFields.isEmpty()) {
                    /*
                     * Narrow compatibility repair for rows written by the legacy Beijing-local-time
                     * representation: every non-time fact and direct ownership link must still match.
                     */
                    boolean legacyBeijingTime = conflictingFields.equals(List.of("eventTime"))
                        && entity.getEventTime() != null
                        && entity.getEventTime().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
                            .equals(eventTime.plusHours(8).truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
                    if (legacyBeijingTime && entity.getId() != null) {
                        entity.setEventTime(eventTime);
                        if (financialEventMapper.updateById(entity) != 1) {
                            throw new IllegalStateException("无法安全规范化旧版北京时间财务事件：credentialId="
                                + credential.getId() + ", transactionId=" + s.transactionId());
                        }
                        log.warn("为匹配 Binance 财务事件，已将旧版北京时间 eventTime 规范化为 UTC credentialId={} transactionId={}",
                            credential.getId(), s.transactionId());
                        continue;
                    }
                    // Any other mismatch remains a hard reconciliation failure; do not advance the cursor.
                    throw new FinancialLedgerConflictException("Binance 财务事件与已持久化账本冲突：credentialId="
                        + credential.getId() + ", transactionId=" + s.transactionId() + ", fields=" + String.join(",", conflictingFields));
                }
                if (updateRequired && entity.getId() != null && financialEventMapper.updateById(entity) != 1) {
                    throw new IllegalStateException("无法补充财务事件的精确成交归属：credentialId="
                        + credential.getId() + ", transactionId=" + s.transactionId());
                }
                continue;
            }
            entity = new QuantFinancialEvent();
            entity.setCredentialId(credential.getId());
            entity.setExchangeTransactionId(s.transactionId());
            entity.setExchangeTradeId(s.tradeId());
            entity.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
            entity.setSymbol(s.symbol());
            entity.setEventType(s.incomeType());
            entity.setEventIdentityKey(identityKey);
            entity.setAmount(s.amount());
            entity.setAsset(s.asset());
            entity.setInfo(s.info());
            entity.setEventTime(eventTime);
            QuantTrade linkedTrade = findFinancialEventTrade(credential.getId(), s.symbol(), s.tradeId());
            if (linkedTrade != null) {
                entity.setStrategyId(linkedTrade.getStrategyId());
                entity.setStrategyInstanceId(linkedTrade.getStrategyInstanceId());
            }
            if (financialEventMapper.insert(entity) != 1) {
                throw new IllegalStateException("Binance 财务事件未能持久化：credentialId="
                    + credential.getId() + ", transactionId=" + s.transactionId());
            }
        }
    }

    /**
     * 同步交易所保护单状态。
     */
    private int syncProtectionOrders(QuantCredential credential, String symbol, List<ExchangeGateway.PositionSnapshot> positions,
                                     List<ExchangeGateway.ProtectionOrderSnapshot> snapshots) {
        int unmatchedLiveProtections = 0;
        for (ExchangeGateway.ProtectionOrderSnapshot s : snapshots) {
            QuantPosition position = findProtectionPosition(credential.getId(), symbol, positions, s.positionSide(), s.side());
            QuantProtectionOrder entity = protectionOrderMapper.selectOne(new LambdaQueryWrapper<QuantProtectionOrder>().eq(QuantProtectionOrder::getCredentialId,
                credential.getId()).eq(QuantProtectionOrder::getExchangeOrderId, s.algoId()));
            if (entity == null && s.clientAlgoId() != null) {
                entity =
                    protectionOrderMapper.selectOne(new LambdaQueryWrapper<QuantProtectionOrder>().eq(QuantProtectionOrder::getCredentialId, credential.getId()).eq(QuantProtectionOrder::getClientOrderId, s.clientAlgoId()));
            }
            if (entity == null) {
                entity = new QuantProtectionOrder();
                entity.setCredentialId(credential.getId());
                entity.setClientOrderId(s.clientAlgoId());
                entity.setProtectionType("EXCHANGE_CONDITIONAL");
            }
            // 活动列表是较早采集的账户视图，不能覆盖本系统保护意图、持仓周期或精确确认的终态。
            if (entity.getId() == null || "EXCHANGE_CONDITIONAL".equals(entity.getProtectionType())) {
                entity.setPositionId(position == null ? null : position.getId());
                entity.setSymbol(symbol);
                entity.setPositionSide(position == null ? normalizeProtectionSide(s.positionSide()) : position.getPositionSide());
                entity.setExchangeOrderId(s.algoId());
                entity.setOrderType(s.type());
                if (s.workingType() != null) {
                    entity.setWorkingType(s.workingType());
                }
                entity.setQuantity(s.quantity());
                entity.setStatus(s.status());
                entity.setStopPrice(s.triggerPrice());
                if (entity.getId() == null) {
                    protectionOrderMapper.insert(entity);
                } else {
                    protectionOrderMapper.updateById(entity);
                }
            }
            // Missing local position mapping is not proof of an absent exchange position.
            // Reconciliation must not cancel a possibly live protective order.
            if (position == null && isOpenProtection(s.status())) {
                unmatchedLiveProtections++;
            }
        }

        // 列表未见不是不存在/撤单/成交证明。终态只由 ProtectionOrderService 精确查询原标识后落库。
        return unmatchedLiveProtections;
    }

    /**
     * 根据保护单定位对应本地持仓。
     */
    private QuantPosition findProtectionPosition(Long credentialId, String symbol, List<ExchangeGateway.PositionSnapshot> snapshots, String exchangePositionSide,
                                                 String orderSide) {
        String wanted = normalizeProtectionSide(exchangePositionSide);
        if (wanted == null && orderSide != null) {
            if ("SELL".equalsIgnoreCase(orderSide)) {
                wanted = "LONG";
            }
            if ("BUY".equalsIgnoreCase(orderSide)) {
                wanted = "SHORT";
            }
        }
        final String matchedDirection = wanted;
        return positionMapper.selectList(new LambdaQueryWrapper<QuantPosition>().eq(QuantPosition::getCredentialId, credentialId).eq(QuantPosition::getSymbol, symbol).gt(QuantPosition::getQuantity, BigDecimal.ZERO)).stream().filter(p -> matchedDirection == null || matchedDirection.equalsIgnoreCase(p.getPositionSide())).findFirst().orElseGet(() -> {
            if (matchedDirection != null) {
                return null;
            }
            for (ExchangeGateway.PositionSnapshot snapshot : snapshots) {
                if (symbol.equalsIgnoreCase(snapshot.symbol()) && snapshot.quantity() != null && snapshot.quantity().signum() != 0) {
                    String direction = "BOTH".equalsIgnoreCase(snapshot.side()) ? (snapshot.quantity().signum() >= 0 ? "LONG" : "SHORT") : normalizeProtectionSide(snapshot.side());
                    return positionMapper.selectOne(new LambdaQueryWrapper<QuantPosition>().eq(QuantPosition::getCredentialId, credentialId).eq(QuantPosition::getSymbol, symbol).eq(QuantPosition::getPositionSide, direction));
                }
            }
            return null;
        });
    }

    private QuantReconcileRecord record(Long credentialId, String result, String detail) {
        QuantReconcileRecord record = new QuantReconcileRecord();
        record.setCredentialId(credentialId);
        record.setReconcileType("FULL");
        record.setResult(result);
        record.setDetailJson(detail);
        record.setReconciledAt(LocalDateTime.now(ZoneOffset.UTC));
        return record;
    }

    /**
     * A fresh account event invalidated an in-flight REST snapshot; safe to fetch again.
     */
    public static final class SnapshotSupersededException extends IllegalStateException {
        private final boolean credentialObsolete;

        public SnapshotSupersededException() {
            this("Binance position snapshot superseded by newer account event");
        }

        public SnapshotSupersededException(String message) {
            this(message, false);
        }

        private SnapshotSupersededException(String message, boolean credentialObsolete) {
            super(message);
            this.credentialObsolete = credentialObsolete;
        }

        public boolean credentialObsolete() { return credentialObsolete; }
    }

    private record AccountPositionSnapshot(ExchangeGateway.AccountSnapshot account, List<ExchangeGateway.PositionSnapshot> positions,
                                           long positionGeneration, long runtimeGeneration, AccountReadKey identity) {
    }

    private record CachedPositionSnapshot(long positionGeneration, long runtimeGeneration, Instant fetchedAt,
                                          ExchangeGateway.AccountSnapshot account, List<ExchangeGateway.PositionSnapshot> positions,
                                          AccountReadKey identity, LocalDateTime fetchStartedAt) {
    }

    private record RecentFilledOrder(QuantOrder order, Instant fillTime) {
    }
}
