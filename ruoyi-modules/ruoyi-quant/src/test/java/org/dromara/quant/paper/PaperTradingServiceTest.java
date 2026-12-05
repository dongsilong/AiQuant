package org.dromara.quant.paper;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.paper.domain.QuantPaperAccount;
import org.dromara.quant.paper.mapper.PaperAtomicMapper;
import org.dromara.quant.paper.mapper.QuantPaperAccountMapper;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PaperTradingServiceTest {
    @BeforeAll
    static void initializeTableMetadata() {
        TableInfoHelper.initTableInfo(
            new MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "paper-trading-service-test"),
            QuantPaperAccount.class);
    }

    @Test
    void failedOpenMarginRefundIsIdempotent() {
        var properties = new QuantProperties();
        var accounts = mock(QuantPaperAccountMapper.class);
        var positions = mock(QuantPositionMapper.class);
        var executions = mock(QuantExecutionRecordMapper.class);
        var atomic = mock(PaperAtomicMapper.class);
        var account = new QuantPaperAccount();
        account.setId(90L);
        account.setCredentialId(10L);
        var record = new QuantExecutionRecord();
        record.setExecutionStatus("FAILED");
        record.setPaperSettled(false);
        when(accounts.selectOne(any())).thenReturn(account);
        when(atomic.lockExecution(10L, "OPEN:10")).thenReturn(100L);
        when(executions.selectById(100L)).thenReturn(record);
        when(atomic.lockAccount(10L)).thenReturn(account);
        when(atomic.refundMargin(90L, new BigDecimal("25"))).thenReturn(1);
        when(executions.updateById(record)).thenReturn(1);
        var service = new PaperTradingService(properties, accounts, positions, executions, atomic);

        assertTrue(service.refundFailedOpenMargin(10L, "OPEN:10", new BigDecimal("25")));
        assertFalse(service.refundFailedOpenMargin(10L, "OPEN:10", new BigDecimal("25")));

        assertTrue(Boolean.TRUE.equals(record.getPaperSettled()));
        verify(atomic, times(1)).refundMargin(90L, new BigDecimal("25"));
        verify(executions, times(1)).updateById(record);
    }

    @Test
    void pendingOpenFailureAtomicallyRefundsAndFinalizesTheExecution() {
        var properties = new QuantProperties();
        var accounts = mock(QuantPaperAccountMapper.class);
        var positions = mock(QuantPositionMapper.class);
        var executions = mock(QuantExecutionRecordMapper.class);
        var atomic = mock(PaperAtomicMapper.class);
        var account = new QuantPaperAccount();
        account.setId(91L);
        account.setCredentialId(10L);
        var record = new QuantExecutionRecord();
        record.setExecutionStatus("PENDING");
        record.setPaperSettled(false);
        when(atomic.lockExecution(10L, "OPEN:12")).thenReturn(102L);
        when(executions.selectById(102L)).thenReturn(record);
        when(accounts.selectOne(any())).thenReturn(account);
        when(atomic.lockAccount(10L)).thenReturn(account);
        when(atomic.refundMargin(91L, new BigDecimal("15"))).thenReturn(1);
        when(executions.updateById(record)).thenReturn(1);
        var service = new PaperTradingService(properties, accounts, positions, executions, atomic);

        assertTrue(service.failPendingOpen(10L, "OPEN:12", new BigDecimal("15"), "pending timeout"));

        assertTrue("FAILED".equals(record.getExecutionStatus()));
        assertTrue(Boolean.TRUE.equals(record.getPaperSettled()));
        verify(atomic).refundMargin(91L, new BigDecimal("15"));
    }

    @Test
    void failedExecutionCannotCreatePaperOpenPosition() {
        var properties = new QuantProperties();
        var accounts = mock(QuantPaperAccountMapper.class);
        var positions = mock(QuantPositionMapper.class);
        var executions = mock(QuantExecutionRecordMapper.class);
        var atomic = mock(PaperAtomicMapper.class);
        var record = new QuantExecutionRecord();
        record.setExecutionStatus("FAILED");
        record.setPaperSettled(false);
        when(atomic.lockExecution(10L, "OPEN:11")).thenReturn(101L);
        when(executions.selectById(101L)).thenReturn(record);
        var service = new PaperTradingService(properties, accounts, positions, executions, atomic);

        assertThrows(IllegalStateException.class, () -> service.recordOpenFill(
            10L, "OPEN:11", "BTCUSDT", "LONG", new BigDecimal("0.01"), new BigDecimal("90000"), 5));

        verifyNoInteractions(positions);
    }
}
