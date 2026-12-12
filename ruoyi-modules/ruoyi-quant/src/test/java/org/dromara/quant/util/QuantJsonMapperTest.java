package org.dromara.quant.util;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class QuantJsonMapperTest {

    @Test
    void readsDecimalJsonNumbersAsBigDecimalWithoutPrecisionLoss() throws Exception {
        Map<String, Object> params = QuantJsonMapper.readMap(
            "{\"ratio\":0.123456789012345678901234567890,\"nested\":[0.000000000000000000123456789]}");

        assertEquals(new BigDecimal("0.123456789012345678901234567890"), params.get("ratio"));
        List<?> nested = assertInstanceOf(List.class, params.get("nested"));
        assertEquals(new BigDecimal("0.000000000000000000123456789"), nested.getFirst());
    }
}
