package org.dromara.quant.account;

import org.dromara.quant.account.mapper.QuantTradeTimeMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

class QuantTradeVoTimeTest {

    @Test
    void mapsDatabaseUtcTimeToExplicitUtcOffset() {
        LocalDateTime databaseTime = LocalDateTime.of(2026, 11, 4, 13, 37, 56);

        assertEquals(OffsetDateTime.parse("2026-11-04T13:37:56Z"),
            QuantTradeTimeMapper.toOffsetDateTime(databaseTime));
    }
}
