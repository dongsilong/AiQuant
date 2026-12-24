package org.dromara.quant.controller;

import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.session.Configuration;
import org.dromara.common.mybatis.core.page.PageQuery;
import org.dromara.common.satoken.utils.LoginHelper;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.runtime.coordination.mapper.StrategyRuntimeLeaseMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.mapper.QuantStrategyPositionStateMapper;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.dromara.quant.strategy.service.QuantStrategyService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class StrategyInstanceQueryTest {

    @Test
    void runtimeOverviewBatchesOnlyEligiblePageLeasesAndPageAccountNames() {
        var controller = mock(QuantAdminController.class, CALLS_REAL_METHODS);
        var credentials = mock(QuantCredentialMapper.class);
        var strategies = mock(QuantStrategyMapper.class);
        var bindings = mock(QuantStrategySymbolMapper.class);
        var symbols = mock(QuantSymbolMapper.class);
        var instances = mock(QuantStrategyInstanceMapper.class);
        var access = mock(QuantStrategyService.class);
        var leases = mock(StrategyRuntimeLeaseMapper.class);
        ReflectionTestUtils.setField(controller, "credentialMapper", credentials);
        ReflectionTestUtils.setField(controller, "strategyMapper", strategies);
        ReflectionTestUtils.setField(controller, "strategySymbolMapper", bindings);
        ReflectionTestUtils.setField(controller, "symbolMapper", symbols);
        ReflectionTestUtils.setField(controller, "instanceMapper", instances);
        ReflectionTestUtils.setField(controller, "strategyService", access);
        ReflectionTestUtils.setField(controller, "runtimeLeaseMapper", leases);
        for (Class<?> entity : List.of(QuantCredential.class, QuantStrategy.class, QuantStrategySymbol.class,
            QuantStrategyInstance.class, QuantSymbol.class)) {
            var configuration = new Configuration();
            configuration.setMapUnderscoreToCamelCase(true);
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, "test"), entity);
        }

        var account = new QuantCredential();
        account.setId(1L);
        account.setAccountName("account-1");
        var otherAccount = new QuantCredential();
        otherAccount.setId(2L);
        when(credentials.selectList(any(Wrapper.class))).thenReturn(List.of(account, otherAccount), List.of(account));
        var enabled = new QuantStrategy();
        enabled.setId(10L);
        enabled.setStatus("1");
        var disabled = new QuantStrategy();
        disabled.setId(20L);
        disabled.setStatus("0");
        when(strategies.selectList(any())).thenReturn(List.of(enabled, disabled));
        var binding = new QuantStrategySymbol();
        binding.setId(100L);
        binding.setSymbolId(300L);
        when(bindings.selectList(any())).thenReturn(List.of(binding));
        var symbol = new QuantSymbol();
        symbol.setId(300L);
        symbol.setSymbol("BTCUSDT");
        when(symbols.selectList(any())).thenReturn(List.of(symbol));
        when(access.accessibleStrategyIds()).thenReturn(null);

        var page = new Page<QuantStrategyInstance>();
        page.setRecords(List.of(instance(1000L, 10L, "RUNNING"), instance(1001L, 10L, "RUNNING"),
            instance(1002L, 10L, "STOPPED"), instance(1003L, 20L, "RUNNING")));
        page.setTotal(4);
        when(instances.selectPage(any(), any())).thenReturn(page);
        when(leases.findActiveInstanceIds(List.of(1000L, 1001L))).thenReturn(List.of(1001L));

        try (var login = mockStatic(LoginHelper.class)) {
            login.when(LoginHelper::getUserId).thenReturn(1L);
            login.when(() -> LoginHelper.isSuperAdmin(1L)).thenReturn(true);
            var rows = controller.strategyInstances(new PageQuery(), null, null).getData().getRows();
            assertEquals(List.of(false, true, false, false), rows.stream().map(row -> row.get("runtimeActive")).toList());
            assertEquals(List.of("account-1", "account-1", "account-1", "account-1"),
                rows.stream().map(row -> row.get("accountName")).toList());
            verify(leases).findActiveInstanceIds(List.of(1000L, 1001L));
            verifyNoMoreInteractions(leases);
            var pageOrdering = org.mockito.ArgumentCaptor.forClass(Wrapper.class);
            verify(instances).selectPage(any(), pageOrdering.capture());
            String orderBy = pageOrdering.getValue().getSqlSegment().replaceAll("\\s+", " ").trim();
            assertTrue(orderBy.endsWith("id DESC"), "Stable pagination needs a unique final ID: " + orderBy);

            var filters = org.mockito.ArgumentCaptor.forClass(Wrapper.class);
            verify(credentials, times(2)).selectList(filters.capture());
            assertEquals("id", filters.getAllValues().get(0).getSqlSelect());
            assertEquals("id,account_name", filters.getAllValues().get(1).getSqlSelect());
            var pageFilter = (AbstractWrapper<?, ?, ?>) filters.getAllValues().get(1);
            pageFilter.getSqlSegment();
            assertEquals(List.of(1L), List.copyOf(pageFilter.getParamNameValuePairs().values()));

            clearInvocations(leases);
            page.setRecords(List.of());
            assertTrue(controller.strategyInstances(new PageQuery(), null, null).getData().getRows().isEmpty());
            verifyNoInteractions(leases);
        }
    }

    @Test
    void positionStateOverviewLoadsMetadataOnlyForCurrentPageInstances() {
        var controller = mock(QuantAdminController.class, CALLS_REAL_METHODS);
        var credentials = mock(QuantCredentialMapper.class);
        var strategies = mock(QuantStrategyMapper.class);
        var bindings = mock(QuantStrategySymbolMapper.class);
        var symbols = mock(QuantSymbolMapper.class);
        var instances = mock(QuantStrategyInstanceMapper.class);
        var positions = mock(QuantPositionMapper.class);
        var states = mock(QuantStrategyPositionStateMapper.class);
        ReflectionTestUtils.setField(controller, "credentialMapper", credentials);
        ReflectionTestUtils.setField(controller, "strategyMapper", strategies);
        ReflectionTestUtils.setField(controller, "strategySymbolMapper", bindings);
        ReflectionTestUtils.setField(controller, "symbolMapper", symbols);
        ReflectionTestUtils.setField(controller, "instanceMapper", instances);
        ReflectionTestUtils.setField(controller, "positionMapper", positions);
        ReflectionTestUtils.setField(controller, "positionStateMapper", states);
        ReflectionTestUtils.setField(controller, "pluginRegistry", new org.dromara.quant.strategy.StrategyPluginRegistry(List.of()));
        var access = mock(QuantStrategyService.class);
        when(access.accessibleStrategyIds()).thenReturn(null);
        ReflectionTestUtils.setField(controller, "strategyService", access);
        for (Class<?> entity : List.of(QuantCredential.class, QuantStrategy.class, QuantStrategySymbol.class,
            QuantStrategyInstance.class, QuantSymbol.class, QuantPosition.class, QuantStrategyPositionState.class)) {
            var configuration = new Configuration();
            configuration.setMapUnderscoreToCamelCase(true);
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, "test"), entity);
        }

        var account = new QuantCredential();
        account.setId(1L);
        when(credentials.selectList(any())).thenReturn(List.of(account));
        var other = instance(1001L, 20L, "RUNNING");
        other.setStrategySymbolId(200L);
        when(instances.selectList(any())).thenReturn(List.of(instance(1000L, 10L, "RUNNING"), other));
        var position = new QuantPosition();
        position.setId(7L);
        when(positions.selectList(any())).thenReturn(List.of(position));
        var state = new QuantStrategyPositionState();
        state.setInstanceId(1000L);
        state.setPositionId(7L);
        state.setStatus("OPEN");
        var page = new Page<QuantStrategyPositionState>();
        page.setRecords(List.of(state));
        page.setTotal(2);
        when(states.selectPage(any(), any())).thenReturn(page);
        var strategy = new QuantStrategy();
        strategy.setId(10L);
        strategy.setStrategyName("strategy-10");
        when(strategies.selectList(any())).thenReturn(List.of(strategy));
        var binding = new QuantStrategySymbol();
        binding.setId(100L);
        binding.setSymbolId(300L);
        when(bindings.selectList(any())).thenReturn(List.of(binding));
        var symbol = new QuantSymbol();
        symbol.setId(300L);
        symbol.setSymbol("BTCUSDT");
        when(symbols.selectList(any())).thenReturn(List.of(symbol));

        try (var login = mockStatic(LoginHelper.class)) {
            login.when(LoginHelper::getUserId).thenReturn(1L);
            login.when(() -> LoginHelper.isSuperAdmin(1L)).thenReturn(true);
            var result = controller.strategyPositionStates(new PageQuery(), null, null).getData();
            assertEquals(2, result.getTotal());
            assertEquals("strategy-10 / BTCUSDT", result.getRows().iterator().next().get("instanceName"));
            var stateOrdering = org.mockito.ArgumentCaptor.forClass(Wrapper.class);
            verify(states).selectPage(any(), stateOrdering.capture());
            String orderBy = stateOrdering.getValue().getSqlSegment().replaceAll("\\s+", " ").trim();
            assertTrue(orderBy.endsWith("id DESC"), "Stable pagination needs a unique final ID: " + orderBy);
            var query = org.mockito.ArgumentCaptor.forClass(Wrapper.class);
            verify(strategies).selectList(query.capture());
            var strategyFilter = (AbstractWrapper<?, ?, ?>) query.getValue();
            strategyFilter.getSqlSegment();
            assertEquals(List.of(10L), List.copyOf(strategyFilter.getParamNameValuePairs().values()));
            verify(bindings).selectList(query.capture());
            var bindingFilter = (AbstractWrapper<?, ?, ?>) query.getValue();
            bindingFilter.getSqlSegment();
            assertEquals(List.of(100L), List.copyOf(bindingFilter.getParamNameValuePairs().values()));
        }
    }

    @Test
    void batchLeaseQueryRetainsOriginalExpirationFence() throws Exception {
        var configuration = new Configuration();
        String resource = "mapper/quant/StrategyRuntimeLeaseMapper.xml";
        try (var input = org.apache.ibatis.io.Resources.getResourceAsStream(resource)) {
            new XMLMapperBuilder(input, configuration, resource, configuration.getSqlFragments()).parse();
        }
        var query = configuration.getMappedStatement(StrategyRuntimeLeaseMapper.class.getName() + ".findActiveInstanceIds")
            .getBoundSql(Map.of("instanceIds", List.of(1000L, 1001L)));
        String sql = query.getSql().replaceAll("\\s+", " ").trim();
        assertTrue(sql.startsWith("SELECT DISTINCT instance_id FROM quant_strategy_runtime_lease WHERE instance_id IN"), sql);
        assertTrue(sql.endsWith("AND lease_until>DATE_ADD(NOW(), INTERVAL 2 SECOND)"), sql);
        assertEquals(2, query.getParameterMappings().size());
    }

    private QuantStrategyInstance instance(long id, long strategyId, String status) {
        var instance = new QuantStrategyInstance();
        instance.setId(id);
        instance.setStrategyId(strategyId);
        instance.setCredentialId(1L);
        instance.setStrategySymbolId(100L);
        instance.setStatus(status);
        return instance;
    }
}
