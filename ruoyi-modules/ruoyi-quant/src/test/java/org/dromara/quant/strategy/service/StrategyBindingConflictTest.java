package org.dromara.quant.strategy.service;

import org.dromara.common.core.exception.ServiceException;
import org.dromara.common.satoken.utils.LoginHelper;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.strategy.StrategyPluginRegistry;
import org.dromara.quant.strategy.domain.*;
import org.dromara.quant.strategy.mapper.*;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyBindingConflictTest {
    private final QuantStrategyMapper mapper = mock(QuantStrategyMapper.class);
    private final QuantStrategyInstanceMapper instanceMapper = mock(QuantStrategyInstanceMapper.class);
    private final QuantStrategySymbolMapper symbolMapper = mock(QuantStrategySymbolMapper.class);
    private final QuantCredentialMapper credentialMapper = mock(QuantCredentialMapper.class);
    private final StrategyInstanceService instances = mock(StrategyInstanceService.class);
    private final QuantStrategyService service = new QuantStrategyService(mapper, mock(StrategyPluginRegistry.class), instances,
        mock(QuantStrategyAccountMapper.class), symbolMapper, credentialMapper, mock(QuantSymbolMapper.class),
        mock(QuantStrategyUserMapper.class), mock(QuantDictionaryMapper.class), instanceMapper);

    private Map<String, Object> conflict() {
        return Map.of("strategyId", 2L, "strategyName", "双向对冲策略", "credentialId", 11L, "accountName", "模拟盘", "symbol", "BTCUSDT");
    }

    private QuantStrategy strategy(String status) {
        QuantStrategy strategy = new QuantStrategy(); strategy.setId(1L); strategy.setStatus(status); return strategy;
    }

    @Test void stoppedDraftCanRetainDuplicateWithoutTakingTradingRights() {
        when(mapper.selectById(1L)).thenReturn(strategy("0"));
        assertDoesNotThrow(() -> service.assertNoConflictsIfEnabled(1L, List.of(11L), List.of(21L)));
        verify(mapper, never()).findEnabledSymbolConflicts(any(), anyList(), anyList());
    }

    @Test void enabledDuplicateRejectedAndDifferentAccountOrSymbolAllowed() {
        when(mapper.selectById(1L)).thenReturn(strategy("1"));
        when(mapper.findEnabledSymbolConflicts(1L, List.of(11L), List.of(21L))).thenReturn(List.of(conflict()));
        try (var login = mockStatic(LoginHelper.class)) {
            login.when(LoginHelper::getUserId).thenReturn(7L);
            login.when(() -> LoginHelper.isSuperAdmin(7L)).thenReturn(true);
            ServiceException error = assertThrows(ServiceException.class,
                () -> service.assertNoConflictsIfEnabled(1L, List.of(11L), List.of(21L)));
            assertTrue(error.getMessage().contains("BTCUSDT"));
            assertTrue(error.getMessage().contains("双向对冲策略"));
            assertDoesNotThrow(() -> service.assertNoConflictsIfEnabled(1L, List.of(12L), List.of(21L)));
            assertDoesNotThrow(() -> service.assertNoConflictsIfEnabled(1L, List.of(11L), List.of(22L)));
            assertDoesNotThrow(() -> service.assertNoConflictsIfEnabled(1L, List.of(), List.of(21L)));
        }
    }

    @Test void previewIsReadOnlyAndRejectsUnauthorizedCredential() {
        when(mapper.selectById(1L)).thenReturn(strategy("0"));
        QuantCredential credential = new QuantCredential(); credential.setId(11L); credential.setUserId(7L);
        when(credentialMapper.selectByIds(List.of(11L))).thenReturn(List.of(credential));
        when(mapper.findEnabledSymbolConflicts(1L, List.of(11L), List.of(21L))).thenReturn(List.of(conflict()));
        try (var login = mockStatic(LoginHelper.class)) {
            login.when(LoginHelper::getUserId).thenReturn(7L);
            login.when(() -> LoginHelper.isSuperAdmin(7L)).thenReturn(true);
            assertEquals(1, service.previewConflicts(1L, List.of(11L), List.of(21L)).size());
            assertThrows(ServiceException.class, () -> service.previewConflicts(1L, List.of(99L), List.of(21L)));
            verify(mapper, never()).lockConfigurationRows();
        }
    }

    @Test void startInstanceLocksBeforeReadAndRejectsOnlySelectedPair() {
        when(mapper.selectById(1L)).thenReturn(strategy("1"));
        QuantStrategyInstance instance = new QuantStrategyInstance(); instance.setId(31L); instance.setStrategyId(1L);
        instance.setCredentialId(11L); instance.setStrategySymbolId(41L);
        when(instanceMapper.selectById(31L)).thenReturn(instance);
        QuantStrategySymbol symbol = new QuantStrategySymbol(); symbol.setId(41L); symbol.setSymbolId(21L); symbol.setStatus("0");
        when(symbolMapper.selectById(41L)).thenReturn(symbol);
        when(mapper.findEnabledSymbolConflicts(1L, List.of(11L), List.of(21L))).thenReturn(List.of(conflict()));
        try (var login = mockStatic(LoginHelper.class)) {
            login.when(LoginHelper::getUserId).thenReturn(7L);
            login.when(() -> LoginHelper.isSuperAdmin(7L)).thenReturn(true);
            assertThrows(ServiceException.class, () -> service.startInstance(1L,31L));
            var order = inOrder(mapper);
            order.verify(mapper).lockConfigurationRows();
            order.verify(mapper).selectById(1L);
            order.verify(mapper).findEnabledSymbolConflicts(1L, List.of(11L), List.of(21L));
            verify(instances, never()).startInstance(anyLong(), anyLong());
            symbol.setSymbolId(22L);
            assertTrue(service.startInstance(1L,31L));
            verify(instances).startInstance(1L,31L);
        }
    }
}
