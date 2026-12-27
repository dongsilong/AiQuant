package org.dromara.common.web;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.dromara.common.web.filter.RepeatedlyRequestWrapper;
import org.dromara.common.web.interceptor.PlusWebInvokeTimeInterceptor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

@Tag("dev")
class RequestLogRedactionTest {
    @org.junit.jupiter.api.BeforeAll
    static void initJsonMapper() {
        var context = new org.springframework.context.support.StaticApplicationContext();
        context.getBeanFactory().registerSingleton("jsonMapper", tools.jackson.databind.json.JsonMapper.builder().build());
        context.refresh();
        new cn.hutool.extra.spring.SpringUtil().setApplicationContext(context);
    }
    @Test
    void neverLogsCredentialMutationOrMalformedJsonAndRedactsNestedFields() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(PlusWebInvokeTimeInterceptor.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            invoke("POST", "/quant/credential", "{\"apiKey\":\"fake-key-one\",\"secretKey\":\"fake-secret-one\"}");
            invoke("PUT", "/quant/credential", "{\"secretKey\":\"fake-secret-two\"");
            invoke("POST", "/other", "{\"data\":[{\"apiKey\":\"fake-key-three\",\"secretKey\":\"fake-secret-three\"}],\"name\":\"visible-name\"}");
            invoke("POST", "/other", "{\"secretKey\":\"fake-secret-four\"");
            String logs = appender.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", (a, v) -> a + "\n" + v);
            assertFalse(logs.contains("fake-key"), logs);
            assertFalse(logs.contains("fake-secret"), logs);
            assertTrue(logs.contains("visible-name"), logs);
            assertTrue(logs.contains("凭证参数已隐藏"), logs);
            assertTrue(logs.contains("参数无法安全脱敏"), logs);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private static void invoke(String method, String path, String body) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setContentType("application/json");
        request.setCharacterEncoding("UTF-8");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        var wrapper = new RepeatedlyRequestWrapper(request, response);
        var interceptor = new PlusWebInvokeTimeInterceptor();
        assertTrue(interceptor.preHandle(wrapper, response, new Object()));
        interceptor.afterCompletion(wrapper, response, new Object(), null);
    }
}
