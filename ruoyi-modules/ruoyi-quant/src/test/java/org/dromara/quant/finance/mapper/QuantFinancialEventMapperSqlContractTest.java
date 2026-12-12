package org.dromara.quant.finance.mapper;

import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QuantFinancialEventMapperSqlContractTest {

    @Test
    void attributionBackfillUsesOnlyExactFillIdentityAndNeverOverwritesKnownOwners() throws Exception {
        var method = QuantFinancialEventMapper.class.getMethod("backfillStrategyAttributionFromExactTrades", Long.class);
        Update update = method.getAnnotation(Update.class);
        assertNotNull(update);

        String sql = String.join(" ", update.value()).replaceAll("\\s+", " ").toLowerCase();
        assertTrue(sql.contains("e.credential_id = #{credentialid}"));
        assertTrue(sql.contains("t.credential_id = e.credential_id"));
        assertTrue(sql.contains("t.symbol = e.symbol"));
        assertTrue(sql.contains("t.exchange_trade_id = e.exchange_trade_id"));
        assertTrue(sql.contains("coalesce(e.strategy_id, t.strategy_id)"));
        assertTrue(sql.contains("coalesce(e.strategy_instance_id, t.strategy_instance_id)"));
        assertTrue(sql.contains("e.strategy_id is null or e.strategy_id = t.strategy_id"));
        assertTrue(sql.contains("e.strategy_instance_id is null or e.strategy_instance_id = t.strategy_instance_id"));
    }
}
