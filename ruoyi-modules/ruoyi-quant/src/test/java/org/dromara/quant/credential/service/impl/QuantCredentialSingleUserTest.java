package org.dromara.quant.credential.service.impl;

import org.dromara.common.core.exception.ServiceException;
import org.dromara.common.core.validate.EditGroup;
import jakarta.validation.constraints.Null;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Tag("dev")
class QuantCredentialSingleUserTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"LIVE", "TESTNET"})
    void credentialValidationKeepsTransferFlagWithoutRequiringIt(String mode) throws Exception {
        var constructor = QuantCredentialServiceImpl.class.getConstructors()[0];
        Object[] args = java.util.Arrays.stream(constructor.getParameterTypes()).map(org.mockito.Mockito::mock).toArray();
        var service = (QuantCredentialServiceImpl) constructor.newInstance(args);
        var gateway = (org.dromara.quant.exchange.ExchangeGateway) org.springframework.test.util.ReflectionTestUtils.getField(service, "exchangeGateway");
        var credential = new org.dromara.quant.credential.domain.QuantCredential();
        credential.setApiKey("test-key");
        credential.setSecretKey("test-secret");
        credential.setSignatureType("HMAC");
        credential.setRunMode(mode);
        org.mockito.Mockito.when(gateway.validateCredential(org.mockito.ArgumentMatchers.any())).thenReturn(
            new org.dromara.quant.exchange.ExchangeGateway.ConnectivityResult(true, "OK", true, false, java.time.Instant.now()));

        assertDoesNotThrow(() -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "validateCredential", credential));
        assertEquals("NORMAL", credential.getConnectionStatus());
        assertEquals(true, credential.getTradePermission());
        assertEquals(false, credential.getWithdrawalDisabled(), "must not fabricate a disabled-withdrawal assertion");

        org.mockito.Mockito.when(gateway.validateCredential(org.mockito.ArgumentMatchers.any())).thenReturn(
            new org.dromara.quant.exchange.ExchangeGateway.ConnectivityResult(false, "invalid credential", false, false, java.time.Instant.now()));
        assertThrows(ServiceException.class, () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "validateCredential", credential));
    }

    @Test
    void singleCredentialOwnerIsRequired() {
        assertDoesNotThrow(() -> QuantCredentialServiceImpl.validateSingleBoundUser(12L));
        assertThrows(ServiceException.class, () -> QuantCredentialServiceImpl.validateSingleBoundUser(null));
        assertThrows(ServiceException.class, () -> QuantCredentialServiceImpl.validateSingleBoundUser(0L));
    }

    @Test
    void updateKeepsPersistedOwnerInsteadOfRequestOwner() {
        var mapper = org.mockito.Mockito.mock(org.dromara.quant.credential.mapper.QuantCredentialMapper.class);
        var gateway = org.mockito.Mockito.mock(org.dromara.quant.exchange.ExchangeGateway.class);
        var runtime = org.mockito.Mockito.mock(org.dromara.quant.runtime.StrategyRuntimeService.class);
        var properties = new org.dromara.quant.config.QuantProperties();
        var current = new org.dromara.quant.credential.domain.QuantCredential();
        current.setId(1L);
        current.setUserId(123L);
        current.setRunMode("PAPER");
        current.setStatus("0");
        var requestEntity = new org.dromara.quant.credential.domain.QuantCredential();
        requestEntity.setId(1L);
        requestEntity.setUserId(999L);
        requestEntity.setRunMode("PAPER");
        var bo = new org.dromara.quant.credential.domain.bo.QuantCredentialBo();
        bo.setId(1L);
        bo.setUserId(999L);
        bo.setRunMode("PAPER");
        when(mapper.selectById(1L)).thenReturn(current);

        var converter = org.mockito.Mockito.mock(io.github.linpeilie.Converter.class);
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.registerBean(io.github.linpeilie.Converter.class, () -> converter);
            context.registerBean(org.dromara.common.core.utils.SpringUtils.class);
            context.refresh();
            when(converter.convert(bo, org.dromara.quant.credential.domain.QuantCredential.class)).thenReturn(requestEntity);
            when(converter.convert(requestEntity, org.dromara.quant.credential.domain.vo.QuantCredentialVo.class))
                .thenReturn(new org.dromara.quant.credential.domain.vo.QuantCredentialVo());

            try (var login = org.mockito.Mockito.mockStatic(org.dromara.common.satoken.utils.LoginHelper.class)) {
                login.when(org.dromara.common.satoken.utils.LoginHelper::getUserId).thenReturn(123L);
                login.when(() -> org.dromara.common.satoken.utils.LoginHelper.isSuperAdmin(123L)).thenReturn(false);

                var service = new QuantCredentialServiceImpl(mapper, gateway, runtime, properties);
                service.updateByBo(bo);

                var updated = org.mockito.ArgumentCaptor.forClass(org.dromara.quant.credential.domain.QuantCredential.class);
                verify(mapper).updateById(updated.capture());
                assertEquals(123L, updated.getValue().getUserId());
                verify(runtime, never()).invalidateCredentialAcrossNodes(1L);
            }
        }
    }

    @Test
    void ordinaryEditCannotSubmitCredentialOwner() throws Exception {
        Null constraint = org.dromara.quant.credential.domain.bo.QuantCredentialBo.class.getDeclaredField("userId").getAnnotation(Null.class);
        assertNotNull(constraint);
        assertArrayEquals(new Class<?>[]{EditGroup.class}, constraint.groups());
    }

    @Test
    void credentialServiceMustNotQueryDeletedGrantsTable() throws Exception {
        var fields = QuantCredentialServiceImpl.class.getDeclaredFields();
        assertTrue(java.util.Arrays.stream(fields).noneMatch(f -> f.getType().getSimpleName().equals("QuantCredentialUserMapper")));
        assertThrows(NoSuchFieldException.class, () -> org.dromara.quant.credential.domain.bo.QuantCredentialBo.class.getDeclaredField("userIds"));
        assertThrows(NoSuchFieldException.class, () -> org.dromara.quant.credential.domain.vo.QuantCredentialVo.class.getDeclaredField("userIds"));
    }
}
