package org.dromara.quant.risk;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.quant.account.mapper.QuantTradeMapper;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.execution.mapper.QuantExecutionRecordMapper;
import org.dromara.quant.finance.mapper.QuantFinancialEventMapper;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.market.AccountPositionCache;
import org.dromara.quant.position.mapper.QuantPositionMapper;
import org.dromara.quant.risk.domain.QuantRiskConfig;
import org.dromara.quant.risk.mapper.QuantRiskConfigMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@Tag("dev")
class RiskDecisionServiceTest {
    @Test
    void finalApprovalChecksTheExactFreshRowWithoutAnotherLookup() {
        var risks = mock(QuantRiskConfigMapper.class);
        var service = new RiskDecisionService(risks, mock(QuantPositionMapper.class), mock(QuantExecutionRecordMapper.class),
            mock(QuantTradeMapper.class), mock(QuantFinancialEventMapper.class));
        var risk = new QuantRiskConfig();
        risk.setCredentialId(2L);
        assertThrows(ServiceException.class, () -> service.requireLiveDispatchApproved(1L, "BTCUSDT", BigDecimal.ONE, "key", null));
        assertThrows(ServiceException.class, () -> service.requireLiveDispatchApproved(1L, "BTCUSDT", BigDecimal.ONE, "key", risk));
        risk.setCredentialId(1L);
        var rejection = assertThrows(ServiceException.class, () -> service.requireLiveDispatchApproved(1L, "BTCUSDT", BigDecimal.ONE, "key", risk));
        assertTrue(rejection.getMessage().contains("白名单"));
        risk.setWhitelist(true);
        risk.setLiveEnabled(true);
        var stale = assertThrows(ServiceException.class, () -> service.requireLiveDispatchApproved(1L, "BTCUSDT", BigDecimal.ONE, "key", risk));
        assertTrue(stale.getMessage().contains("持仓快照"));
        verifyNoInteractions(risks);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"100,true", "0,true", "-999,true", "-1000,false", "-1200,false"})
    void dailyLossBlocksOnlyAtOrBeyondLimit(String realized, boolean approved) {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "test"), org.dromara.quant.finance.domain.QuantFinancialEvent.class);
        var risks = mock(QuantRiskConfigMapper.class);
        var finance = mock(QuantFinancialEventMapper.class);
        var config = new QuantRiskConfig();
        config.setWhitelist(true);
        config.setDailyLossLimit(new BigDecimal("1000"));
        when(risks.selectOne(any())).thenReturn(config);
        var event = new org.dromara.quant.finance.domain.QuantFinancialEvent();
        event.setAmount(new BigDecimal(realized));
        when(finance.sumDailyRiskIncome(anyLong(), any(), any())).thenReturn(event.getAmount());
        var service = new RiskDecisionService(risks, mock(QuantPositionMapper.class), mock(QuantExecutionRecordMapper.class), mock(QuantTradeMapper.class), finance);
        ReflectionTestUtils.setField(service, "quantProperties", new org.dromara.quant.config.QuantProperties());
        assertEquals(approved, service.approveOpen(1L, "TACUSDT", BigDecimal.TEN, "TESTNET"));
        if (approved) {
            assertDoesNotThrow(() -> service.requireOpenApproved(1L, "TACUSDT", BigDecimal.TEN, "TESTNET"));
        } else {
            assertThrows(ServiceException.class, () -> service.requireOpenApproved(1L, "TACUSDT", BigDecimal.TEN, "TESTNET"));
        }
    }

    @Test
    void dailyLossWindowUsesConfiguredQuantTimeZone() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "test"),
            org.dromara.quant.finance.domain.QuantFinancialEvent.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "test"),
            org.dromara.quant.account.domain.QuantTrade.class);
        var risks = mock(QuantRiskConfigMapper.class);
        var finance = mock(QuantFinancialEventMapper.class);
        var trades = mock(QuantTradeMapper.class);
        var config = new QuantRiskConfig();
        config.setWhitelist(true);
        config.setDailyLossLimit(new BigDecimal("1000"));
        when(risks.selectOne(any())).thenReturn(config);
        var financeBounds = new java.util.ArrayList<java.time.LocalDateTime>();
        var tradeBounds = new java.util.ArrayList<java.time.LocalDateTime>();
        when(finance.sumDailyRiskIncome(anyLong(), any(), any())).thenAnswer(invocation -> {
            financeBounds.add(invocation.getArgument(1));
            financeBounds.add(invocation.getArgument(2));
            return null;
        });
        when(trades.sumLegacyDailyRiskPnl(anyLong(), any(), any())).thenAnswer(invocation -> {
            tradeBounds.add(invocation.getArgument(1));
            tradeBounds.add(invocation.getArgument(2));
            return BigDecimal.ZERO;
        });

        var service = new RiskDecisionService(risks, mock(QuantPositionMapper.class),
            mock(QuantExecutionRecordMapper.class), trades, finance);
        var properties = new org.dromara.quant.config.QuantProperties();
        properties.setTimeZone("Asia/Shanghai");
        ReflectionTestUtils.setField(service, "quantProperties", properties);

        assertTrue(service.approveOpen(1L, "BTCUSDT", BigDecimal.TEN, "TESTNET"));

        verify(finance).sumDailyRiskIncome(anyLong(), any(), any());
        verify(trades).sumLegacyDailyRiskPnl(anyLong(), any(), any());
        assertEquals(2, financeBounds.size());
        assertEquals(2, tradeBounds.size());
        assertEquals(java.time.LocalTime.of(16, 0), financeBounds.get(0).toLocalTime(),
            "Shanghai midnight must map to 16:00 UTC on the previous day");
        assertEquals(financeBounds.get(0), tradeBounds.get(0));
        assertEquals(financeBounds.get(1), tradeBounds.get(1));
        assertEquals(financeBounds.get(0).plusDays(1), financeBounds.get(1));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"CONFIG", "WHITELIST", "LIVE", "NOTIONAL", "POSITIONS", "FREQUENCY", "LOSS"})
    void refusalIdentifiesTheFailedRule(String rule) {
        var risks = mock(QuantRiskConfigMapper.class);
        var positions = mock(QuantPositionMapper.class);
        var executions = mock(QuantExecutionRecordMapper.class);
        var finance = mock(QuantFinancialEventMapper.class);
        var config = new QuantRiskConfig();
        config.setWhitelist(true);
        config.setLiveEnabled(true);
        var freshness = new org.dromara.quant.reconcile.LivePositionFreshness();
        freshness.verified(1L);
        var positionCache = mock(AccountPositionCache.class);
        when(positionCache.requirePositions(1L)).thenReturn(java.util.List.of());
        String expected;
        switch (rule) {
            case "CONFIG" -> expected = "未配置账户风控";
            case "WHITELIST" -> {
                config.setWhitelist(false);
                expected = "账户未启用交易白名单";
            }
            case "LIVE" -> {
                config.setLiveEnabled(false);
                expected = "账户未启用实盘交易";
            }
            case "NOTIONAL" -> {
                config.setMaxOrderNotional(BigDecimal.ONE);
                expected = "单笔订单名义金额超限";
            }
            case "POSITIONS" -> {
                config.setMaxOpenPositions(2);
                when(positionCache.requirePositions(1L)).thenReturn(java.util.List.of(
                    new ExchangeGateway.PositionSnapshot("BRUSDT", "LONG", BigDecimal.ONE, null, null, null, null, null, null, null, null),
                    new ExchangeGateway.PositionSnapshot("BTCUSDT", "SHORT", BigDecimal.ONE.negate(), null, null, null, null, null, null, null, null)));
                expected = "账户持仓数量达到上限";
            }
            case "FREQUENCY" -> {
                config.setMaxOrdersPerMinute(3);
                when(executions.selectCount(any())).thenReturn(3L);
                expected = "每分钟开仓次数达到上限";
            }
            default -> {
                config.setDailyLossLimit(new BigDecimal("20"));
                var event = new org.dromara.quant.finance.domain.QuantFinancialEvent();
                event.setAmount(new BigDecimal("-20"));
                when(finance.sumDailyRiskIncome(anyLong(), any(), any())).thenReturn(event.getAmount());
                expected = "当日亏损达到上限";
            }
        }
        when(risks.selectOne(any())).thenReturn(rule.equals("CONFIG") ? null : config);
        var service = new RiskDecisionService(risks, positions, executions, mock(QuantTradeMapper.class), finance);
        ReflectionTestUtils.setField(service, "quantProperties", new org.dromara.quant.config.QuantProperties());
        ReflectionTestUtils.setField(service, "positionFreshness", freshness);
        ReflectionTestUtils.setField(service, "positionCache", positionCache);
        var error = assertThrows(RiskDecisionService.OpenRiskRejectedException.class, () -> service.requireOpenApprovedForCapacity(1L, "BRUSDT", BigDecimal.TEN, "LIVE", "current"));
        assertTrue(error.getMessage().contains(expected), error.getMessage());
        assertTrue(error.getMessage().contains("BRUSDT"));
        assertEquals(!("POSITIONS".equals(rule) || "FREQUENCY".equals(rule)), error.signalInvalid());
        assertFalse(service.approveOpen(1L, "BRUSDT", BigDecimal.TEN, "LIVE"));
    }

    @Test
    void currentPendingRequestIsExcludedButPreviousOrderStillConsumesFrequencyLimit() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "test"), QuantExecutionRecord.class);
        var mapper = mock(QuantRiskConfigMapper.class);
        var executions = mock(QuantExecutionRecordMapper.class);
        var config = new QuantRiskConfig();
        config.setWhitelist(true);
        config.setMaxOrdersPerMinute(1);
        when(mapper.selectOne(any())).thenReturn(config);
        when(executions.selectCount(any())).thenAnswer(invocation -> {
            LambdaQueryWrapper<QuantExecutionRecord> query = invocation.getArgument(0);
            String sql = query.getSqlSegment().replace("_", "").replace("`", "").toLowerCase(java.util.Locale.ROOT);
            assertTrue(sql.contains("idempotencykey <>") || sql.contains("idempotencykey !="), sql);
            assertTrue(query.getParamNameValuePairs().containsValue("current"));
            return 0L;
        });
        var service = new RiskDecisionService(mapper, mock(QuantPositionMapper.class), executions, mock(QuantTradeMapper.class), mock(QuantFinancialEventMapper.class));
        assertDoesNotThrow(() -> service.requireOpenApproved(1L, "BTCUSDT", BigDecimal.TEN, "TESTNET", "current"));
        doReturn(1L).when(executions).selectCount(any());
        assertThrows(ServiceException.class, () -> service.requireOpenApproved(1L, "BTCUSDT", BigDecimal.TEN, "TESTNET", "current"));
    }

    @Test
    void equalPairSharesAccountRiskFactsButChecksEachFrequencyIdentity() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "test"), org.dromara.quant.finance.domain.QuantFinancialEvent.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), "test"), QuantExecutionRecord.class);
        var risks = mock(QuantRiskConfigMapper.class);
        var executions = mock(QuantExecutionRecordMapper.class);
        var finance = mock(QuantFinancialEventMapper.class);
        var config = new QuantRiskConfig();
        config.setWhitelist(true);
        config.setMaxOpenPositions(4);
        config.setMaxOrdersPerMinute(3);
        config.setDailyLossLimit(new BigDecimal("20"));
        when(risks.selectOne(any())).thenReturn(config);
        var positionCache = mock(AccountPositionCache.class);
        when(positionCache.requirePositions(1L)).thenReturn(java.util.List.of());
        var event = new org.dromara.quant.finance.domain.QuantFinancialEvent();
        event.setAmount(BigDecimal.ONE.negate());
        when(finance.sumDailyRiskIncome(anyLong(), any(), any())).thenReturn(event.getAmount());
        var keys = new java.util.ArrayList<String>();
        when(executions.selectCount(any())).thenAnswer(invocation -> {
            LambdaQueryWrapper<QuantExecutionRecord> query = invocation.getArgument(0);
            query.getSqlSegment();
            var params = query.getParamNameValuePairs();
            assertNotEquals(params.containsValue("long"), params.containsValue("short"));
            keys.add(params.containsValue("long") ? "long" : "short");
            return 2L;
        });
        var service = new RiskDecisionService(risks, mock(QuantPositionMapper.class), executions, mock(QuantTradeMapper.class), finance);
        ReflectionTestUtils.setField(service, "quantProperties", new org.dromara.quant.config.QuantProperties());
        ReflectionTestUtils.setField(service, "positionCache", positionCache);

        assertDoesNotThrow(() -> service.requireOpenPairApprovedForCapacity(1L, "BTCUSDT", BigDecimal.TEN,
            new BigDecimal("10.00"), "TESTNET", "long", "short"));
        assertEquals(java.util.List.of("long", "short"), keys);
        verify(risks, times(1)).selectOne(any());
        verify(positionCache, times(1)).requirePositions(1L);
        verify(finance, times(1)).sumDailyRiskIncome(anyLong(), any(), any());
        verify(executions, times(2)).selectCount(any());
        doReturn(0L, 3L).when(executions).selectCount(any());
        var failure = assertThrows(RiskDecisionService.OpenRiskRejectedException.class,
            () -> service.requireOpenPairApprovedForCapacity(1L, "BTCUSDT", BigDecimal.TEN, BigDecimal.TEN, "TESTNET", "long", "short"));
        assertFalse(failure.signalInvalid(), "frequency is transient, even if only second leg is blocked");
    }

    @Test
    void unequalPairRetainsEachOrderNotionalAndLossRule() {
        var risks = mock(QuantRiskConfigMapper.class);
        var config = new QuantRiskConfig();
        config.setWhitelist(true);
        config.setMaxOrderNotional(BigDecimal.TEN);
        when(risks.selectOne(any())).thenReturn(config);
        var service = new RiskDecisionService(risks, mock(QuantPositionMapper.class), mock(QuantExecutionRecordMapper.class),
            mock(QuantTradeMapper.class), mock(QuantFinancialEventMapper.class));
        var error = assertThrows(RiskDecisionService.OpenRiskRejectedException.class,
            () -> service.requireOpenPairApprovedForCapacity(1L, "BTCUSDT", BigDecimal.ONE, new BigDecimal("11"),
                "TESTNET", "long", "short"));
        assertTrue(error.signalInvalid());
        verify(risks, times(2)).selectOne(any());
    }
}
