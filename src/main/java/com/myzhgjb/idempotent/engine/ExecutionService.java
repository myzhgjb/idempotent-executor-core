package com.myzhgjb.idempotent.engine;

import com.myzhgjb.idempotent.concurrency.ConcurrentGuard;
import com.myzhgjb.idempotent.executor.IdempotentExecutor;
import com.myzhgjb.idempotent.external.ExternalStub;
import com.myzhgjb.idempotent.external.ReconcileQuery;
import com.myzhgjb.idempotent.key.IdempotencyKey;
import com.myzhgjb.idempotent.ledger.Ledger;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 演示编排层：把"单次提交 / 连续提交 3 次 / 并发 5 个同 key / 半提交崩溃 / 对账恢复"
 * 都包装成一次调用，前端按钮直接打这里。
 */
@Service
public class ExecutionService {

    private final IdempotentExecutor executor;
    private final ExternalStub external;
    private final Ledger ledger;
    private final ReconcileQuery reconcile;
    private final ConcurrentGuard guard;

    private final AtomicInteger submits = new AtomicInteger();
    private final AtomicInteger cached = new AtomicInteger();
    private final AtomicInteger reconciled = new AtomicInteger();
    private final AtomicInteger executed = new AtomicInteger();
    private final AtomicInteger crashed = new AtomicInteger();
    private volatile Map<String, Object> lastOutcome;
    private volatile Map<String, Object> lastThree;
    private volatile Map<String, Object> lastConcurrent;
    private volatile Map<String, Object> lastSplit;

    public ExecutionService(IdempotentExecutor executor, ExternalStub external, Ledger ledger,
                            ReconcileQuery reconcile, ConcurrentGuard guard) {
        this.executor = executor;
        this.external = external;
        this.ledger = ledger;
        this.reconcile = reconcile;
        this.guard = guard;
    }

    /** 首次启动灌一组演示数据：1 个重复提交、1 个半提交、1 个正常完成 */
    @PostConstruct
    public void seedIfEmpty() {
        if (ledger.size() > 0) {
            return;
        }
        submitThree("INV-2026-0001", "供应商=华东电子;金额=12800.00;含税=是", "12800.00");
        crashAfterExternal("INV-2026-0002", "供应商=南方元件;金额=8600.00;含税=否", "8600.00");
        submit("INV-2026-0003", "供应商=鼎信供应链;金额=5600.00;含税=是", "5600.00");
    }

    // ---------------------------------------------------------------- 单次提交

    public Map<String, Object> submit(String businessKey, String content, String amountYuan) {
        long cents = parseYuan(amountYuan);
        IdempotencyKey key = IdempotencyKey.of(businessKey, content);
        IdempotentExecutor.Outcome outcome = executor.execute(key, cents);
        record(outcome);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key.value());
        m.put("contentHash", key.contentHash());
        m.put("outcome", outcome.toView());
        m.put("executions", external.realExecutions());
        m.put("externalRecords", external.recordCount());
        return m;
    }

    // ---------------------------------------------------------------- 连续提交 3 次

    public Map<String, Object> submitThree(String businessKey, String content, String amountYuan) {
        long cents = parseYuan(amountYuan);
        IdempotencyKey key = IdempotencyKey.of(businessKey, content);
        int executionsBefore = external.realExecutions();
        int recordsBefore = external.recordCount();

        List<Map<String, Object>> rounds = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            IdempotentExecutor.Outcome o = executor.execute(key, cents);
            record(o);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("round", i);
            r.put("source", o.source());
            r.put("executed", o.executed());
            r.put("extId", o.extId());
            r.put("message", o.message());
            rounds.add(r);
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("businessKey", businessKey);
        m.put("key", key.value());
        m.put("rounds", rounds);
        m.put("executedThisRun", external.realExecutions() - executionsBefore);
        m.put("recordsAddedThisRun", external.recordCount() - recordsBefore);
        m.put("totalExecutions", external.realExecutions());
        m.put("totalExternalRecords", external.recordCount());
        m.put("duplicateAttempts", external.duplicateAttempts());
        this.lastThree = m;
        return m;
    }

    // ---------------------------------------------------------------- 并发

    public Map<String, Object> concurrent(String businessKey, String content, String amountYuan, int threads) {
        long cents = parseYuan(amountYuan);
        IdempotencyKey key = IdempotencyKey.of(businessKey, content);
        int n = Math.min(Math.max(threads, 2), 10);
        int executionsBefore = external.realExecutions();
        int blockedBefore = guard.blockedCount();

        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(n);
        List<IdempotentExecutor.Outcome> outcomes = java.util.Collections.synchronizedList(new ArrayList<>());

        for (int i = 0; i < n; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    outcomes.add(executor.execute(key, cents));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        try {
            done.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        pool.shutdownNow();

        long executedTimes = outcomes.stream().filter(IdempotentExecutor.Outcome::executed).count();
        Map<String, Integer> sources = new LinkedHashMap<>();
        for (IdempotentExecutor.Outcome o : outcomes) {
            sources.merge(o.source(), 1, Integer::sum);
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("businessKey", businessKey);
        m.put("threads", n);
        m.put("completed", outcomes.size());
        m.put("executedTimes", executedTimes);
        m.put("sources", sources);
        m.put("executionsThisRun", external.realExecutions() - executionsBefore);
        m.put("blockedWaits", guard.blockedCount() - blockedBefore);
        m.put("externalRecords", external.recordCount());
        m.put("totalExecutions", external.realExecutions());
        m.put("outcomes", outcomes.stream().map(IdempotentExecutor.Outcome::toView).toList());
        this.lastConcurrent = m;
        return m;
    }

    // ---------------------------------------------------------------- 半提交

    public Map<String, Object> crashAfterExternal(String businessKey, String content, String amountYuan) {
        long cents = parseYuan(amountYuan);
        IdempotencyKey key = IdempotencyKey.of(businessKey, content);
        IdempotentExecutor.Outcome outcome = executor.execute(key, cents, true);
        record(outcome);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key.value());
        m.put("outcome", outcome.toView());
        m.put("ledgerStatus", ledger.get(key.value()) == null ? "NONE" : ledger.get(key.value()).status());
        m.put("externalRecords", external.recordCount());
        m.put("executions", external.realExecutions());
        m.put("note", "外部已建单、账本停在 RUNNING；下一次提交会先对账，不会重复建单");
        this.lastSplit = m;
        return m;
    }

    // ---------------------------------------------------------------- 查询

    public Map<String, Object> dashboard() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("submitCount", submits.get());
        m.put("businessExecutions", external.realExecutions());
        m.put("externalRecords", external.recordCount());
        m.put("externalRecordsList", external.list());
        m.put("cacheHits", cached.get());
        m.put("reconcileHits", reconciled.get());
        m.put("crashedCount", crashed.get());
        m.put("duplicateAttempts", external.duplicateAttempts());
        m.put("lastThree", lastThree);
        m.put("lastConcurrent", lastConcurrent);
        m.put("lastSplit", lastSplit);
        m.put("reconcileQueries", reconcile.queryCount());
        m.put("ledgerSize", ledger.size());
        m.put("runningEntries", ledger.countByStatus(Ledger.Status.RUNNING));
        m.put("doneEntries", ledger.countByStatus(Ledger.Status.DONE));
        m.put("concurrentBlocked", guard.blockedCount());
        m.put("lastOutcome", lastOutcome);
        return m;
    }

    public List<Map<String, Object>> ledgerView() {
        return ledger.viewList();
    }

    public synchronized void reset() {
        ledger.clear();
        external.reset();
        reconcile.reset();
        guard.reset();
        submits.set(0);
        cached.set(0);
        reconciled.set(0);
        executed.set(0);
        crashed.set(0);
        lastOutcome = null;
        lastThree = null;
        lastConcurrent = null;
        lastSplit = null;
    }

    // ---------------------------------------------------------------- 内部

    private void record(IdempotentExecutor.Outcome o) {
        submits.incrementAndGet();
        switch (o.source()) {
            case "CACHED" -> cached.incrementAndGet();
            case "RECONCILED" -> reconciled.incrementAndGet();
            case "EXECUTED" -> executed.incrementAndGet();
            case "CRASHED" -> crashed.incrementAndGet();
            default -> {
            }
        }
        lastOutcome = o.toView();
    }

    static long parseYuan(String amountYuan) {
        if (amountYuan == null || amountYuan.isBlank()) {
            return 128000L;
        }
        try {
            return new BigDecimal(amountYuan.trim()).movePointRight(2).longValueExact();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("金额格式不合法: " + amountYuan);
        }
    }
}
