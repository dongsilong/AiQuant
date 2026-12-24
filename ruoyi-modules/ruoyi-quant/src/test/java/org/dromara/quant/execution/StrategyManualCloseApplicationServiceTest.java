package org.dromara.quant.execution;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.common.satoken.utils.LoginHelper;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.execution.domain.QuantExecutionRecord;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.market.mapper.QuantSymbolMapper;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategyAccount;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.mapper.QuantStrategyAccountMapper;
import org.dromara.quant.strategy.mapper.QuantStrategyInstanceMapper;
import org.dromara.quant.strategy.mapper.QuantStrategySymbolMapper;
import org.dromara.quant.strategy.service.QuantStrategyService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class StrategyManualCloseApplicationServiceTest {
    private static final long INSTANCE_ID = 1L;
    private static final long STRATEGY_ID = 2L;
    private static final long CREDENTIAL_ID = 3L;
    private static final long STRATEGY_SYMBOL_ID = 4L;
    private static final long SYMBOL_ID = 5L;
    private static final long USER_ID = 99L;

    private final QuantStrategyInstanceMapper instanceMapper = mock(QuantStrategyInstanceMapper.class);
    private final QuantStrategySymbolMapper strategySymbolMapper = mock(QuantStrategySymbolMapper.class);
    private final QuantStrategyAccountMapper strategyAccountMapper = mock(QuantStrategyAccountMapper.class);
    private final QuantCredentialMapper credentialMapper = mock(QuantCredentialMapper.class);
    private final QuantSymbolMapper symbolMapper = mock(QuantSymbolMapper.class);
    private final QuantStrategyService strategyService = mock(QuantStrategyService.class);
    private final StrategyManualCloseReservationService reservationService = mock(StrategyManualCloseReservationService.class);

    private final StrategyManualCloseApplicationService service = new StrategyManualCloseApplicationService(
        instanceMapper, strategySymbolMapper, strategyAccountMapper, credentialMapper,
        symbolMapper, strategyService, reservationService);

    @Test
    void rejectsIncompleteRequestBeforeReadingDatabase() {
        assertThrows(ServiceException.class, () -> service.reserve(null));

        StrategyManualCloseRequest zeroQuantityRequest = request();
        zeroQuantityRequest.setQuantity(BigDecimal.ZERO);
        assertThrows(ServiceException.class, () -> service.reserve(zeroQuantityRequest));

        StrategyManualCloseRequest blankKeyRequest = request();
        blankKeyRequest.setIdempotencyKey(" ");
        assertThrows(ServiceException.class, () -> service.reserve(blankKeyRequest));

        verifyNoInteractions(instanceMapper, strategySymbolMapper, strategyAccountMapper,
            credentialMapper, symbolMapper, strategyService, reservationService);
    }

    @Test
    void rejectsInvalidInstanceStatusBeforeResolvingTradingIdentity() {
        QuantStrategyInstance instance = instance();
        instance.setStatus("INVALID");
        when(instanceMapper.selectById(INSTANCE_ID)).thenReturn(instance);

        assertThrows(ServiceException.class, () -> service.reserve(request()));

        verify(instanceMapper).selectById(INSTANCE_ID);
        verifyNoInteractions(strategySymbolMapper, strategyAccountMapper, credentialMapper,
            symbolMapper, strategyService, reservationService);
    }

    @Test
    void rejectsStrategySymbolBoundToAnotherStrategy() {
        when(instanceMapper.selectById(INSTANCE_ID)).thenReturn(instance());
        when(strategyService.get(STRATEGY_ID)).thenReturn(strategy());
        QuantStrategySymbol binding = strategySymbol();
        binding.setStrategyId(999L);
        when(strategySymbolMapper.selectById(STRATEGY_SYMBOL_ID)).thenReturn(binding);

        assertThrows(ServiceException.class, () -> service.reserve(request()));

        verify(strategyService).get(STRATEGY_ID);
        verifyNoInteractions(strategyAccountMapper, credentialMapper, symbolMapper, reservationService);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"RUNNING", "STOPPED"})
    void rejectsCredentialOwnedByAnotherUser(String instanceStatus) {
        try (MockedStatic<LoginHelper> login = mockStatic(LoginHelper.class)) {
            login.when(LoginHelper::getUserId).thenReturn(USER_ID);
            prepareUntilCredential();
            var instance = instance();
            instance.setStatus(instanceStatus);
            when(instanceMapper.selectById(INSTANCE_ID)).thenReturn(instance);
            QuantCredential credential = credential();
            credential.setUserId(USER_ID + 1);
            when(credentialMapper.selectById(CREDENTIAL_ID)).thenReturn(credential);

            assertThrows(ServiceException.class, () -> service.reserve(request()));

            verifyNoInteractions(symbolMapper, reservationService);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"RUNNING,0", "STOPPED,1"})
    void resolvesTradingIdentityFromInstanceAndPersistsWithAuthenticatedUser(String instanceStatus, String bindingStatus) {
        try (MockedStatic<LoginHelper> login = mockStatic(LoginHelper.class)) {
            login.when(LoginHelper::getUserId).thenReturn(USER_ID);
            prepareUntilCredential();
            QuantStrategyInstance instance = instance();
            instance.setStatus(instanceStatus);
            when(instanceMapper.selectById(INSTANCE_ID)).thenReturn(instance);
            QuantStrategySymbol binding = strategySymbol();
            binding.setStatus(bindingStatus);
            when(strategySymbolMapper.selectById(STRATEGY_SYMBOL_ID)).thenReturn(binding);
            QuantStrategyAccount account = strategyAccount();
            account.setStatus(bindingStatus);
            when(strategyAccountMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(account);
            when(credentialMapper.selectById(CREDENTIAL_ID)).thenReturn(credential());
            QuantSymbol symbol = new QuantSymbol();
            symbol.setId(SYMBOL_ID);
            symbol.setSymbol("BTCUSDT");
            symbol.setStatus(bindingStatus);
            when(symbolMapper.selectById(SYMBOL_ID)).thenReturn(symbol);

            QuantExecutionRecord reserved = new QuantExecutionRecord();
            reserved.setId(88L);
            reserved.setExecutionStatus("RESERVED");
            when(reservationService.reserve(CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID, "BTCUSDT",
                new BigDecimal("0.25"), "manual-key", USER_ID)).thenReturn(reserved);

            StrategyManualCloseReservationResult result = service.reserve(request());

            assertEquals(88L, result.executionRecordId());
            assertEquals("RESERVED", result.status());
            verify(strategyService).get(STRATEGY_ID);
            verify(reservationService).reserve(CREDENTIAL_ID, STRATEGY_ID, INSTANCE_ID,
                "BTCUSDT", new BigDecimal("0.25"), "manual-key", USER_ID);
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(), "manualCloseBinding"),
                QuantStrategyAccount.class);
            var query = org.mockito.ArgumentCaptor.forClass(LambdaQueryWrapper.class);
            verify(strategyAccountMapper).selectOne(query.capture());
            assertFalse(query.getValue().getSqlSegment().contains("status"));
        }
    }

    @Test
    void rejectsMissingStrategyAccountBinding() {
        try (MockedStatic<LoginHelper> login = mockStatic(LoginHelper.class)) {
            login.when(LoginHelper::getUserId).thenReturn(USER_ID);
            when(instanceMapper.selectById(INSTANCE_ID)).thenReturn(instance());
            when(strategyService.get(STRATEGY_ID)).thenReturn(strategy());
            when(strategySymbolMapper.selectById(STRATEGY_SYMBOL_ID)).thenReturn(strategySymbol());
            when(strategyAccountMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(null);

            assertThrows(ServiceException.class, () -> service.reserve(request()));

            verifyNoInteractions(credentialMapper, symbolMapper, reservationService);
        }
    }

    private void prepareUntilCredential() {
        when(instanceMapper.selectById(INSTANCE_ID)).thenReturn(instance());
        when(strategyService.get(STRATEGY_ID)).thenReturn(strategy());
        when(strategySymbolMapper.selectById(STRATEGY_SYMBOL_ID)).thenReturn(strategySymbol());
        when(strategyAccountMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(strategyAccount());
    }

    private static StrategyManualCloseRequest request() {
        StrategyManualCloseRequest request = new StrategyManualCloseRequest();
        request.setInstanceId(INSTANCE_ID);
        request.setQuantity(new BigDecimal("0.25"));
        request.setIdempotencyKey("manual-key");
        return request;
    }

    private static QuantStrategyInstance instance() {
        QuantStrategyInstance instance = new QuantStrategyInstance();
        instance.setId(INSTANCE_ID);
        instance.setStrategyId(STRATEGY_ID);
        instance.setCredentialId(CREDENTIAL_ID);
        instance.setStrategySymbolId(STRATEGY_SYMBOL_ID);
        instance.setStatus("RUNNING");
        return instance;
    }

    private static QuantStrategy strategy() {
        QuantStrategy strategy = new QuantStrategy();
        strategy.setId(STRATEGY_ID);
        return strategy;
    }

    private static QuantStrategySymbol strategySymbol() {
        QuantStrategySymbol binding = new QuantStrategySymbol();
        binding.setId(STRATEGY_SYMBOL_ID);
        binding.setStrategyId(STRATEGY_ID);
        binding.setSymbolId(SYMBOL_ID);
        binding.setStatus("0");
        return binding;
    }

    private static QuantStrategyAccount strategyAccount() {
        QuantStrategyAccount binding = new QuantStrategyAccount();
        binding.setStrategyId(STRATEGY_ID);
        binding.setCredentialId(CREDENTIAL_ID);
        binding.setStatus("0");
        return binding;
    }

    private static QuantCredential credential() {
        QuantCredential credential = new QuantCredential();
        credential.setId(CREDENTIAL_ID);
        credential.setUserId(USER_ID);
        credential.setStatus("0");
        return credential;
    }
}
