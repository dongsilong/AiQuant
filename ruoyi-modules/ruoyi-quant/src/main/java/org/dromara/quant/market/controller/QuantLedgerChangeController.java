package org.dromara.quant.market.controller;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.dromara.common.core.exception.ServiceException;
import org.dromara.common.satoken.utils.LoginHelper;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.dromara.quant.execution.LedgerChangeHub;
import org.dromara.quant.execution.LedgerChangeHub.Kind;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/quant")
@RequiredArgsConstructor
public class QuantLedgerChangeController {
    static final String EVENT = "quant.ledger";
    private final QuantCredentialMapper credentials;
    private final LedgerChangeHub changes;
    private final Set<SseEventDispatcher> writers = ConcurrentHashMap.newKeySet();

    @SaCheckPermission("quant:order:list")
    @GetMapping(value = "/order/ledger/changes", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter orders(HttpServletRequest request, HttpServletResponse response,
                             @RequestParam(required = false) Long credentialId) throws IOException {
        return open(request, response, credentialId, Kind.ORDER);
    }

    @SaCheckPermission("quant:trade:list")
    @GetMapping(value = "/trade/ledger/changes", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter trades(HttpServletRequest request, HttpServletResponse response,
                             @RequestParam(required = false) Long credentialId) throws IOException {
        return open(request, response, credentialId, Kind.TRADE);
    }

    @SaCheckPermission("quant:trade:list")
    @GetMapping(value = "/trade-history/ledger/changes", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter history(HttpServletRequest request, HttpServletResponse response,
                              @RequestParam(required = false) Long credentialId) throws IOException {
        return open(request, response, credentialId, Kind.HISTORY);
    }

    @SaCheckPermission("quant:tradeDecisionLog:list")
    @GetMapping(value = "/trade-decision-log/ledger/changes", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter decisions(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!LoginHelper.isSuperAdmin(LoginHelper.getUserId())) {
            throw new ServiceException("仅管理员可查询开平仓日志");
        }
        return openStream(request, response, Kind.DECISION, Set.of());
    }

    private SseEmitter open(HttpServletRequest request, HttpServletResponse response,
                            Long credentialId, Kind kind) throws IOException {
        Long userId = LoginHelper.getUserId();
        var filter = new LambdaQueryWrapper<QuantCredential>().select(QuantCredential::getId)
            .eq(credentialId != null, QuantCredential::getId, credentialId);
        if (!LoginHelper.isSuperAdmin(userId)) {
            filter.eq(QuantCredential::getUserId, userId);
        }
        Set<Long> allowed = credentials.selectList(filter).stream().map(QuantCredential::getId).collect(Collectors.toSet());
        if (credentialId != null && !allowed.contains(credentialId)) throw new ServiceException("无权访问该交易账户");

        return openStream(request, response, kind, allowed);
    }

    private SseEmitter openStream(HttpServletRequest request, HttpServletResponse response,
                                  Kind kind, Set<Long> allowed) throws IOException {
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        // Bound the lifetime so a reconnect rechecks the session's current permissions.
        SseEmitter emitter = new SseEmitter(180_000L);
        SseResponseReadyGate gate = new SseResponseReadyGate(request);
        var closed = new AtomicBoolean();
        var writer = new SseEventDispatcher(emitter, gate, emitter::complete);
        Runnable unsubscribe = changes.subscribe(kind, allowed, () -> writer.offerLatest(EVENT, EVENT, "changed"));
        Runnable cleanup = () -> {
            if (!closed.compareAndSet(false, true)) return;
            unsubscribe.run();
            writers.remove(writer);
            gate.close();
            writer.close();
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(error -> cleanup.run());
        try {
            emitter.send(SseEmitter.event().name(EVENT).data("ready"));
            writers.add(writer);
            writer.start();
        } catch (IOException | RuntimeException failure) {
            cleanup.run();
            throw failure;
        }
        return emitter;
    }

    @Scheduled(fixedDelay = 15000, initialDelay = 15000)
    public void heartbeat() {
        writers.forEach(writer -> writer.offerComment("heartbeat", "keepalive"));
    }
}
