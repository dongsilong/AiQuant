package org.dromara.quant.reconcile;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.credential.domain.QuantCredential;
import org.dromara.quant.credential.mapper.QuantCredentialMapper;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Before opening the LIVE runtime, refresh the complete Binance position snapshot
 * for accounts whose LIVE user-stream lease is owned by this node.
 * A failed refresh aborts startup rather than permitting entries from stale facts.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
@ConditionalOnProperty(prefix = "quant.live", name = "enabled", havingValue = "true")
public class LiveStartupPositionRefresh implements ApplicationRunner {
    private final QuantCredentialMapper credentials;
    private final TradingReconciliationService reconciliation;
    private final LiveUserStreamLeaseService leaseService;

    /**
     * 应用启动后刷新当前节点负责的账户持仓；非租约持有节点不写入 LIVE 持仓事实。
     */
    @Override
    public void run(ApplicationArguments args) {
        var enabled = credentials.selectList(new LambdaQueryWrapper<QuantCredential>().eq(QuantCredential::getStatus, "0"));
        for (QuantCredential credential : enabled) {
            if ("PAPER".equalsIgnoreCase(credential.getRunMode())) {
                continue;
            }
            if ("LIVE".equalsIgnoreCase(credential.getRunMode()) && !leaseService.ownsCurrentLease(credential.getId())) {
                log.info("当前节点未持有 LIVE 用户数据流租约，跳过启动持仓刷新 credentialId={}；LIVE 交易仍由租约门禁禁止", credential.getId());
                continue;
            }
            try {
                // A concurrent private account event may supersede an in-flight REST snapshot
                // during startup. Re-fetch a NEW authenticated snapshot; never reuse the
                // rejected facts or bypass the generation/DB fence.
                for (int attempt = 1; ; attempt++) {
                    try {
                        reconciliation.refreshPositionsOnly(credential);
                        log.info("已验证实时启动位置快照 credentialId={} attempt={}", credential.getId(), attempt);
                        break;
                    } catch (TradingReconciliationService.SnapshotSupersededException ex) {
                        if (attempt >= 5) {
                            throw ex;
                        }
                        log.warn("LIVE 启动快照被更新的账户事件作废，正在重试 credentialId={} attempt={}", credential.getId(), attempt);
                        try {
                            Thread.sleep(200L * attempt);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("LIVE 启动位置刷新中断", interrupted);
                        }
                    }
                }
            } catch (RuntimeException ex) {
                log.error("LIVE 启动被拒绝：账户持仓快照未验证 credentialId={}", credential.getId(), ex);
                throw new IllegalStateException("LIVE 启动需要经过身份验证的 Binance 持仓刷新，credentialId=" + credential.getId(), ex);
            }
        }
    }
}
