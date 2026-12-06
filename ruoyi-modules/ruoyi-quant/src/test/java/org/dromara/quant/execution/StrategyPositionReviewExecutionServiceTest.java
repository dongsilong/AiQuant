package org.dromara.quant.execution;

import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.execution.mapper.StrategyFillJournalMapper;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyPositionReviewExecutionServiceTest {
    private final StrategyPositionReviewService reviews = mock(StrategyPositionReviewService.class);
    private final QuantCredentialMapper credentials = mock(QuantCredentialMapper.class);
    private final QuantOrderMapper orders = mock(QuantOrderMapper.class);
    private final ExchangeGateway exchange = mock(ExchangeGateway.class);
    private final StrategyFillJournalService journal = mock(StrategyFillJournalService.class);
    private final StrategyFillJournalMapper journalMapper = mock(StrategyFillJournalMapper.class);
    private final StrategyFillAllocationMapper allocations = mock(StrategyFillAllocationMapper.class);
    private final StrategyPositionReviewExecutionService service =
        new StrategyPositionReviewExecutionService(reviews, credentials, orders, exchange, journal, journalMapper, allocations);

    private StrategyPositionReviewService.CaseDetails details(String reviewType) {
        return new StrategyPositionReviewService.CaseDetails("123", "20", "30", "40", "50",
            "cycle-1", "BTCUSDT", "LONG", reviewType, "101", "202",
            "1.0", "2026-12-06 00:00:00", "2", "3", "a".repeat(64),
            "b".repeat(64), "c".repeat(64), "APPROVED", "2026-12-06 00:00:00", "2026-12-06 00:01:00");
    }

    @Test
    void externalAdjustmentCannotEnterStrategyFillExecutor() {
        when(reviews.findCase(123L, 3L)).thenReturn(details("EXTERNAL_ADJUSTMENT"));

        assertThrows(IllegalStateException.class,
            () -> service.execute(123L, 3L, 120, "a".repeat(64), "b".repeat(64)));

        verify(reviews, never()).claimExecution(anyLong(), anyLong(), anyInt(), anyString(), anyString());
        verifyNoInteractions(credentials, orders, exchange, journal, journalMapper, allocations);
    }

    @Test
    void missingCredentialFailsClaimedExecutionWithoutQueryingExchange() {
        when(reviews.findCase(123L, 3L)).thenReturn(details("STRATEGY_FILL"));
        when(reviews.claimExecution(123L, 3L, 120, "a".repeat(64), "b".repeat(64)))
            .thenReturn(new StrategyPositionReviewService.ExecutionClaim("123", "claim-token", 120));

        assertThrows(IllegalStateException.class,
            () -> service.execute(123L, 3L, 120, "a".repeat(64), "b".repeat(64)));

        verify(credentials).selectById(20L);
        verify(reviews).failExecution(123L, 3L, "claim-token",
            "交易凭证不存在、未启用或不具备安全的真实交易查询配置", "a".repeat(64), "b".repeat(64));
        verifyNoInteractions(orders, exchange, journal, journalMapper, allocations);
    }
}
