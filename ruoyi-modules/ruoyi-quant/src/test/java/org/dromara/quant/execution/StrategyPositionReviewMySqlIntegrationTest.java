package org.dromara.quant.execution;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.dromara.quant.execution.mapper.StrategyPositionReviewMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import javax.sql.DataSource;
import java.io.InputStream;
import java.sql.Connection;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MYSQL_URL", matches = ".+")
class StrategyPositionReviewMySqlIntegrationTest {
    private static final long CASE_ID = 990001L;
    private static final long INSTANCE_ID = 990002L;
    private static final long CREDENTIAL_ID = 990003L;
    private static final long ACTOR_ID = 77L;
    private static final String CLAIM_TOKEN = "mysql-review-claim-token";
    private static final String RESULT_HASH = "c".repeat(64);

    private DataSource dataSource;
    private SqlSessionFactory sessionFactory;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new UnpooledDataSource("com.mysql.cj.jdbc.Driver",
            System.getenv("QUANT_MYSQL_URL"), System.getenv("QUANT_MYSQL_USER"),
            System.getenv("QUANT_MYSQL_PASSWORD"));
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM quant_strategy_position_review_audit WHERE case_id=" + CASE_ID);
            statement.executeUpdate("DELETE FROM quant_strategy_position_review_case WHERE case_id=" + CASE_ID);
            statement.executeUpdate("DELETE FROM quant_strategy_fill_journal WHERE credential_id=" + CREDENTIAL_ID);
            statement.executeUpdate("DELETE FROM quant_strategy_fill_allocation WHERE credential_id=" + CREDENTIAL_ID);
            statement.executeUpdate("DELETE FROM quant_strategy_order_intent WHERE credential_id=" + CREDENTIAL_ID);
            statement.executeUpdate("DELETE FROM quant_strategy_position_state WHERE id=" + INSTANCE_ID);
            statement.executeUpdate("DELETE FROM quant_credential WHERE id=" + CREDENTIAL_ID);
            statement.executeUpdate("""
                INSERT INTO quant_credential (id,user_id,account_name,run_mode,del_flag) VALUES (990003,77,'position-review-mysql-test','TESTNET','0')
                """);
            statement.executeUpdate("""
                INSERT INTO quant_strategy_position_state
                    (id,instance_id,position_id,position_cycle_key,direction,status,position_qty,
                     recovery_required,unsafe_recovery,other_recovery_required,other_unsafe_recovery,updated_at)
                VALUES (990002,990002,990004,'mysql-cycle-1','LONG','OPEN',1.50000000,
                        '1','1','1','1','2026-12-06 12:00:00.000000')
                """);
            statement.executeUpdate("""
                INSERT INTO quant_strategy_fill_journal
                    (id,credential_id,symbol,exchange_trade_id,exchange_order_id,side,quantity,price,
                     commission,commission_asset,realized_pnl,attribution_status,created_at,updated_at)
                VALUES (990005,990003,'BTCUSDT',990006,990007,'SELL',1.00000000,100.00000000,
                        0.01000000,'USDT',2.00000000,'ATTRIBUTED',UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
                """);
            statement.executeUpdate("""
                INSERT INTO quant_strategy_fill_allocation
                    (id,credential_id,symbol,exchange_trade_id,exchange_order_id,strategy_id,strategy_instance_id,
                     side,position_side,fill_role,position_cycle_key,allocated_qty,allocated_price,allocated_fee,
                     allocated_fee_asset,realized_pnl,trade_time)
                VALUES (990008,990003,'BTCUSDT',990006,990007,990009,990002,'SELL','LONG','CLOSE',
                        'mysql-cycle-1',1.00000000,100.00000000,0.01000000,'USDT',2.00000000,'2026-12-06 12:00:00')
                """);
            statement.executeUpdate("""
                INSERT INTO quant_strategy_order_intent
                    (credential_id,symbol,exchange_order_id,strategy_id,strategy_instance_id,
                     position_side,fill_role,position_cycle_key,exchange_side,client_order_id)
                VALUES (990003,'BTCUSDT',990007,990009,990002,'LONG','CLOSE','mysql-cycle-1','SELL','mysql-review-client-990007')
                """);
            statement.executeUpdate("""
                INSERT INTO quant_strategy_position_review_case
                    (case_id,credential_id,strategy_id,strategy_instance_id,position_id,position_cycle_key,
                     symbol,position_side,review_type,exchange_trade_id,exchange_order_id,position_qty_snapshot,
                     position_updated_at,requested_by,evidence_sha256,detail_sha256,state,created_at,
                     execution_claim_token,execution_claim_until)
                VALUES (990001,990003,990009,990002,990004,'mysql-cycle-1','BTCUSDT','LONG','STRATEGY_FILL',
                        990006,990007,1.50000000,'2026-12-06 12:00:00.000000',66,REPEAT('a',64),REPEAT('b',64),
                        'EXECUTING',UTC_TIMESTAMP(6), 'mysql-review-claim-token',
                        DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 5 MINUTE))
                """);
        }
        var configuration = new org.apache.ibatis.session.Configuration(
            new Environment("position-review-mysql-test", new JdbcTransactionFactory(), dataSource));
        try (InputStream mapperXml = getClass().getClassLoader()
            .getResourceAsStream("mapper/quant/StrategyPositionReviewMapper.xml")) {
            if (mapperXml == null) throw new IllegalStateException("未找到 StrategyPositionReviewMapper.xml");
            new XMLMapperBuilder(mapperXml, configuration, "mapper/quant/StrategyPositionReviewMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        sessionFactory = new SqlSessionFactoryBuilder().build(configuration);
    }

    @Test
    void mysqlClaimRequiresApprovedCaseAndIndependentActor() throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE quant_strategy_position_review_case SET state='APPROVED',"
                + "execution_claim_token=NULL,execution_claim_until=NULL WHERE case_id=" + CASE_ID);
            statement.executeUpdate("UPDATE quant_strategy_fill_journal SET attribution_status='CAPTURED' "
                + "WHERE credential_id=" + CREDENTIAL_ID + " AND exchange_trade_id=990006");
        }
        try (SqlSession session = sessionFactory.openSession(true)) {
            StrategyPositionReviewMapper mapper = session.getMapper(StrategyPositionReviewMapper.class);
            assertEquals(0, mapper.claimExecution(CASE_ID, 66L, "requester-token", 120, 77L, false));
            assertEquals(1, mapper.claimExecution(CASE_ID, ACTOR_ID, CLAIM_TOKEN, 120, 77L, false));
        }
    }

    @Test
    void mysqlClaimAllowsIdempotentRetryAfterFillWasAlreadyAttributed() throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE quant_strategy_position_review_case SET state='APPROVED',"
                + "execution_claim_token=NULL,execution_claim_until=NULL WHERE case_id=" + CASE_ID);
        }
        try (SqlSession session = sessionFactory.openSession(true)) {
            StrategyPositionReviewMapper mapper = session.getMapper(StrategyPositionReviewMapper.class);
            assertEquals(1, mapper.claimExecution(CASE_ID, ACTOR_ID, CLAIM_TOKEN, 120, 77L, false));
        }
    }

    @Test
    void mysqlFailureTransitionRequiresCurrentUnexpiredClaim() throws Exception {
        try (SqlSession session = sessionFactory.openSession(true)) {
            StrategyPositionReviewMapper mapper = session.getMapper(StrategyPositionReviewMapper.class);
            assertEquals(1, mapper.failExecution(CASE_ID, CLAIM_TOKEN, ACTOR_ID, "核实失败",
                "a".repeat(64), 77L, false));
        }
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE quant_strategy_position_review_case SET state='EXECUTING',"
                + "execution_claim_token='expired-token',"
                + "execution_claim_until=DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 SECOND) WHERE case_id=" + CASE_ID);
        }
        try (SqlSession session = sessionFactory.openSession(true)) {
            StrategyPositionReviewMapper mapper = session.getMapper(StrategyPositionReviewMapper.class);
            assertEquals(0, mapper.failExecution(CASE_ID, "expired-token", ACTOR_ID, "过期执行者",
                "a".repeat(64), 77L, false));
        }
    }

    @Test
    void mysqlCompleteExecutionAndAuditCommitTogether() throws Exception {
        try (SqlSession session = sessionFactory.openSession(false)) {
            StrategyPositionReviewMapper mapper = session.getMapper(StrategyPositionReviewMapper.class);
            assertEquals(1, mapper.completeExecution(CASE_ID, CLAIM_TOKEN, ACTOR_ID, RESULT_HASH, ACTOR_ID, false));
            assertEquals(1, mapper.appendAudit(990010L, CASE_ID, ACTOR_ID, "EXECUTION_SUCCEEDED",
                "a".repeat(64), "b".repeat(64)));
            session.commit();
        }
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             var result = statement.executeQuery("SELECT c.state,c.execution_result_sha256,a.action "
                 + "FROM quant_strategy_position_review_case c JOIN quant_strategy_position_review_audit a "
                 + "ON a.case_id=c.case_id WHERE c.case_id=" + CASE_ID + " AND a.audit_id=990010")) {
            assertTrue(result.next());
            assertEquals("EXECUTED", result.getString(1));
            assertEquals(RESULT_HASH, result.getString(2));
            assertEquals("EXECUTION_SUCCEEDED", result.getString(3));
        }
    }

    @Test
    void mysqlExecutionAndAuditRollbackTogether() throws Exception {
        try (SqlSession session = sessionFactory.openSession(false)) {
            StrategyPositionReviewMapper mapper = session.getMapper(StrategyPositionReviewMapper.class);
            assertEquals(1, mapper.completeExecution(CASE_ID, CLAIM_TOKEN, ACTOR_ID, RESULT_HASH, ACTOR_ID, false));
            assertEquals(1, mapper.appendAudit(990011L, CASE_ID, ACTOR_ID, "EXECUTION_SUCCEEDED",
                "a".repeat(64), "b".repeat(64)));
            session.rollback();
        }
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             var result = statement.executeQuery("SELECT state FROM quant_strategy_position_review_case WHERE case_id=" + CASE_ID)) {
            assertTrue(result.next());
            assertEquals("EXECUTING", result.getString(1));
        }
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
             var result = statement.executeQuery("SELECT COUNT(*) FROM quant_strategy_position_review_audit WHERE audit_id=990011")) {
            assertTrue(result.next());
            assertEquals(0, result.getInt(1));
        }
    }

    @Test
    void mysqlCompleteExecutionRejectsAllocationFactMismatch() throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE quant_strategy_fill_allocation SET allocated_fee=0.02 "
                + "WHERE credential_id=" + CREDENTIAL_ID + " AND exchange_trade_id=990006");
        }
        try (SqlSession session = sessionFactory.openSession(true)) {
            StrategyPositionReviewMapper mapper = session.getMapper(StrategyPositionReviewMapper.class);
            assertEquals(0, mapper.completeExecution(CASE_ID, CLAIM_TOKEN, ACTOR_ID, RESULT_HASH, ACTOR_ID, false));
        }
    }

    @Test
    void mysqlCompleteExecutionRejectsExpiredLeaseAndChangedPositionSnapshot() throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE quant_strategy_position_review_case "
                + "SET execution_claim_until=DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 1 SECOND) WHERE case_id=" + CASE_ID);
        }
        try (SqlSession session = sessionFactory.openSession(true)) {
            StrategyPositionReviewMapper mapper = session.getMapper(StrategyPositionReviewMapper.class);
            assertEquals(0, mapper.completeExecution(CASE_ID, CLAIM_TOKEN, ACTOR_ID, RESULT_HASH, ACTOR_ID, false));
        }
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE quant_strategy_position_review_case "
                + "SET execution_claim_until=DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 5 MINUTE) WHERE case_id=" + CASE_ID);
            statement.executeUpdate("UPDATE quant_strategy_position_state SET position_qty=1.4 WHERE id=" + INSTANCE_ID);
        }
        try (SqlSession session = sessionFactory.openSession(true)) {
            StrategyPositionReviewMapper mapper = session.getMapper(StrategyPositionReviewMapper.class);
            assertEquals(0, mapper.completeExecution(CASE_ID, CLAIM_TOKEN, ACTOR_ID, RESULT_HASH, ACTOR_ID, false));
        }
    }
}
