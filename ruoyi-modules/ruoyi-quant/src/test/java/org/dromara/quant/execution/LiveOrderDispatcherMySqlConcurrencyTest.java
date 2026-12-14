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


    @Test
    void unknownDispatchBlocksOtherJvmUntilExactExchangeRecovery() throws Exception {
        String baseUrl = System.getenv("AIQUANT_MYSQL_URL");
        String username = System.getenv("AIQUANT_MYSQL_USERNAME");
        String password = System.getenv("AIQUANT_MYSQL_PASSWORD");
        org.junit.jupiter.api.Assumptions.assumeTrue(
            baseUrl != null && username != null && password != null,
            "MySQL integration environment is not configured");

        String database = "aiquant_unknown_dispatch_nodes_" + UUID.randomUUID().toString().replace("-", "");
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

            nodeA = startNodeProcess("hold-unknown", databaseUrl, username, password);
            var nodeAOutput = new BufferedReader(new InputStreamReader(nodeA.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("UNKNOWN_HELD", readLine(nodeAOutput),
                "节点 A 必须先持久化 UNKNOWN 并继续持有账户交易对派发槽");
            assertEquals("UNKNOWN", jdbc.queryForObject("""
                SELECT t.dispatch_status
                FROM quant_live_dispatch_guard g
                JOIN quant_order_dispatch_ticket t
                  ON t.credential_id=g.credential_id AND t.symbol=g.symbol
                 AND t.idempotency_key=g.active_dispatch_key
                WHERE g.credential_id=1 AND g.symbol='ETHUSDT'
                """, String.class));

            // Simulate a node crash after the exchange request became UNKNOWN.
            nodeA.destroyForcibly();
            assertTrue(nodeA.waitFor(10, TimeUnit.SECONDS), "UNKNOWN 节点应能被强制终止");
            assertEquals(0L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM quant_live_dispatch_guard
                WHERE credential_id=1 AND symbol='ETHUSDT' AND active_dispatch_key IS NULL
                """, Long.class), "节点崩溃不得自动释放 UNKNOWN 派发槽");
            assertEquals("UNKNOWN", jdbc.queryForObject("""
                SELECT dispatch_status FROM quant_order_dispatch_ticket
                WHERE credential_id=1 AND symbol='ETHUSDT' AND idempotency_key='unknown-original'
                """, String.class), "节点崩溃后 UNKNOWN 票据必须保持未决");

            nodeB = startNodeProcess("open-during-unknown", databaseUrl, username, password);
            var nodeBOutput = new BufferedReader(new InputStreamReader(nodeB.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("DENIED", readLine(nodeBOutput),
                "节点 A 的 UNKNOWN 结果未核实时，节点 B 不得取得 OPEN 派发槽");
            assertTrue(nodeB.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, nodeB.exitValue());
            assertEquals(1L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM quant_order_dispatch_ticket
                WHERE credential_id=1 AND symbol='ETHUSDT'
                """, Long.class), "被 UNKNOWN 门禁阻断的节点不得新增票据");
            assertEquals("unknown-original", jdbc.queryForObject("""
                SELECT active_dispatch_key FROM quant_live_dispatch_guard
                WHERE credential_id=1 AND symbol='ETHUSDT'
                """, String.class));

            nodeC = startNodeProcess("recover-unknown-and-open", databaseUrl, username, password);
            var nodeCOutput = new BufferedReader(new InputStreamReader(nodeC.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("MISMATCHES_REJECTED", readLine(nodeCOutput),
                "错误票据键或 clientOrderId 不得恢复 UNKNOWN 派发票据");
            assertEquals("OPEN_ALLOWED_AFTER_RECOVERY", readLine(nodeCOutput),
                "节点 C 只有精确恢复原交易所订单事实后才能取得新的 OPEN 派发槽");
            assertTrue(nodeC.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, nodeC.exitValue());
            assertEquals("RECOVERED", jdbc.queryForObject("""
                SELECT dispatch_status FROM quant_order_dispatch_ticket
                WHERE credential_id=1 AND symbol='ETHUSDT' AND idempotency_key='unknown-original'
                """, String.class));
            assertEquals(987654321L, jdbc.queryForObject("""
                SELECT exchange_order_id FROM quant_order_dispatch_ticket
                WHERE credential_id=1 AND symbol='ETHUSDT' AND idempotency_key='unknown-original'
                """, Long.class));
            assertEquals("FAILED_NOT_SENT", jdbc.queryForObject("""
                SELECT dispatch_status FROM quant_order_dispatch_ticket
                WHERE credential_id=1 AND symbol='ETHUSDT' AND idempotency_key='open-after-unknown-recovery'
                """, String.class));
            assertNull(jdbc.queryForObject("""
                SELECT active_dispatch_key FROM quant_live_dispatch_guard
                WHERE credential_id=1 AND symbol='ETHUSDT'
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


    @Test
    void cleanupLeaseAndOpenDispatchRaceHaveExactlyOneWinnerAcrossIndependentJvmProcesses() throws Exception {
        String baseUrl = System.getenv("AIQUANT_MYSQL_URL");
        String username = System.getenv("AIQUANT_MYSQL_USERNAME");
        String password = System.getenv("AIQUANT_MYSQL_PASSWORD");
        org.junit.jupiter.api.Assumptions.assumeTrue(
            baseUrl != null && username != null && password != null,
            "MySQL integration environment is not configured");

        String database = "aiquant_dispatch_race_" + UUID.randomUUID().toString().replace("-", "");
        String databaseUrl = databaseUrl(baseUrl, database);
        try (var connection = DriverManager.getConnection(baseUrl, username, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }

        try {
            JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(databaseUrl, username, password));
            createSchema(jdbc);

            for (String symbol : java.util.List.of("XRPUSDT", "ADAUSDT", "SOLUSDT", "DOGEUSDT", "LINKUSDT")) {
                Process cleanupNode = null;
                Process openNode = null;
                try {
                    cleanupNode = startRaceNodeProcess("race-cleanup", databaseUrl, username, password, symbol);
                    openNode = startRaceNodeProcess("race-open", databaseUrl, username, password, symbol);
                    var cleanupOutput = new BufferedReader(new InputStreamReader(cleanupNode.getInputStream(), StandardCharsets.UTF_8));
                    var openOutput = new BufferedReader(new InputStreamReader(openNode.getInputStream(), StandardCharsets.UTF_8));
                    assertEquals("READY_CLEANUP", readLine(cleanupOutput), "清理节点必须先就绪 symbol=" + symbol);
                    assertEquals("READY_OPEN", readLine(openOutput), "OPEN 节点必须先就绪 symbol=" + symbol);

                    Process finalCleanupNode = cleanupNode;
                    Process finalOpenNode = openNode;
                    CompletableFuture<Void> cleanupStart = CompletableFuture.runAsync(() -> sendSignal(finalCleanupNode));
                    CompletableFuture<Void> openStart = CompletableFuture.runAsync(() -> sendSignal(finalOpenNode));
                    CompletableFuture.allOf(cleanupStart, openStart).get(5, TimeUnit.SECONDS);

                    String cleanupResult = readLine(cleanupOutput);
                    String openResult = readLine(openOutput);
                    boolean cleanupWon = "CLEANUP_WON".equals(cleanupResult);
                    boolean openWon = "OPEN_WON".equals(openResult);
                    assertNotEquals(cleanupWon, openWon,
                        "同一 MySQL 账户交易对的清理租约与 OPEN 派发必须恰好一个成功 symbol=" + symbol);
                    assertTrue(cleanupWon || "CLEANUP_LOST".equals(cleanupResult),
                        "清理租约节点返回了未知竞争结果 symbol=" + symbol + " result=" + cleanupResult);
                    assertTrue(openWon || "OPEN_LOST".equals(openResult),
                        "OPEN 派发节点返回了未知竞争结果 symbol=" + symbol + " result=" + openResult);

                    String dispatchKey = "race-open-" + symbol;
                    if (cleanupWon) {
                        assertEquals(1L, jdbc.queryForObject("""
                            SELECT COUNT(*) FROM quant_live_dispatch_guard
                            WHERE credential_id=1 AND symbol=?
                              AND cleanup_owner_token IS NOT NULL
                              AND cleanup_lease_until>CURRENT_TIMESTAMP
                              AND active_dispatch_key IS NULL
                            """, Long.class, symbol));
                        assertEquals(0L, jdbc.queryForObject("""
                            SELECT COUNT(*) FROM quant_order_dispatch_ticket
                            WHERE credential_id=1 AND symbol=?
                            """, Long.class, symbol));
                        sendSignal(cleanupNode);
                        assertEquals("CLEANUP_RELEASED", readLine(cleanupOutput));
                    } else {
                        assertEquals(dispatchKey, jdbc.queryForObject("""
                            SELECT active_dispatch_key FROM quant_live_dispatch_guard
                            WHERE credential_id=1 AND symbol=?
                            """, String.class, symbol));
                        assertEquals(1L, jdbc.queryForObject("""
                            SELECT COUNT(*) FROM quant_order_dispatch_ticket
                            WHERE credential_id=1 AND symbol=? AND idempotency_key=?
                              AND dispatch_status='DISPATCHING'
                            """, Long.class, symbol, dispatchKey));
                        sendSignal(openNode);
                        assertEquals("OPEN_RELEASED", readLine(openOutput));
                    }

                    assertTrue(cleanupNode.waitFor(10, TimeUnit.SECONDS));
                    assertEquals(0, cleanupNode.exitValue());
                    assertTrue(openNode.waitFor(10, TimeUnit.SECONDS));
                    assertEquals(0, openNode.exitValue());
                    assertEquals(0L, jdbc.queryForObject("""
                        SELECT COUNT(*) FROM quant_live_dispatch_guard
                        WHERE credential_id=1 AND symbol=?
                          AND (active_dispatch_key IS NOT NULL
                            OR cleanup_owner_token IS NOT NULL
                            OR cleanup_lease_until IS NOT NULL)
                        """, Long.class, symbol),
                        "每轮竞争获胜方释放后账户交易对门禁必须回到空闲状态 symbol=" + symbol);
                } finally {
                    if (cleanupNode != null && cleanupNode.isAlive()) {
                        cleanupNode.destroyForcibly();
                    }
                    if (openNode != null && openNode.isAlive()) {
                        openNode.destroyForcibly();
                    }
                }
            }
        } finally {
            try (var connection = DriverManager.getConnection(baseUrl, username, password);
                 var statement = connection.createStatement()) {
                statement.execute("DROP DATABASE " + database);
            }
        }
    }



    @Test
    void twoCleanupLeasesForSameAccountSymbolHaveExactlyOneWinnerAcrossIndependentJvmProcesses() throws Exception {
        String baseUrl = System.getenv("AIQUANT_MYSQL_URL");
        String username = System.getenv("AIQUANT_MYSQL_USERNAME");
        String password = System.getenv("AIQUANT_MYSQL_PASSWORD");
        org.junit.jupiter.api.Assumptions.assumeTrue(
            baseUrl != null && username != null && password != null,
            "MySQL integration environment is not configured");

        String database = "aiquant_cleanup_race_" + UUID.randomUUID().toString().replace("-", "");
        String databaseUrl = databaseUrl(baseUrl, database);
        try (var connection = DriverManager.getConnection(baseUrl, username, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }

        try {
            JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(databaseUrl, username, password));
            createSchema(jdbc);

            for (String symbol : java.util.List.of("AVAXUSDT", "DOTUSDT", "ATOMUSDT", "NEARUSDT", "APTUSDT")) {
                Process cleanupNodeA = null;
                Process cleanupNodeB = null;
                try {
                    cleanupNodeA = startRaceNodeProcess("race-cleanup", databaseUrl, username, password, symbol);
                    cleanupNodeB = startRaceNodeProcess("race-cleanup", databaseUrl, username, password, symbol);
                    var cleanupOutputA = new BufferedReader(new InputStreamReader(cleanupNodeA.getInputStream(), StandardCharsets.UTF_8));
                    var cleanupOutputB = new BufferedReader(new InputStreamReader(cleanupNodeB.getInputStream(), StandardCharsets.UTF_8));
                    assertEquals("READY_CLEANUP", readLine(cleanupOutputA), "清理节点 A 必须先就绪 symbol=" + symbol);
                    assertEquals("READY_CLEANUP", readLine(cleanupOutputB), "清理节点 B 必须先就绪 symbol=" + symbol);

                    Process finalCleanupNodeA = cleanupNodeA;
                    Process finalCleanupNodeB = cleanupNodeB;
                    CompletableFuture<Void> cleanupStartA = CompletableFuture.runAsync(() -> sendSignal(finalCleanupNodeA));
                    CompletableFuture<Void> cleanupStartB = CompletableFuture.runAsync(() -> sendSignal(finalCleanupNodeB));
                    CompletableFuture.allOf(cleanupStartA, cleanupStartB).get(5, TimeUnit.SECONDS);

                    String cleanupResultA = readLine(cleanupOutputA);
                    String cleanupResultB = readLine(cleanupOutputB);
                    boolean cleanupAWon = "CLEANUP_WON".equals(cleanupResultA);
                    boolean cleanupBWon = "CLEANUP_WON".equals(cleanupResultB);
                    assertNotEquals(cleanupAWon, cleanupBWon,
                        "同一 MySQL 账户交易对的两个清理节点必须恰好一个取得租约 symbol=" + symbol
                            + " resultA=" + cleanupResultA + " resultB=" + cleanupResultB);
                    assertTrue(cleanupAWon || "CLEANUP_LOST".equals(cleanupResultA),
                        "清理节点 A 返回未知竞争结果 symbol=" + symbol + " result=" + cleanupResultA);
                    assertTrue(cleanupBWon || "CLEANUP_LOST".equals(cleanupResultB),
                        "清理节点 B 返回未知竞争结果 symbol=" + symbol + " result=" + cleanupResultB);

                    assertEquals(1L, jdbc.queryForObject("""
                        SELECT COUNT(*) FROM quant_live_dispatch_guard
                        WHERE credential_id=1 AND symbol=?
                          AND cleanup_owner_token IS NOT NULL
                          AND cleanup_lease_until>CURRENT_TIMESTAMP
                          AND active_dispatch_key IS NULL
                        """, Long.class, symbol),
                        "两个节点竞争后数据库只能保留一个有效清理租约 symbol=" + symbol);

                    Process winner = cleanupAWon ? cleanupNodeA : cleanupNodeB;
                    BufferedReader winnerOutput = cleanupAWon ? cleanupOutputA : cleanupOutputB;
                    sendSignal(winner);
                    assertEquals("CLEANUP_RELEASED", readLine(winnerOutput));
                    assertTrue(cleanupNodeA.waitFor(10, TimeUnit.SECONDS));
                    assertEquals(0, cleanupNodeA.exitValue());
                    assertTrue(cleanupNodeB.waitFor(10, TimeUnit.SECONDS));
                    assertEquals(0, cleanupNodeB.exitValue());
                    assertEquals(0L, jdbc.queryForObject("""
                        SELECT COUNT(*) FROM quant_live_dispatch_guard
                        WHERE credential_id=1 AND symbol=?
                          AND (cleanup_owner_token IS NOT NULL OR cleanup_lease_until IS NOT NULL)
                        """, Long.class, symbol),
                        "获胜清理节点释放后账户交易对租约必须回到空闲状态 symbol=" + symbol);
                } finally {
                    if (cleanupNodeA != null && cleanupNodeA.isAlive()) {
                        cleanupNodeA.destroyForcibly();
                    }
                    if (cleanupNodeB != null && cleanupNodeB.isAlive()) {
                        cleanupNodeB.destroyForcibly();
                    }
                }
            }
        } finally {
            try (var connection = DriverManager.getConnection(baseUrl, username, password);
                 var statement = connection.createStatement()) {
                statement.execute("DROP DATABASE " + database);
            }
        }
    }

    @Test
    void activeCleanupLeaseHeartbeatPreventsCrossJvmTakeover() throws Exception {
        String baseUrl = System.getenv("AIQUANT_MYSQL_URL");
        String username = System.getenv("AIQUANT_MYSQL_USERNAME");
        String password = System.getenv("AIQUANT_MYSQL_PASSWORD");
        org.junit.jupiter.api.Assumptions.assumeTrue(
            baseUrl != null && username != null && password != null,
            "MySQL integration environment is not configured");

        String database = "aiquant_cleanup_heartbeat_" + UUID.randomUUID().toString().replace("-", "");
        String databaseUrl = databaseUrl(baseUrl, database);
        try (var connection = DriverManager.getConnection(baseUrl, username, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }

        Process ownerNode = null;
        Process contenderNode = null;
        try {
            JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(databaseUrl, username, password));
            createSchema(jdbc);
            ownerNode = startNodeProcess("hold-cleanup-heartbeat", databaseUrl, username, password);
            var ownerOutput = new BufferedReader(new InputStreamReader(ownerNode.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("CLEANUP_HEARTBEAT_ACQUIRED", readLine(ownerOutput));
            String owner = jdbc.queryForObject("""
                SELECT cleanup_owner_token FROM quant_live_dispatch_guard
                WHERE credential_id=1 AND symbol='SOLUSDT'
                """, String.class);
            java.sql.Timestamp initialLeaseUntil = jdbc.queryForObject("""
                SELECT cleanup_lease_until FROM quant_live_dispatch_guard
                WHERE credential_id=1 AND symbol='SOLUSDT'
                """, java.sql.Timestamp.class);
            assertNotNull(owner);
            assertNotNull(initialLeaseUntil);

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(16);
            java.sql.Timestamp renewedLeaseUntil = initialLeaseUntil;
            while (System.nanoTime() < deadline && !renewedLeaseUntil.after(initialLeaseUntil)) {
                Thread.sleep(200);
                renewedLeaseUntil = jdbc.queryForObject("""
                    SELECT cleanup_lease_until FROM quant_live_dispatch_guard
                    WHERE credential_id=1 AND symbol='SOLUSDT'
                    """, java.sql.Timestamp.class);
            }
            assertTrue(renewedLeaseUntil.after(initialLeaseUntil),
                "活动节点心跳应在租约到期前续期数据库租约");

            contenderNode = startNodeProcess("takeover-cleanup", databaseUrl, username, password);
            var contenderOutput = new BufferedReader(new InputStreamReader(contenderNode.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("CLEANUP_TAKEOVER_DENIED", readLine(contenderOutput),
                "活动租约有效时，独立 JVM 节点不得接管");
            assertTrue(contenderNode.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, contenderNode.exitValue());
            assertEquals(owner, jdbc.queryForObject("""
                SELECT cleanup_owner_token FROM quant_live_dispatch_guard
                WHERE credential_id=1 AND symbol='SOLUSDT'
                """, String.class), "续期后 owner token 必须保持不变");

            sendSignal(ownerNode);
            assertEquals("CLEANUP_HEARTBEAT_RELEASED", readLine(ownerOutput));
            assertTrue(ownerNode.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, ownerNode.exitValue());
            assertEquals(0L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM quant_live_dispatch_guard
                WHERE credential_id=1 AND symbol='SOLUSDT'
                  AND (cleanup_owner_token IS NOT NULL OR cleanup_lease_until IS NOT NULL)
                """, Long.class), "原 owner 完成后应释放租约");
        } finally {
            if (ownerNode != null && ownerNode.isAlive()) {
                ownerNode.destroyForcibly();
            }
            if (contenderNode != null && contenderNode.isAlive()) {
                contenderNode.destroyForcibly();
            }
            try (var connection = DriverManager.getConnection(baseUrl, username, password);
                 var statement = connection.createStatement()) {
                statement.execute("DROP DATABASE " + database);
            }
        }
    }

    @Test
    void expiredCleanupLeaseCanBeTakenOverAndStaleOwnerCannotMutateNewLeaseAcrossJvmProcesses() throws Exception {
        String baseUrl = System.getenv("AIQUANT_MYSQL_URL");
        String username = System.getenv("AIQUANT_MYSQL_USERNAME");
        String password = System.getenv("AIQUANT_MYSQL_PASSWORD");
        org.junit.jupiter.api.Assumptions.assumeTrue(
            baseUrl != null && username != null && password != null,
            "MySQL integration environment is not configured");

        String database = "aiquant_cleanup_takeover_" + UUID.randomUUID().toString().replace("-", "");
        String databaseUrl = databaseUrl(baseUrl, database);
        try (var connection = DriverManager.getConnection(baseUrl, username, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + database);
        }

        Process oldNode = null;
        Process newNode = null;
        try {
            JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(databaseUrl, username, password));
            createSchema(jdbc);
            oldNode = startNodeProcess("hold-cleanup-crash", databaseUrl, username, password);
            var oldOutput = new BufferedReader(new InputStreamReader(oldNode.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("CLEANUP_ACQUIRED_FOR_CRASH", readLine(oldOutput));
            String oldOwner = jdbc.queryForObject("""
                SELECT cleanup_owner_token FROM quant_live_dispatch_guard
                WHERE credential_id=1 AND symbol='SOLUSDT'
                """, String.class);
            assertNotNull(oldOwner);

            oldNode.destroyForcibly();
            assertTrue(oldNode.waitFor(10, TimeUnit.SECONDS), "旧清理节点应被强制终止");
            assertEquals(oldOwner, jdbc.queryForObject("""
                SELECT cleanup_owner_token FROM quant_live_dispatch_guard
                WHERE credential_id=1 AND symbol='SOLUSDT'
                """, String.class), "旧节点崩溃不得自动清除数据库租约");

            // Move the database lease deadline into the past to exercise the same
            // expiry predicate without sleeping for the production 30-second TTL.
            assertEquals(1, jdbc.update("""
                UPDATE quant_live_dispatch_guard
                SET cleanup_lease_until=DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 1 SECOND)
                WHERE credential_id=1 AND symbol='SOLUSDT' AND cleanup_owner_token=?
                """, oldOwner));

            newNode = startNodeProcess("takeover-cleanup", databaseUrl, username, password);
            var newOutput = new BufferedReader(new InputStreamReader(newNode.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("CLEANUP_TAKEOVER_ACQUIRED", readLine(newOutput),
                "旧租约过期后，独立 JVM 节点 B 应能接管清理门禁");

            String newOwner = jdbc.queryForObject("""
                SELECT cleanup_owner_token FROM quant_live_dispatch_guard
                WHERE credential_id=1 AND symbol='SOLUSDT'
                """, String.class);
            assertNotNull(newOwner);
            assertNotEquals(oldOwner, newOwner, "接管必须生成新的 owner token");

            LiveOrderDispatchMapper mapper = mapper(new DriverManagerDataSource(databaseUrl, username, password));
            assertEquals(0, mapper.renewEntryProtectionCleanup(1L, "SOLUSDT", oldOwner),
                "旧 owner 不得续期新节点租约");
            assertEquals(0L, mapper.countOwnedEntryProtectionCleanup(1L, "SOLUSDT", oldOwner),
                "旧 owner 不得再被识别为租约持有者");
            assertEquals(0, mapper.claimDuringEntryProtectionCleanup(1L, "SOLUSDT",
                "stale-cleanup-dispatch", oldOwner), "旧 owner 不得在新租约下派发保护撤单");
            assertEquals(0, mapper.releaseEntryProtectionCleanup(1L, "SOLUSDT", oldOwner),
                "旧 owner 不得释放新节点持有的租约");
            assertEquals(newOwner, jdbc.queryForObject("""
                SELECT cleanup_owner_token FROM quant_live_dispatch_guard
                WHERE credential_id=1 AND symbol='SOLUSDT'
                """, String.class), "旧 owner 的过期操作不得修改新 owner 的租约");
            assertNull(jdbc.queryForObject("""
                SELECT active_dispatch_key FROM quant_live_dispatch_guard
                WHERE credential_id=1 AND symbol='SOLUSDT'
                """, String.class));

            sendSignal(newNode);
            assertEquals("CLEANUP_TAKEOVER_RELEASED", readLine(newOutput));
            assertTrue(newNode.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, newNode.exitValue());
            assertEquals(0L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM quant_live_dispatch_guard
                WHERE credential_id=1 AND symbol='SOLUSDT'
                  AND (cleanup_owner_token IS NOT NULL OR cleanup_lease_until IS NOT NULL)
                """, Long.class), "新 owner 正常完成后应释放租约");
        } finally {
            if (oldNode != null && oldNode.isAlive()) {
                oldNode.destroyForcibly();
            }
            if (newNode != null && newNode.isAlive()) {
                newNode.destroyForcibly();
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

    private static Process startRaceNodeProcess(String mode, String url, String username, String password,
                                                String symbol) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        String javaExecutable = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder process = new ProcessBuilder(javaExecutable, "-cp", classpath,
            LiveOrderDispatcherMySqlConcurrencyTest.class.getName(), mode, symbol);
        process.environment().put("AIQUANT_MYSQL_URL", url);
        process.environment().put("AIQUANT_MYSQL_USERNAME", username);
        process.environment().put("AIQUANT_MYSQL_PASSWORD", password);
        process.redirectErrorStream(true);
        return process.start();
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
            case "hold-unknown" -> {
                var ticket = dispatcher.begin(1L, "ETHUSDT", "unknown-original",
                    "OPEN", "client-open-unknown", null, null);
                dispatcher.unknown(ticket);
                System.out.println("UNKNOWN_HELD");
                System.out.flush();
                if (System.in.read() < 0) {
                    throw new IllegalStateException("Parent process closed unknown node input");
                }
                System.out.println("UNKNOWN_PROCESS_EXIT");
            }
            case "open-during-unknown" -> {
                try {
                    var ticket = dispatcher.begin(1L, "ETHUSDT", "open-before-unknown-recovery",
                        "OPEN", "client-open-before-unknown-recovery", null, null);
                    dispatcher.notSent(ticket);
                    System.out.println("UNEXPECTED_OPEN_ALLOWED");
                } catch (LiveOrderDispatcher.DispatchBlockedException blocked) {
                    System.out.println("DENIED");
                }
            }
            case "recover-unknown-and-open" -> {
                if (dispatcher.recoveredFromExchange(1L, "ETHUSDT", "wrong-idempotency-key",
                    "client-open-unknown", 987654321L)
                    || dispatcher.recoveredFromExchange(1L, "ETHUSDT", "unknown-original",
                    "wrong-client-order-id", 987654321L)) {
                    throw new IllegalStateException("Mismatched exchange identity unexpectedly recovered UNKNOWN ticket");
                }
                try {
                    var blocked = dispatcher.begin(1L, "ETHUSDT", "open-after-mismatched-recovery",
                        "OPEN", "client-open-after-mismatched-recovery", null, null);
                    dispatcher.notSent(blocked);
                    throw new IllegalStateException("Mismatched exchange identity released the UNKNOWN dispatch slot");
                } catch (LiveOrderDispatcher.DispatchBlockedException expected) {
                    System.out.println("MISMATCHES_REJECTED");
                    System.out.flush();
                }
                if (!dispatcher.recoveredFromExchange(1L, "ETHUSDT", "unknown-original",
                    "client-open-unknown", 987654321L)) {
                    throw new IllegalStateException("Exact UNKNOWN ticket could not be recovered");
                }
                var ticket = dispatcher.begin(1L, "ETHUSDT", "open-after-unknown-recovery",
                    "OPEN", "client-open-after-unknown-recovery", null, null);
                dispatcher.notSent(ticket);
                System.out.println("OPEN_ALLOWED_AFTER_RECOVERY");
            }

            case "hold-cleanup-heartbeat" -> {
                try (var lease = dispatcher.tryAcquireEntryProtectionCleanup(1L, "SOLUSDT")) {
                    if (lease == null) {
                        throw new IllegalStateException("Heartbeat cleanup node could not acquire lease");
                    }
                    System.out.println("CLEANUP_HEARTBEAT_ACQUIRED");
                    System.out.flush();
                    if (System.in.read() < 0) {
                        throw new IllegalStateException("Parent process closed heartbeat cleanup node input");
                    }
                    lease.check();
                    lease.complete();
                }
                System.out.println("CLEANUP_HEARTBEAT_RELEASED");
            }
            case "hold-cleanup-crash" -> {
                try (var lease = dispatcher.tryAcquireEntryProtectionCleanup(1L, "SOLUSDT")) {
                    if (lease == null) {
                        throw new IllegalStateException("Old cleanup node could not acquire lease");
                    }
                    System.out.println("CLEANUP_ACQUIRED_FOR_CRASH");
                    System.out.flush();
                    if (System.in.read() < 0) {
                        throw new IllegalStateException("Parent process closed old cleanup node input");
                    }
                }
            }
            case "takeover-cleanup" -> {
                try (var lease = dispatcher.tryAcquireEntryProtectionCleanup(1L, "SOLUSDT")) {
                    if (lease == null) {
                        System.out.println("CLEANUP_TAKEOVER_DENIED");
                        return;
                    }
                    System.out.println("CLEANUP_TAKEOVER_ACQUIRED");
                    System.out.flush();
                    if (System.in.read() < 0) {
                        throw new IllegalStateException("Parent process closed takeover cleanup node input");
                    }
                    lease.check();
                    lease.complete();
                }
                System.out.println("CLEANUP_TAKEOVER_RELEASED");
            }
            case "race-cleanup" -> {
                System.out.println("READY_CLEANUP");
                System.out.flush();
                if (System.in.read() < 0) {
                    throw new IllegalStateException("Parent process closed cleanup race input");
                }
                String symbol = args[1];
                var lease = dispatcher.tryAcquireEntryProtectionCleanup(1L, symbol);
                if (lease == null) {
                    System.out.println("CLEANUP_LOST");
                    return;
                }
                try (lease) {
                    System.out.println("CLEANUP_WON");
                    System.out.flush();
                    if (System.in.read() < 0) {
                        throw new IllegalStateException("Parent process closed cleanup winner input");
                    }
                    lease.check();
                    lease.complete();
                }
                System.out.println("CLEANUP_RELEASED");
            }
            case "race-open" -> {
                System.out.println("READY_OPEN");
                System.out.flush();
                if (System.in.read() < 0) {
                    throw new IllegalStateException("Parent process closed OPEN race input");
                }
                try {
                    String symbol = args[1];
                    String dispatchKey = "race-open-" + symbol;
                    var ticket = dispatcher.begin(1L, symbol, dispatchKey,
                        "OPEN", "client-race-open-" + symbol, null, null);
                    System.out.println("OPEN_WON");
                    System.out.flush();
                    if (System.in.read() < 0) {
                        throw new IllegalStateException("Parent process closed OPEN winner input");
                    }
                    dispatcher.notSent(ticket);
                    System.out.println("OPEN_RELEASED");
                } catch (LiveOrderDispatcher.DispatchBlockedException blocked) {
                    System.out.println("OPEN_LOST");
                }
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

    private static void sendSignal(Process process) {
        try {
            process.getOutputStream().write(10);
            process.getOutputStream().flush();
        } catch (java.io.IOException ex) {
            throw new java.util.concurrent.CompletionException(ex);
        }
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
