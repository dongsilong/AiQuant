package org.dromara.quant.strategy.dualhedge;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.execution.LiveOrderDispatcher;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.dromara.quant.execution.TradingPreparationService;
import org.dromara.quant.market.MarketStreamHub;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.runtime.coordination.StrategyRuntimeLeaseService;
import org.dromara.quant.strategy.dualhedge.DualHedgeRuntimeAdmissionFactsService;
import org.dromara.quant.strategy.spi.StrategyRuntimeInstanceContext;
import org.dromara.quant.strategy.StrategyPluginRegistry;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgePositionExitMonitor;
import org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgeRuntimeRecoveryCoordinator;
import org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgeEntryRoundFactory;
import org.dromara.quant.strategy.dualhedge.hedge.service.DualHedgeOpenReservationConsumer;
import org.dromara.quant.strategy.dualhedge.hedge.service.QuantStrategyHedgeRoundService;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ClassPathBeanDefinitionScanner;
import org.springframework.core.type.filter.AssignableTypeFilter;
import org.springframework.stereotype.Service;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DualHedgeStrategyRuntimePluginTest {

    @Test
    void productionRuntimeOwnsPositionMarketSubscriptionUntilInstanceContextCloses() throws Exception {
        StrategyRuntimeLeaseService leaseService = mock(StrategyRuntimeLeaseService.class);
        TradeExecutionApplicationService executionService = mock(TradeExecutionApplicationService.class);
        TradingPreparationService preparationService = mock(TradingPreparationService.class);
        QuantStrategySymbolMapper strategySymbolMapper = mock(QuantStrategySymbolMapper.class);
        QuantSymbolMapper symbolMapper = mock(QuantSymbolMapper.class);
        DualHedgeSignalSession signalSession = mock(DualHedgeSignalSession.class);
        DualHedgeEntryRoundFactory entryRoundFactory = mock(DualHedgeEntryRoundFactory.class);
        DualHedgeOpenReservationConsumer openReservationConsumer = mock(DualHedgeOpenReservationConsumer.class);
        QuantStrategyHedgeRoundService roundService = mock(QuantStrategyHedgeRoundService.class);
        DualHedgeRuntimeRecoveryCoordinator recoveryCoordinator = mock(DualHedgeRuntimeRecoveryCoordinator.class);
        DualHedgeRuntimeAdmissionFactsService admissionFactsService =
            mock(DualHedgeRuntimeAdmissionFactsService.class);
        MarketStreamHub marketStreamHub = mock(MarketStreamHub.class);
        AutoCloseable subscription = mock(AutoCloseable.class);
        DualHedgePositionExitMonitor exitMonitor = mock(DualHedgePositionExitMonitor.class);

        when(exitMonitor.hasOpenPositions(11L)).thenReturn(true);
        when(marketStreamHub.subscribe(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), any(), any()))
            .thenReturn(subscription);

        QuantCredential credential = mock(QuantCredential.class);
        when(credential.getCredentialRuntimeVersion()).thenReturn(1L);
        when(credential.getRunMode()).thenReturn("TESTNET");
        when(executionService.requireCredential(22L)).thenReturn(credential);

        QuantStrategy strategy = mock(QuantStrategy.class);
        when(strategy.getId()).thenReturn(22L);
        QuantStrategyInstance instance = mock(QuantStrategyInstance.class);
        when(instance.getId()).thenReturn(11L);
        when(instance.getCredentialId()).thenReturn(22L);
        when(instance.getStrategySymbolId()).thenReturn(33L);

        QuantStrategySymbol binding = mock(QuantStrategySymbol.class);
        when(binding.getStrategyId()).thenReturn(22L);
        when(binding.getSymbolId()).thenReturn(44L);
        when(strategySymbolMapper.selectById(33L)).thenReturn(binding);
        QuantSymbol symbol = mock(QuantSymbol.class);
        when(symbol.getSymbol()).thenReturn("BTCUSDT");
        when(symbolMapper.selectById(44L)).thenReturn(symbol);

        DualHedgePositionMonitorSession positionMonitorSession =
            new DualHedgePositionMonitorSession(new DualHedgeMarketDataSubscription(marketStreamHub), exitMonitor);
        DualHedgeStrategyRuntimePlugin plugin = new DualHedgeStrategyRuntimePlugin(
            leaseService, executionService, preparationService, strategySymbolMapper, symbolMapper,
            signalSession, entryRoundFactory, openReservationConsumer, positionMonitorSession,
            roundService, recoveryCoordinator, admissionFactsService);
        StrategyRuntimeInstanceContext context = new StrategyRuntimeInstanceContext(11L, 22L, 33L);

        assertTrue(plugin.ensureRuntime(instance, strategy, Map.of(),
            new org.dromara.quant.strategy.spi.StrategyRuntimeExtension.RuntimeAdmission(false, true), context));

        verify(marketStreamHub).subscribe(eq("TESTNET"), eq("BTCUSDT"), eq("15m"), any(), any());
        plugin.stopInstance(11L);
        verify(subscription, org.mockito.Mockito.never()).close();

        context.close();

        verify(subscription).close();
        verify(signalSession).stop(context);
    }

    @Test
    void springComponentScanDiscoversProductionDualHedgeRuntimePluginAsIndependentExtension() {
        try (AnnotationConfigApplicationContext applicationContext = new AnnotationConfigApplicationContext()) {
            applicationContext.registerBean(StrategyRuntimeLeaseService.class,
                () -> mock(StrategyRuntimeLeaseService.class));
            applicationContext.getBeanFactory().registerSingleton("tradeExecutionApplicationService",
                mock(TradeExecutionApplicationService.class));
            applicationContext.getBeanFactory().registerSingleton("liveOrderDispatcher",
                mock(LiveOrderDispatcher.class));
            applicationContext.registerBean(TradingPreparationService.class,
                () -> mock(TradingPreparationService.class));
            applicationContext.registerBean(QuantStrategySymbolMapper.class,
                () -> mock(QuantStrategySymbolMapper.class));
            applicationContext.registerBean(QuantSymbolMapper.class,
                () -> mock(QuantSymbolMapper.class));
            applicationContext.registerBean(DualHedgeSignalSession.class,
                () -> mock(DualHedgeSignalSession.class));
            applicationContext.registerBean(DualHedgePositionMonitorSession.class,
                () -> mock(DualHedgePositionMonitorSession.class));
            applicationContext.registerBean(MarketStreamHub.class,
                () -> mock(MarketStreamHub.class));
            applicationContext.registerBean(DualHedgePositionExitMonitor.class,
                () -> mock(DualHedgePositionExitMonitor.class));
            applicationContext.registerBean(DualHedgeEntryRoundFactory.class,
                () -> mock(DualHedgeEntryRoundFactory.class));
            applicationContext.registerBean(DualHedgeOpenReservationConsumer.class,
                () -> mock(DualHedgeOpenReservationConsumer.class));
            applicationContext.registerBean(QuantStrategyHedgeRoundService.class,
                () -> mock(QuantStrategyHedgeRoundService.class));
            applicationContext.registerBean(DualHedgeRuntimeRecoveryCoordinator.class,
                () -> mock(DualHedgeRuntimeRecoveryCoordinator.class));
            applicationContext.registerBean(DualHedgeRuntimeAdmissionFactsService.class,
                () -> mock(DualHedgeRuntimeAdmissionFactsService.class));
            applicationContext.registerBean(StrategyPluginRegistry.class);
            assertTrue(DualHedgeStrategyRuntimePlugin.class.isAnnotationPresent(Service.class));
            ClassPathBeanDefinitionScanner scanner = new ClassPathBeanDefinitionScanner(applicationContext, false);
            scanner.addIncludeFilter(new AssignableTypeFilter(DualHedgeStrategyRuntimePlugin.class));
            scanner.scan("org.dromara.quant.strategy.dualhedge");
            applicationContext.refresh();

            DualHedgeStrategyRuntimePlugin plugin =
                applicationContext.getBean(DualHedgeStrategyRuntimePlugin.class);
            StrategyPluginRegistry registry = applicationContext.getBean(StrategyPluginRegistry.class);
            assertSame(plugin, registry.require(DualHedgeSlopeSignalEvaluator.CODE));
            assertTrue(registry.runtimeExtensions().contains(plugin));
        }
    }

}
