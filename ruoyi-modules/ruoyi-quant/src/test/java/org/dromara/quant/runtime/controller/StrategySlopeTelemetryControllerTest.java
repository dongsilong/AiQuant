package org.dromara.quant.runtime.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.dromara.common.satoken.utils.LoginHelper;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.runtime.controller.StrategySlopeTelemetryController;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.mapper.QuantStrategyAccountMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.strategy.service.QuantStrategyService;
import org.dromara.quant.strategy.klineslope.runtime.StrategySlopeMonitorService;
import org.dromara.quant.strategy.klineslope.runtime.StrategySlopeTelemetryHub;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class StrategySlopeTelemetryControllerTest {
    @Test
    void rejectsSlopeSubscriptionWhenCredentialIsNotBoundToStrategy() {
        StrategySlopeTelemetryHub hub = mock(StrategySlopeTelemetryHub.class);
        StrategySlopeMonitorService monitorService = mock(StrategySlopeMonitorService.class);
        QuantStrategyMapper strategyMapper = mock(QuantStrategyMapper.class);
        QuantCredentialMapper credentialMapper = mock(QuantCredentialMapper.class);
        QuantStrategyAccountMapper accountMapper = mock(QuantStrategyAccountMapper.class);
        QuantStrategyService strategyService = mock(QuantStrategyService.class);
        var controller = new StrategySlopeTelemetryController(
            hub, monitorService, strategyMapper, credentialMapper, accountMapper, strategyService
        );
        QuantStrategy strategy = new QuantStrategy();
        strategy.setId(10L);
        QuantCredential credential = new QuantCredential();
        credential.setId(20L);
        credential.setUserId(1L);
        when(strategyMapper.selectById(10L)).thenReturn(strategy);
        when(credentialMapper.selectById(20L)).thenReturn(credential);
        when(accountMapper.selectCount(any())).thenReturn(0L);

        try (MockedStatic<LoginHelper> login = mockStatic(LoginHelper.class)) {
            login.when(LoginHelper::getUserId).thenReturn(1L);
            login.when(() -> LoginHelper.isSuperAdmin(1L)).thenReturn(false);
            assertThrows(ServiceException.class, () -> controller.stream(
                mock(HttpServletRequest.class), mock(HttpServletResponse.class), 10L, 20L, "15m"
            ));
        }
        verifyNoInteractions(hub, monitorService);
    }
}
