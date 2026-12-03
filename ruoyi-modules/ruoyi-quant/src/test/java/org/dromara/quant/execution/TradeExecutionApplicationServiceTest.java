package org.dromara.quant.execution;

import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.paper.PaperTradingService;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.risk.RiskDecisionService;
import org.dromara.quant.risk.mapper.QuantRiskConfigMapper;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

@Tag("dev")
class TradeExecutionApplicationServiceTest {
    @Test
    void preflightFailureWithoutExistingExecutionRecordIsDefinitelyNotSent() {
        var credentials = mock(QuantCredentialMapper.class);
        var executionPort = mock(TradeExecutionPort.class);
        var executionRecords = mock(ExecutionRecordService.class);
        when(executionRecords.find(1L, "round:LONG:OPEN")).thenReturn(null);
        var service = service(credentials, executionPort, executionRecords);

        var failure = assertThrows(ExecutionOutcomeException.class, () -> service.openByRuntimeWithOutcomeClassification(
            1L, 2L, 3L, "BTCUSDT", "BUY", "LONG", BigDecimal.ONE, BigDecimal.TEN,
            10, "ISOLATED", "round:LONG:OPEN", Instant.parse("2026-11-25T07:00:00Z"), 1L, "round:LONG"));

        assertEquals(ExecutionOutcomeException.Outcome.NOT_SENT, failure.outcome());
        assertEquals(ExecutionOutcomeException.Stage.APPLICATION_PREFLIGHT, failure.stage());
        verify(executionPort, never()).open(any());
        verify(executionPort, never()).openWithOutcomeClassification(any());
    }

    @Test
    void preflightFailureWithExistingUnresolvedExecutionRecordRemainsUnknown() {
        var credentials = mock(QuantCredentialMapper.class);
        var executionPort = mock(TradeExecutionPort.class);
        var executionRecords = mock(ExecutionRecordService.class);
        var existing = new QuantExecutionRecord();
        existing.setExecutionStatus("UNKNOWN");
        when(executionRecords.find(1L, "round:LONG:OPEN")).thenReturn(existing);
        var service = service(credentials, executionPort, executionRecords);

        var failure = assertThrows(ExecutionOutcomeException.class, () -> service.openByRuntimeWithOutcomeClassification(
            1L, 2L, 3L, "BTCUSDT", "BUY", "LONG", BigDecimal.ONE, BigDecimal.TEN,
            10, "ISOLATED", "round:LONG:OPEN", Instant.parse("2026-11-25T07:00:00Z"), 1L, "round:LONG"));

        assertEquals(ExecutionOutcomeException.Outcome.UNKNOWN, failure.outcome());
        assertEquals(ExecutionOutcomeException.Stage.IDEMPOTENCY_RESERVATION, failure.stage());
        verify(executionPort, never()).open(any());
        verify(executionPort, never()).openWithOutcomeClassification(any());
    }

    @Test
    void preflightFailureWhenExecutionRecordLookupFailsRemainsUnknown() {
        var credentials = mock(QuantCredentialMapper.class);
        var executionPort = mock(TradeExecutionPort.class);
        var executionRecords = mock(ExecutionRecordService.class);
        when(executionRecords.find(1L, "round:LONG:OPEN")).thenThrow(new IllegalStateException("database unavailable"));
        var service = service(credentials, executionPort, executionRecords);

        var failure = assertThrows(ExecutionOutcomeException.class, () -> service.openByRuntimeWithOutcomeClassification(
            1L, 2L, 3L, "BTCUSDT", "BUY", "LONG", BigDecimal.ONE, BigDecimal.TEN,
            10, "ISOLATED", "round:LONG:OPEN", Instant.parse("2026-11-25T07:00:00Z"), 1L, "round:LONG"));

        assertEquals(ExecutionOutcomeException.Outcome.UNKNOWN, failure.outcome());
        assertEquals(ExecutionOutcomeException.Stage.IDEMPOTENCY_RESERVATION, failure.stage());
        verify(executionPort, never()).open(any());
        verify(executionPort, never()).openWithOutcomeClassification(any());
    }

    @Test
    void regularStrategyOpenByRuntimeKeepsOriginalPreflightExceptionType() {
        var credentials = mock(QuantCredentialMapper.class);
        var executionPort = mock(TradeExecutionPort.class);
        var executionRecords = mock(ExecutionRecordService.class);
        var service = service(credentials, executionPort, executionRecords);

        assertThrows(org.dromara.common.core.exception.ServiceException.class, () -> service.openByRuntime(
            1L, 2L, 3L, "BTCUSDT", "BUY", "LONG", BigDecimal.ONE, BigDecimal.TEN,
            10, "ISOLATED", "regular:OPEN", Instant.parse("2026-11-25T07:00:00Z"), 1L, "regular:LONG"));
        verify(executionRecords, never()).find(any(), anyString());
        verify(executionPort, never()).open(any());
        verify(executionPort, never()).openWithOutcomeClassification(any());
    }

    private static TradeExecutionApplicationService service(QuantCredentialMapper credentials,
                                                              TradeExecutionPort executionPort,
                                                              ExecutionRecordService executionRecords) {
        return new TradeExecutionApplicationService(
            credentials,
            mock(QuantSymbolMapper.class),
            mock(QuantRiskConfigMapper.class),
            mock(RiskDecisionService.class),
            executionPort,
            executionRecords,
            new QuantProperties(),
            mock(ExchangeGateway.class),
            mock(QuantPositionMapper.class),
            mock(PaperTradingService.class),
            mock(TradingPreparationService.class)
        );
    }
}
