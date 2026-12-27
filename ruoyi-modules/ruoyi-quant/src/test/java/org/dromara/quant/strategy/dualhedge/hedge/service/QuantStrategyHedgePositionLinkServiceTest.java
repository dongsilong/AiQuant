package org.dromara.quant.strategy.dualhedge.hedge.service;

import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.dromara.quant.execution.mapper.StrategyFillAllocationMapper;
import org.dromara.quant.order.domain.QuantOrder;
import org.dromara.quant.order.mapper.QuantOrderMapper;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.runtime.domain.QuantStrategyPositionState;
import org.dromara.quant.runtime.service.StrategyPositionStateService;
import org.dromara.quant.strategy.dualhedge.hedge.domain.QuantStrategyHedgeRound;
import org.dromara.quant.strategy.dualhedge.hedge.mapper.QuantStrategyHedgeRoundMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@org.junit.jupiter.api.Tag("dev")
class QuantStrategyHedgePositionLinkServiceTest {

    private final QuantStrategyHedgeRoundMapper roundMapper = mock(QuantStrategyHedgeRoundMapper.class);
    private final StrategyPositionStateService stateService = mock(StrategyPositionStateService.class);
    private final DualHedgePositionStateService hedgeStateService = mock(DualHedgePositionStateService.class);
    private final StrategyFillAllocationMapper allocationMapper = mock(StrategyFillAllocationMapper.class);
    private final QuantOrderMapper orderMapper = mock(QuantOrderMapper.class);
    private final QuantPositionMapper positionMapper = mock(QuantPositionMapper.class);
    private final QuantSymbolMapper symbolMapper = mock(QuantSymbolMapper.class);
    private final QuantStrategyHedgePositionLinkService service =
        new QuantStrategyHedgePositionLinkService(roundMapper, stateService, hedgeStateService, allocationMapper, orderMapper, positionMapper, symbolMapper);

    @org.junit.jupiter.api.BeforeEach
    void prepareExecutedOrderQuantity() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), ""), QuantOrder.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), ""), QuantPosition.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), ""), QuantSymbol.class);
        var symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        symbol.setStatus("0");
        symbol.setExchangeStatus("TRADING");
        symbol.setMarketQuantityStep(new BigDecimal("0.1"));
        when(symbolMapper.selectOne(any())).thenReturn(symbol);
        when(orderMapper.selectOne(any())).thenReturn(order("1.25"));
        when(positionMapper.selectOne(any())).thenReturn(position("LONG", 101L));
    }

    @Test
    void attachesLongPositionOnlyAfterExactOpenFillAndCycleVerification() {
        var round = round();
        var state = state("LONG", 101L, "cycle-long");
        when(roundMapper.selectById(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state);
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L))
            .thenReturn(List.of(allocation("LONG", "cycle-long", 201L)));
        when(roundMapper.attachLongPosition(eq(1L), eq(101L), eq(201L), eq(4), any())).thenReturn(1);

        service.attachConfirmedPosition(1L, "LONG", 4);

        assertEquals(new BigDecimal("0.6"), state.getFirstTakeProfitTargetQty());
        verify(stateService).save(state);
        verify(roundMapper).attachLongPosition(eq(1L), eq(101L), eq(201L), eq(4), any());
        verify(roundMapper, never()).attachShortPosition(anyLong(), anyLong(), anyLong(), anyInt(), any());
    }

    @Test
    void attachesPositionWhenFirstTakeProfitIsBelowMarketStep() {
        var round = round();
        var state = state("LONG", 101L, "cycle-long");
        when(roundMapper.selectById(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state);
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L))
            .thenReturn(List.of(allocation("LONG", "cycle-long", 201L)));
        var symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        symbol.setStatus("0");
        symbol.setExchangeStatus("TRADING");
        symbol.setMarketQuantityStep(new BigDecimal("1"));
        when(symbolMapper.selectOne(any())).thenReturn(symbol);
        when(roundMapper.attachLongPosition(eq(1L), eq(101L), eq(201L), eq(4), any())).thenReturn(1);

        service.attachConfirmedPosition(1L, "LONG", 4);

        assertEquals(BigDecimal.ZERO, state.getFirstTakeProfitTargetQty());
        verify(stateService).save(state);
        verify(roundMapper).attachLongPosition(eq(1L), eq(101L), eq(201L), eq(4), any());
    }

    @Test
    void newSmallLegUsesFrozenVenueMinQuantityNotCatalogAndDoesNotPretendToHaveProfitFill() throws Exception {
        var round = round(); round.setLeverage(10);
        var state = state("LONG",101L,"cycle-long");
        var rule = new org.dromara.quant.exchange.ExchangeGateway.SymbolRule("BTCUSDT","USDT",2,2,
            new BigDecimal("0.01"), new BigDecimal("0.1"), new BigDecimal("0.1"), BigDecimal.ZERO, BigDecimal.ZERO,
            new BigDecimal("5"), "TRADING", BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE);
        String frozen = DualHedgeFirstProfitPolicyTest.freeze(rule,"2");
        round.setStrategyParamsSnapshot(frozen); state.setStrategyParamsSnapshot(frozen); state.setFirstTakeProfitTriggered(false);
        when(roundMapper.selectById(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state);
        when(allocationMapper.findAllocationsByOrder(3L,"BTCUSDT",201L)).thenReturn(List.of(allocation("LONG","cycle-long",201L)));
        when(roundMapper.attachLongPosition(eq(1L),eq(101L),eq(201L),eq(4),any())).thenReturn(1);
        service.attachConfirmedPosition(1L,"LONG",4);
        assertEquals(0,state.getFirstTakeProfitTargetQty().signum());
        org.junit.jupiter.api.Assertions.assertTrue(DualHedgeFirstProfitPolicy.ladderEligible(state));
        org.junit.jupiter.api.Assertions.assertFalse(state.getFirstTakeProfitTriggered());
        verify(symbolMapper,never()).selectOne(any());
    }

    @Test
    void attachesShortPositionThroughItsIndependentRoundColumn() {
        var round = round();
        round.setShortLegStatus("OPEN");
        round.setShortOrderId(202L);
        round.setShortIdempotencyKey("open-short-key");
        round.setShortClientOrderId("open-short-client");
        var state = state("SHORT", 102L, "cycle-short");
        when(roundMapper.selectById(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "SHORT")).thenReturn(state);
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 202L))
            .thenReturn(List.of(allocation("SHORT", "cycle-short", 202L)));
        var shortOrder = order("1.25");
        shortOrder.setExchangeOrderId(202L);
        shortOrder.setClientOrderId("open-short-client");
        shortOrder.setStatus("CANCELED");
        when(orderMapper.selectOne(any())).thenReturn(shortOrder);
        when(positionMapper.selectOne(any())).thenReturn(position("SHORT", 102L));
        when(roundMapper.attachShortPosition(eq(1L), eq(102L), eq(202L), eq(4), any())).thenReturn(1);

        service.attachConfirmedPosition(1L, "SHORT", 4);

        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(orderMapper).selectOne(query.capture());
        var wrapper = (com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) query.getValue();
        var sqlSegment = wrapper.getSqlSegment().toLowerCase(java.util.Locale.ROOT);
        assertTrue(sqlSegment.contains("position_side") || sqlSegment.contains("positionside"), sqlSegment);
        verify(roundMapper).attachShortPosition(eq(1L), eq(102L), eq(202L), eq(4), any());
    }

    @Test
    void reportsBothQuantitiesWithoutClaimingAnUnmatchedAccountPosition() {
        when(roundMapper.selectById(1L)).thenReturn(round());
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state("LONG", 101L, "cycle-long"));
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L))
            .thenReturn(List.of(allocation("LONG", "cycle-long", 201L)));
        var snapshot = position("LONG", 101L);
        snapshot.setQuantity(new BigDecimal("0.75"));
        when(positionMapper.selectOne(any())).thenReturn(snapshot);

        var error = assertThrows(QuantStrategyHedgePositionLinkService.PositionLinkConflictException.class,
            () -> service.attachConfirmedPosition(1L, "LONG", 4));

        assertTrue(error.getMessage().contains("snapshotQty=0.75"));
        assertTrue(error.getMessage().contains("allocatedOpenQty=1.25"));
        assertTrue(error.getMessage().contains("orderId=201"));
        assertTrue(error.getMessage().contains("cycleKey=cycle-long"));
        verify(roundMapper, never()).attachLongPosition(anyLong(), anyLong(), anyLong(), anyInt(), any());
    }

    @Test
    void recoversFraxShortOnlyFromItsProvenRemainingQuantityAndKeepsOriginalOpenSize() {
        var state = prepareReducedFraxShort();
        when(allocationMapper.summarizeHedgePositionCycleFills(3L, 10L, 2L, "FRAXUSDT", "SHORT", "cycle-short"))
            .thenReturn(Map.of("open_qty", new BigDecimal("17952"), "close_qty", new BigDecimal("8891.0"),
                "invalid_role_count", 0L));
        when(roundMapper.attachShortPosition(eq(1L), eq(102L), eq(277109250L), eq(4), any())).thenReturn(1);

        var confirmed = service.attachConfirmedPosition(1L, "SHORT", 4);

        assertEquals(0, confirmed.orderExecutedQuantity().compareTo(new BigDecimal("17952")));
        assertEquals(0, confirmed.positionQuantity().compareTo(new BigDecimal("9061")));
        assertEquals(0, state.getFirstTakeProfitTargetQty().compareTo(new BigDecimal("8976")));
        assertNull(state.getFirstTakeProfitExecutedQty());
        verify(hedgeStateService).confirmHedgeLegOpenWithVerifiedRemainder(eq(state), eq("SHORT"),
            eq("open-short-key"), eq("open-short-client"), eq(277109250L), eq(102L),
            eq(new BigDecimal("17952")), eq(new BigDecimal("9061.00000000")), eq(new BigDecimal("100")));
        verify(roundMapper).attachShortPosition(eq(1L), eq(102L), eq(277109250L), eq(4), any());
        verify(roundMapper, never()).attachLongPosition(anyLong(), anyLong(), anyLong(), anyInt(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"17952,0,0", "17952,8890,0", "17952,8892,0",
        "17953,8892,0", "17952,8891,1"})
    void refusesReducedSnapshotWithoutExactCleanCycleProof(String openQty, String closeQty, long invalidRoles) {
        prepareReducedFraxShort();
        when(allocationMapper.summarizeHedgePositionCycleFills(3L, 10L, 2L, "FRAXUSDT", "SHORT", "cycle-short"))
            .thenReturn(Map.of("open_qty", new BigDecimal(openQty), "close_qty", new BigDecimal(closeQty),
                "invalid_role_count", invalidRoles));

        var error = assertThrows(QuantStrategyHedgePositionLinkService.PositionLinkConflictException.class,
            () -> service.attachConfirmedPosition(1L, "SHORT", 4));

        assertTrue(error.getMessage().contains("cycleCloseQty=" + closeQty));
        if (openQty.equals("17952") && invalidRoles == 0 && new BigDecimal(closeQty).intValueExact() < 8891) {
            assertEquals("cycle-short", error.missingCloseFill().cycleKey());
            assertEquals(0, error.missingCloseFill().quantity().compareTo(new BigDecimal("8891").subtract(new BigDecimal(closeQty))));
        } else {
            assertNull(error.missingCloseFill());
        }
        verifyNoInteractions(hedgeStateService);
        verify(stateService, never()).save(any());
        verify(roundMapper, never()).attachShortPosition(anyLong(), anyLong(), anyLong(), anyInt(), any());
    }

    @Test
    void refusesReducedSnapshotIfAnotherRecoveryStillOwnsTheLeg() {
        var state = prepareReducedFraxShort();
        state.setProtectionUnsafeRecovery(true);

        assertThrows(QuantStrategyHedgePositionLinkService.PositionLinkConflictException.class,
            () -> service.attachConfirmedPosition(1L, "SHORT", 4));

        verify(allocationMapper, never()).summarizeHedgePositionCycleFills(anyLong(), anyLong(), anyLong(),
            anyString(), anyString(), anyString());
        verifyNoInteractions(hedgeStateService);
    }

    @Test
    void doesNotRewriteFrozenFirstTakeProfitToMakeReducedPositionFit() {
        var state = prepareReducedFraxShort();
        state.setFirstTakeProfitTargetQty(new BigDecimal("10000"));
        when(allocationMapper.summarizeHedgePositionCycleFills(3L, 10L, 2L, "FRAXUSDT", "SHORT", "cycle-short"))
            .thenReturn(Map.of("open_qty", new BigDecimal("17952"), "close_qty", new BigDecimal("8891"),
                "invalid_role_count", 0L));

        assertThrows(QuantStrategyHedgePositionLinkService.PositionLinkConflictException.class,
            () -> service.attachConfirmedPosition(1L, "SHORT", 4));

        assertEquals(new BigDecimal("10000"), state.getFirstTakeProfitTargetQty());
        verifyNoInteractions(hedgeStateService);
    }

    private QuantStrategyPositionState prepareReducedFraxShort() {
        var round = round();
        round.setSymbol("FRAXUSDT");
        round.setShortLegStatus("OPEN");
        round.setShortOrderId(277109250L);
        round.setShortIdempotencyKey("open-short-key");
        round.setShortClientOrderId("open-short-client");
        var state = state("SHORT", null, "cycle-short");
        state.setStatus("OPEN_PENDING");
        state.setPendingAction("OPEN");
        state.setPendingIdempotencyKey("open-short-key");
        state.setPendingClientOrderId("open-short-client");
        state.setVersion(3);
        var order = order("17952");
        order.setSymbol("FRAXUSDT");
        order.setExchangeOrderId(277109250L);
        order.setClientOrderId("open-short-client");
        var account = position("SHORT", 102L);
        account.setSymbol("FRAXUSDT");
        account.setQuantity(new BigDecimal("9061.00000000"));
        var allocation = new java.util.HashMap<>(allocation("SHORT", "cycle-short", 277109250L));
        allocation.put("symbol", "FRAXUSDT");
        allocation.put("allocated_qty", new BigDecimal("17952"));
        when(roundMapper.selectById(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "SHORT")).thenReturn(state);
        when(allocationMapper.findAllocationsByOrder(3L, "FRAXUSDT", 277109250L)).thenReturn(List.of(allocation));
        when(orderMapper.selectOne(any())).thenReturn(order);
        when(positionMapper.selectOne(any())).thenReturn(account);
        return state;
    }

    @Test
    void rejectsAllocationWithDifferentCycleOrOwnership() {
        var round = round();
        when(roundMapper.selectById(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state("LONG", 101L, "cycle-long"));
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L))
            .thenReturn(List.of(allocation("LONG", "another-cycle", 201L)));

        assertThrows(QuantStrategyHedgePositionLinkService.PositionLinkConflictException.class,
            () -> service.attachConfirmedPosition(1L, "LONG", 4));
        verify(roundMapper, never()).attachLongPosition(anyLong(), anyLong(), anyLong(), anyInt(), any());
    }

    @Test
    void rejectsEveryMismatchedAllocationIdentityDimension() {
        var keys = List.of("credential_id", "symbol", "exchange_order_id", "strategy_id",
            "strategy_instance_id", "position_side", "fill_role", "position_cycle_key");
        for (String key : keys) {
            var round = round();
            when(roundMapper.selectById(1L)).thenReturn(round);
            when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state("LONG", 101L, "cycle-long"));
            var row = new java.util.HashMap<String, Object>(allocation("LONG", "cycle-long", 201L));
            row.put(key, switch (key) {
                case "credential_id" -> 999L;
                case "symbol" -> "ETHUSDT";
                case "exchange_order_id" -> 999L;
                case "strategy_id" -> 999L;
                case "strategy_instance_id" -> 999L;
                case "position_side" -> "SHORT";
                case "fill_role" -> "CLOSE";
                default -> "foreign-cycle";
            });
            when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L)).thenReturn(List.of(row));

            assertThrows(QuantStrategyHedgePositionLinkService.PositionLinkConflictException.class,
                () -> service.attachConfirmedPosition(1L, "LONG", 4), key);
        }
        verify(roundMapper, never()).attachLongPosition(anyLong(), anyLong(), anyLong(), anyInt(), any());
    }

    @Test
    void rejectsOrderWhenAnyPartialFillHasCloseRoleOrDifferentCycle() {
        var round = round();
        when(roundMapper.selectById(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state("LONG", 101L, "cycle-long"));
        var validPartialFill = allocation("LONG", "cycle-long", 201L);
        var closePartialFill = new java.util.HashMap<String, Object>(allocation("LONG", "cycle-long", 201L));
        closePartialFill.put("fill_role", "CLOSE");
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L))
            .thenReturn(List.of(validPartialFill, closePartialFill));

        assertThrows(QuantStrategyHedgePositionLinkService.PositionLinkConflictException.class,
            () -> service.attachConfirmedPosition(1L, "LONG", 4), "one CLOSE allocation must invalidate the whole order");
        verify(roundMapper, never()).attachLongPosition(anyLong(), anyLong(), anyLong(), anyInt(), any());

        var foreignCyclePartialFill = new java.util.HashMap<String, Object>(allocation("LONG", "cycle-long", 201L));
        foreignCyclePartialFill.put("position_cycle_key", "another-cycle");
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L))
            .thenReturn(List.of(validPartialFill, foreignCyclePartialFill));
        assertThrows(QuantStrategyHedgePositionLinkService.PositionLinkConflictException.class,
            () -> service.attachConfirmedPosition(1L, "LONG", 4), "one foreign-cycle allocation must invalidate the whole order");
        verify(roundMapper, never()).attachLongPosition(anyLong(), anyLong(), anyLong(), anyInt(), any());
    }

    @Test
    void acceptsMultiplePartialFillsOnlyWhenTheirSumMatchesExchangeOrderExecutedQuantity() {
        var round = round();
        when(roundMapper.selectById(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state("LONG", 101L, "cycle-long"));
        var first = new java.util.HashMap<String, Object>(allocation("LONG", "cycle-long", 201L));
        first.put("allocated_qty", new BigDecimal("0.50"));
        var second = new java.util.HashMap<String, Object>(allocation("LONG", "cycle-long", 201L));
        second.put("exchange_trade_id", 202L);
        second.put("allocated_qty", new BigDecimal("0.75"));
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L)).thenReturn(List.of(first, second));
        when(orderMapper.selectOne(any())).thenReturn(order("1.25"));
        when(roundMapper.attachLongPosition(eq(1L), eq(101L), eq(201L), eq(4), any())).thenReturn(1);

        assertDoesNotThrow(() -> service.attachConfirmedPosition(1L, "LONG", 4));
        verify(roundMapper).attachLongPosition(eq(1L), eq(101L), eq(201L), eq(4), any());

        when(orderMapper.selectOne(any())).thenReturn(order("1.30"));
        assertThrows(QuantStrategyHedgePositionLinkService.PositionLinkConflictException.class,
            () -> service.attachConfirmedPosition(1L, "LONG", 4));
    }

    @Test
    void locksTheSameLocalOrderBeforeCheckingAllocatedFillQuantity() {
        var round = round();
        when(roundMapper.selectById(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state("LONG", 101L, "cycle-long"));
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L))
            .thenReturn(List.of(allocation("LONG", "cycle-long", 201L)));
        when(roundMapper.attachLongPosition(eq(1L), eq(101L), eq(201L), eq(4), any())).thenReturn(1);

        service.attachConfirmedPosition(1L, "LONG", 4);

        var query = org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(orderMapper).selectOne(query.capture());
        var wrapper = (com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) query.getValue();
        assertTrue(wrapper.getSqlSegment().endsWith("FOR UPDATE"));
        assertTrue(wrapper.getParamNameValuePairs().containsValue(201L));
        assertTrue(wrapper.getParamNameValuePairs().containsValue(3L));
        assertTrue(wrapper.getParamNameValuePairs().containsValue("LONG"));
    }

    @Test
    void rejectsMissingOpenFillOrNonOpenPositionState() {
        var round = round();
        when(roundMapper.selectById(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state("LONG", 101L, "cycle-long"));
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L)).thenReturn(List.of());

        assertThrows(QuantStrategyHedgePositionLinkService.PositionLinkConflictException.class,
            () -> service.attachConfirmedPosition(1L, "LONG", 4));

        var closed = state("LONG", 101L, "cycle-long");
        closed.setStatus("CLOSED");
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(closed);
        assertThrows(QuantStrategyHedgePositionLinkService.PositionLinkConflictException.class,
            () -> service.attachConfirmedPosition(1L, "LONG", 4));
    }

    @Test
    void sameExistingPositionBindingIsIdempotentButDifferentPositionIsRejected() {
        var round = round();
        round.setLongPositionId(101L);
        when(roundMapper.selectById(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state("LONG", 101L, "cycle-long"));
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L))
            .thenReturn(List.of(allocation("LONG", "cycle-long", 201L)));

        assertDoesNotThrow(() -> service.attachConfirmedPosition(1L, "LONG", 4));
        round.setVersion(5);
        assertDoesNotThrow(() -> service.attachConfirmedPosition(1L, "LONG", 4));
        verify(roundMapper, never()).attachLongPosition(anyLong(), anyLong(), anyLong(), anyInt(), any());

        round.setLongPositionId(999L);
        assertThrows(QuantStrategyHedgePositionLinkService.PositionLinkConflictException.class,
            () -> service.attachConfirmedPosition(1L, "LONG", 4));
    }

    @Test
    void staleVersionAndConcurrentCasFailureFailClosed() {
        var round = round();
        when(roundMapper.selectById(1L)).thenReturn(round);
        assertThrows(QuantStrategyHedgePositionLinkService.PositionLinkConflictException.class,
            () -> service.attachConfirmedPosition(1L, "LONG", 3));

        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state("LONG", 101L, "cycle-long"));
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L))
            .thenReturn(List.of(allocation("LONG", "cycle-long", 201L)));
        when(roundMapper.attachLongPosition(eq(1L), eq(101L), eq(201L), eq(4), any())).thenReturn(0);

        assertThrows(QuantStrategyHedgeRoundService.RoundConflictException.class,
            () -> service.attachConfirmedPosition(1L, "LONG", 4));
    }

    @Test
    void confirmsPendingLegOnlyAfterMatchingAccountPositionSnapshotIsAvailable() {
        var round = round();
        var state = state("LONG", null, "cycle-long");
        state.setStatus("OPEN_PENDING");
        state.setPendingAction("OPEN");
        state.setPendingIdempotencyKey("open-long-key");
        state.setPendingClientOrderId("open-long-client");
        state.setVersion(3);
        when(roundMapper.selectById(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state);
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L))
            .thenReturn(List.of(allocation("LONG", "cycle-long", 201L)));
        when(positionMapper.selectOne(any())).thenReturn(position("LONG", 101L));
        when(hedgeStateService.confirmHedgeLegOpen(eq(state), eq("LONG"), eq("open-long-key"), eq("open-long-client"),
            eq(201L), eq(101L), eq(new BigDecimal("1.25")), eq(new BigDecimal("100")))).thenReturn(state);
        when(roundMapper.attachLongPosition(eq(1L), eq(101L), eq(201L), eq(4), any())).thenReturn(1);

        service.attachConfirmedPosition(1L, "LONG", 4);

        assertEquals(new BigDecimal("0.6"), state.getFirstTakeProfitTargetQty());
        verify(hedgeStateService).confirmHedgeLegOpen(state, "LONG", "open-long-key", "open-long-client",
            201L, 101L, new BigDecimal("1.25"), new BigDecimal("100"));
        verify(roundMapper).attachLongPosition(eq(1L), eq(101L), eq(201L), eq(4), any());
    }

    @Test
    void reconcilesConfirmedOpenPendingLegAsClosedWhenExchangeAndLocalPositionAreFlat() {
        var round = round();
        var state = state("LONG", null, "cycle-long");
        state.setId(301L);
        state.setVersion(0);
        state.setStatus("OPEN_PENDING");
        state.setPendingAction("OPEN");
        state.setPendingIdempotencyKey("open-long-key");
        state.setPendingClientOrderId("open-long-client");
        var flatPosition = position("LONG", 101L);
        flatPosition.setQuantity(BigDecimal.ZERO);
        var order = order("1.25");
        order.setAveragePrice(new BigDecimal("100"));
        when(roundMapper.findByIdForUpdate(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state);
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L))
            .thenReturn(List.of(allocation("LONG", "cycle-long", 201L)));
        when(allocationMapper.summarizeHedgePositionCycleFills(
            3L, 10L, 2L, "BTCUSDT", "LONG", "cycle-long"))
            .thenReturn(Map.of("invalid_role_count", 0L,
                "open_qty", new BigDecimal("1.25"),
                "close_qty", new BigDecimal("1.25"),
                "local_close_qty", new BigDecimal("1.25")));
        when(orderMapper.selectOne(any())).thenReturn(order);
        when(positionMapper.selectOne(any())).thenReturn(flatPosition);
        when(roundMapper.reconcileFlatPositionLeg(eq(1L), eq("LONG"), eq(101L), eq(201L),
            eq("open-long-key"), eq("open-long-client"), eq(4), any())).thenReturn(1);

        assertTrue(service.reconcileConfirmedFlatOpenPosition(1L, "LONG", 4, List.of()));

        assertEquals(101L, state.getPositionId());
        assertEquals(BigDecimal.ZERO, state.getPositionQty());
        assertEquals(new BigDecimal("1.25"), state.getInitialPositionQty());
        assertEquals(new BigDecimal("100"), state.getEntryPrice());
        verify(stateService).markClosedAwaitingProtectionCleanup(state);
        verify(roundMapper).reconcileFlatPositionLeg(eq(1L), eq("LONG"), eq(101L), eq(201L),
            eq("open-long-key"), eq("open-long-client"), eq(4), any());
        verify(hedgeStateService, never()).confirmHedgeLegOpen(any(), anyString(), anyString(), anyString(),
            anyLong(), anyLong(), any(), any());
    }

    @Test
    void keepsOpenPendingLegWhenAccountSnapshotStillContainsItsDirection() {
        var round = round();
        when(roundMapper.findByIdForUpdate(1L)).thenReturn(round);
        var liveLong = new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE,
            new BigDecimal("100"), null, null, null, null, null, null, null);

        assertFalse(service.reconcileConfirmedFlatOpenPosition(1L, "LONG", 4, List.of(liveLong)));

        verifyNoInteractions(stateService, allocationMapper, orderMapper, positionMapper);
        verify(roundMapper, never()).reconcileFlatPositionLeg(anyLong(), anyString(), anyLong(), anyLong(),
            anyString(), anyString(), anyInt(), any());
    }

    @Test
    void refusesToInitializeFirstTakeProfitWithoutMarketQuantityStep() {
        var round = round();
        when(roundMapper.selectById(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state("LONG", 101L, "cycle-long"));
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L))
            .thenReturn(List.of(allocation("LONG", "cycle-long", 201L)));
        when(symbolMapper.selectOne(any())).thenReturn(null);

        assertThrows(QuantStrategyHedgePositionLinkService.PositionLinkConflictException.class,
            () -> service.attachConfirmedPosition(1L, "LONG", 4));
        verify(stateService, never()).save(any());
        verify(hedgeStateService, never()).confirmHedgeLegOpen(any(), anyString(), anyString(), anyString(),
            anyLong(), anyLong(), any(), any());
        verify(roundMapper, never()).attachLongPosition(anyLong(), anyLong(), anyLong(), anyInt(), any());
    }

    @Test
    void waitsForAccountPositionSnapshotInsteadOfBindingAnUnverifiedPositionId() {
        var round = round();
        var state = state("LONG", null, "cycle-long");
        state.setStatus("OPEN_PENDING");
        state.setPendingAction("OPEN");
        state.setPendingIdempotencyKey("open-long-key");
        state.setPendingClientOrderId("open-long-client");
        when(roundMapper.selectById(1L)).thenReturn(round);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(state);
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L))
            .thenReturn(List.of(allocation("LONG", "cycle-long", 201L)));
        when(positionMapper.selectOne(any())).thenReturn(null);

        assertThrows(QuantStrategyHedgePositionLinkService.PositionLinkConflictException.class,
            () -> service.attachConfirmedPosition(1L, "LONG", 4));
        verify(hedgeStateService, never()).confirmHedgeLegOpen(any(), anyString(), anyString(), anyString(),
            anyLong(), anyLong(), any(), any());
        verify(roundMapper, never()).attachLongPosition(anyLong(), anyLong(), anyLong(), anyInt(), any());
    }

    @Test
    void reconcilesAnUnlinkedOpenLegAsClosedOnlyAfterFullAccountSnapshotAndExactOpenFillMatch() {
        var round = round();
        round.setVersion(4);
        when(roundMapper.findByIdForUpdate(1L)).thenReturn(round);
        var pending = state("LONG", null, "cycle-long");
        pending.setId(301L);
        pending.setVersion(7);
        pending.setStatus("OPEN_PENDING");
        pending.setPositionId(null);
        pending.setPendingAction("OPEN");
        pending.setPendingIdempotencyKey("open-long-key");
        pending.setPendingClientOrderId("open-long-client");
        pending.setPendingOrderId(201L);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(pending);
        var openOrder = order("1.25");
        openOrder.setClientOrderId("open-long-client");
        openOrder.setExchangeOrderId(201L);
        openOrder.setAveragePrice(new BigDecimal("100"));
        when(orderMapper.selectOne(any())).thenReturn(openOrder);
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L))
            .thenReturn(List.of(allocation("LONG", "cycle-long", 201L)));
        when(allocationMapper.summarizeHedgePositionCycleFills(
            3L, 10L, 2L, "BTCUSDT", "LONG", "cycle-long"))
            .thenReturn(Map.of("invalid_role_count", 0L,
                "open_qty", new BigDecimal("1.25"),
                "close_qty", new BigDecimal("1.25"),
                "local_close_qty", new BigDecimal("1.25")));
        var flatPosition = position("LONG", 101L);
        flatPosition.setQuantity(BigDecimal.ZERO);
        when(positionMapper.selectOne(any())).thenReturn(flatPosition);
        when(roundMapper.reconcileFlatPositionLeg(eq(1L), eq("LONG"), eq(101L), eq(201L),
            eq("open-long-key"), eq("open-long-client"), eq(4), any())).thenReturn(1);

        assertTrue(service.reconcileConfirmedFlatOpenPosition(1L, "LONG", 4, List.of()));

        assertEquals(101L, pending.getPositionId());
        assertEquals(BigDecimal.ZERO, pending.getPositionQty());
        assertEquals(new BigDecimal("1.25"), pending.getInitialPositionQty());
        assertNull(pending.getPendingAction());
        assertNull(pending.getPendingIdempotencyKey());
        verify(stateService).markClosedAwaitingProtectionCleanup(pending);
        verify(roundMapper).reconcileFlatPositionLeg(eq(1L), eq("LONG"), eq(101L), eq(201L),
            eq("open-long-key"), eq("open-long-client"), eq(4), any());
    }

    @Test
    void doesNotCloseAnUnlinkedOpenLegUntilItsEntireCloseQuantityIsAttributed() {
        var round = round();
        round.setVersion(4);
        when(roundMapper.findByIdForUpdate(1L)).thenReturn(round);
        var pending = state("LONG", null, "cycle-long");
        pending.setId(301L);
        pending.setVersion(7);
        pending.setStatus("OPEN_PENDING");
        pending.setPositionId(null);
        pending.setPendingAction("OPEN");
        pending.setPendingIdempotencyKey("open-long-key");
        pending.setPendingClientOrderId("open-long-client");
        pending.setPendingOrderId(201L);
        when(stateService.findByInstanceForUpdate(2L, "LONG")).thenReturn(pending);
        var openOrder = order("1.25");
        openOrder.setClientOrderId("open-long-client");
        openOrder.setExchangeOrderId(201L);
        when(orderMapper.selectOne(any())).thenReturn(openOrder);
        when(allocationMapper.findAllocationsByOrder(3L, "BTCUSDT", 201L))
            .thenReturn(List.of(allocation("LONG", "cycle-long", 201L)));
        when(allocationMapper.summarizeHedgePositionCycleFills(
            3L, 10L, 2L, "BTCUSDT", "LONG", "cycle-long"))
            .thenReturn(Map.of("invalid_role_count", 0L,
                "open_qty", new BigDecimal("1.25"),
                "close_qty", new BigDecimal("0.75"),
                "local_close_qty", new BigDecimal("0.75")));

        assertThrows(QuantStrategyHedgePositionLinkService.PositionLinkConflictException.class,
            () -> service.reconcileConfirmedFlatOpenPosition(1L, "LONG", 4, List.of()));

        assertEquals("OPEN_PENDING", pending.getStatus());
        assertNull(pending.getPositionId());
        verify(positionMapper, never()).selectOne(any());
        verify(stateService, never()).markClosedAwaitingProtectionCleanup(any());
        verify(roundMapper, never()).reconcileFlatPositionLeg(anyLong(), anyString(), anyLong(), anyLong(),
            anyString(), anyString(), anyInt(), any());
    }

    @Test
    void keepsAnUnlinkedOpenLegWhenTheExchangeSnapshotStillShowsItsPosition() {
        var round = round();
        when(roundMapper.findByIdForUpdate(1L)).thenReturn(round);
        var exchangePosition = new org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot(
            "BTCUSDT", "LONG", BigDecimal.ONE, new BigDecimal("100"), new BigDecimal("100"),
            BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null);

        assertFalse(service.reconcileConfirmedFlatOpenPosition(1L, "LONG", 4, List.of(exchangePosition)));

        verify(stateService, never()).findByInstanceForUpdate(anyLong(), anyString());
        verify(positionMapper, never()).selectOne(any());
        verify(roundMapper, never()).reconcileFlatPositionLeg(anyLong(), anyString(), anyLong(), anyLong(),
            anyString(), anyString(), anyInt(), any());
    }

    @Test
    void rejectsDuplicateRowsForTheTargetLegEvenWhenOneRowIsNonZero() {
        var round = round();
        when(roundMapper.findByIdForUpdate(1L)).thenReturn(round);
        var first = new org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot(
            "BTCUSDT", "LONG", BigDecimal.ONE, new BigDecimal("100"), new BigDecimal("100"),
            BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null);
        var duplicate = new org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot(
            "BTCUSDT", "LONG", BigDecimal.ZERO, new BigDecimal("100"), new BigDecimal("100"),
            BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 10, null, null);

        assertThrows(IllegalStateException.class,
            () -> service.reconcileConfirmedFlatOpenPosition(1L, "LONG", 4, List.of(first, duplicate)));

        verify(stateService, never()).findByInstanceForUpdate(anyLong(), anyString());
        verify(roundMapper, never()).reconcileFlatPositionLeg(anyLong(), anyString(), anyLong(), anyLong(),
            anyString(), anyString(), anyInt(), any());
    }

    @Test
    void rejectsAnUnlinkedOpenLegWhenTheSnapshotIsNotInHedgeMode() {
        var round = round();
        when(roundMapper.findByIdForUpdate(1L)).thenReturn(round);
        var oneWayPosition = new org.dromara.quant.exchange.ExchangeGateway.PositionSnapshot(
            "BTCUSDT", "BOTH", BigDecimal.ONE, new BigDecimal("100"), new BigDecimal("100"),
            BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, 10, null, null);

        assertThrows(IllegalStateException.class,
            () -> service.reconcileConfirmedFlatOpenPosition(1L, "LONG", 4, List.of(oneWayPosition)));

        verify(stateService, never()).findByInstanceForUpdate(anyLong(), anyString());
        verify(roundMapper, never()).reconcileFlatPositionLeg(anyLong(), anyString(), anyLong(), anyLong(),
            anyString(), anyString(), anyInt(), any());
    }

    private QuantPosition position(String side, Long id) {
        var position = new QuantPosition();
        position.setId(id);
        position.setCredentialId(3L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide(side);
        position.setQuantity(new BigDecimal("1.25"));
        position.setEntryPrice(new BigDecimal("100"));
        return position;
    }

    private QuantOrder order(String executedQuantity) {
        var order = new QuantOrder();
        order.setCredentialId(3L);
        order.setStrategyId(10L);
        order.setStrategyInstanceId(2L);
        order.setSymbol("BTCUSDT");
        order.setExchangeOrderId(201L);
        order.setClientOrderId("open-long-client");
        order.setStatus("FILLED");
        order.setExecutedQuantity(new BigDecimal(executedQuantity));
        order.setAveragePrice(new BigDecimal("100"));
        return order;
    }

    private QuantStrategyHedgeRound round() {
        var round = new QuantStrategyHedgeRound();
        round.setId(1L);
        round.setStrategyId(10L);
        round.setInstanceId(2L);
        round.setCredentialId(3L);
        round.setSymbol("BTCUSDT");
        round.setLongLegStatus("OPEN");
        round.setLongOrderId(201L);
        round.setLongIdempotencyKey("open-long-key");
        round.setLongClientOrderId("open-long-client");
        round.setVersion(4);
        return round;
    }

    private QuantStrategyPositionState state(String leg, Long positionId, String cycleKey) {
        var state = new QuantStrategyPositionState();
        state.setInstanceId(2L);
        state.setLegKey(leg);
        state.setPositionId(positionId);
        state.setPositionCycleKey(cycleKey);
        state.setStatus("OPEN");
        state.setDirection(leg);
        state.setPositionQty(new BigDecimal("1.25"));
        state.setEntryPrice(new BigDecimal("100"));
        return state;
    }

    private Map<String, Object> allocation(String leg, String cycleKey, Long orderId) {
        return Map.of(
            "credential_id", 3L,
            "symbol", "BTCUSDT",
            "exchange_order_id", orderId,
            "strategy_id", 10L,
            "strategy_instance_id", 2L,
            "position_side", leg,
            "fill_role", "OPEN",
            "position_cycle_key", cycleKey,
            "allocated_qty", new BigDecimal("1.25"));
    }
}
