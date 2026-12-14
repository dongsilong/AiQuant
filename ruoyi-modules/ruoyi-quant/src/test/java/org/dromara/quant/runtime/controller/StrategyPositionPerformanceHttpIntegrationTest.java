package org.dromara.quant.runtime.controller;

import cn.dev33.satoken.dao.SaTokenDao;
import cn.dev33.satoken.dao.SaTokenDaoDefaultImpl;
import cn.dev33.satoken.session.SaSession;
import cn.dev33.satoken.stp.StpUtil;
import cn.dev33.satoken.stp.parameter.SaLoginParameter;
import cn.dev33.satoken.SaManager;
import org.dromara.common.core.service.DictService;
import org.dromara.common.core.utils.SpringUtils;
import org.dromara.common.satoken.config.SaTokenConfig;
import org.dromara.common.satoken.utils.LoginHelper;
import org.dromara.common.security.config.SecurityConfig;
import org.dromara.common.security.handler.AllUrlHandler;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.runtime.StrategyPositionPerformanceEvent;
import org.dromara.quant.runtime.StrategyPositionPerformanceHub;
import org.dromara.system.api.DeptService;
import org.dromara.system.api.OssService;
import org.dromara.system.api.UserService;
import org.dromara.system.api.model.LoginUser;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(
    classes = StrategyPositionPerformanceHttpIntegrationTest.TestApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
        "sa-token.token-name=Authorization",
        "sa-token.token-prefix=Bearer",
        "sa-token.jwt-secret-key=AiQuant-test-only-jwt-secret-key-2026-12-13",
        "security.excludes=/error",
        "mybatis-plus.mapperPackage=org.dromara.quant.runtime.controller.testmapper",
        "management.health.db.enabled=false"
    }
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StrategyPositionPerformanceHttpIntegrationTest {

    private static final long USER_ID = 880001L;
    private static final long CREDENTIAL_ID = 880002L;
    private static final String CLIENT_ID = "quant-http-integration-test";

    @Autowired
    private org.springframework.boot.web.server.context.WebServerApplicationContext webServerContext;

    @Autowired
    private QuantCredentialMapper credentialMapper;

    @Autowired
    private StrategyPositionPerformanceHub hub;

    @Autowired
    private SaTokenDao memoryDao;

    @Test
    void streamsConnectedAndDataOverJettyThenCleansUpAfterClientDisconnect() throws Exception {
        assertSame(memoryDao, SaManager.getSaTokenDao());

        QuantCredential credential = new QuantCredential();
        credential.setId(CREDENTIAL_ID);
        credential.setUserId(USER_ID);
        when(credentialMapper.selectById(CREDENTIAL_ID)).thenReturn(credential);

        String token = createToken(Set.of("quant:terminal:list"));
        URI uri = URI.create("http://127.0.0.1:" + webServerContext.getWebServer().getPort()
            + "/quant/strategy/position-performance/stream?credentialId=" + CREDENTIAL_ID);
        HttpRequest request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(10))
            .header(HttpHeaders.ACCEPT, "text/event-stream")
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
            .header(LoginHelper.CLIENT_KEY, CLIENT_ID)
            .GET()
            .build();

        HttpResponse<InputStream> response = HttpClient.newHttpClient()
            .send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, response.statusCode());

        try (InputStream body = response.body();
             BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            String connected = readSseEvent(reader);
            assertTrue(connected.contains("CONNECTED"), connected);

            hub.publish(StrategyPositionPerformanceEvent.builder()
                .credentialId(CREDENTIAL_ID)
                .instanceId(880003L)
                .positionId(880004L)
                .symbol("BTCUSDT")
                .maximumReturnRate(new java.math.BigDecimal("0.123456789012345678"))
                .updatedAt(LocalDateTime.now())
                .build());

            String data = readSseEvent(reader);
            assertTrue(data.contains("BTCUSDT"), data);
            assertTrue(data.contains("0.123456789012345678"), data);
        }

        // 断开后再触发一次写入，使服务端立即观察到客户端关闭，而不是等待15秒心跳。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        Map<?, ?> listeners = listeners();
        while (listeners.containsKey(CREDENTIAL_ID) && System.nanoTime() < deadline) {
            hub.publish(StrategyPositionPerformanceEvent.builder()
                .credentialId(CREDENTIAL_ID)
                .symbol("BTCUSDT")
                .updatedAt(LocalDateTime.now())
                .build());
            Thread.sleep(50);
        }
        assertTrue(!listeners.containsKey(CREDENTIAL_ID), "客户端断开后 Hub 订阅未清理");
    }


    @Test
    void rejectsRequestWithoutRequiredPermission() throws Exception {
        QuantCredential credential = new QuantCredential();
        credential.setId(CREDENTIAL_ID);
        credential.setUserId(USER_ID);
        when(credentialMapper.selectById(CREDENTIAL_ID)).thenReturn(credential);

        HttpResponse<String> response = send(createToken(Set.of()), CLIENT_ID);
        assertTrue(response.statusCode() >= 400
            || response.body().contains("没有访问权限")
            || response.body().contains("无此权限"), response.body());
    }

    @Test
    void rejectsRequestWhenClientIdDoesNotMatchTokenExtra() throws Exception {
        QuantCredential credential = new QuantCredential();
        credential.setId(CREDENTIAL_ID);
        credential.setUserId(USER_ID);
        when(credentialMapper.selectById(CREDENTIAL_ID)).thenReturn(credential);

        HttpResponse<String> response = send(createToken(Set.of("quant:terminal:list")), "another-client");
        assertTrue(response.statusCode() >= 400
            || response.body().contains("客户端ID与Token不匹配"), response.body());
    }

    @Test
    void rejectsCredentialOwnedByAnotherUser() throws Exception {
        QuantCredential credential = new QuantCredential();
        credential.setId(CREDENTIAL_ID);
        credential.setUserId(USER_ID + 1);
        when(credentialMapper.selectById(CREDENTIAL_ID)).thenReturn(credential);

        HttpResponse<String> response = send(createToken(Set.of("quant:terminal:list")), CLIENT_ID);
        assertTrue(response.statusCode() >= 400, response.body());
    }

    private HttpResponse<String> send(String token, String clientId) throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + webServerContext.getWebServer().getPort()
            + "/quant/strategy/position-performance/stream?credentialId=" + CREDENTIAL_ID);
        HttpRequest request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(10))
            .header(HttpHeaders.ACCEPT, "text/event-stream")
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
            .header(LoginHelper.CLIENT_KEY, clientId)
            .GET()
            .build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    private String createToken(Set<String> permissions) {
        LoginUser loginUser = new LoginUser();
        loginUser.setUserId(USER_ID);
        loginUser.setUserType("sys_user");
        loginUser.setMenuPermission(permissions);

        String token = StpUtil.createLoginSession(loginUser.getLoginId(),
            new SaLoginParameter()
                .setExtra(LoginHelper.USER_KEY, USER_ID)
                .setExtra(LoginHelper.CLIENT_KEY, CLIENT_ID));
        SaSession session = StpUtil.getTokenSessionByToken(token);
        session.set(LoginHelper.LOGIN_USER_KEY, loginUser);
        return token;
    }

    private String readSseEvent(BufferedReader reader) throws Exception {
        StringBuilder event = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isEmpty()) {
                if (!event.isEmpty()) return event.toString();
                continue;
            }
            event.append(line).append('\n');
        }
        throw new AssertionError("SSE 连接提前关闭，未收到完整事件");
    }

    @SuppressWarnings("unchecked")
    private Map<?, ?> listeners() {
        return (Map<?, ?>) ReflectionTestUtils.getField(hub, "listeners");
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration(excludeName = {
        "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
        "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration",
        "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration",
        "org.springframework.boot.data.redis.autoconfigure.RedisAutoConfiguration",
        "org.springframework.boot.data.redis.autoconfigure.RedisRepositoriesAutoConfiguration"
    })
    @Import({
        StrategyPositionPerformanceController.class,
        StrategyPositionPerformanceHub.class,
        SecurityConfig.class,
        AllUrlHandler.class,
        SpringUtils.class,
        SaTokenConfig.class,
        TestBeans.class
    })
    static class TestApplication {
    }

    @TestConfiguration
    static class TestBeans {
        @Bean
        @org.springframework.context.annotation.Primary
        SaTokenDao testSaTokenDao() {
            return new SaTokenDaoDefaultImpl();
        }

        @Bean
        DictService dictService() {
            return mock(DictService.class);
        }

        @Bean
        DeptService deptService() {
            return mock(DeptService.class);
        }

        @Bean
        UserService userService() {
            return mock(UserService.class);
        }

        @Bean
        OssService ossService() {
            return mock(OssService.class);
        }

        @Bean
        QuantCredentialMapper quantCredentialMapper() {
            return mock(QuantCredentialMapper.class);
        }
    }
}
