package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.account.domain.QuantTrade;
import org.dromara.quant.account.mapper.QuantTradeMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.mapper.StrategyFillJournalMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.Objects;

/**
 * Stores original exchange fills independently from strategy attribution and retries only exact-order matches.
 */
@Service
@RequiredArgsConstructor
public class StrategyFillJournalService {
    private static final int RETRY_BATCH_SIZE = 100;
    private static final int MAX_REASON_LENGTH = 500;
    private static final String ATTRIBUTED = "ATTRIBUTED";
    private static final String WAITING_ORDER = "WAITING_ORDER";
    private static final String PENDING_FACTS = "PENDING_FACTS";
    private static final String CONFLICT = "CONFLICT";

    private final StrategyFillJournalMapper journal;
    private final StrategyFillAllocationService allocations;
    private final QuantOrderMapper orders;
    private final QuantTradeMapper trades;

    /** Persist the immutable exchange fact, then atomically complete all three attribution ledgers. */
    @Transactional(rollbackFor = Exception.class)
    public String attribute(ExchangeGateway.TradeSnapshot fill, QuantOrder order, Long credentialId) {
        StrategyFillJournalRecord record = capture(fill, credentialId);
        if (record.getAttributionStatus() != null && CONFLICT.equals(record.getAttributionStatus())) {
            return CONFLICT;
        }
        if ("EXTERNAL_CLOSE".equals(record.getAttributionStatus())) {
            if (order != null && (order.getStrategyId() != null || order.getStrategyInstanceId() != null)) {
                return updateStatus(record, CONFLICT, "External manual close later claimed by strategy");
            }
            return "EXTERNAL_CLOSE";
        }
        if (order == null || order.getStrategyId() == null || order.getStrategyInstanceId() == null) {
            // A capture-only pass must not regress a previously attributed raw fill.
            if (ATTRIBUTED.equals(record.getAttributionStatus())) {
                return ATTRIBUTED;
            }
            return updateStatus(record, WAITING_ORDER, "未找到具有明确策略实例归属的本地订单");
        }
        QuantTrade trade = trades.selectOne(new LambdaQueryWrapper<QuantTrade>()
            .eq(QuantTrade::getCredentialId, credentialId)
            .eq(QuantTrade::getSymbol, record.getSymbol())
            .eq(QuantTrade::getExchangeTradeId, record.getExchangeTradeId()));
        if (trade != null && !mainTradeFactsMatch(trade, record)) {
            return updateStatus(record, CONFLICT, "主成交账本与原始成交事实不一致，禁止写入策略分配");
        }
        if (trade != null && (trade.getStrategyId() != null || trade.getStrategyInstanceId() != null)
            && (!Objects.equals(trade.getStrategyId(), order.getStrategyId())
                || !Objects.equals(trade.getStrategyInstanceId(), order.getStrategyInstanceId()))) {
            return updateStatus(record, CONFLICT, "主成交账本已有不同或不完整的策略归属，禁止覆盖");
        }
        try {
            allocations.allocate(fill, order, credentialId);
        } catch (StrategyFillConflictException conflict) {
            String message = safeReason(conflict.getMessage());
            if (message == null) {
                message = "成交事实或策略订单意图冲突，需要人工核验";
            }
            return updateStatus(record, CONFLICT, message);
        } catch (IllegalStateException incomplete) {
            String message = safeReason(incomplete.getMessage());
            if (message == null) {
                message = "成交归属事实尚不完整";
            }
            return updateStatus(record, PENDING_FACTS, message);
        }
        if (trade != null && trade.getStrategyId() == null) {
            int updated = trades.update(null, new LambdaUpdateWrapper<QuantTrade>()
                .eq(QuantTrade::getCredentialId, credentialId)
                .eq(QuantTrade::getSymbol, record.getSymbol())
                .eq(QuantTrade::getExchangeTradeId, record.getExchangeTradeId())
                .isNull(QuantTrade::getStrategyId)
                .isNull(QuantTrade::getStrategyInstanceId)
                .set(QuantTrade::getStrategyId, order.getStrategyId())
                .set(QuantTrade::getStrategyInstanceId, order.getStrategyInstanceId()));
            if (updated != 1) {
                QuantTrade current = trades.selectOne(new LambdaQueryWrapper<QuantTrade>()
                    .eq(QuantTrade::getCredentialId, credentialId)
                    .eq(QuantTrade::getSymbol, record.getSymbol())
                    .eq(QuantTrade::getExchangeTradeId, record.getExchangeTradeId()));
                if (current == null || !Objects.equals(current.getStrategyId(), order.getStrategyId())
                    || !Objects.equals(current.getStrategyInstanceId(), order.getStrategyInstanceId())) {
                    throw new IllegalStateException("策略成交分配已写入，但主成交账本归属 CAS 回填失败");
                }
            }
        }
        return updateStatus(record, ATTRIBUTED, null);
    }

    /**
     * Enrich and retry only a previously captured fill. This avoids creating raw-journal
     * rows for every complete TESTNET fill while allowing a later complete replay to
     * resolve an earlier incomplete observation.
     */
    @Transactional(rollbackFor = Exception.class)
    public String attributeIfPresent(ExchangeGateway.TradeSnapshot fill, QuantOrder order, Long credentialId) {
        if (fill == null || fill.symbol() == null || fill.symbol().isBlank() || fill.tradeId() == null || fill.tradeId() <= 0
            || credentialId == null || credentialId <= 0) {
            throw new IllegalArgumentException("Valid exchange fill identity required");
        }
        // TESTNET/PAPER must persist the first immutable exchange fill too. A missing raw row
        // is not evidence that the fill is irrelevant; capture it and leave unresolved ownership
        // in WAITING_ORDER/PENDING_FACTS until an exact strategy intent becomes available.
        return attribute(fill, order, credentialId);
    }

    /**
     * Persist a cross-ledger conflict without rewriting the first exchange fact.
     * Callers must not throw afterward if this quarantine is to commit.
     */
    public void quarantineConflict(Long credentialId, String symbol, Long tradeId, String reason) {
        if (credentialId == null || credentialId <= 0 || symbol == null || symbol.isBlank() || tradeId == null || tradeId <= 0) {
            throw new IllegalArgumentException("Valid raw fill identity required for conflict quarantine");
        }
        StrategyFillJournalRecord record = journal.selectByKey(credentialId, symbol.trim().toUpperCase(Locale.ROOT), tradeId);
        if (record == null) {
            throw new IllegalStateException("Cannot quarantine a fill conflict without its persisted raw exchange fact");
        }
        updateStatus(record, CONFLICT, reason == null || reason.isBlank() ? "跨账本成交事实冲突，需要人工核验" : reason);
    }

    /** Retry durable unresolved fills after their exact local order may have become available. */
    @Transactional(rollbackFor = Exception.class)
    public int retryPending(Long credentialId) {
        return retryPendingWithChanges(credentialId).attributedCount();
    }

    /**
     * Retry pending fills and return the exact symbols whose projection source facts changed.
     * Callers must persist the dirty markers in the same transaction as this method.
     */
    @Transactional(rollbackFor = Exception.class)
    public RetryResult retryPendingWithChanges(Long credentialId) {
        List<StrategyFillJournalRecord> pending = journal.selectPending(credentialId, RETRY_BATCH_SIZE);
        int attributed = 0;
        Set<String> dirtySymbols = new LinkedHashSet<>();
        for (StrategyFillJournalRecord record : pending) {
            QuantOrder order = record.getExchangeOrderId() == null ? null : orders.selectOne(new LambdaQueryWrapper<QuantOrder>().eq(QuantOrder::getCredentialId, credentialId)
                .eq(QuantOrder::getSymbol, record.getSymbol()).eq(QuantOrder::getExchangeOrderId, record.getExchangeOrderId()));
            if (order == null || order.getStrategyId() == null || order.getStrategyInstanceId() == null) {
                String status = attribute(toSnapshot(record), order, credentialId);
                StrategyFillJournalRecord current = journal.selectByKey(credentialId, record.getSymbol(), record.getExchangeTradeId());
                if (CONFLICT.equals(status) || projectionFactsChanged(record, current)) {
                    dirtySymbols.add(record.getSymbol());
                }
                continue;
            }
            QuantTrade trade = trades.selectOne(new LambdaQueryWrapper<QuantTrade>().eq(QuantTrade::getCredentialId, credentialId)
                .eq(QuantTrade::getSymbol, record.getSymbol()).eq(QuantTrade::getExchangeTradeId, record.getExchangeTradeId()));
            if (trade == null) {
                continue;
            }
            if (!mainTradeFactsMatch(trade, record)) {
                updateStatus(record, CONFLICT, "主成交账本与待归属原始成交事实不一致，禁止补写策略归属");
                dirtySymbols.add(record.getSymbol());
                continue;
            }
            if ((trade.getStrategyId() != null || trade.getStrategyInstanceId() != null)
                && (!Objects.equals(trade.getStrategyId(), order.getStrategyId())
                    || !Objects.equals(trade.getStrategyInstanceId(), order.getStrategyInstanceId()))) {
                updateStatus(record, CONFLICT, "主成交账本已有不同或不完整的策略归属，禁止覆盖");
                dirtySymbols.add(record.getSymbol());
                continue;
            }
            String status = attribute(toSnapshot(record), order, credentialId);
            if (ATTRIBUTED.equals(status)) {
                // attribute() commits allocation, main-ledger ownership and journal status atomically.
                attributed++;
                dirtySymbols.add(record.getSymbol());
            } else if (CONFLICT.equals(status)) {
                dirtySymbols.add(record.getSymbol());
            } else {
                StrategyFillJournalRecord current = journal.selectByKey(credentialId, record.getSymbol(), record.getExchangeTradeId());
                if (projectionFactsChanged(record, current)) {
                    dirtySymbols.add(record.getSymbol());
                }
            }
        }
        return new RetryResult(attributed, Set.copyOf(dirtySymbols));
    }

    private static boolean projectionFactsChanged(StrategyFillJournalRecord before, StrategyFillJournalRecord after) {
        return after != null && (!Objects.equals(before.getPositionSide(), after.getPositionSide())
            || !Objects.equals(before.getCommission(), after.getCommission())
            || !Objects.equals(before.getCommissionAsset(), after.getCommissionAsset())
            || !Objects.equals(before.getRealizedPnl(), after.getRealizedPnl()));
    }

    public record RetryResult(int attributedCount, Set<String> dirtySymbols) {
    }

    private static boolean mainTradeFactsMatch(QuantTrade trade, StrategyFillJournalRecord record) {
        if (!Objects.equals(trade.getCredentialId(), record.getCredentialId())
            || !Objects.equals(trade.getExchangeTradeId(), record.getExchangeTradeId())
            || !Objects.equals(trade.getExchangeOrderId(), record.getExchangeOrderId())
            || !equalText(trade.getSymbol(), record.getSymbol())
            || !equalText(trade.getSide(), record.getSide())
            || !equalText(trade.getPositionSide(), record.getPositionSide())
            || !equalDecimal(trade.getQuantity(), record.getQuantity())
            || !equalDecimal(trade.getPrice(), record.getPrice())
            || !equalDecimal(trade.getCommission(), record.getCommission())
            || !equalText(trade.getCommissionAsset(), record.getCommissionAsset())
            || !equalDecimal(trade.getRealizedPnl(), record.getRealizedPnl())
            || trade.getTradeTime() == null || record.getTradeTime() == null) {
            return false;
        }
        LocalDateTime persistedTime = record.getTradeTime().truncatedTo(ChronoUnit.SECONDS);
        if (record.getTradeTime().getNano() >= 500_000_000) {
            persistedTime = persistedTime.plusSeconds(1);
        }
        return trade.getTradeTime().truncatedTo(ChronoUnit.SECONDS).equals(persistedTime);
    }

    private static boolean equalText(String left, String right) {
        return left == null || right == null ? left == null && right == null : left.equalsIgnoreCase(right);
    }

    /** List persisted fills that still need attribution review. */
    public List<UnresolvedFill> unresolved(Long credentialId, String symbol, int limit) {
        if (credentialId == null || credentialId <= 0) {
            throw new IllegalArgumentException("缺少有效的量化凭证 ID");
        }
        String normalizedSymbol = symbol == null || symbol.isBlank() ? null : symbol.trim().toUpperCase(Locale.ROOT);
        if (normalizedSymbol != null && !normalizedSymbol.matches("[A-Z0-9]{2,32}")) {
            throw new IllegalArgumentException("交易对格式无效");
        }
        int boundedLimit = Math.max(1, Math.min(200, limit));
        return journal.selectUnresolved(credentialId, normalizedSymbol, boundedLimit).stream().map(StrategyFillJournalService::toUnresolved).toList();
    }

    /** Number of persisted exchange fills that are not yet safely attributed. */
    public long countUnresolved(Long credentialId) {
        return journal.countUnresolved(credentialId);
    }

    /** Count unresolved raw fills in one account-symbol scope without loading or mutating journal rows. */
    public long countUnresolved(Long credentialId, String symbol) {
        if (credentialId == null || credentialId <= 0 || symbol == null || symbol.isBlank()) {
            throw new IllegalArgumentException("统计未归属成交必须指定有效账户和交易对");
        }
        return journal.countUnresolvedBySymbol(credentialId, symbol.trim().toUpperCase(Locale.ROOT));
    }

    /** Only identify a former venue-protection child; never rewrite or dismiss raw facts here. */
    public Long findPendingPriorProtectionChild(Long credentialId, String symbol, Long strategyId,
            Long instanceId, Long positionId, String cycle, String leg, LocalDateTime cycleStart,
            Long closeOrderId, LocalDateTime closeCreatedAt, Long currentRoundId, LocalDateTime currentSignalAt) {
        if (cycleStart == null || closeCreatedAt == null || !cycleStart.isBefore(closeCreatedAt)) {
            return null;
        }
        var ids = journal.findPendingPriorProtectionChildren(credentialId, symbol, strategyId, instanceId,
            positionId, cycle, leg, "SHORT".equals(leg) ? "BUY" : "SELL", cycleStart, closeOrderId, closeCreatedAt,
            currentRoundId, currentSignalAt);
        return ids != null && ids.size() == 1 ? ids.getFirst() : null;
    }

    public StrategyFillJournalRecord firstUnresolvedForHedgeClose(Long credentialId, String symbol, String leg,
            LocalDateTime cycleStart, Long orderId) {
        return cycleStart == null ? null : journal.findFirstUnresolvedForHedgeClose(credentialId, symbol, leg, cycleStart, orderId);
    }

    /** Count unresolved facts that could still affect the hedge leg being settled. */
    public long countUnresolvedForHedgeClose(Long credentialId, String symbol, String legKey,
                                             LocalDateTime cycleNotBefore, Long orderId) {
        if (cycleNotBefore == null) {
            return countUnresolved(credentialId, symbol);
        }
        if (credentialId == null || credentialId <= 0 || symbol == null || symbol.isBlank()
            || !"LONG".equals(legKey) && !"SHORT".equals(legKey) || orderId == null || orderId <= 0) {
            throw new IllegalArgumentException("统计双向平仓待归属成交缺少账户、交易对、腿或订单身份");
        }
        return journal.countUnresolvedForHedgeClose(credentialId, symbol.trim().toUpperCase(Locale.ROOT),
            legKey, cycleNotBefore, orderId);
    }

    private StrategyFillJournalRecord capture(ExchangeGateway.TradeSnapshot fill, Long credentialId) {
        if (fill == null || credentialId == null || credentialId <= 0 || fill.symbol() == null || fill.symbol().isBlank() || fill.tradeId() == null || fill.tradeId() <= 0) {
            throw new IllegalStateException("缺少账户、交易对或交易所成交 ID，无法持久化原始成交");
        }
        String symbol = fill.symbol().trim().toUpperCase(Locale.ROOT);
        StrategyFillJournalRecord existing = journal.selectByKey(credentialId, symbol, fill.tradeId());
        if (existing != null) {
            return enrichExisting(existing, fill, credentialId, symbol);
        }
        StrategyFillJournalRecord record = fromSnapshot(fill, credentialId, symbol);
        record.setId(IdWorker.getId());
        try {
            if (journal.insertRaw(record) != 1) {
                throw new IllegalStateException("Binance 原始成交事实未写入成交账本");
            }
            record.setAttributionStatus("CAPTURED");
            return record;
        } catch (DuplicateKeyException race) {
            existing = journal.selectByKeyForUpdate(credentialId, symbol, fill.tradeId());
            if (existing == null) {
                throw race;
            }
            return enrichExisting(existing, fill, credentialId, symbol);
        }
    }

    /**
     * Fill only previously unknown raw facts and re-read after the guarded update.
     * The same path is used for an ordinary replay and a duplicate-insert race.
     */
    private StrategyFillJournalRecord enrichExisting(StrategyFillJournalRecord existing, ExchangeGateway.TradeSnapshot fill,
                                                      Long credentialId, String symbol) {
        List<String> conflicts = conflictingFields(existing, fill, credentialId, symbol);
        if (!conflicts.isEmpty()) {
            updateStatus(existing, CONFLICT, "同一成交 ID 对应的 Binance 原始成交字段发生冲突，保留首次事实; conflictingFields=" + String.join(",", conflicts));
            existing.setAttributionStatus(CONFLICT);
            return existing;
        }
        if (!hasMissingFacts(existing, fill)) {
            return existing;
        }
        StrategyFillJournalRecord incoming = fromSnapshot(fill, credentialId, symbol);
        incoming.setId(existing.getId());
        journal.enrichMissingFacts(incoming);
        existing = journal.selectByKeyForUpdate(credentialId, symbol, fill.tradeId());
        if (existing == null) {
            throw new IllegalStateException("成交原始事实在补齐期间消失，等待重新对账");
        }
        conflicts = conflictingFields(existing, fill, credentialId, symbol);
        if (!conflicts.isEmpty()) {
            updateStatus(existing, CONFLICT, "同一成交 ID 对应的 Binance 原始成交字段发生冲突，保留首次事实; conflictingFields=" + String.join(",", conflicts));
            existing.setAttributionStatus(CONFLICT);
        }
        return existing;
    }

    private static boolean hasMissingFacts(StrategyFillJournalRecord record, ExchangeGateway.TradeSnapshot fill) {
        return record.getExchangeOrderId() == null && fill.orderId() != null
            || record.getSide() == null && fill.side() != null
            || record.getPositionSide() == null && fill.positionSide() != null
            || record.getQuantity() == null && fill.quantity() != null
            || record.getPrice() == null && fill.price() != null
            || record.getCommission() == null && fill.commission() != null
            || record.getCommissionAsset() == null && fill.commissionAsset() != null
            || record.getRealizedPnl() == null && fill.realizedPnl() != null
            || record.getTradeTime() == null && fill.time() != null;
    }

    private String updateStatus(StrategyFillJournalRecord record, String status, String reason) {
        String normalizedReason = safeReason(reason);
        if (Objects.equals(record.getAttributionStatus(), status) && Objects.equals(record.getStatusReason(), normalizedReason) && ATTRIBUTED.equals(status)) {
            return status;
        }
        if (journal.updateStatus(record.getId(), status, normalizedReason) != 1) {
            throw new IllegalStateException("Binance 成交归属处理状态未能持久化");
        }
        record.setAttributionStatus(status);
        record.setStatusReason(normalizedReason);
        return status;
    }

    private static List<String> conflictingFields(StrategyFillJournalRecord record, ExchangeGateway.TradeSnapshot fill, Long credentialId, String symbol) {
        List<String> conflicts = new ArrayList<>();
        if (!Objects.equals(record.getCredentialId(), credentialId)) conflicts.add("credentialId");
        if (!symbol.equalsIgnoreCase(record.getSymbol())) conflicts.add("symbol");
        if (!Objects.equals(record.getExchangeTradeId(), fill.tradeId())) conflicts.add("exchangeTradeId");
        if (bothKnown(record.getExchangeOrderId(), fill.orderId()) && !Objects.equals(record.getExchangeOrderId(), fill.orderId())) conflicts.add("exchangeOrderId");
        if (bothKnown(record.getSide(), fill.side()) && !equalText(record.getSide(), fill.side(), true)) conflicts.add("side");
        if (bothKnown(record.getPositionSide(), fill.positionSide()) && !equalText(record.getPositionSide(), fill.positionSide(), true)) conflicts.add("positionSide");
        if (bothKnown(record.getQuantity(), fill.quantity()) && !equalDecimal(record.getQuantity(), fill.quantity())) conflicts.add("quantity");
        if (bothKnown(record.getPrice(), fill.price()) && !equalDecimal(record.getPrice(), fill.price())) conflicts.add("price");
        if (bothKnown(record.getCommission(), fill.commission()) && !equalDecimal(record.getCommission(), fill.commission())) conflicts.add("commission");
        if (bothKnown(record.getCommissionAsset(), fill.commissionAsset()) && !equalText(record.getCommissionAsset(), fill.commissionAsset(), true)) conflicts.add("commissionAsset");
        if (bothKnown(record.getRealizedPnl(), fill.realizedPnl()) && !equalDecimal(record.getRealizedPnl(), fill.realizedPnl())) conflicts.add("realizedPnl");
        if (record.getTradeTime() != null && fill.time() != null && !equalTime(record.getTradeTime(), fill.time())) conflicts.add("tradeTime");
        return conflicts;
    }

    private static boolean bothKnown(Object left, Object right) {
        return left != null && right != null;
    }

    private static boolean equalText(String left, String right, boolean ignoreCase) {
        return left == null || right == null ? left == null && right == null : ignoreCase ? left.equalsIgnoreCase(right) : left.equals(right);
    }

    private static boolean equalDecimal(BigDecimal left, BigDecimal right) {
        return left == null || right == null ? left == null && right == null : left.compareTo(right) == 0;
    }

    private static boolean equalTime(LocalDateTime stored, Instant incoming) {
        if (stored == null || incoming == null) {
            return stored == null && incoming == null;
        }
        return stored.truncatedTo(ChronoUnit.MILLIS).equals(LocalDateTime.ofInstant(incoming, ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS));
    }

    private static StrategyFillJournalRecord fromSnapshot(ExchangeGateway.TradeSnapshot fill, Long credentialId, String symbol) {
        StrategyFillJournalRecord record = new StrategyFillJournalRecord();
        record.setCredentialId(credentialId);
        record.setSymbol(symbol);
        record.setExchangeTradeId(fill.tradeId());
        record.setExchangeOrderId(fill.orderId());
        record.setSide(fill.side() == null ? null : fill.side().toUpperCase(Locale.ROOT));
        record.setPositionSide(fill.positionSide() == null ? null : fill.positionSide().toUpperCase(Locale.ROOT));
        record.setQuantity(fill.quantity());
        record.setPrice(fill.price());
        record.setCommission(fill.commission());
        record.setCommissionAsset(fill.commissionAsset() == null ? null : fill.commissionAsset().toUpperCase(Locale.ROOT));
        record.setRealizedPnl(fill.realizedPnl());
        record.setTradeTime(fill.time() == null ? null : LocalDateTime.ofInstant(fill.time(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS));
        return record;
    }

    private static ExchangeGateway.TradeSnapshot toSnapshot(StrategyFillJournalRecord record) {
        Instant time = record.getTradeTime() == null ? null : record.getTradeTime().toInstant(ZoneOffset.UTC);
        return new ExchangeGateway.TradeSnapshot(record.getSymbol(), record.getExchangeTradeId(), record.getExchangeOrderId(), record.getSide(), record.getQuantity(),
            record.getPrice(), record.getCommission(), record.getRealizedPnl(), time, record.getCommissionAsset(), record.getPositionSide());
    }

    private static UnresolvedFill toUnresolved(StrategyFillJournalRecord record) {
        return new UnresolvedFill(record.getCredentialId().toString(), record.getSymbol(), record.getExchangeTradeId().toString(),
            record.getExchangeOrderId() == null ? null : record.getExchangeOrderId().toString(), record.getSide(), record.getPositionSide(), decimal(record.getQuantity()), decimal(record.getPrice()),
            decimal(record.getCommission()), record.getCommissionAsset(), decimal(record.getRealizedPnl()), record.getTradeTime(), record.getAttributionStatus(),
            record.getStatusReason(), record.getAttemptCount(), record.getLastAttemptAt());
    }

    private static String decimal(BigDecimal value) {
        return value == null ? null : value.toPlainString();
    }

    private static String safeReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return null;
        }
        String sanitized = reason.replaceAll("[\\r\\n\\t]", " ").trim();
        return sanitized.length() <= MAX_REASON_LENGTH ? sanitized : sanitized.substring(0, MAX_REASON_LENGTH);
    }

    /** Lossless review view for raw fills that are not yet attributed. */
    public record UnresolvedFill(String credentialId, String symbol, String exchangeTradeId, String exchangeOrderId, String side, String positionSide, String quantity, String price,
                                 String commission, String commissionAsset, String realizedPnl, LocalDateTime tradeTime, String attributionStatus, String statusReason,
                                 Integer attemptCount, LocalDateTime lastAttemptAt) {
    }
}
