package org.dromara.common.encrypt;

import org.dromara.common.core.constant.Constants;
import org.dromara.common.encrypt.annotation.ApiEncrypt;
import org.dromara.common.encrypt.annotation.EncryptField;
import org.dromara.common.encrypt.core.EncryptContext;
import org.dromara.common.encrypt.core.EncryptContextFactory;
import org.dromara.common.encrypt.core.EncryptedFieldProcessor;
import org.dromara.common.encrypt.core.EncryptorManager;
import org.dromara.common.encrypt.core.IEncryptor;
import org.dromara.common.encrypt.enums.AlgorithmType;
import org.dromara.common.encrypt.enums.EncodeType;
import org.dromara.common.encrypt.filter.CryptoFilter;
import org.dromara.common.encrypt.filter.DecryptRequestBodyWrapper;
import org.dromara.common.encrypt.filter.EncryptResponseBodyWrapper;
import org.dromara.common.encrypt.properties.ApiDecryptProperties;
import org.dromara.common.encrypt.properties.EncryptorProperties;
import org.dromara.common.encrypt.utils.EncryptUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("common-encrypt 基础设施单元测试")
class EncryptInfrastructureTest {

    @Test
    @DisplayName("默认关闭需要浏览器私钥的响应加密")
    void responseEncryptionIsDisabledByDefault() {
        assertFalse(new ApiDecryptProperties().isResponseEnabled());
    }

    /**
     * 验证集合和 Map 中的加密字段会被处理，且字段快照能够恢复持久化前的原始值。
     */
    @Test
    @DisplayName("加密并恢复容器中的字段")
    void shouldEncryptAndRestoreFieldsInsideContainers() {
        EncryptorProperties properties = new EncryptorProperties();
        properties.setAlgorithm(AlgorithmType.BASE64);
        properties.setEncode(EncodeType.BASE64);
        EncryptorManager manager = new EncryptorManager("");
        EncryptedFieldProcessor processor = new EncryptedFieldProcessor(
            manager, new EncryptContextFactory(properties));
        TestSecretEntity first = new TestSecretEntity("first");
        TestSecretEntity second = new TestSecretEntity("second");
        List<Object> source = new ArrayList<>();
        source.add(first);
        source.add(Map.of("entity", second));
        source.add(source);

        List<EncryptedFieldProcessor.FieldSnapshot> snapshots = processor.encrypt(source);

        assertEquals(2, snapshots.size());
        assertTrue(first.secret.startsWith(Constants.ENCRYPT_HEADER));
        assertTrue(second.secret.startsWith(Constants.ENCRYPT_HEADER));
        snapshots.forEach(EncryptedFieldProcessor.FieldSnapshot::restore);
        assertEquals("first", first.secret);
        assertEquals("second", second.secret);

        processor.encrypt(source);
        processor.decrypt(source);
        assertEquals("first", first.secret);
        assertEquals("second", second.secret);
    }

    /**
     * 验证相同上下文复用加密器缓存，显式移除后会重新创建实例。
     */
    @Test
    @DisplayName("复用和移除加密器缓存")
    void shouldReuseAndRemoveEncryptorCache() {
        EncryptorManager manager = new EncryptorManager("");
        EncryptContext context = new EncryptContext();
        context.setAlgorithm(AlgorithmType.BASE64);
        context.setEncode(EncodeType.BASE64);

        IEncryptor first = manager.registAndGetEncryptor(context);
        IEncryptor cached = manager.registAndGetEncryptor(context);
        manager.removeEncryptor(context);
        IEncryptor recreated = manager.registAndGetEncryptor(context);

        assertSame(first, cached);
        assertNotSame(first, recreated);
        assertTrue(manager.getFieldCache(String.class).isEmpty());
        assertTrue(manager.getFieldCache(null).isEmpty());
    }

    /**
     * 验证加密请求包装器能解开请求头中的 AES 密钥并提供可重复读取的 JSON 明文。
     */
    @Test
    @DisplayName("解密 API 请求体")
    void shouldDecryptApiRequestBody() throws Exception {
        Map<String, String> rsaKeys = EncryptUtils.generateRsaKey();
        String aesPassword = "1234567890abcdef";
        String headerName = "encrypt-key";
        String encryptedHeader = EncryptUtils.encryptByRsa(
            EncryptUtils.encryptByBase64(aesPassword), rsaKeys.get(EncryptUtils.PUBLIC_KEY));
        String json = "{\"name\":\"测试\"}";
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(headerName, encryptedHeader);
        request.setContent(EncryptUtils.encryptByAes(json, aesPassword).getBytes(StandardCharsets.UTF_8));

        DecryptRequestBodyWrapper wrapper = new DecryptRequestBodyWrapper(
            request, rsaKeys.get(EncryptUtils.PRIVATE_KEY), headerName);

        assertEquals(json, wrapper.getReader().readLine());
        assertEquals(json, new String(wrapper.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        assertEquals("application/json", wrapper.getContentType());
        assertEquals(json.getBytes(StandardCharsets.UTF_8).length, wrapper.getContentLength());
        assertEquals(wrapper.getContentLength(), wrapper.getContentLengthLong());
    }

    /**
     * 验证加密响应包装器输出可由响应头携带的密钥完整解密，并正确设置响应元数据。
     */
    @Test
    @DisplayName("加密 API 响应体")
    void shouldEncryptApiResponseBody() throws Exception {
        Map<String, String> rsaKeys = EncryptUtils.generateRsaKey();
        String headerName = "encrypt-key";
        String body = "{\"message\":\"成功\"}";
        MockHttpServletResponse response = new MockHttpServletResponse();
        EncryptResponseBodyWrapper wrapper = new EncryptResponseBodyWrapper(response);
        wrapper.getWriter().write(body);

        String encryptedBody = wrapper.getEncryptContent(
            response, rsaKeys.get(EncryptUtils.PUBLIC_KEY), headerName);
        String encodedAes = EncryptUtils.decryptByRsa(
            response.getHeader(headerName), rsaKeys.get(EncryptUtils.PRIVATE_KEY));
        String aesPassword = EncryptUtils.decryptByBase64(encodedAes);

        assertEquals(body, EncryptUtils.decryptByAes(encryptedBody, aesPassword));
        assertEquals(StandardCharsets.UTF_8.name(), response.getCharacterEncoding());
        assertEquals(encryptedBody.getBytes(StandardCharsets.UTF_8).length, response.getContentLength());
        assertEquals(headerName, response.getHeader("Access-Control-Expose-Headers"));
    }

    @Test
    @DisplayName("响应加密关闭时不要求客户端提供 RSA 公钥")
    void shouldNotRequireResponsePublicKeyWhenResponseEncryptionIsDisabled() throws Exception {
        Map<String, String> rsaKeys = EncryptUtils.generateRsaKey();
        ApiDecryptProperties properties = new ApiDecryptProperties();
        properties.setPrivateKey(rsaKeys.get(EncryptUtils.PRIVATE_KEY));
        properties.setResponseEnabled(false);
        RequestMappingHandlerMapping mapping = mock(RequestMappingHandlerMapping.class);
        HandlerMethod handler = new HandlerMethod(new ResponseEncryptionTestController(),
            ResponseEncryptionTestController.class.getDeclaredMethod("encryptedEndpoint"));
        when(mapping.getHandler(any(HttpServletRequest.class))).thenReturn(new HandlerExecutionChain(handler));
        CryptoFilter filter = new CryptoFilter(properties, mapping, (request, response, method, exception) -> null);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setMethod("GET");
        MockHttpServletResponse response = new MockHttpServletResponse();
        String body = "{\"message\":\"plain\"}";

        filter.doFilter(request, response, (servletRequest, servletResponse) ->
            ((HttpServletResponse) servletResponse).getWriter().write(body));

        assertEquals(body, response.getContentAsString());
        assertEquals(null, response.getHeader("encrypt-key"));
    }

    @Test
    @DisplayName("响应加密开启但 RSA 公钥无效时拒绝请求")
    void shouldRejectInvalidResponsePublicKeyBeforeCallingEndpoint() throws Exception {
        Map<String, String> rsaKeys = EncryptUtils.generateRsaKey();
        ApiDecryptProperties properties = new ApiDecryptProperties();
        properties.setPrivateKey(rsaKeys.get(EncryptUtils.PRIVATE_KEY));
        properties.setResponseEnabled(true);
        RequestMappingHandlerMapping mapping = mock(RequestMappingHandlerMapping.class);
        HandlerMethod handler = new HandlerMethod(new ResponseEncryptionTestController(),
            ResponseEncryptionTestController.class.getDeclaredMethod("encryptedEndpoint"));
        when(mapping.getHandler(any(HttpServletRequest.class))).thenReturn(new HandlerExecutionChain(handler));
        CryptoFilter filter = new CryptoFilter(properties, mapping, (request, response, method, exception) -> {
            ((HttpServletResponse) response).setStatus(403);
            return null;
        });
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setMethod("GET");
        request.addHeader("encrypt-public-key", "invalid-public-key");
        MockHttpServletResponse response = new MockHttpServletResponse();
        java.util.concurrent.atomic.AtomicBoolean endpointCalled = new java.util.concurrent.atomic.AtomicBoolean();

        filter.doFilter(request, response, (servletRequest, servletResponse) -> endpointCalled.set(true));

        assertFalse(endpointCalled.get());
        assertEquals(403, response.getStatus());
    }

    @Test
    @DisplayName("响应加密开启时过滤器完整加密响应并返回可解密密钥")
    void shouldEncryptResponseThroughCryptoFilter() throws Exception {
        Map<String, String> rsaKeys = EncryptUtils.generateRsaKey();
        ApiDecryptProperties properties = new ApiDecryptProperties();
        properties.setPrivateKey(rsaKeys.get(EncryptUtils.PRIVATE_KEY));
        properties.setResponseEnabled(true);
        RequestMappingHandlerMapping mapping = mock(RequestMappingHandlerMapping.class);
        HandlerMethod handler = new HandlerMethod(new ResponseEncryptionTestController(),
            ResponseEncryptionTestController.class.getDeclaredMethod("encryptedEndpoint"));
        when(mapping.getHandler(any(HttpServletRequest.class))).thenReturn(new HandlerExecutionChain(handler));
        CryptoFilter filter = new CryptoFilter(properties, mapping, (request, response, method, exception) -> null);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setMethod("GET");
        request.addHeader("encrypt-public-key", rsaKeys.get(EncryptUtils.PUBLIC_KEY));
        MockHttpServletResponse response = new MockHttpServletResponse();
        String body = "{\\"message\\":\\"filter-encrypted\\"}";

        filter.doFilter(request, response, (servletRequest, servletResponse) ->
            ((HttpServletResponse) servletResponse).getWriter().write(body));

        String encryptedAesKey = response.getHeader("encrypt-key");
        String encodedAesKey = EncryptUtils.decryptByRsa(encryptedAesKey, rsaKeys.get(EncryptUtils.PRIVATE_KEY));
        String aesKey = EncryptUtils.decryptByBase64(encodedAesKey);
        String decryptedBody = EncryptUtils.decryptByAes(response.getContentAsString(), aesKey);

        assertEquals(body, decryptedBody);
        assertTrue(response.getContentAsString().length() > 0);
        assertEquals("encrypt-key", response.getHeader("Access-Control-Expose-Headers"));
    }

    private static class ResponseEncryptionTestController {
        @ApiEncrypt(response = true)
        public void encryptedEndpoint() {
        }
    }

}

class TestSecretEntity {

    @EncryptField(algorithm = AlgorithmType.BASE64)
    String secret;

    /**
     * 创建带待加密字段的顶层测试实体，以符合生产扫描器对实体类的约束。
     *
     * @param secret 原始明文
     */
    TestSecretEntity(String secret) {
        this.secret = secret;
    }
}
