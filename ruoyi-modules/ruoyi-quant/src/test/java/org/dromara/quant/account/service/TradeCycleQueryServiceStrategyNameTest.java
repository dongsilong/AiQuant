package org.dromara.quant.account.service;

import org.dromara.quant.account.mapper.TradeCycleMapper;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class TradeCycleQueryServiceStrategyNameTest {
    @Test
    void oneBatchEnrichesOnlyThePageAndPreservesEveryOriginalValueAndOrder() {
        var mapper = mock(TradeCycleMapper.class);
        var service = new TradeCycleQueryService(mock(QuantCredentialMapper.class), mapper);
        var page = List.<Map<String, Object>>of(Map.of("id", "9007199254740993", "symbol", "BTCUSDT", "realizedPnl", "5.10"),
            Map.of("id", "9007199254740994", "symbol", "ETHUSDT", "realizedPnl", "-0.1"));
        when(mapper.selectOpeningStrategyNames(List.of(9007199254740993L,9007199254740994L),List.of(7L)))
            .thenReturn(List.of(Map.of("cycleId","9007199254740993","strategyName","MA")));
        var enriched = service.withOpeningStrategyNames(page,List.of(7L));
        assertEquals("MA",enriched.get(0).get("strategyName"));
        assertEquals("待核实",enriched.get(1).get("strategyName"));
        for (int x=0;x<page.size();x++) {
            var original = new java.util.LinkedHashMap<>(enriched.get(x)); original.remove("strategyName");
            assertEquals(page.get(x),original);
        }
        verify(mapper).selectOpeningStrategyNames(List.of(9007199254740993L,9007199254740994L),List.of(7L));
        verifyNoMoreInteractions(mapper);
    }

    @Test
    void timeoutKeepsOriginalTradeHistoryAvailable() {
        var mapper=mock(TradeCycleMapper.class);
        var service=new TradeCycleQueryService(mock(QuantCredentialMapper.class),mapper);
        when(mapper.selectOpeningStrategyNames(List.of(1L),List.of(7L)))
            .thenThrow(new org.springframework.dao.QueryTimeoutException("test timeout"));
        var row=service.withOpeningStrategyNames(List.<Map<String,Object>>of(Map.of("id","1","realizedPnl","4")),List.of(7L)).getFirst();
        assertEquals("4",row.get("realizedPnl"));
        assertEquals("待核实",row.get("strategyName"));
        verify(mapper).selectOpeningStrategyNames(List.of(1L),List.of(7L));
    }

    @Test
    void openingStrategyFilterPreservesExactBigintAndExplicitOwnershipKinds() {
        assertNull(TradeCycleQueryService.normalizeOpeningStrategy(null));
        assertNull(TradeCycleQueryService.normalizeOpeningStrategy(" "));
        assertEquals("MANUAL",TradeCycleQueryService.normalizeOpeningStrategy("MANUAL"));
        assertEquals("UNKNOWN",TradeCycleQueryService.normalizeOpeningStrategy("UNKNOWN"));
        assertEquals("9007199254740993",TradeCycleQueryService.normalizeOpeningStrategy("9007199254740993"));
        assertEquals("9223372036854775807",TradeCycleQueryService.normalizeOpeningStrategy("9223372036854775807"));
        for(String invalid:List.of("0","-1","01","1.0","9223372036854775808","1 OR 1=1","MA","人工操作","manual")) {
            assertThrows(org.dromara.common.core.exception.ServiceException.class,()->TradeCycleQueryService.normalizeOpeningStrategy(invalid),invalid);
        }
    }

    @Test
    void filteredPageUsesAuthorizedAccountAndExactIdBeforeTotalAndRowsWithoutOptionalEnrichment() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(), "test"),
            org.dromara.quant.credential.domain.QuantCredential.class);
        var credentialMapper=mock(QuantCredentialMapper.class);
        var mapper=mock(TradeCycleMapper.class);
        var service=new TradeCycleQueryService(credentialMapper,mapper);
        var credential=new org.dromara.quant.credential.domain.QuantCredential();
        credential.setId(10L);credential.setUserId(42L);credential.setAccountName("account A");
        when(credentialMapper.selectList(any())).thenReturn(List.of(credential));
        var query=new org.dromara.common.mybatis.core.page.PageQuery();query.setPageNum(2);query.setPageSize(10);
        try(var login=mockStatic(org.dromara.common.satoken.utils.LoginHelper.class)) {
            login.when(org.dromara.common.satoken.utils.LoginHelper::getUserId).thenReturn(42L);
            login.when(()->org.dromara.common.satoken.utils.LoginHelper.isSuperAdmin(42L)).thenReturn(false);
            assertThrows(org.dromara.common.core.exception.ServiceException.class,
                ()->service.page(query,20L,"BTCUSDT",null,null,null,null,"9007199254740993"));
            verifyNoInteractions(mapper);
            when(mapper.countCycles(List.of(10L),"BTCUSDT",null,null,"9007199254740993")).thenReturn(19L);
            when(mapper.countIncompleteScopes(List.of(10L),"BTCUSDT")).thenReturn(2);
            when(mapper.selectCycles(List.of(10L),"BTCUSDT",null,null,"openedAt","DESC",10L,10,"9007199254740993"))
                .thenReturn(List.of(Map.of("id","11","strategyName","MA")));
            var page=service.page(query,10L,"btcusdt",null,null,null,null,"9007199254740993");
            assertEquals(19,page.getTotal());assertEquals(0,page.getInferredCount());assertEquals(2,page.getIncompleteCount());
            assertEquals("MA",page.getRows().iterator().next().get("strategyName"));
            verify(mapper).countCycles(List.of(10L),"BTCUSDT",null,null,"9007199254740993");
            verify(mapper).selectCycles(List.of(10L),"BTCUSDT",null,null,"openedAt","DESC",10L,10,"9007199254740993");
            verify(mapper,never()).selectOpeningStrategyNames(anyList(),anyList());
            verify(mapper,never()).countInferredCycles(anyList(),any(),any(),any());
        }
    }

    @Test
    void actualHttpRouteBindsExactOpeningStrategyAndClearFilter() throws Exception {
        var service=mock(TradeCycleQueryService.class);
        when(service.page(any(),eq(10L),eq("BTCUSDT"),isNull(),isNull(),isNull(),isNull(),eq("9007199254740993")))
            .thenReturn(new org.dromara.quant.account.domain.vo.TradeCyclePageVo(List.of(Map.of("id","11","strategyName","MA")),1,0,0));
        when(service.page(any(),eq(10L),eq("BTCUSDT"),isNull(),isNull(),isNull(),isNull(),isNull()))
            .thenReturn(new org.dromara.quant.account.domain.vo.TradeCyclePageVo(List.of(),0,0,0));
        var mvc=org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
            new org.dromara.quant.account.controller.TradeCycleController(service)).build();
        var given=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/quant/trade-history/page")
            .param("credentialId","10").param("symbol","BTCUSDT").param("pageNum","2").param("openingStrategy","9007199254740993");
        mvc.perform(given).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        verify(service).page(argThat(page->page.getPageNum()==2),eq(10L),eq("BTCUSDT"),isNull(),isNull(),isNull(),isNull(),eq("9007199254740993"));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/quant/trade-history/page")
            .param("credentialId","10").param("symbol","BTCUSDT")).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        verify(service).page(any(),eq(10L),eq("BTCUSDT"),isNull(),isNull(),isNull(),isNull(),isNull());
    }

    @Test
    void emptyPageDoesNotQueryStrategyOwnership() {
        var mapper=mock(TradeCycleMapper.class);
        var service=new TradeCycleQueryService(mock(QuantCredentialMapper.class),mapper);
        assertTrue(service.withOpeningStrategyNames(List.of(),List.of(7L)).isEmpty());
        assertTrue(service.withOpeningStrategyNames(null,List.of(7L)).isEmpty());
        verifyNoInteractions(mapper);
    }
}
