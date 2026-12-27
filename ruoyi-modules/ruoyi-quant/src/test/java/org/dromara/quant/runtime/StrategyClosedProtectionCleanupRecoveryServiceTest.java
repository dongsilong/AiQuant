package org.dromara.quant.runtime;

import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.protection.spi.StrategyProtectionCapability;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.recovery.StrategyClosedProtectionCleanupRecoveryService;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.Mockito.*;

class StrategyClosedProtectionCleanupRecoveryServiceTest {

    @Test
    void skipsCleanupWhenInstanceStillHasAnActiveRuntime() {
        var stateService = mock(StrategyPositionStateService.class);
        var pending = new QuantStrategyPositionState();
        pending.setId(11L);
        pending.setInstanceId(7L);
        when(stateService.findClosedProtectionCleanupPending()).thenReturn(List.of(pending));
        var instanceMapper = mock(QuantStrategyInstanceMapper.class);
        var credentialMapper = mock(QuantCredentialMapper.class);
        var strategySymbolMapper = mock(QuantStrategySymbolMapper.class);
        var symbolMapper = mock(QuantSymbolMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var protectionService = mock(StrategyProtectionCapability.class);
        var service = new StrategyClosedProtectionCleanupRecoveryService(stateService, instanceMapper,
            credentialMapper, strategySymbolMapper, symbolMapper, gateway, protectionService);
        var executor = mock(java.util.concurrent.Executor.class);

        service.recover(executor, instanceId -> true);

        verify(stateService).findClosedProtectionCleanupPending();
        verifyNoInteractions(executor, instanceMapper, credentialMapper, strategySymbolMapper, symbolMapper,
            gateway, protectionService);
    }

    @Test
    void skipsCleanupWhenPersistedStateWasReplacedBeforeRecoveryRuns() {
        var stateService = mock(StrategyPositionStateService.class);
        var pending = new QuantStrategyPositionState();
        pending.setId(11L);
        pending.setInstanceId(7L);
        var latest = new QuantStrategyPositionState();
        latest.setId(12L);
        when(stateService.findClosedProtectionCleanupPending()).thenReturn(List.of(pending));
        when(stateService.findByInstance(7L)).thenReturn(latest);
        var instanceMapper = mock(QuantStrategyInstanceMapper.class);
        var credentialMapper = mock(QuantCredentialMapper.class);
        var strategySymbolMapper = mock(QuantStrategySymbolMapper.class);
        var symbolMapper = mock(QuantSymbolMapper.class);
        var gateway = mock(ExchangeGateway.class);
        var protectionService = mock(StrategyProtectionCapability.class);
        var service = new StrategyClosedProtectionCleanupRecoveryService(stateService, instanceMapper,
            credentialMapper, strategySymbolMapper, symbolMapper, gateway, protectionService);

        service.recover(Runnable::run, instanceId -> false);

        verify(stateService).findByInstance(7L);
        verifyNoInteractions(instanceMapper, credentialMapper, strategySymbolMapper, symbolMapper,
            gateway, protectionService);
    }
}
