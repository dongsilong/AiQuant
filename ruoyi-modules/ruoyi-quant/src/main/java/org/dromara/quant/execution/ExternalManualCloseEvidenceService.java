package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.execution.mapper.StrategyFillJournalMapper;
import org.dromara.quant.execution.spi.ExternalManualCloseEvidence;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.time.Duration;

/** Narrow TESTNET terminal-manual-close proof. Raw fills remain external, not strategy PnL. */
@Service
@Slf4j
@RequiredArgsConstructor
public class ExternalManualCloseEvidenceService implements ExternalManualCloseEvidence {
    private final TradeExecutionApplicationService execution;
    private final ExchangeGateway gateway;
    private final StrategyFillJournalMapper journal;
    private final StrategyFillAllocationMapper allocations;
    private final QuantOrderMapper orders;
    private final JdbcTemplate jdbc;

    @Override
    public Proof prove(Scope s) {
        if (!valid(s) || !idle(s)) return unavailable(s,"scope-or-local-idle");
        var credential=execution.requireExchangeCredential(s.credentialId());
        if (credential==null || !"TESTNET".equals(credential.runMode())) return unavailable(s,"credential");
        var from=s.openedAt().minusSeconds(2); var now=Instant.now();
        if (from.isAfter(now) || Duration.between(from,now).compareTo(Duration.ofHours(24))>0) return unavailable(s,"history-window");
        var history=gateway.queryTrades(credential,s.symbol(),new ExchangeGateway.TimeRange(from,now));
        if (history==null || history.stream().anyMatch(f->f==null || !s.symbol().equals(f.symbol())
            || !Set.of("LONG","SHORT").contains(Objects.toString(f.positionSide(),"")) || f.time()==null
            || f.time().isBefore(from) || f.time().isAfter(now))) return unavailable(s,"exchange-history-boundary");
        var leg=history.stream().filter(f->s.leg().equals(f.positionSide())).sorted(Comparator.comparing(ExchangeGateway.TradeSnapshot::time)).toList();
        var local=classify(s,leg,false);
        if (local==null) return unavailable(s,"complete-cycle-fill-classification");
        var order=manualOrder(s,local.orderId());
        if (!validManualOrder(s,order,local.quantity())) return unavailable(s,"manual-order-local-identity");
        var remote=gateway.queryOrder(credential,s.symbol(),local.orderId(),null);
        if (!remoteMatches(order,remote)) return unavailable(s,"manual-order-venue-identity");
        var complete=gateway.queryTradesByOrderComplete(credential,s.symbol(),local.orderId(),
            new ExchangeGateway.TimeRange(order.getExchangeCreatedAt().toInstant(ZoneOffset.UTC).minusSeconds(1),Instant.now()));
        if (complete==null || complete.size()!=local.tradeIds().size()) return unavailable(s,"manual-order-complete-fills");
        var pending = new HashSet<>(local.tradeIds());
        var confirmed = journal.selectByTradeIds(s.credentialId(),s.symbol(),pending).stream()
            .collect(java.util.stream.Collectors.toMap(StrategyFillJournalRecord::getExchangeTradeId, row -> row));
        for (var fill : complete) {
            if (fill==null || !pending.remove(fill.tradeId()) || !local.orderId().equals(fill.orderId())
                || !s.symbol().equals(fill.symbol()) || !rawMatches(confirmed.get(fill.tradeId()),fill)) {
                return unavailable(s,"manual-order-complete-fills");
            }
        }
        if (!empty(gateway.queryPositions(credential,s.symbol())) || !empty(gateway.queryOrders(credential,s.symbol()))
            || !empty(gateway.queryProtectionOrders(credential,s.symbol())) || !idle(s)) return unavailable(s,"venue-flat-and-idle");
        var recheck=gateway.queryTrades(credential,s.symbol(),new ExchangeGateway.TimeRange(from,Instant.now()));
        // Complete symbol fill history has to remain unchanged across the independent flat/order snapshots.
        if (recheck==null || recheck.size()!=history.size() || !new HashSet<>(recheck).equals(new HashSet<>(history))
            || !idle(s)) return unavailable(s,"history-reread");
        return new Proof(s,leg,local.orderId(),local.tradeIds(),Instant.now());
    }

    private Proof unavailable(Scope scope,String stage) {
        if (scope!=null) log.info("External manual close proof pending symbol={} roundId={} leg={} stage={}",scope.symbol(),scope.roundId(),scope.leg(),stage);
        return null;
    }

    @Override
    public boolean record(Proof proof) {
        if (!TransactionSynchronizationManager.isActualTransactionActive() || proof==null || !valid(proof.scope())
            || proof.checkedAt()==null || proof.checkedAt().isAfter(Instant.now())
            || Duration.between(proof.checkedAt(),Instant.now()).compareTo(Duration.ofSeconds(15))>0) return false;
        Scope s=proof.scope();
        // Lock the existing account-symbol dispatch row (including idle row); do not release or modify it.
        jdbc.queryForList("SELECT credential_id FROM quant_live_dispatch_guard WHERE credential_id=? AND symbol=? FOR UPDATE",s.credentialId(),s.symbol());
        if (!idle(s)) return false;
        var local=classify(s,proof.legFills(),true);
        if (local==null || !local.orderId().equals(proof.manualOrderId()) || !local.tradeIds().equals(proof.externalTradeIds())
            || !validManualOrder(s,manualOrder(s,local.orderId()),local.quantity())) return false;
        String reason="EXTERNAL_MANUAL_CLOSE round="+s.roundId()+" instance="+s.instanceId()+" position="+s.positionId()
            +" cycle="+s.cycleKey()+" order="+local.orderId();
        for (Long tradeId:local.tradeIds()) {
            int changed=jdbc.update("UPDATE quant_strategy_fill_journal SET attribution_status='EXTERNAL_CLOSE',status_reason=?,attempt_count=attempt_count+1,last_attempt_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3) "
                +"WHERE credential_id=? AND symbol=? AND exchange_trade_id=? AND exchange_order_id=? AND attribution_status='WAITING_ORDER'",
                reason,s.credentialId(),s.symbol(),tradeId,local.orderId());
            if (changed!=1) throw new IllegalStateException("External manual close journal changed");
        }
        return true;
    }

    private boolean idle(Scope s) {
        // Exclude every competing strategy for this account/symbol, new order, active protection or unresolved dispatch.
        if (count("SELECT COUNT(*) FROM quant_strategy_hedge_round WHERE credential_id=? AND symbol=? AND id<>? AND status NOT IN ('CLOSED','ABORTED')",s.credentialId(),s.symbol(),s.roundId())!=0
            || count("SELECT COUNT(*) FROM quant_strategy_position_state st JOIN quant_strategy_instance i ON i.id=st.instance_id JOIN quant_strategy_symbol b ON b.id=i.strategy_symbol_id JOIN quant_symbol q ON q.id=b.symbol_id WHERE i.credential_id=? AND q.symbol=? AND i.id<>? AND (st.status<>'CLOSED' OR COALESCE(st.position_qty,0)<>0)",s.credentialId(),s.symbol(),s.instanceId())!=0
            || count("SELECT COUNT(*) FROM quant_execution_record WHERE credential_id=? AND symbol=? AND execution_status IN ('RESERVED','PENDING','UNKNOWN')",s.credentialId(),s.symbol())!=0
            || count("SELECT COUNT(*) FROM quant_live_dispatch_guard WHERE credential_id=? AND symbol=? AND (active_dispatch_key IS NOT NULL OR paired_dispatch_key IS NOT NULL)",s.credentialId(),s.symbol())!=0
            || count("SELECT COUNT(*) FROM quant_order_dispatch_ticket WHERE credential_id=? AND symbol=? AND dispatch_status IN ('UNKNOWN','DISPATCHING','PENDING')",s.credentialId(),s.symbol())!=0
            || count("SELECT COUNT(*) FROM quant_protection_order WHERE credential_id=? AND symbol=? AND status NOT IN ('FINISHED','CANCELED','EXPIRED','REJECTED','SUPERSEDED','ABSENT_CONFIRMED','NOT_SENT')",s.credentialId(),s.symbol())!=0
            || count("SELECT COUNT(*) FROM quant_order WHERE credential_id=? AND symbol=? AND status NOT IN ('FILLED','CANCELED','EXPIRED','REJECTED','EXPIRED_IN_MATCH')",s.credentialId(),s.symbol())!=0
            || count("SELECT COUNT(*) FROM quant_position WHERE credential_id=? AND symbol=? AND quantity<>0",s.credentialId(),s.symbol())!=0) return false;
        if (s.failedCloseKey()!=null && (count("SELECT COUNT(*) FROM quant_order_dispatch_ticket WHERE credential_id=? AND symbol=? AND (idempotency_key=? OR client_order_id=?)",s.credentialId(),s.symbol(),s.failedCloseKey(),s.failedCloseClient())!=0
            || count("SELECT COUNT(*) FROM quant_strategy_pre_dispatch_intent WHERE credential_id=? AND symbol=? AND (idempotency_key=? OR client_order_id=?)",s.credentialId(),s.symbol(),s.failedCloseKey(),s.failedCloseClient())!=0
            || count("SELECT COUNT(*) FROM quant_order WHERE credential_id=? AND symbol=? AND client_order_id=?",s.credentialId(),s.symbol(),s.failedCloseClient())!=0)) return false;
        return true;
    }
    private long count(String sql,Object... params) {
        Long n=jdbc.queryForObject(TransactionSynchronizationManager.isActualTransactionActive()?sql+" FOR UPDATE":sql,Long.class,params); return n==null?-1:n;
    }
    private record Classified(Long orderId,List<Long> tradeIds,BigDecimal quantity) {}
    private Classified classify(Scope s,List<ExchangeGateway.TradeSnapshot> fills,boolean lock) {
        BigDecimal opened=BigDecimal.ZERO, knownClosed=BigDecimal.ZERO, external=BigDecimal.ZERO, balance=BigDecimal.ZERO;
        Long manualId=null; var ids=new ArrayList<Long>(); var seen=new HashSet<Long>();
        String openSide="LONG".equals(s.leg())?"BUY":"SELL", closeSide="LONG".equals(s.leg())?"SELL":"BUY";
        boolean reductionSeen=false, manualSeen=false;
        for (var f:fills) {
            if (f==null || !s.symbol().equals(f.symbol()) || !s.leg().equals(f.positionSide()) || f.tradeId()==null || f.tradeId()<=0
                || !seen.add(f.tradeId()) || f.orderId()==null || f.orderId()<=0 || f.quantity()==null || f.quantity().signum()<=0
                || f.time()==null || f.time().isBefore(s.openedAt().minusSeconds(2))) return null;
        }
        if (seen.isEmpty()) return null;
        // Read-only proof may batch. Recording must still lock each journal and allocation in fill order.
        Map<Long, StrategyFillJournalRecord> rows = lock ? Map.of() : journal.selectByTradeIds(s.credentialId(),s.symbol(),seen).stream()
            .collect(java.util.stream.Collectors.toMap(StrategyFillJournalRecord::getExchangeTradeId, row -> row));
        Map<Long, Map<String, Object>> assigned = lock ? Map.of() : allocations.getAllocations(s.credentialId(),s.symbol(),seen).stream()
            .collect(java.util.stream.Collectors.toMap(row -> num(row.get("exchange_trade_id")), row -> row));
        for (var f:fills) {
            var row=lock?journal.selectByKeyForUpdate(s.credentialId(),s.symbol(),f.tradeId()):rows.get(f.tradeId());
            if (!rawMatches(row,f)) return null;
            var a=lock?allocations.getAllocationForUpdate(s.credentialId(),s.symbol(),f.tradeId()):assigned.get(f.tradeId());
            if (openSide.equals(f.side())) {
                if (reductionSeen || !s.openingOrderId().equals(f.orderId()) || !"ATTRIBUTED".equals(row.getAttributionStatus()) || !allocationMatches(s,a,f,"OPEN")) return null;
                opened=opened.add(f.quantity());balance=balance.add(f.quantity());
            } else if (closeSide.equals(f.side())) {
                reductionSeen=true;
                if (opened.compareTo(s.initialQuantity())!=0) return null;
                if (a!=null && !a.isEmpty()) {
                    if (manualSeen || !"ATTRIBUTED".equals(row.getAttributionStatus()) || !allocationMatches(s,a,f,"CLOSE")) return null;
                    knownClosed=knownClosed.add(f.quantity());
                } else {
                    if (!"WAITING_ORDER".equals(row.getAttributionStatus()) || manualId!=null && !manualId.equals(f.orderId())) return null;
                    manualSeen=true;manualId=f.orderId();ids.add(f.tradeId());external=external.add(f.quantity());
                }
                balance=balance.subtract(f.quantity());if(balance.signum()<0)return null;
            } else return null;
        }
        if (manualId==null || balance.signum()!=0 || opened.compareTo(s.initialQuantity())!=0
            || external.signum()<=0 || (s.expectedManualQuantity()!=null && external.compareTo(s.expectedManualQuantity())!=0)) return null;
        var summary=allocations.summarizeHedgePositionCycleFills(s.credentialId(),s.strategyId(),s.instanceId(),s.symbol(),s.leg(),s.cycleKey());
        if (summary==null || num(summary.get("invalid_role_count"))!=0 || !decimal(summary.get("open_qty"),opened)
            || !decimal(summary.get("close_qty"),knownClosed)) return null;
        return new Classified(manualId,List.copyOf(ids),external);
    }
    private QuantOrder manualOrder(Scope s,Long id) {
        return orders.selectOne(new LambdaQueryWrapper<QuantOrder>().eq(QuantOrder::getCredentialId,s.credentialId())
            .eq(QuantOrder::getSymbol,s.symbol()).eq(QuantOrder::getExchangeOrderId,id)
            .last(TransactionSynchronizationManager.isActualTransactionActive()?"FOR UPDATE":""));
    }
    private boolean validManualOrder(Scope s,QuantOrder o,BigDecimal quantity) {
        return o!=null && o.getStrategyId()==null && o.getStrategyInstanceId()==null && s.credentialId().equals(o.getCredentialId())
            && s.symbol().equals(o.getSymbol()) && o.getExchangeOrderId()!=null && s.leg().equals(o.getPositionSide())
            && ("LONG".equals(s.leg())?"SELL":"BUY").equals(o.getSide()) && "FILLED".equals(o.getStatus())
            && "MARKET".equals(o.getOrderType()) && Boolean.TRUE.equals(o.getReduceOnly()) && !Boolean.TRUE.equals(o.getClosePosition())
            && o.getClientOrderId()!=null && o.getClientOrderId().startsWith("terminal:") && o.getClientOrderId().equals(o.getIdempotencyKey())
            && decimal(o.getOriginalQuantity(),quantity) && decimal(o.getExecutedQuantity(),quantity) && o.getExchangeCreatedAt()!=null
            && !o.getExchangeCreatedAt().toInstant(ZoneOffset.UTC).isBefore(s.openedAt())
            && count("SELECT COUNT(*) FROM quant_strategy_order_intent WHERE credential_id=? AND symbol=? AND exchange_order_id=?",s.credentialId(),s.symbol(),o.getExchangeOrderId())==0;
    }
    private static boolean remoteMatches(QuantOrder o,ExchangeGateway.OrderSnapshot r) {
        return r!=null && o.getExchangeOrderId().equals(r.orderId()) && o.getSymbol().equals(r.symbol()) && o.getClientOrderId().equals(r.clientOrderId())
            && o.getSide().equals(r.side()) && o.getPositionSide().equals(r.positionSide()) && "MARKET".equals(r.type()) && "FILLED".equals(r.status())
            && Boolean.TRUE.equals(r.reduceOnly()) && !Boolean.TRUE.equals(r.closePosition()) && decimal(r.originalQuantity(),o.getOriginalQuantity())
            && decimal(r.executedQuantity(),o.getExecutedQuantity()) && r.createTime()!=null
            && r.createTime().toEpochMilli()==o.getExchangeCreatedAt().toInstant(ZoneOffset.UTC).toEpochMilli();
    }
    private static boolean rawMatches(StrategyFillJournalRecord r,ExchangeGateway.TradeSnapshot f) {
        return r!=null && r.getCredentialId()!=null && f.tradeId().equals(r.getExchangeTradeId()) && f.orderId().equals(r.getExchangeOrderId())
            && f.symbol().equals(r.getSymbol()) && Objects.equals(f.side(),r.getSide()) && Objects.equals(f.positionSide(),r.getPositionSide())
            && decimal(r.getQuantity(),f.quantity()) && decimal(r.getPrice(),f.price()) && decimal(r.getCommission(),f.commission())
            && decimal(r.getRealizedPnl(),f.realizedPnl()) && f.commissionAsset()!=null && f.commissionAsset().equals(r.getCommissionAsset())
            && r.getTradeTime()!=null && r.getTradeTime().toInstant(ZoneOffset.UTC).toEpochMilli()==f.time().toEpochMilli();
    }
    private static boolean allocationMatches(Scope s,Map<String,Object> a,ExchangeGateway.TradeSnapshot f,String role) {
        return a!=null && num(a.get("strategy_id"))==s.strategyId() && num(a.get("strategy_instance_id"))==s.instanceId()
            && num(a.get("exchange_order_id"))==f.orderId() && s.leg().equals(a.get("position_side")) && f.side().equals(a.get("side"))
            && s.cycleKey().equals(a.get("position_cycle_key")) && role.equals(a.get("fill_role"))
            && decimal(a.get("allocated_qty"),f.quantity()) && decimal(a.get("allocated_price"),f.price())
            && decimal(a.get("allocated_fee"),f.commission()) && decimal(a.get("realized_pnl"),f.realizedPnl())
            && f.commissionAsset().equals(a.get("allocated_fee_asset"));
    }
    private static boolean decimal(Object x,BigDecimal y){return x instanceof BigDecimal n && y!=null && n.compareTo(y)==0;}
    private static long num(Object x){return x instanceof Number n?n.longValue():Long.MIN_VALUE;}
    private static boolean empty(List<?> x){return x!=null && x.isEmpty();}
    private static boolean valid(Scope s) {
        return s!=null && s.credentialId()!=null && s.strategyId()!=null && s.instanceId()!=null && s.roundId()!=null && s.positionId()!=null
            && s.cycleKey()!=null && !s.cycleKey().isBlank() && s.symbol()!=null && !s.symbol().isBlank() && Set.of("LONG","SHORT").contains(s.leg())
            && s.openingOrderId()!=null && s.openedAt()!=null && s.initialQuantity()!=null && s.initialQuantity().signum()>0
            && (s.failedCloseKey()==null)==(s.failedCloseClient()==null);
    }
}
