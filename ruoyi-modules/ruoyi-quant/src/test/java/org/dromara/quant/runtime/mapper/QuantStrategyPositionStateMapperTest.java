package org.dromara.quant.runtime.mapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.io.Resources;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
class QuantStrategyPositionStateMapperTest {
    @Test
    void updatingReturnPeakMustMatchTheExactPositionLeg() throws Exception {
        Configuration configuration = new Configuration();
        try (InputStream input = Resources.getResourceAsStream("mapper/quant/QuantStrategyPositionStateMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/quant/QuantStrategyPositionStateMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        BoundSql boundSql = configuration.getMappedStatement(
            QuantStrategyPositionStateMapper.class.getName() + ".updateMaximumReturnRate")
            .getBoundSql(Map.of("instanceId", 1L, "legKey", "LONG", "positionId", 2L,
                "cycleKey", "cycle", "rate", java.math.BigDecimal.ONE));
        String sql = boundSql.getSql().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);

        assertTrue(sql.contains("instance_id = ? and leg_key = ? and position_id = ?"), sql);
        assertTrue(sql.contains("position_cycle_key = ? and status <> 'closed'"), sql);
    }

    @Test
    void updatingExtremaMustMergeMonotonicallyForTheExactOpenPositionCycle() throws Exception {
        Configuration configuration = new Configuration();
        try (InputStream input = Resources.getResourceAsStream("mapper/quant/QuantStrategyPositionStateMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/quant/QuantStrategyPositionStateMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        BoundSql boundSql = configuration.getMappedStatement(
            QuantStrategyPositionStateMapper.class.getName() + ".updateExtrema")
            .getBoundSql(Map.of("instanceId", 1L, "legKey", "LONG", "positionId", 2L,
                "cycleKey", "cycle-1", "highestPrice", java.math.BigDecimal.TEN,
                "lowestPrice", java.math.BigDecimal.ONE, "highestStep", 3));
        String sql = boundSql.getSql().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);

        assertTrue(sql.contains("greatest(highest_price_since_entry, ?)"), sql);
        assertTrue(sql.contains("least(lowest_price_since_entry, ?)"), sql);
        assertTrue(sql.contains("greatest(coalesce(highest_step, 0), ?)"), sql);
        assertTrue(sql.contains("instance_id = ? and leg_key = ? and position_id = ?"), sql);
        assertTrue(sql.contains("position_cycle_key = ? and status <> 'closed'"), sql);
    }

    @Test
    void markingProtectionCleanupMustMatchTheExactPositionCycle() throws Exception {
        Configuration configuration = new Configuration();
        try (InputStream input = Resources.getResourceAsStream("mapper/quant/QuantStrategyPositionStateMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/quant/QuantStrategyPositionStateMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        BoundSql boundSql = configuration.getMappedStatement(
            QuantStrategyPositionStateMapper.class.getName() + ".markProtectionCleanupPending")
            .getBoundSql(Map.of("instanceId", 1L, "legKey", "SINGLE", "positionId", 2L, "cycleKey", "cycle-1"));
        String sql = boundSql.getSql().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);

        assertTrue(sql.contains("status='protection_cleanup'"), sql);
        assertTrue(sql.contains("instance_id=? and leg_key=?"), sql);
        assertTrue(sql.contains("position_id=? and position_cycle_key=?"), sql);
        assertTrue(sql.contains("coalesce(status,'') <> 'closed' and pending_action is null"), sql);
    }

    @Test
    void closingProtectionCleanupMustPreserveRecoveryGateWhenOrdersRemain() throws Exception {
        Configuration configuration = new Configuration();
        try (InputStream input = Resources.getResourceAsStream("mapper/quant/QuantStrategyPositionStateMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/quant/QuantStrategyPositionStateMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        BoundSql boundSql = configuration.getMappedStatement(
            QuantStrategyPositionStateMapper.class.getName() + ".closeProtectionCleanupCycle")
            .getBoundSql(Map.of("instanceId", 1L, "legKey", "SINGLE", "positionId", 2L,
                "cycleKey", "cycle-1", "cleaned", false));
        String sql = boundSql.getSql().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);

        assertTrue(sql.contains("status='closed'"), sql);
        assertTrue(sql.contains("position_qty=0"), sql);
        assertTrue(sql.contains("recovery_required=case when ? then 0 else 1 end"), sql);
        assertTrue(sql.contains("unsafe_recovery=case when ? then 0 else 1 end"), sql);
        assertTrue(sql.contains("status in ('protection_cleanup','closed') and pending_action is null"), sql);
        assertTrue(sql.contains("position_id=? and position_cycle_key=?"), sql);
        assertTrue(sql.contains("pending_target_quantity=null"), sql);
    }

    @Test
    void legacyRecoveryGateMustOnlyUpdateRowsWithoutPositionIdentity() throws Exception {
        Configuration configuration = new Configuration();
        try (InputStream input = Resources.getResourceAsStream("mapper/quant/QuantStrategyPositionStateMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/quant/QuantStrategyPositionStateMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        BoundSql boundSql = configuration.getMappedStatement(
            QuantStrategyPositionStateMapper.class.getName() + ".updateLegacyRecoveryRequired")
            .getBoundSql(Map.of("instanceId", 1L, "legKey", "SINGLE", "cycleKey", "legacy-cycle", "required", true));
        String sql = boundSql.getSql().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);

        assertTrue(sql.contains("position_id is null"), sql);
        assertTrue(sql.contains("position_cycle_key <=> ?"), sql);
        assertTrue(sql.contains("status <> 'closed'"), sql);
        assertTrue(sql.contains("unsafe_recovery=?"), sql);
    }

    @Test
    void returnPeakFieldIsExcludedFromGenericEntityUpdates() throws Exception {
        TableField mapping = QuantStrategyPositionState.class
            .getDeclaredField("maximumReturnRate").getAnnotation(TableField.class);

        org.junit.jupiter.api.Assertions.assertNotNull(mapping);
        org.junit.jupiter.api.Assertions.assertEquals(FieldStrategy.NEVER, mapping.updateStrategy(),
            "return peak must only be changed by its cycle-scoped atomic mapper updates");
    }

    @Test
    void fillProjectionUpdatesOnlyAccountingFieldsForExactCycleAndAdvancesVersion() throws Exception {
        Configuration configuration = new Configuration();
        try (InputStream input = Resources.getResourceAsStream("mapper/quant/QuantStrategyPositionStateMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/quant/QuantStrategyPositionStateMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        BoundSql boundSql = configuration.getMappedStatement(
            QuantStrategyPositionStateMapper.class.getName() + ".updateFillProjection")
            .getBoundSql(Map.of("instanceId", 1L, "legKey", "LONG", "cycleKey", "cycle-1",
                "quantity", java.math.BigDecimal.ONE, "entryPrice", java.math.BigDecimal.TEN,
                "realizedPnl", java.math.BigDecimal.ZERO));
        String sql = boundSql.getSql().replaceAll("\\s+", "").toLowerCase(java.util.Locale.ROOT);

        assertTrue(sql.contains("setposition_qty=?,entry_price=?,realized_pnl=?"), sql);
        assertTrue(sql.contains("version=version+1"), sql);
        assertTrue(sql.contains("version=?"), sql);
        assertTrue(sql.contains("whereinstance_id=?andleg_key=?andposition_cycle_key=?"), sql);
        assertTrue(sql.contains("(status<>'closed'or?=0)"), sql);
        assertTrue(!sql.contains("stop_loss_price"), sql);
        assertTrue(!sql.contains("pending_action"), sql);
        assertTrue(!sql.contains("exchange_protection_ready"), sql);
    }

    @Test
    void resettingSingleStrategyReturnPeakMustNotTouchDualHedgeLegs() throws Exception {
        Configuration configuration = new Configuration();
        try (InputStream input = Resources.getResourceAsStream("mapper/quant/QuantStrategyPositionStateMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/quant/QuantStrategyPositionStateMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        BoundSql boundSql = configuration.getMappedStatement(
            QuantStrategyPositionStateMapper.class.getName() + ".resetClosedMaximumReturnRate")
            .getBoundSql(Map.of("instanceId", 1L));
        String sql = boundSql.getSql().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);

        assertTrue(sql.contains("instance_id = ? and leg_key = 'single' and status = 'closed'"), sql);
    }

    @Test
    void closingUnexecutedOpenPendingRequiresExactCycleAndPendingOrderIdentity() throws Exception {
        Configuration configuration = new Configuration();
        try (InputStream input = Resources.getResourceAsStream("mapper/quant/QuantStrategyPositionStateMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/quant/QuantStrategyPositionStateMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        BoundSql boundSql = configuration.getMappedStatement(
            QuantStrategyPositionStateMapper.class.getName() + ".closeUnexecutedOpenPending")
            .getBoundSql(Map.of("id", 1L, "instanceId", 2L, "version", 3, "key", "open-key",
                "clientOrderId", "client-open", "cycleKey", "cycle-1",
                "now", java.time.LocalDateTime.of(2026, 12, 4, 12, 0)));
        String sql = boundSql.getSql().replaceAll("\\s+", "").toLowerCase(java.util.Locale.ROOT);

        assertTrue(sql.contains("id=?andinstance_id=?andversion=?"), sql);
        assertTrue(sql.contains("status='open_pending'andpending_action='open'"), sql);
        assertTrue(sql.contains("pending_idempotency_key=?andpending_client_order_id=?"), sql);
        assertTrue(sql.contains("pending_order_idisnullandposition_idisnull"), sql);
        assertTrue(sql.contains("position_cycle_key=?andposition_qty>0"), sql);
        assertTrue(sql.contains("setstatus='closed'"), sql);
    }

    @Test
    void closedStateReplacementRequiresVersionAndCompletedCleanup() throws Exception {
        Configuration configuration = new Configuration();
        try (InputStream input = Resources.getResourceAsStream("mapper/quant/QuantStrategyPositionStateMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/quant/QuantStrategyPositionStateMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        BoundSql boundSql = configuration.getMappedStatement(
            QuantStrategyPositionStateMapper.class.getName() + ".deleteClosedForNewCycle")
            .getBoundSql(Map.of("id", 1L, "version", 2));
        String sql = boundSql.getSql().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);

        assertTrue(sql.contains("id = ? and version = ?"), sql);
        assertTrue(sql.contains("status = 'closed' and position_qty = 0"), sql);
        assertTrue(sql.contains("pending_action is null"), sql);
        assertTrue(sql.contains("coalesce(recovery_required, 0) = 0"), sql);
        assertTrue(sql.contains("coalesce(unsafe_recovery, 0) = 0"), sql);
    }
}
