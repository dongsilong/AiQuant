package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.exchange.ExchangeHistoryCollector;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * 恢复 PENDING/UNKNOWN/ACCEPTED 执行记录，避免“交易所已接受、应用未落库”后再次下单。
 */
@Slf4j
@RequiredArgsConstructor
@Component
public class ExecutionRecoveryService {
    /**
     * 记录 Mapper。
     */
    private final QuantExecutionRecordMapper recordMapper;
    /**
     * 交易凭证 Mapper。
     */
    private final QuantCredentialMapper credentialMapper;
    /**
     * 交易所统一网关。
     */
    private final ExchangeGateway gateway;
    /**
     * 记录服务。
     */
    private final ExecutionRecordService recordService;
    /**
     * 订单账本服务。
     */
    private final OrderLedgerService orderLedgerService;
    /**
     * 量化模块配置。
     */
    private final QuantProperties properties;
    private volatile LiveOrderDispatcher liveOrderDispatcher;
    private volatile org.springframework.context.ApplicationEventPublisher eventPublisher;

    @Autowired
    public void setEventPublisher(org.springframework.context.ApplicationEventPublisher publisher) {
        this.eventPublisher = java.util.Objects.requireNonNull(publisher);
    }

    /** Immutable terminal OPEN evidence notification. Listeners must re-read exact durable facts. */
    public record VerifiedOpenNotExecuted(Long credentialId, Long strategyId, Long instanceId, String symbol, String key, String clientOrderId) { }

    private void notifyVerifiedOpenNotExecuted(QuantExecutionRecord record) {
        var publisher = eventPublisher;
        if (publisher == null) return;
        try {
            publisher.publishEvent(new VerifiedOpenNotExecuted(record.getCredentialId(), record.getStrategyId(),
                record.getStrategyInstanceId(), record.getSymbol(), record.getIdempotencyKey(), record.getClientOrderId()));
        } catch (RuntimeException deferred) {
            log.debug("已核实未开仓终态唤醒暂不可用，等待既有轮次恢复", deferred);
        }
    }
    private volatile StrategyOrderCrashRecoveryService crashRecovery;
    private volatile org.dromara.quant.paper.PaperTradingService paperTradingService;
    private volatile StrategyOrderIntentMapper strategyOrderIntentMapper;
    private volatile QuantStrategyPositionStateMapper positionStateMapper;

    @Autowired
    public void setCrashRecovery(StrategyOrderCrashRecoveryService recovery) {
        this.crashRecovery = java.util.Objects.requireNonNull(recovery);
    }

    @Autowired
    public void setPaperTradingService(org.dromara.quant.paper.PaperTradingService service) {
        this.paperTradingService = java.util.Objects.requireNonNull(service);
    }

    @Autowired
    public void setStrategyOrderIntentMapper(StrategyOrderIntentMapper mapper) {
        this.strategyOrderIntentMapper = java.util.Objects.requireNonNull(mapper);
    }

    @Autowired
    public void setPositionStateMapper(QuantStrategyPositionStateMapper mapper) {
        this.positionStateMapper = java.util.Objects.requireNonNull(mapper);
    }

    /**
     * 注入 LIVE 派发器以恢复账户和交易对的串行队列状态。
     */
    @Autowired
    public void setLiveOrderDispatcher(LiveOrderDispatcher dispatcher) {
        this.liveOrderDispatcher = java.util.Objects.requireNonNull(dispatcher);
    }

    /**
     * 扫描并恢复未确认的执行记录。
     */
    @Scheduled(fixedDelayString = "#{@quantProperties.runtime.recoverySeconds * 1000}", initialDelay = 20000)
    public void recover() {
        if (!properties.getReconcile().isEnabled()) {
            return;
        }
        final List<QuantExecutionRecord> pending;
        try {
            pending = recordMapper.selectList(new LambdaQueryWrapper<QuantExecutionRecord>().in(QuantExecutionRecord::getExecutionStatus, "PENDING",
                    "UNKNOWN", "CONFIRMED")
                .and(q -> q.isNull(QuantExecutionRecord::getPaperSettled).or().eq(QuantExecutionRecord::getPaperSettled, false))
                // Avoid querying the same unresolved order every scheduler tick, while never expiring it.
                .and(q -> q.isNull(QuantExecutionRecord::getLastRecoveryAt).or().le(QuantExecutionRecord::getLastRecoveryAt, LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1)))
                // Do not drop unresolved orders after 24h; oldest never-retried records are examined first.
                .orderByAsc(QuantExecutionRecord::getLastRecoveryAt).orderByAsc(QuantExecutionRecord::getCreatedAt).last("LIMIT 100"));
        } catch (RuntimeException ex) {
            log.error("扫描待恢复执行记录失败，本轮不释放任何 LIVE 调度票据", ex);
            return;
        }
        if (pending == null) {
            // A null result is not evidence that no unresolved executions exist.
            // Fail closed instead of running any recovery path that could release a guard.
            log.error("待恢复执行记录扫描返回 null，本轮不释放任何 LIVE 调度票据");
            return;
        }
        if (pending.isEmpty()) {
            recoverStrandedFinalizedDispatches();
            recoverStrandedVerifiedOpenAbsences();
            return;
        }
        for (QuantExecutionRecord record : pending) {
            if (record.getCredentialId() == null || record.getSymbol() == null) {
                continue;
            }
            try {
                QuantCredential credential = credentialMapper.selectById(record.getCredentialId());
                if (credential == null) {
                    continue;
                }
                if ("PAPER".equalsIgnoreCase(credential.getRunMode())) {
                    if ("CLOSE".equalsIgnoreCase(record.getOperationType())
                        && "CONFIRMED".equalsIgnoreCase(record.getExecutionStatus())
                        && !Boolean.TRUE.equals(record.getPaperSettled())) {
                        if (!recordService.claimPaperCloseRecovery(record)) {
                            continue;
                        }
                        if (record.getPositionId() == null || record.getTargetQuantity() == null
                            || record.getTargetQuantity().signum() <= 0 || record.getPaperClosePrice() == null
                            || record.getPaperClosePrice().signum() <= 0) {
                            log.error("PAPER 平仓已确认但缺少完整持仓成交事实，禁止猜测补偿 executionId={} credentialId={} symbol={} positionId={} quantity={} closePrice={}",
                                record.getId(), record.getCredentialId(), record.getSymbol(), record.getPositionId(),
                                record.getTargetQuantity(), record.getPaperClosePrice());
                            continue;
                        }
                        if (paperTradingService == null) {
                            log.error("PAPER 平仓恢复服务尚未注入，保持未结算 executionId={} credentialId={}",
                                record.getId(), record.getCredentialId());
                            continue;
                        }
                        paperTradingService.settlePaperExecution(record.getCredentialId(), record.getIdempotencyKey(),
                            record.getPositionId(), record.getTargetQuantity(), record.getPaperClosePrice());
                        log.info("PAPER 平仓恢复结算完成 executionId={} credentialId={} symbol={} positionId={} quantity={} closePrice={}",
                            record.getId(), record.getCredentialId(), record.getSymbol(), record.getPositionId(),
                            record.getTargetQuantity(), record.getPaperClosePrice());
                    }
                    continue;
                }
                recordService.markRecoveryAttempt(record);
                ExchangeGateway.Credential c = new ExchangeGateway.Credential(credential.getApiKey(), credential.getSecretKey(), credential.getSignatureType(),
                    credential.getRunMode());
                ExchangeGateway.OrderSnapshot exact = null;
                boolean exactLookupFailed = false;
                try {
                    exact = gateway.queryOrder(c, record.getSymbol(), record.getExchangeOrderId(), record.getClientOrderId());
                } catch (RuntimeException lookupFailure) {
                    exactLookupFailed = true;
                    log.warn("Binance 精确订单恢复查询失败，继续使用只读兜底查询 executionId={} credentialId={} symbol={} errorType={}",
                        record.getId(), record.getCredentialId(), record.getSymbol(), lookupFailure.getClass().getSimpleName());
                }
                // 每 5 次恢复尝试补查一次历史订单。策略 OPEN 的未执行判定必须使用可证明分页完整的历史接口。
                boolean historyAbsenceVerified = false;
                boolean closeHistoryAbsenceVerified = false;
                if (exact == null && !exactLookupFailed && record.getCreatedAt() != null
                    && record.getRecoveryAttempts() != null && record.getRecoveryAttempts() % 5 == 0
                    && (record.getClientOrderId() != null || record.getExchangeOrderId() != null)) {
                    Instant createdAt = record.getCreatedAt().toInstant(ZoneOffset.UTC);
                    Instant historyFrom = createdAt.minus(Duration.ofMinutes(1));
                    Instant exchangeNow = Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(credential.getRunMode()));
                    boolean verifyOpenAbsence = "OPEN".equalsIgnoreCase(record.getOperationType())
                        && record.getStrategyId() != null && record.getStrategyInstanceId() != null
                        && record.getExchangeOrderId() == null
                        && record.getClientOrderId() != null && !record.getClientOrderId().isBlank();
                    boolean verifyCloseOrderHistory = "CLOSE".equalsIgnoreCase(record.getOperationType())
                        && record.getStrategyId() != null && record.getStrategyInstanceId() != null
                        && record.getClientOrderId() != null && !record.getClientOrderId().isBlank();
                    boolean verifyCompleteHistory = verifyOpenAbsence || verifyCloseOrderHistory;
                    Instant historyTo = verifyOpenAbsence ? exchangeNow : createdAt.plus(Duration.ofMinutes(15));
                    if (historyTo.isAfter(exchangeNow)) {
                        historyTo = exchangeNow;
                    }
                    // Binance may remove canceled/expired orders without fills after 3 days;
                    // older OPEN absence cannot be proven from allOrders and must remain UNKNOWN.
                    Instant historyRetentionStart = exchangeNow.minus(Duration.ofDays(3)).plus(Duration.ofMinutes(1));
                    if (!historyFrom.isAfter(historyTo) && (!verifyCompleteHistory || !historyFrom.isBefore(historyRetentionStart))) {
                        try {
                            List<ExchangeGateway.OrderSnapshot> history;
                            if (verifyCompleteHistory) {
                                history = gateway.queryOrderHistoryComplete(c, record.getSymbol(),
                                    new ExchangeGateway.TimeRange(historyFrom, historyTo), 1000L);
                                if (history == null || history.stream().anyMatch(order -> order == null
                                    || order.orderId() == null || order.orderId() <= 0
                                    || order.symbol() == null || order.symbol().isBlank()
                                    || order.clientOrderId() == null || order.clientOrderId().isBlank()
                                    || order.createTime() == null)) {
                                    throw new IllegalStateException("Binance 完整历史订单结果缺少身份字段，不能核验订单身份");
                                }
                            } else {
                                history = ExchangeHistoryCollector.collect(historyFrom, historyTo, range ->
                                    gateway.queryOrderHistory(c, record.getSymbol(), range, 1000L));
                            }
                            List<ExchangeGateway.OrderSnapshot> matches = history.stream().filter(order ->
                                record.getSymbol().equalsIgnoreCase(order.symbol())
                                    && (record.getClientOrderId() == null || record.getClientOrderId().equals(order.clientOrderId()))
                                    && (record.getExchangeOrderId() == null || record.getExchangeOrderId().equals(order.orderId()))
                            ).toList();
                            if (matches.size() > 1) {
                                throw new IllegalStateException("Binance 历史订单恢复返回多个匹配订单，保持执行恢复阻断");
                            }
                            if (matches.size() == 1) {
                                exact = matches.getFirst();
                                log.info("已从 Binance 历史订单找到待恢复执行事实 executionId={} credentialId={} symbol={} orderId={} status={}",
                                    record.getId(), record.getCredentialId(), record.getSymbol(), exact.orderId(), exact.status());
                            } else if (verifyOpenAbsence) {
                                historyAbsenceVerified = true;
                            } else if (verifyCloseOrderHistory) {
                                closeHistoryAbsenceVerified = true;
                            }
                        } catch (RuntimeException historyFailure) {
                            log.warn("Binance 历史订单恢复查询未能证明完整，继续保持未确认状态 executionId={} credentialId={} symbol={} errorType={}",
                                record.getId(), record.getCredentialId(), record.getSymbol(), historyFailure.getClass().getSimpleName());
                        }
                    }
                }
                if (exact != null) {
                    if (exact.symbol() == null || !record.getSymbol().equalsIgnoreCase(exact.symbol()) || record.getExchangeOrderId() != null && !record.getExchangeOrderId().equals(exact.orderId()) || record.getClientOrderId() != null && !record.getClientOrderId().equals(exact.clientOrderId())) {
                        // Query by orderId or clientOrderId must not accept the other
                        // identity changing unexpectedly. Keep UNKNOWN, block dispatch.
                        throw new IllegalStateException("Binance 恢复结果中的订单标识存在冲突");
                    }
                    if ("CANCEL".equalsIgnoreCase(record.getOperationType()) && ("CANCELED".equalsIgnoreCase(exact.status()) || "EXPIRED".equalsIgnoreCase(exact.status()) ||
                        "FILLED".equalsIgnoreCase(exact.status()) || "REJECTED".equalsIgnoreCase(exact.status())) && (exact.executedQuantity() == null || exact.executedQuantity().signum() < 0 || exact.originalQuantity() == null || exact.originalQuantity().signum() <= 0 || exact.executedQuantity().compareTo(exact.originalQuantity()) > 0)) {
                        throw new IllegalStateException("取消恢复缺少可信的累计成交数量，不得解除调度占用");
                    }
                    syncExchangeWithProvenance(credential, record, exact);
                    if ("CANCEL".equalsIgnoreCase(record.getOperationType())) {
                        String status = exact.status();
                        if ("CANCELED".equalsIgnoreCase(status) || "EXPIRED".equalsIgnoreCase(status) || "REJECTED".equalsIgnoreCase(status)) {
                            recordService.markRecovered(record, exact.orderId(), exact.status());
                        } else if ("FILLED".equalsIgnoreCase(status)) {
                            recordService.markRecovered(record, exact.orderId(), exact.status());
                            // The annotation must be guarded by the exact recovered order and status.
                            // A stale recovery worker must never overwrite a newer execution fact.
                            if (record.getId() != null && exact.orderId() != null) {
                                recordMapper.annotateRecoveredCancelFill(record.getId(), exact.orderId(), status, "取消请求到达时订单已经成交: " + status, LocalDateTime.now());
                            }
                        } else if ("PARTIALLY_FILLED".equalsIgnoreCase(status)) {
                            // PARTIALLY_FILLED can still have live remaining quantity.
                            // Keep CANCEL unresolved and its dispatch guard occupied;
                            // a later exact terminal exchange fact may resolve it.
                            recordService.markUnknown(record, "撤单时订单部分成交，剩余量状态未终结，必须继续对账");
                        }
                    } else {
                        recordService.markRecovered(record, exact.orderId(), exact.status());
                    }
                    releaseRecoveredTicket(credential, record, exact);
                    continue;
                }
                List<ExchangeGateway.OrderSnapshot> activeOrders = gateway.queryOrders(c, record.getSymbol());
                if (activeOrders == null || activeOrders.stream().anyMatch(order -> order == null
                    || order.orderId() == null || order.orderId() <= 0
                    || order.symbol() == null || order.symbol().isBlank()
                    || order.clientOrderId() == null || order.clientOrderId().isBlank())) {
                    throw new IllegalStateException("Binance 活动订单结果缺少身份字段，不能证明目标订单不存在");
                }
                List<ExchangeGateway.OrderSnapshot> activeMatches = record.getClientOrderId() == null ? List.of() :
                    activeOrders.stream().filter(order -> record.getClientOrderId().equals(order.clientOrderId())
                        && record.getSymbol().equalsIgnoreCase(order.symbol())
                        && (record.getExchangeOrderId() == null || record.getExchangeOrderId().equals(order.orderId()))).toList();
                if (activeMatches.size() > 1) {
                    throw new IllegalStateException("Binance 活动订单返回多个匹配订单，保持执行恢复阻断");
                }
                ExchangeGateway.OrderSnapshot matched = activeMatches.isEmpty() ? null : activeMatches.getFirst();
                if (matched != null && !"CANCEL".equalsIgnoreCase(record.getOperationType())) {
                    if ("LIVE".equalsIgnoreCase(credential.getRunMode()) && record.getStrategyInstanceId() != null) {
                        throw new IllegalStateException("LIVE 策略所有权恢复必须执行精确的 Binance 查询");
                    }
                    // A fallback match must use actual exchange facts, not possibly stale local status.
                    orderLedgerService.syncSnapshot(record.getCredentialId(), matched);
                    recordService.markRecovered(record, matched.orderId(), matched.status());
                    releaseRecoveredTicket(credential, record, matched);
                } else if (record.getCreatedAt() != null
                    && Duration.between(record.getCreatedAt(), LocalDateTime.now(ZoneOffset.UTC)).getSeconds() >= 90) {
                    if (closeHistoryAbsenceVerified && "CLOSE".equalsIgnoreCase(record.getOperationType())
                        && record.getStrategyId() != null && record.getStrategyInstanceId() != null
                        && record.getPositionId() != null && record.getPositionCycleKey() != null
                        && record.getExchangeOrderId() == null && record.getClientOrderId() != null
                        && verifyCloseAbsenceFacts(record, c, exchangeNowFor(record, credential))) {
                        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
                        String absenceReason = "交易所精确订单、活动订单、完整历史、成交历史及原持仓腿数量均确认 CLOSE 未执行";
                        boolean finalized;
                        if (recordService.hasVerifiedAbsenceMatured(record, now) && "LIVE".equalsIgnoreCase(credential.getRunMode())) {
                            MapCloseIdentity identity = closeIdentity(record);
                            finalized = identity != null && liveOrderDispatcher != null && liveOrderDispatcher.verifiedCloseNotExecuted(
                                record.getCredentialId(), record.getSymbol(), record.getIdempotencyKey(),
                                record.getClientOrderId(), record.getStrategyInstanceId(), record.getPositionId(),
                                identity.legKey(), record.getPositionCycleKey(),
                                () -> recordService.recordVerifiedCloseAbsence(record, absenceReason, now));
                            if (!finalized) {
                                throw new IllegalStateException("已核实 CLOSE 未执行，但 LIVE 派发票据、持仓腿或执行状态无法原子终结");
                            }
                        } else {
                            finalized = recordService.recordVerifiedCloseAbsence(record, absenceReason, now);
                        }
                        if (finalized) {
                            log.info("CLOSE 执行已通过两次完整交易所核验确认未执行 executionId={} credentialId={} symbol={} positionId={}",
                                record.getId(), record.getCredentialId(), record.getSymbol(), record.getPositionId());
                        }
                    } else if (historyAbsenceVerified && "OPEN".equalsIgnoreCase(record.getOperationType())
                        && record.getStrategyId() != null && record.getStrategyInstanceId() != null
                        && record.getExchangeOrderId() == null && record.getClientOrderId() != null) {
                        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
                        String absenceReason = ExecutionRecordService.VERIFIED_OPEN_ABSENCE_REASON;
                        boolean finalized;
                        if (recordService.hasVerifiedAbsenceMatured(record, now)
                            && ("LIVE".equalsIgnoreCase(credential.getRunMode()) || "TESTNET".equalsIgnoreCase(credential.getRunMode()))) {
                            finalized = liveOrderDispatcher != null && liveOrderDispatcher.verifiedNotExecuted(
                                record.getCredentialId(), record.getSymbol(), record.getIdempotencyKey(),
                                record.getClientOrderId(), record.getStrategyInstanceId(),
                                () -> recordService.recordVerifiedAbsence(record, absenceReason, now));
                            if (!finalized && liveOrderDispatcher != null && "TESTNET".equalsIgnoreCase(credential.getRunMode())) {
                                finalized = liveOrderDispatcher.verifiedOrphanTestnetOpenNotExecuted(
                                    record.getCredentialId(), record.getSymbol(), record.getIdempotencyKey(),
                                    record.getClientOrderId(), record.getStrategyInstanceId(),
                                    () -> recordService.recordVerifiedAbsence(record, absenceReason, now)
                                        && absenceReason.equals(record.getErrorMessage()));
                            }
                            if (!finalized) {
                                throw new IllegalStateException("已核实 OPEN 订单不存在，但交易所派发票据、账户交易对锁或执行状态无法原子终结");
                            }
                        } else {
                            finalized = recordService.recordVerifiedAbsence(record, absenceReason, now);
                        }
                        if (finalized) {
                            notifyVerifiedOpenNotExecuted(record);
                            log.info("OPEN 执行已通过两次完整交易所核验确认未执行 executionId={} credentialId={} symbol={} clientOrderId={}",
                                record.getId(), record.getCredentialId(), record.getSymbol(), record.getClientOrderId());
                        }
                    } else if (!recordService.hasVerifiedAbsencePending(record)) {
                        recordService.markUnknown(record, "超过 90 秒仍无法确认交易所订单状态，保持 UNKNOWN 并等待后续对账");
                    }
                }
            } catch (RuntimeException ex) {
                // 网络/交易所异常不能改写交易事实；记录继续保留在当前状态，下一轮继续查询。
                // markRecoveryAttempt throttles repeated attempts, so this warning is bounded per record.
                log.warn("执行记录恢复失败，保留当前状态并等待后续对账 executionId={} credentialId={} symbol={} operation={} status={}",
                    record.getId(), record.getCredentialId(), record.getSymbol(), record.getOperationType(), record.getExecutionStatus(), ex);
            }
        }
        recoverStrandedFinalizedDispatches();
        recoverStrandedVerifiedOpenAbsences();
    }

    /**
     * The placement result is only a wake-up hint. Confirm the exact exchange order
     * against the durable OPEN command before exposing it to position recovery.
     */
    public ExchangeGateway.OrderSnapshot recheckFilledHedgeOpen(Long credentialId, Long instanceId, String symbol, String leg,
                                      String idempotencyKey, Long exchangeOrderId) {
        if (!properties.getReconcile().isEnabled() || credentialId == null || instanceId == null
            || symbol == null || idempotencyKey == null || exchangeOrderId == null || exchangeOrderId <= 0
            || !("LONG".equals(leg) || "SHORT".equals(leg))) {
            return null;
        }
        var record = recordService.find(credentialId, idempotencyKey);
        if (!filledHedgeOpen(record, credentialId, instanceId, symbol, idempotencyKey, exchangeOrderId, false)) return null;
        var credential = credentialMapper.selectById(credentialId);
        if (credential == null || !("LIVE".equalsIgnoreCase(credential.getRunMode())
            || "TESTNET".equalsIgnoreCase(credential.getRunMode()))) {
            return null;
        }
        var exchange = new ExchangeGateway.Credential(credential.getApiKey(), credential.getSecretKey(),
            credential.getSignatureType(), credential.getRunMode());
        var now = java.time.LocalDateTime.now(java.time.ZoneOffset.UTC);
        boolean recentEntry = record.getCreatedAt() != null && !record.getCreatedAt().isBefore(now.minusMinutes(1))
            && !record.getCreatedAt().isAfter(now.plusSeconds(5));
        var exact = recentEntry
            ? gateway.queryOrderForProtection(exchange, symbol, exchangeOrderId, record.getClientOrderId())
            : gateway.queryOrder(exchange, symbol, exchangeOrderId, record.getClientOrderId());
        if (!matchesFilledHedgeOpen(OpeningExecutionIdentity.of(record), leg, exact)) return null;
        syncExchangeWithProvenance(credential, record, exact);
        recordService.markRecovered(record, exact.orderId(), exact.status());
        releaseRecoveredTicket(credential, record, exact);
        return exact;
    }

    private record OpeningExecutionIdentity(Long id, Long credentialId, Long strategyId, Long instanceId,
                                            String symbol, String key, String clientOrderId, Long exchangeOrderId,
                                            String cycle, java.math.BigDecimal quantity) {
        static OpeningExecutionIdentity of(QuantExecutionRecord record) {
            return new OpeningExecutionIdentity(record.getId(), record.getCredentialId(), record.getStrategyId(),
                record.getStrategyInstanceId(), record.getSymbol(), record.getIdempotencyKey(), record.getClientOrderId(),
                record.getExchangeOrderId(), record.getPositionCycleKey(), record.getTargetQuantity());
        }
    }

    /** Exact terminal exchange fact, with no ledger mutation or dispatch release on the read worker. */
    public static final class PreparedHedgeOpenOrder {
        private final OpeningExecutionIdentity identity;
        private final Long credentialVersion;
        private final ExchangeGateway.Credential exchangeCredential;
        private final ExchangeGateway.OrderSnapshot order;

        private PreparedHedgeOpenOrder(OpeningExecutionIdentity identity, Long credentialVersion,
                                       ExchangeGateway.Credential exchangeCredential, ExchangeGateway.OrderSnapshot order) {
            this.identity = identity;
            this.credentialVersion = credentialVersion;
            this.exchangeCredential = exchangeCredential;
            this.order = order;
        }

        public ExchangeGateway.OrderSnapshot order() { return order; }
    }

    public PreparedHedgeOpenOrder prepareFilledHedgeOpen(Long credentialId, Long instanceId, String symbol, String leg,
                                                        String key, Long orderId) {
        if (!properties.getReconcile().isEnabled() || credentialId == null || instanceId == null || symbol == null
            || key == null || orderId == null || orderId <= 0 || !("LONG".equals(leg) || "SHORT".equals(leg))) return null;
        var record = recordService.find(credentialId, key);
        if (!filledHedgeOpen(record, credentialId, instanceId, symbol, key, orderId, true)
            || record.getId() == null || record.getStrategyId() == null) return null;
        var credential = credentialMapper.selectById(credentialId);
        if (credential == null || credential.getCredentialRuntimeVersion() == null
            || !("LIVE".equalsIgnoreCase(credential.getRunMode()) || "TESTNET".equalsIgnoreCase(credential.getRunMode()))) return null;
        var identity = OpeningExecutionIdentity.of(record);
        var version = credential.getCredentialRuntimeVersion();
        var exchange = new ExchangeGateway.Credential(credential.getApiKey(), credential.getSecretKey(),
            credential.getSignatureType(), credential.getRunMode());
        var now = LocalDateTime.now(ZoneOffset.UTC);
        if (record.getCreatedAt() == null || record.getCreatedAt().isBefore(now.minusMinutes(1))
            || record.getCreatedAt().isAfter(now.plusSeconds(5))) return null;
        var exact = gateway.queryOrderForProtection(exchange, symbol, orderId, identity.clientOrderId());
        if (!matchesFilledHedgeOpen(identity, leg, exact)) return null;
        return new PreparedHedgeOpenOrder(identity, version, exchange, exact);
    }

    private static boolean filledHedgeOpen(QuantExecutionRecord record, Long credentialId, Long instanceId,
                                               String symbol, String key, Long orderId, boolean allowRecovered) {
        return record != null && java.util.Objects.equals(credentialId, record.getCredentialId())
            && java.util.Objects.equals(instanceId, record.getStrategyInstanceId())
            && symbol.equals(record.getSymbol()) && key.equals(record.getIdempotencyKey())
            && "OPEN".equals(record.getOperationType()) && ("CONFIRMED".equals(record.getExecutionStatus())
                || allowRecovered && "RECOVERED".equals(record.getExecutionStatus()))
            && "FILLED".equals(record.getExchangeOrderStatus()) && orderId.equals(record.getExchangeOrderId())
            && record.getClientOrderId() != null && record.getTargetQuantity() != null && record.getTargetQuantity().signum() > 0;
    }

    private static boolean matchesFilledHedgeOpen(OpeningExecutionIdentity identity, String leg, ExchangeGateway.OrderSnapshot exact) {
        return exact != null && identity.exchangeOrderId().equals(exact.orderId()) && identity.symbol().equalsIgnoreCase(exact.symbol())
            && identity.clientOrderId().equals(exact.clientOrderId()) && "FILLED".equalsIgnoreCase(exact.status())
            && leg.equalsIgnoreCase(exact.positionSide()) && ("LONG".equals(leg) ? "BUY" : "SELL").equalsIgnoreCase(exact.side())
            && exact.executedQuantity() != null && exact.executedQuantity().compareTo(identity.quantity()) == 0
            && !Boolean.TRUE.equals(exact.reduceOnly()) && !Boolean.TRUE.equals(exact.closePosition());
    }

    boolean matchesCredential(PreparedHedgeOpenOrder proof, QuantCredential credential) {
        return credential != null && proof.identity.credentialId().equals(credential.getId())
            && proof.credentialVersion.equals(credential.getCredentialRuntimeVersion())
            && proof.exchangeCredential.equals(new ExchangeGateway.Credential(credential.getApiKey(), credential.getSecretKey(),
                credential.getSignatureType(), credential.getRunMode()));
    }

    /** Caller holds the credential version row lock inside the same transaction as exact trade facts. */
    public QuantExecutionRecord applyPreparedHedgeOpen(PreparedHedgeOpenOrder proof, QuantCredential credential) {
        if (proof == null || !matchesCredential(proof, credential)) throw new IllegalStateException("Prepared OPEN credential changed");
        var record = recordService.find(proof.identity.credentialId(), proof.identity.key());
        if (record == null || !proof.identity.equals(OpeningExecutionIdentity.of(record))
            || !"OPEN".equals(record.getOperationType())
            || !("CONFIRMED".equals(record.getExecutionStatus()) || "RECOVERED".equals(record.getExecutionStatus()))
            || !"FILLED".equals(record.getExchangeOrderStatus())) throw new IllegalStateException("Prepared OPEN identity changed");
        if ("CONFIRMED".equals(record.getExecutionStatus())) {
            syncExchangeWithProvenance(credential, record, proof.order);
            recordService.markRecovered(record, proof.order.orderId(), proof.order.status());
        }
        // A same-identity RECOVERED fact has already persisted its exact order; the trade commit
        // will still check the current order, immutable intent and complete fills.
        return record;
    }

    /** Called after the exact opening order and all trade facts have committed, never by a read worker. */
    public void releasePreparedHedgeOpen(PreparedHedgeOpenOrder proof, QuantCredential credential, QuantExecutionRecord record) {
        if (proof != null && matchesCredential(proof, credential) && record != null
            && proof.identity.equals(OpeningExecutionIdentity.of(record))) releaseRecoveredTicket(credential, record, proof.order);
    }

    private Instant exchangeNowFor(QuantExecutionRecord record, QuantCredential credential) {
        return Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(credential.getRunMode()));
    }

    private MapCloseIdentity closeIdentity(QuantExecutionRecord record) {
        if (strategyOrderIntentMapper == null || positionStateMapper == null) {
            return null;
        }
        java.util.Map<String, Object> intent = strategyOrderIntentMapper.pending(record.getCredentialId(), record.getIdempotencyKey());
        if (intent == null
            || !record.getSymbol().equalsIgnoreCase(String.valueOf(intentValue(intent, "symbol")))
            || !"CLOSE".equalsIgnoreCase(String.valueOf(intentValue(intent, "operation_type")))
            || !record.getStrategyId().equals(longValue(intentValue(intent, "strategy_id")))
            || !record.getStrategyInstanceId().equals(longValue(intentValue(intent, "strategy_instance_id")))
            || !record.getClientOrderId().equals(String.valueOf(intentValue(intent, "client_order_id")))
            || !record.getPositionCycleKey().equals(String.valueOf(intentValue(intent, "position_cycle_key")))) {
            return null;
        }
        Object sideValue = intentValue(intent, "position_side");
        String legKey = sideValue == null ? null : sideValue.toString().toUpperCase(java.util.Locale.ROOT);
        if (!java.util.Set.of("LONG", "SHORT").contains(legKey)) {
            return null;
        }
        List<QuantStrategyPositionState> states = positionStateMapper.selectList(
            new LambdaQueryWrapper<QuantStrategyPositionState>()
                .eq(QuantStrategyPositionState::getInstanceId, record.getStrategyInstanceId())
                .eq(QuantStrategyPositionState::getLegKey, legKey)
                .eq(QuantStrategyPositionState::getPositionId, record.getPositionId())
                .eq(QuantStrategyPositionState::getPositionCycleKey, record.getPositionCycleKey())
                .eq(QuantStrategyPositionState::getStatus, "EXIT_PENDING")
                .eq(QuantStrategyPositionState::getPendingAction, "CLOSE")
                .eq(QuantStrategyPositionState::getPendingIdempotencyKey, record.getIdempotencyKey())
                .eq(QuantStrategyPositionState::getPendingClientOrderId, record.getClientOrderId()));
        if (states == null || states.size() != 1) {
            return null;
        }
        QuantStrategyPositionState state = states.getFirst();
        if (state.getPositionQty() == null || state.getPositionQty().signum() <= 0
            || record.getTargetQuantity() == null || record.getTargetQuantity().signum() <= 0
            || record.getTargetQuantity().compareTo(state.getPositionQty()) > 0) {
            return null;
        }
        return new MapCloseIdentity(legKey, state.getPositionQty());
    }

    private boolean verifyCloseAbsenceFacts(QuantExecutionRecord record, ExchangeGateway.Credential credential, Instant exchangeNow) {
        MapCloseIdentity identity = closeIdentity(record);
        if (identity == null) {
            return false;
        }
        Instant from = record.getCreatedAt().toInstant(ZoneOffset.UTC)
            .plusMillis(gateway.exchangeTimeOffsetMillis(credential.runMode())).minus(Duration.ofMinutes(1));
        if (from.isAfter(exchangeNow)) {
            return false;
        }
        List<ExchangeGateway.TradeSnapshot> trades = gateway.queryTrades(credential, record.getSymbol(),
            new ExchangeGateway.TimeRange(from, exchangeNow));
        if (trades == null || trades.stream().anyMatch(trade -> trade == null
            || trade.tradeId() == null || trade.tradeId() <= 0
            || trade.orderId() == null || trade.orderId() <= 0
            || trade.symbol() == null || !record.getSymbol().equalsIgnoreCase(trade.symbol())
            || trade.quantity() == null || trade.quantity().signum() <= 0
            || trade.time() == null || trade.time().isBefore(from) || trade.time().isAfter(exchangeNow)
            || trade.positionSide() == null
            || !java.util.Set.of("LONG", "SHORT").contains(trade.positionSide().toUpperCase(java.util.Locale.ROOT)))) {
            return false;
        }
        if (trades.stream().anyMatch(trade -> identity.legKey().equalsIgnoreCase(trade.positionSide()))) {
            return false;
        }
        List<ExchangeGateway.PositionSnapshot> positions = gateway.queryPositions(credential, record.getSymbol());
        if (positions == null || positions.stream().anyMatch(position -> position == null
            || position.symbol() == null || !record.getSymbol().equalsIgnoreCase(position.symbol())
            || position.side() == null || position.quantity() == null)) {
            return false;
        }
        List<ExchangeGateway.PositionSnapshot> legPositions = positions.stream()
            .filter(position -> identity.legKey().equalsIgnoreCase(position.side())).toList();
        return legPositions.size() == 1
            && legPositions.getFirst().quantity().abs().compareTo(identity.originalQuantity()) == 0;
    }

    private static Object intentValue(java.util.Map<String, Object> values, String name) {
        String normalized = name.replace("_", "");
        return values.entrySet().stream()
            .filter(entry -> entry.getKey().replace("_", "").equalsIgnoreCase(normalized))
            .map(java.util.Map.Entry::getValue).findFirst().orElse(null);
    }

    private static Long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return null;
        }
        try {
            return Long.valueOf(value.toString());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private record MapCloseIdentity(String legKey, java.math.BigDecimal originalQuantity) {
    }

    /**
     * Process death can occur after the execution record becomes RECOVERED but
     * before its dispatch ticket is released. That RECOVERED execution is no
     * longer selected by the ordinary unresolved scan. Recheck Binance's exact
     * identity and persist the fact again before lifting the stranded guard.
     * <p>
     * Never release a CANCEL on NEW/PARTIALLY_FILLED or missing fill totals.
     */
    private void recoverStrandedFinalizedDispatches() {
        if (liveOrderDispatcher == null) {
            return;
        }
        final List<QuantExecutionRecord> stranded;
        try {
            stranded = recordMapper.strandedRecoveredDispatches();
        } catch (RuntimeException ex) {
            // If discovery fails, do not release any possibly stranded dispatch guard.
            log.error("查询已恢复但调度票据未释放的 LIVE 执行记录失败，本轮保持所有保护锁", ex);
            return;
        }
        if (stranded == null || stranded.isEmpty()) {
            return;
        }
        for (QuantExecutionRecord record : stranded) {
            if (record.getCredentialId() == null || record.getSymbol() == null || record.getIdempotencyKey() == null || record.getClientOrderId() == null || record.getExchangeOrderId() == null) {
                continue;
            }
            try {
                QuantCredential credential = credentialMapper.selectById(record.getCredentialId());
                if (credential == null || !"LIVE".equalsIgnoreCase(credential.getRunMode())) {
                    continue;
                }
                var c = new ExchangeGateway.Credential(credential.getApiKey(), credential.getSecretKey(), credential.getSignatureType(), credential.getRunMode());
                var exact = gateway.queryOrder(c, record.getSymbol(), record.getExchangeOrderId(), record.getClientOrderId());
                if (exact == null || exact.orderId() == null || !record.getExchangeOrderId().equals(exact.orderId()) || !record.getClientOrderId().equals(exact.clientOrderId()) || exact.symbol() == null || !record.getSymbol().equalsIgnoreCase(exact.symbol())) {
                    continue;
                }
                if ("CANCEL".equalsIgnoreCase(record.getOperationType()) && !UnifiedTradeExecutionService.verifiedTerminalCancel(exact, record.getSymbol(),
                    record.getExchangeOrderId(), record.getClientOrderId())) {
                    continue;
                }
                var persisted = syncExchangeWithProvenance(credential, record, exact);
                if (persisted == null || persisted.getId() == null) {
                    continue;
                }
                releaseRecoveredTicket(credential, record, exact);
            } catch (RuntimeException ex) {
                // Keep the guard held on any uncertain DB/network result. Other
                // records may still be independently recoverable on this tick.
                log.warn("滞留 LIVE 调度票据恢复失败，继续阻断该账户交易对 credentialId={} executionId={} symbol={} clientOrderId={}",
                    record.getCredentialId(), record.getId(), record.getSymbol(), record.getClientOrderId(), ex);
            }
        }
    }

    /**
     * TESTNET ordinary strategy orders persist provenance without the LIVE symbol guard.
     * A terminal execution may already be recovered while its original UNKNOWN ticket remains.
     * Do not touch DISPATCHING (a sender may still own it); only recheck strictly complete UNKNOWN OPEN/CLOSE facts.
     */
    @Scheduled(fixedDelay=60000, initialDelay=20000)
    void recoverStrandedUnknownTestnetTickets() {
        if (!properties.getReconcile().isEnabled()) return;
        recoverStrandedUnknownTestnetTickets(false);
        recoverStrandedUnknownTestnetTickets(true);
    }

    private void recoverStrandedUnknownTestnetTickets(boolean close) {
        final List<QuantExecutionRecord> candidates;
        try {
            candidates = close ? recordMapper.strandedRecoveredTestnetCloseTickets() : recordMapper.strandedRecoveredTestnetOpenTickets();
        } catch (RuntimeException unavailable) {
            log.warn("TESTNET 已成交{}票据核查不可用，保留原 UNKNOWN 状态", close ? "平仓" : "开仓", unavailable);
            return;
        }
        if (candidates == null) return;
        for (QuantExecutionRecord record : candidates) {
            try {
                if (record == null || record.getId() == null || record.getCredentialId() == null
                    || record.getStrategyId() == null || record.getStrategyInstanceId() == null
                    || !"RECOVERED".equals(record.getExecutionStatus()) || !"FILLED".equals(record.getExchangeOrderStatus())
                    || !(close ? "CLOSE" : "OPEN").equals(record.getOperationType()) || record.getSymbol() == null
                    || close && (record.getPositionId() == null || record.getPositionId() <= 0)
                    || record.getClientOrderId() == null || record.getIdempotencyKey() == null
                    || record.getPositionCycleKey() == null || record.getPositionCycleKey().isBlank()
                    || record.getExchangeOrderId() == null || record.getExchangeOrderId() <= 0
                    || record.getTargetQuantity() == null || record.getTargetQuantity().signum() <= 0) continue;
                var credential = credentialMapper.selectById(record.getCredentialId());
                if (credential == null || !"TESTNET".equals(credential.getRunMode())
                    || !Integer.valueOf(0).equals(credential.getDelFlag()) || credential.getCredentialRuntimeVersion() == null
                    || credential.getCredentialRuntimeVersion() <= 0) continue;
                var exchange = new ExchangeGateway.Credential(credential.getApiKey(), credential.getSecretKey(),
                    credential.getSignatureType(), credential.getRunMode());
                var exact = gateway.queryOrder(exchange, record.getSymbol(), record.getExchangeOrderId(), record.getClientOrderId());
                int recovered;
                if (close) {
                    if (!verifiedFilledTestnetClose(record, exact)) continue;
                    recovered = recordMapper.recoverUnknownTestnetCloseTicket(record, credential.getCredentialRuntimeVersion(),
                        exact.side(), exact.positionSide(), exact.originalQuantity(), exact.averagePrice().setScale(16, java.math.RoundingMode.HALF_UP),
                        LocalDateTime.ofInstant(exact.createTime(), ZoneOffset.UTC), LocalDateTime.ofInstant(exact.updateTime(), ZoneOffset.UTC));
                } else {
                    if (!verifiedFilledTestnetOpen(record, exact)) continue;
                    recovered = recordMapper.recoverUnknownTestnetOpenTicket(record, credential.getCredentialRuntimeVersion(),
                        exact.side(), exact.positionSide(), exact.type(), exact.originalQuantity(),
                        exact.averagePrice().setScale(16, java.math.RoundingMode.HALF_UP));
                }
                if (recovered == 1) {
                    log.info("TESTNET 已精确核实{}成交并补齐原 UNKNOWN 票据 credentialId={} executionId={} symbol={} orderId={}",
                        close ? "平仓" : "开仓", record.getCredentialId(), record.getId(), record.getSymbol(), record.getExchangeOrderId());
                }
            } catch (RuntimeException unavailable) {
                log.warn("TESTNET 已成交{}票据核验未完成，保留原 UNKNOWN 状态", close ? "平仓" : "开仓", unavailable);
            }
        }
    }

    private static boolean verifiedFilledTestnetClose(QuantExecutionRecord record, ExchangeGateway.OrderSnapshot exact) {
        return exact != null && "FILLED".equals(exact.status()) && "MARKET".equals(exact.type())
            && record.getExchangeOrderId().equals(exact.orderId()) && record.getClientOrderId().equals(exact.clientOrderId())
            && record.getSymbol().equals(exact.symbol())
            && (("LONG".equals(exact.positionSide()) && "SELL".equals(exact.side()))
                || ("SHORT".equals(exact.positionSide()) && "BUY".equals(exact.side())))
            // Binance hedge-mode market closes do not always return reduceOnly=true; durable CLOSE intent and ledger establish ownership.
            && !Boolean.TRUE.equals(exact.closePosition()) && exact.createTime() != null && exact.updateTime() != null
            && !exact.updateTime().isBefore(exact.createTime())
            && Duration.between(exact.createTime(), exact.updateTime()).compareTo(Duration.ofSeconds(60)) <= 0
            && exact.originalQuantity() != null && exact.executedQuantity() != null
            && record.getTargetQuantity().compareTo(exact.originalQuantity()) == 0
            && record.getTargetQuantity().compareTo(exact.executedQuantity()) == 0
            && exact.averagePrice() != null && exact.averagePrice().signum() > 0;
    }

    private static boolean verifiedFilledTestnetOpen(QuantExecutionRecord record, ExchangeGateway.OrderSnapshot exact) {
        return exact != null && "FILLED".equals(exact.status())
            && record.getExchangeOrderId().equals(exact.orderId()) && record.getClientOrderId().equals(exact.clientOrderId())
            && record.getSymbol().equals(exact.symbol()) && exact.type() != null
            && (("LONG".equals(exact.positionSide()) && "BUY".equals(exact.side()))
                || ("SHORT".equals(exact.positionSide()) && "SELL".equals(exact.side())))
            && !Boolean.TRUE.equals(exact.reduceOnly()) && !Boolean.TRUE.equals(exact.closePosition())
            && exact.originalQuantity() != null && exact.executedQuantity() != null
            && record.getTargetQuantity().compareTo(exact.originalQuantity()) == 0
            && record.getTargetQuantity().compareTo(exact.executedQuantity()) == 0
            && exact.averagePrice() != null && exact.averagePrice().signum() > 0;
    }

    /**
     * Old TESTNET executions could be finalized as FAILED after both complete absence
     * checks but leave an UNKNOWN OPEN ticket holding its account-symbol guard.
     * Only this exact persisted proof is eligible; independently repeat complete
     * exchange verification in a flat, idle symbol before retiring the old ticket.
     * Never re-send an order or reinterpret an ambiguous outcome.
     */
    private void recoverStrandedVerifiedOpenAbsences() {
        if (liveOrderDispatcher == null) return;
        final List<QuantExecutionRecord> candidates;
        try {
            candidates = recordMapper.strandedVerifiedOpenAbsences(ExecutionRecordService.VERIFIED_OPEN_ABSENCE_REASON);
        } catch (RuntimeException unavailable) {
            log.warn("历史已核实未开仓票据扫描失败，继续保持派发阻断", unavailable);
            return;
        }
        if (candidates == null) return;
        for (QuantExecutionRecord record : candidates) {
            if (!verifiedFailedOpen(record)) continue;
            try {
                QuantCredential credential = credentialMapper.selectById(record.getCredentialId());
                if (credential == null || !"TESTNET".equalsIgnoreCase(credential.getRunMode())) continue;
                var exchange = new ExchangeGateway.Credential(credential.getApiKey(), credential.getSecretKey(),
                    credential.getSignatureType(), credential.getRunMode());
                Instant exchangeNow = Instant.now().plusMillis(gateway.exchangeTimeOffsetMillis(credential.getRunMode()));
                Instant from = record.getCreatedAt().toInstant(ZoneOffset.UTC).minus(Duration.ofMinutes(1));
                if (from.isAfter(exchangeNow) || from.isBefore(exchangeNow.minus(Duration.ofDays(3)).plus(Duration.ofMinutes(1)))) continue;
                if (gateway.queryOrder(exchange, record.getSymbol(), null, record.getClientOrderId()) != null) continue;
                var history = gateway.queryOrderHistoryComplete(exchange, record.getSymbol(),
                    new ExchangeGateway.TimeRange(from, exchangeNow), 1000L);
                if (history == null || history.stream().anyMatch(order -> order == null
                    || order.orderId() == null || order.orderId() <= 0
                    || order.symbol() == null || !record.getSymbol().equalsIgnoreCase(order.symbol())
                    || order.clientOrderId() == null || order.clientOrderId().isBlank() || order.createTime() == null
                    || record.getClientOrderId().equals(order.clientOrderId()))) continue;
                var active = gateway.queryOrders(exchange, record.getSymbol());
                var positions = gateway.queryPositions(exchange, record.getSymbol());
                var protections = gateway.queryProtectionOrders(exchange, record.getSymbol());
                if (active == null || !active.isEmpty() || positions == null || !positions.isEmpty()
                    || protections == null || !protections.isEmpty()) continue;
                java.util.function.BooleanSupplier terminalRecordUnchanged = () -> {
                        // Dispatcher owns the ticket/guard transaction. Re-lock the exact existing terminal
                        // record as the final predicate; a changed row rolls back the ticket release.
                        var latest = recordMapper.findForUpdate(record.getCredentialId(), record.getIdempotencyKey());
                        return verifiedFailedOpen(latest) && java.util.Objects.equals(record.getId(), latest.getId())
                            && java.util.Objects.equals(record.getCredentialId(), latest.getCredentialId())
                            && java.util.Objects.equals(record.getSymbol(), latest.getSymbol())
                            && java.util.Objects.equals(record.getStrategyId(), latest.getStrategyId())
                            && java.util.Objects.equals(record.getStrategyInstanceId(), latest.getStrategyInstanceId())
                            && java.util.Objects.equals(record.getIdempotencyKey(), latest.getIdempotencyKey())
                            && java.util.Objects.equals(record.getClientOrderId(), latest.getClientOrderId())
                            && java.util.Objects.equals(record.getPositionCycleKey(), latest.getPositionCycleKey())
                            && java.util.Objects.equals(record.getTargetQuantity(), latest.getTargetQuantity())
                            && java.util.Objects.equals(record.getCreatedAt(), latest.getCreatedAt())
                            && java.util.Objects.equals(record.getUpdatedAt(), latest.getUpdatedAt());
                    };
                boolean released = liveOrderDispatcher.verifiedOrphanTestnetOpenNotExecuted(record.getCredentialId(), record.getSymbol(),
                    record.getIdempotencyKey(), record.getClientOrderId(), record.getStrategyInstanceId(), terminalRecordUnchanged);
                if (released) {
                    notifyVerifiedOpenNotExecuted(record);
                    log.info("TESTNET 历史已核实未开仓票据已重新核验并终结 executionId={} symbol={}",
                        record.getId(), record.getSymbol());
                }
            } catch (RuntimeException unresolved) {
                log.warn("TESTNET 历史已核实未开仓票据暂未恢复，保留派发阻断 executionId={} symbol={} errorType={}",
                    record.getId(), record.getSymbol(), unresolved.getClass().getSimpleName());
            }
        }
    }

    private static boolean verifiedFailedOpen(QuantExecutionRecord record) {
        return record != null && record.getId() != null && record.getCredentialId() != null
            && record.getStrategyId() != null && record.getStrategyInstanceId() != null
            && record.getSymbol() != null && !record.getSymbol().isBlank()
            && record.getIdempotencyKey() != null && !record.getIdempotencyKey().isBlank()
            && record.getClientOrderId() != null && !record.getClientOrderId().isBlank()
            && record.getCreatedAt() != null && record.getUpdatedAt() != null
            && record.getPositionId() == null && record.getExchangeOrderId() == null && record.getExchangeOrderStatus() == null
            && record.getTargetQuantity() != null && record.getTargetQuantity().signum() > 0
            && "OPEN".equalsIgnoreCase(record.getOperationType()) && "FAILED".equalsIgnoreCase(record.getExecutionStatus())
            && ExecutionRecordService.VERIFIED_OPEN_ABSENCE_REASON.equals(record.getErrorMessage());
    }

    /**
     * Exact order fact and immutable pre-send provenance must both commit
     * before an interrupted LIVE strategy ticket can be released.
     */
    private org.dromara.quant.order.domain.QuantOrder syncExchangeWithProvenance(QuantCredential credential, QuantExecutionRecord record, ExchangeGateway.OrderSnapshot snapshot) {
        if ("LIVE".equalsIgnoreCase(credential.getRunMode())
            && (record.getStrategyInstanceId() != null || record.getStrategyId() != null)) {
            if (record.getStrategyInstanceId() == null || record.getStrategyId() == null || crashRecovery == null) {
                throw new IllegalStateException("LIVE 策略执行记录缺少完整且不可变的策略归属");
            }
            return crashRecovery.restore(record, snapshot);
        }
        return orderLedgerService.syncSnapshot(record.getCredentialId(), snapshot);
    }

    /**
     * The exact Binance client order ID, recovered execution state and persisted
     * order ledger must all agree before releasing the durable LIVE dispatch slot.
     */
    private void releaseRecoveredTicket(QuantCredential credential, QuantExecutionRecord record, ExchangeGateway.OrderSnapshot snapshot) {
        if (!"LIVE".equalsIgnoreCase(credential.getRunMode()) || liveOrderDispatcher == null || !"RECOVERED".equals(record.getExecutionStatus()) || record.getClientOrderId() == null || !record.getClientOrderId().equals(snapshot.clientOrderId()) || snapshot.orderId() == null || snapshot.symbol() == null || !record.getSymbol().equalsIgnoreCase(snapshot.symbol()) || "CANCEL".equalsIgnoreCase(record.getOperationType()) && (snapshot.originalQuantity() == null || snapshot.originalQuantity().signum() <= 0 || snapshot.executedQuantity() == null || snapshot.executedQuantity().signum() < 0 || snapshot.executedQuantity().compareTo(snapshot.originalQuantity()) > 0) || "CANCEL".equalsIgnoreCase(record.getOperationType()) && !java.util.Set.of("CANCELED", "EXPIRED", "FILLED", "REJECTED").contains(snapshot.status() == null ? "" : snapshot.status().toUpperCase(java.util.Locale.ROOT))) {
            return;
        }
        liveOrderDispatcher.recoveredFromExchange(record.getCredentialId(), record.getSymbol(), record.getIdempotencyKey(), record.getClientOrderId(), snapshot.orderId());
    }

}
