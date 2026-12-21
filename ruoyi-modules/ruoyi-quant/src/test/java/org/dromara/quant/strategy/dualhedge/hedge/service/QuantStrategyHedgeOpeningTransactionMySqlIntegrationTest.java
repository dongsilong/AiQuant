package org.dromara.quant.strategy.dualhedge.hedge.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.incrementer.DefaultIdentifierGenerator;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import org.dromara.quant.execution.OpenPositionCommand;
import org.dromara.quant.execution.ExecutionRecordService;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.execution.spi.RuntimeTradingPreparationSnapshot;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.risk.OpenCapacityService;
import org.dromara.quant.risk.RiskDecisionService;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.risk.mapper.OpenCapacityMapper;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgePositionStateMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MYSQL_URL", matches = ".+")
class QuantStrategyHedgeOpeningTransactionMySqlIntegrationTest {
    private static final long CREDENTIAL_ID = 998877665544334001L;
    private static final long STRATEGY_ID = 998877665544334002L;
    private static final long SYMBOL_ID = 998877665544334003L;
    private static final long STRATEGY_SYMBOL_ID = 998877665544334004L;
    private static final long INSTANCE_ID = 998877665544334005L;
    private static final long ROUND_ID = 998877665544334006L;
    private static final String SYMBOL = "TXOPENROLLBACKBTC";
    private static final String LONG_KEY = "tx-open-long-rollback";
    private static final String SHORT_KEY = "tx-open-short-rollback";

    private JdbcTemplate jdbc;
    private DataSource dataSource;

    @BeforeEach
    void setUp() throws Exception {
        var mysql = new DriverManagerDataSource();
        mysql.setDriverClassName("com.mysql.cj.jdbc.Driver");
        mysql.setUrl(System.getenv("QUANT_MYSQL_URL"));
        mysql.setUsername(System.getenv("QUANT_MYSQL_USER"));
        mysql.setPassword(System.getenv("QUANT_MYSQL_PASSWORD"));
        dataSource = mysql;
        jdbc = new JdbcTemplate(dataSource);
        deleteFixtures();

        jdbc.update("""
            INSERT INTO quant_credential (id, user_id, account_name, run_mode)
            VALUES (?, 998877665544334000, 'opening-transaction-test', 'PAPER')
            """, CREDENTIAL_ID);
        jdbc.update("""
            INSERT INTO quant_risk_config (id, credential_id, max_open_positions)
            VALUES (?, ?, 5)
            """, CREDENTIAL_ID + 10, CREDENTIAL_ID);
        jdbc.update("""
            INSERT INTO quant_strategy
                (id, strategy_name, plugin_code, plugin_version, strategy_type,
                 max_open_count, default_interval, default_open_ratio,
                 default_stop_loss_ratio, params_json)
            VALUES (?, 'opening-transaction-test', 'dual_hedge_slope', 'test', 'TEST',
                    5, '15m', 0.1, 0.03, JSON_OBJECT())
            """, STRATEGY_ID);
        jdbc.update("""
            INSERT INTO quant_symbol
                (id, symbol, quote_asset, price_precision, quantity_precision,
                 price_tick_size, quantity_step, market_quantity_step, min_notional,
                 exchange_status)
            VALUES (?, ?, 'USDT', 2, 3, 0.01, 0.001, 0.001, 5, 'TRADING')
            """, SYMBOL_ID, SYMBOL);
        jdbc.update("""
            INSERT INTO quant_strategy_symbol
                (id, strategy_id, symbol_id, interval_code, open_ratio, stop_loss_ratio,
                 leverage, params_json)
            VALUES (?, ?, ?, '15m', 0.1, 0.03, 1, JSON_OBJECT())
            """, STRATEGY_SYMBOL_ID, STRATEGY_ID, SYMBOL_ID);
        jdbc.update("""
            INSERT INTO quant_strategy_instance (id, strategy_id, strategy_symbol_id, credential_id, status)
            VALUES (?, ?, ?, ?, 'STOPPED')
            """, INSTANCE_ID, STRATEGY_ID, STRATEGY_SYMBOL_ID, CREDENTIAL_ID);
        jdbc.update("""
            INSERT INTO quant_strategy_hedge_round
                (id, hedge_round_key, strategy_id, instance_id, credential_id, symbol,
                 entry_kline_open_time, status, entry_equity_snapshot, reference_price,
                 leverage, target_margin_per_leg, strategy_params_snapshot,
                 long_leg_status, short_leg_status, long_idempotency_key, short_idempotency_key,
                 long_client_order_id, short_client_order_id, long_order_id,
                 created_at, updated_at, version)
            VALUES (?, '99887766-5544-3328-2182-000000000006', ?, ?, ?, ?,
                    '2026-12-11 00:00:00', 'SIGNAL_READY', 1000, 100, 1, 100, JSON_OBJECT(),
                    'NOT_STARTED', 'NOT_STARTED', ?, ?, ?, ?, 998877665544334099,
                    UTC_TIMESTAMP(), UTC_TIMESTAMP(), 4)
            """, ROUND_ID, STRATEGY_ID, INSTANCE_ID, CREDENTIAL_ID, SYMBOL,
            LONG_KEY, SHORT_KEY, LONG_KEY, SHORT_KEY);
    }

    @AfterEach
    void tearDown() {
        deleteFixtures();
    }

    @Test
    void realMySqlRoundCasFailureRollsBackBothLegStatesAndSuccessfulDispatchCommitsThem() throws Exception {
        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        var globalConfig = new GlobalConfig();
        globalConfig.setDbConfig(new GlobalConfig.DbConfig());
        globalConfig.setIdentifierGenerator(new DefaultIdentifierGenerator());
        GlobalConfigUtils.setGlobalConfig(configuration, globalConfig);
        configuration.addMapper(OpenCapacityMapper.class);
        configuration.addMapper(QuantStrategyHedgeRoundMapper.class);
        configuration.addMapper(QuantExecutionRecordMapper.class);
        configuration.addMapper(QuantStrategyPositionStateMapper.class);
        configuration.addMapper(QuantStrategyHedgePositionStateMapper.class);
        configuration.setEnvironment(new Environment("mysql-test", new SpringManagedTransactionFactory(), dataSource));
        for (String mapperPath : new String[] {
            "mapper/quant/OpenCapacityMapper.xml",
            "mapper/quant/QuantExecutionRecordMapper.xml",
            "mapper/quant/strategy/dualhedge/QuantStrategyHedgeRoundMapper.xml",
            "mapper/quant/QuantStrategyPositionStateMapper.xml",
            "mapper/quant/strategy/dualhedge/hedge/QuantStrategyHedgePositionStateMapper.xml"
        }) {
            var resource = new ClassPathResource(mapperPath);
            try (var input = resource.getInputStream()) {
                new XMLMapperBuilder(input, configuration, resource.toString(), configuration.getSqlFragments()).parse();
            }
        }

        var sessionFactory = new MybatisSqlSessionFactoryBuilder().build(configuration);
        var session = new SqlSessionTemplate(sessionFactory);
        var capacityMapper = session.getMapper(OpenCapacityMapper.class);
        var roundMapper = session.getMapper(QuantStrategyHedgeRoundMapper.class);
        var positionStateMapper = session.getMapper(QuantStrategyPositionStateMapper.class);
        var executionRecordMapper = session.getMapper(QuantExecutionRecordMapper.class);
        var risk = mock(RiskDecisionService.class);
        var transactionManager = new DataSourceTransactionManager(dataSource);
        var capacity = new OpenCapacityService(capacityMapper, transactionManager, risk, java.util.List.of());
        var rounds = new QuantStrategyHedgeRoundService(roundMapper);
        var commonPositionStates = new StrategyPositionStateService(positionStateMapper);
        var positionStates = new DualHedgePositionStateService(commonPositionStates,
            session.getMapper(QuantStrategyHedgePositionStateMapper.class));
        var executionRecords = new ExecutionRecordService(executionRecordMapper);
        var target = new QuantStrategyHedgeOpeningCoordinator(capacity, executionRecords, rounds, positionStates);
        var proxyFactory = new ProxyFactory(target);
        proxyFactory.setProxyTargetClass(true);
        proxyFactory.addAdvice(new TransactionInterceptor(transactionManager, new AnnotationTransactionAttributeSource()));
        var coordinator = (QuantStrategyHedgeOpeningCoordinator) proxyFactory.getProxy();

        var rule = new ExchangeGateway.SymbolRule(SYMBOL, "USDT", 2, 3,
            new BigDecimal("0.01"), new BigDecimal("0.001"), new BigDecimal("0.001"),
            new BigDecimal("100000"), new BigDecimal("100000"), new BigDecimal("5"), "TRADING");
        var credential = new ExchangeGateway.Credential(null, null, null, "PAPER");
        var longCommand = command(credential, rule, "BUY", "LONG", LONG_KEY);
        var shortCommand = command(credential, rule, "SELL", "SHORT", SHORT_KEY);
        var preparation = new RuntimeTradingPreparationSnapshot(
            new ExchangeGateway.PositionMode(true), rule, Long.MAX_VALUE);

        assertThrows(QuantStrategyHedgeRoundService.RoundConflictException.class,
            () -> coordinator.reserveAndBeginDispatch(ROUND_ID, 4,
                longCommand, new BigDecimal("100"), shortCommand, new BigDecimal("100"),
                null, null, preparation));

        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_open_capacity WHERE credential_id=? AND idempotency_key IN (?, ?)",
            Integer.class, CREDENTIAL_ID, LONG_KEY, SHORT_KEY));
        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_strategy_position_state WHERE instance_id=? AND leg_key IN ('LONG', 'SHORT')",
            Integer.class, INSTANCE_ID));
        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_execution_record WHERE credential_id=? AND idempotency_key IN (?, ?)",
            Integer.class, CREDENTIAL_ID, LONG_KEY, SHORT_KEY));
        assertEquals("SIGNAL_READY", jdbc.queryForObject(
            "SELECT status FROM quant_strategy_hedge_round WHERE id=?", String.class, ROUND_ID));
        assertEquals(998877665544334099L, jdbc.queryForObject(
            "SELECT long_order_id FROM quant_strategy_hedge_round WHERE id=?", Long.class, ROUND_ID));
        assertEquals(4, jdbc.queryForObject(
            "SELECT version FROM quant_strategy_hedge_round WHERE id=?", Integer.class, ROUND_ID));

        jdbc.update("UPDATE quant_strategy_hedge_round SET long_order_id=NULL WHERE id=?", ROUND_ID);
        coordinator.reserveAndBeginDispatch(ROUND_ID, 4,
            longCommand, new BigDecimal("100"), shortCommand, new BigDecimal("100"),
            null, null, preparation);

        assertEquals("OPENING", jdbc.queryForObject(
            "SELECT status FROM quant_strategy_hedge_round WHERE id=?", String.class, ROUND_ID));
        assertEquals(2, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_strategy_position_state WHERE instance_id=? AND leg_key IN ('LONG', 'SHORT') AND status='OPEN_PENDING' AND pending_action='OPEN'",
            Integer.class, INSTANCE_ID));
        assertEquals(2, jdbc.queryForObject(
            "SELECT COUNT(DISTINCT position_cycle_key) FROM quant_strategy_position_state WHERE instance_id=? AND leg_key IN ('LONG', 'SHORT')",
            Integer.class, INSTANCE_ID));
        assertEquals(2, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_open_capacity WHERE credential_id=? AND idempotency_key IN (?, ?)",
            Integer.class, CREDENTIAL_ID, LONG_KEY, SHORT_KEY));
        assertEquals(2, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_execution_record WHERE credential_id=? AND idempotency_key IN (?, ?) AND operation_type='OPEN' AND execution_status='RESERVED' AND target_quantity=1",
            Integer.class, CREDENTIAL_ID, LONG_KEY, SHORT_KEY));
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_execution_record WHERE credential_id=? AND idempotency_key=? AND client_order_id=?",
            Integer.class, CREDENTIAL_ID, LONG_KEY, LONG_KEY));
        assertEquals(1, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_execution_record WHERE credential_id=? AND idempotency_key=? AND client_order_id=?",
            Integer.class, CREDENTIAL_ID, SHORT_KEY, SHORT_KEY));

        assertThrows(IllegalStateException.class, () -> coordinator.claimReservedOpenForDispatch(
            CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, SYMBOL, LONG_KEY, SHORT_KEY));
        assertEquals(0, jdbc.queryForObject(
            "SELECT COUNT(*) FROM quant_execution_record WHERE credential_id=? AND idempotency_key=? AND claim_token IS NOT NULL",
            Integer.class, CREDENTIAL_ID, LONG_KEY));

        var longDispatch = coordinator.claimReservedOpenForDispatch(
            CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, SYMBOL, LONG_KEY, LONG_KEY);
        var shortDispatch = coordinator.claimReservedOpenForDispatch(
            CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, SYMBOL, SHORT_KEY, SHORT_KEY);
        assertEquals("LONG", longDispatch.positionSide());
        assertEquals("SHORT", shortDispatch.positionSide());
        assertEquals("RESERVED", longDispatch.reservation().getExecutionStatus());
        assertEquals("RESERVED", shortDispatch.reservation().getExecutionStatus());
        assertEquals(longDispatch.claimToken(), longDispatch.reservation().getClaimToken());
        assertEquals(shortDispatch.claimToken(), shortDispatch.reservation().getClaimToken());

    }

    private OpenPositionCommand command(ExchangeGateway.Credential credential, ExchangeGateway.SymbolRule rule,
                                        String side, String positionSide, String idempotencyKey) {
        return new OpenPositionCommand(CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, credential, SYMBOL,
            side, "MARKET", BigDecimal.ONE, new BigDecimal("100"), positionSide, idempotencyKey,
            "PAPER", rule, 1, "ISOLATED", null, new BigDecimal("100"),
            Instant.now().plusSeconds(60), Instant.now(), null, null,
            new OpenPositionCommand.ExecutionRuleSnapshot(rule.marketStepSize(), rule.marketMinQuantity(),
                rule.marketMaxQuantity(), rule.minNotional()));
    }

    private void deleteFixtures() {
        if (jdbc == null) {
            return;
        }
        jdbc.update("DELETE FROM quant_execution_record WHERE credential_id=? AND idempotency_key IN (?, ?)",
            CREDENTIAL_ID, LONG_KEY, SHORT_KEY);
        jdbc.update("DELETE FROM quant_open_capacity WHERE credential_id=? AND idempotency_key IN (?, ?)",
            CREDENTIAL_ID, LONG_KEY, SHORT_KEY);
        jdbc.update("DELETE FROM quant_strategy_hedge_round WHERE id=?", ROUND_ID);
        jdbc.update("DELETE FROM quant_strategy_position_state WHERE instance_id=?", INSTANCE_ID);
        jdbc.update("DELETE FROM quant_strategy_instance WHERE id=?", INSTANCE_ID);
        jdbc.update("DELETE FROM quant_strategy_symbol WHERE id=?", STRATEGY_SYMBOL_ID);
        jdbc.update("DELETE FROM quant_symbol WHERE id=?", SYMBOL_ID);
        jdbc.update("DELETE FROM quant_strategy WHERE id=?", STRATEGY_ID);
        jdbc.update("DELETE FROM quant_risk_config WHERE credential_id=?", CREDENTIAL_ID);
        jdbc.update("DELETE FROM quant_credential WHERE id=?", CREDENTIAL_ID);
    }
}
