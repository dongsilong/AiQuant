package org.dromara.quant.account.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.dromara.quant.account.domain.vo.TerminalPositionLadderFacts;
import org.dromara.quant.account.mapper.TerminalPositionLadderMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.strategy.StrategyPluginRegistry;
import org.dromara.quant.strategy.klineslope.KlineSlopeRateStrategy;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TerminalPositionLadderServiceTest {
    private final TerminalPositionLadderMapper mapper = mock(TerminalPositionLadderMapper.class);
    private final StrategyPluginRegistry plugins = new StrategyPluginRegistry(List.of(new KlineSlopeRateStrategy(),
        new org.dromara.quant.strategy.macross.MaCrossStepStrategy()));
    private final TerminalPositionLadderService service = new TerminalPositionLadderService(mapper, plugins);

    @Test
    void keepsTheExistingPositionFieldsAlongsideTheFourConfirmedLadderValues() {
        var fact = facts("dual_hedge_slope", "SHORT");
        fact.setMaximumReturnRate(new BigDecimal("18.5"));
        fact.setHighestStep(2);
        fact.setConfirmedStep(1);
        fact.setTriggerPrice(new BigDecimal("1.23"));
        when(mapper.selectActive(10L, List.of("BTCUSDT"))).thenReturn(List.of(fact));

        var row = service.project(10L, List.of(snapshot("SHORT", "-3.0", "2.00"))).getFirst();
        var json = new ObjectMapper().valueToTree(row);
        assertEquals("BTCUSDT", json.get("symbol").asText());
        assertTrue(json.has("quantity"));
        assertEquals("2134631744014426116", json.at("/ladder/positionId").asText());
        assertEquals("cycle-1", json.at("/ladder/cycleKey").asText());
        assertEquals(0, new BigDecimal("18.5").compareTo(json.at("/ladder/maximumReturnRate").decimalValue()));
        assertEquals(0, new BigDecimal("18.5").compareTo(json.at("/ladder/markMaximumReturnRate").decimalValue()));
        assertEquals(2, json.at("/ladder/highestStep").asInt());
        assertEquals(1, json.at("/ladder/confirmedProtectionStep").asInt());
        assertEquals(0, new BigDecimal("1.23").compareTo(json.at("/ladder/triggerPrice").decimalValue()));
    }

    @Test
    void crossoverLadderUsesThePersistedMarkPeak() {
        var fact = facts("ma_cross_step", "LONG");
        fact.setMaximumReturnRate(new BigDecimal("21.4"));
        fact.setHighestStep(1);
        when(mapper.selectActive(10L, List.of("BTCUSDT"))).thenReturn(List.of(fact));
        var ladder = service.project(10L, List.of(snapshot("LONG", "3", "2"))).getFirst().ladder();
        assertEquals(new BigDecimal("21.4"), ladder.maximumReturnRate());
        assertEquals(2, ladder.highestStep());
        assertEquals(0, ladder.confirmedProtectionStep());
        assertNull(ladder.triggerPrice());
    }

    @Test
    void usesKlineStrategyRoiWithoutSubstitutingTheExchangeMarkPeak() {
        var fact = facts("kline_slope_rate", "LONG");
        fact.setMaximumReturnRate(new BigDecimal("180"));
        fact.setFavorablePrice(new BigDecimal("2.2"));
        fact.setFrozenLeverage(10);
        when(mapper.selectActive(10L, List.of("BTCUSDT"))).thenReturn(List.of(fact));

        var ladder = service.project(10L, List.of(snapshot("LONG", "3", "2"))).getFirst().ladder();
        assertEquals(0, new BigDecimal("100").compareTo(ladder.maximumReturnRate()));
        assertEquals(0, new BigDecimal("180").compareTo(new ObjectMapper().valueToTree(ladder).at("/markMaximumReturnRate").decimalValue()));
        assertEquals(0, ladder.highestStep());
        assertEquals(0, ladder.confirmedProtectionStep());
        assertNull(ladder.triggerPrice());
    }

    @Test
    void klineNewV4PeakUsesPersistedMarkButV3StillUsesTradeExtrema() {
        var fact = facts("kline_slope_rate", "LONG");
        fact.setFavorablePrice(new BigDecimal("2.2"));
        fact.setFrozenLeverage(10);
        fact.setMaximumReturnRate(new BigDecimal("18.5"));
        fact.setStrategyParamsSnapshot("{\"_quantProtectionPolicyVersion\":4}");
        when(mapper.selectActive(10L, List.of("BTCUSDT"))).thenReturn(List.of(fact));
        var mark = service.project(10L, List.of(snapshot("LONG", "3", "2"))).getFirst().ladder();
        assertEquals(new BigDecimal("18.5"), mark.maximumReturnRate());
        assertEquals(1, mark.highestStep());
        assertEquals(0, mark.confirmedProtectionStep());
        assertNull(mark.triggerPrice());
        fact.setStrategyParamsSnapshot("{\"_quantProtectionPolicyVersion\":3}");
        var legacy = service.project(10L, List.of(snapshot("LONG", "3", "2"))).getFirst().ladder();
        assertEquals(0, new BigDecimal("100").compareTo(legacy.maximumReturnRate()));
        assertEquals(0, legacy.highestStep());
    }

    @Test
    void reachedMarkStepUsesFrozenCustomRatioWithoutInventingConfirmedPrice() {
        var fact = facts("kline_slope_rate", "LONG");
        fact.setStrategyParamsSnapshot("{\"_quantProtectionPolicyVersion\":4,\"stepRatio\":0.05}");
        fact.setMaximumReturnRate(new BigDecimal("19.999"));
        fact.setHighestStep(1);
        fact.setConfirmedStep(1);
        fact.setTriggerPrice(new BigDecimal("2.01"));
        when(mapper.selectActive(10L, List.of("BTCUSDT"))).thenReturn(List.of(fact));

        var ladder = service.project(10L, List.of(snapshot("LONG", "3", "2"))).getFirst().ladder();
        assertEquals(3, ladder.highestStep());
        assertEquals(1, ladder.confirmedProtectionStep());
        assertEquals(new BigDecimal("2.01"), ladder.triggerPrice());
        fact.setMaximumReturnRate(new BigDecimal("20"));
        assertEquals(4, service.project(10L, List.of(snapshot("LONG", "3", "2"))).getFirst().ladder().highestStep());
        fact.setHighestStep(5);
        assertEquals(5, service.project(10L, List.of(snapshot("LONG", "3", "2"))).getFirst().ladder().highestStep());
        fact.setStrategyParamsSnapshot("{\"_quantProtectionPolicyVersion\":4,\"stepRatio\":0}");
        assertEquals(5, service.project(10L, List.of(snapshot("LONG", "3", "2"))).getFirst().ladder().highestStep());
    }

    @Test
    void refusesToGuessBetweenCyclesOrAcrossDifferentSnapshots() {
        var shortFact = facts("dual_hedge_slope", "SHORT");
        var oldLong = facts("kline_slope_rate", "LONG");
        var newLong = facts("kline_slope_rate", "LONG");
        newLong.setCycleKey("cycle-2");
        when(mapper.selectActive(10L, List.of("BTCUSDT"))).thenReturn(List.of(shortFact, oldLong, newLong));

        var rows = service.project(10L, List.of(snapshot("LONG", "3", "2"), snapshot("BOTH", "-3", "2"),
            snapshot("SHORT", "2", "2"), snapshot("SHORT", "3", "2.0001")));
        assertNull(rows.get(0).ladder());
        assertNotNull(rows.get(1).ladder());
        assertNull(rows.get(2).ladder());
        assertNull(rows.get(3).ladder());
    }

    @Test
    void matchesOnlyExactDecimalEightStorageRepresentation() {
        var fact = facts("dual_hedge_slope", "LONG");
        fact.setEntryPrice(new BigDecimal("0.36289718"));
        when(mapper.selectActive(10L, List.of("BTCUSDT"))).thenReturn(List.of(fact));
        var rows = service.project(10L, List.of(snapshot("LONG", "3", "0.362897183924904664"),
            snapshot("LONG", "3", "0.36289719"), snapshot("LONG", "2", "0.362897183924904664")));
        assertNotNull(rows.get(0).ladder());
        assertNull(rows.get(1).ladder());
        assertNull(rows.get(2).ladder());
    }

    private static TerminalPositionLadderFacts facts(String plugin, String direction) {
        var f = new TerminalPositionLadderFacts();
        f.setPositionId(2134631744014426116L);
        f.setCycleKey("cycle-1");
        f.setSymbol("BTCUSDT");
        f.setDirection(direction);
        f.setPluginCode(plugin);
        f.setQuantity(new BigDecimal("3"));
        f.setEntryPrice(new BigDecimal("2"));
        return f;
    }

    private static ExchangeGateway.PositionSnapshot snapshot(String side, String quantity, String entry) {
        return new ExchangeGateway.PositionSnapshot("BTCUSDT", side, new BigDecimal(quantity), new BigDecimal(entry),
            BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ONE, 10, null, null);
    }
}
