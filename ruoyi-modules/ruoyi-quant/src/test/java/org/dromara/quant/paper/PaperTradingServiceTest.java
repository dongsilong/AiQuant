package org.dromara.quant.paper;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.notification.PaperTradeNotificationContext;
import org.dromara.quant.notification.PaperTradeNotificationSnapshot;
import org.dromara.quant.notification.QuantNotificationEventRecorder;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.paper.domain.QuantPaperAccount;
import org.dromara.quant.paper.mapper.PaperAtomicMapper;
import org.dromara.quant.paper.mapper.QuantPaperAccountMapper;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PaperTradingServiceTest {
    private static QuantProperties paperEnabledProperties() {
        var properties = new QuantProperties();
        properties.getPaper().setEnabled(true);
        return properties;
    }

    @BeforeAll
    static void initializeTableMetadata() {
        TableInfoHelper.initTableInfo(
            new MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "paper-trading-service-test"),
            QuantPaperAccount.class);
    }

    @Test
    void failedOpenMarginRefundIsIdempotent() {
        var properties = paperEnabledProperties();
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
        var service = new PaperTradingService(properties, accounts, positions, executions, atomic, mock(org.dromara.quant.notification.QuantNotificationEventRecorder.class));

        assertTrue(service.refundFailedOpenMargin(10L, "OPEN:10", new BigDecimal("25")));
        assertFalse(service.refundFailedOpenMargin(10L, "OPEN:10", new BigDecimal("25")));

        assertTrue(Boolean.TRUE.equals(record.getPaperSettled()));
        verify(atomic, times(1)).refundMargin(90L, new BigDecimal("25"));
        verify(executions, times(1)).updateById(record);
    }

    @Test
    void pendingOpenFailureAtomicallyRefundsAndFinalizesTheExecution() {
        var properties = paperEnabledProperties();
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
        var service = new PaperTradingService(properties, accounts, positions, executions, atomic, mock(org.dromara.quant.notification.QuantNotificationEventRecorder.class));

        assertTrue(service.failPendingOpen(10L, "OPEN:12", new BigDecimal("15"), "pending timeout"));

        assertTrue("FAILED".equals(record.getExecutionStatus()));
        assertTrue(Boolean.TRUE.equals(record.getPaperSettled()));
        verify(atomic).refundMargin(91L, new BigDecimal("15"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void paperCloseSettlementReplayReturnsOriginalCloseFactsWithoutSettlingTwice(boolean paperEnabled) {
        var properties = paperEnabledProperties();
        properties.getPaper().setEnabled(paperEnabled);
        var accounts = mock(QuantPaperAccountMapper.class);
        var positions = mock(QuantPositionMapper.class);
        var executions = mock(QuantExecutionRecordMapper.class);
        var atomic = mock(PaperAtomicMapper.class);
        var recorder = mock(QuantNotificationEventRecorder.class);
        var account = new QuantPaperAccount();
        account.setId(92L);
        account.setCredentialId(10L);
        var position = new org.dromara.quant.position.domain.QuantPosition();
        position.setId(55L);
        position.setCredentialId(10L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide("LONG");
        position.setQuantity(new BigDecimal("2"));
        position.setEntryPrice(new BigDecimal("100"));
        position.setMarkPrice(new BigDecimal("110"));
        position.setMargin(new BigDecimal("20"));
        position.setUnrealizedPnl(BigDecimal.ZERO);
        var record = new QuantExecutionRecord();
        record.setOperationType("CLOSE");
        record.setExecutionStatus("CONFIRMED");
        record.setCredentialId(10L);
        record.setPositionId(55L);
        record.setTargetQuantity(BigDecimal.ONE);
        record.setPaperSettled(false);
        record.setPaperClosePrice(new BigDecimal("110"));
        when(atomic.lockExecution(10L, "CLOSE:55")).thenReturn(105L);
        when(executions.selectById(105L)).thenReturn(record);
        when(atomic.lockPosition(55L)).thenReturn(55L);
        when(positions.selectById(55L)).thenReturn(position);
        when(accounts.selectOne(any())).thenReturn(account);
        when(atomic.lockAccount(10L)).thenReturn(account);
        // settleClose 参数顺序为 accountId、realizedPnl、releasedMargin、oldUnrealizedPnl。
        when(atomic.settleClose(92L, new BigDecimal("10"), new BigDecimal("10.0000000000000000"), BigDecimal.ZERO)).thenReturn(1);
        when(positions.updateById(position)).thenReturn(1);
        when(executions.updateById(record)).thenReturn(1);
        var service = new PaperTradingService(properties, accounts, positions, executions, atomic, recorder);

        var context = new PaperTradeNotificationContext(20L, 30L, "cycle-55", "BTCUSDT", "LONG", "PAPER");
        var first = service.settlePaperExecution(10L, "CLOSE:55", 55L, BigDecimal.ONE, new BigDecimal("110"), context);
        var replay = service.settlePaperExecution(10L, "CLOSE:55", 55L, BigDecimal.ONE, new BigDecimal("120"), context);

        assertEquals(0, first.closedQuantity().compareTo(BigDecimal.ONE));
        assertEquals(0, replay.closedQuantity().compareTo(BigDecimal.ONE));
        assertEquals(0, replay.fillPrice().compareTo(new BigDecimal("110")));
        assertEquals(0, replay.realizedPnl().compareTo(new BigDecimal("10")));
        assertEquals(first.settledAt(), replay.settledAt());
        verify(atomic, times(1)).settleClose(92L, new BigDecimal("10"), new BigDecimal("10.0000000000000000"), BigDecimal.ZERO);
        verify(positions, times(1)).updateById(position);
        verify(executions, times(1)).updateById(record);
        if (!paperEnabled) {
            verifyNoInteractions(accounts);
            assertThrows(IllegalStateException.class, () -> service.ensure(10L));
        }
        var event = org.mockito.ArgumentCaptor.forClass(PaperTradeNotificationSnapshot.class);
        verify(recorder, times(2)).record(event.capture());
        assertEquals("CLOSE", event.getAllValues().getFirst().eventType());
        assertEquals("PAPER:CLOSE:CLOSE:55", event.getAllValues().getFirst().eventKey());
    }

    @Test
    void paperCloseSettlementRejectsMismatchedPersistedPositionOrQuantity() {
        var properties = paperEnabledProperties();
        var accounts = mock(QuantPaperAccountMapper.class);
        var positions = mock(QuantPositionMapper.class);
        var executions = mock(QuantExecutionRecordMapper.class);
        var atomic = mock(PaperAtomicMapper.class);
        var record = new QuantExecutionRecord();
        record.setOperationType("CLOSE");
        record.setExecutionStatus("CONFIRMED");
        record.setPositionId(55L);
        record.setTargetQuantity(BigDecimal.ONE);
        record.setPaperClosePrice(new BigDecimal("110"));
        record.setPaperSettled(false);
        when(atomic.lockExecution(10L, "CLOSE:56")).thenReturn(106L);
        when(executions.selectById(106L)).thenReturn(record);
        var service = new PaperTradingService(properties, accounts, positions, executions, atomic, mock(org.dromara.quant.notification.QuantNotificationEventRecorder.class));

        assertThrows(IllegalStateException.class, () -> service.settlePaperExecution(
            10L, "CLOSE:56", 99L, BigDecimal.ONE, new BigDecimal("110")));
        assertThrows(IllegalStateException.class, () -> service.settlePaperExecution(
            10L, "CLOSE:56", 55L, new BigDecimal("0.50"), new BigDecimal("110")));
        verifyNoInteractions(positions, accounts);
    }

    @Test
    void paperOpenSettlementPersistsExactFactsAndReplayDoesNotOverwriteThem() {
        var properties = paperEnabledProperties();
        var accounts = mock(QuantPaperAccountMapper.class);
        var positions = mock(QuantPositionMapper.class);
        var executions = mock(QuantExecutionRecordMapper.class);
        var atomic = mock(PaperAtomicMapper.class);
        var recorder = mock(QuantNotificationEventRecorder.class);
        var record = new QuantExecutionRecord();
        record.setCredentialId(10L);
        record.setOperationType("OPEN");
        record.setExecutionStatus("CONFIRMED");
        record.setPaperSettled(false);
        var position = new org.dromara.quant.position.domain.QuantPosition();
        position.setId(77L);
        position.setCredentialId(10L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide("LONG");
        position.setQuantity(new BigDecimal("0.25"));
        position.setEntryPrice(new BigDecimal("90000"));
        when(atomic.lockExecution(10L, "OPEN:77")).thenReturn(107L);
        when(executions.selectById(107L)).thenReturn(record);
        when(positions.selectOne(any())).thenReturn(null, position);
        when(positions.insert(any(org.dromara.quant.position.domain.QuantPosition.class))).thenAnswer(invocation -> {
            var inserted = (org.dromara.quant.position.domain.QuantPosition) invocation.getArgument(0);
            inserted.setId(77L);
            return 1;
        });
        when(executions.updateById(record)).thenReturn(1);
        var service = new PaperTradingService(properties, accounts, positions, executions, atomic, recorder);

        var context = new PaperTradeNotificationContext(20L, 30L, "cycle-77", "BTCUSDT", "LONG", "PAPER");
        var first = service.recordOpenFill(10L, "OPEN:77", "BTCUSDT", "LONG",
            new BigDecimal("0.25"), new BigDecimal("90000"), 5, context);
        var settledAt = record.getPaperOpenTime();
        var replay = service.recordOpenFill(10L, "OPEN:77", "BTCUSDT", "LONG",
            new BigDecimal("0.50"), new BigDecimal("91000"), 10, context);

        assertEquals(77L, first.getId());
        assertEquals(77L, replay.getId());
        assertEquals(0, record.getPaperOpenQuantity().compareTo(new BigDecimal("0.25")));
        assertEquals(0, record.getPaperOpenPrice().compareTo(new BigDecimal("90000")));
        assertEquals("LONG", record.getPaperOpenDirection());
        assertEquals(5, record.getPaperOpenLeverage());
        assertTrue(record.getPaperOpenTime() != null);
        assertEquals(settledAt, record.getPaperOpenTime());
        assertEquals(77L, record.getPositionId());
        verify(positions, times(1)).insert(any(org.dromara.quant.position.domain.QuantPosition.class));
        verify(executions, times(1)).updateById(record);
        var event = org.mockito.ArgumentCaptor.forClass(PaperTradeNotificationSnapshot.class);
        verify(recorder, times(2)).record(event.capture());
        assertEquals("OPEN", event.getAllValues().getFirst().eventType());
        assertEquals("PAPER:OPEN:OPEN:77", event.getAllValues().getFirst().eventKey());
    }

    @Test
    void failedExecutionCannotCreatePaperOpenPosition() {
        var properties = paperEnabledProperties();
        var accounts = mock(QuantPaperAccountMapper.class);
        var positions = mock(QuantPositionMapper.class);
        var executions = mock(QuantExecutionRecordMapper.class);
        var atomic = mock(PaperAtomicMapper.class);
        var record = new QuantExecutionRecord();
        record.setExecutionStatus("FAILED");
        record.setPaperSettled(false);
        when(atomic.lockExecution(10L, "OPEN:11")).thenReturn(101L);
        when(executions.selectById(101L)).thenReturn(record);
        var service = new PaperTradingService(properties, accounts, positions, executions, atomic, mock(org.dromara.quant.notification.QuantNotificationEventRecorder.class));

        assertThrows(IllegalStateException.class, () -> service.recordOpenFill(
            10L, "OPEN:11", "BTCUSDT", "LONG", new BigDecimal("0.01"), new BigDecimal("90000"), 5));

        verifyNoInteractions(positions);
    }
}
