package org.dromara.quant.execution;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

@Tag("integration")
class StrategyPositionProjectionMySqlConcurrencyTest {

    @Test
    void concurrentSiblingFillsLockEligibleInstancesInOneStableOrderOnMysql() throws Exception {
        String baseUrl = System.getenv("AIQUANT_MYSQL_URL");
        String username = System.getenv("AIQUANT_MYSQL_USERNAME");
        String password = System.getenv("AIQUANT_MYSQL_PASSWORD");
        org.junit.jupiter.api.Assumptions.assumeTrue(
            baseUrl != null && username != null && password != null,
            "MySQL integration environment is not configured");

        String database = "aiquant_projection_lock_" + UUID.randomUUID().toString().replace("-", "");
        String databaseUrl = databaseUrl(baseUrl, database);
        try (var connection = DriverManager.getConnection(baseUrl, username, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }

        try {
            DataSource dataSource = new DriverManagerDataSource(databaseUrl, username, password);
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            jdbc.execute("""
                CREATE TABLE quant_strategy_instance (
                  id BIGINT NOT NULL PRIMARY KEY,
                  credential_id BIGINT NOT NULL,
                  strategy_symbol_id BIGINT NOT NULL,
                  created_at DATETIME(6),
                  fill_projection_status VARCHAR(16) NOT NULL,
                  UNIQUE KEY uk_quant_strategy_instance(strategy_symbol_id, credential_id)
                ) ENGINE=InnoDB
                """);
            jdbc.execute("""
                CREATE TABLE quant_strategy_symbol (
                  id BIGINT NOT NULL PRIMARY KEY,
                  symbol_id BIGINT NOT NULL
                ) ENGINE=InnoDB
                """);
            jdbc.execute("""
                CREATE TABLE quant_symbol (
                  id BIGINT NOT NULL PRIMARY KEY,
                  symbol VARCHAR(32) NOT NULL
                ) ENGINE=InnoDB
                """);
            jdbc.update("INSERT INTO quant_symbol(id,symbol) VALUES (100,'BTCUSDT')");
            jdbc.update("INSERT INTO quant_strategy_symbol(id,symbol_id) VALUES (10,100),(11,100)");
            jdbc.update("""
                INSERT INTO quant_strategy_instance
                  (id,credential_id,strategy_symbol_id,created_at,fill_projection_status)
                VALUES
                  (1,7,10,UTC_TIMESTAMP(6),'READY'),
                  (2,7,11,UTC_TIMESTAMP(6),'READY')
                """);

            var lockPlan = jdbc.queryForList("""
                EXPLAIN SELECT id FROM quant_strategy_instance FORCE INDEX (uk_quant_strategy_instance)
                WHERE credential_id=7
                  AND strategy_symbol_id IN (
                    SELECT ss.id FROM quant_strategy_symbol ss
                    JOIN quant_symbol s ON s.id=ss.symbol_id
                    WHERE UPPER(s.symbol)=UPPER('BTCUSDT')
                  )
                  AND (created_at IS NULL OR created_at<=TIMESTAMP('2100-01-01 00:00:00'))
                ORDER BY strategy_symbol_id
                """);
            assertTrue(lockPlan.stream().anyMatch(row ->
                "quant_strategy_instance".equals(row.get("table"))
                    && "uk_quant_strategy_instance".equals(row.get("key"))),
                "the locking query must use uk_quant_strategy_instance");

            var mapper = mapper(dataSource);
            var pool = Executors.newFixedThreadPool(2);
            try {
                for (int round = 0; round < 20; round++) {
                    jdbc.update("UPDATE quant_strategy_instance SET fill_projection_status='READY'");
                    var firstLocked = new CountDownLatch(1);
                    var secondAttempting = new CountDownLatch(1);
                    var releaseFirst = new CountDownLatch(1);
                    var lockCalls = new AtomicInteger();
                    StrategyPositionProjectionMapper observedMapper = (StrategyPositionProjectionMapper) Proxy.newProxyInstance(
                        StrategyPositionProjectionMapper.class.getClassLoader(), new Class<?>[]{StrategyPositionProjectionMapper.class},
                        (proxy, method, args) -> {
                            if (!method.getName().equals("lockInstancesForSymbol")) {
                                return invokeMapper(mapper, method, args);
                            }
                            int invocation = lockCalls.incrementAndGet();
                            if (invocation == 1) {
                                Object result = invokeMapper(mapper, method, args);
                                firstLocked.countDown();
                                if (!releaseFirst.await(5, TimeUnit.SECONDS)) {
                                    throw new IllegalStateException("Timed out holding first projection row locks");
                                }
                                return result;
                            }
                            if (invocation == 2) {
                                secondAttempting.countDown();
                            }
                            return invokeMapper(mapper, method, args);
                        });
                    var service = new StrategyPositionProjectionService(observedMapper,
                        mock(StrategyPositionRuntimeProjection.class), new DataSourceTransactionManager(dataSource));
                    var first = pool.submit(() -> {
                        service.blockSiblingInstancesForStrategyFill(7L, "BTCUSDT",
                            LocalDateTime.of(2100, 1, 1, 0, 0), 1L);
                        return null;
                    });
                    assertTrue(firstLocked.await(5, TimeUnit.SECONDS),
                        "first transaction must acquire the eligible instance row locks");
                    var second = pool.submit(() -> {
                        service.blockSiblingInstancesForStrategyFill(7L, "BTCUSDT",
                            LocalDateTime.of(2100, 1, 1, 0, 0), 2L);
                        return null;
                    });
                    assertTrue(secondAttempting.await(5, TimeUnit.SECONDS),
                        "second transaction must reach the same locking query");
                    boolean secondWaitedOnMysqlLock;
                    try {
                        secondWaitedOnMysqlLock = awaitMysqlRowLockWait(jdbc, database);
                    } finally {
                        releaseFirst.countDown();
                    }
                    assertTrue(secondWaitedOnMysqlLock,
                        "second transaction must be observed waiting on an InnoDB row lock");
                    first.get(10, TimeUnit.SECONDS);
                    second.get(10, TimeUnit.SECONDS);

                    assertEquals(2, jdbc.queryForObject("""
                        SELECT COUNT(*) FROM quant_strategy_instance
                        WHERE credential_id=7 AND fill_projection_status='BLOCKED'
                        """, Integer.class), "both concurrently active sibling instances must be blocked");
                }
            } finally {
                pool.shutdownNow();
                assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
            }
        } finally {
            try (var connection = DriverManager.getConnection(baseUrl, username, password);
                 var statement = connection.createStatement()) {
                statement.execute("DROP DATABASE " + database);
            }
        }
    }

    private static Object invokeMapper(StrategyPositionProjectionMapper mapper,
                                       java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(mapper, args);
        } catch (InvocationTargetException exception) {
            throw exception.getCause();
        }
    }

    private static boolean awaitMysqlRowLockWait(JdbcTemplate jdbc, String database) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Integer waiting = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM performance_schema.data_lock_waits w
                JOIN performance_schema.data_locks requested
                  ON requested.ENGINE = w.ENGINE
                 AND requested.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                WHERE requested.OBJECT_SCHEMA = ?
                """, Integer.class, database);
            if (waiting != null && waiting > 0) {
                return true;
            }
            Thread.sleep(10);
        }
        return false;
    }

    private static StrategyPositionProjectionMapper mapper(DataSource dataSource) throws Exception {
        Configuration configuration = new Configuration();
        configuration.addMapper(StrategyPositionProjectionMapper.class);
        try (var input = Resources.getResourceAsStream("mapper/quant/StrategyPositionProjectionMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/quant/StrategyPositionProjectionMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        return new SqlSessionTemplate(factory.getObject()).getMapper(StrategyPositionProjectionMapper.class);
    }

    private static String databaseUrl(String baseUrl, String database) {
        int query = baseUrl.indexOf('?');
        String suffix = query < 0 ? "" : baseUrl.substring(query);
        String address = query < 0 ? baseUrl : baseUrl.substring(0, query);
        int slash = address.lastIndexOf('/');
        if (slash < "jdbc:mysql://".length()) {
            throw new IllegalArgumentException("Invalid AIQUANT_MYSQL_URL");
        }
        return address.substring(0, slash + 1) + database + suffix;
    }
}
