package org.dromara.quant.finance.mapper;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QuantFinancialEventMapperSqlContractTest {

    @Test
    void attributionBackfillUsesOnlyExactFillIdentityAndNeverOverwritesKnownOwners() throws Exception {
        String xml;
        try (InputStream input = getClass().getResourceAsStream("/mapper/quant/QuantFinancialEventMapper.xml")) {
            assertNotNull(input, "QuantFinancialEventMapper XML must be on the classpath");
            xml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }

        var matcher = Pattern.compile("<update\\s+id=\"backfillStrategyAttributionFromExactTrades\"[^>]*>(.*?)</update>",
                Pattern.DOTALL).matcher(xml);
        assertTrue(matcher.find(), "The attribution backfill statement must be defined in XML");

        String sql = matcher.group(1)
                .replace("<![CDATA[", " ")
                .replace("]]>", " ")
                .replaceAll("\\s+", " ")
                .toLowerCase();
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
