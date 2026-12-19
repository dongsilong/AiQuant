package org.dromara.quant.market;

import lombok.extern.slf4j.Slf4j;
import lombok.RequiredArgsConstructor;
import org.dromara.quant.exchange.ExchangeGateway;
import org.dromara.quant.risk.OpenCapacityService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 账户共享可用余额；行情线程只读，网络校准最多每账户一个任务。
 */
@RequiredArgsConstructor
@Component
@Slf4j
public class AccountBalanceCache {
    private static final long MAX_AGE = TimeUnit.SECONDS.toNanos(30);
    private static final long AUDIT_INTERVAL = TimeUnit.SECONDS.toNanos(10);
    private final ExchangeGateway gateway;
    private final OpenCapacityService capacity;
    private final Map<Long, Account> accounts = new ConcurrentHashMap<>();

    private static void invalidate(Account account) {
        account.snapshot = null;
        account.revision++;
        account.generation++;
    }

    /**
     * 开始跟踪账户余额，并绑定当前用户流健康状态。
     */
    public void begin(Long id, ExchangeGateway.Credential credential, BooleanSupplier healthy) {
        accounts.put(id, new Account(credential, healthy));
    }

    /**
     * 标记用户流断开，使余额快照不能继续作为新决策依据。
     */
    public void disconnect(Long id) {
        Account account = accounts.get(id);
        if (account != null) {
            synchronized (account) {
                account.connected = false;
                invalidate(account);
            }
        }
    }

    /**
     * 清除账户在本进程中的余额与刷新状态。
     */
    public void remove(Long id) {
        disconnect(id);
        accounts.remove(id);
    }

    /**
     * 返回仍可信的余额快照；缺失、过期或流不健康时拒绝使用。
     */
    public AccountBalanceSnapshot requireSnapshot(Long id) {
        return requireSnapshotView(id).snapshot();
    }

    /**
     * 在账户锁内同时读取余额快照及其版本元数据，避免数据与版本分开读取。
     */
    public SnapshotView requireSnapshotView(Long id) {
        Account account = accounts.get(id);
        if (account == null) {
            throw new SnapshotUnavailableException("账户余额缓存未初始化，等待账户私有数据流建立");
        }
        synchronized (account) {
            boolean healthy = account.healthy.getAsBoolean();
            if (account.connected && healthy && account.snapshot != null && account.snapshot.fresh()) {
                return new SnapshotView(account.snapshot, account.revision, account.generation, account.snapshotAt);
            }
            refresh(id);
            String reason = !account.connected ? "账户私有数据流未连接"
                : !healthy ? "账户私有数据流不健康"
                : account.snapshot == null ? "账户余额快照缺失"
                : "账户余额快照已过期";
            throw new SnapshotUnavailableException(reason + "，等待后台校准及新的行情");
        }
    }

    public static final class SnapshotUnavailableException extends OpenCapacityService.CapacityBlockedException {
        public SnapshotUnavailableException(String reason) {
            super(reason);
        }
    }

    /**
     * snapshotAtNanos 是快照在本机完成接收并发布时的单调时钟时间，不代表交易所统一采样序列。
     */
    public record SnapshotView(AccountBalanceSnapshot snapshot, long revision, long generation, long snapshotAtNanos) {
    }

    /**
     * 按用户数据流事件增量更新余额，并保留快照的新鲜度语义。
     */
    public void onEvent(Long id, ExchangeGateway.UserDataEvent event) {
        if (event == null) {
            return;
        }
        if ("DISCONNECTED".equals(event.eventType()) || "listenKeyExpired".equals(event.eventType())) {
            disconnect(id);
        } else if ("CONNECTED".equals(event.eventType())) {
            Account account = accounts.get(id);
            if (account != null) {
                synchronized (account) {
                    account.connected = true;
                    invalidate(account);
                    account.retryAt = 0L;
                }
            }
            refresh(id);
        } else if ("ACCOUNT_UPDATE".equals(event.eventType()) || "ORDER_TRADE_UPDATE".equals(event.eventType())) {
            Account account = accounts.get(id);
            if (account != null) {
                synchronized (account) {
                    invalidate(account);
                }
            }
            // 不在接收线程发 REST；一秒调度合并同账户一批更新。
        }
    }

    /**
     * 查询交易所最新余额并与并发到达的流事件协调合并。
     */
    public CompletableFuture<Void> refresh(Long id) {
        Account account = accounts.get(id);
        if (account == null) {
            return CompletableFuture.completedFuture(null);
        }
        synchronized (account) {
            if (!account.connected || !account.healthy.getAsBoolean() || System.nanoTime() < account.retryAt) {
                return CompletableFuture.completedFuture(null);
            }
            if (account.loading != null) {
                return account.loading;
            }
            long revision = account.revision;
            var loading = new CompletableFuture<Void>();
            account.loading = loading;
            Thread.ofVirtual().name("quant-balance-snapshot").start(() -> {
                long started = System.nanoTime();
                try {
                    // 先取已提交的成交集合，再请求余额，不依赖应用节点与数据库的时钟一致性。
                    var covered = capacity.balanceCoverage(id);
                    var balance = gateway.queryAccountFresh(account.credential);
                    if (balance == null || balance.availableBalance() == null || balance.availableBalance().signum() < 0) {
                        throw new IllegalStateException("可用余额响应无效");
                    }
                    boolean accepted;
                    synchronized (account) {
                        accepted = accounts.get(id) == account && account.connected && account.healthy.getAsBoolean()
                            && revision == account.revision && System.nanoTime() - started < MAX_AGE;
                        if (accepted) {
                            long snapshotAt = System.nanoTime();
                            account.snapshot = new AccountBalanceSnapshot(id, balance.availableBalance(), balance.marginBalance(), covered, snapshotAt + MAX_AGE);
                            account.snapshotAt = snapshotAt;
                        }
                        account.failures = 0;
                        // 按请求开始时间限频，已被流事件作废的慢响应结束后无需再等一轮冷却。
                        account.retryAt = started + TimeUnit.MILLISECONDS.toNanos(1000 + Math.floorMod(id, 1000));
                    }
                    log.debug("账户余额后台校准 credentialId={} elapsedMillis={} snapshotAccepted={}", id, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                        accepted);
                } catch (Exception ex) {
                    synchronized (account) {
                        if (!(ex instanceof org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException) || account.snapshot == null || !account.snapshot.fresh()) {
                            invalidate(account);
                        }
                        account.failures = Math.min(3, account.failures + 1);
                        long delay = Math.min(10_000L, 1000L << account.failures);
                        account.retryAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delay + java.util.concurrent.ThreadLocalRandom.current().nextLong(1000));
                    }
                    log.warn("账户余额后台校准失败 credentialId={} elapsedMillis={} errorType={} snapshotFresh={} reason={}", id,
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), ex.getClass().getSimpleName(), account.snapshot != null && account.snapshot.fresh(),
                        ex instanceof org.dromara.quant.exchange.ExchangeMarketPort.RequestDeferredException || ex instanceof org.dromara.quant.exchange.ExchangeTradingPort.ExchangeRequestException ? ex.getMessage() : "请检查校准响应或网络状态");
                } finally {
                    synchronized (account) {
                        if (account.loading == loading) {
                            account.loading = null;
                        }
                    }
                    loading.complete(null);
                }
            });
            return loading;
        }
    }

    /**
     * 定期校验账户余额快照并安排必要的 REST 刷新。
     */
    @Scheduled(fixedDelay = 1000, initialDelay = 1000)
    public void reconcile() {
        accounts.forEach((id, account) -> {
            synchronized (account) {
                if (account.snapshot == null || System.nanoTime() - account.snapshotAt >= AUDIT_INTERVAL) {
                    refresh(id);
                }
            }
        });
    }

    private static final class Account {
        private final ExchangeGateway.Credential credential;
        private final BooleanSupplier healthy;
        private boolean connected = true;
        private volatile long revision;
        private long generation;
        private int failures;
        private long retryAt;
        private long snapshotAt;
        private AccountBalanceSnapshot snapshot;
        private CompletableFuture<Void> loading;

        private Account(ExchangeGateway.Credential credential, BooleanSupplier healthy) {
            this.credential = credential;
            this.healthy = healthy;
        }
    }
}
