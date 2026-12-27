package org.dromara.quant.runtime.coordination.mapper;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
class StrategyRuntimeLedgerMapperTest {
    @Test
    void confirmedOpenExposureMustStillHaveAnExchangePositionProjection() throws Exception {
        String xml;
        try (InputStream input = getClass().getResourceAsStream("/mapper/quant/StrategyRuntimeLedgerMapper.xml")) {
            assertNotNull(input, "StrategyRuntimeLedgerMapper XML must be on the classpath");
            xml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var matcher = Pattern.compile("<select\\s+id=\"countStrategyExposures\"[^>]*>(.*?)</select>",
            Pattern.DOTALL).matcher(xml);
        assertTrue(matcher.find(), "The exposure count statement must be defined in XML");

        String sql = matcher.group(1)
            .replace("<![CDATA[", " ")
            .replace("]]>", " ")
            .replaceAll("\\s+", " ")
            .toLowerCase(java.util.Locale.ROOT);
        assertTrue(sql.contains("left join quant_position p on p.id=s.position_id"), sql);
        assertTrue(sql.contains("(s.status <> 'open' or p.quantity > 0 or p.quantity is null)"), sql);
    }
}
