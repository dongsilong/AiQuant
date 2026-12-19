package org.dromara.quant.strategy.dualhedge.hedge.service;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.protection.ProtectionOrderService;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class DualHedgeProtectionOrderAuditTest {

    private final ExchangeGateway gateway = mock(ExchangeGateway.class);
    private final QuantProtectionOrderMapper mapper = mock(QuantProtectionOrderMapper.class);
    private final TradeExecutionApplicationService execution = mock(TradeExecutionApplicationService.class);
    private final ProtectionOrderService service = new ProtectionOrderService(gateway, mapper, execution);
    private final QuantPosition position = new QuantPosition();

    @BeforeEach
    void setUp() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "test"), QuantProtectionOrder.class);
        position.setId(10L);
        position.setCredentialId(1L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide("LONG");
        position.setQuantity(BigDecimal.ONE);
        position.setProtectionCycleKey("cycle-a");
    }

    @Test
    void duplicateActiveHardStopsKeepProtectionRecoveryBlocked() {
        QuantProtectionOrder first = hardStop(11L);
        QuantProtectionOrder second = hardStop(12L);
        when(mapper.selectList(any())).thenReturn(List.of(first, second));

        assertFalse(service.isSingleHardStopWorking(1L, position));
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
    }

    @Test
    void missingActiveHardStopKeepsProtectionRecoveryBlocked() {
        when(mapper.selectList(any())).thenReturn(List.of());

        assertFalse(service.isSingleHardStopWorking(1L, position));
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
    }

    private QuantProtectionOrder hardStop(Long id) {
        QuantProtectionOrder order = new QuantProtectionOrder();
        order.setId(id);
        order.setCredentialId(1L);
        order.setPositionId(10L);
        order.setPositionCycleKey("cycle-a");
        order.setSymbol("BTCUSDT");
        order.setPositionSide("LONG");
        order.setProtectionType("HARD_STOP");
        order.setStatus("WORKING");
        order.setClientOrderId("QHARD_" + id);
        order.setExchangeOrderId(id);
        order.setOrderType("STOP_MARKET");
        order.setQuantity(BigDecimal.ONE);
        order.setStopPrice(new BigDecimal("99"));
        return order;
    }
}
