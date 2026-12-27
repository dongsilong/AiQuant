package org.dromara.quant.protection;

import org.apache.ibatis.session.Configuration;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.protection.mapper.ProtectionTargetMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
@EnabledIfEnvironmentVariable(named = "QUANT_MYSQL_URL", matches = ".+")
class ProtectionTargetCoordinatorMySqlIntegrationTest {
    private DataSource dataSource;
    private PlatformTransactionManager transactionManager;
    private ProtectionTargetMapper mapper;

    @BeforeEach
    void setUp() throws Exception {
        var source = new DriverManagerDataSource(
            System.getenv("QUANT_MYSQL_URL"),
            System.getenv("QUANT_MYSQL_USER"),
            System.getenv("QUANT_MYSQL_PASSWORD"));
        source.setDriverClassName("com.mysql.cj.jdbc.Driver");
        dataSource = source;
        transactionManager = new DataSourceTransactionManager(dataSource);

        var configuration = new Configuration();
        configuration.addMapper(ProtectionTargetMapper.class);
        var factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        factoryBean.setConfiguration(configuration);
        factoryBean.setMapperLocations(new ClassPathResource("mapper/quant/ProtectionTargetMapper.xml"));
        var factory = Objects.requireNonNull(factoryBean.getObject());
        mapper = new SqlSessionTemplate(factory).getMapper(ProtectionTargetMapper.class);
    }

    private Fixture fixture() {
        var position = new QuantPosition();
        position.setId(Math.abs(System.nanoTime()));
        position.setPositionSide("LONG");
        position.setProtectionCycleKey(UUID.randomUUID().toString());
        return new Fixture(new JdbcTemplate(dataSource),
            new ProtectionTargetCoordinator(mapper, transactionManager),
            new ProtectionTargetCoordinator(mapper, transactionManager), position);
    }

    private QuantProtectionOrder order(long id) {
        var order = new QuantProtectionOrder();
        order.setId(id);
        order.setClientOrderId("mysql-client-" + id);
        order.setQuantity(BigDecimal.ONE);
        order.setStopPrice(new BigDecimal("101"));
        order.setOrderType("STOP_MARKET");
        return order;
    }

    @Test
    void mysqlDistinguishesPristineUnownedShellFromPendingOrMismatchedTarget() {
        var f=fixture(); var cycle=f.position.getProtectionCycleKey(); var id=f.position.getId();
        try {
            assertTrue(f.first.isPristineCycle(1L,id,cycle,"LONG"));
            try (var lease=f.first.acquire(1L,f.position,"HARD_STOP")) { assertFalse(f.second.isPristineCycle(1L,id,cycle,"LONG")); }
            assertTrue(f.second.isPristineCycle(1L,id,cycle,"LONG"));
            assertFalse(f.second.isPristineCycle(1L,id+1,cycle,"LONG"));
            try (var lease=f.first.acquire(1L,f.position,"HARD_STOP")) { lease.prepare(order(1003),1,null,ignored -> {}); }
            assertFalse(f.second.isPristineCycle(1L,id,cycle,"LONG"));
        } finally { f.jdbc.update("DELETE FROM quant_protection_target WHERE position_cycle_key=?",cycle); }
    }

    @Test
    void independentFirstProfitAllowsOnlyIdleTargetsOrExactRetainedHardStop() {
        var f=fixture();var cycle=f.position.getProtectionCycleKey();var id=f.position.getId();
        try {
            assertTrue(f.first.idleForIndependentFirstProfit(1L,id,cycle,"LONG",null));
            try(var lease=f.first.acquire(1L,f.position,"HARD_STOP")) {
                assertFalse(f.second.idleForIndependentFirstProfit(1L,id,cycle,"LONG",null));
            }
            assertTrue(f.first.idleForIndependentFirstProfit(1L,id,cycle,"LONG",null));
            f.jdbc.update("UPDATE quant_protection_target SET current_order_id=99 WHERE position_cycle_key=?",cycle);
            assertTrue(f.first.idleForIndependentFirstProfit(1L,id,cycle,"LONG",99L));
            assertFalse(f.first.idleForIndependentFirstProfit(1L,id,cycle,"LONG",null));
            assertFalse(f.first.idleForIndependentFirstProfit(1L,id,cycle,"LONG",98L));
            assertFalse(f.first.idleForIndependentFirstProfit(1L,id+1,cycle,"LONG",99L));
            assertFalse(f.first.idleForIndependentFirstProfit(1L,id,cycle,"SHORT",99L));
            f.jdbc.update("UPDATE quant_protection_target SET pending_order_id=100 WHERE position_cycle_key=?",cycle);
            assertFalse(f.first.idleForIndependentFirstProfit(1L,id,cycle,"LONG",99L));
            f.jdbc.update("UPDATE quant_protection_target SET pending_order_id=NULL,previous_order_id=100 WHERE position_cycle_key=?",cycle);
            assertFalse(f.first.idleForIndependentFirstProfit(1L,id,cycle,"LONG",99L));
            f.jdbc.update("UPDATE quant_protection_target SET previous_order_id=NULL,owner_token='foreign' WHERE position_cycle_key=?",cycle);
            assertFalse(f.first.idleForIndependentFirstProfit(1L,id,cycle,"LONG",99L));
            f.jdbc.update("UPDATE quant_protection_target SET owner_token=NULL,lease_until=UTC_TIMESTAMP() WHERE position_cycle_key=?",cycle);
            assertFalse(f.first.idleForIndependentFirstProfit(1L,id,cycle,"LONG",99L));
            f.jdbc.update("UPDATE quant_protection_target SET lease_until=NULL,protection_type='FIRST_TP' WHERE position_cycle_key=?",cycle);
            assertFalse(f.first.idleForIndependentFirstProfit(1L,id,cycle,"LONG",99L));
        } finally {f.jdbc.update("DELETE FROM quant_protection_target WHERE position_cycle_key=?",cycle);}
    }

    @Test
    void concurrentNodesAcquireOnlyOneProtectionTargetLease() throws Exception {
        var f = fixture();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var winner = new AtomicReference<ProtectionTargetCoordinator.Lease>();
        var acquired = new AtomicInteger();
        var executor = Executors.newFixedThreadPool(2);
        try {
            Function<ProtectionTargetCoordinator, Callable<Void>> claimNode = node -> () -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                try {
                    var lease = node.acquire(1L, f.position, "STEP_TP");
                    acquired.incrementAndGet();
                    if (!winner.compareAndSet(null, lease)) {
                        lease.close();
                    }
                } catch (IllegalStateException rejected) {
                    assertEquals("保护目标正在同步，等待原目标恢复", rejected.getMessage());
                }
                return null;
            };
            var first = executor.submit(claimNode.apply(f.first));
            var second = executor.submit(claimNode.apply(f.second));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);

            assertEquals(1, acquired.get(), "MySQL 必须原子地只允许一个节点取得同一保护目标租约");
            assertNotNull(winner.get());
            winner.get().check();
        } finally {
            start.countDown();
            var lease = winner.get();
            if (lease != null) {
                lease.close();
            }
            executor.shutdownNow();
            f.jdbc.update("DELETE FROM quant_protection_target WHERE position_cycle_key=?", f.position.getProtectionCycleKey());
        }
    }

    @Test
    void expiredLeaseTakeoverRestoresPendingIntentAndFencesOldOwner() {
        var f = fixture();
        var oldOwner = f.first.acquire(1L, f.position, "STEP_TP");
        try {
            var pending = order(1001L);
            oldOwner.prepare(pending, 2, null, ignored -> { });
            assertEquals(1001L, oldOwner.state().pendingOrderId());
            assertEquals(1, f.jdbc.update("""
                UPDATE quant_protection_target
                SET lease_until=DATE_SUB(CURRENT_TIMESTAMP(6), INTERVAL 1 SECOND)
                WHERE credential_id=? AND position_cycle_key=? AND position_side='LONG' AND protection_type='STEP_TP'
                """, 1L, f.position.getProtectionCycleKey()));

            try (var newOwner = f.second.acquire(1L, f.position, "STEP_TP")) {
                assertThrows(IllegalStateException.class, oldOwner::check);
                assertThrows(IllegalStateException.class,
                    () -> oldOwner.prepare(order(1002L), 3, null, ignored -> fail("租约失效节点不得覆盖新目标")));

                oldOwner.close();
                newOwner.check();
                assertEquals(1001L, newOwner.state().pendingOrderId(),
                    "新节点必须从 MySQL 恢复旧节点已经提交的 pending 意图");
                assertThrows(ProtectionTargetCoordinator.PendingTargetException.class,
                    () -> newOwner.prepare(order(1002L), 3, null, ignored -> fail("不得重复创建保护意图")));

                newOwner.confirmed(pending, 2);
                assertEquals(1001L, newOwner.state().currentOrderId());
                assertNull(newOwner.state().pendingOrderId());
                assertEquals(2, newOwner.state().confirmedStep());
            }
        } finally {
            oldOwner.close();
            f.jdbc.update("DELETE FROM quant_protection_target WHERE position_cycle_key=?", f.position.getProtectionCycleKey());
        }
    }

    private record Fixture(JdbcTemplate jdbc, ProtectionTargetCoordinator first,
                           ProtectionTargetCoordinator second, QuantPosition position) {
    }
}
