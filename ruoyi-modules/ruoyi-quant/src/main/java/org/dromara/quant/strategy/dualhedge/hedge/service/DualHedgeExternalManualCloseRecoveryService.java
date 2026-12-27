package org.dromara.quant.strategy.dualhedge.hedge.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.spi.ExternalManualCloseEvidence;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import java.math.BigDecimal;
import java.time.ZoneOffset;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class DualHedgeExternalManualCloseRecoveryService {
    private final QuantStrategyHedgeRoundService rounds;
    private final StrategyPositionStateService states;
    private final ExecutionRecordService executions;
    private final QuantPositionMapper positions;
    private final ExternalManualCloseEvidence evidence;
    private final PlatformTransactionManager tx;
    private final QuantStrategyHedgeOpeningCoordinator openingCoordinator;
    private final ConcurrentHashMap<Long,Long> retryAfter=new ConcurrentHashMap<>();

    public boolean reconcile(QuantStrategyHedgeRound round,String leg) {
        if (round==null || round.getId()==null || !Set.of("LONG","SHORT").contains(leg)) return false;
        var state=states.findByInstance(round.getInstanceId(),leg);
        var scope=scope(round,leg,state);
        if (scope == null) return false;
        if (!flat(scope,positions.selectById(scope.positionId())) || !otherLegClosed(round,leg,false)) return false;
        if (!admitProofAttempt(round.getId())) return false;
        if (scope.failedCloseKey()!=null && !failed(scope,executions.findWithCloseTriggerFacts(scope.credentialId(),scope.failedCloseKey()),state)) {
            log.info("External manual close proof pending symbol={} roundId={} leg={} stage=failed-unsent-reservation",scope.symbol(),round.getId(),leg);
            return false;
        }
        try {
            var proof=evidence.prove(scope);
            if (proof==null || !scope.equals(proof.scope()))return false;
            boolean settled=Boolean.TRUE.equals(new TransactionTemplate(tx).execute(status->apply(round,leg,scope,state.getVersion(),proof)));
            if(settled) {
                retryAfter.remove(round.getId());
                log.info("双向策略外部人工平仓已按完整成交和空仓事实核验，未归属为策略委托 roundId={} leg={} cycle={} manualOrder={} tradeIds={}",
                    round.getId(),leg,scope.cycleKey(),proof.manualOrderId(),proof.externalTradeIds());
            }
            return settled;
        } catch(RuntimeException ex) {
            log.warn("双向外部人工平仓尚未满足严格核验，保持原门禁 roundId={} leg={} reason={}",round.getId(),leg,ex.getMessage());
            return false;
        }
    }
    private boolean admitProofAttempt(Long roundId) {
        long now=System.nanoTime();
        long next=now+java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        return retryAfter.compute(roundId,(k,v)->v==null || v<=now ? next:v)==next;
    }

    private boolean apply(QuantStrategyHedgeRound observed,String leg,ExternalManualCloseEvidence.Scope expected,Integer version,
                          ExternalManualCloseEvidence.Proof proof) {
        var current=rounds.findByIdForUpdate(observed.getId());
        if(current==null || !Objects.equals(observed.getVersion(),current.getVersion()))return false;
        boolean failedAndClosed = failedAndClosedRound(current, leg);
        // Lock and prove the opposite never-executed opening before touching the manual-close journal.
        // The ordinary two-open-leg manual-close path remains unchanged.
        if (failedAndClosed && !openingCoordinator.verifyFailedClosedLegForExternalClose(current,
            "LONG".equals(leg) ? "SHORT" : "LONG")) return false;
        var failedExecution=expected.failedCloseKey()==null?null:executions.findForUpdate(expected.credentialId(),expected.failedCloseKey());
        var pos=positions.selectOne(new LambdaQueryWrapper<QuantPosition>().eq(QuantPosition::getId,expected.positionId()).last("FOR UPDATE"));
        var state=states.findByInstanceForUpdate(expected.instanceId(),leg);
        if(!flat(expected,pos) || state==null || !Objects.equals(version,state.getVersion())
            || !expected.equals(scope(current,leg,state))
            || expected.failedCloseKey()!=null && !failed(expected,failedExecution,state) || !otherLegClosed(current,leg,true)
            || !executions.findUnresolvedByStrategyInstance(expected.instanceId()).isEmpty())return false;
        if(!evidence.record(proof))return false;
        // Exact external full close is not a strategy CLOSE execution. Preserve all original order and fill records.
        if (failedAndClosed) {
            // Both leg states are already closed; exact external facts plus verified zero opening
            // make a terminal mixed round safe. A failed terminal CAS must roll back the journal.
            if (!rounds.finishVerifiedTerminal(current, "CLOSED")) {
                throw new IllegalStateException("External manual close terminal round proof changed");
            }
            return true;
        }
        if("EXIT_PENDING".equals(state.getStatus())) states.markClosedClearingOtherRecovery(state);
        rounds.reconcileFlatPositionLeg(current.getId(),leg,expected.positionId(),expected.openingOrderId(),
            "LONG".equals(leg)?current.getLongIdempotencyKey():current.getShortIdempotencyKey(),
            "LONG".equals(leg)?current.getLongClientOrderId():current.getShortClientOrderId(),current.getVersion());
        return true;
    }
    private ExternalManualCloseEvidence.Scope scope(QuantStrategyHedgeRound r,String leg,QuantStrategyPositionState s) {
        if(r==null || s==null || !Set.of("DEGRADED","CLOSING","OPEN").contains(r.getStatus())
            || !Objects.equals(r.getInstanceId(),s.getInstanceId()) || !leg.equals(s.getLegKey()) || !leg.equals(s.getDirection())
            || s.getPositionId()==null || s.getPositionCycleKey()==null || s.getOpenedAt()==null || s.getVersion()==null
            || s.getInitialPositionQty()==null || s.getInitialPositionQty().signum()<=0 || s.getPositionQty()==null
            || Boolean.TRUE.equals(s.getUnsafeRecovery()) || Boolean.TRUE.equals(s.getOtherUnsafeRecovery())
            || Boolean.TRUE.equals(s.getProtectionUnsafeRecovery())) return null;
        boolean longLeg="LONG".equals(leg);
        String legStatus=longLeg?r.getLongLegStatus():r.getShortLegStatus();
        Long id=longLeg?r.getLongPositionId():r.getShortPositionId(),order=longLeg?r.getLongOrderId():r.getShortOrderId();
        boolean failedAndClosed = failedAndClosedRound(r, leg);
        if(!Objects.equals(id,s.getPositionId()) || order==null || order<=0
            || !failedAndClosed && !"CLOSED".equals(longLeg?r.getShortLegStatus():r.getLongLegStatus()))return null;
        String key=null,client=null; BigDecimal expected=null;
        if("CLOSED".equals(s.getStatus()) && ("OPEN".equals(legStatus) || failedAndClosed) && s.getPositionQty().signum()==0
            && s.getPendingAction()==null && s.getPendingIdempotencyKey()==null && s.getPendingClientOrderId()==null && s.getPendingOrderId()==null
            && !Boolean.TRUE.equals(s.getRecoveryRequired()) && !Boolean.TRUE.equals(s.getOtherRecoveryRequired())
            && !Boolean.TRUE.equals(s.getProtectionRecoveryRequired())) {
            // No historical recovery flags may be silently discarded.
        } else if("EXIT_PENDING".equals(s.getStatus()) && "CLOSING".equals(legStatus) && ("CLOSE".equals(s.getPendingAction()) || DualHedgeIndependentFirstProfitIntent.pending(s)
                && DualHedgeIndependentFirstProfitIntent.remaining(s)!=null)
            && s.getPositionQty().signum()>0 && s.getPendingOrderId()==null && s.getPendingIdempotencyKey()!=null
            && s.getPendingClientOrderId()!=null && Boolean.TRUE.equals(s.getRecoveryRequired())
            && (Boolean.TRUE.equals(s.getOtherRecoveryRequired()) || Boolean.TRUE.equals(s.getProtectionRecoveryRequired()))) {
            // The exact failed-unsent record and full external proof resolve the close, not the
            // independent cleanup flag. markClosedClearingOtherRecovery retains that flag.
            key=s.getPendingIdempotencyKey();client=s.getPendingClientOrderId();expected=s.getPositionQty();
        } else return null;
        return new ExternalManualCloseEvidence.Scope(r.getCredentialId(),r.getStrategyId(),r.getInstanceId(),r.getId(),id,
            s.getPositionCycleKey(),r.getSymbol(),leg,order,s.getOpenedAt().toInstant(ZoneOffset.UTC),s.getInitialPositionQty(),expected,key,client);
    }
    private static boolean failedAndClosedRound(QuantStrategyHedgeRound r, String leg) {
        return "DEGRADED".equals(r.getStatus()) && ("LONG".equals(leg)
            ? "CLOSED".equals(r.getLongLegStatus()) && "FAILED".equals(r.getShortLegStatus())
            : "CLOSED".equals(r.getShortLegStatus()) && "FAILED".equals(r.getLongLegStatus()));
    }

    private boolean otherLegClosed(QuantStrategyHedgeRound r,String leg,boolean lock) {
        String other="LONG".equals(leg)?"SHORT":"LONG";
        var s=lock?states.findByInstanceForUpdate(r.getInstanceId(),other):states.findByInstance(r.getInstanceId(),other);
        return s!=null && "CLOSED".equals(s.getStatus()) && s.getPositionQty()!=null && s.getPositionQty().signum()==0
            && (!failedAndClosedRound(r, leg) || s.getPositionId()==null && s.getInitialPositionQty()!=null
                && s.getInitialPositionQty().signum()==0 && s.getOpenedAt()==null
                && !Boolean.TRUE.equals(s.getOtherRecoveryRequired()) && !Boolean.TRUE.equals(s.getOtherUnsafeRecovery())
                && !Boolean.TRUE.equals(s.getProtectionRecoveryRequired()) && !Boolean.TRUE.equals(s.getProtectionUnsafeRecovery()))
            && other.equals(s.getLegKey()) && other.equals(s.getDirection())
            && Objects.equals(s.getPositionId(),"LONG".equals(other)?r.getLongPositionId():r.getShortPositionId())
            && s.getPendingAction()==null && s.getPendingIdempotencyKey()==null && s.getPendingClientOrderId()==null && s.getPendingOrderId()==null
            && !Boolean.TRUE.equals(s.getRecoveryRequired()) && !Boolean.TRUE.equals(s.getUnsafeRecovery());
    }

    private static boolean flat(ExternalManualCloseEvidence.Scope s,QuantPosition p) {
        return p!=null && s.positionId().equals(p.getId()) && s.credentialId().equals(p.getCredentialId())
            && s.symbol().equals(p.getSymbol()) && s.leg().equals(p.getPositionSide()) && p.getQuantity()!=null && p.getQuantity().signum()==0;
    }
    private static boolean failed(ExternalManualCloseEvidence.Scope s,QuantExecutionRecord e,QuantStrategyPositionState state) {
        return e!=null && "FAILED".equals(e.getExecutionStatus()) && "CLOSE".equals(e.getOperationType())
            && s.credentialId().equals(e.getCredentialId()) && s.strategyId().equals(e.getStrategyId()) && s.instanceId().equals(e.getStrategyInstanceId())
            && s.positionId().equals(e.getPositionId()) && s.cycleKey().equals(e.getPositionCycleKey()) && s.symbol().equals(e.getSymbol())
            && s.failedCloseKey().equals(e.getIdempotencyKey()) && s.failedCloseClient().equals(e.getClientOrderId())
            && e.getExchangeOrderId()==null && (e.getExchangeOrderStatus()==null || e.getExchangeOrderStatus().isBlank())
            && e.getClaimToken()==null && e.getClaimUntil()==null && !Boolean.TRUE.equals(e.getPaperSettled())
            && e.getTargetQuantity()!=null && e.getTargetQuantity().signum()>0
            && ("CLOSE".equals(state.getPendingAction()) && e.getTargetQuantity().compareTo(s.expectedManualQuantity())==0
                && (ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX+"交易所该腿已为零，原本地平仓未发送；等待独立成交归属核验").equals(e.getErrorMessage())
                || DualHedgeIndependentFirstProfitIntent.matches(state,e)
                    && e.getTargetQuantity().compareTo(s.expectedManualQuantity())<0
                    && (ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX+"派发前交易所仓位数量已变化，旧平仓未发送").equals(e.getErrorMessage()));
    }
}
