package org.dromara.quant.strategy.service;

import org.dromara.common.core.exception.ServiceException;
import org.dromara.common.satoken.utils.LoginHelper;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.strategy.StrategyPluginRegistry;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.mapper.QuantDictionaryMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyAccountMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyUserMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class QuantStrategyServiceDeleteTest {
    @Mock
    private QuantStrategyMapper mapper;
    @Mock
    private StrategyPluginRegistry pluginRegistry;
    @Mock
    private StrategyInstanceService instanceService;
    @Mock
    private QuantStrategyAccountMapper accountMapper;
    @Mock
    private QuantStrategySymbolMapper symbolMapper;
    @Mock
    private QuantCredentialMapper credentialMapper;
    @Mock
    private QuantSymbolMapper quantSymbolMapper;
    @Mock
    private QuantStrategyUserMapper userMapper;
    @Mock
    private QuantDictionaryMapper dictionaryMapper;
    @InjectMocks
    private QuantStrategyService service;

    @Test
    void runningStrategyCannotChangePluginEvenWithoutOtherParameterChanges() {
        QuantStrategy old = new QuantStrategy();
        old.setId(10L); old.setStatus("1"); old.setPluginCode("ma_cross_step");
        QuantStrategy replacement = new QuantStrategy();
        replacement.setId(10L); replacement.setPluginCode("kline_slope_rate");
        when(mapper.selectById(10L)).thenReturn(old);
        try (MockedStatic<LoginHelper> login = mockStatic(LoginHelper.class)) {
            login.when(LoginHelper::getUserId).thenReturn(1L);
            login.when(() -> LoginHelper.isSuperAdmin(1L)).thenReturn(true);
            assertThrows(ServiceException.class, () -> service.update(replacement));
        }
        verify(mapper, never()).updateById(any(QuantStrategy.class));
    }

    @Test
    void stoppedStrategyCannotChangePluginWhileOldPluginRecoveryFactsRemain() {
        QuantStrategy old = new QuantStrategy();
        old.setId(10L); old.setStatus("0"); old.setPluginCode("ma_cross_step");
        QuantStrategy replacement = new QuantStrategy();
        replacement.setId(10L); replacement.setPluginCode("kline_slope_rate"); replacement.setPluginVersion("1");
        when(mapper.selectById(10L)).thenReturn(old);
        doThrow(new ServiceException("unresolved facts")).when(instanceService).assertNoOpenPositionFacts(10L, "ma_cross_step");
        try (MockedStatic<LoginHelper> login = mockStatic(LoginHelper.class)) {
            login.when(LoginHelper::getUserId).thenReturn(1L);
            login.when(() -> LoginHelper.isSuperAdmin(1L)).thenReturn(true);
            assertThrows(ServiceException.class, () -> service.update(replacement));
        }
        verify(instanceService).assertNoOpenPositionFacts(10L, "ma_cross_step");
        verify(mapper, never()).updateById(any(QuantStrategy.class));
    }

    @Test
    void deletionRejectsStrategyWithUnresolvedPositionFactsAfterPersistentlyStoppingInstances() {
        QuantStrategy strategy = new QuantStrategy();
        strategy.setId(10L);
        strategy.setStatus("0");
        strategy.setPluginCode("kline_slope_rate");
        when(mapper.selectById(10L)).thenReturn(strategy);
        doThrow(new ServiceException("持仓事实未清理"))
            .when(instanceService).assertNoOpenPositionFacts(10L, "kline_slope_rate");

        try (MockedStatic<LoginHelper> login = mockStatic(LoginHelper.class)) {
            login.when(LoginHelper::getUserId).thenReturn(1L);
            login.when(() -> LoginHelper.isSuperAdmin(1L)).thenReturn(true);

            assertThrows(ServiceException.class, () -> service.delete(List.of(10L)));
        }

        org.mockito.InOrder order = inOrder(instanceService);
        order.verify(instanceService).stopForDeletion(10L);
        order.verify(instanceService).assertNoOpenPositionFacts(10L, "kline_slope_rate");
        verify(mapper, never()).deleteByIds(any());
    }

    @Test
    void deletionStopsInstancesAndRemovesStrategyAfterPositionFactsAreResolved() {
        QuantStrategy strategy = new QuantStrategy();
        strategy.setId(10L);
        strategy.setStatus("0");
        strategy.setPluginCode("kline_slope_rate");
        when(mapper.selectById(10L)).thenReturn(strategy);
        when(mapper.deleteByIds(List.of(10L))).thenReturn(1);

        try (MockedStatic<LoginHelper> login = mockStatic(LoginHelper.class)) {
            login.when(LoginHelper::getUserId).thenReturn(1L);
            login.when(() -> LoginHelper.isSuperAdmin(1L)).thenReturn(true);

            assertTrue(service.delete(List.of(10L)));
        }

        org.mockito.InOrder order = inOrder(instanceService);
        order.verify(instanceService).stopForDeletion(10L);
        order.verify(instanceService).assertNoOpenPositionFacts(10L, "kline_slope_rate");
        verify(instanceService, never()).stop(10L);
        verify(mapper).deleteByIds(List.of(10L));
    }

    @Test
    void deletionRejectsRunningStrategyBeforeCheckingOrReleasingItsInstances() {
        QuantStrategy strategy = new QuantStrategy();
        strategy.setId(10L);
        strategy.setStatus("1");
        when(mapper.selectById(10L)).thenReturn(strategy);

        try (MockedStatic<LoginHelper> login = mockStatic(LoginHelper.class)) {
            login.when(LoginHelper::getUserId).thenReturn(1L);
            login.when(() -> LoginHelper.isSuperAdmin(1L)).thenReturn(true);

            assertThrows(ServiceException.class, () -> service.delete(List.of(10L)));
        }

        verify(instanceService, never()).stopForDeletion(any());
        verify(instanceService, never()).assertNoOpenPositionFacts(any(), any());
        verify(instanceService, never()).stop(any());
        verify(mapper, never()).deleteByIds(any());
    }
}
