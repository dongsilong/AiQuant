package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.account.domain.QuantTrade;
import org.dromara.quant.account.mapper.QuantTradeMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.execution.mapper.StrategyFillJournalMapper;
import org.dromara.quant.execution.spi.VerifiedNativeCloseAllocations;
import org.dromara.quant.order.domain.QuantOrder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Recover the exchange child independently of an unresolved local close. No command/ticket/round writes. */
@Service
@RequiredArgsConstructor
public class NativeProtectionChildAllocationReplay implements VerifiedNativeCloseAllocations {
    private static final int MAX_FILLS = 1000;
    private final StrategyFillAllocationMapper allocations;
    private final QuantTradeMapper trades;
    private final StrategyFillJournalMapper rawFills;
    private final StrategyFillJournalService journal;
    private final StrategyOrderIntentMapper intents;
    private final StrategyOrderIntentService intentService;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Result replay(Scope s) {
        if (s == null || !positive(s.credentialId()) || !positive(s.strategyId()) || !positive(s.instanceId())
            || !positive(s.positionId()) || blank(s.symbol()) || blank(s.cycleKey()) || blank(s.localClientOrderId())
            || s.openedAt() == null || (!"LONG".equals(s.leg()) && !"SHORT".equals(s.leg())) || !positive(s.quantity())) {
            return Result.NONE;
        }
        List<QuantOrder> candidates = allocations.findFullNativeCloseForReplay(s);
        if (candidates == null || candidates.size() != 1) return Result.NONE;
        QuantOrder q = candidates.getFirst();
        if (q == null || !positive(q.getId()) || !positive(q.getExchangeOrderId()) || blank(q.getClientOrderId())
            || s.localClientOrderId().equals(q.getClientOrderId()) || !s.credentialId().equals(q.getCredentialId())
            || !s.symbol().equals(q.getSymbol()) || !s.strategyId().equals(q.getStrategyId())
            || !s.instanceId().equals(q.getStrategyInstanceId()) || !("LONG".equals(s.leg()) ? "SELL" : "BUY").equals(q.getSide())
            || !(s.leg().equals(q.getPositionSide()) || "BOTH".equals(q.getPositionSide()) && Boolean.TRUE.equals(q.getReduceOnly()))
            || Boolean.TRUE.equals(q.getClosePosition()) && !s.leg().equals(q.getPositionSide()) || !"MARKET".equals(q.getOrderType()) || !"FILLED".equals(q.getStatus())
            || !equal(s.quantity(),q.getOriginalQuantity()) || !equal(s.quantity(),q.getExecutedQuantity())
            || q.getExchangeCreatedAt() == null || q.getExchangeCreatedAt().isBefore(s.openedAt())) return Result.NONE;
        // The candidate query verifies the exact canonical key persisted by recordVerifiedProtectionChild's
        // caller after the algo + its child were independently verified. Never overwrite a conflicting intent.
        boolean absentIntent = intents.find(s.credentialId(), s.symbol(), q.getExchangeOrderId()) == null;
        if (absentIntent) {
            intentService.recordVerifiedProtectionChild(s.credentialId(), s.strategyId(), s.instanceId(), s.symbol(),
                s.cycleKey(), s.leg(), q.getSide(), q.getExchangeOrderId(), q.getClientOrderId());
        }
        if (intents.countVerifiedTerminalProtectionChild(q.getId()) != 1) {
            if (absentIntent) throw new IllegalStateException("Restored native child intent did not match; roll back");
            return Result.NONE;
        }
        List<QuantTrade> children = trades.selectList(new LambdaQueryWrapper<QuantTrade>()
            .eq(QuantTrade::getCredentialId,s.credentialId()).eq(QuantTrade::getSymbol,s.symbol())
            .eq(QuantTrade::getExchangeOrderId,q.getExchangeOrderId()).orderByAsc(QuantTrade::getExchangeTradeId)
            .last("LIMIT 1001 FOR UPDATE"));
        if (children == null || children.size() > MAX_FILLS) return Result.NONE;
        Set<Long> ids = new HashSet<>();
        List<ExchangeGateway.TradeSnapshot> exact = new ArrayList<>();
        BigDecimal sum = BigDecimal.ZERO;
        boolean needExchange = children.isEmpty();
        boolean complete = !children.isEmpty();
        for (QuantTrade t : children) {
            if (t == null || !s.credentialId().equals(t.getCredentialId()) || !s.symbol().equals(t.getSymbol())
                || !Objects.equals(q.getExchangeOrderId(),t.getExchangeOrderId()) || !positive(t.getExchangeTradeId())
                || !ids.add(t.getExchangeTradeId()) || !positive(t.getQuantity()) || !positive(t.getPrice())
                || !q.getSide().equals(t.getSide()) || (t.getPositionSide() != null && !(s.leg().equals(t.getPositionSide())
                    || "BOTH".equals(t.getPositionSide()) && Boolean.TRUE.equals(q.getReduceOnly())))
                || (t.getStrategyId() != null || t.getStrategyInstanceId() != null)
                    && (!s.strategyId().equals(t.getStrategyId()) || !s.instanceId().equals(t.getStrategyInstanceId()))
                || t.getTradeTime() != null && roundSecond(t.getTradeTime()).isBefore(roundSecond(q.getExchangeCreatedAt()))) {
                return Result.NONE;
            }
            sum = sum.add(t.getQuantity());
            // In particular, legacy trades already fully allocated must not cause repeated remote queries
            // solely because an older deployment did not retain the separate millisecond raw journal.
            complete &= t.getTradeTime() != null && matchingAllocation(allocations.getAllocation(s.credentialId(),s.symbol(),t.getExchangeTradeId()),s,t);
            var raw = rawFills.selectByKeyForUpdate(s.credentialId(),s.symbol(),t.getExchangeTradeId());
            if (raw != null && ("CONFLICT".equals(raw.getAttributionStatus()) || !s.credentialId().equals(raw.getCredentialId())
                || !s.symbol().equals(raw.getSymbol()) || !t.getExchangeTradeId().equals(raw.getExchangeTradeId())
                || disagrees(q.getExchangeOrderId(),raw.getExchangeOrderId()) || disagrees(q.getSide(),raw.getSide())
                || disagrees(t.getPositionSide(),raw.getPositionSide()) || disagrees(t.getCommissionAsset(),raw.getCommissionAsset())
                || differs(t.getPrice(),raw.getPrice()) || differs(t.getQuantity(),raw.getQuantity())
                || differs(t.getCommission(),raw.getCommission()) || differs(t.getRealizedPnl(),raw.getRealizedPnl())
                || raw.getTradeTime()!=null && t.getTradeTime()!=null
                    && !roundSecond(raw.getTradeTime()).equals(roundSecond(t.getTradeTime())))) return Result.NONE;
            if (raw == null || raw.getTradeTime() == null || raw.getExchangeOrderId() == null || raw.getPrice() == null
                || raw.getQuantity() == null || raw.getSide() == null || raw.getPositionSide() == null || raw.getCommission() == null
                || blank(raw.getCommissionAsset()) || raw.getRealizedPnl() == null || t.getTradeTime() == null || t.getCommission() == null
                || blank(t.getCommissionAsset()) || t.getRealizedPnl() == null || blank(t.getPositionSide())) {
                needExchange = true;
                continue;
            }
            exact.add(new ExchangeGateway.TradeSnapshot(s.symbol(),t.getExchangeTradeId(),q.getExchangeOrderId(),t.getSide(),
                t.getQuantity(),t.getPrice(),t.getCommission(),t.getRealizedPnl(),raw.getTradeTime().toInstant(ZoneOffset.UTC),
                t.getCommissionAsset(),t.getPositionSide()));
        }
        int comparison = sum.compareTo(s.quantity());
        if (comparison > 0) return Result.NONE;
        if (comparison == 0 && complete) return Result.NONE;
        if (needExchange || comparison < 0) return new Result(0,q.getExchangeOrderId());
        for (var fill : exact) {
            if (!"ATTRIBUTED".equals(journal.attribute(fill,q,s.credentialId()))) {
                throw new IllegalStateException("Native child allocation incomplete; retain independent UNKNOWN close");
            }
        }
        return new Result(exact.size(),null);
    }

    private static boolean matchingAllocation(java.util.Map<String,Object> a, Scope s, QuantTrade t) {
        if (a == null) return false;
        return a.get("strategy_id") instanceof Number sid && sid.longValue() == s.strategyId()
            && a.get("strategy_instance_id") instanceof Number iid && iid.longValue() == s.instanceId()
            && a.get("exchange_order_id") instanceof Number oid && oid.longValue() == t.getExchangeOrderId()
            && Objects.equals(a.get("position_cycle_key"),s.cycleKey()) && Objects.equals(a.get("position_side"),s.leg())
            && Objects.equals(a.get("side"),t.getSide()) && "CLOSE".equals(a.get("fill_role"))
            && a.get("allocated_qty") instanceof BigDecimal qty && equal(qty,t.getQuantity())
            && a.get("allocated_price") instanceof BigDecimal price && equal(price,t.getPrice())
            && a.get("allocated_fee") instanceof BigDecimal fee && equal(fee,t.getCommission())
            && Objects.equals(a.get("allocated_fee_asset"),t.getCommissionAsset())
            && a.get("realized_pnl") instanceof BigDecimal pnl && equal(pnl,t.getRealizedPnl())
            && Objects.equals(a.get("trade_time"),roundSecond(t.getTradeTime()).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
    }
    private static LocalDateTime roundSecond(LocalDateTime t) {
        return t.plusNanos(500_000_000).truncatedTo(ChronoUnit.SECONDS);
    }
    private static boolean disagrees(Object a, Object b) { return a != null && b != null && !a.equals(b); }
    private static boolean differs(BigDecimal a, BigDecimal b) { return a != null && b != null && a.compareTo(b)!=0; }
    private static boolean equal(BigDecimal a, BigDecimal b) { return a != null && b != null && a.compareTo(b)==0; }
    private static boolean positive(BigDecimal n) { return n != null && n.signum()>0; }
    private static boolean positive(Long n) { return n != null && n>0; }
    private static boolean blank(String s) { return s == null || s.isBlank(); }
}
