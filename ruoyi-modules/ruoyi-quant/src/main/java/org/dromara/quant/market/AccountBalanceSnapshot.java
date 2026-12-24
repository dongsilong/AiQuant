package org.dromara.quant.market;

import java.math.BigDecimal;
import java.util.Set;

/**
 * 账户可用余额与权益快照；equityBalance 对应交易所 totalMarginBalance；coverage 仅含查询开始前已确认 FILLED 的本地开仓。
 */
public record AccountBalanceSnapshot(Long credentialId, BigDecimal availableBalance, BigDecimal equityBalance,
                                     Set<String> coveredExecutions, long expiresAtNanos) {
    public AccountBalanceSnapshot {
        coveredExecutions = Set.copyOf(coveredExecutions);
    }

    /** 兼容仅使用可用余额的既有调用方；此构造不提供权益值。 */
    public AccountBalanceSnapshot(Long credentialId, BigDecimal availableBalance, Set<String> coveredExecutions, long expiresAtNanos) {
        this(credentialId, availableBalance, null, coveredExecutions, expiresAtNanos);
    }

    /**
     * 判断快照是否仍在有效期内且来源流保持健康。
     */
    public boolean fresh() {
        return availableBalance != null && availableBalance.signum() >= 0 && System.nanoTime() < expiresAtNanos;
    }
}
