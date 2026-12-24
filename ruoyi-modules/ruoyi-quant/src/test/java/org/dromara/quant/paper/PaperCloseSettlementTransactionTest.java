package org.dromara.quant.paper;

import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.dromara.quant.config.QuantProperties;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.paper.domain.QuantPaperAccount;
import org.dromara.quant.paper.mapper.PaperAtomicMapper;
import org.dromara.quant.paper.mapper.QuantPaperAccountMapper;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.notification.QuantNotificationEventRecorder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PaperCloseSettlementTransactionTest {

    private JdbcTemplate jdbc;
    private TransactionTemplate transaction;
    private QuantPaperAccountMapper accounts;
    private QuantPositionMapper positions;
    private QuantExecutionRecordMapper executions;
    private PaperAtomicMapper atomic;
    private PaperTradingService service;
    private QuantExecutionRecord record;
    private QuantPosition position;

    @BeforeEach
    void setUp() {
        var dataSource = new UnpooledDataSource("org.h2.Driver",
            "jdbc:h2:mem:paper_settlement_tx_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
            "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
            CREATE TABLE quant_execution_record (
                id BIGINT PRIMARY KEY, paper_settled BOOLEAN, paper_close_price DECIMAL(20,8),
                paper_closed_quantity DECIMAL(20,8), paper_realized_pnl DECIMAL(20,8),
                paper_close_time TIMESTAMP, execution_status VARCHAR(20), exchange_order_status VARCHAR(20),
                updated_at TIMESTAMP
            )
            """);
        jdbc.execute("""
            CREATE TABLE quant_position (
                id BIGINT PRIMARY KEY, quantity DECIMAL(20,8), margin DECIMAL(20,8),
                mark_price DECIMAL(20,8), unrealized_pnl DECIMAL(20,8), updated_at TIMESTAMP
            )
            """);
        jdbc.execute("""
            CREATE TABLE quant_paper_account (
                id BIGINT PRIMARY KEY, balance DECIMAL(20,8), available_balance DECIMAL(20,8),
                realized_pnl DECIMAL(20,8), unrealized_pnl DECIMAL(20,8)
            )
            """);
        jdbc.update("INSERT INTO quant_execution_record(id,paper_settled,paper_close_price,execution_status) VALUES(105,FALSE,110,'CONFIRMED')");
        jdbc.update("INSERT INTO quant_position(id,quantity,margin,mark_price,unrealized_pnl) VALUES(55,2,20,110,0)");
        jdbc.update("INSERT INTO quant_paper_account(id,balance,available_balance,realized_pnl,unrealized_pnl) VALUES(92,1000,980,0,0)");

        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        accounts = mock(QuantPaperAccountMapper.class);
        positions = mock(QuantPositionMapper.class);
        executions = mock(QuantExecutionRecordMapper.class);
        atomic = mock(PaperAtomicMapper.class);

        var account = new QuantPaperAccount();
        account.setId(92L);
        account.setCredentialId(10L);
        position = new QuantPosition();
        position.setId(55L);
        position.setCredentialId(10L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide("LONG");
        position.setQuantity(new BigDecimal("2"));
        position.setEntryPrice(new BigDecimal("100"));
        position.setMarkPrice(new BigDecimal("110"));
        position.setMargin(new BigDecimal("20"));
        position.setUnrealizedPnl(BigDecimal.ZERO);
        record = new QuantExecutionRecord();
        record.setId(105L);
        record.setCredentialId(10L);
        record.setIdempotencyKey("CLOSE:55");
        record.setOperationType("CLOSE");
        record.setExecutionStatus("CONFIRMED");
        record.setPositionId(55L);
        record.setTargetQuantity(BigDecimal.ONE);
        record.setPaperSettled(false);
        record.setPaperClosePrice(new BigDecimal("110"));

        when(accounts.selectOne(any())).thenReturn(account);
        when(atomic.lockExecution(10L, "CLOSE:55")).thenReturn(105L);
        when(executions.selectById(105L)).thenReturn(record);
        when(atomic.lockPosition(55L)).thenReturn(55L);
        when(positions.selectById(55L)).thenReturn(position);
        when(atomic.lockAccount(10L)).thenReturn(account);
        when(atomic.settleClose(any(), any(BigDecimal.class), any(BigDecimal.class), any(BigDecimal.class)))
            .thenAnswer(invocation -> jdbc.update("""
                UPDATE quant_paper_account
                SET balance=balance+?, available_balance=available_balance+?+?,
                    realized_pnl=realized_pnl+?, unrealized_pnl=unrealized_pnl-?
                WHERE id=?
                """, invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(1),
                invocation.getArgument(1), invocation.getArgument(3), invocation.getArgument(0)));
        when(positions.updateById(position)).thenAnswer(invocation -> jdbc.update("""
            UPDATE quant_position SET quantity=?, margin=?, mark_price=?, unrealized_pnl=? WHERE id=?
            """, position.getQuantity(), position.getMargin(), position.getMarkPrice(),
            position.getUnrealizedPnl(), position.getId()));
        // 模拟执行事实 UPDATE 已写入当前事务，但 Mapper 最终报告失败；
        // 结算服务抛出异常后，执行记录、账户和持仓三处写入都必须回滚。
        when(executions.updateById(record)).thenAnswer(invocation -> {
            jdbc.update("""
                UPDATE quant_execution_record
                SET paper_settled=?, paper_close_price=?, paper_closed_quantity=?,
                    paper_realized_pnl=?, paper_close_time=?, execution_status=?,
                    exchange_order_status=?, updated_at=?
                WHERE id=?
                """, record.getPaperSettled(), record.getPaperClosePrice(),
                record.getPaperClosedQuantity(), record.getPaperRealizedPnl(),
                record.getPaperCloseTime(), record.getExecutionStatus(),
                record.getExchangeOrderStatus(), record.getUpdatedAt(), record.getId());
            return 0;
        });

        var properties = new QuantProperties();
        properties.getPaper().setEnabled(true);
        service = new PaperTradingService(properties, accounts, positions, executions, atomic,
            mock(QuantNotificationEventRecorder.class));
    }

    @Test
    void accountAndPositionUpdatesRollbackWhenExecutionFactPersistenceFails() {
        assertThrows(IllegalStateException.class, () -> transaction.executeWithoutResult(status ->
            service.settlePaperExecution(10L, "CLOSE:55", 55L, BigDecimal.ONE, new BigDecimal("110"))));

        assertDecimal("1000", "SELECT balance FROM quant_paper_account WHERE id=92");
        assertDecimal("980", "SELECT available_balance FROM quant_paper_account WHERE id=92");
        assertDecimal("0", "SELECT realized_pnl FROM quant_paper_account WHERE id=92");
        assertDecimal("2", "SELECT quantity FROM quant_position WHERE id=55");
        assertDecimal("20", "SELECT margin FROM quant_position WHERE id=55");
        assertEquals(false, jdbc.queryForObject(
            "SELECT paper_settled FROM quant_execution_record WHERE id=105", Boolean.class));
        assertEquals(null, jdbc.queryForObject(
            "SELECT paper_closed_quantity FROM quant_execution_record WHERE id=105", BigDecimal.class));
        assertEquals(null, jdbc.queryForObject(
            "SELECT paper_realized_pnl FROM quant_execution_record WHERE id=105", BigDecimal.class));
    }


    @Test
    void fullCloseDeleteRollsBackWhenExecutionFactPersistenceFails() {
        record.setTargetQuantity(new BigDecimal("2"));
        when(positions.deleteById(55L)).thenAnswer(invocation ->
            jdbc.update("DELETE FROM quant_position WHERE id=?", invocation.getArgument(0, Long.class)));

        assertThrows(IllegalStateException.class, () -> transaction.executeWithoutResult(status ->
            service.settlePaperExecution(10L, "CLOSE:55", 55L, new BigDecimal("2"), new BigDecimal("110"))));

        assertDecimal("1000", "SELECT balance FROM quant_paper_account WHERE id=92");
        assertDecimal("980", "SELECT available_balance FROM quant_paper_account WHERE id=92");
        assertDecimal("0", "SELECT realized_pnl FROM quant_paper_account WHERE id=92");
        assertDecimal("2", "SELECT quantity FROM quant_position WHERE id=55");
        assertDecimal("20", "SELECT margin FROM quant_position WHERE id=55");
        assertEquals(false, jdbc.queryForObject(
            "SELECT paper_settled FROM quant_execution_record WHERE id=105", Boolean.class));
        assertEquals(null, jdbc.queryForObject(
            "SELECT paper_closed_quantity FROM quant_execution_record WHERE id=105", BigDecimal.class));
        verify(positions, times(1)).deleteById(55L);
    }

    @Test
    void successfulSettlementReplayDoesNotUpdateAccountPositionOrExecutionTwice() {
        when(executions.updateById(record)).thenAnswer(invocation -> jdbc.update("""
            UPDATE quant_execution_record
            SET paper_settled=?, paper_close_price=?, paper_closed_quantity=?,
                paper_realized_pnl=?, paper_close_time=?, execution_status=?,
                exchange_order_status=?, updated_at=?
            WHERE id=?
            """, record.getPaperSettled(), record.getPaperClosePrice(),
            record.getPaperClosedQuantity(), record.getPaperRealizedPnl(),
            record.getPaperCloseTime(), record.getExecutionStatus(),
            record.getExchangeOrderStatus(), record.getUpdatedAt(), record.getId()));

        var first = transaction.execute(status ->
            service.settlePaperExecution(10L, "CLOSE:55", 55L, BigDecimal.ONE, new BigDecimal("110")));
        var replay = transaction.execute(status ->
            service.settlePaperExecution(10L, "CLOSE:55", 55L, BigDecimal.ONE, new BigDecimal("120")));

        assertEquals(0, first.closedQuantity().compareTo(BigDecimal.ONE));
        assertEquals(0, replay.closedQuantity().compareTo(BigDecimal.ONE));
        assertEquals(0, replay.fillPrice().compareTo(new BigDecimal("110")));
        assertEquals(0, replay.realizedPnl().compareTo(new BigDecimal("10")));
        assertEquals(first.settledAt(), replay.settledAt());
        assertDecimal("1010", "SELECT balance FROM quant_paper_account WHERE id=92");
        assertDecimal("1000", "SELECT available_balance FROM quant_paper_account WHERE id=92");
        assertDecimal("10", "SELECT realized_pnl FROM quant_paper_account WHERE id=92");
        assertDecimal("1", "SELECT quantity FROM quant_position WHERE id=55");
        assertDecimal("10", "SELECT margin FROM quant_position WHERE id=55");
        assertEquals(true, jdbc.queryForObject(
            "SELECT paper_settled FROM quant_execution_record WHERE id=105", Boolean.class));
        assertDecimal("1", "SELECT paper_closed_quantity FROM quant_execution_record WHERE id=105");
        assertDecimal("10", "SELECT paper_realized_pnl FROM quant_execution_record WHERE id=105");
        verify(atomic, times(1)).settleClose(92L, new BigDecimal("10"),
            new BigDecimal("10.0000000000000000"), BigDecimal.ZERO);
        verify(positions, times(1)).updateById(position);
        verify(executions, times(1)).updateById(record);
    }

    @Test
    void successfulFullCloseDeletesPositionAndSettlesAccountAndExecutionAtomically() {
        record.setTargetQuantity(new BigDecimal("2"));
        when(positions.deleteById(55L)).thenAnswer(invocation ->
            jdbc.update("DELETE FROM quant_position WHERE id=?", invocation.getArgument(0, Long.class)));
        when(executions.updateById(record)).thenAnswer(invocation -> jdbc.update("""
            UPDATE quant_execution_record
            SET paper_settled=?, paper_close_price=?, paper_closed_quantity=?,
                paper_realized_pnl=?, paper_close_time=?, execution_status=?,
                exchange_order_status=?, updated_at=?
            WHERE id=?
            """, record.getPaperSettled(), record.getPaperClosePrice(),
            record.getPaperClosedQuantity(), record.getPaperRealizedPnl(),
            record.getPaperCloseTime(), record.getExecutionStatus(),
            record.getExchangeOrderStatus(), record.getUpdatedAt(), record.getId()));

        var result = transaction.execute(status ->
            service.settlePaperExecution(10L, "CLOSE:55", 55L, new BigDecimal("2"), new BigDecimal("110")));

        assertEquals(0, result.closedQuantity().compareTo(new BigDecimal("2")));
        assertEquals(0, result.fillPrice().compareTo(new BigDecimal("110")));
        assertEquals(0, result.realizedPnl().compareTo(new BigDecimal("20")));
        assertEquals(0, jdbc.queryForList(
            "SELECT id FROM quant_position WHERE id=55").size());
        assertDecimal("1020", "SELECT balance FROM quant_paper_account WHERE id=92");
        assertDecimal("1020", "SELECT available_balance FROM quant_paper_account WHERE id=92");
        assertDecimal("20", "SELECT realized_pnl FROM quant_paper_account WHERE id=92");
        assertEquals(true, jdbc.queryForObject(
            "SELECT paper_settled FROM quant_execution_record WHERE id=105", Boolean.class));
        assertDecimal("2", "SELECT paper_closed_quantity FROM quant_execution_record WHERE id=105");
        assertDecimal("20", "SELECT paper_realized_pnl FROM quant_execution_record WHERE id=105");
        verify(positions, times(1)).deleteById(55L);
        verify(atomic, times(1)).settleClose(92L, new BigDecimal("20"),
            new BigDecimal("20.0000000000000000"), BigDecimal.ZERO);
        verify(executions, times(1)).updateById(record);
    }

    @Test
    void rejectsCloseQuantityExceedingCurrentPositionWithoutChangingSettlementFacts() {
        record.setTargetQuantity(new BigDecimal("3"));

        assertThrows(IllegalStateException.class, () -> transaction.executeWithoutResult(status ->
            service.settlePaperExecution(10L, "CLOSE:55", 55L, new BigDecimal("3"), new BigDecimal("110"))));

        assertDecimal("1000", "SELECT balance FROM quant_paper_account WHERE id=92");
        assertDecimal("980", "SELECT available_balance FROM quant_paper_account WHERE id=92");
        assertDecimal("0", "SELECT realized_pnl FROM quant_paper_account WHERE id=92");
        assertDecimal("2", "SELECT quantity FROM quant_position WHERE id=55");
        assertEquals(false, jdbc.queryForObject(
            "SELECT paper_settled FROM quant_execution_record WHERE id=105", Boolean.class));
        assertEquals(null, jdbc.queryForObject(
            "SELECT paper_closed_quantity FROM quant_execution_record WHERE id=105", BigDecimal.class));
        verify(positions, never()).deleteById(55L);
        verify(positions, never()).updateById(any(QuantPosition.class));
        verify(atomic, never()).settleClose(any(), any(), any(), any());
        verify(executions, never()).updateById(any(QuantExecutionRecord.class));
    }

    private void assertDecimal(String expected, String sql) {
        assertEquals(0, jdbc.queryForObject(sql, BigDecimal.class).compareTo(new BigDecimal(expected)));
    }
}
