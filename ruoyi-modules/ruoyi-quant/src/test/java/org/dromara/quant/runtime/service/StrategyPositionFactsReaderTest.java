package org.dromara.quant.runtime.service;

import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StrategyPositionFactsReaderTest {
    private final QuantPositionMapper positionMapper = mock(QuantPositionMapper.class);
    private final StrategyPositionFactsReader reader = new StrategyPositionFactsReader(positionMapper);

    @Test
    void baselineReturnsDetachedPositionCopies() {
        QuantPosition position = position("1");
        when(positionMapper.selectList(any())).thenReturn(List.of(position));

        List<QuantPosition> baseline = reader.loadBaseline(1L, "BTCUSDT");

        assertEquals(1, baseline.size());
        assertNotSame(position, baseline.get(0));
        verify(positionMapper).selectList(any());
    }

    @Test
    void paperReconciliationUsesCapturedBaselineWithoutAnotherDatabaseRead() {
        QuantPosition position = position("1");

        QuantPosition reconciled = reader.loadReconciledPosition("PAPER", 1L, "BTCUSDT", List.of(position));

        assertEquals(position, reconciled);
        verify(positionMapper, never()).selectList(any());
    }

    @Test
    void paperReconciliationRejectsMultipleOpenPositions() {
        assertThrows(IllegalStateException.class, () -> reader.loadReconciledPosition("PAPER", 1L, "BTCUSDT",
            List.of(position("1"), position("2"))));
    }

    @Test
    void liveReconciliationReadsCommittedPositionAndRejectsMultipleDirections() {
        when(positionMapper.selectList(any())).thenReturn(List.of(position("1"), position("2")));

        assertThrows(IllegalStateException.class,
            () -> reader.loadReconciledPosition("LIVE", 1L, "BTCUSDT", List.of()));

        verify(positionMapper).selectList(any());
    }

    @Test
    void liveReconciliationReturnsNullWhenNoCommittedOpenPositionExists() {
        when(positionMapper.selectList(any())).thenReturn(List.of());

        assertNull(reader.loadReconciledPosition("TESTNET", 1L, "BTCUSDT", List.of()));
    }

    private static QuantPosition position(String quantity) {
        QuantPosition position = new QuantPosition();
        position.setQuantity(new BigDecimal(quantity));
        return position;
    }
}
