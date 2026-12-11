package org.dromara.quant.paper;

import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.paper.mapper.PaperAtomicMapper;
import org.dromara.quant.paper.mapper.QuantPaperAccountMapper;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class PaperTradingServiceTest {
    @Test
    void createsPaperPositionAfterOrderIsConfirmedButPositionSettlementIsPending() {
        var properties = new QuantProperties();
        var accounts = mock(QuantPaperAccountMapper.class);
        var positions = mock(QuantPositionMapper.class);
        var executions = mock(QuantExecutionRecordMapper.class);
        var atomic = mock(PaperAtomicMapper.class);
        var execution = new QuantExecutionRecord();
        execution.setId(10L);
        execution.setExecutionStatus("CONFIRMED");
        execution.setExchangeOrderStatus("FILLED");
        execution.setPaperSettled(false);
        when(atomic.lockExecution(1L, "paper-open-key")).thenReturn(10L);
        when(executions.selectById(10L)).thenReturn(execution);
        when(positions.selectOne(any())).thenReturn(null);
        when(positions.insert(any(QuantPosition.class))).thenReturn(1);
        when(executions.updateById(any(QuantExecutionRecord.class))).thenReturn(1);
        var service = new PaperTradingService(properties, accounts, positions, executions, atomic);

        QuantPosition position = service.recordOpenFill(1L, "paper-open-key", "BTCUSDT", "LONG",
            BigDecimal.ONE, new BigDecimal("100"), 10);

        assertNotNull(position);
        assertEquals(new BigDecimal("100"), position.getEntryPrice());
        assertEquals(BigDecimal.ONE, position.getQuantity());
        assertTrue(execution.getPaperSettled());
        verify(positions).insert(any(QuantPosition.class));
        verify(executions).updateById(execution);
    }

    @Test
    void updatesMarkPriceFromLockedLatestPosition() {
        var positions = mock(QuantPositionMapper.class);
        var atomic = mock(PaperAtomicMapper.class);
        var position = new QuantPosition();
        position.setId(21L);
        position.setCredentialId(1L);
        position.setEntryPrice(new BigDecimal("100"));
        position.setQuantity(new BigDecimal("2"));
        position.setPositionSide("LONG");
        position.setUnrealizedPnl(new BigDecimal("3"));
        when(atomic.lockPosition(21L)).thenReturn(21L);
        when(positions.selectById(21L)).thenReturn(position);
        when(positions.updateById(position)).thenReturn(1);
        when(atomic.adjustUnrealized(1L, new BigDecimal("10"), new BigDecimal("3"))).thenReturn(1);
        var service = new PaperTradingService(new QuantProperties(), mock(QuantPaperAccountMapper.class),
            positions, mock(QuantExecutionRecordMapper.class), atomic);

        service.updateMarkPrice(21L, new BigDecimal("105"));

        assertEquals(new BigDecimal("105"), position.getMarkPrice());
        assertEquals(new BigDecimal("10"), position.getUnrealizedPnl());
        verify(atomic).lockPosition(21L);
        verify(positions).selectById(21L);
        verify(atomic).adjustUnrealized(1L, new BigDecimal("10"), new BigDecimal("3"));
    }

    @Test
    void rejectsPaperPositionCreationBeforeExecutionFactIsConfirmed() {
        var positions = mock(QuantPositionMapper.class);
        var executions = mock(QuantExecutionRecordMapper.class);
        var atomic = mock(PaperAtomicMapper.class);
        var execution = new QuantExecutionRecord();
        execution.setId(10L);
        execution.setExecutionStatus("PENDING");
        execution.setPaperSettled(false);
        when(atomic.lockExecution(1L, "paper-open-key")).thenReturn(10L);
        when(executions.selectById(10L)).thenReturn(execution);
        var service = new PaperTradingService(new QuantProperties(), mock(QuantPaperAccountMapper.class),
            positions, executions, atomic);

        assertThrows(IllegalStateException.class, () -> service.recordOpenFill(1L, "paper-open-key", "BTCUSDT", "LONG",
            BigDecimal.ONE, new BigDecimal("100"), 10));

        verify(positions, never()).insert(any(QuantPosition.class));
        verify(executions, never()).updateById(any(QuantExecutionRecord.class));
    }
}
