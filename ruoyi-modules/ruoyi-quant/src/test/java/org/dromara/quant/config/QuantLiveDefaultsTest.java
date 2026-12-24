package org.dromara.quant.config;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LIVE、策略运行时和历史 PAPER 能力默认关闭；显式配置可独立覆盖。
 */
@Tag("dev")
class QuantLiveDefaultsTest {
    @Test
    void liveRuntimeAndPaperAreDisabledByDefault() {
        var config = new QuantProperties();
        assertFalse(config.getLive().isEnabled());
        assertFalse(config.getRuntime().isEnabled());
        assertFalse(config.getPaper().isEnabled());
    }

    @Test
    void explicitOverridesCanEnableCapabilitiesIndependently() {
        var config = new QuantProperties();
        config.getLive().setEnabled(true);
        assertTrue(config.getLive().isEnabled());
        assertFalse(config.getRuntime().isEnabled());
        assertFalse(config.getPaper().isEnabled());

        config.getRuntime().setEnabled(true);
        assertTrue(config.getRuntime().isEnabled());
        assertFalse(config.getPaper().isEnabled());

        config.getPaper().setEnabled(true);
        assertTrue(config.getPaper().isEnabled());
    }
}
