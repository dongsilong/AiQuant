package org.dromara.quant.strategy.dualhedge.runtime.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.decision.TradeDecisionLogService;
import org.dromara.quant.execution.OrderLedgerService;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.account.domain.QuantTrade;
import org.dromara.quant.account.mapper.QuantTradeMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.dromara.quant.reconcile.TradingReconciliationService;
import org.dromara.quant.strategy.dualhedge.DualHedgePositionCycleKey;
import org.dromara.quant.strategy.dualhedge.runtime.domain.QuantStrategyHedgeRound;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 双开轮次订单事实恢复入口。
 *
 * <p>核对交易所订单、成交和持仓，并恢复双开腿策略状态；不发送订单、不撤单、不重试 UNKNOWN。</p>
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class DualHedgeOrderFactRecoveryService {
    private final StrategyHedgeRoundService roundService;
    private final ExecutionRecordService executionRecordService;
    private final TradeExecutionApplicationService tradeExecutionService;
    private final QuantOrderMapper orderMapper;
    private final QuantTradeMapper tradeMapper;
    private final OrderLedgerService orderLedgerService;
    private final ExchangeGateway gateway;
    private final QuantCredentialMapper credentialMapper;
    private final QuantPositionMapper positionMapper;
    private final QuantProtectionOrderMapper protectionOrderMapper;
    private final StrategyPositionStateService positionStateService;
    private final TradingReconciliationService tradingReconciliationService;
    private final TradeDecisionLogService decisionLogs;
    private final org.dromara.quant.runtime.service.StrategyCloseLifecycleService closeLifecycleService;
    private final DualHedgeLegClosePersistenceService closePersistenceService;
    private static final BigDecimal MAX_ENTRY_PRICE_GAP_PERCENT = new BigDecimal("0.10");
    private final Set<String> reportedEntryPriceGapRounds = ConcurrentHashMap.newKeySet();
    private static final long TRADE_FACT_RECOVERY_RETRY_NANOS = java.time.Duration.ofSeconds(15).toNanos();
    private final ConcurrentHashMap<String, Long> tradeFactRecoveryAttemptAt = new ConcurrentHashMap<>();

    /**
     * 对一轮 LONG/SHORT 做交易所事实核对，并按需补齐本地成交账本。调用方必须提供当前有效凭证；
     * 本方法不从旧 Runtime 或旧凭证版本恢复交易执行权。
     */
    public RecoveryResult inspect(QuantStrategyHedgeRound round, ExchangeGateway.Credential credential) {
        if (round == null || round.getId() == null || round.getCredentialId() == null
            || round.getStrategyId() == null || round.getInstanceId() == null
            || round.getHedgeRoundKey() == null || round.getSymbol() == null || round.getSymbol().isBlank()
            || credential == null) {
            throw new IllegalArgumentException("双开订单恢复缺少轮次或有效凭证");
        }

        if (StrategyHedgeRoundService.STATUS_SIGNAL_READY.equals(round.getStatus())
            || StrategyHedgeRoundService.STATUS_CLOSED.equals(round.getStatus())
            || StrategyHedgeRoundService.STATUS_ABORTED.equals(round.getStatus())) {
            throw new IllegalStateException("当前轮次状态不允许执行订单事实恢复: " + round.getStatus());
        }

        // 恢复流程必须先通过统一对账入口持久化交易所持仓，再读取同一份快照。
        // 直接调用 AccountPositionSnapshotQuery 只读取交易所事实，不会创建/更新 quant_position，
        // 因而后续 persistOpenLegState 会持续查不到本地持仓账本。
        QuantCredential ledgerCredential = credentialMapper.selectById(round.getCredentialId());
        if (ledgerCredential == null || !round.getCredentialId().equals(ledgerCredential.getId())) {
            throw new IllegalStateException("双开持仓恢复找不到对应的本地交易凭证");
        }
        List<ExchangeGateway.PositionSnapshot> positions =
            tradingReconciliationService.refreshSymbolPosition(ledgerCredential, round.getSymbol(), credential);
        if (positions == null) {
            throw new IllegalStateException("交易所未返回完整持仓快照，暂停双开订单恢复");
        }
        validatePositions(positions, round.getSymbol());
        recoverProtectionChildOwnership(round);

        LegResult longResult = inspectLeg(round, credential, ledgerCredential, "LONG", round.getLongIdempotencyKey(),
            round.getLongClientOrderId(), round.getLongOrderId(), round.getLongLegStatus(), positions);
        LegResult shortResult = inspectLeg(round, credential, ledgerCredential, "SHORT", round.getShortIdempotencyKey(),
            round.getShortClientOrderId(), round.getShortOrderId(), round.getShortLegStatus(), positions);
        releaseUnsubmittedCapacity(round, "LONG", longResult.status());
        releaseUnsubmittedCapacity(round, "SHORT", shortResult.status());

        applyLeg(round, "LONG", longResult);
        applyLeg(round, "SHORT", shortResult);
        updateRoundStatus(round, longResult.status(), shortResult.status());
        BigDecimal entryPriceGapPercent = entryPriceGapPercent(longResult.position(), shortResult.position());
        if (DualHedgeLegStateResolver.OPEN.equals(longResult.status())
            && DualHedgeLegStateResolver.OPEN.equals(shortResult.status())
            && entryPriceGapPercent != null
            && entryPriceGapPercent.compareTo(MAX_ENTRY_PRICE_GAP_PERCENT) > 0) {
            round.setStatus(StrategyHedgeRoundService.STATUS_DEGRADED);
            if (reportedEntryPriceGapRounds.add(round.getHedgeRoundKey())) {
                log.error("双开两腿实际成交均价差超过容忍阈值，阻止该交易对开启新轮次并保留现有持仓保护 hedgeRoundKey={} instanceId={} credentialId={} symbol={} longEntryPrice={} shortEntryPrice={} priceGapPercent={} maxAllowedPercent={} action=KEEP_POSITIONS_AND_PROTECTIONS",
                    round.getHedgeRoundKey(), round.getInstanceId(), round.getCredentialId(), round.getSymbol(),
                    longResult.position().entryPrice(), shortResult.position().entryPrice(),
                    entryPriceGapPercent, MAX_ENTRY_PRICE_GAP_PERCENT);
            }
        } else if (entryPriceGapPercent != null) {
            reportedEntryPriceGapRounds.remove(round.getHedgeRoundKey());
        }

        // 先持久化已核实的两腿事实。若某条腿的本地持仓投影失败，轮次保持 DEGRADED，
        // 下一轮恢复仍会重查并补齐；已成功的另一条腿可以独立进入保护安装。
        boolean bothLegsVerifiedOpen = StrategyHedgeRoundService.STATUS_OPEN.equals(round.getStatus());
        if (bothLegsVerifiedOpen) {
            round.setStatus(StrategyHedgeRoundService.STATUS_DEGRADED);
        }
        roundService.save(round);

        RuntimeException persistenceFailure = null;
        try {
            if ((DualHedgeLegStateResolver.OPEN.equals(longResult.status())
                || DualHedgeLegStateResolver.PARTIALLY_FILLED.equals(longResult.status()))
                && longResult.order() != null) {
                persistOpenLegState(round, credential, "LONG", longResult);
            }
        } catch (RuntimeException ex) {
            persistenceFailure = ex;
        }
        try {
            if ((DualHedgeLegStateResolver.OPEN.equals(shortResult.status())
                || DualHedgeLegStateResolver.PARTIALLY_FILLED.equals(shortResult.status()))
                && shortResult.order() != null) {
                persistOpenLegState(round, credential, "SHORT", shortResult);
            }
        } catch (RuntimeException ex) {
            if (persistenceFailure == null) {
                persistenceFailure = ex;
            } else {
                persistenceFailure.addSuppressed(ex);
            }
        }
        if (persistenceFailure != null) {
            throw persistenceFailure;
        }

        if (bothLegsVerifiedOpen) {
            round.setStatus(StrategyHedgeRoundService.STATUS_OPEN);
            roundService.save(round);
        }
        return new RecoveryResult(longResult.status(), shortResult.status(), round.getStatus(),
            longResult.exchangeOrderFound(), shortResult.exchangeOrderFound());
    }

    private void recordOrderFact(QuantStrategyHedgeRound round, String leg, ExchangeGateway.OrderSnapshot order) {
        if (order == null) {
            return;
        }
        Map<String, Object> strategyContext = new LinkedHashMap<>();
        strategyContext.put("hedgeRoundKey", round.getHedgeRoundKey());
        strategyContext.put("leg", leg);
        strategyContext.put("positionSide", leg);
        strategyContext.put("roundStatus", round.getStatus());
        strategyContext.put("longLegStatus", round.getLongLegStatus());
        strategyContext.put("shortLegStatus", round.getShortLegStatus());
        decisionLogs.order(round.getCredentialId(), order, strategyContext);
    }

    private void releaseUnsubmittedCapacity(QuantStrategyHedgeRound round, String leg, String resolvedStatus) {
        if (!DualHedgeLegStateResolver.NOT_DISPATCHED.equals(resolvedStatus)) {
            return;
        }
        try {
            tradeExecutionService.releaseUnsubmittedOpenReservation(round.getCredentialId(),
                idempotencyKeyFor(round, leg));
        } catch (RuntimeException ex) {
            log.error("双开恢复确认订单未派发，但容量预留释放失败 hedgeRoundKey={} credentialId={} symbol={} leg={}",
                round.getHedgeRoundKey(), round.getCredentialId(), round.getSymbol(), leg, ex);
        }
    }

    private boolean matchesProtectionPosition(QuantStrategyHedgeRound round, String leg,
                                               QuantProtectionOrder protection) {
        if (protection.getPositionId() == null) {
            return false;
        }
        QuantPosition position = positionMapper.selectById(protection.getPositionId());
        if (position == null || !round.getCredentialId().equals(position.getCredentialId())
            || !round.getSymbol().equalsIgnoreCase(position.getSymbol())
            || position.getPositionSide() == null || !leg.equalsIgnoreCase(position.getPositionSide())) {
            return false;
        }
        QuantStrategyPositionState state = positionStateService.findByInstanceAndLeg(round.getInstanceId(), leg);
        return state == null || state.getPositionId() != null
            && state.getPositionId().equals(protection.getPositionId());
    }

    /**
     * 将已有保护单的精确子订单补齐策略归属。仅使用保护意图冻结的实例/持仓周期、
     * 客户端订单号及完整成交明细；不按 symbol、方向或数量推断归属。
     */
    private void recoverProtectionChildOwnership(QuantStrategyHedgeRound round) {
        List<QuantProtectionOrder> protections = protectionOrderMapper.selectList(
            new LambdaQueryWrapper<QuantProtectionOrder>()
                .eq(QuantProtectionOrder::getCredentialId, round.getCredentialId())
                .eq(QuantProtectionOrder::getStrategyId, round.getStrategyId())
                .eq(QuantProtectionOrder::getStrategyInstanceId, round.getInstanceId())
                .eq(QuantProtectionOrder::getSymbol, round.getSymbol()));
        if (protections == null || protections.isEmpty()) {
            return;
        }
        for (QuantProtectionOrder protection : protections) {
            String leg = protection.getPositionSide();
            String protectionType = java.util.Objects.toString(protection.getProtectionType(), "")
                .toUpperCase(java.util.Locale.ROOT);
            String expectedAlgoType = "FIRST_TP".equals(protectionType) ? "TAKE_PROFIT_MARKET" : "STOP_MARKET";
            if (protection.getId() == null || protection.getExchangeOrderId() == null
                || protection.getExchangeOrderId() <= 0 || protection.getQuantity() == null
                || protection.getClientOrderId() == null || protection.getClientOrderId().isBlank()
                || !("LONG".equalsIgnoreCase(leg) || "SHORT".equalsIgnoreCase(leg))
                || !DualHedgePositionCycleKey.of(round.getHedgeRoundKey(), leg)
                    .equals(protection.getPositionCycleKey())
                || !matchesProtectionPosition(round, leg, protection)
                || !Set.of("HARD_STOP", "FIRST_TP", "STEP_TP").contains(protectionType)
                || protection.getOrderType() == null || !expectedAlgoType.equalsIgnoreCase(protection.getOrderType())) {
                continue;
            }
            List<QuantOrder> matches = orderMapper.selectList(new LambdaQueryWrapper<QuantOrder>()
                .eq(QuantOrder::getCredentialId, round.getCredentialId())
                .eq(QuantOrder::getSymbol, round.getSymbol())
                .eq(QuantOrder::getClientOrderId, protection.getClientOrderId()));
            if (matches == null || matches.size() != 1) {
                continue;
            }
            QuantOrder child = matches.getFirst();
            String expectedSide = "LONG".equalsIgnoreCase(leg) ? "SELL" : "BUY";
            if (child.getExchangeOrderId() == null || child.getExchangeOrderId() <= 0
                || child.getPositionSide() == null || !leg.equalsIgnoreCase(child.getPositionSide())
                || child.getSide() == null || !expectedSide.equalsIgnoreCase(child.getSide())
                || !Boolean.TRUE.equals(child.getReduceOnly())
                || Boolean.TRUE.equals(child.getClosePosition())
                || child.getOriginalQuantity() == null || child.getOriginalQuantity().signum() <= 0
                || protection.getQuantity() == null
                || protection.getQuantity().compareTo(child.getOriginalQuantity()) != 0
                || child.getExecutedQuantity() == null || child.getExecutedQuantity().signum() <= 0
                || child.getExecutedQuantity().compareTo(child.getOriginalQuantity()) > 0
                || !Set.of("FILLED", "PARTIALLY_FILLED", "CANCELED", "EXPIRED").contains(
                    java.util.Objects.toString(child.getStatus(), "").toUpperCase(java.util.Locale.ROOT))
                || child.getStrategyId() != null && !round.getStrategyId().equals(child.getStrategyId())
                || child.getStrategyInstanceId() != null && !round.getInstanceId().equals(child.getStrategyInstanceId())) {
                continue;
            }
            List<QuantTrade> trades = tradeMapper.selectList(new LambdaQueryWrapper<QuantTrade>()
                .eq(QuantTrade::getCredentialId, round.getCredentialId())
                .eq(QuantTrade::getExchangeOrderId, child.getExchangeOrderId()));
            if (trades == null || trades.isEmpty()) {
                continue;
            }
            BigDecimal tradeQuantity = BigDecimal.ZERO;
            Set<Long> tradeIds = new java.util.HashSet<>();
            boolean complete = true;
            for (QuantTrade trade : trades) {
                if (trade.getExchangeTradeId() == null || !tradeIds.add(trade.getExchangeTradeId())
                    || !child.getExchangeOrderId().equals(trade.getExchangeOrderId())
                    || !round.getSymbol().equalsIgnoreCase(trade.getSymbol())
                    || !leg.equalsIgnoreCase(trade.getPositionSide())
                    || !expectedSide.equalsIgnoreCase(trade.getSide())
                    || trade.getQuantity() == null || trade.getQuantity().signum() <= 0
                    || trade.getPrice() == null || trade.getPrice().signum() <= 0
                    || trade.getTradeTime() == null || trade.getCommission() == null
                    || trade.getCommissionAsset() == null || trade.getCommissionAsset().isBlank()
                    || trade.getRealizedPnl() == null
                    || trade.getStrategyId() != null && !round.getStrategyId().equals(trade.getStrategyId())
                    || trade.getStrategyInstanceId() != null && !round.getInstanceId().equals(trade.getStrategyInstanceId())) {
                    complete = false;
                    break;
                }
                tradeQuantity = tradeQuantity.add(trade.getQuantity());
            }
            if (!complete || tradeQuantity.compareTo(child.getExecutedQuantity()) != 0) {
                continue;
            }
            if (child.getStrategyId() == null || child.getStrategyInstanceId() == null) {
                child.setStrategyId(round.getStrategyId());
                child.setStrategyInstanceId(round.getInstanceId());
                if (orderMapper.mergeExchangeFactIfMonotonic(child) != 1) {
                    log.warn("双开保护子订单策略归属补齐失败，保留恢复阻断 hedgeRoundKey={} symbol={} leg={} protectionId={} childOrderId={}",
                        round.getHedgeRoundKey(), round.getSymbol(), leg, protection.getId(), child.getExchangeOrderId());
                    continue;
                }
            }
            log.info("双开保护子订单已通过保护意图及完整成交明细确认策略归属 hedgeRoundKey={} instanceId={} symbol={} leg={} protectionId={} protectionType={} childOrderId={} executedQuantity={}",
                round.getHedgeRoundKey(), round.getInstanceId(), round.getSymbol(), leg, protection.getId(),
                protection.getProtectionType(), child.getExchangeOrderId(), child.getExecutedQuantity());
        }
    }

    private LegResult inspectLeg(QuantStrategyHedgeRound round, ExchangeGateway.Credential credential,
                                 QuantCredential ledgerCredential, String leg, String idempotencyKey,
                                 String roundClientOrderId, Long roundOrderId, String persistedLegStatus,
                                 List<ExchangeGateway.PositionSnapshot> positions) {
        if (hasPersistedClosedLeg(round, leg, persistedLegStatus, positions)) {
            log.info("双开腿已存在完整的本地关闭事实，恢复轮次腿终态 hedgeRoundKey={} instanceId={} symbol={} leg={} positionCycleKey={}",
                round.getHedgeRoundKey(), round.getInstanceId(), round.getSymbol(), leg,
                DualHedgePositionCycleKey.of(round.getHedgeRoundKey(), leg));
            return new LegResult(DualHedgeLegStateResolver.CLOSED, roundOrderId, roundClientOrderId,
                false, null, null);
        }
        QuantStrategyPositionState pendingState = positionStateService.findByInstanceAndLeg(round.getInstanceId(), leg);
        LegResult pendingCloseResult = inspectPendingCloseLeg(
            round, credential, ledgerCredential, leg, pendingState, positions);
        if (pendingCloseResult != null) {
            return pendingCloseResult;
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            idempotencyKey = round.getHedgeRoundKey() + ":" + leg + ":OPEN";
        }
        QuantExecutionRecord execution = executionRecordService.find(round.getCredentialId(), idempotencyKey);
        boolean identityConflict = execution != null && (!"OPEN".equalsIgnoreCase(execution.getOperationType())
            || !round.getSymbol().equalsIgnoreCase(execution.getSymbol())
            || !round.getStrategyId().equals(execution.getStrategyId())
            || !round.getInstanceId().equals(execution.getStrategyInstanceId())
            || roundClientOrderId != null && execution.getClientOrderId() != null
                && !roundClientOrderId.equals(execution.getClientOrderId())
            || roundOrderId != null && execution.getExchangeOrderId() != null
                && !roundOrderId.equals(execution.getExchangeOrderId()));

        String clientOrderId = execution != null && execution.getClientOrderId() != null
            ? execution.getClientOrderId() : roundClientOrderId;
        Long exchangeOrderId = execution != null && execution.getExchangeOrderId() != null
            ? execution.getExchangeOrderId() : roundOrderId;
        QuantOrder localOrder = findLocalOrder(round, clientOrderId, exchangeOrderId);
        if (localOrder != null) {
            identityConflict |= !round.getSymbol().equalsIgnoreCase(localOrder.getSymbol())
                || exchangeOrderId != null && localOrder.getExchangeOrderId() != null
                    && !exchangeOrderId.equals(localOrder.getExchangeOrderId())
                || clientOrderId != null && localOrder.getClientOrderId() != null
                    && !localOrder.getClientOrderId().startsWith("EXCHANGE:")
                    && !clientOrderId.equals(localOrder.getClientOrderId())
                || localOrder.getStrategyInstanceId() != null && !round.getInstanceId().equals(localOrder.getStrategyInstanceId())
                || localOrder.getStrategyId() != null && !round.getStrategyId().equals(localOrder.getStrategyId())
                || localOrder.getPositionSide() != null && !leg.equalsIgnoreCase(localOrder.getPositionSide())
                || localOrder.getIdempotencyKey() != null
                    && !localOrder.getIdempotencyKey().equals(clientOrderId)
                    && !localOrder.getIdempotencyKey().equals(idempotencyKeyFor(round, leg))
                    && !localOrder.getIdempotencyKey().startsWith("EXCHANGE_ORDER:");
        }

        ExchangeGateway.OrderSnapshot exchangeOrder = null;
        boolean tradeFactsComplete = false;
        if (exchangeOrderId != null || clientOrderId != null && !clientOrderId.isBlank()) {
            exchangeOrder = gateway.queryOrder(credential, round.getSymbol(), exchangeOrderId, clientOrderId);
            recordOrderFact(round, leg, exchangeOrder);
        }
        if (exchangeOrder != null) {
            identityConflict |= !round.getSymbol().equalsIgnoreCase(exchangeOrder.symbol())
                || !leg.equalsIgnoreCase(exchangeOrder.positionSide())
                || !("LONG".equals(leg) ? "BUY" : "SELL").equalsIgnoreCase(exchangeOrder.side())
                || exchangeOrder.orderId() == null
                || exchangeOrderId != null && !exchangeOrderId.equals(exchangeOrder.orderId())
                || clientOrderId != null && exchangeOrder.clientOrderId() != null
                    && !clientOrderId.equals(exchangeOrder.clientOrderId());
            if (!identityConflict) {
                QuantOrder syncedOrder = orderLedgerService.syncSnapshot(round.getCredentialId(), round.getSymbol(), exchangeOrder);
                requireStrategyOwnership(round, syncedOrder);
                identityConflict = hasConflictingTradeFacts(round, leg, exchangeOrder);
                String tradeRecoveryKey = round.getCredentialId() + ":" + round.getSymbol() + ":" + exchangeOrder.orderId();
                tradeFactsComplete = !identityConflict && hasCompleteTradeFacts(round, leg, exchangeOrder);
                if (tradeFactsComplete) {
                    tradeFactRecoveryAttemptAt.remove(tradeRecoveryKey);
                } else if (!identityConflict && exchangeOrder.executedQuantity() != null
                    && exchangeOrder.executedQuantity().signum() > 0 && claimTradeFactRecovery(tradeRecoveryKey)) {
                    try {
                        int recoveredFills = tradingReconciliationService.recoverOrderTrades(
                            round.getCredentialId(), credential, exchangeOrder);
                        log.info("双开订单成交事实已通过统一账本补采 hedgeRoundKey={} symbol={} leg={} exchangeOrderId={} recoveredFillCount={}",
                            round.getHedgeRoundKey(), round.getSymbol(), leg, exchangeOrder.orderId(), recoveredFills);
                        identityConflict = hasConflictingTradeFacts(round, leg, exchangeOrder);
                        tradeFactsComplete = !identityConflict && hasCompleteTradeFacts(round, leg, exchangeOrder);
                        if (tradeFactsComplete) {
                            tradeFactRecoveryAttemptAt.remove(tradeRecoveryKey);
                        }
                    } catch (RuntimeException recoveryFailure) {
                        log.warn("双开订单成交事实补采未完成，保持保护安装阻断 hedgeRoundKey={} symbol={} leg={} exchangeOrderId={} errorType={} errorMessage={}",
                            round.getHedgeRoundKey(), round.getSymbol(), leg, exchangeOrder.orderId(),
                            recoveryFailure.getClass().getSimpleName(), recoveryFailure.getMessage(), recoveryFailure);
                    }
                }
                if (execution != null && !identityConflict) {
                    executionRecordService.markRecovered(execution, exchangeOrder.orderId(), exchangeOrder.status());
                }
            }
        }

        BigDecimal positionQuantity = BigDecimal.ZERO;
        ExchangeGateway.PositionSnapshot matchedPosition = null;
        for (ExchangeGateway.PositionSnapshot position : positions) {
            if (!round.getSymbol().equalsIgnoreCase(position.symbol())) {
                continue;
            }
            if (leg.equalsIgnoreCase(position.side())) {
                positionQuantity = position.quantity().abs();
                matchedPosition = position;
                break;
            }
            if ("BOTH".equalsIgnoreCase(position.side()) && position.quantity().signum() != 0) {
                identityConflict = true;
            }
        }

        String orderStatus = exchangeOrder == null ? null : exchangeOrder.status();
        BigDecimal executed = exchangeOrder == null ? null : exchangeOrder.executedQuantity();
        BigDecimal original = exchangeOrder == null ? null : exchangeOrder.originalQuantity();
        String executionStatus = execution == null ? null : execution.getExecutionStatus();
        boolean dispatchStarted = persistedLegStatus != null
            && !StrategyHedgeRoundService.LEG_NOT_STARTED.equals(persistedLegStatus);
        String status = DualHedgeLegStateResolver.resolve(dispatchStarted, executionStatus, orderStatus,
            executed, original, positionQuantity, true, identityConflict);
        ProtectionExecutionSummary protectionSummary = summarizeProtectionExecutions(round, leg, credential);
        boolean positionBackedEntry = DualHedgeLegStateResolver.OPEN.equals(status)
            || DualHedgeLegStateResolver.PARTIALLY_FILLED.equals(status);
        if (positionBackedEntry
            && (!tradeFactsComplete || executed == null || executed.signum() <= 0
                || original == null || original.signum() <= 0 || !protectionSummary.complete()
                || executed.compareTo(protectionSummary.totalExecutedQuantity()) < 0
                || executed.subtract(protectionSummary.totalExecutedQuantity()).compareTo(positionQuantity) != 0
                || positionQuantity.signum() <= 0)) {
            status = DualHedgeLegStateResolver.FILLED_POSITION_UNVERIFIED;
        }
        if (DualHedgeLegStateResolver.OPEN.equals(status)
            && protectionSummary.complete() && protectionSummary.totalExecutedQuantity().signum() > 0
            && pendingState != null && pendingState.getPositionId() != null
            && round.getHedgeRoundKey().equals(pendingState.getStrategyCycleKey())
            && DualHedgePositionCycleKey.of(round.getHedgeRoundKey(), leg).equals(pendingState.getPositionCycleKey())) {
            String closeType = protectionSummary.firstTakeProfitExecutedQuantity().signum() > 0
                ? "FIRST_TAKE_PROFIT" : "EXCHANGE_PROTECTION";
            closeLifecycleService.notifyStrategyOrderClose(pendingState, ledgerCredential, round.getStrategyId(),
                round.getInstanceId(), round.getSymbol(), protectionSummary.totalExecutedQuantity(),
                closeType, "双开策略恢复确认保护单部分成交，剩余持仓继续保护");
        }
        if (DualHedgeLegStateResolver.CONFLICT.equals(status)
            && positionQuantity.signum() == 0
            && !identityConflict && tradeFactsComplete
            && "FILLED".equalsIgnoreCase(orderStatus)
            && original != null && executed != null && executed.signum() > 0
            && executed.compareTo(original) == 0
            && protectionSummary.complete()
            && protectionSummary.totalExecutedQuantity().compareTo(executed) == 0
            && positions.stream().noneMatch(position -> round.getSymbol().equalsIgnoreCase(position.symbol())
                && (leg.equalsIgnoreCase(position.side()) || "BOTH".equalsIgnoreCase(position.side()))
                && position.quantity().signum() != 0)) {
            QuantStrategyPositionState closedState = positionStateService.findByInstanceAndLeg(round.getInstanceId(), leg);
            if (closedState != null && round.getHedgeRoundKey().equals(closedState.getStrategyCycleKey())
                && DualHedgePositionCycleKey.of(round.getHedgeRoundKey(), leg).equals(closedState.getPositionCycleKey())
                && closedState.getPositionId() != null) {
                QuantPosition localClosedPosition = positionMapper.selectById(closedState.getPositionId());
                if (localClosedPosition != null) {
                    closeLifecycleService.notifyStrategyOrderClose(closedState, ledgerCredential, round.getStrategyId(),
                        round.getInstanceId(), round.getSymbol(), protectionSummary.totalExecutedQuantity(),
                        "EXCHANGE_PROTECTION", "双开策略恢复确认保护单成交并关闭持仓");
                    closePersistenceService.persistRecoveredClosed(closedState, localClosedPosition, round, leg);
                    status = DualHedgeLegStateResolver.CLOSED;
                    log.info("双开腿通过完整保护单成交事实恢复关闭 hedgeRoundKey={} instanceId={} symbol={} leg={} hardStopExecutedQuantity={} totalProtectionExecutedQuantity={} entryExecutedQuantity={}",
                        round.getHedgeRoundKey(), round.getInstanceId(), round.getSymbol(), leg,
                        protectionSummary.hardStopExecutedQuantity(), protectionSummary.totalExecutedQuantity(), executed);
                }
            }
        }
        if (!DualHedgeLegStateResolver.OPEN.equals(status)) {
            log.warn("双开腿成交事实尚未达到保护安装条件 hedgeRoundKey={} instanceId={} credentialId={} symbol={} leg={} legStatus={} persistedLegStatus={} executionStatus={} exchangeOrderStatus={} exchangeOrderFound={} executedQuantity={} originalQuantity={} positionQuantity={} tradeFactsComplete={} identityConflict={}",
                round.getHedgeRoundKey(), round.getInstanceId(), round.getCredentialId(), round.getSymbol(), leg,
                status, persistedLegStatus, executionStatus, orderStatus, exchangeOrder != null,
                executed, original, positionQuantity, tradeFactsComplete, identityConflict);
        }
        return new LegResult(status, exchangeOrder == null ? exchangeOrderId : exchangeOrder.orderId(),
            exchangeOrder == null ? clientOrderId : exchangeOrder.clientOrderId(), exchangeOrder != null,
            exchangeOrder, matchedPosition);
    }

    /**
     * 通过持久化 CLOSE 意图、精确交易所订单和完整成交明细恢复整腿关闭。
     * 返回 null 表示该腿没有待确认平仓意图；存在意图但证据不足时返回 CONFLICT，禁止回退到开仓事实推断。
     */
    /**
     * 汇总本轮保护单实际子订单的已核验减仓成交。保护意图自身的 UNKNOWN/数量字段不作为成交结论；
     * 只认客户端订单号精确关联、订单归属一致且成交明细完整的实际子订单。
     */
    private ProtectionExecutionSummary summarizeProtectionExecutions(QuantStrategyHedgeRound round, String leg,
                                                                          ExchangeGateway.Credential credential) {
        List<QuantProtectionOrder> protections = protectionOrderMapper.selectList(
            new LambdaQueryWrapper<QuantProtectionOrder>()
                .eq(QuantProtectionOrder::getCredentialId, round.getCredentialId())
                .eq(QuantProtectionOrder::getStrategyId, round.getStrategyId())
                .eq(QuantProtectionOrder::getStrategyInstanceId, round.getInstanceId())
                .eq(QuantProtectionOrder::getSymbol, round.getSymbol())
                .eq(QuantProtectionOrder::getPositionSide, leg));
        if (protections == null || protections.isEmpty()) {
            return new ProtectionExecutionSummary(true, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        BigDecimal totalExecuted = BigDecimal.ZERO;
        BigDecimal firstTakeProfitExecuted = BigDecimal.ZERO;
        BigDecimal hardStopExecuted = BigDecimal.ZERO;
        Set<Long> childOrderIds = new java.util.HashSet<>();
        String expectedSide = "LONG".equalsIgnoreCase(leg) ? "SELL" : "BUY";
        String expectedCycleKey = DualHedgePositionCycleKey.of(round.getHedgeRoundKey(), leg);
        for (QuantProtectionOrder protection : protections) {
            String protectionType = java.util.Objects.toString(protection.getProtectionType(), "")
                .toUpperCase(java.util.Locale.ROOT);
            if (!Set.of("HARD_STOP", "FIRST_TP", "STEP_TP").contains(protectionType)) {
                continue;
            }
            if (!expectedCycleKey.equals(protection.getPositionCycleKey())) {
                if (protection.getPositionCycleKey() == null) {
                    return new ProtectionExecutionSummary(false, totalExecuted, firstTakeProfitExecuted, hardStopExecuted);
                }
                continue;
            }
            String expectedAlgoType = "FIRST_TP".equals(protectionType) ? "TAKE_PROFIT_MARKET" : "STOP_MARKET";
            if (protection.getId() == null || protection.getExchangeOrderId() == null
                || protection.getExchangeOrderId() <= 0 || protection.getOrderType() == null
                || !expectedAlgoType.equalsIgnoreCase(protection.getOrderType())
                || !matchesProtectionPosition(round, leg, protection)
                || protection.getClientOrderId() == null || protection.getClientOrderId().isBlank()) {
                return new ProtectionExecutionSummary(false, totalExecuted, firstTakeProfitExecuted, hardStopExecuted);
            }
            List<QuantOrder> children = orderMapper.selectList(new LambdaQueryWrapper<QuantOrder>()
                .eq(QuantOrder::getCredentialId, round.getCredentialId())
                .eq(QuantOrder::getSymbol, round.getSymbol())
                .eq(QuantOrder::getClientOrderId, protection.getClientOrderId()));
            if (children == null || children.isEmpty()) {
                String protectionStatus = java.util.Objects.toString(protection.getStatus(), "")
                    .toUpperCase(java.util.Locale.ROOT);
                boolean hasLocalTriggerEvidence = protection.getExecutedQuantity() != null
                    && protection.getExecutedQuantity().signum() > 0
                    || protection.getTriggerTimeEpochMillis() != null
                    || protection.getChildCreatedAtEpochMillis() != null
                    || protection.getActualFillPrice() != null;
                if (hasLocalTriggerEvidence) {
                    return new ProtectionExecutionSummary(false, totalExecuted, firstTakeProfitExecuted, hardStopExecuted);
                }
                if (Set.of("NEW", "ACTIVE").contains(protectionStatus)) {
                    continue;
                }
                if (!Set.of("UNKNOWN", "CANCELED", "CANCELLED", "EXPIRED", "REJECTED", "TRIGGERING", "TRIGGERED", "FINISHED")
                    .contains(protectionStatus)) {
                    return new ProtectionExecutionSummary(false, totalExecuted, firstTakeProfitExecuted, hardStopExecuted);
                }
                ExchangeGateway.ProtectionOrderSnapshot actual;
                try {
                    actual = gateway.queryProtectionOrder(credential, protection.getExchangeOrderId(),
                        protection.getClientOrderId(), protection.getSymbol(), protection.getCreatedAtEpochMillis());
                } catch (org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException absent) {
                    return new ProtectionExecutionSummary(false, totalExecuted, firstTakeProfitExecuted, hardStopExecuted);
                }
                String actualStatus = actual == null ? "" : java.util.Objects.toString(actual.status(), "")
                    .toUpperCase(java.util.Locale.ROOT);
                String expectedProtectionSide = "LONG".equalsIgnoreCase(leg) ? "SELL" : "BUY";
                if (actual == null || !round.getSymbol().equalsIgnoreCase(actual.symbol())
                    || !protection.getExchangeOrderId().equals(actual.algoId())
                    || !protection.getClientOrderId().equals(actual.clientAlgoId())
                    || !leg.equalsIgnoreCase(actual.positionSide())
                    || !expectedProtectionSide.equalsIgnoreCase(actual.side())
                    || !expectedAlgoType.equalsIgnoreCase(actual.type())
                    || actual.quantity() == null || protection.getQuantity().compareTo(actual.quantity()) != 0
                    || actual.actualOrderId() != null && actual.actualOrderId() > 0
                    || actual.triggerTime() != null
                    || actual.executedQuantity() != null && actual.executedQuantity().signum() != 0
                    || !Set.of("CANCELED", "EXPIRED", "REJECTED").contains(actualStatus)) {
                    log.warn("双开保护意图尚未取得无触发、无子订单的交易所终态证据，保持腿恢复阻断 hedgeRoundKey={} symbol={} leg={} protectionId={} clientAlgoId={} localStatus={} exchangeStatus={} exchangeAlgoId={} actualOrderId={} triggerTime={} exchangeExecutedQuantity={}",
                        round.getHedgeRoundKey(), round.getSymbol(), leg, protection.getId(), protection.getClientOrderId(),
                        protectionStatus, actual == null ? null : actual.status(),
                        actual == null ? null : actual.algoId(), actual == null ? null : actual.actualOrderId(),
                        actual == null ? null : actual.triggerTime(), actual == null ? null : actual.executedQuantity());
                    return new ProtectionExecutionSummary(false, totalExecuted, firstTakeProfitExecuted, hardStopExecuted);
                }
                log.info("双开保护意图已通过交易所精确历史核验为无触发、无成交终态 hedgeRoundKey={} symbol={} leg={} protectionId={} clientAlgoId={} exchangeStatus={}",
                    round.getHedgeRoundKey(), round.getSymbol(), leg, protection.getId(),
                    protection.getClientOrderId(), actual.status());
                continue;
            }
            if (children.size() != 1) {
                return new ProtectionExecutionSummary(false, totalExecuted, firstTakeProfitExecuted, hardStopExecuted);
            }
            QuantOrder child = children.getFirst();
            if ((child.getExecutedQuantity() == null || child.getExecutedQuantity().signum() == 0)
                && Set.of("NEW", "CANCELED", "EXPIRED", "REJECTED").contains(
                    java.util.Objects.toString(child.getStatus(), "").toUpperCase(java.util.Locale.ROOT))) {
                if (child.getExchangeOrderId() == null || child.getExchangeOrderId() <= 0) {
                    return new ProtectionExecutionSummary(false, totalExecuted, firstTakeProfitExecuted, hardStopExecuted);
                }
                List<QuantTrade> existingTrades = tradeMapper.selectList(new LambdaQueryWrapper<QuantTrade>()
                    .eq(QuantTrade::getCredentialId, round.getCredentialId())
                    .eq(QuantTrade::getExchangeOrderId, child.getExchangeOrderId()));
                if (existingTrades == null || !existingTrades.isEmpty()) {
                    return new ProtectionExecutionSummary(false, totalExecuted, firstTakeProfitExecuted, hardStopExecuted);
                }
                continue;
            }
            if (child.getExchangeOrderId() == null || child.getExchangeOrderId() <= 0
                || !childOrderIds.add(child.getExchangeOrderId())
                || child.getPositionSide() == null || !leg.equalsIgnoreCase(child.getPositionSide())
                || child.getSide() == null || !expectedSide.equalsIgnoreCase(child.getSide())
                || !Boolean.TRUE.equals(child.getReduceOnly()) || Boolean.TRUE.equals(child.getClosePosition())
                || !round.getStrategyId().equals(child.getStrategyId())
                || !round.getInstanceId().equals(child.getStrategyInstanceId())
                || child.getOriginalQuantity() == null || child.getOriginalQuantity().signum() <= 0
                || child.getExecutedQuantity() == null || child.getExecutedQuantity().signum() <= 0
                || child.getExecutedQuantity().compareTo(child.getOriginalQuantity()) > 0
                || protection.getQuantity() == null
                || protection.getQuantity().compareTo(child.getOriginalQuantity()) != 0
                || !Set.of("FILLED", "PARTIALLY_FILLED", "CANCELED", "EXPIRED").contains(
                    java.util.Objects.toString(child.getStatus(), "").toUpperCase(java.util.Locale.ROOT))) {
                return new ProtectionExecutionSummary(false, totalExecuted, firstTakeProfitExecuted, hardStopExecuted);
            }
            List<QuantTrade> trades = tradeMapper.selectList(new LambdaQueryWrapper<QuantTrade>()
                .eq(QuantTrade::getCredentialId, round.getCredentialId())
                .eq(QuantTrade::getExchangeOrderId, child.getExchangeOrderId()));
            if (trades == null || trades.isEmpty()) {
                return new ProtectionExecutionSummary(false, totalExecuted, firstTakeProfitExecuted, hardStopExecuted);
            }
            BigDecimal tradeQuantity = BigDecimal.ZERO;
            Set<Long> tradeIds = new java.util.HashSet<>();
            for (QuantTrade trade : trades) {
                if (trade.getExchangeTradeId() == null || !tradeIds.add(trade.getExchangeTradeId())
                    || !child.getExchangeOrderId().equals(trade.getExchangeOrderId())
                    || !round.getSymbol().equalsIgnoreCase(trade.getSymbol())
                    || !leg.equalsIgnoreCase(trade.getPositionSide())
                    || !expectedSide.equalsIgnoreCase(trade.getSide())
                    || trade.getQuantity() == null || trade.getQuantity().signum() <= 0
                    || trade.getPrice() == null || trade.getPrice().signum() <= 0
                    || trade.getTradeTime() == null || trade.getCommission() == null
                    || trade.getCommissionAsset() == null || trade.getCommissionAsset().isBlank()
                    || trade.getRealizedPnl() == null
                    || trade.getStrategyId() != null && !round.getStrategyId().equals(trade.getStrategyId())
                    || trade.getStrategyInstanceId() != null && !round.getInstanceId().equals(trade.getStrategyInstanceId())) {
                    return new ProtectionExecutionSummary(false, totalExecuted, firstTakeProfitExecuted, hardStopExecuted);
                }
                tradeQuantity = tradeQuantity.add(trade.getQuantity());
            }
            if (tradeQuantity.compareTo(child.getExecutedQuantity()) != 0) {
                return new ProtectionExecutionSummary(false, totalExecuted, firstTakeProfitExecuted, hardStopExecuted);
            }
            totalExecuted = totalExecuted.add(child.getExecutedQuantity());
            if ("FIRST_TP".equals(protectionType)) {
                firstTakeProfitExecuted = firstTakeProfitExecuted.add(child.getExecutedQuantity());
            } else if ("HARD_STOP".equals(protectionType)) {
                hardStopExecuted = hardStopExecuted.add(child.getExecutedQuantity());
            }
        }
        return new ProtectionExecutionSummary(true, totalExecuted, firstTakeProfitExecuted, hardStopExecuted);
    }

    private LegResult inspectPendingCloseLeg(QuantStrategyHedgeRound round, ExchangeGateway.Credential credential,
                                             QuantCredential ledgerCredential, String leg,
                                             QuantStrategyPositionState state,
                                             List<ExchangeGateway.PositionSnapshot> positions) {
        if (state == null || state.getPendingAction() == null && state.getPendingIdempotencyKey() == null
            && state.getPendingOrderId() == null && state.getPendingClientOrderId() == null) {
            return null;
        }
        if (!round.getInstanceId().equals(state.getInstanceId())
            || !round.getHedgeRoundKey().equals(state.getStrategyCycleKey())
            || !leg.equals(state.getLegKey()) || !leg.equalsIgnoreCase(state.getDirection())
            || !DualHedgePositionCycleKey.of(round.getHedgeRoundKey(), leg).equals(state.getPositionCycleKey())
            || state.getPositionId() == null
            || !("EXIT_PENDING".equalsIgnoreCase(state.getStatus()) || "CLOSING".equalsIgnoreCase(state.getStatus()))
            || state.getPendingAction() == null || state.getPendingIdempotencyKey() == null
            || state.getPendingIdempotencyKey().isBlank() || state.getPendingOrderTime() == null
            || state.getPositionQty() == null || state.getPositionQty().signum() <= 0
            || state.getPendingTargetQuantity() == null
            || state.getPendingTargetQuantity().compareTo(state.getPositionQty()) != 0) {
            log.warn("双开待平仓状态字段校验失败，保持恢复阻断 hedgeRoundKey={} symbol={} leg={} stateId={} stateStatus={} direction={} positionCycleKey={} pendingAction={} pendingOrderId={} pendingOrderTime={} positionQty={} pendingTargetQuantity={}",
                round.getHedgeRoundKey(), round.getSymbol(), leg, state.getId(), state.getStatus(), state.getDirection(),
                state.getPositionCycleKey(), state.getPendingAction(), state.getPendingOrderId(), state.getPendingOrderTime(),
                state.getPositionQty(), state.getPendingTargetQuantity());
            return new LegResult(DualHedgeLegStateResolver.CONFLICT, null, null, false, null, null);
        }

        QuantExecutionRecord execution = executionRecordService.find(round.getCredentialId(), state.getPendingIdempotencyKey());
        if (execution == null || !round.getCredentialId().equals(execution.getCredentialId())
            || !round.getStrategyId().equals(execution.getStrategyId())
            || !round.getInstanceId().equals(execution.getStrategyInstanceId())
            || !"CLOSE".equalsIgnoreCase(execution.getOperationType())
            || !round.getSymbol().equalsIgnoreCase(execution.getSymbol())
            || !state.getPendingIdempotencyKey().equals(execution.getIdempotencyKey())
            || !Set.of("PENDING", "UNKNOWN", "CONFIRMED", "RECOVERED").contains(
                java.util.Objects.toString(execution.getExecutionStatus(), "").toUpperCase(java.util.Locale.ROOT))
            || state.getPendingOrderId() != null && execution.getExchangeOrderId() != null
                && !state.getPendingOrderId().equals(execution.getExchangeOrderId())
            || state.getPendingClientOrderId() != null && execution.getClientOrderId() != null
                && !state.getPendingClientOrderId().equals(execution.getClientOrderId())) {
            log.warn("双开平仓执行记录与待平仓意图不匹配，保持恢复阻断 hedgeRoundKey={} symbol={} leg={} idempotencyKey={} executionFound={} executionStatus={} operationType={} executionOrderId={} pendingOrderId={} executionClientOrderId={} pendingClientOrderId={}",
                round.getHedgeRoundKey(), round.getSymbol(), leg, state.getPendingIdempotencyKey(), execution != null,
                execution == null ? null : execution.getExecutionStatus(), execution == null ? null : execution.getOperationType(),
                execution == null ? null : execution.getExchangeOrderId(), state.getPendingOrderId(),
                execution == null ? null : execution.getClientOrderId(), state.getPendingClientOrderId());
            return new LegResult(DualHedgeLegStateResolver.CONFLICT, null, null, false, null, null);
        }

        Long orderId = execution.getExchangeOrderId() == null ? state.getPendingOrderId() : execution.getExchangeOrderId();
        String clientOrderId = execution.getClientOrderId() == null
            ? state.getPendingClientOrderId() : execution.getClientOrderId();
        if (orderId == null && (clientOrderId == null || clientOrderId.isBlank())) {
            log.warn("双开平仓意图缺少可查询的订单标识，保持恢复阻断 hedgeRoundKey={} symbol={} leg={} idempotencyKey={}",
                round.getHedgeRoundKey(), round.getSymbol(), leg, state.getPendingIdempotencyKey());
            return new LegResult(DualHedgeLegStateResolver.CONFLICT, null, null, false, null, null);
        }
        ExchangeGateway.OrderSnapshot order = gateway.queryOrder(credential, round.getSymbol(), orderId, clientOrderId);
        recordOrderFact(round, leg, order);
        String expectedSide = "LONG".equals(leg) ? "SELL" : "BUY";
        BigDecimal targetQuantity = state.getPendingTargetQuantity();
        boolean terminalPartialClose = order != null
            && Set.of("CANCELED", "EXPIRED", "EXPIRED_IN_MATCH", "REJECTED").contains(
                java.util.Objects.toString(order.status(), "").toUpperCase(java.util.Locale.ROOT))
            && order.executedQuantity() != null && order.executedQuantity().signum() > 0
            && order.executedQuantity().compareTo(targetQuantity) < 0
            && order.originalQuantity() != null && order.originalQuantity().compareTo(targetQuantity) == 0;
        boolean fullyExecutedClose = order != null
            && ("FILLED".equalsIgnoreCase(order.status())
                || Set.of("CANCELED", "EXPIRED", "EXPIRED_IN_MATCH", "REJECTED").contains(
                    java.util.Objects.toString(order.status(), "").toUpperCase(java.util.Locale.ROOT)))
            && order.originalQuantity() != null && order.originalQuantity().compareTo(targetQuantity) == 0
            && order.executedQuantity() != null && order.executedQuantity().compareTo(targetQuantity) == 0;
        if (order == null || order.orderId() == null || orderId != null && !orderId.equals(order.orderId())
            || !round.getSymbol().equalsIgnoreCase(order.symbol())
            || !leg.equalsIgnoreCase(order.positionSide()) || !expectedSide.equalsIgnoreCase(order.side())
            || clientOrderId != null && !clientOrderId.equals(order.clientOrderId())
            || !terminalPartialClose && !fullyExecutedClose) {
            log.warn("双开平仓交易所订单核验失败，保持恢复阻断 hedgeRoundKey={} symbol={} leg={} expectedOrderId={} actualOrderId={} expectedClientOrderId={} actualClientOrderId={} expectedSide={} actualSide={} actualPositionSide={} orderStatus={} originalQuantity={} executedQuantity={} targetQuantity={}",
                round.getHedgeRoundKey(), round.getSymbol(), leg, orderId, order == null ? null : order.orderId(),
                clientOrderId, order == null ? null : order.clientOrderId(), expectedSide,
                order == null ? null : order.side(), order == null ? null : order.positionSide(),
                order == null ? null : order.status(), order == null ? null : order.originalQuantity(),
                order == null ? null : order.executedQuantity(), targetQuantity);
            return new LegResult(DualHedgeLegStateResolver.CONFLICT, orderId, clientOrderId,
                order != null, order, null);
        }

        BigDecimal expectedRemaining = state.getPositionQty().subtract(order.executedQuantity()).max(BigDecimal.ZERO);
        QuantPosition localPosition = positionMapper.selectById(state.getPositionId());
        if (localPosition == null || !round.getCredentialId().equals(localPosition.getCredentialId())
            || !round.getSymbol().equalsIgnoreCase(localPosition.getSymbol())
            || !leg.equalsIgnoreCase(localPosition.getPositionSide())
            || localPosition.getQuantity() == null
            || localPosition.getQuantity().signum() != 0
                && localPosition.getQuantity().compareTo(state.getPositionQty()) != 0
                && localPosition.getQuantity().compareTo(expectedRemaining) != 0) {
            log.warn("双开平仓本地持仓投影与平仓意图不匹配，保持恢复阻断 hedgeRoundKey={} symbol={} leg={} positionId={} localPositionFound={} localCredentialId={} localSymbol={} localPositionSide={} localQuantity={} pendingQuantity={} expectedRemaining={}",
                round.getHedgeRoundKey(), round.getSymbol(), leg, state.getPositionId(), localPosition != null,
                localPosition == null ? null : localPosition.getCredentialId(),
                localPosition == null ? null : localPosition.getSymbol(),
                localPosition == null ? null : localPosition.getPositionSide(),
                localPosition == null ? null : localPosition.getQuantity(), state.getPositionQty(), expectedRemaining);
            return new LegResult(DualHedgeLegStateResolver.CONFLICT, order.orderId(), order.clientOrderId(),
                true, order, null);
        }

        QuantOrder syncedOrder = orderLedgerService.syncSnapshot(round.getCredentialId(), round.getSymbol(), order);
        requireStrategyOwnership(round, syncedOrder);
        String tradeRecoveryKey = round.getCredentialId() + ":" + round.getSymbol() + ":" + order.orderId();
        boolean completeTradeFacts = hasCompleteCloseTradeFacts(round, leg, order);
        if (!completeTradeFacts && claimTradeFactRecovery(tradeRecoveryKey)) {
            try {
                tradingReconciliationService.recoverOrderTrades(round.getCredentialId(), credential, order);
                completeTradeFacts = hasCompleteCloseTradeFacts(round, leg, order);
                if (completeTradeFacts) {
                    tradeFactRecoveryAttemptAt.remove(tradeRecoveryKey);
                }
            } catch (RuntimeException recoveryFailure) {
                log.warn("双开平仓成交事实补采未完成，保持腿关闭恢复阻断 hedgeRoundKey={} symbol={} leg={} exchangeOrderId={} errorType={} errorMessage={}",
                    round.getHedgeRoundKey(), round.getSymbol(), leg, order.orderId(),
                    recoveryFailure.getClass().getSimpleName(), recoveryFailure.getMessage(), recoveryFailure);
            }
        }
        if (!completeTradeFacts) {
            log.warn("双开平仓订单已核验但成交账本不完整，保持恢复阻断 hedgeRoundKey={} symbol={} leg={} exchangeOrderId={} executedQuantity={}",
                round.getHedgeRoundKey(), round.getSymbol(), leg, order.orderId(), order.executedQuantity());
            return new LegResult(DualHedgeLegStateResolver.CONFLICT, order.orderId(), order.clientOrderId(),
                true, order, null);
        }
        if (terminalPartialClose) {
            List<BigDecimal> matchingLegQuantities = positions == null ? List.of() : positions.stream()
                .filter(position -> round.getSymbol().equalsIgnoreCase(position.symbol())
                    && leg.equalsIgnoreCase(position.side()))
                .map(position -> position.quantity().abs()).toList();
            BigDecimal exchangeRemaining = matchingLegQuantities.size() == 1
                ? matchingLegQuantities.getFirst() : null;
            long matchingLegSnapshots = matchingLegQuantities.size();
            boolean conflictingExposure = positions != null && positions.stream().anyMatch(position ->
                round.getSymbol().equalsIgnoreCase(position.symbol()) && "BOTH".equalsIgnoreCase(position.side())
                    && position.quantity().signum() != 0);
            if (matchingLegSnapshots != 1 || conflictingExposure || exchangeRemaining == null
                || exchangeRemaining.compareTo(expectedRemaining) != 0 || expectedRemaining.signum() <= 0) {
                log.warn("双开终态部分平仓的交易所剩余数量核验失败，保持恢复阻断 hedgeRoundKey={} symbol={} leg={} exchangeOrderId={} expectedRemaining={} exchangeRemaining={} matchingLegSnapshots={} conflictingBothExposure={}",
                    round.getHedgeRoundKey(), round.getSymbol(), leg, order.orderId(), expectedRemaining,
                    exchangeRemaining, matchingLegSnapshots, conflictingExposure);
                return new LegResult(DualHedgeLegStateResolver.CONFLICT, order.orderId(), order.clientOrderId(),
                    true, order, null);
            }
            if ("PENDING".equalsIgnoreCase(execution.getExecutionStatus())
                || "UNKNOWN".equalsIgnoreCase(execution.getExecutionStatus())) {
                executionRecordService.markRecovered(execution, order.orderId(), order.status());
            }
            closeLifecycleService.notifyRecoveredCloseByOrder(state, ledgerCredential, round.getStrategyId(),
                round.getSymbol(), order, "双开对敲策略恢复部分平仓：" + state.getPendingAction());
            closePersistenceService.persistRecoveredPartialClose(
                state, localPosition, round, leg, expectedRemaining, order.executedQuantity());
            log.info("双开腿通过终态部分平仓订单及完整成交事实恢复剩余持仓 hedgeRoundKey={} instanceId={} symbol={} leg={} exchangeOrderId={} executedQuantity={} remainingQuantity={}",
                round.getHedgeRoundKey(), round.getInstanceId(), round.getSymbol(), leg,
                order.orderId(), order.executedQuantity(), expectedRemaining);
            return new LegResult(DualHedgeLegStateResolver.OPEN, null, null, true, null, null);
        }
        boolean exchangeExposureRemains = positions != null && positions.stream().anyMatch(position ->
            round.getSymbol().equalsIgnoreCase(position.symbol())
                && (leg.equalsIgnoreCase(position.side()) || "BOTH".equalsIgnoreCase(position.side()))
                && position.quantity().signum() != 0);
        // refreshSymbolPosition returns a complete symbol-scoped snapshot with zero-quantity rows filtered out.
        // Therefore, absence of this leg is the authoritative flat fact; requiring an explicit zero row
        // would make a successfully verified flat leg impossible to recover.
        if (exchangeExposureRemains) {
            log.warn("双开平仓订单及成交事实完整，但交易所快照仍存在该腿仓位，保持关闭恢复阻断 hedgeRoundKey={} symbol={} leg={} exchangeOrderId={} executedQuantity={}",
                round.getHedgeRoundKey(), round.getSymbol(), leg, order.orderId(), order.executedQuantity());
            return new LegResult(DualHedgeLegStateResolver.CONFLICT, order.orderId(), order.clientOrderId(),
                true, order, null);
        }

        if ("PENDING".equalsIgnoreCase(execution.getExecutionStatus())
            || "UNKNOWN".equalsIgnoreCase(execution.getExecutionStatus())) {
            executionRecordService.markRecovered(execution, order.orderId(), order.status());
        }
        closeLifecycleService.notifyRecoveredCloseByOrder(state, ledgerCredential, round.getStrategyId(),
            round.getSymbol(), order, "双开对敲策略恢复平仓：" + state.getPendingAction());
        try {
            closePersistenceService.persistRecoveredClosed(state, localPosition, round, leg);
        } catch (RuntimeException persistenceFailure) {
            log.error("双开平仓事实已核验，但关闭状态持久化失败，事务将回滚并保留恢复阻断 hedgeRoundKey={} instanceId={} symbol={} leg={} positionId={} exchangeOrderId={} stateVersion={} roundVersion={} errorType={} errorMessage={}",
                round.getHedgeRoundKey(), round.getInstanceId(), round.getSymbol(), leg, state.getPositionId(),
                order.orderId(), state.getVersion(), round.getVersion(), persistenceFailure.getClass().getSimpleName(),
                persistenceFailure.getMessage(), persistenceFailure);
            throw persistenceFailure;
        }
        log.info("双开腿通过精确平仓订单及完整成交事实恢复关闭 hedgeRoundKey={} instanceId={} credentialId={} symbol={} leg={} exchangeOrderId={} executedQuantity={} tradeFactsComplete=true exchangePositionFlat=true",
            round.getHedgeRoundKey(), round.getInstanceId(), round.getCredentialId(), round.getSymbol(), leg,
            order.orderId(), order.executedQuantity());
        return new LegResult(DualHedgeLegStateResolver.CLOSED, order.orderId(), order.clientOrderId(),
            true, order, null);
    }

    private boolean hasCompleteCloseTradeFacts(QuantStrategyHedgeRound round, String leg,
                                                ExchangeGateway.OrderSnapshot order) {
        List<QuantTrade> trades = tradeMapper.selectList(new LambdaQueryWrapper<QuantTrade>()
            .eq(QuantTrade::getCredentialId, round.getCredentialId())
            .eq(QuantTrade::getExchangeOrderId, order.orderId()));
        if (trades.isEmpty()) {
            return false;
        }
        BigDecimal recordedQuantity = BigDecimal.ZERO;
        Set<Long> tradeIds = new java.util.HashSet<>();
        String expectedSide = "LONG".equals(leg) ? "SELL" : "BUY";
        for (QuantTrade trade : trades) {
            if (!round.getSymbol().equalsIgnoreCase(trade.getSymbol())
                || !leg.equalsIgnoreCase(trade.getPositionSide())
                || !expectedSide.equalsIgnoreCase(trade.getSide())
                || trade.getExchangeOrderId() == null || !order.orderId().equals(trade.getExchangeOrderId())
                || trade.getExchangeTradeId() == null || !tradeIds.add(trade.getExchangeTradeId())
                || trade.getQuantity() == null || trade.getQuantity().signum() <= 0
                || trade.getPrice() == null || trade.getPrice().signum() <= 0
                || trade.getTradeTime() == null || trade.getCommission() == null
                || trade.getCommissionAsset() == null || trade.getCommissionAsset().isBlank()
                || trade.getRealizedPnl() == null
                || trade.getStrategyId() != null && !round.getStrategyId().equals(trade.getStrategyId())
                || trade.getStrategyInstanceId() != null && !round.getInstanceId().equals(trade.getStrategyInstanceId())) {
                return false;
            }
            recordedQuantity = recordedQuantity.add(trade.getQuantity());
        }
        return order.executedQuantity() != null && recordedQuantity.compareTo(order.executedQuantity()) == 0;
    }

    /**
     * 仅在策略持仓状态已经由既有平仓流程完整关闭，且本地/交易所持仓均为空时，
     * 恢复轮次中断的腿终态。快照空仓本身不足以满足此条件。
     */
    private boolean hasPersistedClosedLeg(QuantStrategyHedgeRound round, String leg, String persistedLegStatus,
                                          List<ExchangeGateway.PositionSnapshot> positions) {
        QuantStrategyPositionState state = positionStateService.findByInstanceAndLeg(round.getInstanceId(), leg);
        if (state == null || !round.getHedgeRoundKey().equals(state.getStrategyCycleKey())
            || !leg.equals(state.getLegKey()) || state.getDirection() == null
            || !leg.equalsIgnoreCase(state.getDirection())
            || !DualHedgePositionCycleKey.of(round.getHedgeRoundKey(), leg)
                .equals(state.getPositionCycleKey())
            || !round.getInstanceId().equals(state.getInstanceId())
            || state.getPositionId() == null || !"CLOSED".equalsIgnoreCase(state.getStatus())
            || state.getPositionQty() == null || state.getPositionQty().signum() != 0
            || (!Boolean.FALSE.equals(state.getRecoveryRequired()) || !Boolean.FALSE.equals(state.getUnsafeRecovery()))
                && !StrategyHedgeRoundService.LEG_CLOSED.equals(persistedLegStatus)
            || state.getPendingAction() != null || state.getPendingIdempotencyKey() != null
            || state.getPendingOrderId() != null || state.getPendingClientOrderId() != null
            || state.getPendingOrderTime() != null || state.getPendingTargetQuantity() != null) {
            return false;
        }
        QuantPosition localPosition = positionMapper.selectById(state.getPositionId());
        if (localPosition == null || !round.getCredentialId().equals(localPosition.getCredentialId())
            || !round.getSymbol().equalsIgnoreCase(localPosition.getSymbol())
            || !leg.equalsIgnoreCase(localPosition.getPositionSide())
            || localPosition.getQuantity() == null || localPosition.getQuantity().signum() != 0) {
            return false;
        }
        for (ExchangeGateway.PositionSnapshot position : positions) {
            if (round.getSymbol().equalsIgnoreCase(position.symbol())
                && (leg.equalsIgnoreCase(position.side()) || "BOTH".equalsIgnoreCase(position.side()))
                && position.quantity().signum() != 0) {
                return false;
            }
        }
        return true;
    }

    private void persistOpenLegState(QuantStrategyHedgeRound round, ExchangeGateway.Credential credential,
                                     String leg, LegResult result) {
        if (!DualHedgeLegStateResolver.OPEN.equals(result.status())
            && !DualHedgeLegStateResolver.PARTIALLY_FILLED.equals(result.status())) {
            return;
        }
        ExchangeGateway.PositionSnapshot position = result.position();
        ExchangeGateway.OrderSnapshot order = result.order();
        if (position == null || order == null
            || order.executedQuantity() == null || order.executedQuantity().signum() <= 0
            || position.entryPrice() == null || position.entryPrice().signum() <= 0
            || position.quantity() == null || position.quantity().signum() == 0 || order.createTime() == null) {
            throw new IllegalStateException("双开腿已核实为 OPEN，但开仓价格/数量快照不完整，拒绝生成策略持仓状态");
        }
        QuantStrategyPositionState state = positionStateService.findByInstanceAndLeg(round.getInstanceId(), leg);
        QuantStrategyPositionState previousClosedState = null;
        if (state != null && "CLOSED".equalsIgnoreCase(state.getStatus())) {
            if (state.getId() == null || state.getVersion() == null
                || state.getPositionQty() == null || state.getPositionQty().signum() != 0
                || state.getPendingAction() != null || Boolean.TRUE.equals(state.getRecoveryRequired())
                || Boolean.TRUE.equals(state.getUnsafeRecovery())) {
                throw new IllegalStateException("上一持仓周期尚未完成平仓或保护清理，拒绝复用持仓腿状态");
            }
            previousClosedState = state;
            state = null;
        }
        QuantPosition localPosition = positionMapper.selectOne(new LambdaQueryWrapper<QuantPosition>()
            .eq(QuantPosition::getCredentialId, round.getCredentialId())
            .eq(QuantPosition::getSymbol, round.getSymbol())
            .eq(QuantPosition::getPositionSide, leg)
            .gt(QuantPosition::getQuantity, BigDecimal.ZERO)
            .last("LIMIT 1"));
        if (localPosition == null || localPosition.getId() == null
            || localPosition.getQuantity() == null
            || localPosition.getQuantity().compareTo(position.quantity().abs()) != 0
            || localPosition.getEntryPrice() == null
            || !matchesLedgerPrice(position.entryPrice(), localPosition.getEntryPrice())) {
            log.warn("双开腿本地持仓账本与交易所快照不一致，暂不创建新周期 hedgeRoundKey={} instanceId={} credentialId={} symbol={} leg={} exchangePositionQty={} localPositionId={} localPositionQty={} exchangeEntryPrice={} localEntryPrice={}",
                round.getHedgeRoundKey(), round.getInstanceId(), round.getCredentialId(), round.getSymbol(), leg,
                position.quantity().abs(), localPosition == null ? null : localPosition.getId(),
                localPosition == null ? null : localPosition.getQuantity(), position.entryPrice(),
                localPosition == null ? null : localPosition.getEntryPrice());
            throw new IllegalStateException("双开腿缺少与交易所快照匹配的本地持仓账本，等待持仓同步后再创建保护");
        }
        if (state != null && state.getPositionId() != null
            && !state.getPositionId().equals(localPosition.getId())) {
            throw new IllegalStateException("双开腿策略状态关联的本地持仓 ID 已变化，拒绝跨持仓周期认领");
        }
        if (state == null) {
            state = new QuantStrategyPositionState();
            state.setInstanceId(round.getInstanceId());
            state.setLegKey(leg);
            state.setStatus("OPEN");
            state.setPositionCycleKey(DualHedgePositionCycleKey.of(round.getHedgeRoundKey(), leg));
            state.setStrategyCycleKey(round.getHedgeRoundKey());
            state.setPositionId(localPosition.getId());
            state.setDirection(leg);
            state.setEntryPrice(position.entryPrice());
            state.setPositionQty(position.quantity().abs());
            state.setInitialPositionQty(order.executedQuantity());
            state.setInitialMargin(round.getTargetMarginPerLeg() != null && round.getTargetMarginPerLeg().signum() > 0
                ? round.getTargetMarginPerLeg() : position.margin());
            state.setEntryEquitySnapshot(round.getEntryEquitySnapshot());
            state.setRealizedPnl(BigDecimal.ZERO);
            state.setFrozenLeverage(position.leverage() == null ? round.getLeverage() : position.leverage());
            state.setStrategyParamsSnapshot(round.getStrategyParamsSnapshot());
            state.setTrailingArmed(false);
            state.setTrailingStopRoi(null);
            state.setExchangeProtectionReady(false);
            state.setOpenedAt(LocalDateTime.ofInstant(order.createTime(), ZoneId.of("Asia/Shanghai")));
        } else {
            String expectedPositionCycleKey = DualHedgePositionCycleKey.of(round.getHedgeRoundKey(), leg);
            if (!round.getHedgeRoundKey().equals(state.getStrategyCycleKey())
                || !leg.equals(state.getLegKey()) || !"OPEN".equalsIgnoreCase(state.getStatus())
                || state.getPositionCycleKey() != null && !expectedPositionCycleKey.equals(state.getPositionCycleKey())
                || state.getDirection() != null && !leg.equalsIgnoreCase(state.getDirection())
                || state.getEntryPrice() != null && !matchesLedgerPrice(position.entryPrice(), state.getEntryPrice())) {
                throw new IllegalStateException("双开持仓状态与已核实轮次/持仓周期冲突，拒绝覆盖: hedgeRoundKey="
                    + round.getHedgeRoundKey() + ", leg=" + leg
                    + ", expectedPositionCycleKey=" + expectedPositionCycleKey
                    + ", actualPositionCycleKey=" + state.getPositionCycleKey());
            }
            state.setStatus("OPEN");
            state.setPositionId(localPosition.getId());
            state.setDirection(leg);
            state.setPositionQty(position.quantity().abs());
            if (state.getInitialPositionQty() == null
                || order.executedQuantity().compareTo(state.getInitialPositionQty()) > 0) {
                state.setInitialPositionQty(order.executedQuantity());
            }
            if (state.getEntryPrice() == null) state.setEntryPrice(position.entryPrice());
            if (state.getInitialMargin() == null) state.setInitialMargin(
                round.getTargetMarginPerLeg() != null && round.getTargetMarginPerLeg().signum() > 0
                    ? round.getTargetMarginPerLeg() : position.margin());
            if (state.getEntryEquitySnapshot() == null) state.setEntryEquitySnapshot(round.getEntryEquitySnapshot());
            if (state.getFrozenLeverage() == null) state.setFrozenLeverage(position.leverage() == null ? round.getLeverage() : position.leverage());
            if (state.getPositionCycleKey() == null) state.setPositionCycleKey(expectedPositionCycleKey);
            if (state.getRealizedPnl() == null) state.setRealizedPnl(BigDecimal.ZERO);
            if (state.getStrategyParamsSnapshot() == null) state.setStrategyParamsSnapshot(round.getStrategyParamsSnapshot());
            if (state.getTrailingArmed() == null) state.setTrailingArmed(false);
            if (state.getExchangeProtectionReady() == null) state.setExchangeProtectionReady(false);
            if (state.getOpenedAt() == null) state.setOpenedAt(
                LocalDateTime.ofInstant(order.createTime(), ZoneId.of("Asia/Shanghai")));
        }
        ProtectionExecutionSummary protectionSummary = summarizeProtectionExecutions(round, leg, credential);
        if (!protectionSummary.complete()) {
            throw new IllegalStateException("双开腿保护单成交事实不完整，拒绝覆盖首次止盈状态");
        }
        if (protectionSummary.firstTakeProfitExecutedQuantity().signum() > 0) {
            BigDecimal localFirstTakeProfitExecuted = state.getFirstTakeProfitLocalExecutedQty() == null
                ? BigDecimal.ZERO : state.getFirstTakeProfitLocalExecutedQty();
            BigDecimal recoveredFirstTakeProfitExecuted = localFirstTakeProfitExecuted
                .add(protectionSummary.firstTakeProfitExecutedQuantity());
            if (state.getFirstTakeProfitExecutedQty() != null
                && state.getFirstTakeProfitExecutedQty().compareTo(recoveredFirstTakeProfitExecuted) > 0) {
                throw new IllegalStateException("双开首次止盈累计数量超过可核验成交事实，拒绝覆盖");
            }
            state.setFirstTakeProfitTriggered(true);
            state.setFirstTakeProfitExecutedQty(recoveredFirstTakeProfitExecuted);
        }
        if (state.getRecoveryRequired() == null) {
            state.setRecoveryRequired(true);
        }
        if (state.getUnsafeRecovery() == null) {
            state.setUnsafeRecovery(true);
        }
        if (previousClosedState == null && state.getId() == null) {
            positionStateService.insertNew(state);
        } else if (previousClosedState != null) {
            positionStateService.replaceClosedForNewCycle(previousClosedState, state);
        } else {
            positionStateService.save(state);
        }

        Long existingRoundPositionId = "LONG".equals(leg)
            ? round.getLongPositionId() : round.getShortPositionId();
        if (existingRoundPositionId != null && !existingRoundPositionId.equals(localPosition.getId())) {
            throw new IllegalStateException("双开轮次已关联不同的本地持仓 ID，拒绝覆盖: hedgeRoundKey="
                + round.getHedgeRoundKey() + ", leg=" + leg);
        }
        if ("LONG".equals(leg)) {
            round.setLongPositionId(localPosition.getId());
        } else {
            round.setShortPositionId(localPosition.getId());
        }
        roundService.save(round);
    }

    /**
     * Compare exchange prices at the precision persisted by the local ledger column.
     * Binance may return additional fractional digits that are rounded by DECIMAL storage.
     */
    static boolean matchesLedgerPrice(BigDecimal exchangePrice, BigDecimal ledgerPrice) {
        return exchangePrice != null && ledgerPrice != null
            && exchangePrice.setScale(ledgerPrice.scale(), java.math.RoundingMode.HALF_UP).compareTo(ledgerPrice) == 0;
    }

    private void requireStrategyOwnership(QuantStrategyHedgeRound round, QuantOrder order) {
        if (order == null || order.getId() == null) {
            throw new IllegalStateException("交易所订单已核实，但本地订单账本未返回可更新记录");
        }
        if (order.getStrategyId() == null || order.getStrategyInstanceId() == null) {
            order.setStrategyId(round.getStrategyId());
            order.setStrategyInstanceId(round.getInstanceId());
            if (orderMapper.mergeExchangeFactIfMonotonic(order) != 1) {
                throw new IllegalStateException("双开订单归属补齐失败，拒绝覆盖本地订单事实");
            }
        }
        if (!round.getStrategyId().equals(order.getStrategyId())
            || !round.getInstanceId().equals(order.getStrategyInstanceId())) {
            throw new IllegalStateException("交易所订单已核实，但本地订单策略归属与双开轮次不一致");
        }
    }

    private boolean claimTradeFactRecovery(String key) {
        long now = System.nanoTime();
        Long previous = tradeFactRecoveryAttemptAt.putIfAbsent(key, now);
        if (previous == null) {
            return true;
        }
        return now - previous >= TRADE_FACT_RECOVERY_RETRY_NANOS
            && tradeFactRecoveryAttemptAt.replace(key, previous, now);
    }

    private boolean hasConflictingTradeFacts(QuantStrategyHedgeRound round, String leg,
                                             ExchangeGateway.OrderSnapshot order) {
        List<QuantTrade> trades = tradeMapper.selectList(new LambdaQueryWrapper<QuantTrade>()
            .eq(QuantTrade::getCredentialId, round.getCredentialId())
            .eq(QuantTrade::getExchangeOrderId, order.orderId()));
        BigDecimal recordedQuantity = BigDecimal.ZERO;
        for (QuantTrade trade : trades) {
            if (!round.getSymbol().equalsIgnoreCase(trade.getSymbol())
                || trade.getPositionSide() != null && !leg.equalsIgnoreCase(trade.getPositionSide())
                || trade.getSide() != null && !("LONG".equals(leg) ? "BUY" : "SELL").equalsIgnoreCase(trade.getSide())) {
                return true;
            }
            if (trade.getQuantity() != null && trade.getQuantity().signum() > 0) {
                recordedQuantity = recordedQuantity.add(trade.getQuantity());
            }
        }
        return order.executedQuantity() != null && recordedQuantity.compareTo(order.executedQuantity()) > 0;
    }

    private boolean hasCompleteTradeFacts(QuantStrategyHedgeRound round, String leg,
                                          ExchangeGateway.OrderSnapshot order) {
        List<QuantTrade> trades = tradeMapper.selectList(new LambdaQueryWrapper<QuantTrade>()
            .eq(QuantTrade::getCredentialId, round.getCredentialId())
            .eq(QuantTrade::getExchangeOrderId, order.orderId()));
        if (trades.isEmpty()) {
            log.warn("双开订单缺少本地成交明细，暂不确认保护安装 hedgeRoundKey={} symbol={} leg={} exchangeOrderId={} executedQuantity={}",
                round.getHedgeRoundKey(), round.getSymbol(), leg, order.orderId(), order.executedQuantity());
            return false;
        }
        BigDecimal recordedQuantity = BigDecimal.ZERO;
        Set<Long> tradeIds = new java.util.HashSet<>();
        for (QuantTrade trade : trades) {
            String invalidField = null;
            if (!round.getSymbol().equalsIgnoreCase(trade.getSymbol())) invalidField = "symbol";
            else if (!leg.equalsIgnoreCase(trade.getPositionSide())) invalidField = "positionSide";
            else if (!("LONG".equals(leg) ? "BUY" : "SELL").equalsIgnoreCase(trade.getSide())) invalidField = "side";
            else if (trade.getExchangeTradeId() == null || !tradeIds.add(trade.getExchangeTradeId())) invalidField = "exchangeTradeId";
            else if (trade.getQuantity() == null || trade.getQuantity().signum() <= 0) invalidField = "quantity";
            else if (trade.getPrice() == null || trade.getPrice().signum() <= 0) invalidField = "price";
            else if (trade.getTradeTime() == null) invalidField = "tradeTime";
            else if (trade.getCommission() == null) invalidField = "commission";
            else if (trade.getCommissionAsset() == null || trade.getCommissionAsset().isBlank()) invalidField = "commissionAsset";
            else if (trade.getRealizedPnl() == null) invalidField = "realizedPnl";
            if (invalidField != null) {
                log.warn("双开订单成交明细字段不完整 hedgeRoundKey={} symbol={} leg={} exchangeOrderId={} tradeId={} invalidField={}",
                    round.getHedgeRoundKey(), round.getSymbol(), leg, order.orderId(),
                    trade.getExchangeTradeId(), invalidField);
                return false;
            }
            recordedQuantity = recordedQuantity.add(trade.getQuantity());
        }
        if (order.executedQuantity() == null || recordedQuantity.compareTo(order.executedQuantity()) != 0) {
            log.warn("双开订单成交数量汇总不一致 hedgeRoundKey={} symbol={} leg={} exchangeOrderId={} executedQuantity={} recordedTradeQuantity={} tradeCount={}",
                round.getHedgeRoundKey(), round.getSymbol(), leg, order.orderId(), order.executedQuantity(),
                recordedQuantity, trades.size());
            return false;
        }
        return true;
    }

    private QuantOrder findLocalOrder(QuantStrategyHedgeRound round, String clientOrderId, Long exchangeOrderId) {
        LambdaQueryWrapper<QuantOrder> query = new LambdaQueryWrapper<QuantOrder>()
            .eq(QuantOrder::getCredentialId, round.getCredentialId())
            .eq(QuantOrder::getSymbol, round.getSymbol());
        if (exchangeOrderId != null && clientOrderId != null) {
            query.and(wrapper -> wrapper.eq(QuantOrder::getExchangeOrderId, exchangeOrderId)
                .or().eq(QuantOrder::getClientOrderId, clientOrderId));
        } else if (exchangeOrderId != null) {
            query.eq(QuantOrder::getExchangeOrderId, exchangeOrderId);
        } else if (clientOrderId != null && !clientOrderId.isBlank()) {
            query.eq(QuantOrder::getClientOrderId, clientOrderId);
        } else {
            return null;
        }
        List<QuantOrder> matches = orderMapper.selectList(query);
        if (matches.size() > 1) {
            throw new IllegalStateException("双开腿关联到多条本地订单，标记冲突并停止恢复");
        }
        return matches.isEmpty() ? null : matches.getFirst();
    }

    static BigDecimal entryPriceGapPercent(ExchangeGateway.PositionSnapshot longPosition,
                                            ExchangeGateway.PositionSnapshot shortPosition) {
        if (longPosition == null || shortPosition == null
            || longPosition.entryPrice() == null || longPosition.entryPrice().signum() <= 0
            || shortPosition.entryPrice() == null || shortPosition.entryPrice().signum() <= 0) {
            return null;
        }
        BigDecimal averagePrice = longPosition.entryPrice().add(shortPosition.entryPrice())
            .divide(new BigDecimal("2"), 16, java.math.RoundingMode.HALF_UP);
        return longPosition.entryPrice().subtract(shortPosition.entryPrice()).abs()
            .multiply(new BigDecimal("100"))
            .divide(averagePrice, 8, java.math.RoundingMode.HALF_UP);
    }

    private static void validatePositions(List<ExchangeGateway.PositionSnapshot> positions, String symbol) {
        for (ExchangeGateway.PositionSnapshot position : positions) {
            if (position == null || position.symbol() == null || position.side() == null || position.quantity() == null
                || !("LONG".equalsIgnoreCase(position.side()) || "SHORT".equalsIgnoreCase(position.side())
                    || "BOTH".equalsIgnoreCase(position.side()))) {
                throw new IllegalStateException("交易所持仓快照字段不完整，暂停双开订单恢复");
            }
            if (symbol.equalsIgnoreCase(position.symbol()) && position.quantity().signum() != 0
                && !"BOTH".equalsIgnoreCase(position.side()) && position.updateTime() == null) {
                throw new IllegalStateException("交易所持仓缺少更新时间，不能确认双开腿状态");
            }
        }
    }

    private static void applyLeg(QuantStrategyHedgeRound round, String leg, LegResult result) {
        String status = switch (result.status()) {
            case DualHedgeLegStateResolver.NOT_DISPATCHED -> StrategyHedgeRoundService.LEG_NOT_STARTED;
            case DualHedgeLegStateResolver.DISPATCHING -> StrategyHedgeRoundService.LEG_DISPATCHING;
            case DualHedgeLegStateResolver.ACCEPTED -> StrategyHedgeRoundService.LEG_ACCEPTED;
            case DualHedgeLegStateResolver.UNKNOWN, DualHedgeLegStateResolver.FILLED_POSITION_UNVERIFIED,
                DualHedgeLegStateResolver.CONFLICT -> result.status();
            case DualHedgeLegStateResolver.PARTIALLY_FILLED -> StrategyHedgeRoundService.LEG_PARTIALLY_FILLED;
            case DualHedgeLegStateResolver.OPEN -> StrategyHedgeRoundService.LEG_OPEN;
            case DualHedgeLegStateResolver.CLOSED -> StrategyHedgeRoundService.LEG_CLOSED;
            case DualHedgeLegStateResolver.REJECTED, DualHedgeLegStateResolver.CANCELED -> result.status();
            default -> throw new IllegalStateException("未知双开腿恢复状态: " + result.status());
        };
        if ("LONG".equals(leg)) {
            round.setLongLegStatus(status);
            if (result.orderId() != null) {
                round.setLongOrderId(result.orderId());
            }
            if (result.clientOrderId() != null) {
                round.setLongClientOrderId(result.clientOrderId());
            }
        } else {
            round.setShortLegStatus(status);
            if (result.orderId() != null) {
                round.setShortOrderId(result.orderId());
            }
            if (result.clientOrderId() != null) {
                round.setShortClientOrderId(result.clientOrderId());
            }
        }
    }

    static void updateRoundStatus(QuantStrategyHedgeRound round, String longStatus, String shortStatus) {
        if (DualHedgeLegStateResolver.CLOSED.equals(longStatus)
            && DualHedgeLegStateResolver.CLOSED.equals(shortStatus)) {
            round.setStatus(StrategyHedgeRoundService.STATUS_CLOSED);
            return;
        }
        if (StrategyHedgeRoundService.STATUS_CLOSING.equals(round.getStatus())) {
            return;
        }
        Set<String> noExposureTerminalStatuses = Set.of(
            DualHedgeLegStateResolver.NOT_DISPATCHED,
            DualHedgeLegStateResolver.REJECTED,
            DualHedgeLegStateResolver.CANCELED);
        if (noExposureTerminalStatuses.contains(longStatus)
            && noExposureTerminalStatuses.contains(shortStatus)) {
            round.setStatus(StrategyHedgeRoundService.STATUS_ABORTED);
            return;
        }
        if (DualHedgeLegStateResolver.OPEN.equals(longStatus) && DualHedgeLegStateResolver.OPEN.equals(shortStatus)) {
            round.setStatus(StrategyHedgeRoundService.STATUS_OPEN);
            return;
        }
        if (DualHedgeLegStateResolver.CLOSED.equals(longStatus)
            || DualHedgeLegStateResolver.CLOSED.equals(shortStatus)) {
            round.setStatus(StrategyHedgeRoundService.STATUS_CLOSING);
            return;
        }
        if (DualHedgeLegStateResolver.CONFLICT.equals(longStatus) || DualHedgeLegStateResolver.CONFLICT.equals(shortStatus)
            || DualHedgeLegStateResolver.UNKNOWN.equals(longStatus) || DualHedgeLegStateResolver.UNKNOWN.equals(shortStatus)
            || DualHedgeLegStateResolver.FILLED_POSITION_UNVERIFIED.equals(longStatus)
            || DualHedgeLegStateResolver.FILLED_POSITION_UNVERIFIED.equals(shortStatus)
            || DualHedgeLegStateResolver.PARTIALLY_FILLED.equals(longStatus)
            || DualHedgeLegStateResolver.PARTIALLY_FILLED.equals(shortStatus)
            || DualHedgeLegStateResolver.OPEN.equals(longStatus) || DualHedgeLegStateResolver.OPEN.equals(shortStatus)
            || DualHedgeLegStateResolver.REJECTED.equals(longStatus) || DualHedgeLegStateResolver.REJECTED.equals(shortStatus)
            || DualHedgeLegStateResolver.CANCELED.equals(longStatus) || DualHedgeLegStateResolver.CANCELED.equals(shortStatus)) {
            round.setStatus(StrategyHedgeRoundService.STATUS_DEGRADED);
            return;
        }
    }

    private static String idempotencyKeyFor(QuantStrategyHedgeRound round, String leg) {
        return round.getHedgeRoundKey() + ":" + leg + ":OPEN";
    }

    public record RecoveryResult(String longLegStatus, String shortLegStatus, String roundStatus,
                                 boolean longExchangeOrderFound, boolean shortExchangeOrderFound) {
    }

    private record ProtectionExecutionSummary(boolean complete, BigDecimal totalExecutedQuantity,
                                               BigDecimal firstTakeProfitExecutedQuantity,
                                               BigDecimal hardStopExecutedQuantity) {
    }

    private record LegResult(String status, Long orderId, String clientOrderId,
                             boolean exchangeOrderFound, ExchangeGateway.OrderSnapshot order,
                             ExchangeGateway.PositionSnapshot position) {
    }
}
