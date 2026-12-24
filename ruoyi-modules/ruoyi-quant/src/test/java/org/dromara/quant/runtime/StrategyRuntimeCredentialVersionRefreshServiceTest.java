package org.dromara.quant.runtime;

import org.dromara.quant.runtime.internal.ActiveRuntime;
import org.dromara.quant.runtime.internal.MarketRuntime;
import org.dromara.quant.runtime.lifecycle.StrategyRuntimeCredentialVersionRefreshService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.market.domain.QuantSymbol;
import org.dromara.quant.strategy.StrategyPlugin;
import org.dromara.quant.strategy.StrategyRuntimeExtensionCoordinator;
import org.dromara.quant.strategy.domain.QuantStrategy;
import org.dromara.quant.strategy.domain.QuantStrategySymbol;
import org.dromara.quant.strategy.domain.QuantStrategyInstance;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class StrategyRuntimeCredentialVersionRefreshServiceTest {

    @BeforeAll
    static void initializeCredentialLambdaMetadata() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "test"), QuantCredential.class);
    }

    @Test
    void schedulesInvalidationWhenPersistedCredentialVersionChanges() {
        var mapper = mock(QuantCredentialMapper.class);
        var extensions = mock(StrategyRuntimeExtensionCoordinator.class);
        var service = new StrategyRuntimeCredentialVersionRefreshService(mapper, extensions);
        ActiveRuntime runtime = runtime(3L, 1L);
        QuantCredential latest = credential(3L, 2L, "0");
        when(mapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(latest));
        AtomicReference<String> action = new AtomicReference<>();

        service.refresh(List.of(runtime), (credentialId, disabled) ->
            action.set(credentialId + ":" + disabled));

        verify(extensions).refreshCredentialVersions();
        assertEquals("3:false", action.get());
    }

    @Test
    void schedulesDisableWhenChangedCredentialIsDisabled() {
        var mapper = mock(QuantCredentialMapper.class);
        var extensions = mock(StrategyRuntimeExtensionCoordinator.class);
        var service = new StrategyRuntimeCredentialVersionRefreshService(mapper, extensions);
        ActiveRuntime runtime = runtime(3L, 1L);
        when(mapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(credential(3L, 2L, "1")));
        AtomicReference<String> action = new AtomicReference<>();

        service.refresh(List.of(runtime), (credentialId, disabled) ->
            action.set(credentialId + ":" + disabled));

        assertEquals("3:true", action.get());
    }

    @Test
    void doesNotScheduleActionWhenCredentialVersionIsUnchanged() {
        var mapper = mock(QuantCredentialMapper.class);
        var extensions = mock(StrategyRuntimeExtensionCoordinator.class);
        var service = new StrategyRuntimeCredentialVersionRefreshService(mapper, extensions);
        ActiveRuntime runtime = runtime(3L, 1L);
        when(mapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(credential(3L, 1L, "1")));

        service.refresh(List.of(runtime), (credentialId, disabled) ->
            fail("版本未变化时不应触发凭证生命周期操作"));

        verify(extensions).refreshCredentialVersions();
    }

    private static ActiveRuntime runtime(Long credentialId, Long version) {
        var instance = new QuantStrategyInstance();
        instance.setId(7L);
        var strategy = new QuantStrategy();
        var binding = new QuantStrategySymbol();
        var credential = credential(credentialId, version, "0");
        var symbol = new QuantSymbol();
        symbol.setSymbol("BTCUSDT");
        return new ActiveRuntime(instance, strategy, binding, credential, symbol,
            mock(StrategyPlugin.class), Map.of(), new MarketRuntime());
    }

    private static QuantCredential credential(Long id, Long version, String status) {
        var credential = new QuantCredential();
        credential.setId(id);
        credential.setCredentialRuntimeVersion(version);
        credential.setStatus(status);
        return credential;
    }
}
