package org.dromara.quant.runtime.service;

import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@org.junit.jupiter.api.Tag("dev")
class StrategyPositionStateServiceTest {
    private final QuantStrategyPositionStateMapper mapper = mock(QuantStrategyPositionStateMapper.class);
    private final StrategyPositionStateService service = new StrategyPositionStateService(mapper);

    @BeforeEach
    void initializePositionStateLambdaMetadata() {
        if (TableInfoHelper.getTableInfo(QuantStrategyPositionState.class) == null) {
            var configuration = new MybatisConfiguration();
            var assistant = new MapperBuilderAssistant(configuration, "strategy-position-state-test");
            assistant.setCurrentNamespace(QuantStrategyPositionStateMapper.class.getName());
            TableInfoHelper.initTableInfo(assistant, QuantStrategyPositionState.class);
        }
    }
    @Test
    void singleMarkPeakAdvancesOnlyExpectedVersion() {
        var state = new QuantStrategyPositionState();
        state.setId(1L); state.setInstanceId(2L); state.setPositionId(3L); state.setPositionCycleKey("cycle");
        state.setDirection("LONG"); state.setLegKey("SINGLE"); state.setVersion(4);
        when(mapper.updateSingleMarkPeak(eq(1L), eq(2L), eq(3L), eq("cycle"), eq("LONG"),
            eq(4), eq(BigDecimal.TEN), eq(BigDecimal.ONE), eq(1), any())).thenReturn(1);
        assertEquals(1, service.updateSingleMarkPeak(state, BigDecimal.TEN, BigDecimal.ONE, 1));
        assertEquals(5, state.getVersion());
        assertEquals(0, service.updateSingleMarkPeak(state, BigDecimal.TEN, BigDecimal.ONE, 1));
        assertEquals(5, state.getVersion());
    }

    @Test
    void singlePeakMapperPreservesCycleVersionAndOrderFacts() throws Exception {
        var source = new org.apache.ibatis.datasource.unpooled.UnpooledDataSource("org.h2.Driver",
            "jdbc:h2:mem:" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var conf = new org.apache.ibatis.session.Configuration(new org.apache.ibatis.mapping.Environment("test",
            new org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory(), source));
        var resource = "mapper/quant/QuantStrategyPositionStateMapper.xml";
        try (var input = getClass().getClassLoader().getResourceAsStream(resource)) {
            new org.apache.ibatis.builder.xml.XMLMapperBuilder(input, conf, resource, conf.getSqlFragments()).parse();
        }
        try (var conn = source.getConnection(); var st = conn.createStatement()) {
            st.execute("CREATE TABLE quant_strategy_position_state(id BIGINT PRIMARY KEY,instance_id BIGINT,position_id BIGINT,position_cycle_key VARCHAR(36),leg_key VARCHAR(8),direction VARCHAR(8),status VARCHAR(20),position_qty DECIMAL(20,8),pending_action VARCHAR(30),other_recovery_required CHAR(1),unsafe_recovery CHAR(1),protection_unsafe_recovery CHAR(1),recovery_required CHAR(1),protection_recovery_required CHAR(1),version INT,highest_price_since_entry DECIMAL(20,8),lowest_price_since_entry DECIMAL(20,8),maximum_return_rate DECIMAL(32,16),highest_step INT,updated_at TIMESTAMP)");
            st.execute("INSERT INTO quant_strategy_position_state VALUES(1,2,3,'cycle','SINGLE','LONG','OPEN',2,NULL,'0','0','0','0','0',4,100,100,0,0,CURRENT_TIMESTAMP),(4,2,5,'short','SINGLE','SHORT','OPEN',2,NULL,'0','0','0','0','0',1,100,100,0,0,CURRENT_TIMESTAMP),(7,2,8,'hedge','LONG','LONG','OPEN',2,NULL,'0','0','0','0','0',1,100,100,0,0,CURRENT_TIMESTAMP)");
        }
        var factory = new org.apache.ibatis.session.SqlSessionFactoryBuilder().build(conf);
        try (var session = factory.openSession(true)) {
            var m = session.getMapper(QuantStrategyPositionStateMapper.class);
            var now = java.time.LocalDateTime.now();
            assertEquals(1, m.updateSingleMarkPeak(1L,2L,3L,"cycle","LONG",4,new BigDecimal("104"),new BigDecimal("30"),3,now));
            assertEquals(0, m.updateSingleMarkPeak(1L,2L,3L,"cycle","LONG",4,new BigDecimal("105"),new BigDecimal("40"),4,now));
            assertEquals(0, m.updateSingleMarkPeak(1L,2L,3L,"other","LONG",5,new BigDecimal("105"),new BigDecimal("40"),4,now));
            assertEquals(0, m.updateSingleMarkPeak(7L,2L,8L,"hedge","LONG",1,new BigDecimal("105"),new BigDecimal("40"),4,now));
            // A lower repeat with a fresh version cannot regress a durable peak or step.
            assertEquals(1, m.updateSingleMarkPeak(1L,2L,3L,"cycle","LONG",5,new BigDecimal("102"),new BigDecimal("20"),2,now));
            assertEquals(1, m.updateSingleMarkPeak(4L,2L,5L,"short","SHORT",1,new BigDecimal("97"),new BigDecimal("30"),3,now));
        }
        try (var conn = source.getConnection(); var st = conn.createStatement()) {
            // Stale full-state writer fenced by the version advanced in the narrow update.
            assertEquals(0, st.executeUpdate("UPDATE quant_strategy_position_state SET highest_step=0,highest_price_since_entry=100 WHERE id=1 AND version=4"));
            try (var rows = st.executeQuery("SELECT highest_price_since_entry,lowest_price_since_entry,maximum_return_rate,highest_step,version FROM quant_strategy_position_state WHERE id=1")) {
                rows.next();
                assertEquals(0, rows.getBigDecimal(1).compareTo(new BigDecimal("104")));
                assertEquals(0, rows.getBigDecimal(3).compareTo(new BigDecimal("30")));
                assertEquals(3, rows.getInt(4)); assertEquals(6, rows.getInt(5));
            }
            try (var rows = st.executeQuery("SELECT highest_price_since_entry,lowest_price_since_entry FROM quant_strategy_position_state WHERE id=4")) {
                rows.next();
                assertEquals(0, rows.getBigDecimal(1).compareTo(new BigDecimal("100")));
                assertEquals(0, rows.getBigDecimal(2).compareTo(new BigDecimal("97")));
            }
            st.execute("UPDATE quant_strategy_position_state SET pending_action='FIRST_TAKE_PROFIT' WHERE id=1");
        }
        try (var session = factory.openSession(true)) {
            assertEquals(0, session.getMapper(QuantStrategyPositionStateMapper.class).updateSingleMarkPeak(1L,2L,3L,"cycle","LONG",6,
                new BigDecimal("106"),new BigDecimal("50"),5,java.time.LocalDateTime.now()));
        }
    }

    @Test
    void hedgeConfirmationMapperRetainsSameOrLowerRungPriceAndOnlyTightensOnUpgrade() throws Exception {
        var source = new org.apache.ibatis.datasource.unpooled.UnpooledDataSource("org.h2.Driver",
            "jdbc:h2:mem:" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var conf = new org.apache.ibatis.session.Configuration(new org.apache.ibatis.mapping.Environment("test",
            new org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory(), source));
        var resource = "mapper/quant/QuantStrategyPositionStateMapper.xml";
        try (var input = getClass().getClassLoader().getResourceAsStream(resource)) {
            new org.apache.ibatis.builder.xml.XMLMapperBuilder(input, conf, resource, conf.getSqlFragments()).parse();
        }
        try (var conn = source.getConnection(); var st = conn.createStatement()) {
            st.execute("CREATE TABLE quant_strategy_position_state(id BIGINT PRIMARY KEY,position_id BIGINT,position_cycle_key VARCHAR(36),status VARCHAR(20),pending_action VARCHAR(30),direction VARCHAR(8),confirmed_protection_step INT,stop_loss_price DECIMAL(20,8),updated_at TIMESTAMP)");
            st.execute("INSERT INTO quant_strategy_position_state VALUES(1,3,'long','OPEN',NULL,'LONG',3,105,CURRENT_TIMESTAMP),(2,4,'short','OPEN',NULL,'SHORT',3,95,CURRENT_TIMESTAMP)");
        }
        var factory = new org.apache.ibatis.session.SqlSessionFactoryBuilder().build(conf);
        try (var session = factory.openSession(true)) {
            var m = session.getMapper(QuantStrategyPositionStateMapper.class);
            assertEquals(1,m.confirmHedgeProtectionStep(1L,3L,"long",2,new BigDecimal("102")));
            assertEquals(1,m.confirmHedgeProtectionStep(2L,4L,"short",2,new BigDecimal("98")));
            assertEquals(1,m.confirmHedgeProtectionStep(1L,3L,"long",3,new BigDecimal("107")));
            assertEquals(1,m.confirmHedgeProtectionStep(2L,4L,"short",3,new BigDecimal("93")));
            assertEquals(0,m.confirmHedgeProtectionStep(1L,3L,"old-cycle",4,new BigDecimal("110")));
            try (var conn = source.getConnection(); var st = conn.createStatement(); var rows = st.executeQuery("SELECT confirmed_protection_step,stop_loss_price FROM quant_strategy_position_state ORDER BY id")) {
                rows.next(); assertEquals(3,rows.getInt(1)); assertEquals(0,rows.getBigDecimal(2).compareTo(new BigDecimal("105")));
                rows.next(); assertEquals(3,rows.getInt(1)); assertEquals(0,rows.getBigDecimal(2).compareTo(new BigDecimal("95")));
            }
            assertEquals(1,m.confirmHedgeProtectionStep(1L,3L,"long",4,new BigDecimal("108")));
            assertEquals(1,m.confirmHedgeProtectionStep(2L,4L,"short",4,new BigDecimal("92")));
            assertEquals(1,m.confirmHedgeProtectionStep(1L,3L,"long",5,new BigDecimal("100")));
            assertEquals(1,m.confirmHedgeProtectionStep(2L,4L,"short",5,new BigDecimal("100")));
            try (var conn = source.getConnection(); var st = conn.createStatement(); var rows = st.executeQuery("SELECT confirmed_protection_step,stop_loss_price FROM quant_strategy_position_state ORDER BY id")) {
                rows.next(); assertEquals(5,rows.getInt(1)); assertEquals(0,rows.getBigDecimal(2).compareTo(new BigDecimal("108")));
                rows.next(); assertEquals(5,rows.getInt(1)); assertEquals(0,rows.getBigDecimal(2).compareTo(new BigDecimal("92")));
            }
        }
    }

    @Test
    void ordinarySaveCannotOverwriteRecoverySourcesOrAggregatedGates() throws Exception {
        for (String fieldName : List.of("recoveryRequired", "unsafeRecovery",
            "otherRecoveryRequired", "otherUnsafeRecovery",
            "protectionRecoveryRequired", "protectionUnsafeRecovery")) {
            var field = QuantStrategyPositionState.class.getDeclaredField(fieldName);
            var tableField = field.getAnnotation(com.baomidou.mybatisplus.annotation.TableField.class);
            assertEquals(com.baomidou.mybatisplus.annotation.FieldStrategy.NOT_NULL, tableField.insertStrategy(),
                fieldName + " must be persisted when explicitly populated on insert");
            assertEquals(com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER, tableField.updateStrategy(),
                fieldName + " must only be changed through source-specific atomic updates");
        }
    }

    @Test
    void findByInstanceScopesStateByExplicitLegKey() {
        when(mapper.selectOne(any())).thenReturn(null);
        service.findByInstance(2L, "SHORT");
        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectOne(query.capture());
        if (TableInfoHelper.getTableInfo(QuantStrategyPositionState.class) == null) {
            var configuration = new MybatisConfiguration();
            var assistant = new MapperBuilderAssistant(configuration, "strategy-position-state-leg-test");
            assistant.setCurrentNamespace(QuantStrategyPositionStateMapper.class.getName());
            TableInfoHelper.initTableInfo(assistant, QuantStrategyPositionState.class);
        }
        String sqlSegment = query.getValue().getSqlSegment();
        org.junit.jupiter.api.Assertions.assertTrue(sqlSegment.contains("instance_id"));
        org.junit.jupiter.api.Assertions.assertTrue(sqlSegment.contains("leg_key"));
    }

    @Test
    void findByInstanceForUpdateUsesExplicitLegAndCurrentRowLock() {
        when(mapper.selectOne(any())).thenReturn(null);

        service.findByInstanceForUpdate(2L, "SHORT");

        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectOne(query.capture());
        var wrapper = (com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) query.getValue();
        assertEquals(true, wrapper.getSqlSegment().contains("instance_id"));
        assertEquals(true, wrapper.getSqlSegment().contains("leg_key"));
        assertEquals(true, wrapper.getSqlSegment().endsWith("FOR UPDATE"));
        assertEquals(true, wrapper.getParamNameValuePairs().containsValue("SHORT"));
    }

    @Test
    void legacyLookupDefaultsToSingleAndInvalidLegIsRejectedBeforeDatabaseAccess() {
        when(mapper.selectOne(any())).thenReturn(null);
        service.findByInstance(2L);
        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectOne(query.capture());
        query.getValue().getSqlSegment();
        assertEquals(true, ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) query.getValue()).getParamNameValuePairs().containsValue("SINGLE"));

        reset(mapper);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> service.findByInstance(2L, "BOTH"));
        verifyNoInteractions(mapper);
    }

    @Test
    void saveDefaultsLegacyStatesToSingleAndKeepsLongAndShortDistinct() {
        var longState = state("OPEN", null, false, false);
        longState.setId(null);
        longState.setLegKey("LONG");
        var shortState = state("OPEN", null, false, false);
        shortState.setId(null);
        shortState.setLegKey("SHORT");
        when(mapper.selectOne(any())).thenReturn(null);
        when(mapper.insert(any(QuantStrategyPositionState.class))).thenReturn(1);

        service.save(longState);
        service.save(shortState);
        var legacyState = state("OPEN", null, false, false);
        legacyState.setId(null);
        legacyState.setLegKey(null);
        service.save(legacyState);

        assertEquals("LONG", longState.getLegKey());
        assertEquals("SHORT", shortState.getLegKey());
        assertEquals("SINGLE", legacyState.getLegKey());
        verify(mapper, times(3)).insert(any(QuantStrategyPositionState.class));
    }

    @Test
    void recoveryQueriesAreScopedToRequestedLeg() {
        when(mapper.selectList(any())).thenReturn(List.of());
        service.findUnclosed("LONG");
        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectList(query.capture());
        assertEquals(true, query.getValue().getSqlSegment().contains("leg_key"));
        assertEquals(true, ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) query.getValue()).getParamNameValuePairs().containsValue("LONG"));

        reset(mapper);
        when(mapper.selectList(any())).thenReturn(List.of());
        service.findClosedProtectionCleanupPending("SHORT");
        verify(mapper).selectList(query.capture());
        assertEquals(true, query.getValue().getSqlSegment().contains("leg_key"));
        assertEquals(true, ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) query.getValue()).getParamNameValuePairs().containsValue("SHORT"));
    }

    @Test
    void unclosedInstanceProjectionUsesExactlyTheSameRecoveryPredicate() {
        var state = new QuantStrategyPositionState();
        state.setInstanceId(123L);
        when(mapper.selectList(any())).thenReturn(List.of(state));
        assertEquals(List.of(123L), service.findUnclosedInstanceIds());
        service.findUnclosed();
        var captor = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper, times(2)).selectList(captor.capture());
        var projection = captor.getAllValues().get(0);
        var full = captor.getAllValues().get(1);
        assertEquals("instance_id", projection.getSqlSelect());
        assertEquals(full.getSqlSegment(), projection.getSqlSegment());
        assertEquals(((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) full).getParamNameValuePairs(),
            ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) projection).getParamNameValuePairs());
    }

    @Test
    void maximumReturnRateAndResetAreScopedToRequestedLeg() {
        when(mapper.updateMaximumReturnRateByLeg(2L, "SHORT", 7L, "cycle", BigDecimal.TEN)).thenReturn(1);
        service.updateMaximumReturnRate(2L, "SHORT", 7L, "cycle", BigDecimal.TEN);
        service.resetClosedMaximumReturnRate(2L, "LONG");
        verify(mapper).updateMaximumReturnRateByLeg(2L, "SHORT", 7L, "cycle", BigDecimal.TEN);
        verify(mapper).resetClosedMaximumReturnRateByLeg(2L, "LONG");
    }

    @Test
    void flatSnapshotClosureSelectsOnlyTheRequestedLeg() {
        var shortState = state("OPEN", null, false, false);
        shortState.setLegKey("SHORT");
        shortState.setPositionId(7L);
        shortState.setPositionCycleKey("cycle-short");
        when(mapper.selectList(any())).thenReturn(List.of(shortState));
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);
        when(mapper.updateProtectionRecoveryState(1L, true, false)).thenReturn(1);

        service.markClosedByPositionId(7L, "SHORT");

        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectList(query.capture());
        assertEquals(true, query.getValue().getSqlSegment().contains("leg_key"));
        assertEquals(true, ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) query.getValue()).getParamNameValuePairs().containsValue("SHORT"));
        assertEquals("CLOSED", shortState.getStatus());
        assertEquals(true, shortState.getProtectionRecoveryRequired());
        assertEquals(false, shortState.getProtectionUnsafeRecovery());
    }

    @Test
    void newStateInitializesAllRecoverySourcesAndAggregateGatesToFalse() {
        var state = new QuantStrategyPositionState();
        state.setInstanceId(2L);
        when(mapper.selectOne(any())).thenReturn(null);
        when(mapper.insert(state)).thenReturn(1);

        service.save(state);

        assertEquals(false, state.getRecoveryRequired());
        assertEquals(false, state.getUnsafeRecovery());
        assertEquals(false, state.getOtherRecoveryRequired());
        assertEquals(false, state.getOtherUnsafeRecovery());
        assertEquals(false, state.getProtectionRecoveryRequired());
        assertEquals(false, state.getProtectionUnsafeRecovery());
        verify(mapper).insert(state);
    }

    @Test
    void recoverySourcesAreUpdatedIndependentlyThroughAtomicMapperMethods() {
        when(mapper.updateOtherRecoveryState(1L, false, false)).thenReturn(1);
        when(mapper.updateProtectionRecoveryState(1L, true, true)).thenReturn(1);

        service.updateOtherRecoveryState(1L, false, false);
        service.updateProtectionRecoveryState(1L, true, true);

        verify(mapper).updateOtherRecoveryState(1L, false, false);
        verify(mapper).updateProtectionRecoveryState(1L, true, true);
    }

    @Test
    void rejectedUpdateRestoresVersionMutatedByOptimisticLockInterceptor() {
        var state = state("OPEN", null, false, false);
        state.setVersion(7);
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenAnswer(call -> {
            state.setVersion(8);
            return 0;
        });
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> service.save(state));
        assertEquals(7, state.getVersion(), "failed SQL must not leave an uncommitted version on the runtime object");
    }

    @Test
    void closedProtectionCleanupQueryReturnsMapperResults() {
        var pending = state("CLOSED", null, true, true);
        pending.setPositionQty(BigDecimal.ZERO);
        pending.setPositionId(7L);
        pending.setPositionCycleKey("cycle");
        when(mapper.selectList(any())).thenReturn(List.of(pending));

        assertEquals(List.of(pending), service.findClosedProtectionCleanupPending());
        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectList(query.capture());
        if (TableInfoHelper.getTableInfo(QuantStrategyPositionState.class) == null) {
            var configuration = new MybatisConfiguration();
            var assistant = new MapperBuilderAssistant(configuration, "strategy-position-state-test");
            assistant.setCurrentNamespace(QuantStrategyPositionStateMapper.class.getName());
            TableInfoHelper.initTableInfo(assistant, QuantStrategyPositionState.class);
        }
        String sqlSegment = query.getValue().getSqlSegment();
        org.junit.jupiter.api.Assertions.assertTrue(sqlSegment.contains("protection_recovery_required"));
        org.junit.jupiter.api.Assertions.assertTrue(sqlSegment.contains("protection_unsafe_recovery"));
        org.junit.jupiter.api.Assertions.assertFalse(sqlSegment.contains("(recovery_required"));

    }

    @Test
    void markClosedPreservingRecoveryKeepsBothRecoveryFlags() {
        var state = state("OPEN", "CLOSE", true, true);
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);

        service.markClosedPreservingRecovery(state);

        assertEquals("CLOSED", state.getStatus());
        assertEquals(BigDecimal.ZERO, state.getPositionQty());
        assertEquals(null, state.getPendingAction());
        assertEquals(true, state.getRecoveryRequired());
        assertEquals(true, state.getUnsafeRecovery());
        verify(mapper).updateById(state);
    }

    @Test
    void protectionRecoveryCanBeClearedWithoutTouchingOrdinaryRecoverySource() {
        var state = state("CLOSED", null, true, true);
        state.setPositionQty(BigDecimal.ZERO);
        state.setPositionId(7L);
        state.setPositionCycleKey("cycle");
        state.setUpdatedAt(java.time.LocalDateTime.of(2026, 12, 6, 12, 0));
        state.setProtectionRecoveryRevision(9L);

        when(mapper.clearProtectionRecoveryStateIfUnchanged(1L, 7L, "cycle", state.getUpdatedAt(), 9L)).thenReturn(1);

        org.junit.jupiter.api.Assertions.assertTrue(service.clearProtectionRecoveryStateIfUnchanged(state));

        verify(mapper).clearProtectionRecoveryStateIfUnchanged(1L, 7L, "cycle", state.getUpdatedAt(), 9L);
        verify(mapper, never()).updateOtherRecoveryState(1L, false, false);
    }

    @Test
    void markClosedClearingOtherRecoveryPreservesProtectionRecovery() {
        var state = state("OPEN_PENDING", "OPEN", true, true);
        state.setOtherRecoveryRequired(true);
        state.setOtherUnsafeRecovery(true);
        state.setProtectionRecoveryRequired(true);
        state.setProtectionUnsafeRecovery(true);
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);
        when(mapper.updateOtherRecoveryState(1L, false, false)).thenReturn(1);

        service.markClosedClearingOtherRecovery(state);

        assertEquals("CLOSED", state.getStatus());
        assertEquals(BigDecimal.ZERO, state.getPositionQty());
        assertEquals(false, state.getOtherRecoveryRequired());
        assertEquals(false, state.getOtherUnsafeRecovery());
        assertEquals(true, state.getProtectionRecoveryRequired());
        assertEquals(true, state.getProtectionUnsafeRecovery());
        assertEquals(true, state.getRecoveryRequired());
        assertEquals(true, state.getUnsafeRecovery());
        verify(mapper).updateOtherRecoveryState(1L, false, false);
        verify(mapper, never()).updateProtectionRecoveryState(1L, false, false);
    }

    @Test
    void markClosedClearsRecoveryFlagsForConfirmedCleanup() {
        var state = state("OPEN", "CLOSE", true, true);
        state.setOtherRecoveryRequired(true);
        state.setOtherUnsafeRecovery(true);
        state.setProtectionRecoveryRequired(true);
        state.setProtectionUnsafeRecovery(true);
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);
        when(mapper.updateOtherRecoveryState(1L, false, false)).thenReturn(1);
        when(mapper.updateProtectionRecoveryState(1L, false, false)).thenReturn(1);

        service.markClosed(state);

        assertEquals(false, state.getRecoveryRequired());
        assertEquals(false, state.getUnsafeRecovery());
        assertEquals(false, state.getOtherRecoveryRequired());
        assertEquals(false, state.getOtherUnsafeRecovery());
        assertEquals(false, state.getProtectionRecoveryRequired());
        assertEquals(false, state.getProtectionUnsafeRecovery());
        verify(mapper).updateOtherRecoveryState(1L, false, false);
        verify(mapper).updateProtectionRecoveryState(1L, false, false);
    }

    @Test
    void flatSnapshotClosesHedgeLegsWithOnlyProtectionRecoveryAndPreservesCleanupGate() {
        var cleanOpen = state("OPEN", null, false, false);
        cleanOpen.setLegKey("SINGLE");
        var longOpen = state("OPEN", null, true, false);
        longOpen.setId(2L);
        longOpen.setLegKey("LONG");
        longOpen.setPositionCycleKey("cycle-long");
        longOpen.setProtectionRecoveryRequired(true);
        var shortOpen = state("OPEN", null, false, false);
        shortOpen.setId(3L);
        shortOpen.setLegKey("SHORT");
        shortOpen.setPositionCycleKey("cycle-short");
        var opening = state("OPEN_PENDING", "OPEN", false, false);
        var otherRecovery = state("OPEN", null, true, false);
        otherRecovery.setId(4L);
        otherRecovery.setLegKey("LONG");
        otherRecovery.setPositionCycleKey("cycle-other");
        var cleanup = state("PROTECTION_CLEANUP", null, false, false);
        for (var state : List.of(cleanOpen, longOpen, shortOpen, opening, otherRecovery, cleanup)) {
            state.setPositionId(7L);
        }
        when(mapper.selectList(any())).thenReturn(List.of(cleanOpen, longOpen, shortOpen, opening, otherRecovery, cleanup));
        when(mapper.updateById(any(QuantStrategyPositionState.class))).thenReturn(1);
        when(mapper.updateOtherRecoveryState(1L, true, true)).thenReturn(1);
        when(mapper.updateProtectionRecoveryState(anyLong(), eq(true), eq(false))).thenReturn(1);

        service.markClosedByPositionId(7L);

        assertEquals("CLOSED", cleanOpen.getStatus());
        assertEquals(true, cleanOpen.getRecoveryRequired());
        assertEquals(true, cleanOpen.getUnsafeRecovery());
        for (var closed : List.of(longOpen, shortOpen)) {
            assertEquals("CLOSED", closed.getStatus());
            assertEquals(BigDecimal.ZERO, closed.getPositionQty());
            assertEquals(true, closed.getRecoveryRequired());
            assertEquals(false, closed.getUnsafeRecovery());
            assertEquals(true, closed.getProtectionRecoveryRequired());
            assertEquals(false, closed.getProtectionUnsafeRecovery());
            verify(mapper).updateById(closed);
        }
        assertEquals("OPEN_PENDING", opening.getStatus());
        assertEquals("OPEN", opening.getPendingAction());
        assertEquals("OPEN", otherRecovery.getStatus());
        assertEquals("PROTECTION_CLEANUP", cleanup.getStatus());
        verify(mapper).updateOtherRecoveryState(1L, true, true);
        verify(mapper).updateProtectionRecoveryState(2L, true, false);
        verify(mapper).updateProtectionRecoveryState(3L, true, false);
        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(mapper).selectList(query.capture());
        assertFalse(query.getValue().getSqlSegment().contains("leg_key"),
            "position identity must close the linked SINGLE, LONG and SHORT states");
    }


    private QuantStrategyPositionState state(String status, String pendingAction, boolean recoveryRequired, boolean unsafeRecovery) {
        var state = new QuantStrategyPositionState();
        state.setId(1L);
        state.setInstanceId(2L);
        state.setStatus(status);
        state.setPositionQty(BigDecimal.ONE);
        state.setPendingAction(pendingAction);
        state.setRecoveryRequired(recoveryRequired);
        state.setUnsafeRecovery(unsafeRecovery);
        return state;
    }
}
