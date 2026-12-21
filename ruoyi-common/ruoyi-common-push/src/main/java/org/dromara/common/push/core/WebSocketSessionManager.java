package org.dromara.common.push.core;

import cn.hutool.core.map.MapUtil;
import lombok.extern.slf4j.Slf4j;
import org.dromara.common.core.utils.ThreadUtils;
import org.dromara.common.json.utils.JsonUtils;
import org.dromara.common.push.constant.MessageConstants;
import org.dromara.common.push.dto.PushDTO;
import org.dromara.common.push.properties.MessageProperties;
import org.dromara.common.redis.utils.RedisUtils;
import org.dromara.system.api.domain.PushPayloadDTO;
import org.springframework.web.socket.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.dromara.common.push.constant.MessageConstants.MESSAGE_TOPIC;

/**
 * WebSocket 会话管理器。
 *
 * @author Lion Li
 */
@Slf4j
public class WebSocketSessionManager implements PushSessionManager {

    /**
     * 用户会话存储集合
     * 结构：userId -> (token -> WebSocketSession)
     * 支持同一用户多终端、多设备同时在线
     */
    private static final Map<Long, Map<String, WebSocketSession>> USER_TOKEN_SESSIONS = new ConcurrentHashMap<>();

    /**
     * 构造函数
     * 初始化定时任务：每60秒执行一次会话监控，自动清理无效连接
     */
    public WebSocketSessionManager(ScheduledExecutorService scheduledExecutorService, MessageProperties messageProperties) {
        scheduledExecutorService.scheduleWithFixedDelay(
            this::sessionMonitor,
            messageProperties.getHeartbeatInterval(),
            messageProperties.getHeartbeatInterval(),
            TimeUnit.SECONDS
        );
        scheduledExecutorService.scheduleWithFixedDelay(
            this::sendHeartbeat,
            messageProperties.getWebSocketHeartbeatInterval(),
            messageProperties.getWebSocketHeartbeatInterval(),
            TimeUnit.SECONDS
        );
    }

    /**
     * 用户建立WebSocket连接
     *
     * @param userId  用户ID
     * @param token   客户端唯一标识（区分不同设备/终端）
     * @param session WebSocket会话对象
     */
    public void connect(Long userId, String token, WebSocketSession session) {
        var previous = new java.util.concurrent.atomic.AtomicReference<WebSocketSession>();
        USER_TOKEN_SESSIONS.compute(userId, (key, sessions) -> {
            Map<String, WebSocketSession> current = sessions == null ? new ConcurrentHashMap<>() : sessions;
            previous.set(current.put(token, session));
            return current;
        });
        // Publish the replacement before closing the old socket; its callback can run synchronously.
        WebSocketSession oldSession = previous.get();
        if (oldSession != null && !session.getId().equals(oldSession.getId())) {
            sendKickedMessage(oldSession);
            closeSession(oldSession, CloseStatus.NORMAL);
        }
    }

    /**
     * 用户断开WebSocket连接
     *
     * @param userId 用户ID
     * @param token  客户端唯一标识
     */
    public void disconnect(Long userId, String token) {
        disconnect(userId, token, CloseStatus.NORMAL);
    }

    /**
     * 用户断开WebSocket连接
     *
     * @param userId 用户ID
     * @param token  客户端唯一标识
     * @param status 关闭状态码
     */
    public void disconnect(Long userId, String token, CloseStatus status) {
        disconnectMatching(userId, token, null, status);
    }

    /** A transport callback may only remove the socket that actually closed. */
    public void disconnectSession(Long userId, String token, String sessionId, CloseStatus status) {
        if (sessionId != null) {
            disconnectMatching(userId, token, sessionId, status);
        }
    }

    private void disconnectMatching(Long userId, String token, String sessionId, CloseStatus status) {
        if (userId == null || token == null) {
            return;
        }
        var removed = new java.util.concurrent.atomic.AtomicReference<WebSocketSession>();
        USER_TOKEN_SESSIONS.computeIfPresent(userId, (key, sessions) -> {
            sessions.computeIfPresent(token, (currentToken, registered) -> {
                if (sessionId != null && !sessionId.equals(registered.getId())) {
                    return registered;
                }
                removed.set(registered);
                return null;
            });
            return sessions.isEmpty() ? null : sessions;
        });
        closeSession(removed.get(), status);
    }

    /**
     * 会话监控定时任务
     * 定期清理已关闭、失效的WebSocket会话，防止内存泄漏
     */
    public void sessionMonitor() {
        USER_TOKEN_SESSIONS.forEach((userId, sessionMap) -> {
            sessionMap.entrySet().removeIf(entry -> !entry.getValue().isOpen());
            pruneEmptySessions(userId);
        });
    }

    /**
     * 向所有在线 WebSocket 会话发送协议级 Ping，避免容器将无业务消息的连接判定为空闲。
     */
    public void sendHeartbeat() {
        USER_TOKEN_SESSIONS.forEach((userId, sessionMap) -> sessionMap.entrySet().removeIf(entry -> {
            WebSocketSession session = entry.getValue();
            if (session == null || !session.isOpen() || !sendMessage(session, new TextMessage(MessageConstants.PING))) {
                log.warn("WebSocket 应用层心跳发送失败 userId={} sessionId={}", userId, session == null ? null : session.getId());
                closeSession(session, CloseStatus.NORMAL);
                return true;
            }
            return false;
        }));
    }

    /**
     * 通知旧连接已被同 token 新连接替换。
     *
     * @param session 旧 WebSocket 会话
     */
    private void sendKickedMessage(WebSocketSession session) {
        if (session == null || !session.isOpen()) {
            return;
        }
        sendMessage(session, MessageConstants.KICKED);
    }

    /**
     * 订阅消息通道
     * 注册消息消费者，监听Redis消息推送
     *
     * @param consumer 消息消费逻辑
     */
    @Override
    public void subscribeMessage(Consumer<PushDTO> consumer) {
        RedisUtils.subscribe(MESSAGE_TOPIC, PushDTO.class, consumer);
    }

    /**
     * 向指定用户发送消息
     *
     * @param userId  目标用户ID
     * @param payload 消息体
     */
    @Override
    public void sendMessage(Long userId, PushPayloadDTO payload) {
        if (payload == null) {
            return;
        }
        Map<String, WebSocketSession> sessions = USER_TOKEN_SESSIONS.get(userId);
        if (MapUtil.isEmpty(sessions)) {
            pruneEmptySessions(userId);
            return;
        }
        // 发送消息并自动清理失效会话
        sessions.entrySet().removeIf(entry -> {
            WebSocketSession session = entry.getValue();
            if (session == null || !session.isOpen()) {
                closeSession(session, CloseStatus.NORMAL);
                return true;
            }
            // 发送失败的会话也会被移除
            return !sendMessage(session, new TextMessage(JsonUtils.toJsonString(payload)));
        });
        pruneEmptySessions(userId);
    }

    private void pruneEmptySessions(Long userId) {
        USER_TOKEN_SESSIONS.computeIfPresent(userId, (key, sessions) -> sessions.isEmpty() ? null : sessions);
    }

    /**
     * 向所有在线用户广播消息
     *
     * @param payload 消息体
     */
    @Override
    public void sendMessage(PushPayloadDTO payload) {
        if (payload == null) {
            return;
        }
        List<Long> userIds = new ArrayList<>(USER_TOKEN_SESSIONS.keySet());
        Runnable[] sendTasks = userIds.stream()
            .map(userId -> (Runnable) () -> sendMessage(userId, payload))
            .toArray(Runnable[]::new);
        ThreadUtils.virtualInvokeAll(sendTasks);
    }

    /**
     * 发布消息到Redis订阅通道
     * 支持集群环境下的分布式消息推送
     *
     * @param pushDTO 推送消息封装对象
     */
    @Override
    public void publishMessage(PushDTO pushDTO) {
        if (pushDTO == null || pushDTO.getPayload() == null) {
            return;
        }
        RedisUtils.publish(MESSAGE_TOPIC, pushDTO, consumer -> log.info(
            "WebSocket发送主题订阅消息topic:{} userIds:{} message:{}",
            MESSAGE_TOPIC,
            pushDTO.getUserIds(),
            pushDTO.getPayload() == null ? null : pushDTO.getPayload().getMessage()
        ));
    }

    /**
     * 全局广播消息（所有用户）
     *
     * @param payload 消息体
     */
    @Override
    public void publishAll(PushPayloadDTO payload) {
        publishMessage(PushDTO.broadcast(payload));
    }

    /**
     * 发送心跳Pong消息
     * 用于维持WebSocket长连接存活
     *
     * @param session WebSocket会话
     */
    public void sendPongMessage(WebSocketSession session) {
        sendMessage(session, new PongMessage());
    }

    /**
     * 发送文本消息
     *
     * @param session WebSocket会话
     * @param message 文本内容
     */
    public void sendMessage(WebSocketSession session, String message) {
        sendMessage(session, new TextMessage(message));
    }

    /**
     * 底层消息发送方法
     *
     * @param session 会话对象
     * @param message WebSocket消息对象
     * @return 发送是否成功
     */
    private boolean sendMessage(WebSocketSession session, WebSocketMessage<?> message) {
        if (session == null || !session.isOpen()) {
            log.warn("[send] session会话已经关闭");
            return false;
        }
        try {
            session.sendMessage(message);
            return true;
        } catch (IOException e) {
            log.error("[send] session({}) 发送消息({}) 异常", session, message, e);
            return false;
        }
    }

    /**
     * 安全关闭WebSocket会话
     *
     * @param session 待关闭的会话
     * @param status  关闭状态码
     */
    public void closeSession(WebSocketSession session, CloseStatus status) {
        if (session == null) {
            return;
        }
        try {
            session.close(status);
        } catch (Exception ignored) {
            // 关闭异常忽略，防止影响主流程
        }
    }
}
