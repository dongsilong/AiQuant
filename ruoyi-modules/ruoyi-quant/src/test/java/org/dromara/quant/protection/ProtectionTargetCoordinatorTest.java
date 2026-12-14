package org.dromara.quant.protection;

import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Tag("integration")
class ProtectionTargetCoordinatorTest {
    private Fixture fixture() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE ALIAS UTC_TIMESTAMP AS $$ java.time.LocalDateTime utcTimestamp() { return java.time.LocalDateTime.ofInstant(java.time.Instant.now(), java.time.ZoneOffset.UTC); } $$");
        jdbc.execute("CREATE TABLE quant_protection_target (target_key VARCHAR(64) PRIMARY KEY, credential_id BIGINT NOT NULL, position_id BIGINT NOT NULL, position_cycle_key " +
            "VARCHAR(36) NOT NULL, position_side VARCHAR(8) NOT NULL, protection_type VARCHAR(24) NOT NULL, target_version BIGINT DEFAULT 0 NOT NULL, step_index INT DEFAULT 0 " +
            "NOT NULL, confirmed_step INT DEFAULT 0 NOT NULL, quantity DECIMAL(32,16), trigger_price DECIMAL(32,16), order_type VARCHAR(32), current_order_id BIGINT, " +
            "pending_order_id BIGINT, previous_order_id BIGINT, owner_token VARCHAR(36), lease_until TIMESTAMP, updated_at TIMESTAMP)");
        jdbc.execute("CREATE TABLE test_order (id BIGINT PRIMARY KEY, client_id VARCHAR(64))");
        var position = new QuantPosition();
        position.setId(10L);
        position.setPositionSide("LONG");
        position.setProtectionCycleKey(UUID.randomUUID().toString());
        try {
            var configuration = new org.apache.ibatis.session.Configuration();
            configuration.addMapper(org.dromara.quant.protection.mapper.ProtectionTargetMapper.class);
            try (var input = org.apache.ibatis.io.Resources.getResourceAsStream("mapper/quant/ProtectionTargetMapper.xml")) {
                new org.apache.ibatis.builder.xml.XMLMapperBuilder(input, configuration,
                    "mapper/quant/ProtectionTargetMapper.xml", configuration.getSqlFragments()).parse();
            }
            var factoryBean = new org.mybatis.spring.SqlSessionFactoryBean();
            factoryBean.setDataSource(source);
            factoryBean.setConfiguration(configuration);
            var session = new org.mybatis.spring.SqlSessionTemplate(java.util.Objects.requireNonNull(factoryBean.getObject()));
            var mapper = session.getMapper(org.dromara.quant.protection.mapper.ProtectionTargetMapper.class);
            return new Fixture(jdbc, new ProtectionTargetCoordinator(mapper, new DataSourceTransactionManager(source)), new ProtectionTargetCoordinator(mapper,
                new DataSourceTransactionManager(source)), position);
        } catch (Exception ex) {
            throw new IllegalStateException("Cannot initialize MyBatis transactional protection fixture", ex);
        }
    }

    private QuantProtectionOrder order(long id) {
        var o = new QuantProtectionOrder();
        o.setId(id);
        o.setTargetVersion(0L);
        o.setClientOrderId("client" + id);
        o.setQuantity(BigDecimal.ONE);
        o.setStopPrice(new BigDecimal("101"));
        o.setOrderType("STOP_MARKET");
        return o;
    }

    @Test
    void sameCycleIsExclusiveAndPendingIntentSurvivesRestart() {
        var f = fixture();
        try (var lease = f.first.acquire(1L, f.position, "STEP_TP")) {
            assertThrows(IllegalStateException.class, () -> f.second.acquire(1L, f.position, "STEP_TP"));
            var o = order(1);
            lease.prepare(o, 2, null, row -> f.jdbc.update("INSERT INTO test_order VALUES (?,?)", row.getId(), row.getClientOrderId()));
            assertEquals(1L, o.getTargetVersion());
            assertEquals(2, o.getStepIndex());
        }
        try (var lease = f.second.acquire(1L, f.position, "STEP_TP")) {
            assertEquals(1L, lease.state().pendingOrderId());
            assertThrows(ProtectionTargetCoordinator.PendingTargetException.class, () -> lease.prepare(order(2), 3, null, row -> fail("pending must be restored")));
            var recovered = order(1);
            recovered.setTargetVersion(1L);
            lease.confirmed(recovered, 2);
            lease.cleaned();
            assertEquals(2, lease.state().confirmedStep());
        }
        assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM test_order", Integer.class));
    }

    @Test
    void failedLeaseReleaseCanBeRetriedWithoutReleasingAnotherOwner() {
        var f = fixture();
        var lease = f.first.acquire(1L, f.position, "HARD_STOP");
        String owner = f.jdbc.queryForObject("SELECT owner_token FROM quant_protection_target", String.class);
        f.jdbc.execute("ALTER TABLE quant_protection_target ADD CONSTRAINT reject_lease_release CHECK (owner_token IS NOT NULL)");

        assertThrows(RuntimeException.class, lease::close);
        assertEquals(owner, f.jdbc.queryForObject("SELECT owner_token FROM quant_protection_target", String.class));

        f.jdbc.execute("ALTER TABLE quant_protection_target DROP CONSTRAINT reject_lease_release");
        lease.close();
        assertNull(f.jdbc.queryForObject("SELECT owner_token FROM quant_protection_target", String.class));
        assertNull(f.jdbc.queryForObject("SELECT lease_until FROM quant_protection_target", java.time.LocalDateTime.class));
    }

    @Test
    void definitelyNotSentRetryReusesTheSameTargetVersionAndIntent() {
        var f = fixture();
        try (var lease = f.first.acquire(1L, f.position, "STEP_TP")) {
            var first = order(1);
            lease.prepare(first, 2, null, row -> f.jdbc.update("INSERT INTO test_order VALUES (?,?)", row.getId(), row.getClientOrderId()));
            assertEquals(1L, first.getTargetVersion());
            lease.terminal(first);

            var retry = order(1);
            retry.setTargetVersion(1L);
            lease.prepare(retry, 2, null, row -> f.jdbc.update("UPDATE test_order SET client_id=? WHERE id=?", row.getClientOrderId(), row.getId()));
            assertEquals(1L, retry.getTargetVersion());
            assertEquals(1L, lease.state().version());
            assertEquals(1L, lease.state().pendingOrderId());
        }
        assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM test_order", Integer.class));
    }

    @Test
    void stalePreviousTargetIsReportedAsRecoverablePendingState() {
        var f = fixture();
        try (var lease = f.first.acquire(1L, f.position, "HARD_STOP")) {
            f.jdbc.update("UPDATE quant_protection_target SET previous_order_id=77");
            var failure = assertThrows(ProtectionTargetCoordinator.PendingTargetException.class,
                () -> lease.prepare(order(2), 0, null, row -> fail("must not create a second protection intent")));
            assertTrue(failure.getMessage().contains("previousOrderId=77"));
            assertNull(lease.state().pendingOrderId());
            assertEquals(77L, lease.state().previousOrderId());
        }
        assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM test_order", Integer.class));
    }

    @Test
    void terminalOrderClearsOnlyItsOwnCurrentAndPreviousReferences() {
        var f = fixture();
        try (var lease = f.first.acquire(1L, f.position, "HARD_STOP")) {
            var original = order(1);
            lease.prepare(original, 0, null, row -> f.jdbc.update("INSERT INTO test_order VALUES (?,?)", row.getId(), row.getClientOrderId()));
            lease.confirmed(original, 0);
            var replacement = order(2);
            lease.prepare(replacement, 0, original, row -> f.jdbc.update("INSERT INTO test_order VALUES (?,?)", row.getId(), row.getClientOrderId()));
            lease.terminal(replacement);

            lease.markOrderTerminal(original);
            assertNull(lease.state().currentOrderId());
            assertNull(lease.state().previousOrderId());
        }
    }

    @Test
    void recoveryConfirmationCannotReplaceAnotherCurrentOrderWithoutPendingIntent() {
        var f = fixture();
        try (var lease = f.first.acquire(1L, f.position, "HARD_STOP")) {
            var current = order(1);
            lease.prepare(current, 0, null, ignored -> { });
            lease.confirmed(current, 0);

            assertThrows(IllegalStateException.class, () -> lease.confirmed(order(2), 1));
            assertEquals(1L, lease.state().currentOrderId());
            assertNull(lease.state().pendingOrderId());

            // 对当前订单自身重复确认仍允许启动恢复幂等路径。
            lease.confirmed(current, 0);
            assertEquals(1L, lease.state().currentOrderId());
        }
    }

    @Test
    void staleTargetVersionCannotConfirmMatchingPendingOrderId() {
        var f = fixture();
        try (var lease = f.first.acquire(1L, f.position, "HARD_STOP")) {
            var local = order(1);
            lease.prepare(local, 0, null, ignored -> { });
            assertEquals(1L, local.getTargetVersion());

            f.jdbc.update("UPDATE quant_protection_target SET target_version=2");
            assertThrows(IllegalStateException.class, () -> lease.confirmed(local, 0));

            var state = lease.state();
            assertEquals(2L, state.version());
            assertEquals(1L, state.pendingOrderId());
            assertNull(state.currentOrderId());
        }
    }

    @Test
    void legacyOrderCanBeAdoptedOnlyByAnUninitializedTarget() {
        var f = fixture();
        try (var lease = f.first.acquire(1L, f.position, "HARD_STOP")) {
            var legacy = order(1);
            legacy.setTargetVersion(null);
            lease.confirmed(legacy, 0);
            assertEquals(0L, legacy.getTargetVersion());
            assertEquals(1L, lease.state().currentOrderId());

            var recoveredLegacy = order(1);
            recoveredLegacy.setTargetVersion(null);
            lease.confirmed(recoveredLegacy, 0);
            assertEquals(1L, lease.state().currentOrderId());
        }
    }

    @Test
    void terminalOnlyClearsItsOwnPendingIntent() {
        var f = fixture();
        try (var lease = f.first.acquire(1L, f.position, "HARD_STOP")) {
            var first = order(1);
            lease.prepare(first, 0, null, ignored -> { });
            lease.terminal(order(99));
            assertEquals(1L, lease.state().pendingOrderId());

            lease.terminal(first);
            assertNull(lease.state().pendingOrderId());
            assertNull(lease.state().currentOrderId());
        }
    }

    @Test
    void terminalReferenceCleanupCannotClearDifferentCurrentOrPreviousOrder() {
        var f = fixture();
        try (var lease = f.first.acquire(1L, f.position, "HARD_STOP")) {
            var original = order(1);
            lease.prepare(original, 0, null, ignored -> { });
            lease.confirmed(original, 0);

            var replacement = order(2);
            lease.prepare(replacement, 0, original, ignored -> { });
            assertThrows(IllegalStateException.class, () -> lease.markOrderTerminal(order(2)));

            var state = f.jdbc.queryForMap("SELECT current_order_id,previous_order_id,pending_order_id FROM quant_protection_target");
            assertEquals(1L, ((Number) state.get("current_order_id")).longValue());
            assertEquals(1L, ((Number) state.get("previous_order_id")).longValue());
            assertEquals(2L, ((Number) state.get("pending_order_id")).longValue());
        }
    }

    @Test
    void targetUpdateFailureRollsBackInsertedProtectionIntent() {
        var f = fixture();
        f.jdbc.execute("ALTER TABLE quant_protection_target ADD CONSTRAINT reject_pending_order CHECK (pending_order_id IS NULL OR pending_order_id <> 101)");
        try (var lease = f.first.acquire(1L, f.position, "HARD_STOP")) {
            var candidate = order(101);
            assertThrows(RuntimeException.class, () -> lease.prepare(candidate, 0, null,
                row -> f.jdbc.update("INSERT INTO test_order VALUES (?,?)", row.getId(), row.getClientOrderId())));

            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM test_order WHERE id=101", Integer.class));
            assertEquals(0L, lease.state().version());
            assertNull(lease.state().pendingOrderId());
        }
    }

    @Test
    void failedIntentInsertRollsBackVersionAndConfirmationCannotRegress() {
        var f = fixture();
        try (var lease = f.first.acquire(1L, f.position, "STEP_TP")) {
            assertThrows(IllegalStateException.class, () -> lease.prepare(order(1), 1, null, row -> {
                f.jdbc.update("INSERT INTO test_order VALUES (?,?)", row.getId(), row.getClientOrderId());
                throw new IllegalStateException("db failure");
            }));
            assertEquals(0, lease.state().version());
            assertNull(lease.state().pendingOrderId());
            assertEquals(0, f.jdbc.queryForObject("SELECT COUNT(*) FROM test_order", Integer.class));
            var confirmed = order(2);
            lease.prepare(confirmed, 3, null, row -> f.jdbc.update("INSERT INTO test_order VALUES (?,?)", row.getId(), row.getClientOrderId()));
            lease.confirmed(confirmed, 3);
            lease.confirmed(confirmed, 1);
            assertEquals(3, lease.state().confirmedStep());
            f.jdbc.update("UPDATE quant_protection_target SET owner_token='other'");
            assertThrows(IllegalStateException.class, lease::check);
            assertThrows(IllegalStateException.class, () -> lease.prepare(order(3), 4, null, row -> fail("lost lease must not submit")));
        }
    }

    @Test
    void protectionTargetsAreIsolatedByPositionSideAndProtectionType() {
        var f = fixture();
        var shortPosition = new QuantPosition();
        shortPosition.setId(11L);
        shortPosition.setPositionSide("SHORT");
        shortPosition.setProtectionCycleKey(f.position.getProtectionCycleKey());

        try (var longHardStop = f.first.acquire(1L, f.position, "HARD_STOP");
             var longStepTp = f.second.acquire(1L, f.position, "STEP_TP");
             var shortHardStop = f.first.acquire(1L, shortPosition, "HARD_STOP");
             var shortStepTp = f.second.acquire(1L, shortPosition, "STEP_TP")) {
            var longStop = order(1);
            var longStep = order(2);
            var shortStop = order(3);
            var shortStep = order(4);
            longHardStop.prepare(longStop, 0, null,
                row -> f.jdbc.update("INSERT INTO test_order VALUES (?,?)", row.getId(), row.getClientOrderId()));
            longStepTp.prepare(longStep, 1, null,
                row -> f.jdbc.update("INSERT INTO test_order VALUES (?,?)", row.getId(), row.getClientOrderId()));
            shortHardStop.prepare(shortStop, 0, null,
                row -> f.jdbc.update("INSERT INTO test_order VALUES (?,?)", row.getId(), row.getClientOrderId()));
            shortStepTp.prepare(shortStep, 1, null,
                row -> f.jdbc.update("INSERT INTO test_order VALUES (?,?)", row.getId(), row.getClientOrderId()));

            assertEquals(1L, longHardStop.state().pendingOrderId());
            assertEquals(2L, longStepTp.state().pendingOrderId());
            assertEquals(3L, shortHardStop.state().pendingOrderId());
            assertEquals(4L, shortStepTp.state().pendingOrderId());
            assertEquals(4, f.jdbc.queryForObject("SELECT COUNT(*) FROM quant_protection_target", Integer.class));
        }
    }


    @Test
    void concurrentCoordinatorsCannotAcquireTheSameTargetLease() throws Exception {
        var f = fixture();
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var attempted = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var acquired = new AtomicInteger();
        try {
            var first = pool.submit(() -> {
                ready.countDown();
                start.await();
                try (var lease = f.first.acquire(1L, f.position, "HARD_STOP")) {
                    acquired.incrementAndGet();
                    attempted.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    return true;
                } catch (IllegalStateException leaseUnavailable) {
                    attempted.countDown();
                    return false;
                }
            });
            var second = pool.submit(() -> {
                ready.countDown();
                start.await();
                try (var lease = f.second.acquire(1L, f.position, "HARD_STOP")) {
                    acquired.incrementAndGet();
                    attempted.countDown();
                    release.await(5, TimeUnit.SECONDS);
                    return true;
                } catch (IllegalStateException leaseUnavailable) {
                    attempted.countDown();
                    return false;
                }
            });

            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertTrue(attempted.await(5, TimeUnit.SECONDS));
            assertEquals(1, acquired.get(), "同一目标只能有一个协调器取得租约");
            release.countDown();
            assertNotEquals(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void exchangeAcceptedOrderRemainsPendingWhenLocalConfirmationTransactionRollsBack() {
        var f = fixture();
        f.jdbc.execute("CREATE TABLE exchange_order (id BIGINT PRIMARY KEY)");
        try (var lease = f.first.acquire(1L, f.position, "HARD_STOP")) {
            var local = order(99);
            lease.prepare(local, 0, null,
                row -> f.jdbc.update("INSERT INTO test_order VALUES (?,?)", row.getId(), row.getClientOrderId()));

            // 模拟交易所已接受订单，但本地确认更新因数据库约束失败。
            f.jdbc.update("INSERT INTO exchange_order VALUES (?)", local.getId());
            f.jdbc.execute("ALTER TABLE quant_protection_target ADD CONSTRAINT reject_confirmed_order CHECK (current_order_id IS NULL OR current_order_id <> 99)");
            assertThrows(RuntimeException.class, () -> lease.confirmed(local, 0));

            assertEquals(1, f.jdbc.queryForObject("SELECT COUNT(*) FROM exchange_order", Integer.class));
            assertEquals(99L, lease.state().pendingOrderId());
            assertNull(lease.state().currentOrderId());

            f.jdbc.execute("ALTER TABLE quant_protection_target DROP CONSTRAINT reject_confirmed_order");
            lease.confirmed(local, 0);
            assertNull(lease.state().pendingOrderId());
            assertEquals(99L, lease.state().currentOrderId());
        }
    }

    @Test
    void terminalReferenceCleanupRollsBackTogetherAndCanRecover() {
        var f = fixture();
        try (var lease = f.first.acquire(1L, f.position, "HARD_STOP")) {
            var original = order(10);
            lease.prepare(original, 0, null,
                row -> f.jdbc.update("INSERT INTO test_order VALUES (?,?)", row.getId(), row.getClientOrderId()));
            lease.confirmed(original, 0);

            var replacement = order(11);
            lease.prepare(replacement, 0, original,
                row -> f.jdbc.update("INSERT INTO test_order VALUES (?,?)", row.getId(), row.getClientOrderId()));

            // 替换订单仍 pending 时，约束旧单引用不能提前清空。
            f.jdbc.execute("ALTER TABLE quant_protection_target ADD CONSTRAINT keep_previous_while_pending " +
                "CHECK (pending_order_id IS NULL OR previous_order_id IS NOT NULL)");
            assertThrows(RuntimeException.class, () -> lease.markOrderTerminal(original));

            var afterRollback = lease.state();
            assertEquals(10L, afterRollback.currentOrderId());
            assertEquals(10L, afterRollback.previousOrderId());
            assertEquals(11L, afterRollback.pendingOrderId());

            // 故障解除后，用同一旧订单身份重试清理，再确认原替换意图。
            f.jdbc.execute("ALTER TABLE quant_protection_target DROP CONSTRAINT keep_previous_while_pending");
            lease.markOrderTerminal(original);
            var afterCleanup = lease.state();
            assertNull(afterCleanup.currentOrderId());
            assertNull(afterCleanup.previousOrderId());
            assertEquals(11L, afterCleanup.pendingOrderId());

            lease.confirmed(replacement, 0);
            lease.cleaned();
            var recovered = lease.state();
            assertEquals(11L, recovered.currentOrderId());
            assertNull(recovered.pendingOrderId());
            assertNull(recovered.previousOrderId());
        }
        assertEquals(2, f.jdbc.queryForObject("SELECT COUNT(*) FROM test_order", Integer.class));
    }

    private record Fixture(JdbcTemplate jdbc, ProtectionTargetCoordinator first, ProtectionTargetCoordinator second, QuantPosition position) {
    }
}
