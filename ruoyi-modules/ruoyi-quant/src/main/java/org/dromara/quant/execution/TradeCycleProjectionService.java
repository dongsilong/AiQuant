package org.dromara.quant.execution;

import lombok.extern.slf4j.Slf4j;
import org.dromara.quant.account.TradeCycleAssembler;
import org.dromara.quant.account.TradeCycleAssembler.BatchResult;
import org.dromara.quant.account.TradeCycleAssembler.Summary;
import org.dromara.quant.account.domain.vo.TradeCycleFillRecord;
import org.dromara.quant.account.domain.vo.TradeCycleRecord;
import org.dromara.quant.account.domain.vo.TradeCycleSourceFill;
import org.dromara.quant.account.mapper.TradeCycleMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.UUID;

/**
 * Maintains durable account-symbol trade-cycle projections from immutable fills.
 * Rebuilds happen only after source facts change or during the one-time SQL backfill.
 */
@Service
@Slf4j
public class TradeCycleProjectionService {
    private static final int SCOPE_BATCH_SIZE = 20;
    private static final int SOURCE_FILL_PAGE_SIZE = 200;
    private static final int BUILD_LEASE_SECONDS = 180;

    @org.springframework.beans.factory.annotation.Autowired
    private LedgerChangeHub ledgerChanges;
    private final TradeCycleMapper mapper;
    private final TransactionTemplate transaction;

    public TradeCycleProjectionService(TradeCycleMapper mapper, PlatformTransactionManager manager) {
        this.mapper = mapper;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setTimeout(30);
    }

    /** Mark one account-symbol projection dirty after its order/fill facts are persisted. */
    public void markDirty(Long credentialId, String symbol) {
        String normalizedSymbol = symbol == null ? null : symbol.trim().toUpperCase(Locale.ROOT);
        if (credentialId == null || credentialId <= 0 || normalizedSymbol == null || !normalizedSymbol.matches("[\\p{L}\\p{N}_]{2,32}")) {
            throw new IllegalArgumentException("有效的账户和交易对是交易周期投影的必需条件: credentialId=" + credentialId + ", symbol=" + symbol);
        }
        mapper.markDirty(credentialId, normalizedSymbol);
    }

    /**
     * Rebuild one account-symbol projection synchronously after its source transaction commits.
     * The scheduler remains as the retry path for failed or independently dirtied scopes.
     */
    public void projectNow(Long credentialId, String symbol) {
        rebuild(credentialId, symbol);
    }

    /** Scope build leases fence workers across application nodes. */
    @Scheduled(fixedDelay = 5000, initialDelay = 15000)
    public void projectPendingScopes() {
        List<Map<String, Object>> pending = mapper.selectPendingScopes(SCOPE_BATCH_SIZE);
        for (Map<String, Object> scope : pending) {
            Long credentialId = number(scope.get("credentialId"));
            String symbol = String.valueOf(scope.get("symbol"));
            try {
                rebuild(credentialId, symbol);
            } catch (RuntimeException failure) {
                log.error("交易周期投影失败 credentialId={} symbol={} errorType={}",
                    credentialId, symbol, failure.getClass().getSimpleName(), failure);
            }
        }
    }

    /** Remove retired and abandoned generations without touching the active or current build generation. */
    @Scheduled(fixedDelay = 60000, initialDelay = 60000)
    public void cleanupInactiveGenerations() {
        List<Map<String, Object>> scopes = mapper.selectScopesWithInactiveGenerations(SCOPE_BATCH_SIZE);
        for (Map<String, Object> scope : scopes) {
            Long credentialId = number(scope.get("credentialId"));
            String symbol = String.valueOf(scope.get("symbol"));
            try {
                transaction.executeWithoutResult(status -> {
                    if (mapper.lockScope(credentialId, symbol) == null) {
                        return;
                    }
                    mapper.deleteInactiveCycleFillsBatch(credentialId, symbol, 1000);
                    mapper.deleteInactiveCyclesBatch(credentialId, symbol, 1000);
                });
            } catch (RuntimeException failure) {
                log.error("交易周期旧投影代清理失败 credentialId={} symbol={} errorType={}",
                    credentialId, symbol, failure.getClass().getSimpleName(), failure);
            }
        }
    }

    private void rebuild(Long credentialId, String symbol) {
        BuildLease lease = claimBuild(credentialId, symbol);
        if (lease == null) {
            return;
        }

        try {
            Long firstInconsistentOrderFillId =
                mapper.selectFirstInconsistentOrderFillId(credentialId, symbol);
            TradeCycleAssembler.Session session =
                TradeCycleAssembler.newSessionAfterOrderFillPreflight(firstInconsistentOrderFillId);
            LocalDateTime lastTradeTime = null;
            Long lastExchangeTradeId = null;
            Long lastId = null;

            while (true) {
                List<TradeCycleSourceFill> page = mapper.selectSourceFillsPage(
                    credentialId, symbol, lastTradeTime, lastExchangeTradeId, lastId, SOURCE_FILL_PAGE_SIZE);
                if (page.isEmpty()) {
                    break;
                }

                BatchResult batch = session.acceptBatch(page);
                boolean persisted = Boolean.TRUE.equals(transaction.execute(status -> {
                    if (mapper.renewProjectionBuild(lease.credentialId(), lease.symbol(), lease.generation(),
                        lease.dirtyVersion(), lease.token(), BUILD_LEASE_SECONDS) != 1) {
                        return false;
                    }
                    if (!batch.changedCycles().isEmpty()) {
                        mapper.upsertGenerationCyclesBatch(batch.changedCycles(), lease.generation());
                    }
                    if (!batch.allocations().isEmpty()) {
                        mapper.upsertGenerationCycleFillsBatch(batch.allocations(), lease.generation());
                    }
                    return true;
                }));
                if (!persisted) {
                    throw new IllegalStateException("交易周期构建租约已失效或源事实版本已变化，已停止写入 staging 代");
                }

                TradeCycleSourceFill last = page.getLast();
                if (last.getTradeTime() == null || last.getExchangeTradeId() == null || last.getId() == null) {
                    throw new IllegalStateException("交易周期分页游标缺少成交时间、交易所成交ID或记录ID");
                }
                lastTradeTime = last.getTradeTime();
                lastExchangeTradeId = last.getExchangeTradeId();
                lastId = last.getId();
            }

            Summary summary = session.finish();
            int completed = transaction.execute(status -> {
                int updated = mapper.completeGenerationProjection(
                    lease.credentialId(), lease.symbol(), lease.generation(), lease.dirtyVersion(), lease.token(),
                    summary.incompleteCount(), summary.inferredCount());
                if (updated == 1 && ledgerChanges != null) {
                    ledgerChanges.committed(LedgerChangeHub.Kind.HISTORY, lease.credentialId());
                }
                return updated;
            });
            if (completed != 1) {
                throw new IllegalStateException("交易周期 staging 代未能通过版本和租约 fencing，活动代保持不变");
            }
        } catch (RuntimeException failure) {
            String reason = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
            transaction.executeWithoutResult(status ->
                mapper.releaseProjectionBuild(lease.credentialId(), lease.symbol(), lease.generation(), lease.token(), reason));
            throw failure;
        }
    }

    private BuildLease claimBuild(Long credentialId, String symbol) {
        return transaction.execute(status -> {
            Map<String, Object> scope = mapper.lockScope(credentialId, symbol);
            if (scope == null) {
                return null;
            }
            long dirtyVersion = number(scope.get("dirtyVersion"));
            if (dirtyVersion <= number(scope.get("projectedVersion"))) {
                return null;
            }
            long generation = number(scope.get("nextGeneration"));
            String token = UUID.randomUUID().toString();
            if (mapper.claimProjectionBuild(credentialId, symbol, token, BUILD_LEASE_SECONDS) != 1) {
                return null;
            }
            return new BuildLease(credentialId, symbol, generation, dirtyVersion, token);
        });
    }

    private static Long number(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        throw new IllegalStateException("交易周期投影范围缺少有效的数据库标识");
    }

    private record BuildLease(Long credentialId, String symbol, long generation, long dirtyVersion, String token) {
    }
}
