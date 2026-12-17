package org.dromara.quant.runtime;

import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.StrategyRuntimeExtensionCoordinator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StrategyRuntimeServiceDeletionGuardTest {
    @Mock
    private StrategyRuntimeExtensionCoordinator runtimeExtensionCoordinator;
    @Mock
    private StrategyPositionStateService stateService;
    @Mock
    private ExecutionRecordService executionRecordService;
    @Mock
    private org.dromara.quant.protection.spi.StrategyProtectionCapability protectionOrderService;
    @Mock
    private org.dromara.quant.protection.mapper.QuantProtectionOrderMapper protectionOrderMapper;
    @Mock
    private org.dromara.quant.exchange.ExchangeGateway exchangeGateway;
    @Mock
    private org.dromara.quant.execution.TradeExecutionApplicationService tradeExecutionApplicationService;
    private StrategyRuntimeDeletionGuardService service;

    @BeforeEach
    void setUp() {
        service = new StrategyRuntimeDeletionGuardService(
            runtimeExtensionCoordinator, protectionOrderService, stateService, executionRecordService);
    }

    @Test
    void unresolvedPersistedExecutionPreventsStrategyDeletion() {
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setId(99L);
        when(runtimeExtensionCoordinator.unresolvedInstanceIds()).thenReturn(Set.of());
        when(stateService.findUnclosed()).thenReturn(List.of());
        when(executionRecordService.findUnresolvedByStrategyInstance(10L)).thenReturn(List.of(record));

        assertTrue(service.hasUnresolvedPositionFacts(Set.of(10L), Set.of(), java.util.Map.of()));
    }

    @Test
    void unresolvedExtensionFactsAreCheckedOnlyForTheOwningPlugin() {
        when(runtimeExtensionCoordinator.unresolvedInstanceIds("dual_hedge_slope")).thenReturn(Set.of(10L));

        assertTrue(service.hasUnresolvedPositionFacts(Set.of(10L), "dual_hedge_slope", java.util.Map.of()));

        org.mockito.Mockito.verify(runtimeExtensionCoordinator).unresolvedInstanceIds("dual_hedge_slope");
        org.mockito.Mockito.verify(runtimeExtensionCoordinator, org.mockito.Mockito.never()).unresolvedInstanceIds();
    }

    @Test
    void unresolvedProtectionOrderPreventsStrategyDeletion() {
        when(runtimeExtensionCoordinator.unresolvedInstanceIds()).thenReturn(Set.of());
        when(protectionOrderService.hasUnresolvedOrdersForInstances(Set.of(10L))).thenReturn(true);

        assertTrue(service.hasUnresolvedPositionFacts(Set.of(10L), Set.of(), java.util.Map.of()));
    }

    @Test
    void activeProtectionOrderQueryDetectsUnresolvedInstanceOwnership() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "test"),
            org.dromara.quant.protection.domain.QuantProtectionOrder.class);
        when(protectionOrderMapper.selectCount(any())).thenReturn(1L);
        var service = new org.dromara.quant.protection.ProtectionOrderService(
            exchangeGateway, protectionOrderMapper, tradeExecutionApplicationService);

        assertTrue(service.hasUnresolvedOrdersForInstances(Set.of(10L)));
        org.mockito.Mockito.verify(protectionOrderMapper).selectCount(any());
    }

    @Test
    void emptyInstanceSetDoesNotQueryProtectionOrders() {
        var service = new org.dromara.quant.protection.ProtectionOrderService(
            exchangeGateway, protectionOrderMapper, tradeExecutionApplicationService);

        assertFalse(service.hasUnresolvedOrdersForInstances(Set.of()));
        org.mockito.Mockito.verify(protectionOrderMapper, org.mockito.Mockito.never()).selectCount(any());
    }

    @Test
    void strategyLevelUnresolvedExecutionBlocksDeletionWithoutInstanceRows() {
        QuantExecutionRecord record = new QuantExecutionRecord();
        record.setId(99L);
        when(executionRecordService.findUnresolvedByStrategy(20L)).thenReturn(List.of(record));

        assertTrue(service.hasUnresolvedPositionFacts(Set.of(), "kline_slope_rate", 20L, java.util.Map.of()));
    }

    @Test
    void strategyLevelUnresolvedProtectionBlocksDeletionWithoutInstanceRows() {
        when(executionRecordService.findUnresolvedByStrategy(20L)).thenReturn(List.of());
        when(protectionOrderService.hasUnresolvedOrdersForStrategy(20L)).thenReturn(true);

        assertTrue(service.hasUnresolvedPositionFacts(Set.of(), "kline_slope_rate", 20L, java.util.Map.of()));
    }

    @Test
    void unresolvedStrategyExtensionFactsBlockDeletionEvenWhenInstanceRowsAreMissing() {
        when(executionRecordService.findUnresolvedByStrategy(20L)).thenReturn(List.of());
        when(protectionOrderService.hasUnresolvedOrdersForStrategy(20L)).thenReturn(false);
        when(runtimeExtensionCoordinator.hasUnresolvedFactsForStrategy("dual_hedge_slope", 20L))
            .thenReturn(true);

        assertTrue(service.hasUnresolvedPositionFacts(Set.of(), "dual_hedge_slope", 20L, java.util.Map.of()));
    }

    @Test
    void resolvedInstanceWithoutPositionOrExecutionFactsCanBeDeleted() {
        when(runtimeExtensionCoordinator.unresolvedInstanceIds()).thenReturn(Set.of());
        when(stateService.findUnclosed()).thenReturn(List.of());
        when(protectionOrderService.hasUnresolvedOrdersForInstances(Set.of(10L))).thenReturn(false);
        when(executionRecordService.findUnresolvedByStrategyInstance(10L)).thenReturn(List.of());

        assertFalse(service.hasUnresolvedPositionFacts(Set.of(10L), Set.of(), java.util.Map.of()));
    }
}
