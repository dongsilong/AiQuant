package org.dromara.quant.execution;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.execution.mapper.StrategyFillJournalMapper;
import org.dromara.quant.order.domain.QuantOrder;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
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
    @Test
    void exactCompleteExchangeFillAndCloseAllocationFinalizeReview() {
        when(reviews.findCase(123L, 3L)).thenReturn(details("STRATEGY_FILL"));
        when(reviews.claimExecution(123L, 3L, 120, "a".repeat(64), "b".repeat(64)))
            .thenReturn(new StrategyPositionReviewService.ExecutionClaim("123", "claim-token", 120));
        QuantCredential credential = new QuantCredential();
        credential.setId(20L);
        credential.setStatus("0");
        credential.setRunMode("TESTNET");
        credential.setApiKey("api-key");
        credential.setSecretKey("secret-key");
        credential.setSignatureType("HMAC");
        when(credentials.selectById(20L)).thenReturn(credential);
        QuantOrder order = new QuantOrder();
        order.setCredentialId(20L);
        order.setStrategyId(30L);
        order.setStrategyInstanceId(40L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setExchangeCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));
        when(orders.selectOne(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class))).thenReturn(order);
        Instant tradeTime = Instant.now();
        ExchangeGateway.TradeSnapshot fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L,
            "SELL", new BigDecimal("1.0"), new BigDecimal("101.5"), new BigDecimal("0.01"),
            new BigDecimal("1.5"), tradeTime, "USDT", "BOTH");
        when(exchange.queryTradesByOrderComplete(any(), eq("BTCUSDT"), eq(202L), any())).thenReturn(List.of(fill));
        when(journal.attribute(fill, order, 20L)).thenReturn("ATTRIBUTED");
        StrategyFillJournalRecord raw = new StrategyFillJournalRecord();
        raw.setExchangeOrderId(202L);
        raw.setAttributionStatus("ATTRIBUTED");
        when(journalMapper.selectByKey(20L, "BTCUSDT", 101L)).thenReturn(raw);
        when(allocations.getAllocation(20L, "BTCUSDT", 101L)).thenReturn(Map.ofEntries(
            Map.entry("strategy_id", 30L), Map.entry("strategy_instance_id", 40L),
            Map.entry("exchange_order_id", 202L), Map.entry("allocated_qty", new BigDecimal("1.0")),
            Map.entry("allocated_price", new BigDecimal("101.5")), Map.entry("allocated_fee", new BigDecimal("0.01")),
            Map.entry("allocated_fee_asset", "USDT"), Map.entry("realized_pnl", new BigDecimal("1.5")),
            Map.entry("side", "SELL"), Map.entry("position_side", "LONG"),
            Map.entry("fill_role", "CLOSE"), Map.entry("position_cycle_key", "cycle-1")));

        service.execute(123L, 3L, 120, "a".repeat(64), "b".repeat(64));

        verify(exchange).queryTradesByOrderComplete(any(), eq("BTCUSDT"), eq(202L), any());
        verify(journal).attribute(fill, order, 20L);
        verify(reviews).completeExecution(eq(123L), eq(3L), eq("claim-token"), anyString(),
            eq("a".repeat(64)), eq("b".repeat(64)));
    }

    @Test
    void duplicateRequestedTradeInCompleteHistoryCannotFinalize() {
        when(reviews.findCase(123L, 3L)).thenReturn(details("STRATEGY_FILL"));
        when(reviews.claimExecution(123L, 3L, 120, "a".repeat(64), "b".repeat(64)))
            .thenReturn(new StrategyPositionReviewService.ExecutionClaim("123", "claim-token", 120));
        QuantCredential credential = new QuantCredential();
        credential.setId(20L);
        credential.setStatus("0");
        credential.setRunMode("TESTNET");
        credential.setApiKey("api-key");
        credential.setSecretKey("secret-key");
        credential.setSignatureType("HMAC");
        when(credentials.selectById(20L)).thenReturn(credential);
        QuantOrder order = new QuantOrder();
        order.setCredentialId(20L);
        order.setStrategyId(30L);
        order.setStrategyInstanceId(40L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setExchangeCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));
        when(orders.selectOne(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class))).thenReturn(order);
        ExchangeGateway.TradeSnapshot fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L,
            "SELL", BigDecimal.ONE, new BigDecimal("101.5"), new BigDecimal("0.01"),
            new BigDecimal("1.5"), Instant.now(), "USDT", "BOTH");
        when(exchange.queryTradesByOrderComplete(any(), eq("BTCUSDT"), eq(202L), any())).thenReturn(List.of(fill, fill));

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.execute(123L, 3L, 120, "a".repeat(64), "b".repeat(64)));

        verify(reviews, never()).completeExecution(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
        verify(reviews).failExecution(eq(123L), eq(3L), eq("claim-token"), anyString(),
            eq("a".repeat(64)), eq("b".repeat(64)));
        verifyNoInteractions(journal, journalMapper, allocations);
    }
 

    @Test
    void retriesFinalizationWithAlreadyAttributedJournalAndExistingAllocation() {
        when(reviews.findCase(123L, 3L)).thenReturn(details("STRATEGY_FILL"));
        when(reviews.claimExecution(123L, 3L, 120, "a".repeat(64), "b".repeat(64)))
            .thenReturn(new StrategyPositionReviewService.ExecutionClaim("123", "claim-token-1", 120),
                new StrategyPositionReviewService.ExecutionClaim("123", "claim-token-2", 120));
        QuantCredential credential = new QuantCredential();
        credential.setId(20L);
        credential.setStatus("0");
        credential.setRunMode("TESTNET");
        credential.setApiKey("api-key");
        credential.setSecretKey("secret-key");
        credential.setSignatureType("HMAC");
        when(credentials.selectById(20L)).thenReturn(credential);
        QuantOrder order = new QuantOrder();
        order.setCredentialId(20L);
        order.setStrategyId(30L);
        order.setStrategyInstanceId(40L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setExchangeCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));
        when(orders.selectOne(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class)))
            .thenReturn(order);
        ExchangeGateway.TradeSnapshot fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L,
            "SELL", BigDecimal.ONE, new BigDecimal("101.5"), new BigDecimal("0.01"),
            new BigDecimal("1.5"), Instant.now(), "USDT", "BOTH");
        when(exchange.queryTradesByOrderComplete(any(), eq("BTCUSDT"), eq(202L), any())).thenReturn(List.of(fill));
        when(journal.attribute(fill, order, 20L)).thenReturn("ATTRIBUTED");
        StrategyFillJournalRecord raw = new StrategyFillJournalRecord();
        raw.setExchangeOrderId(202L);
        raw.setAttributionStatus("ATTRIBUTED");
        when(journalMapper.selectByKey(20L, "BTCUSDT", 101L)).thenReturn(raw);
        when(allocations.getAllocation(20L, "BTCUSDT", 101L)).thenReturn(Map.ofEntries(
            Map.entry("strategy_id", 30L), Map.entry("strategy_instance_id", 40L),
            Map.entry("exchange_order_id", 202L), Map.entry("allocated_qty", BigDecimal.ONE),
            Map.entry("allocated_price", new BigDecimal("101.5")), Map.entry("allocated_fee", new BigDecimal("0.01")),
            Map.entry("allocated_fee_asset", "USDT"), Map.entry("realized_pnl", new BigDecimal("1.5")),
            Map.entry("side", "SELL"), Map.entry("position_side", "LONG"),
            Map.entry("fill_role", "CLOSE"), Map.entry("position_cycle_key", "cycle-1")));
        doThrow(new IllegalStateException("首次最终 CAS 失败")).doNothing()
            .when(reviews).completeExecution(eq(123L), eq(3L), anyString(), anyString(),
                eq("a".repeat(64)), eq("b".repeat(64)));

        assertThrows(IllegalStateException.class,
            () -> service.execute(123L, 3L, 120, "a".repeat(64), "b".repeat(64)));
        service.execute(123L, 3L, 120, "a".repeat(64), "b".repeat(64));

        verify(journal, times(2)).attribute(fill, order, 20L);
        verify(journalMapper, times(2)).selectByKey(20L, "BTCUSDT", 101L);
        verify(allocations, times(2)).getAllocation(20L, "BTCUSDT", 101L);
        verify(reviews, times(2)).completeExecution(eq(123L), eq(3L), anyString(), anyString(),
            eq("a".repeat(64)), eq("b".repeat(64)));
        verify(reviews).failExecution(eq(123L), eq(3L), eq("claim-token-1"),
            eq("首次最终 CAS 失败"), eq("a".repeat(64)), eq("b".repeat(64)));
    }

    @Test
    void fillQuantityCannotExceedReviewedPositionSnapshot() {
        when(reviews.findCase(123L, 3L)).thenReturn(details("STRATEGY_FILL"));
        when(reviews.claimExecution(123L, 3L, 120, "a".repeat(64), "b".repeat(64)))
            .thenReturn(new StrategyPositionReviewService.ExecutionClaim("123", "claim-token", 120));
        QuantCredential credential = new QuantCredential();
        credential.setId(20L);
        credential.setStatus("0");
        credential.setRunMode("TESTNET");
        credential.setApiKey("api-key");
        credential.setSecretKey("secret-key");
        credential.setSignatureType("HMAC");
        when(credentials.selectById(20L)).thenReturn(credential);
        QuantOrder order = new QuantOrder();
        order.setCredentialId(20L);
        order.setStrategyId(30L);
        order.setStrategyInstanceId(40L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(202L);
        order.setExchangeCreatedAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));
        when(orders.selectOne(any(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class))).thenReturn(order);
        ExchangeGateway.TradeSnapshot fill = new ExchangeGateway.TradeSnapshot("BTCUSDT", 101L, 202L,
            "SELL", new BigDecimal("1.1"), new BigDecimal("101.5"), new BigDecimal("0.01"),
            new BigDecimal("1.5"), Instant.now(), "USDT", "BOTH");
        when(exchange.queryTradesByOrderComplete(any(), eq("BTCUSDT"), eq(202L), any())).thenReturn(List.of(fill));

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> service.execute(123L, 3L, 120, "a".repeat(64), "b".repeat(64)));

        verifyNoInteractions(journal, journalMapper, allocations);
        verify(reviews, never()).completeExecution(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
        verify(reviews).failExecution(eq(123L), eq(3L), eq("claim-token"),
            eq("成交数量超过工单记录的持仓数量快照，拒绝完成成交核实"), eq("a".repeat(64)), eq("b".repeat(64)));
    }

}
