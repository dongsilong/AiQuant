package org.dromara.quant.account.controller;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;

class QuantAccountQueryTimeTest {

    @Test
    void convertsBeijingDateRangeToUtcBoundaries() {
        ZoneId beijing = ZoneId.of("Asia/Shanghai");
        assertEquals(LocalDateTime.of(2026, 11, 3, 16, 0),
            QuantAccountQueryController.tradeDateBoundary("2026-11-04", false, beijing));
        assertEquals(LocalDateTime.of(2026, 11, 4, 16, 0),
            QuantAccountQueryController.tradeDateBoundary("2026-11-04", true, beijing));
    }
}
