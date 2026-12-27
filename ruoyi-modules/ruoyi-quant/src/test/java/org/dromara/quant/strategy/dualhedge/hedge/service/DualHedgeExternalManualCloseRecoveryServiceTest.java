package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.spi.ExternalManualCloseEvidence;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DualHedgeExternalManualCloseRecoveryServiceTest {
    @ParameterizedTest
    @ValueSource(strings={"closed","failed-pending","protection-pending","both-pending","unsafe-pending","unknown-pending","wrong-version","wrong-cycle","wrong-other","evidence-rejected","record-rejected","unresolved","position-open","partial-pending","partial-wrong-target-pending","partial-sent-pending","partial-wrong-reason-pending","partial-unsafe-pending","partial-missing-trigger-pending"})
    void onlySameClosedCycleMayEndWithoutFabricatingStrategyExecution(String scenario) {
        var rounds=mock(QuantStrategyHedgeRoundService.class);var states=mock(StrategyPositionStateService.class);
        var executions=mock(ExecutionRecordService.class);var positions=mock(QuantPositionMapper.class);
        var evidence=mock(ExternalManualCloseEvidence.class);var tx=mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var opening=mock(QuantStrategyHedgeOpeningCoordinator.class);
        var service=new DualHedgeExternalManualCloseRecoveryService(rounds,states,executions,positions,evidence,tx,opening);
        boolean pending=scenario.endsWith("pending");
        boolean partial=scenario.startsWith("partial-");
        var r=new QuantStrategyHedgeRound();r.setId(4L);r.setInstanceId(3L);r.setStrategyId(2L);r.setCredentialId(1L);r.setSymbol("BTCUSDT");
        r.setVersion(7);r.setStatus(pending?"CLOSING":"DEGRADED");r.setLongLegStatus(pending?"CLOSING":"OPEN");r.setShortLegStatus("CLOSED");
        r.setLongPositionId(5L);r.setShortPositionId(6L);r.setLongOrderId(10L);r.setLongIdempotencyKey("open-key");r.setLongClientOrderId("open-client");
        var s=new QuantStrategyPositionState();s.setId(8L);s.setInstanceId(3L);s.setLegKey("LONG");s.setDirection("LONG");s.setPositionId(5L);
        s.setPositionCycleKey("cycle-a");s.setVersion(9);s.setOpenedAt(LocalDateTime.of(2026,12,24,15,40));s.setInitialPositionQty(BigDecimal.TEN);
        s.setStatus(pending?"EXIT_PENDING":"CLOSED");s.setPositionQty(pending?BigDecimal.ONE:BigDecimal.ZERO);
        if(pending){s.setPendingAction("CLOSE");s.setPendingIdempotencyKey("failed-key");s.setPendingClientOrderId("failed-client");s.setRecoveryRequired(true);s.setOtherRecoveryRequired(!"protection-pending".equals(scenario));s.setProtectionRecoveryRequired("protection-pending".equals(scenario)||"both-pending".equals(scenario)||"unsafe-pending".equals(scenario));s.setProtectionUnsafeRecovery("unsafe-pending".equals(scenario));}
        if(partial){
            s.setPendingAction("FIRST_TAKE_PROFIT");
            s.setPositionQty(BigDecimal.TEN);s.setEntryPrice(BigDecimal.TEN);s.setFrozenLeverage(10);
            s.setFirstTakeProfitTargetQty(new BigDecimal("5"));s.setOtherRecoveryRequired(false);s.setProtectionRecoveryRequired(true);
            s.setProtectionUnsafeRecovery("partial-unsafe-pending".equals(scenario));
            s.setStrategyParamsSnapshot("{\"_executionSnapshot\":{\"nativeWholeLegHardStopVersion\":1}}");
            String key=DualHedgeIndependentFirstProfitIntent.key();s.setPendingIdempotencyKey(key);s.setPendingClientOrderId(DualHedgeIndependentFirstProfitIntent.client(key));
        }
        var other=new QuantStrategyPositionState();other.setId(9L);other.setInstanceId(3L);other.setLegKey("SHORT");other.setDirection("SHORT");other.setPositionId(6L);
        other.setStatus("CLOSED");other.setPositionQty("wrong-other".equals(scenario)?BigDecimal.ONE:BigDecimal.ZERO);
        var position=new QuantPosition();position.setId(5L);position.setCredentialId(1L);position.setSymbol("BTCUSDT");position.setPositionSide("LONG");
        position.setQuantity("position-open".equals(scenario)?BigDecimal.ONE:BigDecimal.ZERO);
        var locked=new QuantStrategyPositionState();org.springframework.beans.BeanUtils.copyProperties(s,locked);
        if("wrong-version".equals(scenario))locked.setVersion(10);
        if("wrong-cycle".equals(scenario))locked.setPositionCycleKey("cycle-b");
        when(states.findByInstance(3L,"LONG")).thenReturn(s);when(states.findByInstanceForUpdate(3L,"LONG")).thenReturn(locked);
        when(states.findByInstance(3L,"SHORT")).thenReturn(other);when(states.findByInstanceForUpdate(3L,"SHORT")).thenReturn(other);
        when(positions.selectById(5L)).thenReturn(position);when(positions.selectOne(any())).thenReturn(position);
        when(rounds.findByIdForUpdate(4L)).thenReturn(r);
        var failed=new QuantExecutionRecord();failed.setId(20L);failed.setCredentialId(1L);failed.setStrategyId(2L);failed.setStrategyInstanceId(3L);failed.setPositionId(5L);
        failed.setPositionCycleKey("cycle-a");failed.setSymbol("BTCUSDT");failed.setOperationType("CLOSE");failed.setExecutionStatus("unknown-pending".equals(scenario)?"UNKNOWN":"FAILED");
        failed.setIdempotencyKey("failed-key");failed.setClientOrderId("failed-client");failed.setTargetQuantity(BigDecimal.ONE);
        failed.setErrorMessage(ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX+"交易所该腿已为零，原本地平仓未发送；等待独立成交归属核验");
        if(partial){
            failed.setIdempotencyKey(s.getPendingIdempotencyKey());failed.setClientOrderId(s.getPendingClientOrderId());
            failed.setTargetQuantity("partial-wrong-target-pending".equals(scenario)?new BigDecimal("6"):new BigDecimal("5"));
            var trigger=org.dromara.quant.runtime.telemetry.CloseTriggerFacts.from(s,new BigDecimal("10.1"),Instant.now(),"PRECHECK_MARK");
            failed.setCloseTriggerAtEpochMs(trigger.markAtEpochMs());failed.setCloseTriggerMarkPrice(trigger.markPrice());failed.setCloseTriggerLeverage(trigger.leverage());failed.setCloseTriggerReturnRate(trigger.returnRate());failed.setCloseTriggerSource(trigger.source());
            failed.setErrorMessage(ExecutionRecordService.CLOSE_PROTECTION_RECHECK_PREFIX+("partial-wrong-reason-pending".equals(scenario)?"not an exact unsent error":"派发前交易所仓位数量已变化，旧平仓未发送"));
            if("partial-sent-pending".equals(scenario))failed.setExchangeOrderId(123L);
            if("partial-missing-trigger-pending".equals(scenario))failed.setCloseTriggerMarkPrice(null);
        }
        when(executions.findWithCloseTriggerFacts(1L,failed.getIdempotencyKey())).thenReturn(failed);when(executions.findForUpdate(1L,failed.getIdempotencyKey())).thenReturn(failed);
        when(executions.findUnresolvedByStrategyInstance(3L)).thenReturn("unresolved".equals(scenario)?List.of(failed):List.of());
        when(evidence.prove(any())).thenAnswer(i->"evidence-rejected".equals(scenario)?null:new ExternalManualCloseEvidence.Proof(i.getArgument(0),List.of(),30L,List.of(31L),Instant.now()));
        when(evidence.record(any())).thenReturn(!"record-rejected".equals(scenario));
        boolean success="closed".equals(scenario)||"failed-pending".equals(scenario)||"protection-pending".equals(scenario)||"both-pending".equals(scenario)||"partial-pending".equals(scenario);
        if ("partial-pending".equals(scenario)) {
            r.setShortLegStatus("OPEN");
            assertFalse(service.reconcile(r, "LONG"));
            r.setShortLegStatus("CLOSED");
        }
        assertEquals(success,service.reconcile(r,"LONG"));
        if("partial-pending".equals(scenario)) verify(evidence).prove(argThat(scope->scope.expectedManualQuantity().compareTo(BigDecimal.TEN)==0));
        verify(rounds,times(success?1:0)).reconcileFlatPositionLeg(4L,"LONG",5L,10L,"open-key","open-client",7);
        verify(states,times(success&&pending?1:0)).markClosedClearingOtherRecovery(locked);
    }
    @ParameterizedTest
    @ValueSource(strings={"long-closed","short-closed","zero-fill-unproven","wrong-opposite-state",
        "external-fill-unproven","record-rejected","terminal-cas-conflict","wrong-version"})
    void failedOppositeAndExternalManualCloseMustProveBothWithoutStrategyAllocation(String scenario) {
        var rounds=mock(QuantStrategyHedgeRoundService.class);var states=mock(StrategyPositionStateService.class);
        var executions=mock(ExecutionRecordService.class);var positions=mock(QuantPositionMapper.class);
        var evidence=mock(ExternalManualCloseEvidence.class);var tx=mock(PlatformTransactionManager.class);
        var opening=mock(QuantStrategyHedgeOpeningCoordinator.class);
        when(tx.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        var service=new DualHedgeExternalManualCloseRecoveryService(rounds,states,executions,positions,evidence,tx,opening);
        String leg="short-closed".equals(scenario)?"SHORT":"LONG", other="LONG".equals(leg)?"SHORT":"LONG";
        var r=new QuantStrategyHedgeRound();r.setId(4L);r.setInstanceId(3L);r.setStrategyId(2L);r.setCredentialId(1L);r.setSymbol("BTCUSDT");r.setVersion(7);r.setStatus("DEGRADED");
        r.setLongLegStatus("LONG".equals(leg)?"CLOSED":"FAILED");r.setShortLegStatus("SHORT".equals(leg)?"CLOSED":"FAILED");
        if ("LONG".equals(leg)){r.setLongPositionId(5L);r.setLongOrderId(10L);}
        else {r.setShortPositionId(5L);r.setShortOrderId(10L);}
        var s=new QuantStrategyPositionState();s.setId(8L);s.setInstanceId(3L);s.setLegKey(leg);s.setDirection(leg);s.setPositionId(5L);s.setPositionCycleKey("cycle");s.setVersion(9);
        s.setOpenedAt(LocalDateTime.of(2026,12,25,1,34));s.setInitialPositionQty(BigDecimal.TEN);s.setStatus("CLOSED");s.setPositionQty(BigDecimal.ZERO);
        var noOpen=new QuantStrategyPositionState();noOpen.setInstanceId(3L);noOpen.setLegKey(other);noOpen.setDirection(other);noOpen.setStatus("CLOSED");noOpen.setPositionQty(BigDecimal.ZERO);noOpen.setInitialPositionQty(BigDecimal.ZERO);
        if ("wrong-opposite-state".equals(scenario)) noOpen.setInitialPositionQty(BigDecimal.ONE);
        var locked=new QuantStrategyPositionState();org.springframework.beans.BeanUtils.copyProperties(s,locked);
        if ("wrong-version".equals(scenario)) locked.setVersion(10);
        var pos=new QuantPosition();pos.setId(5L);pos.setCredentialId(1L);pos.setSymbol("BTCUSDT");pos.setPositionSide(leg);pos.setQuantity(BigDecimal.ZERO);
        when(states.findByInstance(3L,leg)).thenReturn(s);when(states.findByInstanceForUpdate(3L,leg)).thenReturn(locked);
        when(states.findByInstance(3L,other)).thenReturn(noOpen);when(states.findByInstanceForUpdate(3L,other)).thenReturn(noOpen);
        when(positions.selectById(5L)).thenReturn(pos);when(positions.selectOne(any())).thenReturn(pos);
        when(rounds.findByIdForUpdate(4L)).thenReturn(r);
        when(executions.findUnresolvedByStrategyInstance(3L)).thenReturn(List.of());
        when(opening.verifyFailedClosedLegForExternalClose(r,other)).thenReturn(!"zero-fill-unproven".equals(scenario));
        when(evidence.prove(any())).thenAnswer(i->"external-fill-unproven".equals(scenario)?null:new ExternalManualCloseEvidence.Proof(i.getArgument(0),List.of(),30L,List.of(31L),Instant.now()));
        when(evidence.record(any())).thenReturn(!"record-rejected".equals(scenario));
        when(rounds.finishVerifiedTerminal(r,"CLOSED")).thenReturn(!"terminal-cas-conflict".equals(scenario));
        boolean success="long-closed".equals(scenario)||"short-closed".equals(scenario);
        assertEquals(success,service.reconcile(r,leg));
        verify(rounds,times(success||"terminal-cas-conflict".equals(scenario)?1:0)).finishVerifiedTerminal(r,"CLOSED");
        verify(rounds,never()).reconcileFlatPositionLeg(anyLong(),anyString(),anyLong(),anyLong(),anyString(),anyString(),anyInt());
        verify(states,never()).markClosedClearingOtherRecovery(any());
        if ("terminal-cas-conflict".equals(scenario)) verify(tx).rollback(any());
        if ("zero-fill-unproven".equals(scenario)) verify(evidence,never()).record(any());
    }
}
