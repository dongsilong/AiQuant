package org.dromara.quant.protection;

import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.execution.LiveOrderDispatcher;
import org.dromara.quant.execution.TradeExecutionApplicationService;
import org.dromara.quant.position.domain.QuantPosition;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.protection.domain.QuantProtectionOrder;
import org.dromara.quant.protection.mapper.QuantProtectionOrderMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.Objects;
import java.util.UUID;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@org.junit.jupiter.api.Tag("dev")
class ProtectionOrderServiceTest {

    @Test
    void retiredNativeCandidateMapsOriginalCreationTime() throws Exception {
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(new DriverManagerDataSource("jdbc:h2:mem:retiredNativeMapping", "sa", ""));
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        factory.setConfiguration(configuration);
        factory.setMapperLocations(new org.springframework.core.io.ClassPathResource("mapper/quant/QuantProtectionOrderMapper.xml"));
        var mapped = Objects.requireNonNull(factory.getObject()).getConfiguration().getMappedStatement(
            "org.dromara.quant.protection.mapper.QuantProtectionOrderMapper.findRetiredNativeWholeLegStops").getResultMaps().getFirst();
        assertEquals(Boolean.TRUE, mapped.getAutoMapping());
        assertTrue(mapped.getResultMappings().stream().anyMatch(field -> "created_at_epoch_ms".equals(field.getColumn())
            && "createdAtEpochMillis".equals(field.getProperty())));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(longs={100L, 2500L, -5000L})
    void rejectionDecisionUsesOnlyFreshCachedMarkAndNeverRequestsRest(long age) {
        var hub = mock(org.dromara.quant.market.MarketStreamHub.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "marketStreamHub", hub);
        var observed = java.time.Instant.now().minusMillis(age);
        when(gateway.cachedExchangeTimeOffsetMillis("TESTNET")).thenReturn(0L);
        when(hub.protectionPriceAt(eq("TESTNET"), eq("BTCUSDT"), any())).thenReturn(
            new org.dromara.quant.market.MarketStreamHub.ProtectionPriceSnapshot(new BigDecimal("104"), observed, new BigDecimal("80"), observed));
        var facts = service.recentCloseDecisionMark("TESTNET", "BTCUSDT");
        if (age == 100L) { assertNotNull(facts); assertEquals(new BigDecimal("104"), facts.price()); assertEquals(observed, facts.observedAt()); }
        else assertNull(facts);
        verify(gateway, never()).queryMarkPriceForProtection(anyString(), anyString());
        verify(gateway, never()).exchangeTimeOffsetMillis(anyString());
        when(gateway.cachedExchangeTimeOffsetMillis("TESTNET")).thenReturn(null);
        assertNull(service.recentCloseDecisionMark("TESTNET", "BTCUSDT"));
        verify(hub, times(1)).protectionPriceAt(eq("TESTNET"), eq("BTCUSDT"), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"SELL,99,0,true", "BUY,101,0,true", "SELL,101,0,false", "SELL,99,2500,false",
        "SELL,99,-500,false"})
    void hardStopPreflightRequiresFreshMarkCrossingInTheCorrectDirection(String side, String mark, long ageMs, boolean crossed) {
        var request = new ExchangeGateway.ProtectionOrderRequest(
            new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET"), "BTCUSDT", side,
            "BUY".equals(side) ? "SHORT" : "LONG", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("100"), "id", true, "MARK_PRICE");
        var observed = java.time.Instant.now().minusMillis(ageMs);
        when(gateway.queryMarkPriceForProtection("TESTNET", "BTCUSDT")).thenReturn(new ExchangeGateway.PriceSnapshot(
            "BTCUSDT", new BigDecimal("123"), new BigDecimal(mark), observed));
        if (crossed) {
            var failure = assertThrows(ProtectionOrderService.HardStopAlreadyCrossedException.class,
                () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "verifyHardStopNotAlreadyCrossed", request));
            assertEquals(new BigDecimal(mark), failure.mark()); assertEquals(observed, failure.observedAt());
        } else {
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "verifyHardStopNotAlreadyCrossed", request));
        }
        verify(gateway, never()).placeProtectionOrder(any());
    }
    private final ExchangeGateway gateway = mock(ExchangeGateway.class);
    private final QuantProtectionOrderMapper mapper = mock(QuantProtectionOrderMapper.class);
    private final TradeExecutionApplicationService execution = mock(TradeExecutionApplicationService.class);
    private final QuantPositionMapper positionMapper = mock(QuantPositionMapper.class);
    private final ProtectionOrderService service = new ProtectionOrderService(gateway, mapper, execution);
    private final LiveOrderDispatcher dispatcher = mock(LiveOrderDispatcher.class);
    private final QuantPosition position = new QuantPosition();
    private final QuantCredential credential = new QuantCredential();

    @BeforeEach
    void setup() {
        service.setLiveOrderDispatcher(dispatcher);
        service.setQuantPositionMapper(positionMapper);
        service.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));
        // Preserve the gateway interface default for legacy fixtures; priority tests override and verify the exact call.
        doCallRealMethod().when(gateway).queryOrderForProtection(any(), any(), any(), any());
        when(dispatcher.begin(any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.<Long>nullable(Long.class),
            org.mockito.ArgumentMatchers.<Long>nullable(Long.class))).thenAnswer(call -> new LiveOrderDispatcher.Ticket(call.getArgument(0), call.getArgument(1),
            call.getArgument(2)));
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(),
            "test"), QuantProtectionOrder.class);
        position.setId(10L);
        position.setSymbol("BTCUSDT");
        position.setPositionSide("LONG");
        position.setEntryPrice(new BigDecimal("100"));
        position.setQuantity(BigDecimal.ONE);
        position.setMargin(new BigDecimal("10"));
        position.setLeverage(10);
        credential.setId(1L);
        var symbol = new org.dromara.quant.market.domain.QuantSymbol();
        when(execution.requireSymbol("BTCUSDT")).thenReturn(symbol);
        when(execution.symbolRule(symbol)).thenReturn(new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"), new BigDecimal("0.001"), new BigDecimal("0" +
            ".001"), BigDecimal.ONE, "TRADING"));
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE"));
        when(gateway.queryTradingRuleForProtection(any(), any())).thenReturn(new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"), new BigDecimal("0.001"),
            new BigDecimal("0.001"), BigDecimal.ONE, "TRADING"));
        when(gateway.queryPositionModeForProtection(any())).thenReturn(new ExchangeGateway.PositionMode(false));
        doAnswer(invocation -> {
            invocation.<QuantProtectionOrder>getArgument(0).setId(8L);
            return 1;
        }).when(mapper).insert(any(QuantProtectionOrder.class));
        when(mapper.updateById(any(QuantProtectionOrder.class))).thenReturn(1);
        when(mapper.update(any(QuantProtectionOrder.class), any())).thenReturn(1);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"absent","retained-hard-stop","retained-active-list-no-executed-quantity","retained-exact-missing","retained-exact-triggered","retained-exact-partial","retained-exact-conflict","retained-exact-unknown-quantity","retained-list-positive-executed","working-tp","unknown","busy-target","active-other","ordinary","partial","live","wrong-owner","wrong-order-owner","multiple-owners","paired-cancel","active-create"})
    void independentFirstProfitProofNeverCancelsOrAcceptsACompetingOrder(String scenario) {
        var targetCoordinator=mock(ProtectionTargetCoordinator.class);
        var scopedService=new ProtectionOrderService(gateway,mapper,execution,targetCoordinator);
        scopedService.setLiveOrderDispatcher(dispatcher);
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test","test","HMAC",
            "live".equals(scenario)?"LIVE":"TESTNET"));
        position.setCredentialId(1L);position.setProtectionCycleKey("independent-cycle");
        var local=scopedStop("HARD_STOP","95");local.setPositionCycleKey("independent-cycle");local.setPositionId(10L);
        local.setCredentialId(1L);local.setSymbol("BTCUSDT");local.setPositionSide("LONG");local.setQuantity(BigDecimal.ONE);
        local.setStrategyInstanceId("wrong-order-owner".equals(scenario)?8L:7L);local.setStrategyId(9L);
        var owner=java.util.Map.<String,Object>of("instance_id","wrong-owner".equals(scenario)?8L:7L,"strategy_id",9L);
        when(mapper.cycleOwners(1L,10L,"independent-cycle","BTCUSDT","LONG")).thenReturn(
            "multiple-owners".equals(scenario)?List.of(owner,owner):List.of(owner));
        local.setWorkingType("MARK_PRICE");local.setClosePosition(true);local.setExecutedQuantity(BigDecimal.ZERO);
        local.setStatus("NOT_SENT");local.setExchangeOrderId(null);
        List<QuantProtectionOrder> records=List.of(local);
        if ("paired-cancel".equals(scenario) || "active-create".equals(scenario)) {
            var competing = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "key",
                "paired-cancel".equals(scenario) ? "PROTECT_CANCEL" : "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", null);
            when(dispatcher.activeProtectionDispatches(1L, "BTCUSDT")).thenReturn(List.of(competing));
        }
        List<ExchangeGateway.ProtectionOrderSnapshot> active=List.of();
        if (scenario.startsWith("retained-") || "working-tp".equals(scenario) || "active-other".equals(scenario)) {
            local.setStatus("WORKING");local.setExchangeOrderId(55L);
            if ("working-tp".equals(scenario)) local.setProtectionType("FIRST_TP");
            var listRow = nativeStepSnapshot(local.getClientOrderId(),"active-other".equals(scenario)?56L:55L,local.getStopPrice(),"NEW");
            if (scenario.startsWith("retained-") && !"retained-hard-stop".equals(scenario)) {
                // Match the production currentAllAlgoOpenOrders adapter: it deliberately lacks executed quantity and child facts.
                listRow = new ExchangeGateway.ProtectionOrderSnapshot(listRow.symbol(),listRow.algoId(),listRow.clientAlgoId(),listRow.status(),
                    listRow.side(),listRow.positionSide(),listRow.type(),listRow.quantity(),listRow.triggerPrice(),listRow.updateTime(),
                    "retained-list-positive-executed".equals(scenario)?new BigDecimal("0.1"):null,
                    listRow.reduceOnly(),listRow.closePosition(),null,null,listRow.createTime(),null,listRow.workingType());
            }
            active=List.of(listRow);
            var exact = nativeStepSnapshot(local.getClientOrderId(),"retained-exact-conflict".equals(scenario)?56L:55L,local.getStopPrice(),"NEW");
            if ("retained-exact-missing".equals(scenario)) exact=null;
            else if ("retained-exact-triggered".equals(scenario) || "retained-exact-partial".equals(scenario) || "retained-exact-unknown-quantity".equals(scenario)) {
                exact = new ExchangeGateway.ProtectionOrderSnapshot(exact.symbol(),exact.algoId(),exact.clientAlgoId(),exact.status(),exact.side(),
                    exact.positionSide(),exact.type(),exact.quantity(),exact.triggerPrice(),exact.updateTime(),
                    "retained-exact-unknown-quantity".equals(scenario)?null:"retained-exact-partial".equals(scenario)?new BigDecimal("0.1"):BigDecimal.ZERO,
                    exact.reduceOnly(),exact.closePosition(),"retained-exact-triggered".equals(scenario)?999L:null,null,exact.createTime(),
                    "retained-exact-triggered".equals(scenario)?Instant.now():null,exact.workingType());
            }
            when(gateway.queryProtectionOrder(any(),eq(55L),eq(local.getClientOrderId()),eq("BTCUSDT"),nullable(Long.class))).thenReturn(exact);
        }
        if ("unknown".equals(scenario)) local.setStatus("UNKNOWN");
        if ("partial".equals(scenario)) local.setExecutedQuantity(new BigDecimal("0.5"));
        when(mapper.selectList(any())).thenReturn(records);
        when(gateway.queryProtectionOrders(any(),eq("BTCUSDT"))).thenReturn(active);
        when(gateway.queryOrders(any(),eq("BTCUSDT"))).thenReturn("ordinary".equals(scenario)?null:List.of());
        when(targetCoordinator.idleForIndependentFirstProfit(eq(1L),eq(10L),eq("independent-cycle"),eq("LONG"),nullable(Long.class)))
            .thenReturn(!"busy-target".equals(scenario));
        boolean eligible=scopedService.provesIndependentFirstProfitSafe(1L,7L,10L,"independent-cycle","BTCUSDT","LONG",BigDecimal.ONE);
        assertEquals(java.util.Set.of("absent","retained-hard-stop","retained-active-list-no-executed-quantity").contains(scenario),eligible);
        verify(gateway,never()).cancelProtectionOrder(any());
        verify(gateway,never()).placeProtectionOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"LONG","SHORT"})
    void nativeHardStopOwnerGateDoesNotSendOrLeaveUnknownTicket(String leg) {
        var testnet = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        when(execution.requireExchangeCredential(1L)).thenReturn(testnet);
        when(gateway.queryPositionModeForProtection(any())).thenReturn(new ExchangeGateway.PositionMode(true));
        position.setCredentialId(1L); position.setPositionSide(leg);
        position.setProtectionPolicyVersion(3); position.setProtectionCycleKey("native-cycle");
        position.setNativeWholeLegHardStop(true); position.setQuantity(new BigDecimal("2"));
        when(mapper.countOpenWholeLegHardStopOwner(8L)).thenReturn(0);

        assertThrows(ProtectionOrderService.WholeLegHardStopOwnerNotVerifiedException.class,
            () -> service.ensureMarginHardStop(1L,position,new BigDecimal("0.03"),true));

        verify(gateway,never()).placeProtectionOrder(any());
        verify(gateway,never()).cancelProtectionOrder(any());
        verify(dispatcher).notSent(any());
        verify(dispatcher,never()).unknown(any());
        verify(mapper).updateById(argThat((QuantProtectionOrder row) -> "NOT_SENT".equals(row.getStatus()) && row.getExchangeOrderId()==null));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"LONG","SHORT"})
    void nativeHardStopIsCreatedOnceAndReusedAfterVerifiedHalfReduction(String leg) {
        var testnet = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        when(execution.requireExchangeCredential(1L)).thenReturn(testnet);
        when(gateway.queryPositionModeForProtection(any())).thenReturn(new ExchangeGateway.PositionMode(true));
        position.setCredentialId(1L); position.setPositionSide(leg);
        position.setProtectionPolicyVersion(3); position.setProtectionCycleKey("native-cycle");
        position.setNativeWholeLegHardStop(true); position.setQuantity(new BigDecimal("2"));
        when(mapper.countOpenWholeLegHardStopOwner(8L)).thenReturn(1);
        when(mapper.ownerPlugin(8L)).thenReturn("dual_hedge_slope");
        var submitted = new java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest>();
        var persisted = new java.util.concurrent.atomic.AtomicReference<QuantProtectionOrder>();
        var created = Instant.now().minusSeconds(20);
        when(mapper.insert(any(QuantProtectionOrder.class))).thenAnswer(call -> {
            var row = call.<QuantProtectionOrder>getArgument(0); row.setId(8L); persisted.set(row); return 1;
        });
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            var request = call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0);
            submitted.set(request);
            assertTrue(request.closePosition()); assertNull(request.quantity());
            assertEquals(leg,request.positionSide());
            assertEquals("LONG".equals(leg) ? "SELL" : "BUY",request.side());
            return new ExchangeGateway.ProtectionOrderResult(55L,request.clientOrderId(),"NEW");
        });
        when(gateway.queryProtectionOrder(any(),any(),any(),any(),any())).thenAnswer(call -> {
            var request = submitted.get();
            return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT",55L,request.clientOrderId(),"NEW",
                request.side(),leg,"STOP_MARKET",BigDecimal.ZERO,request.stopPrice(),Instant.now(),
                BigDecimal.ZERO,false,true,null,null,created,null,"MARK_PRICE");
        });
        var first=service.ensureMarginHardStop(1L,position,new BigDecimal("0.03"),true);
        assertTrue(first.getClosePosition()); assertEquals(0,new BigDecimal("2").compareTo(first.getQuantity()));
        assertEquals(55L,first.getExchangeOrderId()); assertEquals("WORKING",first.getStatus());
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call,List.of(persisted.get())));
        when(mapper.verifiedPriorNativeReduction(any(),any(),any())).thenReturn(BigDecimal.ONE);
        position.setQuantity(BigDecimal.ONE);
        var reused=service.ensureMarginHardStop(1L,position,new BigDecimal("0.03"),true);
        assertSame(first,reused); assertEquals(0,new BigDecimal("2").compareTo(reused.getQuantity()));
        verify(gateway,times(1)).placeProtectionOrder(any());
        verify(gateway,never()).cancelProtectionOrder(any());
        when(mapper.verifiedPriorNativeReduction(any(),any(),any())).thenReturn(BigDecimal.ZERO);
        var missingReduction = assertThrows(IllegalStateException.class, () -> service.ensureMarginHardStop(1L,position,new BigDecimal("0.03"),true));
        assertTrue(missingReduction.getMessage().contains("closePosition=true/true"));
        assertFalse(service.isSingleHardStopWorking(1L, position));
        when(mapper.verifiedPriorNativeReduction(any(), any(), any())).thenReturn(BigDecimal.ONE);
        assertTrue(service.isSingleHardStopWorking(1L, position));
        String cycle = position.getProtectionCycleKey();
        position.setProtectionCycleKey("other-cycle");
        assertFalse(service.isSingleHardStopWorking(1L, position));
        position.setProtectionCycleKey(cycle);
        when(mapper.countOpenWholeLegHardStopOwner(any())).thenReturn(2);
        assertFalse(service.isSingleHardStopWorking(1L, position));
        verify(gateway,times(1)).placeProtectionOrder(any());
        verify(gateway,never()).cancelProtectionOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"missing-owner","LIVE","wrong-mode"})
    void nativePlacementFailsBeforeDispatchWhenOwnershipOrModeIsWrong(String scenario) {
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test","test","HMAC",
            "LIVE".equals(scenario) ? "LIVE" : "TESTNET"));
        when(gateway.queryPositionModeForProtection(any())).thenReturn(new ExchangeGateway.PositionMode(!"wrong-mode".equals(scenario)));
        position.setCredentialId(1L);position.setProtectionPolicyVersion(3);
        position.setProtectionCycleKey("native-cycle");position.setNativeWholeLegHardStop(true);
        assertThrows(RuntimeException.class, () -> service.ensureMarginHardStop(1L,position,new BigDecimal("0.03"),true));
        verify(gateway,never()).placeProtectionOrder(any());
        verify(gateway,never()).cancelProtectionOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"1,true","0,false","0.9,false"})
    void nativeTriggerRequiresExactAllocatedFirstProfitBeforeTerminalChild(String prior, boolean accepted) {
        var local = order(); local.setCredentialId(1L);local.setPositionId(10L);local.setStrategyId(2L);
        local.setStrategyInstanceId(3L);local.setPositionCycleKey("native-cycle");local.setClosePosition(true);
        local.setProtectionType("HARD_STOP");local.setOrderType("STOP_MARKET");local.setWorkingType("MARK_PRICE");
        local.setPositionSide("LONG");local.setStopPrice(new BigDecimal("99"));local.setQuantity(new BigDecimal("2"));local.setExchangeOrderId(55L);
        var created=Instant.parse("2026-12-24T01:00:00Z");var trigger=created.plusSeconds(10);var childTime=trigger.plusMillis(1);
        var actual=new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT",55L,local.getClientOrderId(),"FINISHED","SELL","LONG",
            "STOP_MARKET",BigDecimal.ZERO,local.getStopPrice(),childTime,BigDecimal.ONE,false,true,777L,new BigDecimal("98"),created,trigger,"MARK_PRICE");
        var child=new ExchangeGateway.OrderSnapshot("BTCUSDT",777L,"child","SELL","MARKET","FILLED",BigDecimal.ZERO,
            BigDecimal.ONE,BigDecimal.ONE,childTime,new BigDecimal("98"),"LONG",false,childTime,true);
        when(mapper.verifiedPriorNativeReduction(eq(local),any(),any())).thenReturn(new BigDecimal(prior));
        when(gateway.queryOrder(any(),eq("BTCUSDT"),eq(777L),isNull())).thenReturn(child);
        var journal=mock(ProtectionOrderJournalService.class);org.springframework.test.util.ReflectionTestUtils.setField(service,"protectionJournal",journal);
        var credential=new ExchangeGateway.Credential("test","test","HMAC","TESTNET");
        if (accepted) {
            when(journal.bindChild(credential,local,actual,child,BigDecimal.ONE)).thenReturn(true);
            assertEquals(55L,org.springframework.test.util.ReflectionTestUtils.<Long>invokeMethod(service,"persistVerifiedTriggeredProtection",1L,local,credential,actual));
            verify(journal).bindChild(credential,local,actual,child,BigDecimal.ONE);
            assertEquals("FINISHED",local.getStatus());assertEquals(BigDecimal.ONE,local.getExecutedQuantity());
        } else {
            assertThrows(IllegalStateException.class, () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"persistVerifiedTriggeredProtection",1L,local,credential,actual));
            verify(journal,never()).bindChild(any(),any(),any(),any(),any());
        }
        verify(gateway,never()).placeProtectionOrder(any());verify(gateway,never()).cancelProtectionOrder(any());
    }

    @Test
    void restartRecoversExactNativeStopFromPersistedOriginalArmWithoutResending() {
        var credential=new ExchangeGateway.Credential("test","test","HMAC","TESTNET");
        when(execution.requireExchangeCredential(1L)).thenReturn(credential);
        var local=order();local.setCredentialId(1L);local.setPositionId(10L);local.setStrategyId(2L);local.setStrategyInstanceId(3L);
        local.setPositionCycleKey("native-cycle");local.setClosePosition(true);local.setProtectionType("HARD_STOP");local.setWorkingType("MARK_PRICE");
        local.setPositionSide("LONG");local.setOrderType("STOP_MARKET");local.setStopPrice(new BigDecimal("99"));local.setQuantity(new BigDecimal("2"));
        local.setExchangeOrderId(55L);local.setStatus("WORKING");
        position.setCredentialId(1L);position.setQuantity(BigDecimal.ZERO);position.setProtectionCycleKey("native-cycle");
        var created=Instant.parse("2026-12-24T01:00:00Z");var trigger=created.plusSeconds(10);var childTime=trigger.plusMillis(1);
        var actual=new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT",55L,local.getClientOrderId(),"FINISHED","SELL","LONG",
            "STOP_MARKET",BigDecimal.ZERO,local.getStopPrice(),childTime,BigDecimal.ONE,false,true,777L,new BigDecimal("98"),created,trigger,"MARK_PRICE");
        var child=new ExchangeGateway.OrderSnapshot("BTCUSDT",777L,"child","SELL","MARKET","FILLED",BigDecimal.ZERO,
            BigDecimal.ONE,BigDecimal.ONE,childTime,new BigDecimal("98"),"LONG",false,childTime,true);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(mapper.verifiedPriorNativeReduction(eq(local),any(),any())).thenReturn(BigDecimal.ONE);
        when(gateway.queryProtectionOrder(any(),eq(55L),eq(local.getClientOrderId()),eq("BTCUSDT"),any())).thenReturn(actual);
        when(gateway.queryOrder(any(),eq("BTCUSDT"),eq(777L),isNull())).thenReturn(child);
        var journal=mock(ProtectionOrderJournalService.class);org.springframework.test.util.ReflectionTestUtils.setField(service,"protectionJournal",journal);
        var cutoff=java.time.LocalDateTime.ofInstant(created.plusSeconds(5),java.time.ZoneOffset.UTC);
        var verified=new ProtectionOrderJournalService.ConfirmedProtectionFill(BigDecimal.ONE,new BigDecimal("98"),trigger,List.of(777L));
        when(journal.confirmedFillSince(1L,10L,"native-cycle","BTCUSDT","LONG",cutoff,BigDecimal.ONE)).thenReturn(null,verified);
        when(journal.bindChild(credential,local,actual,child,BigDecimal.ONE)).thenReturn(true);
        assertEquals(verified,service.recoverConfirmedFillSince(1L,position,cutoff,BigDecimal.ONE));
        assertEquals("FINISHED",local.getStatus());assertEquals(BigDecimal.ONE,local.getExecutedQuantity());
        assertEquals(0,new BigDecimal("2").compareTo(local.getQuantity()));
        verify(gateway,never()).placeProtectionOrder(any());verify(gateway,never()).cancelProtectionOrder(any());
    }

    @Test
    void roundedNativeHedgeFirstTakeProfitRejectsWrongMarketStepOrMissingChildProof() {
        var testnet = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        when(execution.requireExchangeCredential(1L)).thenReturn(testnet);
        position.setCredentialId(1L);
        position.setProtectionCycleKey("exact-cycle");
        position.setQuantity(new BigDecimal("21033"));
        var opened = java.time.LocalDateTime.of(2026, 12, 21, 20, 50);
        var journal = mock(ProtectionOrderJournalService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "protectionJournal", journal);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "tradingRuleCache", null);
        when(gateway.queryTradingRule(testnet, "BTCUSDT")).thenReturn(
            new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 3, new BigDecimal("0.01"), new BigDecimal("0.001"),
                new BigDecimal("0.001"), BigDecimal.ONE, "TRADING"));
        assertFalse(service.provesRoundedNativeHedgeFirstTakeProfit(1L, position, opened, new BigDecimal("42065"),
            new BigDecimal("21032.5"), new BigDecimal("21032")));
        verifyNoInteractions(journal);

        when(gateway.queryTradingRule(testnet, "BTCUSDT")).thenReturn(
            new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, "TRADING"));
        assertFalse(service.provesRoundedNativeHedgeFirstTakeProfit(1L, position, opened, new BigDecimal("42065"),
            new BigDecimal("21032.5"), new BigDecimal("21032")));
        verify(journal).confirmedFillSince(1L, 10L, "exact-cycle", "BTCUSDT", "LONG", opened, new BigDecimal("21032"));
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void legacyProtectionOwnershipMapperRequiresExactCycleAndCredential() throws Exception {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:protection_mapper_" + UUID.randomUUID()
            + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(new org.apache.ibatis.session.Configuration());
        factory.setMapperLocations(new org.springframework.core.io.ClassPathResource("mapper/quant/QuantProtectionOrderMapper.xml"));
        var configuration = Objects.requireNonNull(factory.getObject()).getConfiguration();
        var sql = configuration.getMappedStatement(
            "org.dromara.quant.protection.mapper.QuantProtectionOrderMapper.countUnresolvedLegacyOrdersForInstances")
            .getBoundSql(java.util.Map.of("statuses", List.of("NEW"), "instanceIds", java.util.Set.of(10L))).getSql()
            .replaceAll("\\s+", " ");

        assertTrue(sql.contains("s.position_id=p.position_id"));
        assertTrue(sql.contains("s.position_cycle_key=p.position_cycle_key"));
        assertTrue(sql.contains("s.direction=p.position_side"));
        assertTrue(sql.contains("i.credential_id=p.credential_id"));
        assertTrue(sql.contains("p.strategy_instance_id IN"));
        assertTrue(sql.contains("p.strategy_id IN"));
        assertTrue(sql.contains("p.strategy_id IN"));
        assertTrue(sql.contains("EXISTS"));
        assertTrue(sql.contains("s.instance_id IN"));

        var unattributedSql = configuration.getMappedStatement(
            "org.dromara.quant.protection.mapper.QuantProtectionOrderMapper.countUnattributedLegacyOrdersForInstances")
            .getBoundSql(java.util.Map.of("statuses", List.of("NEW"), "instanceIds", java.util.Set.of(10L))).getSql()
            .replaceAll("\\s+", " ");
        assertTrue(unattributedSql.contains("p.credential_id IN"));
        assertTrue(unattributedSql.contains("target.id IN"));
        assertTrue(unattributedSql.contains("NOT EXISTS"));
        assertTrue(unattributedSql.contains("s.position_id=p.position_id"));
        assertTrue(unattributedSql.contains("s.position_cycle_key=p.position_cycle_key"));
        assertTrue(unattributedSql.contains("s.direction=p.position_side"));
    }

    @Test
    void unresolvedProtectionOrdersAreFoundByStrategyIdWithoutInstanceIds() {
        when(mapper.selectCount(any())).thenReturn(1L);

        assertTrue(service.hasUnresolvedOrdersForStrategy(20L));

        verify(mapper).selectCount(any());
    }

    @Test
    void unresolvedUnattributedProtectionOrdersAreFoundByStrategyAccountWhenInstancesAreMissing() {
        when(mapper.selectCount(any())).thenReturn(0L);
        when(mapper.countUnattributedLegacyOrdersForStrategy(20L,
            List.of("NEW", "WORKING", "ACCEPTED", "PAPER_ACCEPTED", "CANCEL_FAILED", "PREPARED", "DISPATCHING", "PENDING", "UNKNOWN", "REJECTED", "MISSING")))
            .thenReturn(1L);

        assertTrue(service.hasUnresolvedOrdersForStrategy(20L));

        verify(mapper).countUnattributedLegacyOrdersForStrategy(20L,
            List.of("NEW", "WORKING", "ACCEPTED", "PAPER_ACCEPTED", "CANCEL_FAILED", "PREPARED", "DISPATCHING", "PENDING", "UNKNOWN", "REJECTED", "MISSING"));
    }

    @Test
    void strategyLevelLegacyProtectionQueryUsesAccountBindingsAndIgnoresOtherStrategyInstances() throws Exception {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:protection_strategy_mapper_" + UUID.randomUUID()
            + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(new org.apache.ibatis.session.Configuration());
        factory.setMapperLocations(new org.springframework.core.io.ClassPathResource("mapper/quant/QuantProtectionOrderMapper.xml"));
        var configuration = Objects.requireNonNull(factory.getObject()).getConfiguration();
        var sql = configuration.getMappedStatement(
            "org.dromara.quant.protection.mapper.QuantProtectionOrderMapper.countUnattributedLegacyOrdersForStrategy")
            .getBoundSql(java.util.Map.of("statuses", List.of("NEW"), "strategyId", 20L)).getSql()
            .replaceAll("\\s+", " ");

        assertTrue(sql.contains("p.credential_id IN"));
        assertTrue(sql.contains("FROM quant_strategy_account"));
        assertTrue(sql.contains("WHERE strategy_id=?"));
        assertTrue(sql.contains("p.strategy_instance_id IS NULL"));
        assertTrue(sql.contains("owner.strategy_id <> ?"));
    }

    @Test
    void unresolvedLegacyProtectionOrdersAreAttributedByExactPositionCycle() {
        when(mapper.selectCount(any())).thenReturn(0L);
        when(mapper.countUnresolvedLegacyOrdersForInstances(java.util.Set.of(10L),
            List.of("NEW", "WORKING", "ACCEPTED", "PAPER_ACCEPTED", "CANCEL_FAILED", "PREPARED", "DISPATCHING", "PENDING", "UNKNOWN", "REJECTED", "MISSING")))
            .thenReturn(1L);

        assertTrue(service.hasUnresolvedOrdersForInstances(java.util.Set.of(10L)));
    }

    @Test
    void unattributedLegacyProtectionOrderBlocksDeletionForSameCredential() {
        when(mapper.selectCount(any())).thenReturn(0L);
        when(mapper.countUnresolvedLegacyOrdersForInstances(anySet(), anyList())).thenReturn(0L);
        when(mapper.countUnattributedLegacyOrdersForInstances(anySet(), anyList())).thenReturn(1L);

        assertTrue(service.hasUnresolvedOrdersForInstances(java.util.Set.of(10L)));
    }

    @Test
    void noLegacyProtectionOrderDoesNotBlockDeletion() {
        when(mapper.selectCount(any())).thenReturn(0L);
        when(mapper.countUnresolvedLegacyOrdersForInstances(anySet(), anyList())).thenReturn(0L);
        when(mapper.countUnattributedLegacyOrdersForInstances(anySet(), anyList())).thenReturn(0L);

        assertFalse(service.hasUnresolvedOrdersForInstances(java.util.Set.of(10L)));
    }

    @Test
    void cancellationRaceWithTerminalPartialChildPersistsVerifiedExecution() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionCycleKey("cycle-a");
        local.setPositionSide("LONG");
        local.setProtectionType("HARD_STOP");
        local.setOrderType("STOP_MARKET");
        local.setStopPrice(new BigDecimal("99"));
        local.setQuantity(BigDecimal.ONE);
        local.setExchangeOrderId(55L);
        local.setStatus("WORKING");

        Instant algoCreatedAt = Instant.parse("2026-12-07T04:00:00Z");
        Instant triggerTime = Instant.parse("2026-12-07T04:01:00Z");
        Instant childCreatedAt = Instant.parse("2026-12-07T04:01:01Z");
        var actual = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED",
            "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), childCreatedAt,
            new BigDecimal("0.4"), true, false, 777L, new BigDecimal("98.5"), algoCreatedAt, triggerTime, "CONTRACT_PRICE");
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 777L, local.getClientOrderId(), "SELL", "MARKET", "EXPIRED",
            BigDecimal.ZERO, BigDecimal.ONE, new BigDecimal("0.4"), childCreatedAt, new BigDecimal("98.5"),
            "BOTH", true, childCreatedAt, false);
        var journal = mock(ProtectionOrderJournalService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "protectionJournal", journal);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        doThrow(new IllegalStateException("already triggered")).when(gateway).cancelProtectionOrder(any());
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(actual, actual);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(777L), isNull())).thenReturn(child, child);

        assertFalse(service.cancelActiveProtectionOrders(1L, 10L, "cycle-a", true));

        assertEquals("FINISHED", local.getStatus());
        assertEquals(0, local.getExecutedQuantity().compareTo(new BigDecimal("0.4")));
        assertEquals(triggerTime.toEpochMilli(), local.getTriggerTimeEpochMillis());
        assertEquals(0, local.getActualFillPrice().compareTo(new BigDecimal("98.5")));
        verify(journal, times(2)).bindChild(any(), eq(local), eq(actual), eq(child), any());
        verify(dispatcher).unknown(any(LiveOrderDispatcher.Ticket.class));
        verify(dispatcher, never()).acknowledged(any(LiveOrderDispatcher.Ticket.class), anyLong());
    }

    @Test
    void activeHedgeProtectionIdentityAcceptsReduceOnlyResponseFlagInHedgeMode() {
        QuantProtectionOrder local = order();
        local.setPositionSide("LONG");
        var omittedReduceOnly = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "NEW",
            "SELL", "LONG", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(),
            BigDecimal.ZERO, false, false, null, null, null, null, "CONTRACT_PRICE");
        var returnedReduceOnly = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "NEW",
            "SELL", "LONG", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(),
            BigDecimal.ZERO, true, false, null, null, null, null, "CONTRACT_PRICE");

        boolean omittedMatches = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service, "matchesProtectionIdentity", local, omittedReduceOnly);
        boolean returnedFlagMatches = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service, "matchesProtectionIdentity", local, returnedReduceOnly);

        assertTrue(omittedMatches);
        assertTrue(returnedFlagMatches);
    }

    @Test
    void activeHedgeProtectionIdentityAllowsOmittedDefaultFalseClosePosition() {
        QuantProtectionOrder local = order();
        local.setPositionSide("SHORT");
        var actual = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "NEW",
            "BUY", "SHORT", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(),
            BigDecimal.ZERO, null, null, null, null, null, null, "CONTRACT_PRICE");

        assertTrue((Boolean) org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service, "matchesProtectionIdentity", local, actual));
    }

    @Test
    void rejectsExplicitClosePositionForQuantityBasedProtection() {
        QuantProtectionOrder local = order();
        local.setPositionSide("LONG");
        var actual = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "NEW",
            "SELL", "LONG", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(),
            BigDecimal.ZERO, false, true, null, null, null, null, "CONTRACT_PRICE");

        assertFalse((Boolean) org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service, "matchesProtectionIdentity", local, actual));
    }

    @Test
    void oneWayProtectionIdentityRequiresReduceOnly() {
        QuantProtectionOrder local = order();
        var missingReduceOnly = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "NEW",
            "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(),
            BigDecimal.ZERO, false, false, null, null, null, null, "CONTRACT_PRICE");

        assertFalse((Boolean) org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service, "matchesProtectionIdentity", local, missingReduceOnly));
    }

    @Test
    void hedgeRecoveryRefreshesWorkingProtectionAndPersistsExactTerminalChild() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionCycleKey("cycle-a");
        local.setPositionSide("LONG");
        local.setProtectionType("HARD_STOP");
        local.setOrderType("STOP_MARKET");
        local.setStopPrice(new BigDecimal("99"));
        local.setQuantity(BigDecimal.ONE);
        local.setExchangeOrderId(55L);
        local.setStatus("WORKING");
        Instant createdAt = Instant.parse("2026-12-07T04:00:00Z");
        Instant triggerTime = createdAt.plusSeconds(5);
        Instant childCreatedAt = triggerTime.plusSeconds(1);
        local.setCreatedAtEpochMillis(createdAt.toEpochMilli());

        var actual = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED",
            "SELL", "LONG", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), childCreatedAt,
            BigDecimal.ONE, false, null, 777L, new BigDecimal("98.5"), createdAt, triggerTime, "CONTRACT_PRICE");
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 777L, local.getClientOrderId(), "SELL", "MARKET", "FILLED",
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, childCreatedAt, new BigDecimal("98.5"),
            "LONG", false, childCreatedAt, null);
        var journal = mock(ProtectionOrderJournalService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "protectionJournal", journal);
        position.setQuantity(BigDecimal.ZERO);
        position.setProtectionCycleKey("cycle-a");
        var openedAt = java.time.LocalDateTime.ofInstant(createdAt.minusSeconds(1), java.time.ZoneOffset.UTC);
        var confirmed = new ProtectionOrderJournalService.ConfirmedProtectionFill(
            BigDecimal.ONE, new BigDecimal("98.5"), triggerTime, List.of(777L));
        when(mapper.selectList(any())).thenReturn(List.of(local), List.of());
        when(journal.confirmedFillSince(1L, position.getId(), "cycle-a", "BTCUSDT", "LONG", openedAt, BigDecimal.ONE))
            .thenReturn(null, confirmed);
        when(journal.priorProtectionExecutedAfter(eq(1L), eq(local), anyList(), eq(createdAt))).thenReturn(BigDecimal.ZERO);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any())).thenReturn(actual);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(777L), isNull())).thenReturn(child);

        var result = service.recoverConfirmedFillSince(1L, position, openedAt, BigDecimal.ONE);

        assertEquals(confirmed, result);
        assertEquals("FINISHED", local.getStatus());
        assertEquals(BigDecimal.ONE, local.getExecutedQuantity());
        verify(journal).bindChild(any(), eq(local), eq(actual), eq(child), eq(BigDecimal.ZERO));
        verify(gateway, never()).cancelProtectionOrder(any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"19235,true", "0,false", "19234,false"})
    void reducedAlgoRequiresExactPriorLocalCloseProof(String priorQuantity, boolean accepted) {
        QuantProtectionOrder local = order();
        local.setPositionCycleKey("cycle-a");
        local.setQuantity(new BigDecimal("38471"));
        var quantity = new BigDecimal("19236");
        var prior = new BigDecimal(priorQuantity);
        var created = Instant.parse("2026-12-20T14:16:42.384Z");
        var trigger = created.plusSeconds(10);
        var childTime = trigger.plusMillis(20);
        var actual = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED",
            "SELL", "LONG", "STOP_MARKET", quantity, new BigDecimal("99"), childTime,
            quantity, false, false, 777L, new BigDecimal("98.5"), created, trigger, "CONTRACT_PRICE");
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 777L, "child-order", "SELL", "MARKET", "FILLED",
            BigDecimal.ZERO, quantity, quantity, childTime, new BigDecimal("98.5"), "LONG", false, childTime, false);
        var journal = mock(ProtectionOrderJournalService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "protectionJournal", journal);
        when(journal.confirmedLocalCloseBeforeTrigger(eq(local), eq(created), eq(trigger), any())).thenReturn(prior);
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        if (accepted) {
            when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(777L), isNull())).thenReturn(child);
            assertEquals(55L, org.springframework.test.util.ReflectionTestUtils.<Long>invokeMethod(
                service, "persistVerifiedTriggeredProtection", 1L, local, credential, actual));
            verify(journal).bindChild(credential, local, actual, child, prior);
            assertEquals("FINISHED", local.getStatus());
        } else {
            assertThrows(IllegalStateException.class, () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "persistVerifiedTriggeredProtection", 1L, local, credential, actual));
            verify(gateway, never()).queryOrder(any(), any(), any(), any());
            verify(journal, never()).bindChild(any(), any(), any(), any(), any());
        }
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void triggeredAlgoQuantityCannotIgnoreEarlierConfirmedProtectionFills() {
        var local = order();
        local.setCredentialId(1L);
        local.setPositionCycleKey("cycle-a");
        local.setPositionSide("LONG");
        local.setQuantity(new BigDecimal("2"));
        local.setOrderType("STOP_MARKET");
        local.setStopPrice(new BigDecimal("99"));
        var previous = order();
        previous.setId(8L);
        previous.setCredentialId(1L);
        previous.setPositionCycleKey("cycle-a");
        previous.setPositionSide("LONG");
        previous.setStatus("FINISHED");
        previous.setExecutedQuantity(BigDecimal.ONE);
        var journal = mock(ProtectionOrderJournalService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "protectionJournal", journal);
        when(mapper.selectList(any())).thenReturn(List.of(previous));
        when(journal.priorProtectionExecutedAfter(eq(1L), eq(local), anyList(), any())).thenReturn(BigDecimal.ONE);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, "QFTP_test", "FINISHED", "SELL", "BOTH",
                "STOP_MARKET", new BigDecimal("2"), new BigDecimal("99"), Instant.now(), new BigDecimal("2"),
                true, false, 777L, new BigDecimal("99"), Instant.now(), null, "CONTRACT_PRICE"));

        assertThrows(IllegalStateException.class, () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service, "persistVerifiedTriggeredProtection", 1L, local,
            new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE")));

        verify(gateway, never()).queryOrder(any(), any(), any(), any());
        verify(journal, never()).bindChild(any(), any(), any(), any(), any());
    }

    @Test
    void wrongBinanceAlgoIdMustNotConfirmOrReleaseAnUncertainProtection() {
        QuantProtectionOrder local = order();
        local.setStatus("UNKNOWN");
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(56L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        assertFalse(service.isStrategyProtectionWorking(1L, position, "FIRST_TP", true));
        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void unresolvedProtectionDispatchCheckUsesProtectionTicketsOnly() {
        when(dispatcher.activeProtectionDispatches(1L, "BTCUSDT")).thenReturn(List.of(
            new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "cancel-key", "PROTECT_CANCEL", "QHARD_test", "UNKNOWN", 55L)));

        assertTrue(service.hasUnresolvedProtectionDispatches(1L, "BTCUSDT"));

        verify(dispatcher).activeProtectionDispatches(1L, "BTCUSDT");
    }

    @Test
    void uncertainExchangeStateMustNotBeReportedAsWorking() {
        QuantProtectionOrder local = order();
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("timeout"));
        assertFalse(service.isStrategyProtectionWorking(1L, position, "FIRST_TP", true));
    }

    @Test
    void acceptedProtectionWithInconclusiveLookupRemainsPendingInsteadOfBeingReportedAsCreateFailure() {
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(55L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), eq(55L), any(), eq("BTCUSDT"), any())).thenReturn(null);

        var failure = assertThrows(ProtectionOrderService.ProtectionConfirmationPendingException.class,
            () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        assertTrue(failure.getMessage().contains("暂未返回精确记录"));
        var intent = org.mockito.ArgumentCaptor.forClass(QuantProtectionOrder.class);
        verify(mapper, atLeastOnce()).updateById(intent.capture());
        assertEquals("UNKNOWN", intent.getValue().getStatus());
        verify(gateway, times(1)).placeProtectionOrder(any());
        verify(dispatcher).acknowledged(any(LiveOrderDispatcher.Ticket.class), eq(55L));
    }

    @Test
    void liveAlgoOrderClaimsDispatchBeforeCallingBinanceAndAcksAfterPersistence() {
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            verify(dispatcher).begin(eq(1L), eq("BTCUSDT"), anyString(), eq("PROTECT_CREATE"), anyString(), isNull(), isNull());
            verify(mapper).insert(any(QuantProtectionOrder.class));
            return new ExchangeGateway.ProtectionOrderResult(55L, call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW");
        });
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> snapshot(55L, call.getArgument(2), BigDecimal.ONE, "NEW", null));
        assertEquals("WORKING", service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true).getStatus());
        verify(dispatcher).acknowledged(any(LiveOrderDispatcher.Ticket.class), eq(55L));
        verify(dispatcher, never()).unknown(any());
    }

    @Test
    void actualProtectionEntranceEmitsAutomaticIntentAndConfirmationAroundLoopbackWire() throws Exception {
        try(var venue=new org.dromara.quant.execution.TimingFixtureSupport.Venue();
            var events=new org.dromara.quant.execution.TimingFixtureSupport.Events()) {
            position.setProtectionCycleKey("timing-auto-cycle");
            when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("synthetic","synthetic","HMAC","TESTNET"));
            when(gateway.placeProtectionOrder(any())).thenAnswer(call->{
                ExchangeGateway.ProtectionOrderRequest request=call.getArgument(0);
                venue.protectionClient.set(request.clientOrderId());
                return venue.gateway.placeProtectionOrder(request);
            });
            when(gateway.queryProtectionOrder(any(),any(),any(),any(),any())).thenAnswer(call->
                snapshot(55L,call.getArgument(2),BigDecimal.ONE,"NEW",null));
            assertEquals("WORKING",service.ensureMarginHardStop(1L,position,new BigDecimal("0.1"),true).getStatus());
            assertEquals(1,venue.protectionWrites.get());
            verify(mapper).insert(any(QuantProtectionOrder.class));
            verify(dispatcher).acknowledged(any(LiveOrderDispatcher.Ticket.class),eq(55L));
            if(org.dromara.quant.execution.TradeTimingTelemetry.enabled("TESTNET")) {
                String client=venue.protectionClient.get();
                String intent=events.await("PROTECTION_INTENT_PREPARED",client);
                String wire=events.await("ORDER_HTTP",client);
                String ack=events.await("PROTECTION_ACK_PERSISTED",client);
                String confirmed=events.await("PROTECTION_EXCHANGE_CONFIRMED",client);
                assertTrue(org.dromara.quant.execution.TimingFixtureSupport.value(intent,"tickNs")<
                    org.dromara.quant.execution.TimingFixtureSupport.value(wire,"headerTickNs"));
                assertTrue(org.dromara.quant.execution.TimingFixtureSupport.value(wire,"headerTickNs")<
                    org.dromara.quant.execution.TimingFixtureSupport.value(ack,"tickNs"));
                assertTrue(org.dromara.quant.execution.TimingFixtureSupport.value(ack,"tickNs")<=
                    org.dromara.quant.execution.TimingFixtureSupport.value(confirmed,"tickNs"));
                assertTrue(wire.contains("headerStarts=1 "));assertTrue(confirmed.contains("orderId=55 "));
                assertTrue(intent.contains("cycleKey="+org.dromara.quant.execution.TradeTimingTelemetry.key("timing-auto-cycle")+" "));
                assertTrue(confirmed.contains("cycleKey="+org.dromara.quant.execution.TradeTimingTelemetry.key("timing-auto-cycle")+" "));
            } else assertTrue(events.isEmpty());
        }
    }

    @Test
    void testnetProtectionAlsoUsesPersistentDispatchAndExactConfirmation() {
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(55L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> snapshot(55L, call.getArgument(2), BigDecimal.ONE, "NEW", null));

        assertEquals("WORKING", service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true).getStatus());

        verify(dispatcher).begin(eq(1L), eq("BTCUSDT"), anyString(), eq("PROTECT_CREATE"), anyString(), isNull(), isNull());
        verify(dispatcher).acknowledged(any(LiveOrderDispatcher.Ticket.class), eq(55L));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {3, 4})
    void versionedMarkHardStopUsesMarkRoiAndPersistsMarkWorkingType(int version) {
        position.setProtectionPolicyVersion(version);
        var submittedRequest = new java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest>();
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            var request = call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0);
            submittedRequest.set(request);
            return new ExchangeGateway.ProtectionOrderResult(55L, request.clientOrderId(), "NEW");
        });
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call ->
            snapshot(55L, submittedRequest.get(), call.getArgument(2), "NEW", null));

        var protection = service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);

        assertEquals(0, new BigDecimal("99.01").compareTo(protection.getStopPrice()));
        assertEquals("MARK_PRICE", protection.getWorkingType());
        verify(gateway).placeProtectionOrder(argThat(request -> "MARK_PRICE".equals(request.workingType())
            && new BigDecimal("99.01").compareTo(request.stopPrice()) == 0));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {3, 4})
    void versionedMarkHardStopReplacesExistingContractPriceProtection(int version) {
        position.setProtectionPolicyVersion(version);
        var old = scopedStop("HARD_STOP", "99.70");
        old.setWorkingType("CONTRACT_PRICE");
        old.setClientOrderId("QHARD_contract");
        java.util.concurrent.atomic.AtomicInteger oldOrderQueries = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest> replacementRequest = new java.util.concurrent.atomic.AtomicReference<>();
        when(mapper.selectList(any())).thenAnswer(call -> {
            var query = call.<com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<QuantProtectionOrder>>getArgument(0);
            return query.getSqlSegment().contains("status IN") ? selectedStops(call, List.of(old)) : List.of();
        });
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> {
            String clientOrderId = call.getArgument(2);
            Long exchangeOrderId = call.getArgument(1);
            if (old.getClientOrderId().equals(clientOrderId)) {
                boolean firstQuery = oldOrderQueries.getAndIncrement() == 0;
                return snapshot(exchangeOrderId, clientOrderId, old.getQuantity(), firstQuery ? "NEW" : "CANCELED",
                    BigDecimal.ZERO, old.getStopPrice());
            }
            return snapshot(exchangeOrderId, replacementRequest.get(), clientOrderId, "NEW", BigDecimal.ZERO);
        });
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            var request = call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0);
            replacementRequest.set(request);
            return new ExchangeGateway.ProtectionOrderResult(66L, request.clientOrderId(), "NEW");
        });

        QuantProtectionOrder replacement = service.ensureMarginHardStop(1L, position, new BigDecimal("0.03"), true);

        assertEquals("MARK_PRICE", replacement.getWorkingType());
        verify(gateway).placeProtectionOrder(argThat(request -> "MARK_PRICE".equals(request.workingType())));
        assertEquals("CANCELED", old.getStatus());
    }

    @Test
    void v4KlineStepProtectionUsesMarkPriceForNativeOrder() {
        position.setProtectionPolicyVersion(4);
        position.setProtectionCycleKey("kline-v4-cycle");
        var submittedRequest = new java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest>();
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            var request = call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0);
            submittedRequest.set(request);
            return new ExchangeGateway.ProtectionOrderResult(55L, request.clientOrderId(), "NEW");
        });
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call ->
            snapshot(55L, submittedRequest.get(), call.getArgument(2), "NEW", BigDecimal.ZERO));
        service.syncStrategyProtections(1L, position, BigDecimal.ONE,
            List.of(new org.dromara.quant.strategy.ProtectionSignal("STEP_TP", "STOP_MARKET", BigDecimal.ONE,
                org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("99"), "Kline MARK step", 1)), true);
        verify(gateway).placeProtectionOrder(argThat(request -> "MARK_PRICE".equals(request.workingType())
            && new BigDecimal("99").compareTo(request.stopPrice()) == 0));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"recent","old","future","missing-trigger","wrong-identity","live","nonterminal"})
    void recentExactNativeProtectionChildReadUsesPriorityWithoutPromotingHistoricalOrConflictingFacts(String scenario) {
        var local = scopedStop("FIRST_TP", "105");
        local.setOrderType("TAKE_PROFIT_MARKET");local.setWorkingType("MARK_PRICE");local.setClosePosition(false);
        local.setQuantity(new BigDecimal("0.5"));
        var now=Instant.now();
        Instant trigger=switch(scenario){case "old"->now.minusSeconds(120);case "future"->now.plusSeconds(60);
            case "missing-trigger"->null;default->now.minusMillis(100);};
        var credential=new ExchangeGateway.Credential("test","test","HMAC","live".equals(scenario)?"LIVE":"TESTNET");
        var actual=new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT",55L,
            "wrong-identity".equals(scenario)?"other-client":local.getClientOrderId(),"nonterminal".equals(scenario)?"NEW":"FINISHED",
            "SELL","LONG","TAKE_PROFIT_MARKET",local.getQuantity(),local.getStopPrice(),now,local.getQuantity(),false,false,
            777L,new BigDecimal("105"),now.minusSeconds(180),trigger,"MARK_PRICE");
        var child=new ExchangeGateway.OrderSnapshot("BTCUSDT",777L,"child","SELL","MARKET","FILLED",BigDecimal.ZERO,
            local.getQuantity(),local.getQuantity(),now,new BigDecimal("105"),"LONG",false,now,false);
        when(gateway.queryProtectionOrder(eq(credential),eq(55L),eq(local.getClientOrderId()),eq("BTCUSDT"),nullable(Long.class))).thenReturn(actual);
        when(gateway.queryOrder(eq(credential),eq("BTCUSDT"),eq(777L),isNull())).thenReturn(child);
        doReturn(child).when(gateway).queryOrderForProtection(eq(credential),eq("BTCUSDT"),eq(777L),isNull());
        ExchangeGateway.ProtectionOrderSnapshot result=org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"readProtectionSnapshot",credential,local);
        assertNotNull(result);assertEquals(child.executedQuantity(),result.executedQuantity());
        verify(gateway,times("recent".equals(scenario)?1:0)).queryOrderForProtection(eq(credential),eq("BTCUSDT"),eq(777L),isNull());
        verify(gateway,times("recent".equals(scenario)?0:1)).queryOrder(eq(credential),eq("BTCUSDT"),eq(777L),isNull());
        verify(gateway,never()).placeProtectionOrder(any());verify(gateway,never()).cancelProtectionOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void legacyWholeLegStepUpgradesToQuantityAndKeepsOldUntilConfirmation(boolean accepted) {
        position.setProtectionPolicyVersion(3);
        position.setNativeWholeLegHardStop(true);
        position.setCredentialId(1L);
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test","test","HMAC","TESTNET"));
        when(gateway.queryPositionModeForProtection(any())).thenReturn(new ExchangeGateway.PositionMode(true));
        when(mapper.countOpenWholeLegHardStopOwner(anyLong())).thenReturn(1);
        var old = scopedStop("DUAL_HEDGE_STEP_SL", "105");
        old.setWorkingType("MARK_PRICE"); old.setClosePosition(true);
        old.setStepIndex(1);
        old.setClientOrderId("QSTOP_old");
        var canceled = new java.util.concurrent.atomic.AtomicBoolean();
        var submitted = new java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest>();
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(old)));
        doAnswer(call -> { canceled.set(true); return null; }).when(gateway).cancelProtectionOrder(any());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> {
            if (old.getClientOrderId().equals(call.getArgument(2))) {
                return nativeStepSnapshot(old.getClientOrderId(),55L,old.getStopPrice(),canceled.get() ? "CANCELED" : "NEW");
            }
            return snapshot(66L, submitted.get(), call.getArgument(2), "NEW", BigDecimal.ZERO);
        });
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            if (!accepted) throw new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-2021, "test crossed");
            var request = call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0);
            assertFalse(request.closePosition()); assertEquals(0,position.getQuantity().compareTo(request.quantity()));
            submitted.set(request);
            return new ExchangeGateway.ProtectionOrderResult(66L, request.clientOrderId(), "NEW");
        });
        var signal = new org.dromara.quant.strategy.ProtectionSignal("DUAL_HEDGE_STEP_SL", "STOP_MARKET", BigDecimal.ONE,
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("106"), "step upgrade", 2);
        if (accepted) {
            service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(signal), true);
            var sequence = inOrder(gateway);
            sequence.verify(gateway).queryProtectionOrder(any(), eq(55L), any(), any(), any());
            sequence.verify(gateway).placeProtectionOrder(argThat(request -> !request.closePosition() && position.getQuantity().compareTo(request.quantity()) == 0 && new BigDecimal("106").compareTo(request.stopPrice()) == 0));
            sequence.verify(gateway).queryProtectionOrder(any(), eq(66L), any(), any(), any());
            sequence.verify(gateway).cancelProtectionOrder(any());
            assertEquals("CANCELED", old.getStatus());
        } else {
            assertThrows(RuntimeException.class, () -> service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(signal), true));
            verify(gateway).placeProtectionOrder(any());
            verify(gateway, never()).cancelProtectionOrder(any());
            assertEquals("WORKING", old.getStatus());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 2, 3})
    void nativeStepDoesNotReplaceSameOrLowerStepAfterVerifiedReduction(int requestedStep) {
        position.setProtectionPolicyVersion(3); position.setNativeWholeLegHardStop(true); position.setCredentialId(1L);
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test","test","HMAC","TESTNET"));
        when(gateway.queryPositionModeForProtection(any())).thenReturn(new ExchangeGateway.PositionMode(true));
        when(mapper.countOpenWholeLegHardStopOwner(anyLong())).thenReturn(1);
        var old = scopedStop("DUAL_HEDGE_STEP_SL", "105");
        old.setWorkingType("MARK_PRICE"); old.setClosePosition(true); old.setQuantity(new BigDecimal("2"));
        when(mapper.verifiedPriorNativeReduction(any(),any(),any())).thenReturn(BigDecimal.ONE); old.setStepIndex(3); old.setClientOrderId("QSTOP_old");
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(old)));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(old.getClientOrderId()), any(), any()))
            .thenReturn(nativeStepSnapshot(old.getClientOrderId(),55L,old.getStopPrice(),"NEW"));
        service.syncStrategyProtections(1L, position, BigDecimal.ONE,
            List.of(new org.dromara.quant.strategy.ProtectionSignal("DUAL_HEDGE_STEP_SL", "STOP_MARKET", BigDecimal.ONE,
                org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("106"), "stale or same rung", requestedStep)), true);
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    private ExchangeGateway.ProtectionOrderSnapshot nativeStepSnapshot(String client, long id, BigDecimal trigger, String status) {
        var created=Instant.now().minusSeconds(20);
        return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT",id,client,status,"SELL","LONG","STOP_MARKET",BigDecimal.ZERO,
            trigger,Instant.now(),BigDecimal.ZERO,false,true,null,null,created,null,"MARK_PRICE");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void dualHedgeStepUpgradeKeepsOldOrderUntilNewExactConfirmation(boolean accepted) {
        position.setProtectionPolicyVersion(3);
        var old = scopedStop("DUAL_HEDGE_STEP_SL", "105");
        old.setWorkingType("MARK_PRICE");
        old.setStepIndex(1);
        old.setClientOrderId("QSTOP_old");
        var canceled = new java.util.concurrent.atomic.AtomicBoolean();
        var submitted = new java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest>();
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(old)));
        doAnswer(call -> { canceled.set(true); return null; }).when(gateway).cancelProtectionOrder(any());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> {
            if (old.getClientOrderId().equals(call.getArgument(2))) {
                return snapshot(old, 55L, canceled.get() ? "CANCELED" : "NEW", BigDecimal.ZERO);
            }
            return snapshot(66L, submitted.get(), call.getArgument(2), "NEW", BigDecimal.ZERO);
        });
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            if (!accepted) throw new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-2021, "test crossed");
            var request = call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0);
            submitted.set(request);
            return new ExchangeGateway.ProtectionOrderResult(66L, request.clientOrderId(), "NEW");
        });
        var signal = new org.dromara.quant.strategy.ProtectionSignal("DUAL_HEDGE_STEP_SL", "STOP_MARKET", BigDecimal.ONE,
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("106"), "step upgrade", 2);
        if (accepted) {
            service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(signal), true);
            var sequence = inOrder(gateway);
            sequence.verify(gateway).queryProtectionOrder(any(), eq(55L), any(), any(), any());
            sequence.verify(gateway).placeProtectionOrder(argThat(request -> new BigDecimal("106").compareTo(request.stopPrice()) == 0));
            sequence.verify(gateway).queryProtectionOrder(any(), eq(66L), any(), any(), any());
            sequence.verify(gateway).cancelProtectionOrder(any());
            assertEquals("CANCELED", old.getStatus());
        } else {
            assertThrows(RuntimeException.class, () -> service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(signal), true));
            verify(gateway).placeProtectionOrder(any());
            verify(gateway, never()).cancelProtectionOrder(any());
            assertEquals("WORKING", old.getStatus());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 2, 3})
    void confirmedDualHedgeRungDoesNotReplaceSameOrLowerStepEvenWhenCalculatedPriceChanges(int requestedStep) {
        position.setProtectionPolicyVersion(3);
        var old = scopedStop("DUAL_HEDGE_STEP_SL", "105");
        old.setWorkingType("MARK_PRICE"); old.setStepIndex(3); old.setClientOrderId("QSTOP_old");
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(old)));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(old.getClientOrderId()), any(), any()))
            .thenReturn(snapshot(old, 55L, "NEW", BigDecimal.ZERO));
        service.syncStrategyProtections(1L, position, BigDecimal.ONE,
            List.of(new org.dromara.quant.strategy.ProtectionSignal("DUAL_HEDGE_STEP_SL", "STOP_MARKET", BigDecimal.ONE,
                org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("106"), "stale or same rung", requestedStep)), true);
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void hybridQuantityStaircaseLeavesWholeLegHardStopInPlace(boolean accepted) {
        position.setProtectionPolicyVersion(3); position.setNativeWholeLegHardStop(true); position.setCredentialId(1L);
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test","test","HMAC","TESTNET"));
        when(gateway.queryPositionModeForProtection(any())).thenReturn(new ExchangeGateway.PositionMode(true));
        var hard = scopedStop("HARD_STOP", "95"); hard.setClosePosition(true); hard.setWorkingType("MARK_PRICE");
        var sent = new java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest>();
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(hard)));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            var request = call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0);
            assertFalse(request.closePosition()); assertEquals(0,position.getQuantity().compareTo(request.quantity()));
            sent.set(request);
            if (!accepted) throw new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-4130, "mock conflict");
            return new ExchangeGateway.ProtectionOrderResult(66L,request.clientOrderId(),"NEW");
        });
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> snapshot(66L,sent.get(),call.getArgument(2),"NEW",BigDecimal.ZERO));
        var signal = new org.dromara.quant.strategy.ProtectionSignal("DUAL_HEDGE_STEP_SL", "STOP_MARKET", BigDecimal.ONE,
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("105"), "hybrid step", 1);
        if (accepted) service.syncStrategyProtections(1L,position,BigDecimal.ONE,List.of(signal),true);
        else assertThrows(org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException.class,
            () -> service.syncStrategyProtections(1L,position,BigDecimal.ONE,List.of(signal),true));
        verify(gateway,times(1)).placeProtectionOrder(any());
        verify(gateway,never()).cancelProtectionOrder(any());
        assertEquals("WORKING",hard.getStatus());
        if (!accepted) verify(dispatcher,never()).unknown(any());
    }

    @Test
    void hybridStaircaseRefusesRoundedUnderCoverageWithoutCancelingHardStop() {
        position.setProtectionPolicyVersion(3); position.setNativeWholeLegHardStop(true); position.setCredentialId(1L);
        position.setQuantity(new BigDecimal("1.00000012345"));
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test","test","HMAC","TESTNET"));
        var hard = scopedStop("HARD_STOP", "95"); hard.setClosePosition(true); hard.setWorkingType("MARK_PRICE");
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(hard)));
        var signal = new org.dromara.quant.strategy.ProtectionSignal("DUAL_HEDGE_STEP_SL", "STOP_MARKET", BigDecimal.ONE,
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("105"), "hybrid step", 1);
        assertThrows(IllegalStateException.class, () -> service.syncStrategyProtections(1L,position,BigDecimal.ONE,List.of(signal),true));
        verify(gateway,never()).placeProtectionOrder(any());
        verify(gateway,never()).cancelProtectionOrder(any());
    }

    @Test
    void v3ProtectionAllowsDualHedgeStepStopAndUsesMarkPrice() {
        position.setProtectionPolicyVersion(3);
        position.setProtectionCycleKey("dual-cycle");
        var submittedRequest = new java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest>();
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            var request = call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0);
            submittedRequest.set(request);
            return new ExchangeGateway.ProtectionOrderResult(55L, request.clientOrderId(), "NEW");
        });
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call ->
            snapshot(55L, submittedRequest.get(), call.getArgument(2), "NEW", BigDecimal.ZERO));

        service.syncStrategyProtections(1L, position, BigDecimal.ONE,
            List.of(new org.dromara.quant.strategy.ProtectionSignal("DUAL_HEDGE_STEP_SL", "STOP_MARKET", BigDecimal.ONE,
                org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("99"), "dual hedge step", 1)), true);

        verify(gateway).placeProtectionOrder(argThat(request -> "MARK_PRICE".equals(request.workingType())
            && "SELL".equals(request.side()) && "BOTH".equals(request.positionSide())
            && new BigDecimal("99").compareTo(request.stopPrice()) == 0));
    }

    @Test
    void unknownLiveAlgoPlacementKeepsDispatchGuardOccupied() {
        when(gateway.placeProtectionOrder(any())).thenThrow(new IllegalStateException("Binance timeout"));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("query unavailable"));
        assertThrows(IllegalStateException.class, () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(dispatcher).unknown(any(LiveOrderDispatcher.Ticket.class));
        verify(dispatcher, never()).acknowledged(any(), any());
    }

    @Test
    void blockedDispatchIsRecordedAsNotSentAndDoesNotPretendAnExchangeRequestWasSent() {
        doThrow(new LiveOrderDispatcher.DispatchBlockedException("同账户交易对存在未完成交易所操作，订单未发送")).when(dispatcher).begin(eq(1L), eq("BTCUSDT"), anyString(), eq("PROTECT_CREATE"), anyString(), isNull(),
            isNull());
        var error = assertThrows(LiveOrderDispatcher.DispatchBlockedException.class,
            () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        var intent = org.mockito.ArgumentCaptor.forClass(QuantProtectionOrder.class);
        verify(mapper).insert(intent.capture());
        assertEquals("NOT_SENT", intent.getValue().getStatus());
        assertTrue(error.getMessage().contains("未发送"));
        verify(gateway, never()).placeProtectionOrder(any());
        verify(dispatcher, never()).unknown(any());
    }

    @Test
    void notSentProtectionIntentIsNeverCanceledAtExchangeDuringCleanup() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder neverSent = order();
        neverSent.setStatus("NOT_SENT");
        neverSent.setExchangeOrderId(null);
        when(mapper.selectList(any())).thenReturn(List.of(neverSent));

        assertTrue(service.quiesceCycleProtections(1L, position));

        verify(gateway, never()).cancelProtectionOrder(any());
        verify(dispatcher, never()).begin(any(), any(), any(), any(), any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"PREPARED", "REJECTED"})
    void preparedProtectionIntentWithoutDispatchTicketIsRecoveredWithoutExchangeLookup(String status) {
        position.setProtectionCycleKey("cycle");
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"));
        QuantProtectionOrder prepared = order();
        prepared.setStatus(status);
        prepared.setExchangeOrderId(null);
        when(mapper.selectList(any())).thenReturn(List.of(prepared));

        assertTrue(service.quiesceCycleProtections(1L, position));

        assertEquals("NOT_SENT", prepared.getStatus());
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(gateway, never()).cancelProtectionOrder(any());
        verify(dispatcher, never()).begin(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void preparedProtectionWithCreateTicketAndNullLookupRemainsBlocked() {
        QuantProtectionOrder prepared = order();
        prepared.setStatus("PREPARED");
        prepared.setExchangeOrderId(null);
        when(mapper.selectList(any())).thenReturn(List.of(prepared));
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", prepared.getClientOrderId(), "PROTECT_CREATE")).thenReturn("create-ticket");

        assertFalse(service.quiesceCycleProtections(1L, position));

        assertEquals("PREPARED", prepared.getStatus());
        verify(gateway, never()).cancelProtectionOrder(any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void preparedRecoveryLosingConditionalStateTransitionRemainsBlocked() {
        QuantProtectionOrder prepared = order();
        prepared.setStatus("PREPARED");
        prepared.setExchangeOrderId(null);
        when(mapper.selectList(any())).thenReturn(List.of(prepared));
        when(mapper.update(any(QuantProtectionOrder.class), any())).thenReturn(0);

        assertFalse(service.quiesceCycleProtections(1L, position));

        assertEquals("PREPARED", prepared.getStatus());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void createDispatchLosingConditionalStateTransitionNeverCallsExchange() {
        when(mapper.update(any(QuantProtectionOrder.class), any())).thenReturn(0);

        assertThrows(IllegalStateException.class, () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        verify(gateway, never()).placeProtectionOrder(any());
        verify(dispatcher).notSent(any(LiveOrderDispatcher.Ticket.class));
        verify(dispatcher, never()).unknown(any());
        verify(mapper, never()).updateById(any(QuantProtectionOrder.class));
    }

    @Test
    void unresolvedCreateTicketIsNotRetriedWhenExactLookupReportsAbsent() {
        QuantProtectionOrder local = order();
        local.setProtectionType("FIRST_TP");
        local.setStatus("UNKNOWN");
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE")).thenReturn("original-create-ticket");
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());

        assertThrows(IllegalStateException.class, () -> service.syncStrategyProtections(1L, position, BigDecimal.ONE,
            List.of(new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "STOP_MARKET", BigDecimal.ONE,
                org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("99"), "test")), true));

        assertEquals("UNKNOWN", local.getStatus());
        verify(dispatcher, never()).begin(any(), any(), any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void missingDispatcherBlocksLiveAlgoOrderBeforeRemoteCall() {
        var unsafe = new ProtectionOrderService(gateway, mapper, execution);
        unsafe.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));
        assertThrows(IllegalStateException.class, () -> unsafe.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void protectionModeMustMatchCredentialEnvironment() {
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", "PAPER"));

        assertThrows(IllegalStateException.class, () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        verify(dispatcher, never()).begin(any(), any(), any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void lostProtectionTargetLeaseAfterDispatchReservationDoesNotSendOrMarkOutcomeUnknown() {
        ProtectionTargetCoordinator coordinator = mock(ProtectionTargetCoordinator.class);
        ProtectionTargetCoordinator.Lease lease = mock(ProtectionTargetCoordinator.Lease.class);
        when(coordinator.acquire(any(), any(), any())).thenReturn(lease);
        when(lease.state()).thenReturn(new ProtectionTargetCoordinator.State(0, 0, 0, null, null, null, null, null, null));
        doNothing().doThrow(new IllegalStateException("lease lost")).when(lease).check();
        var coordinatedService = new ProtectionOrderService(gateway, mapper, execution, coordinator);
        coordinatedService.setLiveOrderDispatcher(dispatcher);
        coordinatedService.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));
        when(mapper.selectList(any())).thenReturn(List.of());

        assertThrows(IllegalStateException.class, () -> coordinatedService.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        verify(dispatcher).begin(eq(1L), eq("BTCUSDT"), anyString(), eq("PROTECT_CREATE"), anyString(), isNull(), isNull());
        verify(dispatcher).notSent(any(LiveOrderDispatcher.Ticket.class));
        verify(dispatcher, never()).unknown(any(LiveOrderDispatcher.Ticket.class));
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void unresolvedLiveCancelChecksExactBinanceFactWithoutResending() {
        position.setProtectionCycleKey("cycle-a");
        var local = order();
        local.setPositionCycleKey("cycle-a");
        local.setPositionSide("LONG");
        when(mapper.selectOne(any())).thenReturn(local);
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", "QFTP_test", "PROTECT_CANCEL")).thenReturn("pending-protection-cancel");
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "QFTP_test", BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "pending-protection-cancel", "QFTP_test", 55L)).thenReturn(true);
        assertTrue(service.cancelStrategyProtection(1L, position, "FIRST_TP"));
        verify(gateway, never()).cancelProtectionOrder(any());
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "pending-protection-cancel", "QFTP_test", 55L);
    }

    @Test
    void strategyProtectionCancellationOwnsTargetLeaseBeforeSendingCancel() {
        position.setProtectionCycleKey("cycle-a");
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionCycleKey("cycle-a");
        local.setPositionSide("LONG");
        local.setProtectionType("FIRST_TP");
        local.setStatus("WORKING");

        ProtectionTargetCoordinator targets = mock(ProtectionTargetCoordinator.class);
        ProtectionTargetCoordinator.Lease lease = mock(ProtectionTargetCoordinator.Lease.class);
        java.util.concurrent.atomic.AtomicBoolean targetLeaseAcquired = new java.util.concurrent.atomic.AtomicBoolean();
        when(targets.acquire(eq(1L), any(QuantPosition.class), eq("FIRST_TP"))).thenAnswer(call -> {
            targetLeaseAcquired.set(true);
            return lease;
        });
        when(lease.state()).thenReturn(new ProtectionTargetCoordinator.State(0, 0, 0, null, null, null, null, null, null));
        when(mapper.selectOne(any())).thenReturn(local);
        doAnswer(call -> {
            assertTrue(targetLeaseAcquired.get(), "单笔撤销必须先取得保护目标租约");
            verify(lease).check();
            return null;
        }).when(gateway).cancelProtectionOrder(any());
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(local, 55L, "CANCELED", BigDecimal.ZERO));

        ProtectionOrderService coordinatedService = new ProtectionOrderService(gateway, mapper, execution, targets);
        coordinatedService.setLiveOrderDispatcher(dispatcher);
        coordinatedService.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));

        assertTrue(coordinatedService.cancelStrategyProtection(1L, position, "FIRST_TP"));

        verify(targets).acquire(eq(1L), any(QuantPosition.class), eq("FIRST_TP"));
        verify(lease).close();
        verify(dispatcher).acknowledged(any(LiveOrderDispatcher.Ticket.class), eq(55L));
    }

    @Test
    void strategyProtectionCancellationRecordsPartialTriggerWithoutAuthorizingFallback() {
        position.setProtectionCycleKey("cycle-a");
        QuantProtectionOrder local = order();
        local.setPositionCycleKey("cycle-a");
        local.setProtectionType("FIRST_TP");
        local.setStatus("WORKING");

        Instant algoCreatedAt = Instant.parse("2026-12-07T04:00:00Z");
        Instant triggerTime = Instant.parse("2026-12-07T04:01:00Z");
        Instant childCreatedAt = Instant.parse("2026-12-07T04:01:01Z");
        var actual = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED",
            "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), childCreatedAt,
            new BigDecimal("0.4"), true, false, 777L, new BigDecimal("98.5"), algoCreatedAt, triggerTime, "CONTRACT_PRICE");
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 777L, local.getClientOrderId(), "SELL", "MARKET", "EXPIRED",
            BigDecimal.ZERO, BigDecimal.ONE, new BigDecimal("0.4"), childCreatedAt, new BigDecimal("98.5"),
            "BOTH", true, childCreatedAt, false);
        when(mapper.selectOne(any())).thenReturn(local);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        doThrow(new IllegalStateException("already triggered")).when(gateway).cancelProtectionOrder(any());
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(actual, actual);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(777L), isNull())).thenReturn(child, child);

        assertFalse(service.cancelStrategyProtection(1L, position, "FIRST_TP"));

        assertEquals("FINISHED", local.getStatus());
        assertEquals(0, local.getExecutedQuantity().compareTo(new BigDecimal("0.4")));
        assertEquals(triggerTime.toEpochMilli(), local.getTriggerTimeEpochMillis());
        assertEquals(0, local.getActualFillPrice().compareTo(new BigDecimal("98.5")));
        verify(dispatcher).unknown(any(LiveOrderDispatcher.Ticket.class));
        verify(dispatcher, never()).acknowledged(any(LiveOrderDispatcher.Ticket.class), anyLong());
    }

    @Test
    void strategyProtectionCancellationDoesNotAuthorizeFallbackAfterFullTrigger() {
        position.setProtectionCycleKey("cycle-a");
        QuantProtectionOrder local = order();
        local.setPositionCycleKey("cycle-a");
        local.setProtectionType("FIRST_TP");
        local.setStatus("WORKING");

        Instant algoCreatedAt = Instant.parse("2026-12-07T04:00:00Z");
        Instant triggerTime = Instant.parse("2026-12-07T04:01:00Z");
        Instant childCreatedAt = Instant.parse("2026-12-07T04:01:01Z");
        var actual = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED",
            "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), childCreatedAt,
            BigDecimal.ONE, true, false, 777L, new BigDecimal("98.5"), algoCreatedAt, triggerTime, "CONTRACT_PRICE");
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 777L, local.getClientOrderId(), "SELL", "MARKET", "FILLED",
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, childCreatedAt, new BigDecimal("98.5"),
            "BOTH", true, childCreatedAt, false);
        when(mapper.selectOne(any())).thenReturn(local);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        doThrow(new IllegalStateException("already triggered")).when(gateway).cancelProtectionOrder(any());
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(actual, actual);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(777L), isNull())).thenReturn(child, child);

        assertFalse(service.cancelStrategyProtection(1L, position, "FIRST_TP"));

        assertEquals("FINISHED", local.getStatus());
        assertEquals(0, local.getExecutedQuantity().compareTo(BigDecimal.ONE));
        verify(dispatcher).acknowledged(any(LiveOrderDispatcher.Ticket.class), eq(55L));
        verify(dispatcher, never()).unknown(any(LiveOrderDispatcher.Ticket.class));
    }

    @Test
    void exactRecoveredLiveAlgoPlacementUnblocksOnlyMatchingProtectionTicket() {
        QuantProtectionOrder local = order();
        local.setStatus("UNKNOWN");
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq("QFTP_test"), eq("BTCUSDT"), any())).thenReturn(snapshot(55L, "QFTP_test", BigDecimal.ONE, "NEW", null));
        when(dispatcher.recoverVerifiedProtection(1L, "BTCUSDT", "QFTP_test", "PROTECT_CREATE", 55L)).thenReturn(true);
        assertSame(local, service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(dispatcher).recoverVerifiedProtection(1L, "BTCUSDT", "QFTP_test", "PROTECT_CREATE", 55L);
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void intentIsDurableBeforeSendingProtectionOrder() {
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", "PAPER"));
        when(gateway.placeProtectionOrder(any())).thenAnswer(invocation -> {
            verify(mapper).insert(any(QuantProtectionOrder.class));
            return new ExchangeGateway.ProtectionOrderResult(55L, invocation.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW");
        });
        doAnswer(invocation -> {
            invocation.<QuantProtectionOrder>getArgument(0).setId(7L);
            return 1;
        }).when(mapper).insert(any(QuantProtectionOrder.class));
        // PAPER bypasses symbol rules; persistence ordering is shared with LIVE.
        service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), false);
    }

    @Test
    void timeoutKeepsSameIntentForRecoveryInsteadOfCreatingAnotherOrder() {
        QuantProtectionOrder intent = order();
        intent.setStatus("UNKNOWN");
        intent.setExchangeOrderId(null);
        when(mapper.selectOne(any())).thenReturn(intent);
        when(gateway.queryProtectionOrders(any(), any())).thenReturn(List.of());
        assertThrows(IllegalStateException.class, () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void replacementIsConfirmedBeforeOldOrderIsCanceled() {
        QuantProtectionOrder old = order();
        old.setQuantity(new BigDecimal("2"));
        when(mapper.selectOne(any())).thenReturn(old);
        when(gateway.queryProtectionOrder(any(), eq(55L), any(), any(), any())).thenReturn(snapshot(55L, old.getClientOrderId(), new BigDecimal("2"), "NEW", null), snapshot(55L,
            old.getClientOrderId(), new BigDecimal("2"), "CANCELED", BigDecimal.ZERO));
        final ExchangeGateway.ProtectionOrderRequest[] request = new ExchangeGateway.ProtectionOrderRequest[1];
        when(gateway.placeProtectionOrder(any())).thenAnswer(invocation -> {
            request[0] = invocation.getArgument(0);
            return new ExchangeGateway.ProtectionOrderResult(66L, request[0].clientOrderId(), "NEW");
        });
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), any(), any())).thenAnswer(invocation -> snapshot(66L, request[0].clientOrderId(), BigDecimal.ONE, "NEW", null));
        service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);
        var sequence = inOrder(gateway);
        sequence.verify(gateway).queryProtectionOrder(any(), eq(55L), any(), any(), any());
        sequence.verify(gateway).placeProtectionOrder(any());
        sequence.verify(gateway).queryProtectionOrder(any(), eq(66L), any(), any(), any());
        sequence.verify(gateway).cancelProtectionOrder(any());
    }

    @Test
    void unknownAcceptedOrderIsRecoveredWithoutResubmission() {
        QuantProtectionOrder local = order();
        local.setStatus("UNKNOWN");
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        assertSame(local, service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        assertEquals("WORKING", local.getStatus());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void acceptedOrderIdWithTemporarilyMissingHistoryRemainsPendingWithoutResubmission() {
        QuantProtectionOrder local = order();
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(55L);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), eq(55L), any(), any(), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());

        assertThrows(ProtectionOrderService.ProtectionConfirmationPendingException.class,
            () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        assertEquals("UNKNOWN", local.getStatus());
        assertEquals(55L, local.getExchangeOrderId());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void explicitlyAbsentIntentRetriesThePersistedClientId() {
        QuantProtectionOrder local = order();
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException()).thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        when(gateway.placeProtectionOrder(any())).thenReturn(new ExchangeGateway.ProtectionOrderResult(55L, local.getClientOrderId(), "NEW"));
        service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);
        verify(gateway).placeProtectionOrder(argThat(request -> local.getClientOrderId().equals(request.clientOrderId())));
        verify(mapper, never()).insert(any(QuantProtectionOrder.class));
    }

    @Test
    void canceledFirstTpAndManualReductionDoNotConfirmTakeProfit() {
        when(mapper.selectOne(any())).thenReturn(order());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "QFTP_test", BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        position.setQuantity(new BigDecimal("0.5"));
        assertFalse(service.isFirstTakeProfitFilled(1L, position, BigDecimal.ONE));
    }

    @Test
    void onlyFinishedProtectionWithRealExecutedQuantityConfirmsTakeProfit() {
        QuantProtectionOrder target = order();
        target.setQuantity(new BigDecimal("0.5"));
        when(mapper.selectOne(any())).thenReturn(target);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "QFTP_test", new BigDecimal("0.5"), "FINISHED", new BigDecimal("0.5")));
        position.setQuantity(new BigDecimal("0.5"));
        assertTrue(service.isFirstTakeProfitFilled(1L, position, BigDecimal.ONE));
    }

    @Test
    void triggeringFirstTpMustBlockLocalFallback() {
        QuantProtectionOrder local = order();
        local.setProtectionType("FIRST_TP");
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "QFTP_test", BigDecimal.ONE, "TRIGGERING", null));
        assertThrows(IllegalStateException.class, () -> service.isStrategyProtectionWorking(1L, position, "FIRST_TP", true));
    }

    @Test
    void failedCancellationAndEmptyOpenListCannotAuthorizePartialFallback() {
        position.setProtectionCycleKey("cycle-a");
        QuantProtectionOrder local = order();
        local.setPositionCycleKey("cycle-a");
        when(mapper.selectOne(any())).thenReturn(local);
        doThrow(new IllegalStateException("already triggered")).when(gateway).cancelProtectionOrder(any());
        when(gateway.queryProtectionOrders(any(), any())).thenReturn(List.of());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "QFTP_test", BigDecimal.ONE, "FINISHED", new BigDecimal("0.5")));
        assertFalse(service.cancelStrategyProtection(1L, position, "FIRST_TP"));
    }

    @Test
    void finishedFirstTpWaitsUntilPositionReflectsExecutedQuantity() {
        when(mapper.selectOne(any())).thenReturn(order());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "QFTP_test", new BigDecimal("0.5"), "FINISHED", new BigDecimal("0.5")));
        assertFalse(service.isFirstTakeProfitFilled(1L, position, BigDecimal.ONE));
    }

    @Test
    void hardStopReconcilesStalePreviousReferenceOnlyAfterExactExchangeTerminalConfirmation() {
        position.setProtectionCycleKey("cycle-test");
        QuantProtectionOrder previous = order();
        previous.setId(77L);
        previous.setCredentialId(1L);
        previous.setPositionId(10L);
        previous.setPositionCycleKey("cycle-test");
        previous.setPositionSide("LONG");
        previous.setProtectionType("HARD_STOP");
        previous.setClientOrderId("QHARD_stale");
        previous.setExchangeOrderId(44L);
        previous.setStopPrice(new BigDecimal("99"));
        previous.setStatus("CANCELED");
        previous.setExecutedQuantity(BigDecimal.ZERO);

        ProtectionTargetCoordinator coordinator = mock(ProtectionTargetCoordinator.class);
        ProtectionTargetCoordinator.Lease lease = mock(ProtectionTargetCoordinator.Lease.class);
        when(coordinator.acquire(eq(1L), any(QuantPosition.class), eq("HARD_STOP"))).thenReturn(lease);
        var targetState = new java.util.concurrent.atomic.AtomicReference<>(
            new ProtectionTargetCoordinator.State(2, 0, 0, 77L, null, 77L, BigDecimal.ONE, new BigDecimal("99"), "STOP_MARKET"));
        when(lease.state()).thenAnswer(call -> targetState.get());
        doAnswer(call -> {
            var old = targetState.get();
            Long orderId = call.<QuantProtectionOrder>getArgument(0).getId();
            targetState.set(new ProtectionTargetCoordinator.State(old.version(), old.stepIndex(), old.confirmedStep(),
                java.util.Objects.equals(old.currentOrderId(), orderId) ? null : old.currentOrderId(), old.pendingOrderId(),
                java.util.Objects.equals(old.previousOrderId(), orderId) ? null : old.previousOrderId(), old.quantity(), old.triggerPrice(), old.orderType()));
            return null;
        }).when(lease).markOrderTerminal(any(QuantProtectionOrder.class));
        doAnswer(call -> {
            assertNull(targetState.get().pendingOrderId());
            assertNull(targetState.get().previousOrderId());
            QuantProtectionOrder candidate = call.getArgument(0);
            candidate.setTargetVersion(targetState.get().version() + 1);
            java.util.function.Consumer<QuantProtectionOrder> insert = call.getArgument(3);
            insert.accept(candidate);
            return null;
        }).when(lease).prepare(any(QuantProtectionOrder.class), anyInt(),
            org.mockito.ArgumentMatchers.<QuantProtectionOrder>nullable(QuantProtectionOrder.class), any());

        var coordinatedService = new ProtectionOrderService(gateway, mapper, execution, coordinator);
        coordinatedService.setLiveOrderDispatcher(dispatcher);
        coordinatedService.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));
        when(mapper.selectById(77L)).thenReturn(previous);
        when(mapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryProtectionOrder(any(), eq(44L), eq("QHARD_stale"), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(44L, "QHARD_stale", BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        var submittedRequest = new java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest>();
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            ExchangeGateway.ProtectionOrderRequest request = call.getArgument(0);
            submittedRequest.set(request);
            return new ExchangeGateway.ProtectionOrderResult(55L, request.clientOrderId(), "NEW");
        });
        when(gateway.queryProtectionOrder(any(), eq(55L), any(), eq("BTCUSDT"), any())).thenAnswer(call -> {
            ExchangeGateway.ProtectionOrderRequest request = submittedRequest.get();
            return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, request.clientOrderId(), "NEW", "SELL", "BOTH",
                request.orderType(), request.quantity(), request.stopPrice(), Instant.now(), BigDecimal.ZERO, true, false, null, null, null, null, "CONTRACT_PRICE");
        });

        QuantProtectionOrder replacement = coordinatedService.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);

        assertEquals(8L, replacement.getId());
        assertNull(targetState.get().currentOrderId());
        assertNull(targetState.get().previousOrderId());
        verify(lease).markOrderTerminal(previous);
        verify(gateway).placeProtectionOrder(any());
    }

    @Test
    void alreadyConfirmedSameCycleHardStopCleansSupersededOrdersOnlyOnce() {
        position.setProtectionPolicyVersion(2);
        position.setProtectionCycleKey("same-cycle");
        QuantProtectionOrder local = order();
        local.setProtectionType("HARD_STOP");
        local.setPositionCycleKey("same-cycle");
        local.setClientOrderId("QHARD_test");
        ProtectionTargetCoordinator coordinator = mock(ProtectionTargetCoordinator.class);
        ProtectionTargetCoordinator.Lease lease = mock(ProtectionTargetCoordinator.Lease.class);
        when(coordinator.acquire(eq(1L), any(QuantPosition.class), eq("HARD_STOP"))).thenReturn(lease);
        when(lease.state()).thenReturn(new ProtectionTargetCoordinator.State(3, 0, 0, 7L, null, null,
            BigDecimal.ONE, new BigDecimal("99"), "STOP_MARKET"));
        var coordinatedService = new ProtectionOrderService(gateway, mapper, execution, coordinator);
        coordinatedService.setLiveOrderDispatcher(dispatcher);
        coordinatedService.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));
        when(mapper.selectList(any())).thenReturn(List.of(local), List.of());
        when(gateway.queryProtectionOrder(any(), any(), eq("QHARD_test"), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(local, 55L, "NEW", BigDecimal.ZERO));
        assertSame(local, coordinatedService.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(lease).confirmed(local, 0);
        verify(lease).cleaned();
        verify(lease).close();
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void fixedHardStopDoesNotMoveWithMarginFluctuation() {
        QuantProtectionOrder local = order();
        local.setPositionSide("LONG");
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        position.setMargin(new BigDecimal("12"));
        assertSame(local, service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void triggeredProtectionPersistsTerminalChildExecutionBeforeBlockingFurtherSync() {
        QuantProtectionOrder local = order();
        local.setProtectionType("HARD_STOP");
        local.setClientOrderId("QHARD_test");
        local.setPositionSide("SHORT");
        local.setPositionCycleKey("cycle-test");
        position.setPositionSide("SHORT");
        position.setProtectionCycleKey("cycle-test");
        local.setQuantity(BigDecimal.ONE);
        ProtectionTargetCoordinator coordinator = mock(ProtectionTargetCoordinator.class);
        ProtectionTargetCoordinator.Lease lease = mock(ProtectionTargetCoordinator.Lease.class);
        when(coordinator.acquire(eq(1L), any(QuantPosition.class), eq("HARD_STOP"))).thenReturn(lease);
        when(lease.state()).thenReturn(new ProtectionTargetCoordinator.State(2, 0, 0, null, null, 7L,
            BigDecimal.ONE, new BigDecimal("99"), "STOP_MARKET"));
        var coordinatedService = new ProtectionOrderService(gateway, mapper, execution, coordinator);
        coordinatedService.setLiveOrderDispatcher(dispatcher);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        Instant createdAt = Instant.now();
        var triggered = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, "QHARD_test", "TRIGGERED", "BUY", "SHORT", "STOP_MARKET",
            BigDecimal.ONE, new BigDecimal("99"), createdAt, null, false, false, 91L, new BigDecimal("98"), createdAt, createdAt, "CONTRACT_PRICE");
        var finished = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, "QHARD_test", "FINISHED", "BUY", "SHORT", "STOP_MARKET",
            BigDecimal.ONE, new BigDecimal("99"), createdAt, BigDecimal.ONE, false, false, 91L, new BigDecimal("98"), createdAt, createdAt, "CONTRACT_PRICE");
        when(gateway.queryProtectionOrder(any(), any(), eq("QHARD_test"), eq("BTCUSDT"),
            org.mockito.ArgumentMatchers.<Long>nullable(Long.class))).thenReturn(triggered, finished);
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 91L, "QHARD_test", "BUY", "MARKET", "FILLED",
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, Instant.now(), new BigDecimal("98"), "SHORT", false, Instant.now(), false);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(91L), isNull())).thenReturn(child, child);

        assertThrows(ProtectionOrderService.ProtectionExecutionPendingException.class,
            () -> coordinatedService.isStrategyProtectionWorking(1L, position, "HARD_STOP", true));

        assertEquals("FINISHED", local.getStatus());
        assertEquals(BigDecimal.ONE, local.getExecutedQuantity());
        verify(mapper).updateById(local);
        verify(lease).markOrderTerminal(local);
    }

    private record TriggeredRecoveryFixture(ProtectionOrderService service, QuantProtectionOrder local,
                                            ProtectionTargetCoordinator.Lease lease) { }

    private TriggeredRecoveryFixture triggeredRecoveryFixture(String childClientOrderId, String childStatus, String childExecutedQuantity) {
        return triggeredRecoveryFixture(childClientOrderId, childStatus, childExecutedQuantity, "601369", "300685", "300684");
    }

    private TriggeredRecoveryFixture triggeredRecoveryFixture(String childClientOrderId, String childStatus, String childExecutedQuantity,
                                                              String localQuantity, String algoQuantity, String priorExecutedQuantity) {
        String clientId = "QHARD_triggered";
        QuantProtectionOrder local = order();
        local.setId(7L);
        local.setCredentialId(1L);
        local.setPositionId(10L);
        local.setPositionCycleKey("cycle-triggered");
        local.setCreatedAtEpochMillis(1_795_170_673_115L);
        local.setSymbol("JCTUSDT");
        local.setClientOrderId(clientId);
        local.setExchangeOrderId(null);
        local.setProtectionType("HARD_STOP");
        local.setPositionSide("SHORT");
        local.setOrderType("STOP_MARKET");
        local.setQuantity(new BigDecimal(localQuantity));
        local.setStopPrice(new BigDecimal("0.0051900"));
        local.setExecutedQuantity(BigDecimal.ZERO);

        QuantProtectionOrder firstTp = new QuantProtectionOrder();
        firstTp.setId(6L);
        firstTp.setCredentialId(1L);
        firstTp.setPositionId(10L);
        firstTp.setPositionCycleKey("cycle-triggered");
        firstTp.setSymbol("JCTUSDT");
        firstTp.setPositionSide("SHORT");
        firstTp.setStatus("FINISHED");
        firstTp.setExecutedQuantity(new BigDecimal(priorExecutedQuantity));
        when(mapper.selectOne(any())).thenReturn(local);
        when(mapper.selectList(any())).thenReturn(List.of(firstTp));
        when(dispatcher.activeDispatch(1L, "JCTUSDT")).thenReturn(
            new LiveOrderDispatcher.ActiveDispatch(1L, "JCTUSDT", "cancel-key", "PROTECT_CANCEL", clientId, "UNKNOWN", null));

        Instant algoCreatedAt = Instant.parse("2026-11-20T10:31:13.115Z");
        BigDecimal algoQty = new BigDecimal(algoQuantity);
        var algo = new ExchangeGateway.ProtectionOrderSnapshot("JCTUSDT", 1000000282028535L, clientId, "FINISHED",
            "BUY", "SHORT", "STOP_MARKET", algoQty, new BigDecimal("0.0051900"), Instant.now(),
            algoQty, false, false, 271997586L, new BigDecimal("0.0052680"), algoCreatedAt, null, "CONTRACT_PRICE");
        when(gateway.queryProtectionOrder(any(), org.mockito.ArgumentMatchers.nullable(Long.class), eq(clientId), eq("JCTUSDT"), org.mockito.ArgumentMatchers.nullable(Long.class))).thenReturn(algo, algo);
        var child = new ExchangeGateway.OrderSnapshot("JCTUSDT", 271997586L, childClientOrderId, "BUY", "MARKET", childStatus,
            BigDecimal.ZERO, algoQty, new BigDecimal(childExecutedQuantity), Instant.now(), new BigDecimal("0.0052680"),
            "SHORT", false, Instant.now(), false);
        when(gateway.queryOrder(any(), eq("JCTUSDT"), eq(271997586L), isNull())).thenReturn(child);

        ProtectionTargetCoordinator coordinator = mock(ProtectionTargetCoordinator.class);
        ProtectionTargetCoordinator.Lease lease = mock(ProtectionTargetCoordinator.Lease.class);
        when(coordinator.acquire(eq(1L), any(QuantPosition.class), eq("HARD_STOP"))).thenReturn(lease);
        when(lease.state()).thenReturn(new ProtectionTargetCoordinator.State(2, 0, 0, 7L, null, null,
            algoQty, new BigDecimal("0.0051900"), "STOP_MARKET"));
        var coordinatedService = new ProtectionOrderService(gateway, mapper, execution, coordinator);
        coordinatedService.setLiveOrderDispatcher(dispatcher);
        ProtectionOrderJournalService journal = mock(ProtectionOrderJournalService.class);
        when(journal.priorProtectionExecutedAfter(eq(1L), same(local), any(), eq(algoCreatedAt)))
            .thenReturn(new BigDecimal(priorExecutedQuantity));
        org.springframework.test.util.ReflectionTestUtils.setField(coordinatedService, "protectionJournal", journal);
        when(dispatcher.recoveredFromExchange(1L, "JCTUSDT", "cancel-key", clientId, 1000000282028535L)).thenReturn(true);
        return new TriggeredRecoveryFixture(coordinatedService, local, lease);
    }

    @Test
    void priorProtectionFillBeforeCurrentAlgoCreationIsNotCounted() {
        var quantOrders = mock(org.dromara.quant.order.mapper.QuantOrderMapper.class);
        var journal = new ProtectionOrderJournalService(mapper, quantOrders, mock(org.dromara.quant.execution.StrategyOrderIntentService.class));
        QuantProtectionOrder current = new QuantProtectionOrder();
        current.setId(2L);
        current.setCredentialId(1L);
        current.setPositionId(20L);
        current.setPositionCycleKey("cycle-pippin");
        current.setSymbol("PIPPINUSDT");
        current.setPositionSide("SHORT");
        QuantProtectionOrder prior = new QuantProtectionOrder();
        prior.setId(1L);
        prior.setCredentialId(1L);
        prior.setPositionId(20L);
        prior.setPositionCycleKey("cycle-pippin");
        prior.setSymbol("PIPPINUSDT");
        prior.setPositionSide("SHORT");
        prior.setClientOrderId("QFTP_child");
        prior.setStatus("FINISHED");
        prior.setExecutedQuantity(new BigDecimal("118565"));
        org.dromara.quant.order.domain.QuantOrder childOrder = new org.dromara.quant.order.domain.QuantOrder();
        childOrder.setExchangeOrderId(1267534745L);
        childOrder.setClientOrderId("QFTP_child");
        childOrder.setIdempotencyKey("PROTECTION_CHILD:1:1267534745");
        childOrder.setStatus("FILLED");
        childOrder.setOriginalQuantity(new BigDecimal("118565"));
        childOrder.setExecutedQuantity(new BigDecimal("118565"));
        childOrder.setReduceOnly(false);
        childOrder.setClosePosition(false);
        childOrder.setSide("BUY");
        childOrder.setPositionSide("SHORT");
        childOrder.setExchangeCreatedAt(java.time.LocalDateTime.of(2026, 11, 20, 10, 30, 26, 59_000_000));
        when(quantOrders.selectList(any())).thenReturn(List.of(childOrder));

        BigDecimal executed = journal.priorProtectionExecutedAfter(1L, current, List.of(prior),
            Instant.parse("2026-11-20T10:31:13.115Z"));

        assertEquals(0, executed.compareTo(BigDecimal.ZERO));
    }

    @Test
    void onlyVerifiedProtectionChildCreatedAfterCurrentAlgoExplainsQuantityReduction() {
        var quantOrders = mock(org.dromara.quant.order.mapper.QuantOrderMapper.class);
        var journal = new ProtectionOrderJournalService(mapper, quantOrders, mock(org.dromara.quant.execution.StrategyOrderIntentService.class));
        QuantProtectionOrder current = new QuantProtectionOrder();
        current.setId(2L);
        current.setCredentialId(1L);
        current.setPositionId(20L);
        current.setPositionCycleKey("cycle-pippin");
        current.setSymbol("PIPPINUSDT");
        current.setPositionSide("SHORT");
        QuantProtectionOrder prior = new QuantProtectionOrder();
        prior.setId(1L);
        prior.setCredentialId(1L);
        prior.setPositionId(20L);
        prior.setPositionCycleKey("cycle-pippin");
        prior.setSymbol("PIPPINUSDT");
        prior.setPositionSide("SHORT");
        prior.setClientOrderId("QFTP_child");
        prior.setStatus("FINISHED");
        prior.setExecutedQuantity(new BigDecimal("300684"));
        org.dromara.quant.order.domain.QuantOrder childOrder = new org.dromara.quant.order.domain.QuantOrder();
        childOrder.setExchangeOrderId(1267534745L);
        childOrder.setClientOrderId("QFTP_child");
        childOrder.setIdempotencyKey("PROTECTION_CHILD:1:1267534745");
        childOrder.setStatus("FILLED");
        childOrder.setOriginalQuantity(new BigDecimal("300684"));
        childOrder.setExecutedQuantity(new BigDecimal("300684"));
        childOrder.setReduceOnly(false);
        childOrder.setClosePosition(false);
        childOrder.setSide("BUY");
        childOrder.setPositionSide("SHORT");
        childOrder.setExchangeCreatedAt(java.time.LocalDateTime.of(2026, 11, 20, 10, 31, 14));
        when(quantOrders.selectList(any())).thenReturn(List.of(childOrder));

        BigDecimal executed = journal.priorProtectionExecutedAfter(1L, current, List.of(prior),
            Instant.parse("2026-11-20T10:31:13.115Z"));

        assertEquals(0, executed.compareTo(new BigDecimal("300684")));
    }

    @Test
    void journalRejectsFullAlgoQuantityWhenPriorProtectionFillsWouldOverrunPosition() {
        var quantOrders = mock(org.dromara.quant.order.mapper.QuantOrderMapper.class);
        var journal = new ProtectionOrderJournalService(mapper, quantOrders, mock(org.dromara.quant.execution.StrategyOrderIntentService.class));
        QuantProtectionOrder local = new QuantProtectionOrder();
        local.setId(2L);
        local.setCredentialId(1L);
        local.setStrategyId(11L);
        local.setStrategyInstanceId(12L);
        local.setPositionId(20L);
        local.setPositionCycleKey("cycle-pippin");
        local.setSymbol("PIPPINUSDT");
        local.setPositionSide("SHORT");
        local.setClientOrderId("QSTEP_test");
        local.setProtectionType("STEP_TP");
        local.setOrderType("STOP_MARKET");
        local.setQuantity(new BigDecimal("118565"));
        local.setStopPrice(new BigDecimal("0.005"));
        ExchangeGateway.ProtectionOrderSnapshot actual = new ExchangeGateway.ProtectionOrderSnapshot(
            "PIPPINUSDT", 33L, "QSTEP_test", "FINISHED", "BUY", "SHORT", "STOP_MARKET",
            new BigDecimal("118565"), new BigDecimal("0.005"), Instant.now(), new BigDecimal("118565"),
            false, false, 44L, new BigDecimal("0.0049"), Instant.parse("2026-11-20T10:31:13.115Z"), null, "CONTRACT_PRICE");
        ExchangeGateway.OrderSnapshot child = new ExchangeGateway.OrderSnapshot(
            "PIPPINUSDT", 44L, "QSTEP_test", "BUY", "MARKET", "FILLED", BigDecimal.ZERO,
            new BigDecimal("118565"), new BigDecimal("118565"), Instant.now(), new BigDecimal("0.0049"),
            "SHORT", false, Instant.now(), false);
        when(quantOrders.selectOne(any())).thenReturn(null);
        when(quantOrders.insert(any(org.dromara.quant.order.domain.QuantOrder.class))).thenReturn(1);

        assertThrows(IllegalStateException.class, () -> journal.bindChild(new ExchangeGateway.Credential("key", "secret", "HMAC", "TESTNET"),
            local, actual, child, new BigDecimal("118565")));
        verify(quantOrders, never()).insert(any(org.dromara.quant.order.domain.QuantOrder.class));
    }

    @Test
    void exactAlgoQuantityIsAcceptedWhenNoEarlierProtectionFillExists() {
        var fixture = triggeredRecoveryFixture("QHARD_triggered", "FILLED", "118565", "118565", "118565", "0");

        assertTrue(fixture.service().recoverDispatchBeforeStrategyStart(1L, "JCTUSDT"));

        assertEquals("FINISHED", fixture.local().getStatus());
        assertEquals(new BigDecimal("118565"), fixture.local().getExecutedQuantity());
        verify(dispatcher).recoveredFromExchange(1L, "JCTUSDT", "cancel-key", "QHARD_triggered", 1000000282028535L);
    }

    @Test
    void fullyFilledTriggeredAlgoPersistsChildExecutionAndReleasesExactDispatchGate() {
        var fixture = triggeredRecoveryFixture("QHARD_triggered", "FILLED", "300685");

        assertTrue(fixture.service().recoverDispatchBeforeStrategyStart(1L, "JCTUSDT"));

        assertEquals(1000000282028535L, fixture.local().getExchangeOrderId());
        assertEquals("FINISHED", fixture.local().getStatus());
        assertEquals(new BigDecimal("300685"), fixture.local().getExecutedQuantity());
        verify(mapper).updateById(fixture.local());
        verify(fixture.lease()).markOrderTerminal(fixture.local());
        verify(dispatcher).recoveredFromExchange(1L, "JCTUSDT", "cancel-key", "QHARD_triggered", 1000000282028535L);
    }

    @Test
    void triggeredAlgoAcceptsIndependentChildClientOrderIdWhenActualOrderIdMatches() {
        var fixture = triggeredRecoveryFixture("exchange-generated-child-id", "FILLED", "300685");

        assertTrue(fixture.service().recoverDispatchBeforeStrategyStart(1L, "JCTUSDT"));

        assertEquals("FINISHED", fixture.local().getStatus());
        assertEquals(new BigDecimal("300685"), fixture.local().getExecutedQuantity());
        verify(mapper).updateById(fixture.local());
        verify(dispatcher).recoveredFromExchange(1L, "JCTUSDT", "cancel-key",
            "QHARD_triggered", 1000000282028535L);
    }

    @Test
    void triggeredAlgoWithChildOrderIdDifferentFromActualOrderIdRemainsBlocked() {
        var fixture = triggeredRecoveryFixture("exchange-generated-child-id", "FILLED", "300685");
        var wrongChild = new ExchangeGateway.OrderSnapshot("JCTUSDT", 271997587L, "exchange-generated-child-id",
            "BUY", "MARKET", "FILLED", BigDecimal.ZERO, new BigDecimal("300685"),
            new BigDecimal("300685"), Instant.now(), new BigDecimal("0.0052680"),
            "SHORT", false, Instant.now(), false);
        when(gateway.queryOrder(any(), eq("JCTUSDT"), eq(271997586L), isNull())).thenReturn(wrongChild);

        assertFalse(fixture.service().recoverDispatchBeforeStrategyStart(1L, "JCTUSDT"));

        verify(mapper, never()).updateById(fixture.local());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
    }

    @Test
    void reducedAlgoQuantityWithoutPriorProtectionFillEvidenceRemainsBlocked() {
        var fixture = triggeredRecoveryFixture("QHARD_triggered", "FILLED", "300685");
        when(mapper.selectList(any())).thenReturn(List.of());

        assertFalse(fixture.service().recoverDispatchBeforeStrategyStart(1L, "JCTUSDT"));

        verify(mapper, never()).updateById(fixture.local());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
    }

    @Test
    void triggeredAlgoWithPartialChildFillRemainsBlocked() {
        var fixture = triggeredRecoveryFixture("QHARD_triggered", "PARTIALLY_FILLED", "100000");

        assertFalse(fixture.service().recoverDispatchBeforeStrategyStart(1L, "JCTUSDT"));

        verify(mapper, never()).updateById(fixture.local());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
    }

    @Test
    void definitelyNotSentStepTargetReusesItsPersistedClientAlgoId() {
        position.setProtectionCycleKey("cycle-test");
        QuantProtectionOrder notSent = order();
        notSent.setId(77L);
        notSent.setCredentialId(1L);
        notSent.setPositionCycleKey("cycle-test");
        notSent.setPositionSide("LONG");
        notSent.setProtectionType("STEP_TP");
        notSent.setOrderType("STOP_MARKET");
        notSent.setClientOrderId("QSTEP_retry");
        notSent.setExchangeOrderId(null);
        notSent.setQuantity(BigDecimal.ONE);
        notSent.setStopPrice(new BigDecimal("99"));
        notSent.setStepIndex(1);
        notSent.setTargetVersion(1L);
        notSent.setExecutedQuantity(BigDecimal.ZERO);
        notSent.setStatus("NOT_SENT");

        java.util.concurrent.atomic.AtomicInteger queryCount = new java.util.concurrent.atomic.AtomicInteger();
        when(mapper.selectList(any())).thenAnswer(call -> switch (queryCount.getAndIncrement()) {
            case 1 -> List.of(notSent);
            default -> List.of();
        });
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(66L, "QSTEP_retry", BigDecimal.ONE, "NEW", null));

        service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(new org.dromara.quant.strategy.ProtectionSignal("STEP_TP", "STOP_MARKET",
            BigDecimal.ONE, org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("99"), "test", 1)), true);

        verify(gateway).placeProtectionOrder(argThat(request -> "QSTEP_retry".equals(request.clientOrderId())));
        verify(mapper, never()).insert(any(QuantProtectionOrder.class));
        verify(mapper, atLeastOnce()).updateById(same(notSent));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"LONG,false", "SHORT,false", "LONG,true", "SHORT,true"})
    void testnetFullStepAlreadyExecutedDoesNotMountAgainBeforePositionSettlement(String direction, boolean rejected) {
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"));
        position.setPositionSide(direction);
        var filled = terminalFullStep();
        var unsent = scopedStop("STEP_TP", "99");
        unsent.setId(8L);
        unsent.setExchangeOrderId(null);
        unsent.setStatus("REJECTED");
        var rows = rejected ? List.of(filled, unsent) : List.of(filled);
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, rows));
        for (int i = 0; i < 2; i++) {
            assertThrows(ProtectionOrderService.ConfirmedFullProtectionSettlementPendingException.class,
                () -> service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(stopSignal("STEP_TP", "99")), true));
        }
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
        verify(mapper, never()).insert(any(QuantProtectionOrder.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"older-cycle", "other-account", "other-position", "other-side",
        "partial", "quantity-changed", "missing-exchange-id", "missing-child", "missing-price", "not-terminal", "other-type"})
    void onlyExactFullStepForCurrentCycleBlocksRemount(String change) {
        var filled = terminalFullStep();
        switch (change) {
            case "older-cycle" -> filled.setPositionCycleKey("previous-cycle");
            case "other-account" -> filled.setCredentialId(2L);
            case "other-position" -> filled.setPositionId(11L);
            case "other-side" -> filled.setPositionSide("SHORT");
            case "partial" -> filled.setExecutedQuantity(new BigDecimal("0.5"));
            case "quantity-changed" -> position.setQuantity(new BigDecimal("0.5"));
            case "missing-exchange-id" -> filled.setExchangeOrderId(null);
            case "missing-child" -> filled.setChildCreatedAtEpochMillis(null);
            case "missing-price" -> filled.setActualFillPrice(null);
            case "not-terminal" -> filled.setStatus("CANCELED");
            case "other-type" -> filled.setProtectionType("FIRST_TP");
        }
        when(mapper.selectList(any())).thenReturn(List.of(filled));
        assertDoesNotThrow(() -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,
            "requireNoSettlingFullStep", 1L, position));
    }

    private QuantProtectionOrder terminalFullStep() {
        var filled = scopedStop("STEP_TP", "99");
        filled.setStatus("FINISHED");
        filled.setExecutedQuantity(BigDecimal.ONE);
        filled.setTriggerTimeEpochMillis(1000L);
        filled.setChildCreatedAtEpochMillis(1001L);
        filled.setActualFillPrice(new BigDecimal("99"));
        return filled;
    }

    @Test
    void stepStopNeverMovesBackwards() {
        QuantProtectionOrder local = order();
        local.setPositionSide("LONG");
        local.setProtectionType("STEP_TP");
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(new org.dromara.quant.strategy.ProtectionSignal("STEP_TP", "STOP_MARKET", BigDecimal.ONE,
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("98"), "test")), true);
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void shortStepStopNeverMovesBackwards() {
        position.setPositionSide("SHORT");
        QuantProtectionOrder local = order();
        local.setPositionSide("SHORT");
        local.setProtectionType("STEP_TP");
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "NEW",
            "BUY", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), null, true, false, null, null, null, null, "CONTRACT_PRICE"));
        service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(new org.dromara.quant.strategy.ProtectionSignal("STEP_TP", "STOP_MARKET", BigDecimal.ONE,
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("100"), "test")), true);
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void localStopFailureDoesNotSkipStepProtectionAndKeepsFailureVisible() {
        QuantProtectionOrder unknownLocalStop = order();
        unknownLocalStop.setProtectionType("LOCAL_STOP");
        unknownLocalStop.setStatus("UNKNOWN");
        when(mapper.selectOne(any())).thenReturn(unknownLocalStop).thenReturn(null);
        when(mapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("LOCAL_STOP status unknown")).thenAnswer(call -> new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 56L, call.getArgument(2), "NEW", "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), null, true, false, null, null, null, null, "CONTRACT_PRICE"));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(56L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));

        assertThrows(IllegalStateException.class, () -> service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(new org.dromara.quant.strategy.ProtectionSignal(
            "LOCAL_STOP", "STOP_MARKET", BigDecimal.ONE, org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal("95"), "test"),
            new org.dromara.quant.strategy.ProtectionSignal("STEP_TP", "STOP_MARKET", BigDecimal.ONE, org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT,
                new BigDecimal("99"), "test", 2)), true));

        verify(gateway).placeProtectionOrder(argThat(request -> request.clientOrderId().startsWith("QSTEP_")));
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void explicitlyAbsentFirstTpDoesNotAbortPositionRecovery() {
        when(mapper.selectOne(any())).thenReturn(order());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());
        assertFalse(service.isFirstTakeProfitFilled(1L, position, BigDecimal.ONE));
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void protectionUsesActualEnvironmentRuleInsteadOfLocalSymbolRule() {
        when(gateway.queryTradingRuleForProtection(any(), any())).thenReturn(new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.1"), BigDecimal.ONE, BigDecimal.ONE,
            BigDecimal.ONE, "TRADING"));
        position.setQuantity(new BigDecimal("11233"));
        when(gateway.placeProtectionOrder(any())).thenAnswer(i -> new ExchangeGateway.ProtectionOrderResult(55L,
            i.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(i -> snapshot(55L, i.getArgument(2), new BigDecimal("5616"), "NEW", null));
        service.syncStrategyProtections(1L, position, position.getQuantity(), List.of(new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "STOP_MARKET", new BigDecimal(
            "0.5"), org.dromara.quant.strategy.ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("99"), "test")), true);
        verify(gateway).placeProtectionOrder(argThat(r -> r.quantity().compareTo(new BigDecimal("5616")) == 0));
        verify(execution, never()).requireSymbol(any());
        verify(gateway, times(1)).queryTradingRuleForProtection(any(), eq("BTCUSDT"));
    }

    @Test
    void absentRetryPersistsNormalizedQuantityBeforeResendingSameId() {
        QuantProtectionOrder local = order();
        local.setStatus("UNKNOWN");
        local.setQuantity(new BigDecimal("1.5"));
        local.setPositionSide("LONG");
        local.setExchangeOrderId(null);
        position.setQuantity(new BigDecimal("2"));
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryTradingRuleForProtection(any(), any())).thenReturn(new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 0, new BigDecimal("0.01"), BigDecimal.ONE, BigDecimal.ONE,
            BigDecimal.ONE, "TRADING"));
        when(mapper.updateById(any(QuantProtectionOrder.class))).thenReturn(1);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException()).thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        when(gateway.placeProtectionOrder(any())).thenAnswer(i -> {
            assertEquals(0, local.getQuantity().compareTo(BigDecimal.ONE));
            verify(mapper, atLeastOnce()).updateById(local);
            throw new IllegalStateException("timeout after submit");
        });
        assertThrows(IllegalStateException.class, () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(gateway).placeProtectionOrder(argThat(r -> r.clientOrderId().equals(local.getClientOrderId()) && r.quantity().compareTo(BigDecimal.ONE) == 0));
        assertEquals("UNKNOWN", local.getStatus());
    }

    @Test
    void definiteRejectionIsNotRecordedAsUnknown() {
        when(gateway.placeProtectionOrder(any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.OrderRejectedException(-4023, "step"));
        assertThrows(IllegalStateException.class, () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(mapper, atLeastOnce()).updateById(argThat((QuantProtectionOrder o) -> "REJECTED".equals(o.getStatus())));
    }

    @Test
    void duplicateClientIdMustConfirmOriginalIntentWithoutAnotherSubmission() {
        when(gateway.placeProtectionOrder(any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ExchangeRequestException("PLACE_PROTECTION_ORDER", 400, -4116,
            "ClientOrderId is duplicated"));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(invocation -> snapshot(55L, invocation.getArgument(2), BigDecimal.ONE, "NEW", null));
        var result = service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);
        assertEquals("WORKING", result.getStatus());
        assertEquals(55L, result.getExchangeOrderId());
        verify(gateway, times(1)).placeProtectionOrder(any());
        verify(mapper, times(1)).insert(any(QuantProtectionOrder.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void duplicateSubmissionWithUnconfirmedFieldsMustRemainUnknown(boolean queryFails) {
        when(gateway.placeProtectionOrder(any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ExchangeRequestException("PLACE_PROTECTION_ORDER", 400, -4116,
            "ClientOrderId is duplicated"));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            if (queryFails) {
                throw new IllegalStateException("query timeout");
            }
            return snapshot(55L, invocation.getArgument(2), new BigDecimal("2"), "NEW", null);
        });
        assertThrows(IllegalStateException.class, () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        verify(mapper, atLeastOnce()).updateById(argThat((QuantProtectionOrder o) -> "UNKNOWN".equals(o.getStatus())));
        verify(gateway, times(1)).placeProtectionOrder(any());
    }

    @Test
    void recoveredIntentDuplicateSubmissionMustQuerySameClientId() {
        var local = order();
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException()).thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        when(gateway.placeProtectionOrder(any())).thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ExchangeRequestException("PLACE_PROTECTION_ORDER", 400, -4116,
            "ClientOrderId is duplicated"));
        assertEquals(local, service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        assertEquals("WORKING", local.getStatus());
        verify(gateway, times(1)).placeProtectionOrder(argThat(r -> r.clientOrderId().equals(local.getClientOrderId())));
        verify(mapper, never()).insert(any(QuantProtectionOrder.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"TESTNET", "LIVE"})
    void hardStopUsesSameCalculationAndActualEnvironment(String mode) {
        position.setMargin(new BigDecimal("30")); // 追加保证金不改变冻结杠杆回报率触发价。
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", mode));
        when(gateway.placeProtectionOrder(any())).thenAnswer(invocation -> new ExchangeGateway.ProtectionOrderResult(55L,
            invocation.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(invocation -> snapshot(55L, invocation.getArgument(2), BigDecimal.ONE, "NEW", null));
        var result = service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);
        assertEquals("WORKING", result.getStatus());
        verify(gateway).placeProtectionOrder(argThat(r -> mode.equals(r.credential().runMode()) && r.live() && r.quantity().compareTo(BigDecimal.ONE) == 0 && r.stopPrice().compareTo(new BigDecimal("99")) == 0));
    }

    @Test
    void partialFinishedFirstProfitCannotEnableStep() {
        when(mapper.selectOne(any())).thenReturn(order());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "QFTP_test", BigDecimal.ONE, "FINISHED", new BigDecimal("0.2")));
        position.setQuantity(new BigDecimal("0.8"));
        assertFalse(service.isFirstTakeProfitFilled(1L, position, BigDecimal.ONE));
    }

    @Test
    void absentFirstProfitKeepsOriginalIntentAndConfirmedExecutionPending() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder local = order();
        local.setProtectionType("FIRST_TP");
        local.setOrderType("TAKE_PROFIT_MARKET");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        local.setCreatedAtEpochMillis(Instant.now().minusSeconds(60).toEpochMilli());
        local.setExecutedQuantity(new BigDecimal("0.15"));
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), isNull(), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());

        assertThrows(ProtectionOrderService.ProtectionExecutionPendingException.class,
            () -> service.firstTakeProfitExecutedQuantity(1L, position));
        assertThrows(ProtectionOrderService.ProtectionExecutionPendingException.class,
            () -> service.firstTakeProfitExecutedQuantity(1L, position));

        assertEquals("UNKNOWN", local.getStatus());
        assertEquals(0, new BigDecimal("0.15").compareTo(local.getExecutedQuantity()));
        verify(gateway, times(2)).queryProtectionOrder(any(), isNull(), eq(local.getClientOrderId()), eq("BTCUSDT"), any());
        verify(mapper, never()).updateById(local);
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void explicitlyAbsentFirstProfitRemainsUnknownWhileCreateTicketIsActive() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder local = order();
        local.setProtectionType("FIRST_TP");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        local.setCreatedAtEpochMillis(Instant.now().minusSeconds(60).toEpochMilli());
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE"))
            .thenReturn("pending-create-ticket");
        when(gateway.queryProtectionOrder(any(), isNull(), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());

        assertThrows(ProtectionOrderService.ProtectionExecutionPendingException.class,
            () -> service.firstTakeProfitExecutedQuantity(1L, position));

        assertEquals("UNKNOWN", local.getStatus());
        verify(mapper, never()).updateById(any(QuantProtectionOrder.class));
    }

    @Test
    void exactFirstProfitTerminalFactMustPersistBeforeContinuing() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder local = order();
        local.setProtectionType("FIRST_TP");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), isNull(), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        when(mapper.updateById(local)).thenReturn(0);

        assertThrows(IllegalStateException.class, () -> service.firstTakeProfitExecutedQuantity(1L, position));
        verify(mapper).updateById(local);
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"WORKING", "MISSING"})
    void absentAcceptedFirstProfitCannotRehangAndLaterExactTerminalRecovers(String status) {
        position.setProtectionPolicyVersion(2);
        var existing = scopedStop("FIRST_TP", "101");
        existing.setStatus(status);
        existing.setOrderType("TAKE_PROFIT_MARKET");
        existing.setQuantity(BigDecimal.ONE);
        existing.setExecutedQuantity(BigDecimal.ZERO);
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(existing)));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(existing.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException())
            .thenReturn(new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, existing.getClientOrderId(), "CANCELED",
                "SELL", "BOTH", "TAKE_PROFIT_MARKET", BigDecimal.ONE, new BigDecimal("101"), Instant.now(), BigDecimal.ZERO, true, false, null, null, null, null, "CONTRACT_PRICE"));

        assertThrows(ProtectionOrderService.ProtectionExecutionPendingException.class,
            () -> service.syncStrategyProtections(1L, position, BigDecimal.ONE,
                List.of(new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET", BigDecimal.ONE,
                    org.dromara.quant.strategy.ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("101"), "first profit")),
                null, BigDecimal.ZERO, true));
        assertEquals(status, existing.getStatus());
        verify(gateway, never()).placeProtectionOrder(any());
        verify(mapper, never()).updateById(existing);

        assertEquals(0, BigDecimal.ZERO.compareTo(service.firstTakeProfitExecutedQuantity(1L, position)));
        assertEquals("CANCELED", existing.getStatus());
        verify(mapper).updateById(existing);
    }

    @Test
    void legacyHistoricallyMissingFirstProfitMustRecoverBeforeRehanging() {
        var existing = scopedStop("FIRST_TP", "101");
        existing.setStatus("MISSING");
        existing.setOrderType("TAKE_PROFIT_MARKET");
        existing.setQuantity(BigDecimal.ONE);
        existing.setExecutedQuantity(BigDecimal.ZERO);
        when(mapper.selectCount(any())).thenReturn(1L);
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(existing)));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(existing.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException())
            .thenReturn(snapshot(existing, 55L, "FINISHED", BigDecimal.ONE));

        var signal = new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET", BigDecimal.ONE,
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("101"), "first profit");
        assertThrows(ProtectionOrderService.ProtectionExecutionPendingException.class,
            () -> service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(signal), null, null, true));
        assertEquals("MISSING", existing.getStatus());
        service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(signal), null, null, true);
        assertEquals("FINISHED", existing.getStatus());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void absentPreviouslyProvedZeroFillTerminalFirstProfitIsStillTerminal() {
        position.setProtectionCycleKey("cycle");
        var local = order();
        local.setProtectionType("FIRST_TP");
        local.setStatus("CANCELED");
        local.setExecutedQuantity(BigDecimal.ZERO);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(mapper.ownerPlugin(local.getId())).thenReturn("kline_slope_rate");
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());

        assertEquals(0, BigDecimal.ZERO.compareTo(service.firstTakeProfitExecutedQuantity(1L, position)));
        assertEquals("CANCELED", local.getStatus());
        verify(mapper, never()).updateById(local);
    }

    @Test
    void firstProfitProgressAccumulatesDistinctOrdersButNotRepeatedQueries() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder one = order();
        one.setClientOrderId("one");
        one.setExecutedQuantity(BigDecimal.ZERO);
        QuantProtectionOrder two = order();
        two.setId(8L);
        two.setClientOrderId("two");
        two.setExchangeOrderId(56L);
        two.setExecutedQuantity(BigDecimal.ZERO);
        when(mapper.selectList(any())).thenReturn(List.of(one, two));
        when(gateway.queryProtectionOrder(any(), eq(55L), any(), any(), any())).thenReturn(snapshot(55L, "one", BigDecimal.ONE, "CANCELED", new BigDecimal("0.2")));
        when(gateway.queryProtectionOrder(any(), eq(56L), any(), any(), any())).thenReturn(snapshot(56L, "two", BigDecimal.ONE, "FINISHED", new BigDecimal("0.3")));
        assertEquals(0, new BigDecimal("0.5").compareTo(service.firstTakeProfitExecutedQuantity(1L, position)));
        assertEquals(0, new BigDecimal("0.5").compareTo(service.firstTakeProfitExecutedQuantity(1L, position)));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"CANCELED", "NEW"})
    void unexecutableResidualFirstProfitDoesNotRehangOrCancelWorkingOrder(String status) {
        position.setProtectionPolicyVersion(2);
        position.setQuantity(new BigDecimal("0.8"));
        var existing = scopedStop("FIRST_TP", "101");
        existing.setOrderType("TAKE_PROFIT_MARKET");
        existing.setQuantity(BigDecimal.ONE);
        existing.setExecutedQuantity(new BigDecimal("0.7"));
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(existing)));
        when(gateway.queryTradingRuleForProtection(any(), any())).thenReturn(new ExchangeGateway.SymbolRule("BTCUSDT", "USDT", 2, 1,
            new BigDecimal("0.01"), new BigDecimal("0.1"), new BigDecimal("0.1"),
            new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ONE, "TRADING",
            BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("0.5"), new BigDecimal("0.5")));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(existing.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(existing, 55L, status, new BigDecimal("0.7")));

        service.syncStrategyProtections(1L, position, new BigDecimal("2"),
            List.of(new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET", new BigDecimal("0.5"),
                org.dromara.quant.strategy.ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("101"), "first profit")),
            new BigDecimal("0.3"), BigDecimal.ZERO, true);
        assertEquals(0, new BigDecimal("0.7").compareTo(existing.getExecutedQuantity()));
        assertEquals("NEW".equals(status) ? "WORKING" : status, existing.getStatus());
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void completedNativeFirstProfitWithUnsettledHedgeRemainderRequestsRecoveryNotAReplacement() {
        position.setProtectionPolicyVersion(3);
        position.setQuantity(new BigDecimal("2"));
        var existing = scopedStop("FIRST_TP", "101");
        existing.setOrderType("TAKE_PROFIT_MARKET");
        existing.setWorkingType("MARK_PRICE");
        existing.setQuantity(BigDecimal.ONE);
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(existing)));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(existing.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(existing, 55L, "FINISHED", BigDecimal.ONE));
        var signal = new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET", new BigDecimal("0.5"),
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("101"), "first profit");
        assertThrows(ProtectionOrderService.ProtectionExecutionPendingException.class, () ->
            service.syncStrategyProtections(1L, position, new BigDecimal("2"), List.of(signal), BigDecimal.ONE, BigDecimal.ZERO, true, true));
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
        assertEquals("FINISHED", existing.getStatus());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"FINISHED,1,true,1", "FINISHED,0.9,false,1", "TRIGGERED,1,true,2"})
    void hedgeFirstProfitReusesOnlyIndependentTerminalAlgoAndChildEvidence(String rawStatus, String rawExecuted,
                                                                            boolean accepted, int expectedReads) {
        position.setProtectionPolicyVersion(3);
        var local = scopedStop("FIRST_TP", "101");
        local.setOrderType("TAKE_PROFIT_MARKET");
        local.setWorkingType("MARK_PRICE");
        local.setQuantity(BigDecimal.ONE);
        local.setExecutedQuantity(BigDecimal.ZERO);
        Instant created = Instant.now().minusSeconds(2);
        Instant triggered = Instant.now();
        var raw = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), rawStatus,
            "SELL", "LONG", "TAKE_PROFIT_MARKET", BigDecimal.ONE, new BigDecimal("101"), triggered,
            new BigDecimal(rawExecuted), false, false, 777L, new BigDecimal("101"), created, triggered, "MARK_PRICE");
        var terminal = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED",
            "SELL", "LONG", "TAKE_PROFIT_MARKET", BigDecimal.ONE, new BigDecimal("101"), triggered,
            new BigDecimal(rawExecuted), false, false, 777L, new BigDecimal("101"), created, triggered, "MARK_PRICE");
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 777L, "child", "SELL", "MARKET", "FILLED",
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, triggered, new BigDecimal("101"), "LONG", false, triggered, false);
        when(mapper.ownerPlugin(local.getId())).thenReturn("dual_hedge_slope");
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(raw, terminal);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(777L), isNull())).thenReturn(child);

        if (accepted) {
            assertEquals(0, BigDecimal.ONE.compareTo(service.firstTakeProfitExecutedQuantity(1L, position)));
            assertEquals("FINISHED", local.getStatus());
            assertEquals(triggered.toEpochMilli(), local.getTriggerTimeEpochMillis());
            if (expectedReads == 1) verify(mapper, times(1)).updateById(local);
        } else {
            // The merged snapshot would report the child's 1, masking the raw Algo's mismatching 0.9.
            assertThrows(IllegalStateException.class, () -> service.firstTakeProfitExecutedQuantity(1L, position));
            verify(mapper, never()).updateById(local);
        }
        verify(gateway, times(expectedReads)).queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any());
        verify(gateway, times(expectedReads)).queryOrder(any(), eq("BTCUSDT"), eq(777L), isNull());
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void firstProfitSyncReusesItsVerifiedActiveSnapshotInsteadOfQueryingTheSameAlgoTwice() {
        position.setProtectionPolicyVersion(2);
        var existing = scopedStop("FIRST_TP", "101");
        existing.setOrderType("TAKE_PROFIT_MARKET");
        existing.setQuantity(BigDecimal.ONE);
        existing.setExecutedQuantity(BigDecimal.ZERO);
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(existing)));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(existing.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, existing.getClientOrderId(), "NEW",
                "SELL", "BOTH", "TAKE_PROFIT_MARKET", BigDecimal.ONE, new BigDecimal("101"), Instant.now(), null, true, false, null, null, null, null, "CONTRACT_PRICE"));
        when(dispatcher.recoverVerifiedProtection(1L, "BTCUSDT", existing.getClientOrderId(), "PROTECT_CREATE", 55L)).thenReturn(true);

        assertTrue(service.syncStrategyProtections(1L, position, BigDecimal.ONE,
            List.of(new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET", BigDecimal.ONE,
                org.dromara.quant.strategy.ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("101"), "first profit")),
            null, BigDecimal.ZERO, true, true));

        verify(gateway, times(1)).queryProtectionOrder(any(), eq(55L), eq(existing.getClientOrderId()), eq("BTCUSDT"), any());
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void concurrentFirstProfitChecksShareOneExchangeQuery() throws Exception {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder local = order();
        local.setExecutedQuantity(BigDecimal.ZERO);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        var queryStarted = new java.util.concurrent.CountDownLatch(1);
        var releaseQuery = new java.util.concurrent.CountDownLatch(1);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> {
            queryStarted.countDown();
            assertTrue(releaseQuery.await(3, java.util.concurrent.TimeUnit.SECONDS));
            return snapshot(55L, call.getArgument(2), BigDecimal.ONE, "NEW", BigDecimal.ZERO);
        });

        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> service.firstTakeProfitExecutedQuantity(1L, position));
            assertTrue(queryStarted.await(3, java.util.concurrent.TimeUnit.SECONDS));
            var secondThread = new java.util.concurrent.atomic.AtomicReference<Thread>();
            var secondStarted = new java.util.concurrent.CountDownLatch(1);
            var second = executor.submit(() -> {
                secondThread.set(Thread.currentThread());
                secondStarted.countDown();
                return service.firstTakeProfitExecutedQuantity(1L, position);
            });
            assertTrue(secondStarted.await(3, java.util.concurrent.TimeUnit.SECONDS));
            long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
            while (secondThread.get().getState() != Thread.State.WAITING && System.nanoTime() < waitDeadline) {
                Thread.yield();
            }
            assertEquals(Thread.State.WAITING, secondThread.get().getState());
            releaseQuery.countDown();

            assertEquals(0, BigDecimal.ZERO.compareTo(first.get(3, java.util.concurrent.TimeUnit.SECONDS)));
            assertEquals(0, BigDecimal.ZERO.compareTo(second.get(3, java.util.concurrent.TimeUnit.SECONDS)));
            verify(mapper, times(1)).selectList(any());
            verify(gateway, times(1)).queryProtectionOrder(any(), any(), any(), any(), any());
        } finally {
            releaseQuery.countDown();
            executor.shutdownNow();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"NOT_SENT", "PREPARED", "REJECTED"})
    void firstProfitNeverSentIntentsContributeZeroWithoutExchangeLookup(String status) {
        QuantProtectionOrder local = order();
        local.setStatus(status);
        local.setExchangeOrderId(null);
        local.setExecutedQuantity(BigDecimal.ZERO);
        when(mapper.selectList(any())).thenReturn(List.of(local));

        assertEquals(0, BigDecimal.ZERO.compareTo(service.firstTakeProfitExecutedQuantity(1L, position)));

        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"UNKNOWN", "DISPATCHING", "PENDING"})
    void firstProfitUncertainIntentsWithNullLookupRemainPending(String status) {
        QuantProtectionOrder local = order();
        local.setStatus(status);
        local.setExchangeOrderId(null);
        when(mapper.selectList(any())).thenReturn(List.of(local));

        assertThrows(ProtectionOrderService.ProtectionExecutionPendingException.class,
            () -> service.firstTakeProfitExecutedQuantity(1L, position));

        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void locallyDeferredCancelReleasesOnlyUnsentTicketAndRetainsWorkingProtection() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder protection = order();
        protection.setPositionCycleKey("cycle");
        when(mapper.selectList(any())).thenReturn(List.of(protection));
        doThrow(new org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException(1500))
            .when(gateway).cancelProtectionOrder(any());
        assertFalse(service.quiesceCycleProtections(1L, position));
        assertEquals("WORKING", protection.getStatus());
        verify(dispatcher).notSent(any(LiveOrderDispatcher.Ticket.class));
        verify(dispatcher, never()).unknown(any());
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"UNKNOWN", "DISPATCHING"})
    void pendingCancelRetriesOnlyExactUnknownTicket(String status) {
        position.setProtectionCycleKey("cycle-a");
        var local = order();
        local.setPositionCycleKey("cycle-a");
        local.setPositionSide("LONG");
        when(mapper.selectOne(any())).thenReturn(local);
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", "QFTP_test", "PROTECT_CANCEL")).thenReturn("pending-cancel");
        when(dispatcher.activeDispatchByKey(1L, "BTCUSDT", "pending-cancel")).thenReturn(
            new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "pending-cancel", "PROTECT_CANCEL", "QFTP_test", status, null));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(
            snapshot(55L, "QFTP_test", BigDecimal.ONE, "NEW", BigDecimal.ZERO),
            snapshot(55L, "QFTP_test", BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "pending-cancel", "QFTP_test", 55L)).thenReturn(true);

        boolean retry = "UNKNOWN".equals(status);
        assertEquals(retry, service.cancelStrategyProtection(1L, position, "FIRST_TP"));
        verify(gateway, times(retry ? 1 : 0)).cancelProtectionOrder(any());
        verify(dispatcher, times(retry ? 1 : 0)).recoveredFromExchange(1L, "BTCUSDT", "pending-cancel", "QFTP_test", 55L);
        assertEquals(retry ? "CANCELED" : "WORKING", local.getStatus());
    }

    @Test
    void cancellationTimeoutCannotAuthorizeLocalClose() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder protection = order();
        protection.setPositionCycleKey("cycle");
        when(mapper.selectList(any())).thenReturn(List.of(protection));
        doThrow(new IllegalStateException("timeout")).when(gateway).cancelProtectionOrder(any());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "one", BigDecimal.ONE, "NEW", BigDecimal.ZERO));
        assertFalse(service.quiesceCycleProtections(1L, position));
    }

    @Test
    void terminalPartialFillIsPreservedBeforeLocalSupplement() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder one = order();
        one.setStatus("FINISHED");
        when(mapper.selectList(any())).thenReturn(List.of(one));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, "QFTP_test", BigDecimal.ONE, "CANCELED", new BigDecimal("0.2")));
        assertTrue(service.quiesceCycleProtections(1L, position));
        assertEquals(0, new BigDecimal("0.2").compareTo(one.getExecutedQuantity()));
    }

    @Test
    void finishedAlgoWithActiveChildOrderMustNotAuthorizeLocalFallback() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder triggered = order();
        triggered.setStatus("TRIGGERED");
        when(mapper.selectList(any())).thenReturn(List.of(triggered));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, "one", "FINISHED", "SELL", "BOTH",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ZERO, true, false, 99L, null, null, null, "CONTRACT_PRICE"));
        when(gateway.queryOrder(any(), any(), eq(99L), any())).thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 99L, "child", "SELL", "MARKET", "NEW", BigDecimal.ZERO,
            BigDecimal.ONE, BigDecimal.ZERO, Instant.now()));
        assertThrows(ProtectionOrderService.ProtectionExecutionPendingException.class, () -> service.quiesceCycleProtections(1L, position));
    }

    @Test
    void unknownCancellationAndAbsentOpenListMustRetainCleanup() {
        when(mapper.selectList(any())).thenReturn(List.of(order()));
        doThrow(new IllegalStateException("timeout")).when(gateway).cancelProtectionOrder(any());
        when(gateway.queryProtectionOrders(any(), any())).thenReturn(List.of());
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("timeout"));
        assertFalse(service.cancelActiveProtectionOrders(1L, position.getId(), "cycle", true));
        verify(gateway, never()).queryProtectionOrders(any(), any());
    }

    @Test
    void missingLocalProtectionRecoversMatchingUnknownCancelOnlyFromExactTerminalFact() {
        QuantProtectionOrder local = order();
        local.setPositionSide("LONG");
        local.setStatus("MISSING");
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CANCEL")).thenReturn("pending-protection-cancel");
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "pending-protection-cancel", local.getClientOrderId(), 55L)).thenReturn(true);

        assertTrue(service.cancelActiveProtectionOrders(1L, position.getId(), "cycle", true));

        assertEquals("CANCELED", local.getStatus());
        assertEquals(55L, local.getExchangeOrderId());
        verify(gateway, never()).cancelProtectionOrder(any());
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "pending-protection-cancel", local.getClientOrderId(), 55L);
    }

    @Test
    void legacyMissingProtectionWithoutCancelTicketStillNeedsExactTerminalProof() {
        var local = order();
        local.setStatus("MISSING");
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(null);

        assertFalse(service.cancelActiveProtectionOrders(1L, 10L, true));

        verify(gateway).queryProtectionOrder(any(), eq(local.getExchangeOrderId()), eq(local.getClientOrderId()), eq("BTCUSDT"), any());
        verify(dispatcher).unknown(any(LiveOrderDispatcher.Ticket.class));
        verify(dispatcher, never()).acknowledged(any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"flat","position-open","exchange-open","wrong-client","dispatching","inconclusive","gate-changed","live"})
    void cleanupExactFlatUnknownHardStopCreateWithoutSendingCancel(String scenario) {
        var local = scopedStop("HARD_STOP","98");
        local.setId(9L); local.setClientOrderId("QHARD_unknown");
        local.setExchangeOrderId(null); local.setClosePosition(true);
        local.setStatus("UNKNOWN"); local.setExecutedQuantity(BigDecimal.ZERO); local.setWorkingType("MARK_PRICE");
        var flat = new QuantPosition();
        flat.setId(local.getPositionId()); flat.setCredentialId(1L); flat.setSymbol("BTCUSDT"); flat.setPositionSide("LONG");
        flat.setQuantity("position-open".equals(scenario) ? BigDecimal.ONE : BigDecimal.ZERO);
        when(positionMapper.selectById(local.getPositionId())).thenReturn(flat);
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test","test","HMAC",
            "live".equals(scenario) ? "LIVE" : "TESTNET"));
        var active = new LiveOrderDispatcher.ActiveDispatch(1L,"BTCUSDT","create-key","PROTECT_CREATE",
            "wrong-client".equals(scenario) ? "other-client" : local.getClientOrderId(),
            "dispatching".equals(scenario) ? "DISPATCHING" : "UNKNOWN",null);
        var other = new LiveOrderDispatcher.ActiveDispatch(1L,"BTCUSDT","other-key","PROTECT_CREATE","other-client","UNKNOWN",null);
        when(dispatcher.activeDispatch(1L,"BTCUSDT")).thenReturn(active, "gate-changed".equals(scenario) ? other : active);
        when(dispatcher.activeProtectionDispatches(1L,"BTCUSDT")).thenReturn(List.of(active));
        when(mapper.selectById(local.getId())).thenReturn(local);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        if (!"inconclusive".equals(scenario)) when(gateway.queryProtectionOrder(any(),isNull(),eq(local.getClientOrderId()),eq("BTCUSDT"),any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());
        when(gateway.queryPositions(any(),eq("BTCUSDT"))).thenReturn("exchange-open".equals(scenario) ? List.of(mock(ExchangeGateway.PositionSnapshot.class)) : List.of());
        when(gateway.queryOrders(any(),eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(),eq("BTCUSDT"))).thenReturn(List.of());
        when(dispatcher.supersedeProtectionCreate(1L,"BTCUSDT","create-key",local.getClientOrderId())).thenReturn(true);
        doThrow(new LiveOrderDispatcher.DispatchBlockedException("existing create slot"))
            .when(dispatcher).begin(eq(1L),eq("BTCUSDT"),anyString(),eq("PROTECT_CANCEL"),eq(local.getClientOrderId()),isNull(),isNull());
        boolean result = service.cancelActiveProtectionOrders(1L, local.getPositionId(), local.getPositionCycleKey(), true);
        assertEquals("flat".equals(scenario),result);
        assertEquals("flat".equals(scenario) ? "SUPERSEDED" : "UNKNOWN",local.getStatus());
        verify(dispatcher,times("flat".equals(scenario)?1:0)).supersedeProtectionCreate(1L,"BTCUSDT","create-key",local.getClientOrderId());
        verify(gateway,never()).placeProtectionOrder(any());
        verify(gateway,never()).cancelProtectionOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"exact","exact-target-retired","ambiguous","returned-order","local-open","remote-open","ordinary","protection","gate","live","version-changed","cas-rejected"})
    void retiredNativeWholeLegRequiresNewExactAbsenceAndFlatIdleProof(String scenario) {
        var local = scopedStop("HARD_STOP","98");
        local.setId(9L); local.setClientOrderId("QHARD_retired"); local.setCreatedAtEpochMillis(1000L);
        local.setStatus("SUPERSEDED"); local.setClosePosition(true); local.setExchangeOrderId(null);
        local.setExecutedQuantity(BigDecimal.ZERO); local.setWorkingType("MARK_PRICE");
        var flat = new QuantPosition();
        flat.setId(local.getPositionId()); flat.setCredentialId(1L); flat.setSymbol("BTCUSDT"); flat.setPositionSide("LONG");
        flat.setQuantity("local-open".equals(scenario) ? BigDecimal.ONE : BigDecimal.ZERO);
        when(positionMapper.selectById(local.getPositionId())).thenReturn(flat);
        when(mapper.testnetCredentialVersion(1L)).thenReturn(3L);
        var credential = new ExchangeGateway.Credential("test","test","HMAC","live".equals(scenario) ? "LIVE" : "TESTNET");
        var otherCredential = new ExchangeGateway.Credential("other","other","HMAC","TESTNET");
        when(execution.requireExchangeCredential(1L)).thenReturn(credential,"version-changed".equals(scenario) ? otherCredential : credential);
        when(dispatcher.activeDispatch(1L,"BTCUSDT")).thenReturn("gate".equals(scenario) ?
            new LiveOrderDispatcher.ActiveDispatch(1L,"BTCUSDT","other-key","PROTECT_CREATE","other-client","UNKNOWN",null) : null);
        if ("returned-order".equals(scenario)) {
            when(gateway.queryProtectionOrder(any(),isNull(),eq(local.getClientOrderId()),eq("BTCUSDT"),any())).thenReturn(mock(ExchangeGateway.ProtectionOrderSnapshot.class));
        } else if (!"ambiguous".equals(scenario)) {
            when(gateway.queryProtectionOrder(any(),isNull(),eq(local.getClientOrderId()),eq("BTCUSDT"),any()))
                .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());
        }
        when(gateway.queryPositions(any(),eq("BTCUSDT"))).thenReturn("remote-open".equals(scenario) ? List.of(mock(ExchangeGateway.PositionSnapshot.class)) : List.of());
        when(gateway.queryOrders(any(),eq("BTCUSDT"))).thenReturn("ordinary".equals(scenario) ? List.of(mock(ExchangeGateway.OrderSnapshot.class)) : List.of());
        when(gateway.queryProtectionOrders(any(),eq("BTCUSDT"))).thenReturn("protection".equals(scenario) ? List.of(mock(ExchangeGateway.ProtectionOrderSnapshot.class)) : List.of());
        when(mapper.markVerifiedAbsentNativeWholeLegStop(local,3L)).thenReturn("cas-rejected".equals(scenario) ? 0 : "exact-target-retired".equals(scenario) ? 2 : 1);
        Boolean verified=org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"verifyRetiredNativeWholeLegAbsence",local);
        assertEquals("exact".equals(scenario)||"exact-target-retired".equals(scenario),verified);
        verify(mapper,times("exact".equals(scenario)||"exact-target-retired".equals(scenario)||"cas-rejected".equals(scenario)?1:0)).markVerifiedAbsentNativeWholeLegStop(local,3L);
        verify(gateway,never()).placeProtectionOrder(any());
        verify(gateway,never()).cancelProtectionOrder(any());
        verify(dispatcher,never()).supersedeProtectionCreate(any(),any(),any(),any());
    }

    @Test
    void blockedCancelDispatchReturnsPendingWithoutSendingBinanceRequest() {
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"));
        QuantProtectionOrder local = order();
        when(mapper.selectList(any())).thenReturn(List.of(local));
        doThrow(new LiveOrderDispatcher.DispatchBlockedException("同账户交易对存在未完成交易所操作，订单未发送"))
            .when(dispatcher).begin(eq(1L), eq("BTCUSDT"), anyString(), eq("PROTECT_CANCEL"), eq(local.getClientOrderId()), isNull(), isNull());

        assertFalse(service.cancelActiveProtectionOrders(1L, position.getId(), "cycle", true));

        assertEquals("WORKING", local.getStatus());
        verify(gateway, never()).cancelProtectionOrder(any());
        verify(dispatcher, never()).unknown(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"full","unbound","bad-child","partial","foreign","position-open","wrong-cycle"})
    void flatFinishedQuantityStepRequiresExactBoundFullChildBeforeUnknownHardStopRecovery(String scenario) {
        var sibling=scopedStop("DUAL_HEDGE_STEP_SL","99");
        sibling.setId(8L); sibling.setClientOrderId("QSTEP_finished");sibling.setExchangeOrderId(66L);
        sibling.setStatus("WORKING");sibling.setExecutedQuantity(BigDecimal.ZERO);sibling.setWorkingType("MARK_PRICE");
        var create=scopedStop("HARD_STOP","98");
        create.setId(9L);create.setClientOrderId("QHARD_unknown");create.setExchangeOrderId(null);create.setClosePosition(true);
        create.setStatus("UNKNOWN");create.setExecutedQuantity(BigDecimal.ZERO);create.setWorkingType("MARK_PRICE");
        if ("wrong-cycle".equals(scenario)) create.setPositionCycleKey("other");
        var flat=new QuantPosition();flat.setId(sibling.getPositionId());flat.setCredentialId(1L);
        flat.setSymbol("BTCUSDT");flat.setPositionSide("LONG");flat.setQuantity("position-open".equals(scenario)?BigDecimal.ONE:BigDecimal.ZERO);
        when(positionMapper.selectById(sibling.getPositionId())).thenReturn(flat);
        var cred=new ExchangeGateway.Credential("test","test","HMAC","TESTNET");
        when(execution.requireExchangeCredential(1L)).thenReturn(cred);
        var active=new LiveOrderDispatcher.ActiveDispatch(1L,"BTCUSDT","create-key","PROTECT_CREATE",create.getClientOrderId(),"UNKNOWN",null);
        when(dispatcher.activeDispatch(1L,"BTCUSDT")).thenReturn(active);
        when(dispatcher.activeProtectionDispatches(1L,"BTCUSDT")).thenReturn(List.of(active));
        when(mapper.selectOne(any())).thenReturn(create);
        when(mapper.selectList(any())).thenReturn(List.of(sibling,create));
        when(gateway.queryProtectionOrder(any(),isNull(),eq(create.getClientOrderId()),eq("BTCUSDT"),any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());
        var q=sibling.getQuantity();var now=Instant.now();
        var closed=new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT",66L,sibling.getClientOrderId(),"FINISHED",
            "SELL","LONG","STOP_MARKET",q,sibling.getStopPrice(),now,
            "partial".equals(scenario)?q.divide(new BigDecimal("2")):q,false,false,777L,new BigDecimal("98.5"),now.minusSeconds(2),now.minusSeconds(1),"MARK_PRICE");
        var child=new ExchangeGateway.OrderSnapshot("BTCUSDT","bad-child".equals(scenario)?778L:777L,"child","SELL","MARKET","FILLED",
            BigDecimal.ZERO,q,q,now,new BigDecimal("98.5"),"LONG",false,now,false);
        when(gateway.queryProtectionOrder(any(),eq(66L),eq(sibling.getClientOrderId()),eq("BTCUSDT"),any())).thenReturn(closed);
        when(gateway.queryOrder(any(),eq("BTCUSDT"),eq(777L),isNull())).thenReturn(child);
        when(gateway.queryPositions(any(),eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryOrders(any(),eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(),eq("BTCUSDT"))).thenReturn("foreign".equals(scenario)?List.of(closed):List.of());
        var journal=mock(ProtectionOrderJournalService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"protectionJournal",journal);
        when(journal.bindChild(eq(cred),eq(sibling),eq(closed),eq(child),any())).thenReturn(!"unbound".equals(scenario));
        when(dispatcher.supersedeProtectionCreate(1L,"BTCUSDT","create-key",create.getClientOrderId())).thenReturn(true);
        boolean result=org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"recoverFlatSiblingWhileCreateUnknown",1L,sibling,cred);
        assertEquals("full".equals(scenario),result);
        assertEquals("full".equals(scenario)?"FINISHED":"WORKING",sibling.getStatus());
        assertEquals("full".equals(scenario)?"SUPERSEDED":"UNKNOWN",create.getStatus());
        verify(dispatcher,times("full".equals(scenario)?1:0)).supersedeProtectionCreate(1L,"BTCUSDT","create-key",create.getClientOrderId());
        verify(gateway,never()).placeProtectionOrder(any());verify(gateway,never()).cancelProtectionOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"flat", "flat-stale-list", "position-open", "exchange-open", "foreign-protection",
        "wrong-cycle", "create-unknown", "gate-changed", "cancel-unknown", "live"})
    void blockedCancelRecoversOnlyExactFlatTestnetSiblingUnderOriginalUnknownCreate(String scenario) {
        var sibling = scopedStop("HARD_STOP", "99");
        sibling.setClientOrderId("QHARD_sibling"); sibling.setExchangeOrderId(66L);
        sibling.setWorkingType("MARK_PRICE"); sibling.setExecutedQuantity(BigDecimal.ZERO);
        sibling.setStatus("WORKING");
        var create = scopedStop("DUAL_HEDGE_STEP_SL", "101");
        create.setId(9L); create.setClientOrderId("QSTEP_unknown"); create.setExchangeOrderId(null);
        create.setStatus("UNKNOWN"); create.setExecutedQuantity(BigDecimal.ZERO);
        create.setWorkingType("MARK_PRICE");
        if ("wrong-cycle".equals(scenario)) create.setPositionCycleKey("older-cycle");
        var flat = new QuantPosition();
        flat.setId(sibling.getPositionId()); flat.setCredentialId(1L); flat.setSymbol("BTCUSDT");
        flat.setPositionSide("LONG"); flat.setQuantity("position-open".equals(scenario) ? BigDecimal.ONE : BigDecimal.ZERO);
        when(positionMapper.selectById(sibling.getPositionId())).thenReturn(flat);
        String mode = "live".equals(scenario) ? "LIVE" : "TESTNET";
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", mode));
        var unknown = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE",
            create.getClientOrderId(), "UNKNOWN", null);
        var different = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "other-key", "PROTECT_CANCEL",
            sibling.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(unknown,
            "gate-changed".equals(scenario) ? different : unknown);
        when(dispatcher.activeProtectionDispatches(1L, "BTCUSDT")).thenReturn(List.of(unknown));
        when(mapper.selectOne(any())).thenReturn(create);
        var staleCreate = new QuantProtectionOrder();
        org.springframework.beans.BeanUtils.copyProperties(create, staleCreate);
        when(mapper.selectList(any())).thenReturn("flat-stale-list".equals(scenario) ? List.of(sibling, staleCreate) : List.of(sibling),
            List.of(sibling, create), List.of(sibling, create));
        when(mapper.selectById(create.getId())).thenReturn(create);
        doThrow(new LiveOrderDispatcher.DispatchBlockedException("blocked"))
            .when(dispatcher).begin(eq(1L), eq("BTCUSDT"), anyString(), eq("PROTECT_CANCEL"), eq(sibling.getClientOrderId()), isNull(), isNull());
        if ("create-unknown".equals(scenario)) {
            when(gateway.queryProtectionOrder(any(), isNull(), eq(create.getClientOrderId()), eq("BTCUSDT"), any())).thenReturn(null);
        } else {
            when(gateway.queryProtectionOrder(any(), isNull(), eq(create.getClientOrderId()), eq("BTCUSDT"), any()))
                .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());
        }
        var working = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 66L, sibling.getClientOrderId(), "NEW",
            "SELL", "LONG", "STOP_MARKET", sibling.getQuantity(), sibling.getStopPrice(), Instant.now(),
            BigDecimal.ZERO, false, false, null, null, null, null, "MARK_PRICE");
        var canceled = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 66L, sibling.getClientOrderId(), "CANCELED",
            "SELL", "LONG", "STOP_MARKET", sibling.getQuantity(), sibling.getStopPrice(), Instant.now(),
            BigDecimal.ZERO, false, false, null, null, null, null, "MARK_PRICE");
        var foreign = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 77L, "external", "NEW",
            "SELL", "LONG", "STOP_MARKET", sibling.getQuantity(), sibling.getStopPrice(), Instant.now(),
            BigDecimal.ZERO, false, false, null, null, null, null, "MARK_PRICE");
        when(gateway.queryProtectionOrder(any(), eq(66L), eq(sibling.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(working, "cancel-unknown".equals(scenario) ? working : canceled);
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn("exchange-open".equals(scenario)
            ? List.of(mock(ExchangeGateway.PositionSnapshot.class)) : List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(
            "foreign-protection".equals(scenario) ? List.of(working, foreign) : List.of(working), List.of());
        when(dispatcher.supersedeProtectionCreate(1L, "BTCUSDT", "create-key", create.getClientOrderId())).thenReturn(true);

        boolean result = service.cancelActiveProtectionOrders(1L, sibling.getPositionId(), sibling.getPositionCycleKey(), true);

        if ("flat".equals(scenario) || "flat-stale-list".equals(scenario)) {
            assertTrue(result);
            assertEquals("CANCELED", sibling.getStatus());
            assertEquals("SUPERSEDED", create.getStatus());
            verify(gateway, times(1)).cancelProtectionOrder(any());
            var sequence = inOrder(gateway, mapper, dispatcher);
            sequence.verify(gateway).cancelProtectionOrder(argThat(request ->
                request.orderId().equals(66L) && sibling.getClientOrderId().equals(request.clientOrderId())));
            sequence.verify(mapper).updateById(sibling);
            sequence.verify(dispatcher).supersedeProtectionCreate(1L, "BTCUSDT", "create-key", create.getClientOrderId());
        } else {
            assertFalse(result);
            assertEquals("WORKING", sibling.getStatus());
            assertEquals("UNKNOWN", create.getStatus());
            verify(dispatcher, never()).supersedeProtectionCreate(any(), any(), any(), any());
            verify(gateway, times("cancel-unknown".equals(scenario) ? 1 : 0)).cancelProtectionOrder(any());
        }
        verify(gateway, never()).placeProtectionOrder(any());
        verify(dispatcher, never()).acknowledged(any(), any());
        verify(dispatcher, never()).notSent(any());
    }

    @Test
    void staleUnknownListRowAlreadySupersededDoesNotStartAnotherCancel() {
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET"));
        var stale = scopedStop("DUAL_HEDGE_STEP_SL", "101");
        stale.setExchangeOrderId(null); stale.setStatus("UNKNOWN"); stale.setExecutedQuantity(BigDecimal.ZERO);
        var persisted = scopedStop("DUAL_HEDGE_STEP_SL", "101");
        persisted.setExchangeOrderId(null); persisted.setStatus("SUPERSEDED"); persisted.setExecutedQuantity(BigDecimal.ZERO);
        when(mapper.selectList(any())).thenReturn(List.of(stale));
        when(mapper.selectById(stale.getId())).thenReturn(persisted);

        assertTrue(service.cancelActiveProtectionOrders(1L, stale.getPositionId(), stale.getPositionCycleKey(), true));
        verify(gateway, never()).cancelProtectionOrder(any());
        verify(dispatcher, never()).begin(any(), any(), any(), any(), any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"absent", "null-lookup", "still-open", "live", "working-local"})
    void redundantUnknownCancelOfSupersededCreateRequiresFreshAbsence(String scenario) {
        String mode = "live".equals(scenario) ? "LIVE" : "TESTNET";
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", mode);
        when(execution.requireExchangeCredential(1L)).thenReturn(credential);
        var old = scopedStop("DUAL_HEDGE_STEP_SL", "101");
        old.setStatus("working-local".equals(scenario) ? "WORKING" : "SUPERSEDED");
        old.setExchangeOrderId(null); old.setExecutedQuantity(BigDecimal.ZERO);
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "obsolete-cancel", "PROTECT_CANCEL",
            old.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(old);
        if ("null-lookup".equals(scenario)) {
            when(gateway.queryProtectionOrder(any(), isNull(), eq(old.getClientOrderId()), eq("BTCUSDT"), any())).thenReturn(null);
        } else {
            when(gateway.queryProtectionOrder(any(), isNull(), eq(old.getClientOrderId()), eq("BTCUSDT"), any()))
                .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());
        }
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn("still-open".equals(scenario)
            ? List.of(snapshot(old, 55L, "NEW", BigDecimal.ZERO)) : List.of());
        when(dispatcher.supersedeObsoleteProtectionCancel(1L, "BTCUSDT", "obsolete-cancel", old.getClientOrderId())).thenReturn(true);

        assertEquals("absent".equals(scenario), service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));
        verify(dispatcher, times("absent".equals(scenario) ? 1 : 0)).supersedeObsoleteProtectionCancel(any(), any(), any(), any());
        verify(gateway, never()).cancelProtectionOrder(any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void newHardStopRecoversOnlyObsoleteCancelButDoesNotSendOnBlockedAttempt() {
        var credential = new ExchangeGateway.Credential("test", "test", "HMAC", "TESTNET");
        var old = scopedStop("DUAL_HEDGE_STEP_SL", "101");
        old.setStatus("SUPERSEDED"); old.setExchangeOrderId(null); old.setExecutedQuantity(BigDecimal.ZERO);
        var current = scopedStop("HARD_STOP", "99");
        current.setId(9L); current.setClientOrderId("QHARD_new"); current.setStatus("PREPARED");
        current.setExchangeOrderId(null);
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "obsolete-cancel", "PROTECT_CANCEL",
            old.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(old);
        when(gateway.queryProtectionOrder(any(), isNull(), eq(old.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(dispatcher.supersedeObsoleteProtectionCancel(1L, "BTCUSDT", "obsolete-cancel", old.getClientOrderId())).thenReturn(true);
        doThrow(new LiveOrderDispatcher.DispatchBlockedException("blocked")).when(dispatcher)
            .begin(eq(1L), eq("BTCUSDT"), anyString(), eq("PROTECT_CREATE"), eq("QHARD_new"), isNull(), isNull());
        var request = new ExchangeGateway.ProtectionOrderRequest(credential, "BTCUSDT", "SELL", "LONG", "STOP_MARKET",
            BigDecimal.ONE, new BigDecimal("99"), "QHARD_new", true, "MARK_PRICE");

        assertThrows(LiveOrderDispatcher.DispatchBlockedException.class, () ->
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "submitProtected", 1L, current, request));
        verify(dispatcher).supersedeObsoleteProtectionCancel(1L, "BTCUSDT", "obsolete-cancel", old.getClientOrderId());
        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void startupRecoversOnlyExactUnfilledProtectionCancelBeforeAllowingStrategy() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setStatus("CANCELED");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "cancel-key", "PROTECT_CANCEL", local.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "cancel-key", local.getClientOrderId(), 55L)).thenReturn(true);

        assertTrue(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        verify(mapper).updateById(local);
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "cancel-key", local.getClientOrderId(), 55L);
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void startupRemainsBlockedWhenExactProtectionCancelCannotBeConfirmed() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(
            new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "cancel-key", "PROTECT_CANCEL", local.getClientOrderId(), "UNKNOWN", null));
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("timeout"));

        assertFalse(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void unresolvedCancelRetriesSameExactOrderOnlyAfterExchangeConfirmsItIsStillWorking() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setStatus("WORKING");
        when(mapper.selectOne(any())).thenReturn(local);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(
            new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "cancel-key", "PROTECT_CANCEL", local.getClientOrderId(), "UNKNOWN", null));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO),
                snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "cancel-key", local.getClientOrderId(), 55L)).thenReturn(true);

        assertEquals(1, service.recoverUnresolvedProtectionDispatches(1L, "BTCUSDT"));

        var request = org.mockito.ArgumentCaptor.forClass(ExchangeGateway.CancelProtectionOrderRequest.class);
        verify(gateway).cancelProtectionOrder(request.capture());
        assertEquals(55L, request.getValue().orderId());
        assertEquals(local.getClientOrderId(), request.getValue().clientOrderId());
        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "cancel-key", local.getClientOrderId(), 55L);
    }

    @Test
    void startupRecoversExactProtectionCreateTicketAfterPersistingExchangeOrder() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", 55L);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active, (LiveOrderDispatcher.ActiveDispatch) null);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        when(dispatcher.recoverVerifiedProtection(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE", 55L)).thenReturn(true);

        assertTrue(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        assertEquals("WORKING", local.getStatus());
        verify(dispatcher).recoverVerifiedProtection(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE", 55L);
    }

    @Test
    void privateStreamRecoveryChecksActiveProtectionCreateTicket() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", 55L);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active, (LiveOrderDispatcher.ActiveDispatch) null);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "NEW", null));
        when(dispatcher.recoverVerifiedProtection(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE", 55L)).thenReturn(true);

        assertEquals(1, service.recoverUnresolvedProtectionDispatches(1L, "BTCUSDT"));

        verify(dispatcher).recoverVerifiedProtection(1L, "BTCUSDT", local.getClientOrderId(), "PROTECT_CREATE", 55L);
    }

    @Test
    void startupKeepsProtectionCreateTicketBlockedWhenExactOrderCannotBeConfirmed() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setStatus("UNKNOWN");
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(
            new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", 55L));
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("timeout"));

        assertFalse(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
    }

    @Test
    void startupDoesNotReleaseTerminalCreateTicketWhenLocalFactPersistenceFails() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setStatus("UNKNOWN");
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(
            new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", 55L));
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(55L, local.getClientOrderId(), BigDecimal.ONE, "CANCELED", BigDecimal.ZERO));
        when(mapper.updateById(local)).thenReturn(0);

        assertFalse(service.recoverDispatchBeforeStrategyStart(1L, "BTCUSDT"));

        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
    }

    @Test
    void firstProfitReplacementWaitsForOldFillReconciliation() {
        QuantProtectionOrder old = order();
        old.setProtectionType("FIRST_TP");
        old.setPositionSide("LONG");
        when(mapper.selectOne(any())).thenReturn(old);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, old.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO), snapshot(55L,
            old.getClientOrderId(), BigDecimal.ONE, "CANCELED", new BigDecimal("0.2")));
        assertThrows(ProtectionOrderService.ProtectionExecutionPendingException.class, () -> service.syncStrategyProtections(1L, position, BigDecimal.ONE,
            List.of(new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "STOP_MARKET", new BigDecimal("0.5"),
                org.dromara.quant.strategy.ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("99"), "test")), true));
        verify(gateway, never()).placeProtectionOrder(any());
        assertEquals(0, new BigDecimal("0.2").compareTo(old.getExecutedQuantity()));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"LIVE", "TESTNET"})
    void confirmedHardStopCoversIdenticalLocalMirror(String mode) {
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", mode));
        var hard = scopedStop("HARD_STOP", "99");
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(hard)));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, hard.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO));

        service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(stopSignal("LOCAL_STOP", "99")), true);

        verify(gateway, never()).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"LONG", "SHORT"})
    void confirmedStepReplacesWeakerStopsAndIsReusedForHardStop(String direction) {
        position.setPositionSide(direction);
        var step = scopedStop("STEP_TP", "100");
        step.setStepIndex(1);
        var hard = scopedStop("HARD_STOP", "LONG".equals(direction) ? "99" : "101");
        hard.setId(9L);
        hard.setExchangeOrderId(56L);
        hard.setClientOrderId("QHARD_old");
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, "WORKING".equals(hard.getStatus()) ? List.of(step, hard) : List.of(step)));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> {
            var local = Long.valueOf(55L).equals(call.getArgument(1)) ? step : hard;
            return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", local.getExchangeOrderId(), local.getClientOrderId(),
                "CANCELED".equals(local.getStatus()) ? "CANCELED" : "NEW", "SHORT".equals(direction) ? "BUY" : "SELL", "BOTH", "STOP_MARKET",
                BigDecimal.ONE, local.getStopPrice(), Instant.now(), BigDecimal.ZERO, true, false, null, null, null, null, "CONTRACT_PRICE");
        });
        doAnswer(call -> {
            hard.setStatus("CANCELED");
            return null;
        }).when(gateway).cancelProtectionOrder(any());

        service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(stopSignal("STEP_TP", "100")), true);
        assertSame(step, service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        verify(gateway).cancelProtectionOrder(argThat(request -> hard.getClientOrderId().equals(request.clientOrderId())));
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void unknownCoverCannotRemoveExistingHardStop() {
        var step = scopedStop("STEP_TP", "100");
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(step)));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(null);

        assertThrows(IllegalStateException.class, () -> service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        verify(gateway, never()).cancelProtectionOrder(any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"cycle", "direction", "quantity", "price", "account", "position", "symbol", "workingType"})
    void differentScopeOrInsufficientProtectionCannotCoverHardStop(String mismatch) {
        var step = scopedStop("STEP_TP", "100");
        if ("workingType".equals(mismatch)) {
            position.setProtectionPolicyVersion(3);
            step.setWorkingType("CONTRACT_PRICE");
        }
        switch (mismatch) {
            case "cycle" -> step.setPositionCycleKey("old-cycle");
            case "direction" -> step.setPositionSide("SHORT");
            case "quantity" -> step.setQuantity(new BigDecimal("0.5"));
            case "price" -> step.setStopPrice(new BigDecimal("98"));
            case "account" -> step.setCredentialId(2L);
            case "position" -> step.setPositionId(20L);
            case "symbol" -> step.setSymbol("ETHUSDT");
        }
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(step)));
        var placedRequest = new java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest>();
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            var request = call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0);
            placedRequest.set(request);
            return new ExchangeGateway.ProtectionOrderResult(66L, request.clientOrderId(), "NEW");
        });
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), any(), any())).thenAnswer(call ->
            snapshot(66L, placedRequest.get(), call.getArgument(2), "NEW", BigDecimal.ZERO));

        assertNotSame(step, service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));

        verify(gateway).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void reusedStepCannotBeRemovedWithoutReplacementProtection() {
        var step = scopedStop("STEP_TP", "100");
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(step)));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 55L, step.getClientOrderId(), "NEW", "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("100"), Instant.now(), BigDecimal.ZERO, true, false, null, null, null, null, "CONTRACT_PRICE"));

        assertSame(step, service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true));
        assertThrows(IllegalStateException.class, () -> service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(), true));

        verify(gateway, never()).cancelProtectionOrder(any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void failedStepConfirmationKeepsExistingHardStop() {
        var hard = scopedStop("HARD_STOP", "99");
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(hard)));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), any(), any())).thenReturn(null);

        assertThrows(IllegalStateException.class, () -> service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(stopSignal("STEP_TP", "100")), true));

        verify(gateway, never()).cancelProtectionOrder(any());
        assertEquals("WORKING", hard.getStatus());
    }

    @Test
    void firstProfitRemainsIndependentOfFullPositionStop() {
        var hard = scopedStop("HARD_STOP", "99");
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(hard)));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), any(), any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 66L, call.getArgument(2), "NEW", "SELL", "BOTH", "TAKE_PROFIT_MARKET", new BigDecimal("0.5"), new BigDecimal("101"), Instant.now(), BigDecimal.ZERO, true, false, null, null, null, null, "CONTRACT_PRICE"));
        var first = new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET", new BigDecimal("0.5"),
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("101"), "first profit");

        service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(first), true);

        verify(gateway).placeProtectionOrder(argThat(request -> "TAKE_PROFIT_MARKET".equals(request.orderType()) && new BigDecimal("0.5").compareTo(request.quantity()) == 0));
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void entryCleanupDoesNotCancelProtectionWhileEitherSideIsOpen() {
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of(new ExchangeGateway.PositionSnapshot(
            "BTCUSDT", "SHORT", BigDecimal.ONE, new BigDecimal("100"), new BigDecimal("100"), BigDecimal.ZERO, null, BigDecimal.TEN, 10, null, null)));
        Boolean ready = org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "prepareEntryProtectionCleanup", 1L, "BTCUSDT", true);
        assertFalse(ready);
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void entryCleanupPreservesManualOrdersButBlocksUnownedSystemIds() {
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(mapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), any())).thenReturn(List.of(snapshot(55L, "manual-order", BigDecimal.ONE, "NEW", BigDecimal.ZERO)));
        assertEquals(Boolean.TRUE, org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "prepareEntryProtectionCleanup", 1L, "BTCUSDT", true));
        when(gateway.queryProtectionOrders(any(), any())).thenReturn(List.of(snapshot(55L, "QHARD_unowned", BigDecimal.ONE, "NEW", BigDecimal.ZERO)));
        assertEquals(Boolean.FALSE, org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "prepareEntryProtectionCleanup", 1L, "BTCUSDT", true));
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void localFirstProfitFallbackRetainsWorkingStops() {
        var hard = scopedStop("HARD_STOP", "99");
        when(mapper.selectList(any())).thenReturn(List.of(hard));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(snapshot(55L, hard.getClientOrderId(), BigDecimal.ONE, "NEW", BigDecimal.ZERO));
        assertEquals(Boolean.TRUE, org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "prepareLocalExit", 1L, position, "FIRST_TP"));
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void localHardStopFallbackCancelsOnlyItsMatchingExchangeProtection() {
        var hard = scopedStop("HARD_STOP", "99");
        var first = scopedStop("FIRST_TP", "101");
        first.setClientOrderId("QFTP_first");
        first.setExchangeOrderId(56L);
        when(mapper.selectList(any())).thenReturn(List.of(hard, first));
        when(gateway.queryProtectionOrder(any(), any(), eq(hard.getClientOrderId()), any(), org.mockito.ArgumentMatchers.<Long>nullable(Long.class))).thenReturn(
            snapshot(hard, 55L, "NEW", BigDecimal.ZERO), snapshot(hard, 55L, "CANCELED", BigDecimal.ZERO));
        when(gateway.queryProtectionOrder(any(), any(), eq(first.getClientOrderId()), any(), org.mockito.ArgumentMatchers.<Long>nullable(Long.class))).thenReturn(
            snapshot(first, 56L, "NEW", BigDecimal.ZERO));

        assertTrue(service.prepareLocalExit(1L, position, "HARD_STOP"));

        verify(gateway).cancelProtectionOrder(argThat(request -> hard.getClientOrderId().equals(request.clientOrderId())));
        verify(gateway, never()).cancelProtectionOrder(argThat(request -> first.getClientOrderId().equals(request.clientOrderId())));
    }

    @Test
    void localStepTakeProfitFallbackCancelsStepOrderAndRetainsHardStop() {
        var hard = scopedStop("HARD_STOP", "99");
        var step = scopedStop("STEP_TP", "101");
        step.setClientOrderId("QFTP_step");
        step.setExchangeOrderId(56L);
        when(mapper.selectList(any())).thenReturn(List.of(hard, step));
        when(gateway.queryProtectionOrder(any(), any(), eq(hard.getClientOrderId()), any(), org.mockito.ArgumentMatchers.<Long>nullable(Long.class))).thenReturn(
            snapshot(hard, 55L, "NEW", BigDecimal.ZERO));
        when(gateway.queryProtectionOrder(any(), any(), eq(step.getClientOrderId()), any(), org.mockito.ArgumentMatchers.<Long>nullable(Long.class))).thenReturn(
            snapshot(step, 56L, "NEW", BigDecimal.ZERO), snapshot(step, 56L, "CANCELED", BigDecimal.ZERO));

        assertTrue(service.prepareLocalExit(1L, position, "STEP_TP"));

        verify(gateway).cancelProtectionOrder(argThat(request -> step.getClientOrderId().equals(request.clientOrderId())));
        verify(gateway, never()).cancelProtectionOrder(argThat(request -> hard.getClientOrderId().equals(request.clientOrderId())));
    }

    @Test
    void entryCleanupDoesNotTreatImportedManualLedgerAsSystemOwnership() {
        var manual = order();
        manual.setProtectionType("EXCHANGE_CONDITIONAL");
        manual.setClientOrderId("manual-order");
        when(mapper.selectList(any())).thenReturn(List.of(manual));
        when(gateway.queryPositions(any(), any())).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), any())).thenReturn(List.of(snapshot(55L, "manual-order", BigDecimal.ONE, "NEW", BigDecimal.ZERO)));
        assertEquals(Boolean.TRUE, org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "prepareEntryProtectionCleanup", 1L, "BTCUSDT", true));
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void unifiedPolicyNeverReplacesHardStopWithStep() {
        var step = scopedStop("STEP_TP", "100");
        position.setProtectionPolicyVersion(2);
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(step)));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), any(), any())).thenAnswer(call -> snapshot(66L, call.getArgument(2), BigDecimal.ONE, "NEW", BigDecimal.ZERO));
        var hard = service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);
        assertEquals("HARD_STOP", hard.getProtectionType());
        verify(gateway).placeProtectionOrder(any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void localExitWaitsForProtectionChildTerminalWithoutCancelingStops() {
        var hard = scopedStop("HARD_STOP", "99");
        when(mapper.selectList(any())).thenReturn(List.of(hard));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 55L, hard.getClientOrderId(), "TRIGGERED", "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE,
            new BigDecimal("99"), Instant.now(), BigDecimal.ZERO, true, false, 777L, null, null, null, "CONTRACT_PRICE"));
        when(gateway.queryOrder(any(), any(), eq(777L), any())).thenReturn(new ExchangeGateway.OrderSnapshot("BTCUSDT", 777L,
            "child", "SELL", "MARKET", "PARTIALLY_FILLED", BigDecimal.ZERO, BigDecimal.ONE, new BigDecimal("0.2"), Instant.now()));
        assertEquals(Boolean.FALSE, org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "prepareLocalExit", 1L, position, "HARD_STOP"));
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void replacesHardStopWithRemainingPositionQuantityAfterPartialExit() {
        position.setQuantity(new BigDecimal("0.8"));
        var old = scopedStop("HARD_STOP", "99");
        old.setClientOrderId("QHARD_old");
        old.setQuantity(BigDecimal.ONE);
        java.util.concurrent.atomic.AtomicInteger oldOrderQueries = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest> replacementRequest = new java.util.concurrent.atomic.AtomicReference<>();
        when(mapper.selectList(any())).thenAnswer(call -> {
            var query = call.<com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<QuantProtectionOrder>>getArgument(0);
            return query.getSqlSegment().contains("status IN") ? selectedStops(call, List.of(old)) : List.of();
        });
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> {
            String clientOrderId = call.getArgument(2);
            Long exchangeOrderId = call.getArgument(1);
            if (old.getClientOrderId().equals(clientOrderId)) {
                boolean firstQuery = oldOrderQueries.getAndIncrement() == 0;
                return snapshot(exchangeOrderId, clientOrderId, old.getQuantity(), firstQuery ? "NEW" : "CANCELED", BigDecimal.ZERO, old.getStopPrice());
            }
            return snapshot(exchangeOrderId, replacementRequest.get(), clientOrderId, "NEW", BigDecimal.ZERO);
        });
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            var request = call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0);
            replacementRequest.set(request);
            return new ExchangeGateway.ProtectionOrderResult(66L, request.clientOrderId(), "NEW");
        });

        QuantProtectionOrder replacement = service.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);

        assertEquals(0, new BigDecimal("0.8").compareTo(replacement.getQuantity()));
        verify(gateway).placeProtectionOrder(argThat(request -> new BigDecimal("0.8").compareTo(request.quantity()) == 0));
        assertEquals("CANCELED", old.getStatus());
    }

    @Test
    void replacesStepTakeProfitWithRemainingPositionQuantityAfterPartialExit() {
        position.setQuantity(new BigDecimal("0.8"));
        var old = scopedStop("STEP_TP", "105");
        old.setClientOrderId("QSTEP_old");
        old.setQuantity(BigDecimal.ONE);
        old.setStepIndex(1);
        java.util.concurrent.atomic.AtomicInteger oldOrderQueries = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest> replacementRequest = new java.util.concurrent.atomic.AtomicReference<>();
        when(mapper.selectList(any())).thenAnswer(call -> {
            var query = call.<com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<QuantProtectionOrder>>getArgument(0);
            return query.getSqlSegment().contains("status IN") ? selectedStops(call, List.of(old)) : List.of();
        });
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> {
            String clientOrderId = call.getArgument(2);
            Long exchangeOrderId = call.getArgument(1);
            if (old.getClientOrderId().equals(clientOrderId)) {
                boolean firstQuery = oldOrderQueries.getAndIncrement() == 0;
                return snapshot(exchangeOrderId, clientOrderId, old.getQuantity(), firstQuery ? "NEW" : "CANCELED", BigDecimal.ZERO, old.getStopPrice());
            }
            return snapshot(exchangeOrderId, replacementRequest.get(), clientOrderId, "NEW", BigDecimal.ZERO);
        });
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            var request = call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0);
            replacementRequest.set(request);
            return new ExchangeGateway.ProtectionOrderResult(66L, request.clientOrderId(), "NEW");
        });

        service.syncStrategyProtections(1L, position, BigDecimal.ONE, List.of(stopSignal("STEP_TP", "105")), null, true);

        verify(gateway).placeProtectionOrder(argThat(request -> new BigDecimal("0.8").compareTo(request.quantity()) == 0));
        assertEquals("CANCELED", old.getStatus());
    }

    @Test
    void unifiedStopPriceRoundsLongUpAndKeepsLegacyFloor() {
        position.setEntryPrice(new BigDecimal("100.003"));
        position.setLeverage(5);
        position.setProtectionPolicyVersion(2);
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 66L, call.getArgument(2), "NEW", "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99.01"), Instant.now(), BigDecimal.ZERO, true, false, null, null, null, null, "CONTRACT_PRICE"));
        var hard = service.ensureMarginHardStop(1L, position, new BigDecimal("0.05"), true);
        assertEquals(0, new BigDecimal("99.01").compareTo(hard.getStopPrice()));
    }

    @Test
    void entryCleanupWaitsForOrdinaryOpenOrdersWithoutCancelingManualOrders() {
        when(gateway.queryPositions(any(), any())).thenReturn(List.of());
        when(gateway.queryOrders(any(), any())).thenReturn(List.of(new ExchangeGateway.OrderSnapshot("BTCUSDT", 123L, "manual-limit",
            "BUY", "LIMIT", "NEW", new BigDecimal("100"), BigDecimal.ONE, BigDecimal.ZERO, Instant.now())));
        assertEquals(Boolean.FALSE, org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "prepareEntryProtectionCleanup", 1L, "BTCUSDT", true));
        verify(gateway, never()).cancelProtectionOrder(any());
        verify(gateway, never()).cancelOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"0.3", "0.8"})
    void unifiedFirstProfitDeductsFreshExchangeAndLocalFills(String exchangeFilled) {
        var old = scopedStop("FIRST_TP", "101");
        position.setProtectionPolicyVersion(2);
        position.setQuantity(new BigDecimal("1.5"));
        old.setOrderType("TAKE_PROFIT_MARKET");
        old.setStatus("FINISHED");
        old.setQuantity(new BigDecimal(exchangeFilled));
        old.setExecutedQuantity(new BigDecimal(exchangeFilled));
        when(mapper.selectList(any())).thenAnswer(call -> selectedStops(call, List.of(old)));
        when(gateway.queryProtectionOrder(any(), eq(55L), any(), any(), org.mockito.ArgumentMatchers.<Long>nullable(Long.class))).thenReturn(new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 55L, old.getClientOrderId(), "FINISHED", "SELL", "BOTH", "TAKE_PROFIT_MARKET", old.getQuantity(),
            new BigDecimal("101"), Instant.now(), new BigDecimal(exchangeFilled), true, false, null, null, null, null, "CONTRACT_PRICE"));
        var firstProfitRequest = new java.util.concurrent.atomic.AtomicReference<ExchangeGateway.ProtectionOrderRequest>();
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            ExchangeGateway.ProtectionOrderRequest request = call.getArgument(0);
            firstProfitRequest.set(request);
            return new ExchangeGateway.ProtectionOrderResult(66L, request.clientOrderId(), "NEW");
        });
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), any(), org.mockito.ArgumentMatchers.<Long>nullable(Long.class))).thenAnswer(call -> {
            ExchangeGateway.ProtectionOrderRequest request = firstProfitRequest.get();
            return new ExchangeGateway.ProtectionOrderSnapshot(request.symbol(), 66L, request.clientOrderId(), "NEW",
                request.side(), request.positionSide(), request.orderType(), request.quantity(), request.stopPrice(),
                Instant.now(), BigDecimal.ZERO, true, false, null, null, null, null, "CONTRACT_PRICE");
        });
        var first = new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET", new BigDecimal("0.5"),
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("101"), "first profit");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "syncStrategyProtections", 1L, position, new BigDecimal("2"),
            List.of(first), new BigDecimal("0.8"), new BigDecimal("0.2"), true);
        if ("0.8".equals(exchangeFilled)) {
            verify(gateway, never()).placeProtectionOrder(any());
        } else {
            verify(gateway).placeProtectionOrder(argThat(request -> new BigDecimal("0.5").compareTo(request.quantity()) == 0));
        }
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void manualRecheckKeepsCancelGuardWhenBinanceTriggerPriceDoesNotMatchLocalIntent() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "cancel-key", "PROTECT_CANCEL", local.getClientOrderId(), "UNKNOWN", 55L);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        var mismatched = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "CANCELED", "SELL", "BOTH",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("98"), Instant.now(), BigDecimal.ZERO, true, false, null, null, null, null, "CONTRACT_PRICE");
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(mismatched, mismatched);

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "cancel-key", local.getClientOrderId()));

        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
    }

    @Test
    void manualRecheckRecoversConfigAppliedTicketOnlyAfterExactExchangeSettingsMatch() {
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "config-key", "CONFIG_SETTINGS",
            "SETTINGS:ISOLATED:10", "CONFIG_APPLIED", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(dispatcher.matchesConfigurationIntent(1L, "BTCUSDT", "ISOLATED", 10)).thenReturn(true);
        when(gateway.querySymbolTradingSettings(any(), eq("BTCUSDT")))
            .thenReturn(new org.dromara.quant.exchange.ExchangeAccountPort.SymbolTradingSettings("BTCUSDT", "ISOLATED", 10));
        when(dispatcher.recoveredConfigurationFromExchange(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10", "ISOLATED", 10))
            .thenReturn(true);

        assertTrue(service.recheckProtectionDispatch(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10"));

        verify(gateway, times(2)).querySymbolTradingSettings(any(), eq("BTCUSDT"));
        verify(dispatcher).recoveredConfigurationFromExchange(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10", "ISOLATED", 10);
    }

    @Test
    void manualRecheckRetriesOnceAfterSchedulerConfirmsReadWasNotSent() {
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "config-key", "CONFIG_SETTINGS",
            "SETTINGS:ISOLATED:10", "CONFIG_APPLIED", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(dispatcher.matchesConfigurationIntent(1L, "BTCUSDT", "ISOLATED", 10)).thenReturn(true);
        when(gateway.querySymbolTradingSettings(any(), eq("BTCUSDT")))
            .thenThrow(new org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException(1L))
            .thenReturn(new org.dromara.quant.exchange.ExchangeAccountPort.SymbolTradingSettings("BTCUSDT", "ISOLATED", 10));
        when(dispatcher.recoveredConfigurationFromExchange(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10", "ISOLATED", 10))
            .thenReturn(true);

        assertTrue(service.recheckProtectionDispatch(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10"));

        verify(gateway, times(3)).querySymbolTradingSettings(any(), eq("BTCUSDT"));
        verify(dispatcher).recoveredConfigurationFromExchange(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10", "ISOLATED", 10);
    }

    @Test
    void manualRecheckDoesNotChangeSettingsWhileExchangePositionExists() {
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "config-key", "CONFIG_SETTINGS",
            "SETTINGS:ISOLATED:10", "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(dispatcher.matchesConfigurationIntent(1L, "BTCUSDT", "ISOLATED", 10)).thenReturn(true);
        when(gateway.querySymbolTradingSettings(any(), eq("BTCUSDT")))
            .thenReturn(new org.dromara.quant.exchange.ExchangeAccountPort.SymbolTradingSettings("BTCUSDT", "CROSSED", 5));
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.PositionSnapshot("BTCUSDT", "LONG", BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 5, null, null, Instant.now())));

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10"));

        verify(gateway, never()).setMarginType(any(), any(), any());
        verify(gateway, never()).setLeverage(any(), any(), anyInt());
        verify(dispatcher, never()).recoveredConfigurationFromExchange(any(), any(), any(), any(), any(), anyInt());
    }

    @Test
    void manualRecheckDoesNotWriteWhenTicketTargetDiffersFromDurableConfigurationIntent() {
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "config-key", "CONFIG_SETTINGS",
            "SETTINGS:ISOLATED:10", "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(dispatcher.matchesConfigurationIntent(1L, "BTCUSDT", "ISOLATED", 10)).thenReturn(false);

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10"));

        verify(gateway, never()).querySymbolTradingSettings(any(), any());
        verify(gateway, never()).setMarginType(any(), any(), any());
        verify(gateway, never()).setLeverage(any(), any(), anyInt());
        verify(dispatcher, never()).recoveredConfigurationFromExchange(any(), any(), any(), any(), any(), anyInt());
    }

    @Test
    void manualRecheckConvergesUnknownConfigurationToThePersistedTargetBeforeReleasingGuard() {
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "config-key", "CONFIG_SETTINGS",
            "SETTINGS:ISOLATED:10", "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(dispatcher.matchesConfigurationIntent(1L, "BTCUSDT", "ISOLATED", 10)).thenReturn(true);
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.querySymbolTradingSettings(any(), eq("BTCUSDT")))
            .thenReturn(new org.dromara.quant.exchange.ExchangeAccountPort.SymbolTradingSettings("BTCUSDT", "CROSSED", 5),
                new org.dromara.quant.exchange.ExchangeAccountPort.SymbolTradingSettings("BTCUSDT", "ISOLATED", 10));
        when(dispatcher.recoveredConfigurationFromExchange(1L, "BTCUSDT", "config-key",
            "SETTINGS:ISOLATED:10", "ISOLATED", 10)).thenReturn(true);

        assertTrue(service.recheckProtectionDispatch(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10"));

        var sequence = inOrder(gateway, dispatcher);
        sequence.verify(gateway).querySymbolTradingSettings(any(), eq("BTCUSDT"));
        sequence.verify(gateway).setMarginType(any(), eq("BTCUSDT"), eq("ISOLATED"));
        sequence.verify(gateway).setLeverage(any(), eq("BTCUSDT"), eq(10));
        sequence.verify(gateway).querySymbolTradingSettings(any(), eq("BTCUSDT"));
        sequence.verify(dispatcher).recoveredConfigurationFromExchange(1L, "BTCUSDT", "config-key",
            "SETTINGS:ISOLATED:10", "ISOLATED", 10);
    }

    @Test
    void manualRecheckKeepsUnknownConfigurationBlockedWhenFinalExchangeReadDoesNotMatch() {
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "config-key", "CONFIG_SETTINGS",
            "SETTINGS:ISOLATED:10", "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(dispatcher.matchesConfigurationIntent(1L, "BTCUSDT", "ISOLATED", 10)).thenReturn(true);
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.querySymbolTradingSettings(any(), eq("BTCUSDT")))
            .thenReturn(new org.dromara.quant.exchange.ExchangeAccountPort.SymbolTradingSettings("BTCUSDT", "CROSSED", 5),
                new org.dromara.quant.exchange.ExchangeAccountPort.SymbolTradingSettings("BTCUSDT", "CROSSED", 5));

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:10"));

        verify(gateway).setMarginType(any(), eq("BTCUSDT"), eq("ISOLATED"));
        verify(gateway).setLeverage(any(), eq("BTCUSDT"), eq(10));
        verify(dispatcher, never()).recoveredConfigurationFromExchange(any(), any(), any(), any(), any(), anyInt());
    }

    @Test
    void manualRecheckRecoversFullyFilledTriggeredProtectionCreate() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setPositionCycleKey("cycle-1");
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", 55L);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        var algo = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED", "SELL", "BOTH",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ONE, true, false, 77L, new BigDecimal("99"), null, null, "CONTRACT_PRICE");
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 77L, local.getClientOrderId(), "SELL", "MARKET", "FILLED",
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ONE, Instant.now(), new BigDecimal("99"), "BOTH", true, Instant.now(), false);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(algo, algo);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(77L), isNull())).thenReturn(child, child);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(dispatcher.recoveredFromExchange(1L, "BTCUSDT", "create-key", local.getClientOrderId(), 55L)).thenReturn(true);

        assertTrue(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));

        verify(dispatcher).recoveredFromExchange(1L, "BTCUSDT", "create-key", local.getClientOrderId(), 55L);
        assertEquals("FINISHED", local.getStatus());
        assertEquals(0, BigDecimal.ONE.compareTo(local.getExecutedQuantity()));
    }

    @Test
    void manualRecheckKeepsDispatchBlockedWhenTriggeredChildWasOnlyPartiallyFilled() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setPositionCycleKey("cycle-1");
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", 55L);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        var algo = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED", "SELL", "BOTH",
            "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), new BigDecimal("0.2"), true, false, 77L, new BigDecimal("99"), null, null, "CONTRACT_PRICE");
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 77L, local.getClientOrderId(), "SELL", "MARKET", "CANCELED",
            BigDecimal.ZERO, BigDecimal.ONE, new BigDecimal("0.2"), Instant.now(), new BigDecimal("99"), "BOTH", true, Instant.now(), false);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(algo, algo);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(77L), isNull())).thenReturn(child, child);

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));

        assertEquals("FINISHED", local.getStatus());
        assertEquals(0, local.getExecutedQuantity().compareTo(new BigDecimal("0.2")));
        assertEquals(0, local.getActualFillPrice().compareTo(new BigDecimal("99")));
        verify(mapper, times(2)).updateById(local);
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
    }

    @Test
    void manualRecheckRecoversUnknownConfigurationWhenExchangeAlreadyMatchesDurableIntent() {
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "config-key", "CONFIG_SETTINGS",
            "SETTINGS:ISOLATED:5", "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(dispatcher.matchesConfigurationIntent(1L, "BTCUSDT", "ISOLATED", 5)).thenReturn(true);
        when(gateway.querySymbolTradingSettings(any(), eq("BTCUSDT")))
            .thenReturn(new org.dromara.quant.exchange.ExchangeAccountPort.SymbolTradingSettings("BTCUSDT", "ISOLATED", 5));
        when(dispatcher.recoveredConfigurationFromExchange(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:5", "ISOLATED", 5))
            .thenReturn(true);

        assertTrue(service.recheckProtectionDispatch(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:5"));

        verify(gateway, never()).setMarginType(any(), any(), any());
        verify(gateway, never()).setLeverage(any(), any(), anyInt());
        verify(dispatcher).recoveredConfigurationFromExchange(1L, "BTCUSDT", "config-key", "SETTINGS:ISOLATED:5", "ISOLATED", 5);
    }

    @Test
    void flatAndIdleCycleSupersedesUnknownProtectionCreateWithoutClaimingExchangeCancellation() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionCycleKey("closed-cycle");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        local.setExecutedQuantity(BigDecimal.ZERO);
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(null);
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        QuantPosition closed = new QuantPosition();
        closed.setId(10L);
        closed.setCredentialId(1L);
        closed.setSymbol("BTCUSDT");
        closed.setQuantity(BigDecimal.ZERO);
        when(positionMapper.selectById(10L)).thenReturn(closed);
        when(dispatcher.supersedeProtectionCreate(1L, "BTCUSDT", "create-key", local.getClientOrderId())).thenReturn(true);

        assertTrue(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));
        assertEquals("SUPERSEDED", local.getStatus());
        verify(dispatcher).supersedeProtectionCreate(1L, "BTCUSDT", "create-key", local.getClientOrderId());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void unknownProtectionCreateChecksActiveSiblingOnExchangeButKeepsDispatchBlocked() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionCycleKey("closed-cycle");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        local.setExecutedQuantity(BigDecimal.ZERO);
        QuantProtectionOrder hardStop = scopedStop("HARD_STOP", "99");
        hardStop.setId(9L);
        hardStop.setClientOrderId("QHARD_sibling");
        hardStop.setPositionCycleKey("closed-cycle");
        hardStop.setExchangeOrderId(66L);
        hardStop.setStatus("WORKING");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE",
            local.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        QuantPosition flatPosition = new QuantPosition();
        flatPosition.setId(10L);
        flatPosition.setCredentialId(1L);
        flatPosition.setSymbol("BTCUSDT");
        flatPosition.setQuantity(BigDecimal.ZERO);
        when(positionMapper.selectById(10L)).thenReturn(flatPosition);
        when(mapper.selectOne(any())).thenReturn(local);
        when(mapper.selectList(any())).thenReturn(List.of(local, hardStop));
        when(gateway.queryProtectionOrder(any(), org.mockito.ArgumentMatchers.<Long>nullable(Long.class), any(), any(),
            org.mockito.ArgumentMatchers.<Long>nullable(Long.class)))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException())
            .thenReturn(new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 66L, hardStop.getClientOrderId(), "NEW",
                "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ZERO, true, false, null, null, null, null, "CONTRACT_PRICE"));

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));

        assertEquals("UNKNOWN", local.getStatus());
        verify(gateway).queryProtectionOrder(any(), eq(66L), eq(hardStop.getClientOrderId()), eq("BTCUSDT"), any());
        verify(dispatcher, never()).supersedeProtectionCreate(any(), any(), any(), any());
        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"expired","working","wrong-id","filled","child","exchange-open","foreign","live","wrong-cycle","gate-changed"})
    void flatUnknownNativeStepRecoversOnlyExactExpiredHardStop(String scenario) {
        var hard = scopedStop("HARD_STOP", "99");
        hard.setId(9L); hard.setClientOrderId("QHARD_expired"); hard.setExchangeOrderId(66L);
        hard.setClosePosition(true); hard.setWorkingType("MARK_PRICE"); hard.setExecutedQuantity(BigDecimal.ZERO);
        var step = scopedStop("DUAL_HEDGE_STEP_SL", "101");
        step.setId(10L); step.setClientOrderId("QSTOP_unknown"); step.setClosePosition(true);
        step.setWorkingType("MARK_PRICE"); step.setExchangeOrderId(null); step.setStatus("UNKNOWN"); step.setExecutedQuantity(BigDecimal.ZERO);
        if ("wrong-cycle".equals(scenario)) hard.setPositionCycleKey("other-cycle");
        var flat = new QuantPosition();
        flat.setId(hard.getPositionId()); flat.setCredentialId(1L); flat.setSymbol("BTCUSDT");
        flat.setPositionSide("LONG"); flat.setQuantity(BigDecimal.ZERO);
        when(positionMapper.selectById(hard.getPositionId())).thenReturn(flat);
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test","test","HMAC",
            "live".equals(scenario) ? "LIVE" : "TESTNET"));
        var active = new LiveOrderDispatcher.ActiveDispatch(1L,"BTCUSDT","create-key","PROTECT_CREATE",step.getClientOrderId(),"UNKNOWN",null);
        var other = new LiveOrderDispatcher.ActiveDispatch(1L,"BTCUSDT","other-key","PROTECT_CANCEL",hard.getClientOrderId(),"UNKNOWN",null);
        when(dispatcher.activeDispatch(1L,"BTCUSDT")).thenReturn(active, "gate-changed".equals(scenario) ? other : active);
        when(mapper.selectOne(any())).thenReturn(step);
        when(mapper.selectList(any())).thenReturn(List.of(hard,step));
        when(gateway.queryProtectionOrder(any(), isNull(), eq(step.getClientOrderId()),eq("BTCUSDT"),any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());
        var exact = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT","wrong-id".equals(scenario) ? 67L : 66L,
            hard.getClientOrderId(),"working".equals(scenario) ? "NEW" : "EXPIRED","SELL","LONG","STOP_MARKET",
            BigDecimal.ZERO,hard.getStopPrice(),Instant.now(),"filled".equals(scenario) ? BigDecimal.ONE : BigDecimal.ZERO,
            true,true,"child".equals(scenario) ? 88L : null,null,null,null,"MARK_PRICE");
        when(gateway.queryProtectionOrder(any(),eq(66L),eq(hard.getClientOrderId()),eq("BTCUSDT"),any())).thenReturn(exact);
        when(gateway.queryPositions(any(),eq("BTCUSDT"))).thenReturn("exchange-open".equals(scenario)
            ? List.of(mock(ExchangeGateway.PositionSnapshot.class)) : List.of());
        when(gateway.queryOrders(any(),eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(),eq("BTCUSDT"))).thenReturn("foreign".equals(scenario) ? List.of(exact) : List.of());
        when(dispatcher.supersedeProtectionCreate(1L,"BTCUSDT","create-key",step.getClientOrderId())).thenReturn(true);
        assertEquals("expired".equals(scenario),service.recheckProtectionDispatch(1L,"BTCUSDT","create-key",step.getClientOrderId()));
        assertEquals("expired".equals(scenario) ? "EXPIRED" : "WORKING",hard.getStatus());
        assertEquals("expired".equals(scenario) ? "SUPERSEDED" : "UNKNOWN",step.getStatus());
        verify(dispatcher, times("expired".equals(scenario) ? 1 : 0)).supersedeProtectionCreate(1L,"BTCUSDT","create-key",step.getClientOrderId());
        verify(gateway,never()).placeProtectionOrder(any());
        verify(gateway,never()).cancelProtectionOrder(any());
    }

    @Test
    void exactExchangeAbsenceSupersedesUnknownProtectionOnlyWhenCycleAndExchangeAreFlatAndIdle() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setPositionCycleKey("closed-cycle");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        local.setExecutedQuantity(BigDecimal.ZERO);
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        QuantPosition closed = new QuantPosition();
        closed.setId(10L);
        closed.setCredentialId(1L);
        closed.setSymbol("BTCUSDT");
        closed.setQuantity(BigDecimal.ZERO);
        when(positionMapper.selectById(10L)).thenReturn(closed);
        when(dispatcher.supersedeProtectionCreate(1L, "BTCUSDT", "create-key", local.getClientOrderId())).thenReturn(true);

        assertTrue(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));

        assertEquals("SUPERSEDED", local.getStatus());
        verify(dispatcher).supersedeProtectionCreate(1L, "BTCUSDT", "create-key", local.getClientOrderId());
        verify(gateway).queryPositions(any(), eq("BTCUSDT"));
        verify(gateway).queryOrders(any(), eq("BTCUSDT"));
        verify(gateway).queryProtectionOrders(any(), eq("BTCUSDT"));
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void exactExchangeAbsenceKeepsUnknownProtectionBlockedWhileLocalCycleIsOpen() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setPositionCycleKey("open-cycle");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        local.setExecutedQuantity(BigDecimal.ZERO);
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any()))
            .thenThrow(new org.dromara.quant.exchange.ExchangeTradingPort.ProtectionOrderAbsentException());
        QuantPosition open = new QuantPosition();
        open.setId(10L);
        open.setCredentialId(1L);
        open.setSymbol("BTCUSDT");
        open.setQuantity(BigDecimal.ONE);
        when(positionMapper.selectById(10L)).thenReturn(open);

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));

        assertEquals("UNKNOWN", local.getStatus());
        verify(dispatcher, never()).supersedeProtectionCreate(any(), any(), any(), any());
        verify(gateway, never()).queryPositions(any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void activeProtectionRecoveryRejectsMismatchedReduceOnlyIdentity() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionSide("LONG");
        local.setStatus("UNKNOWN");
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "NEW", "SELL", "BOTH",
                "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ZERO, false, false, null, null, null, null, "CONTRACT_PRICE"));

        assertFalse(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));

        assertEquals("UNKNOWN", local.getStatus());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
        verify(dispatcher, never()).recoverVerifiedProtection(any(), any(), any(), any(), any());
    }

    @Test
    void triggeredProtectionWithMissingChildIsSupersededOnlyWhenCycleAndExchangeAreFlatAndIdle() {
        QuantProtectionOrder local = order();
        local.setCredentialId(1L);
        local.setPositionCycleKey("closed-cycle");
        local.setStatus("UNKNOWN");
        local.setExchangeOrderId(null);
        local.setExecutedQuantity(BigDecimal.ZERO);
        var active = new LiveOrderDispatcher.ActiveDispatch(1L, "BTCUSDT", "create-key", "PROTECT_CREATE", local.getClientOrderId(), "UNKNOWN", null);
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(active);
        when(mapper.selectOne(any())).thenReturn(local);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "FINISHED", "SELL", "BOTH",
                "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), null, true, false, 77L, new BigDecimal("99"), null, null, "CONTRACT_PRICE"));
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(77L), isNull())).thenReturn(null);
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        QuantPosition closed = new QuantPosition();
        closed.setId(10L);
        closed.setCredentialId(1L);
        closed.setSymbol("BTCUSDT");
        closed.setQuantity(BigDecimal.ZERO);
        when(positionMapper.selectById(10L)).thenReturn(closed);
        when(dispatcher.supersedeProtectionCreate(1L, "BTCUSDT", "create-key", local.getClientOrderId())).thenReturn(true);

        assertTrue(service.recheckProtectionDispatch(1L, "BTCUSDT", "create-key", local.getClientOrderId()));
        assertEquals("SUPERSEDED", local.getStatus());
        verify(dispatcher).supersedeProtectionCreate(1L, "BTCUSDT", "create-key", local.getClientOrderId());
        verify(dispatcher, never()).recoveredFromExchange(any(), any(), any(), any(), any());
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void firstProfitFinishingBetweenFactReadAndActiveLookupDoesNotCreateSecondIntent() {
        var old = scopedStop("FIRST_TP", "101");
        old.setOrderType("TAKE_PROFIT_MARKET");
        position.setProtectionPolicyVersion(2);
        when(mapper.selectList(any())).thenAnswer(call -> {
            var query = call.<com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<QuantProtectionOrder>>getArgument(0);
            if (query.getSqlSegment().contains("status IN")) {
                old.setStatus("FINISHED"); // 私有成交事件在精确查询后、活动订单查询前到达。
                old.setExecutedQuantity(BigDecimal.ONE);
            }
            return selectedStops(call, List.of(old));
        });
        when(gateway.queryProtectionOrder(any(), eq(55L), any(), any(), any())).thenReturn(new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 55L, old.getClientOrderId(), "NEW", "SELL", "BOTH", "TAKE_PROFIT_MARKET", BigDecimal.ONE,
            new BigDecimal("101"), Instant.now(), BigDecimal.ZERO, true, false, null, null, null, null, "CONTRACT_PRICE"));
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderResult(66L,
            call.<ExchangeGateway.ProtectionOrderRequest>getArgument(0).clientOrderId(), "NEW"));
        when(gateway.queryProtectionOrder(any(), eq(66L), any(), any(), any())).thenAnswer(call -> new ExchangeGateway.ProtectionOrderSnapshot(
            "BTCUSDT", 66L, call.getArgument(2), "NEW", "SELL", "BOTH", "TAKE_PROFIT_MARKET", BigDecimal.ONE,
            new BigDecimal("101"), Instant.now(), BigDecimal.ZERO, true, false, null, null, null, null, "CONTRACT_PRICE"));
        var first = new org.dromara.quant.strategy.ProtectionSignal("FIRST_TP", "TAKE_PROFIT_MARKET", new BigDecimal("0.5"),
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.INITIAL, new BigDecimal("101"), "first profit");
        assertThrows(IllegalStateException.class, () -> service.syncStrategyProtections(1L, position, new BigDecimal("2"),
            List.of(first), BigDecimal.ONE, BigDecimal.ZERO, true));
        verify(gateway, never()).placeProtectionOrder(any());
    }

    @Test
    void entryProtectionCleanupKeepsIndependentPreAndPostExchangeVerification() {
        when(mapper.selectList(any())).thenReturn(List.of());
        when(gateway.queryPositions(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(dispatcher.activeDispatch(1L, "BTCUSDT")).thenReturn(null);

        assertTrue(service.prepareEntryProtectionCleanup(1L, "BTCUSDT", true));

        verify(gateway, times(2)).queryPositions(any(), eq("BTCUSDT"));
        verify(gateway, times(2)).queryOrders(any(), eq("BTCUSDT"));
        verify(gateway, times(2)).queryProtectionOrders(any(), eq("BTCUSDT"));
        verify(dispatcher, times(2)).activeDispatch(1L, "BTCUSDT");
    }

    @Test
    void fullExitQuiescenceOwnsTargetLeaseBeforeSendingProtectionCancel() {
        position.setProtectionCycleKey("cycle");
        QuantProtectionOrder local = order();
        local.setProtectionType("FIRST_TP");
        local.setPositionCycleKey("cycle");
        local.setStatus("WORKING");

        ProtectionTargetCoordinator targets = mock(ProtectionTargetCoordinator.class);
        ProtectionTargetCoordinator.Lease lease = mock(ProtectionTargetCoordinator.Lease.class);
        java.util.concurrent.atomic.AtomicBoolean targetLeaseAcquired = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean cancelStartedWithoutTargetLease = new java.util.concurrent.atomic.AtomicBoolean();
        when(targets.acquire(eq(1L), any(QuantPosition.class), eq("FIRST_TP"))).thenAnswer(call -> {
            targetLeaseAcquired.set(true);
            return lease;
        });
        when(lease.state()).thenReturn(new ProtectionTargetCoordinator.State(0, 0, 0, null, null, null, null, null, null));
        doAnswer(call -> {
            if (!targetLeaseAcquired.get()) {
                cancelStartedWithoutTargetLease.set(true);
            }
            return null;
        }).when(gateway).cancelProtectionOrder(any());
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any()))
            .thenReturn(snapshot(local, 55L, "CANCELED", BigDecimal.ZERO));

        ProtectionOrderService coordinatedService = new ProtectionOrderService(gateway, mapper, execution, targets);
        coordinatedService.setLiveOrderDispatcher(dispatcher);
        coordinatedService.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));

        assertTrue(coordinatedService.quiesceCycleProtections(1L, position));

        assertFalse(cancelStartedWithoutTargetLease.get(), "必须先取得保护目标租约，再向交易所发送撤单");
        verify(targets).acquire(eq(1L), any(QuantPosition.class), eq("FIRST_TP"));
        verify(lease).close();
        verify(dispatcher).acknowledged(any(LiveOrderDispatcher.Ticket.class), eq(55L));
    }

    @Test
    void publicHardStopPlacementUsesTheCoordinatedTargetLifecycle() {
        ProtectionTargetCoordinator targets = mock(ProtectionTargetCoordinator.class);
        ProtectionTargetCoordinator.Lease lease = mock(ProtectionTargetCoordinator.Lease.class);
        java.util.concurrent.atomic.AtomicBoolean targetLeaseAcquired = new java.util.concurrent.atomic.AtomicBoolean();
        when(targets.acquire(eq(1L), any(QuantPosition.class), eq("HARD_STOP"))).thenAnswer(call -> {
            targetLeaseAcquired.set(true);
            return lease;
        });
        when(lease.state()).thenReturn(new ProtectionTargetCoordinator.State(0, 0, 0, null, null, null, null, null, null));
        doAnswer(call -> {
            QuantProtectionOrder candidate = call.getArgument(0);
            java.util.function.Consumer<QuantProtectionOrder> persist = call.getArgument(3);
            persist.accept(candidate);
            return null;
        }).when(lease).prepare(any(QuantProtectionOrder.class), anyInt(),
            org.mockito.ArgumentMatchers.<QuantProtectionOrder>nullable(QuantProtectionOrder.class), any());
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            assertTrue(targetLeaseAcquired.get(), "必须先取得保护目标租约，再发送保护单");
            ExchangeGateway.ProtectionOrderRequest request = call.getArgument(0);
            return new ExchangeGateway.ProtectionOrderResult(55L, request.clientOrderId(), "NEW");
        });
        when(gateway.queryProtectionOrder(any(), eq(55L), any(), eq("BTCUSDT"), any())).thenAnswer(call ->
            snapshot(55L, call.getArgument(2), BigDecimal.ONE, "NEW", null));

        ProtectionOrderService coordinatedService = new ProtectionOrderService(gateway, mapper, execution, targets);
        coordinatedService.setLiveOrderDispatcher(dispatcher);
        coordinatedService.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));

        QuantProtectionOrder created = coordinatedService.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), true);

        assertEquals("WORKING", created.getStatus());
        assertEquals(55L, created.getExchangeOrderId());
        verify(targets).acquire(eq(1L), any(QuantPosition.class), eq("HARD_STOP"));
        verify(lease).prepare(any(QuantProtectionOrder.class), eq(0),
            org.mockito.ArgumentMatchers.<QuantProtectionOrder>nullable(QuantProtectionOrder.class), any());
        verify(lease).confirmed(created, 0);
        verify(lease).close();
        verify(dispatcher).acknowledged(any(LiveOrderDispatcher.Ticket.class), eq(55L));
    }

    @Test
    void paperProtectionMustNotConfirmWhenAcceptedStateCannotBePersisted() {
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test", "test", "HMAC", "PAPER"));
        ProtectionTargetCoordinator targets = mock(ProtectionTargetCoordinator.class);
        ProtectionTargetCoordinator.Lease lease = mock(ProtectionTargetCoordinator.Lease.class);
        when(targets.acquire(eq(1L), any(QuantPosition.class), eq("HARD_STOP"))).thenReturn(lease);
        when(lease.state()).thenReturn(new ProtectionTargetCoordinator.State(0, 0, 0, null, null, null, null, null, null));
        doAnswer(call -> {
            QuantProtectionOrder candidate = call.getArgument(0);
            java.util.function.Consumer<QuantProtectionOrder> persist = call.getArgument(3);
            persist.accept(candidate);
            return null;
        }).when(lease).prepare(any(QuantProtectionOrder.class), anyInt(),
            org.mockito.ArgumentMatchers.<QuantProtectionOrder>nullable(QuantProtectionOrder.class), any());
        when(gateway.placeProtectionOrder(any())).thenAnswer(call -> {
            ExchangeGateway.ProtectionOrderRequest request = call.getArgument(0);
            return new ExchangeGateway.ProtectionOrderResult(null, request.clientOrderId(), "PAPER_ACCEPTED");
        });
        when(mapper.updateById(any(QuantProtectionOrder.class))).thenReturn(0, 1);

        ProtectionOrderService coordinatedService = new ProtectionOrderService(gateway, mapper, execution, targets);
        coordinatedService.setLiveOrderDispatcher(dispatcher);
        coordinatedService.setExchangeTradingRuleCache(new org.dromara.quant.exchange.ExchangeTradingRuleCache(gateway));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> coordinatedService.ensureMarginHardStop(1L, position, new BigDecimal("0.1"), false));

        assertTrue(failure.getMessage().contains("模拟保护单已提交但本地状态未可靠写入"));
        verify(gateway).placeProtectionOrder(any());
        verify(lease, never()).confirmed(any(QuantProtectionOrder.class), anyInt());
        verify(lease).close();
        verify(dispatcher, never()).begin(any(), any(), any(), any(), any(), any(), any());
    }

    private List<QuantProtectionOrder> selectedStops(org.mockito.invocation.InvocationOnMock call, List<QuantProtectionOrder> rows) {
        var query = call.<com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<QuantProtectionOrder>>getArgument(0);
        String sql = query.getSqlSegment();
        var values = query.getParamNameValuePairs().values();
        return rows.stream().filter(row -> values.contains(row.getProtectionType()))
            .filter(row -> !sql.contains("status IN") && !sql.contains("status =") || values.contains(row.getStatus()))
            .filter(row -> !sql.contains("id <>") || !values.contains(row.getId())).toList();
    }

    private QuantProtectionOrder scopedStop(String type, String price) {
        position.setProtectionCycleKey("current-cycle");
        var result = order();
        result.setCredentialId(1L);
        result.setProtectionType(type);
        result.setPositionSide(position.getPositionSide());
        result.setPositionCycleKey("current-cycle");
        result.setStopPrice(new BigDecimal(price));
        return result;
    }

    private org.dromara.quant.strategy.ProtectionSignal stopSignal(String type, String price) {
        return new org.dromara.quant.strategy.ProtectionSignal(type, "STOP_MARKET", BigDecimal.ONE,
            org.dromara.quant.strategy.ProtectionSignal.QuantityBase.CURRENT, new BigDecimal(price), "test", "STEP_TP".equals(type) ? 1 : 0);
    }

    private ExchangeGateway.ProtectionOrderSnapshot snapshot(QuantProtectionOrder local, Long id, String status, BigDecimal filled) {
        String side = "SHORT".equalsIgnoreCase(local.getPositionSide()) ? "BUY" : "SELL";
        String workingType = local.getWorkingType() == null ? "CONTRACT_PRICE" : local.getWorkingType();
        return new ExchangeGateway.ProtectionOrderSnapshot(local.getSymbol(), id, local.getClientOrderId(), status, side, "BOTH",
            local.getOrderType(), local.getQuantity(), local.getStopPrice(), Instant.now(), filled, true, false,
            null, null, null, null, workingType);
    }

    private ExchangeGateway.ProtectionOrderSnapshot snapshot(Long id, String clientId, BigDecimal qty, String status, BigDecimal filled) {
        return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", id, clientId, status, "SELL", "BOTH", "STOP_MARKET", qty, new BigDecimal("99"), Instant.now(), filled,
            true, false, null, null, null, null, "CONTRACT_PRICE");
    }

    private ExchangeGateway.ProtectionOrderSnapshot snapshot(Long id, String clientId, BigDecimal qty, String status, BigDecimal filled, BigDecimal triggerPrice) {
        return new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", id, clientId, status, "SELL", "BOTH", "STOP_MARKET", qty, triggerPrice, Instant.now(), filled,
            true, false, null, null, null, null, "CONTRACT_PRICE");
    }

    private ExchangeGateway.ProtectionOrderSnapshot snapshot(Long id, ExchangeGateway.ProtectionOrderRequest request, String clientOrderId, String status, BigDecimal filled) {
        return new ExchangeGateway.ProtectionOrderSnapshot(request.symbol(), id, clientOrderId, status, request.side(), request.positionSide(),
            request.orderType(), request.quantity(), request.stopPrice(), Instant.now(), filled, true, false,
            null, null, null, null, request.workingType());
    }

    @Test
    void triggeredProtectionSnapshotKeepsWorkingTypeWhenMergedWithChildOrder() {
        QuantProtectionOrder local = order();
        local.setWorkingType("MARK_PRICE");
        Instant createdAt = Instant.now();
        var algo = new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, local.getClientOrderId(), "TRIGGERED",
            "SELL", "BOTH", "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), createdAt,
            BigDecimal.ZERO, true, false, 777L, new BigDecimal("98.5"), createdAt, createdAt, "MARK_PRICE");
        var child = new ExchangeGateway.OrderSnapshot("BTCUSDT", 777L, local.getClientOrderId(), "SELL", "MARKET", "CANCELED",
            BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO, createdAt, null, "BOTH", true, createdAt, false);
        when(gateway.queryProtectionOrder(any(), eq(55L), eq(local.getClientOrderId()), eq("BTCUSDT"), any())).thenReturn(algo);
        when(gateway.queryOrder(any(), eq("BTCUSDT"), eq(777L), isNull())).thenReturn(child);

        ExchangeGateway.ProtectionOrderSnapshot merged = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
            service, "readProtectionSnapshot",
            new ExchangeGateway.Credential("test", "test", "HMAC", "LIVE"), local);

        assertNotNull(merged);
        assertEquals("FINISHED", merged.status());
        assertEquals("MARK_PRICE", merged.workingType());
    }

    @Test
    void hardStopRecoveryRejectsExchangeWorkingTypeThatDiffersFromPersistedIntent() {
        position.setProtectionCycleKey("cycle-a");
        position.setProtectionPolicyVersion(3);
        QuantProtectionOrder local = order();
        local.setProtectionType("HARD_STOP");
        local.setPositionCycleKey("cycle-a");
        local.setWorkingType("MARK_PRICE");
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenReturn(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 55L, "QFTP_test", "NEW", "SELL", "BOTH",
                "STOP_MARKET", BigDecimal.ONE, new BigDecimal("99"), Instant.now(), BigDecimal.ZERO,
                true, false, null, null, null, null, "CONTRACT_PRICE"));

        assertFalse(service.isSingleHardStopWorking(1L, position));

        verify(gateway).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(mapper, never()).updateById(org.mockito.ArgumentMatchers.<QuantProtectionOrder>argThat(
            candidate -> "WORKING".equals(candidate.getStatus())));
    }

    @Test
    void recoveryRejectsDuplicateActiveHardStopsWithinTheSameCycle() {
        position.setProtectionCycleKey("cycle-a");
        QuantProtectionOrder first = order();
        first.setProtectionType("HARD_STOP");
        first.setPositionCycleKey("cycle-a");
        QuantProtectionOrder second = order();
        second.setId(9L);
        second.setProtectionType("HARD_STOP");
        second.setPositionCycleKey("cycle-a");
        when(mapper.selectList(any())).thenReturn(List.of(first, second));

        assertFalse(service.isSingleHardStopWorking(1L, position));
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
    }

    @Test
    void recoveryRejectsMissingHardStopWithinTheSameCycle() {
        position.setProtectionCycleKey("cycle-a");
        when(mapper.selectList(any())).thenReturn(List.of());

        assertFalse(service.isSingleHardStopWorking(1L, position));
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
    }

    @Test
    void duplicateHardStopsRemainBlockedWhenExchangeIdentityCannotBeConfirmed() {
        position.setProtectionCycleKey("cycle-a");
        QuantProtectionOrder first = order();
        first.setProtectionType("HARD_STOP");
        first.setPositionCycleKey("cycle-a");
        QuantProtectionOrder second = order();
        second.setId(9L);
        second.setClientOrderId("QHARD_second");
        second.setProtectionType("HARD_STOP");
        second.setPositionCycleKey("cycle-a");
        when(mapper.selectList(any())).thenReturn(List.of(first, second));
        doThrow(new IllegalStateException("exchange query timeout"))
            .when(gateway).queryProtectionOrder(any(), any(), any(), any(), any());

        assertFalse(service.reconcileDuplicateHardStops(1L, position, true));

        verify(gateway, never()).cancelProtectionOrder(any());
        verify(dispatcher, never()).begin(any(), any(), any(), any(), any(),
            org.mockito.ArgumentMatchers.<Long>nullable(Long.class),
            org.mockito.ArgumentMatchers.<Long>nullable(Long.class));
    }

    @Test
    void duplicateHardStopsWithConflictingCoverageAreNotAutomaticallyPruned() {
        position.setProtectionCycleKey("cycle-a");
        QuantProtectionOrder tighterButSmaller = order();
        tighterButSmaller.setProtectionType("HARD_STOP");
        tighterButSmaller.setPositionCycleKey("cycle-a");
        tighterButSmaller.setQuantity(new BigDecimal("0.5"));
        tighterButSmaller.setStopPrice(new BigDecimal("100"));
        QuantProtectionOrder widerButLooser = order();
        widerButLooser.setId(9L);
        widerButLooser.setClientOrderId("QHARD_second");
        widerButLooser.setProtectionType("HARD_STOP");
        widerButLooser.setPositionCycleKey("cycle-a");
        widerButLooser.setQuantity(BigDecimal.ONE);
        widerButLooser.setStopPrice(new BigDecimal("99"));
        when(mapper.selectList(any())).thenReturn(List.of(tighterButSmaller, widerButLooser));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> {
            String clientOrderId = call.getArgument(2);
            return clientOrderId.equals(tighterButSmaller.getClientOrderId())
                ? snapshot(tighterButSmaller, 55L, "NEW", BigDecimal.ZERO)
                : snapshot(widerButLooser, 56L, "NEW", BigDecimal.ZERO);
        });

        assertFalse(service.reconcileDuplicateHardStops(1L, position, true));

        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void duplicateHardStopCleanupRejectsCrossCycleOrderBeforeExchangeAccess() {
        position.setProtectionCycleKey("cycle-a");
        QuantProtectionOrder wrongCycle = order();
        wrongCycle.setProtectionType("HARD_STOP");
        wrongCycle.setPositionCycleKey("cycle-b");
        when(mapper.selectList(any())).thenReturn(List.of(wrongCycle));

        assertFalse(service.reconcileDuplicateHardStops(1L, position, true));

        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(gateway, never()).cancelProtectionOrder(any());
    }

    @Test
    void duplicateHardStopCleanupKeepsDominatingOrderAfterVerifiedCancellation() {
        position.setProtectionCycleKey("cycle-a");
        QuantProtectionOrder keep = order();
        keep.setProtectionType("HARD_STOP");
        keep.setPositionCycleKey("cycle-a");
        keep.setStopPrice(new BigDecimal("100"));
        QuantProtectionOrder duplicate = order();
        duplicate.setId(9L);
        duplicate.setClientOrderId("QHARD_duplicate");
        duplicate.setProtectionType("HARD_STOP");
        duplicate.setPositionCycleKey("cycle-a");
        duplicate.setStopPrice(new BigDecimal("99"));
        when(mapper.selectList(any())).thenReturn(List.of(keep, duplicate), List.of(keep));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> {
            String clientOrderId = call.getArgument(2);
            QuantProtectionOrder local = clientOrderId.equals(keep.getClientOrderId()) ? keep : duplicate;
            int queryCount = mockingDetails(gateway).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("queryProtectionOrder")
                    && clientOrderId.equals(invocation.getArgument(2))).toList().size();
            String status = local == duplicate && queryCount > 1 ? "CANCELED" : "NEW";
            return snapshot(local, local.getExchangeOrderId(), status, BigDecimal.ZERO);
        });

        assertTrue(service.reconcileDuplicateHardStops(1L, position, true));

        assertEquals("CANCELED", duplicate.getStatus());
        verify(gateway, times(1)).cancelProtectionOrder(any());
        verify(dispatcher).acknowledged(any(LiveOrderDispatcher.Ticket.class), eq(55L));
        verify(dispatcher, never()).unknown(any(LiveOrderDispatcher.Ticket.class));
    }

    @Test
    void duplicateHardStopCleanupKeepsDispatchBlockedWhenCancellationRemainsUnknown() {
        position.setProtectionCycleKey("cycle-a");
        QuantProtectionOrder keep = order();
        keep.setProtectionType("HARD_STOP");
        keep.setPositionCycleKey("cycle-a");
        keep.setStopPrice(new BigDecimal("100"));
        QuantProtectionOrder duplicate = order();
        duplicate.setId(9L);
        duplicate.setClientOrderId("QHARD_duplicate");
        duplicate.setProtectionType("HARD_STOP");
        duplicate.setPositionCycleKey("cycle-a");
        duplicate.setStopPrice(new BigDecimal("99"));
        when(mapper.selectList(any())).thenReturn(List.of(keep, duplicate));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> {
            String clientOrderId = call.getArgument(2);
            QuantProtectionOrder local = clientOrderId.equals(keep.getClientOrderId()) ? keep : duplicate;
            return snapshot(local, local.getExchangeOrderId(), "NEW", BigDecimal.ZERO);
        });
        doThrow(new IllegalStateException("cancel response timeout")).when(gateway).cancelProtectionOrder(any());

        assertFalse(service.reconcileDuplicateHardStops(1L, position, true));

        verify(gateway).cancelProtectionOrder(any());
        verify(dispatcher).unknown(any(LiveOrderDispatcher.Ticket.class));
        verify(mapper, never()).updateById(org.mockito.ArgumentMatchers.<QuantProtectionOrder>argThat(order -> "CANCELED".equals(order.getStatus())));
    }

    @Test
    void duplicateHardStopCleanupRejectsCancellationThatRacedWithPartialFill() {
        position.setProtectionCycleKey("cycle-a");
        QuantProtectionOrder keep = order();
        keep.setProtectionType("HARD_STOP");
        keep.setPositionCycleKey("cycle-a");
        keep.setStopPrice(new BigDecimal("100"));
        QuantProtectionOrder duplicate = order();
        duplicate.setId(9L);
        duplicate.setClientOrderId("QHARD_duplicate");
        duplicate.setProtectionType("HARD_STOP");
        duplicate.setPositionCycleKey("cycle-a");
        duplicate.setStopPrice(new BigDecimal("99"));
        when(mapper.selectList(any())).thenReturn(List.of(keep, duplicate));
        when(gateway.queryProtectionOrder(any(), any(), any(), any(), any())).thenAnswer(call -> {
            String clientOrderId = call.getArgument(2);
            QuantProtectionOrder local = clientOrderId.equals(keep.getClientOrderId()) ? keep : duplicate;
            int queryCount = mockingDetails(gateway).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("queryProtectionOrder")
                    && clientOrderId.equals(invocation.getArgument(2))).toList().size();
            String status = local == duplicate && queryCount > 1 ? "CANCELED" : "NEW";
            return snapshot(local, local.getExchangeOrderId(), status,
                local == duplicate && queryCount > 1 ? new BigDecimal("0.2") : BigDecimal.ZERO);
        });

        assertFalse(service.reconcileDuplicateHardStops(1L, position, true));

        verify(gateway).cancelProtectionOrder(any());
        verify(dispatcher).unknown(any(LiveOrderDispatcher.Ticket.class));
        verify(dispatcher, never()).acknowledged(any(LiveOrderDispatcher.Ticket.class), anyLong());
    }

    @Test
    void duplicateHardStopCleanupStopsWhenAnyCandidateIsConfirmedNotSent() {
        position.setProtectionCycleKey("cycle-a");
        QuantProtectionOrder prepared = order();
        prepared.setProtectionType("HARD_STOP");
        prepared.setPositionCycleKey("cycle-a");
        prepared.setStatus("PREPARED");
        prepared.setExchangeOrderId(null);
        prepared.setClientOrderId("QHARD_prepared");
        QuantProtectionOrder working = order();
        working.setProtectionType("HARD_STOP");
        working.setPositionCycleKey("cycle-a");
        working.setStopPrice(new BigDecimal("99"));
        when(mapper.selectList(any())).thenReturn(List.of(prepared, working));
        when(dispatcher.activeProtectionTicket(1L, "BTCUSDT", "QHARD_prepared", "PROTECT_CREATE")).thenReturn(null);

        assertFalse(service.reconcileDuplicateHardStops(1L, position, true));

        assertEquals("NOT_SENT", prepared.getStatus());
        verify(gateway, never()).cancelProtectionOrder(any());
        verify(gateway, never()).queryProtectionOrder(any(), any(), any(), any(), any());
        verify(dispatcher, never()).begin(any(), any(), any(), any(), any(),
            org.mockito.ArgumentMatchers.<Long>nullable(Long.class),
            org.mockito.ArgumentMatchers.<Long>nullable(Long.class));
    }

    @Test
    void activeProtectionQueryIsScopedToRequestedHedgeLeg() {
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.ProtectionOrderSnapshot("BTCUSDT", 72L, "short-stop", "NEW", "BUY",
                "SHORT", "STOP_MARKET", BigDecimal.ONE, BigDecimal.TEN, null, null, null, null, null, null, null, null, "CONTRACT_PRICE")));
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        assertFalse(service.hasActiveProtectionOrdersForPositionSide(1L, "BTCUSDT", "LONG"));
        assertTrue(service.hasActiveProtectionOrdersForPositionSide(1L, "BTCUSDT", "SHORT"));
    }

    @Test
    void activeProtectionQueryIncludesLegacyConditionalOrders() {
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 73L, "legacy-long-stop", "SELL", "STOP_MARKET",
                "NEW", BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ZERO, null, null, "LONG", true, null, true)));
        assertTrue(service.hasActiveProtectionOrdersForPositionSide(1L, "BTCUSDT", "LONG"));
        assertFalse(service.hasActiveProtectionOrdersForPositionSide(1L, "BTCUSDT", "SHORT"));
    }

    @Test
    void pristineRecoveryBlocksOrdinaryActiveOrdersOfSameLegWithoutChangingNormalProtectionQuery() {
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(List.of());
        when(gateway.queryOrders(any(), eq("BTCUSDT"))).thenReturn(List.of(
            new ExchangeGateway.OrderSnapshot("BTCUSDT", 73L, "ordinary-long", "SELL", "LIMIT", "NEW",
                BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ZERO, null, null, "LONG", true, null, true)));
        assertFalse(service.hasActiveProtectionOrdersForPositionSide(1L,"BTCUSDT","LONG"));
        assertTrue(service.hasAnyActiveOrderForPositionSide(1L,"BTCUSDT","LONG"));
        assertFalse(service.hasAnyActiveOrderForPositionSide(1L,"BTCUSDT","SHORT"));
    }

    @Test
    void activeProtectionQueryFailsClosedWhenExchangeQueryIsIncomplete() {
        when(gateway.queryProtectionOrders(any(), eq("BTCUSDT"))).thenReturn(null);
        assertThrows(IllegalStateException.class,
            () -> service.hasActiveProtectionOrdersForPositionSide(1L, "BTCUSDT", "LONG"));
    }

    private QuantProtectionOrder order() {
        QuantProtectionOrder order = new QuantProtectionOrder();
        order.setId(7L);
        order.setPositionId(10L);
        order.setSymbol("BTCUSDT");
        order.setCredentialId(1L);
        order.setPositionSide("LONG");
        order.setClientOrderId("QFTP_test");
        order.setExchangeOrderId(55L);
        order.setQuantity(BigDecimal.ONE);
        order.setStopPrice(new BigDecimal("99"));
        order.setOrderType("STOP_MARKET");
        order.setStatus("WORKING");
        return order;
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"settled","missing-proof","partial","active","live","wrong-plugin","pending-target","current-target","previous-target","create-unknown","cancel-unknown","no-lease","db-error"})
    void hedgeStopCloseReusesOnlyFullyAttributedTerminalFirstProfit(String scenario) {
        var targets=mock(ProtectionTargetCoordinator.class);
        var lease=mock(ProtectionTargetCoordinator.Lease.class);
        var scopedService=new ProtectionOrderService(gateway,mapper,execution,"no-lease".equals(scenario)?null:targets);
        scopedService.setLiveOrderDispatcher(dispatcher);
        when(execution.requireExchangeCredential(1L)).thenReturn(new ExchangeGateway.Credential("test","test","HMAC", "live".equals(scenario)?"LIVE":"TESTNET"));
        var local=order(); local.setProtectionType("FIRST_TP"); local.setOrderType("TAKE_PROFIT_MARKET");
        local.setPositionCycleKey("exact-cycle"); local.setStrategyId(2L); local.setStrategyInstanceId(3L);
        local.setStatus("active".equals(scenario)?"WORKING":"FINISHED");
        local.setExecutedQuantity("partial".equals(scenario)?new BigDecimal("0.5"):BigDecimal.ONE);
        when(mapper.selectList(any())).thenReturn(List.of(local));
        when(targets.acquire(eq(1L),any(QuantPosition.class),eq("FIRST_TP"))).thenReturn(lease);
        when(lease.state()).thenReturn(new ProtectionTargetCoordinator.State(0,0,0,
            "current-target".equals(scenario)?7L:null, "pending-target".equals(scenario)?7L:null,
            "previous-target".equals(scenario)?7L:null,null,null,null));
        when(mapper.ownerPlugin(7L)).thenReturn("wrong-plugin".equals(scenario)?"ma_cross_step":"dual_hedge_slope");
        when(dispatcher.activeProtectionTicket(1L,"BTCUSDT",local.getClientOrderId(),"PROTECT_CREATE")).thenReturn("create-unknown".equals(scenario)?"unknown":null);
        when(dispatcher.activeProtectionTicket(1L,"BTCUSDT",local.getClientOrderId(),"PROTECT_CANCEL")).thenReturn("cancel-unknown".equals(scenario)?"unknown":null);
        when(mapper.verifiedSettledFirstProfit(local)).thenReturn("missing-proof".equals(scenario)?0:1);
        if ("db-error".equals(scenario)) when(mapper.verifiedSettledFirstProfit(local)).thenThrow(new org.springframework.dao.DataAccessResourceFailureException("unavailable"));
        boolean closed = scopedService.quiesceHedgeStopCloseProtections(1L,10L,"exact-cycle","BTCUSDT","LONG");
        if ("settled".equals(scenario)) {
            assertTrue(closed); verify(mapper).verifiedSettledFirstProfit(local); verify(lease,atLeastOnce()).check();
            verify(gateway,never()).cancelProtectionOrder(any()); verify(gateway,never()).queryProtectionOrder(any(),any(),any(),any(),any());
            verify(dispatcher,never()).begin(any(),any(),any(),any(),any(),any(),any());
        } else {
            assertFalse(closed, "Missing or ambiguous evidence must not synthesize a terminal fact");
            if (!java.util.Set.of("missing-proof","db-error").contains(scenario)) verify(mapper,never()).verifiedSettledFirstProfit(any());
            verify(gateway,atLeastOnce()).queryProtectionOrder(any(),any(),any(),any(),any());
        }
    }

}
