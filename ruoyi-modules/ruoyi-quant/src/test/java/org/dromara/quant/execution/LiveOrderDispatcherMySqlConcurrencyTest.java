package org.dromara.quant.execution;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.session.Configuration;
import org.dromara.quant.execution.mapper.LiveOrderDispatchMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Tag("integration")
public class LiveOrderDispatcherMySqlConcurrencyTest {

    @Test
    void entryCleanupLeaseBlocksDispatchAcrossIndependentJvmProcesses() throws Exception {
        String baseUrl = System.getenv("AIQUANT_MYSQL_URL");
        String username = System.getenv("AIQUANT_MYSQL_USERNAME");
        String password = System.getenv("AIQUANT_MYSQL_PASSWORD");
        org.junit.jupiter.api.Assumptions.assumeTrue(
            baseUrl != null && username != null && password != null,
            "MySQL integration environment is not configured");

        String database = "aiquant_dispatch_nodes_" + UUID.randomUUID().toString().replace("-", "");
        String databaseUrl = databaseUrl(baseUrl, database);
        try (var connection = DriverManager.getConnection(baseUrl, username, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }

        Process nodeA = null;
        Process nodeB = null;
        Process nodeC = null;
        try {
            JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(databaseUrl, username, password));
            createSchema(jdbc);

            nodeA = startNodeProcess("hold-cleanup", databaseUrl, username, password);
            var nodeAOutput = new BufferedReader(new InputStreamReader(nodeA.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("CLEANUP_ACQUIRED", readLine(nodeAOutput),
                "独立 JVM 节点 A 应先取得账户交易对清理租约");
            assertEquals(1L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM quant_live_dispatch_guard
                WHERE credential_id=1 AND symbol='BTCUSDT'
                  AND cleanup_owner_token IS NOT NULL AND cleanup_lease_until>CURRENT_TIMESTAMP
                """, Long.class));

            nodeB = startNodeProcess("open-during-cleanup", databaseUrl, username, password);
            var nodeBOutput = new BufferedReader(new InputStreamReader(nodeB.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("DENIED", readLine(nodeBOutput),
                "独立 JVM 节点 B 的普通开仓必须被节点 A 的清理租约阻断");
            assertTrue(nodeB.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, nodeB.exitValue());
            assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM quant_order_dispatch_ticket", Long.class),
                "被清理租约阻断的节点不得写入派发票据");

            try (var input = new OutputStreamWriter(nodeA.getOutputStream(), StandardCharsets.UTF_8)) {
                input.write("\n");
                input.flush();
            }
            assertEquals("CLEANUP_RELEASED", readLine(nodeAOutput));
            assertTrue(nodeA.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, nodeA.exitValue());
            assertEquals(0L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM quant_live_dispatch_guard
                WHERE credential_id=1 AND symbol='BTCUSDT'
                  AND (cleanup_owner_token IS NOT NULL OR cleanup_lease_until IS NOT NULL)
                """, Long.class));

            nodeC = startNodeProcess("open-after-cleanup", databaseUrl, username, password);
            var nodeCOutput = new BufferedReader(new InputStreamReader(nodeC.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("OPEN_ACQUIRED_AFTER_RELEASE", readLine(nodeCOutput),
                "节点 A 完成清理并释放租约后，节点 C 应能取得同一交易对派发槽");
            assertTrue(nodeC.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, nodeC.exitValue());
            assertEquals("FAILED_NOT_SENT", jdbc.queryForObject("""
                SELECT dispatch_status FROM quant_order_dispatch_ticket
                WHERE credential_id=1 AND symbol='BTCUSDT' AND idempotency_key='open-after-cleanup'
                """, String.class));
            assertNull(jdbc.queryForObject("""
                SELECT active_dispatch_key FROM quant_live_dispatch_guard
                WHERE credential_id=1 AND symbol='BTCUSDT'
                """, String.class));
        } finally {
            if (nodeA != null && nodeA.isAlive()) {
                nodeA.destroyForcibly();
            }
            if (nodeB != null && nodeB.isAlive()) {
                nodeB.destroyForcibly();
            }
            if (nodeC != null && nodeC.isAlive()) {
                nodeC.destroyForcibly();
            }
            try (var connection = DriverManager.getConnection(baseUrl, username, password);
                 var statement = connection.createStatement()) {
                statement.execute("DROP DATABASE " + database);
            }
        }
    }

    private static void createSchema(JdbcTemplate jdbc) {
        jdbc.execute("""
            CREATE TABLE quant_live_dispatch_guard (
              credential_id BIGINT NOT NULL,
              symbol VARCHAR(32) NOT NULL,
              active_dispatch_key VARCHAR(160) NULL,
              cleanup_owner_token VARCHAR(36) NULL,
              cleanup_lease_until DATETIME(6) NULL,
              updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
              PRIMARY KEY (credential_id, symbol)
            ) ENGINE=InnoDB
            """);
        jdbc.execute("""
            CREATE TABLE quant_order_dispatch_ticket (
              id BIGINT NOT NULL AUTO_INCREMENT,
              credential_id BIGINT NOT NULL,
              symbol VARCHAR(32) NOT NULL,
              idempotency_key VARCHAR(160) NOT NULL,
              operation_type VARCHAR(16) NOT NULL,
              client_order_id VARCHAR(80) NOT NULL,
              strategy_instance_id BIGINT NULL,
              lease_epoch BIGINT NULL,
              dispatch_status VARCHAR(32) NOT NULL,
              exchange_order_id BIGINT NULL,
              created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
              updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
              PRIMARY KEY (id),
              UNIQUE KEY uk_live_ticket_credential_key (credential_id, idempotency_key)
            ) ENGINE=InnoDB
            """);
    }

    private static Process startNodeProcess(String mode, String url, String username, String password) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        String javaExecutable = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder process = new ProcessBuilder(javaExecutable, "-cp", classpath,
            LiveOrderDispatcherMySqlConcurrencyTest.class.getName(), mode);
        process.environment().put("AIQUANT_MYSQL_URL", url);
        process.environment().put("AIQUANT_MYSQL_USERNAME", username);
        process.environment().put("AIQUANT_MYSQL_PASSWORD", password);
        process.redirectErrorStream(true);
        return process.start();
    }

    public static void main(String[] args) throws Exception {
        String url = System.getenv("AIQUANT_MYSQL_URL");
        String username = System.getenv("AIQUANT_MYSQL_USERNAME");
        String password = System.getenv("AIQUANT_MYSQL_PASSWORD");
        var dataSource = new DriverManagerDataSource(url, username, password);
        var dispatcher = new LiveOrderDispatcher(mapper(dataSource), new DataSourceTransactionManager(dataSource));
        switch (args[0]) {
            case "hold-cleanup" -> {
                try (var lease = dispatcher.tryAcquireEntryProtectionCleanup(1L, "BTCUSDT")) {
                    if (lease == null) {
                        throw new IllegalStateException("Node A could not acquire entry cleanup lease");
                    }
                    System.out.println("CLEANUP_ACQUIRED");
                    System.out.flush();
                    if (System.in.read() < 0) {
                        throw new IllegalStateException("Parent process closed node A input");
                    }
                    lease.check();
                    lease.complete();
                }
                System.out.println("CLEANUP_RELEASED");
            }
            case "open-during-cleanup" -> {
                if (dispatcher.tryAcquireEntryProtectionCleanup(1L, "BTCUSDT") != null) {
                    System.out.println("UNEXPECTED_CLEANUP_ACQUIRED");
                    return;
                }
                try {
                    var ticket = dispatcher.begin(1L, "BTCUSDT", "open-during-cleanup",
                        "OPEN", "client-open-during-cleanup", null, null);
                    dispatcher.notSent(ticket);
                    System.out.println("UNEXPECTED_OPEN_ALLOWED");
                } catch (LiveOrderDispatcher.DispatchBlockedException blocked) {
                    System.out.println("DENIED");
                }
            }
            case "open-after-cleanup" -> {
                var ticket = dispatcher.begin(1L, "BTCUSDT", "open-after-cleanup",
                    "OPEN", "client-open-after-cleanup", null, null);
                System.out.println("OPEN_ACQUIRED_AFTER_RELEASE");
                System.out.flush();
                dispatcher.notSent(ticket);
            }
            default -> throw new IllegalArgumentException("Unknown node process mode: " + args[0]);
        }
    }

    private static LiveOrderDispatchMapper mapper(DataSource dataSource) throws Exception {
        Configuration configuration = new Configuration();
        configuration.addMapper(LiveOrderDispatchMapper.class);
        try (var input = Resources.getResourceAsStream("mapper/quant/LiveOrderDispatchMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/quant/LiveOrderDispatchMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        var factory = new org.mybatis.spring.SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        factory.afterPropertiesSet();
        return new org.mybatis.spring.SqlSessionTemplate(factory.getObject()).getMapper(LiveOrderDispatchMapper.class);
    }

    private static String readLine(BufferedReader reader) throws Exception {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return reader.readLine();
            } catch (java.io.IOException ex) {
                throw new java.util.concurrent.CompletionException(ex);
            }
        }).get(10, TimeUnit.SECONDS);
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
