package org.dromara.quant.account.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class TerminalProtectionOrderDisplayServiceTest {
    private final QuantProtectionOrderMapper mapper = mock(QuantProtectionOrderMapper.class);
    private final TerminalProtectionOrderDisplayService service = new TerminalProtectionOrderDisplayService(mapper);

    @BeforeEach
    void initializeLambdaColumnsForMockMapper() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "terminal-protection-order-test"),
            QuantProtectionOrder.class);
    }

    @Test
    void identifiesAConfirmedTrailingTakeProfitWithoutChangingItsExchangeStopOrderType() {
        when(mapper.selectList(any())).thenReturn(List.of(local(101L, "step", "STEP_TP", "LONG"),
            local(102L, "hedge", "DUAL_HEDGE_STEP_SL", "SHORT"), local(103L, "hard", "HARD_STOP", "LONG")));
        var result = service.project(9L, List.of(snapshot(101L, "step", "LONG", "SELL", false),
            snapshot(102L, "hedge", "SHORT", "BUY", false), snapshot(103L, "hard", "BOTH", "SELL", true)));

        assertEquals(TerminalProtectionOrderDisplayService.Purpose.LADDER_TAKE_PROFIT, result.get(0).purpose());
        assertEquals(TerminalProtectionOrderDisplayService.Purpose.LADDER_TAKE_PROFIT, result.get(1).purpose());
        assertEquals(TerminalProtectionOrderDisplayService.Purpose.STOP_LOSS, result.get(2).purpose());
        var json = new ObjectMapper().valueToTree(result.getFirst());
        assertEquals("LADDER_TAKE_PROFIT", json.get("purpose").asText());
        assertEquals("STOP_MARKET", json.get("type").asText());
        assertEquals("BTCUSDT", json.get("symbol").asText());
    }

    @Test
    void doesNotInferProtectedPurposeFromAClientPrefixOrUnverifiedIdentity() {
        var foreign = local(101L, "QSTEP_foreign", "STEP_TP", "LONG");
        foreign.setCredentialId(10L);
        when(mapper.selectList(any())).thenReturn(List.of(foreign,
            local(102L, "QSTEP_expected", "STEP_TP", "LONG"),
            local(103L, "reversed", "DUAL_HEDGE_STEP_SL", "SHORT")));
        var result = service.project(9L, List.of(snapshot(101L, "QSTEP_foreign", "LONG", "SELL", false),
            snapshot(102L, "QSTEP_other", "LONG", "SELL", false),
            snapshot(103L, "reversed", "SHORT", "SELL", false),
            snapshot(104L, "QSTEP_not_in_local_ledger", "LONG", "SELL", false)));
        assertEquals(4, result.size(), "a missing purpose must not drop an actual exchange order");
        assertTrue(result.stream().allMatch(row -> row.purpose() == null));
    }

    private static QuantProtectionOrder local(long id, String client, String purpose, String direction) {
        var o = new QuantProtectionOrder();
        o.setCredentialId(9L);
        o.setExchangeOrderId(id);
        o.setClientOrderId(client);
        o.setProtectionType(purpose);
        o.setSymbol("BTCUSDT");
        o.setOrderType("STOP_MARKET");
        o.setPositionSide(direction);
        return o;
    }

    private static ExchangeGateway.ProtectionOrderSnapshot snapshot(long id, String client, String direction, String side, boolean reduceOnly) {
        return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", id, client, "NEW", side, direction, "STOP_MARKET",
            BigDecimal.ONE, BigDecimal.TEN, null, BigDecimal.ZERO, reduceOnly, false);
    }
}
