package org.dromara.quant.runtime.coordination.mapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.io.Resources;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
class StrategyRuntimeLeaseMapperSqlTest {

    private Configuration configuration() throws Exception {
        Configuration configuration = new Configuration();
        try (InputStream input = Resources.getResourceAsStream("mapper/quant/StrategyRuntimeLeaseMapper.xml")) {
            new XMLMapperBuilder(input, configuration, "mapper/quant/StrategyRuntimeLeaseMapper.xml",
                configuration.getSqlFragments()).parse();
        }
        return configuration;
    }

    @Test
    void leaseAcquisitionRequiresCurrentCredentialRuntimeVersion() throws Exception {
        BoundSql boundSql = configuration().getMappedStatement(
            "org.dromara.quant.runtime.coordination.mapper.StrategyRuntimeLeaseMapper.acquireOrRenew")
            .getBoundSql(Map.of(
                "instanceId", 1L, "credentialId", 2L, "symbol", "BTCUSDT",
                "leaseType", "TRADE", "scopeStrategyId", 0L, "ownerToken", "node:1",
                "leaseSeconds", 30, "credentialRuntimeVersion", 7L));
        String sql = boundSql.getSql().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);

        assertTrue(sql.contains("exists ( select 1 from quant_credential c"), sql);
        assertTrue(sql.contains("c.credential_runtime_version = ?"), sql);
        assertTrue(sql.contains("c.del_flag = 0"), sql);
    }

    @Test
    void leaseEpochProofRequiresCurrentCredentialRuntimeVersion() throws Exception {
        BoundSql boundSql = configuration().getMappedStatement(
            "org.dromara.quant.runtime.coordination.mapper.StrategyRuntimeLeaseMapper.currentEpoch")
            .getBoundSql(Map.of(
                "instanceId", 1L, "credentialId", 2L, "symbol", "BTCUSDT",
                "leaseType", "TRADE", "scopeStrategyId", 0L, "ownerToken", "node:1",
                "credentialRuntimeVersion", 7L));
        String sql = boundSql.getSql().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);

        assertTrue(sql.contains("c.credential_runtime_version = ?"), sql);
        assertTrue(sql.contains("c.del_flag = 0"), sql);
    }

    @Test
    void computeDispatchAuthorizationLocksTheCurrentLeaseRow() throws Exception {
        BoundSql boundSql = configuration().getMappedStatement(
            "org.dromara.quant.runtime.coordination.mapper.StrategyRuntimeLeaseMapper.lockCurrentComputeEpoch")
            .getBoundSql(Map.of(
                "instanceId", 1L, "credentialId", 2L, "symbol", "BTCUSDT",
                "scopeStrategyId", 9L, "ownerToken", "node:1",
                "credentialRuntimeVersion", 7L));
        String sql = boundSql.getSql().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);

        assertTrue(sql.contains("lease_type = 'compute'"), sql);
        assertTrue(sql.contains("scope_strategy_id = ?"), sql);
        assertTrue(sql.contains("for update"), sql);
        assertTrue(sql.contains("owner_token = ?"), sql);
        assertTrue(sql.contains("c.credential_runtime_version = ?"), sql);
    }

    @Test
    void leaseReleaseIsFencedByOwnerToken() throws Exception {
        BoundSql boundSql = configuration().getMappedStatement(
            "org.dromara.quant.runtime.coordination.mapper.StrategyRuntimeLeaseMapper.release")
            .getBoundSql(Map.of(
                "credentialId", 2L, "symbol", "BTCUSDT", "leaseType", "TRADE",
                "scopeStrategyId", 0L, "ownerToken", "node:1"));
        String sql = boundSql.getSql().replaceAll("\\s+", " ").toLowerCase(java.util.Locale.ROOT);

        assertTrue(sql.contains("owner_token = ?"), sql);
    }
}
