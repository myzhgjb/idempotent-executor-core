package com.myzhgjb.idempotent;

import com.myzhgjb.idempotent.executor.IdempotentExecutor;
import com.myzhgjb.idempotent.key.IdempotencyKey;
import com.myzhgjb.idempotent.ledger.Ledger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 幂等核心行为测试：键生成、缓存命中、对账、重试、并发、落盘。
 */
class IdempotencyTest {

    private Fixture f;

    @BeforeEach
    void setUp() {
        f = new Fixture();
    }

    @AfterEach
    void tearDown() {
        f.cleanup();
    }

    @Test
    @DisplayName("幂等键：同业务键同内容稳定，内容变化则键变化")
    void keyStableAndContentSensitive() {
        IdempotencyKey a = IdempotencyKey.of("INV-1", "金额=100");
        IdempotencyKey b = IdempotencyKey.of("INV-1", "金额=100");
        IdempotencyKey c = IdempotencyKey.of("INV-1", "金额=200");
        assertEquals(a.value(), b.value());
        assertNotEquals(a.value(), c.value());
        assertEquals(a.contentHash(), b.contentHash());
        assertNotEquals(a.contentHash(), c.contentHash());
    }

    @Test
    @DisplayName("内容摘要为 64 位十六进制（SHA-256）")
    void contentHashIsSha256Hex() {
        IdempotencyKey key = IdempotencyKey.of("INV-2", "金额=88.00");
        assertEquals(64, key.contentHash().length());
        assertTrue(key.contentHash().matches("[0-9a-f]{64}"));
        assertEquals(24, key.value().length());
    }

    @Test
    @DisplayName("首次提交真正执行一次，外部产生一条记录")
    void firstSubmitExecutes() {
        IdempotencyKey key = IdempotencyKey.of("INV-3", "金额=12800.00");
        IdempotentExecutor.Outcome o = f.executor.execute(key, 1_280_000L);

        assertEquals("EXECUTED", o.source());
        assertTrue(o.executed());
        assertEquals("DONE", o.ledgerStatus());
        assertEquals(1, f.external.recordCount());
        assertEquals(1, f.external.realExecutions());
        assertNotNull(o.extId());
    }

    @Test
    @DisplayName("第二次提交命中 DONE，不重复执行")
    void secondSubmitCached() {
        IdempotencyKey key = IdempotencyKey.of("INV-4", "金额=6600.00");
        f.executor.execute(key, 660_000L);
        IdempotentExecutor.Outcome second = f.executor.execute(key, 660_000L);

        assertEquals("CACHED", second.source());
        assertFalse(second.executed());
        assertEquals(1, f.external.realExecutions());
        assertEquals(1, f.external.recordCount());
        assertEquals(1, f.ledger.countByStatus(Ledger.Status.DONE));
    }

    @Test
    @DisplayName("连续提交 3 次：业务动作只执行 1 次，外部记录 1 条")
    void threeSubmitsExecuteOnce() {
        Map<String, Object> r = f.service.submitThree("INV-5", "金额=9999.00", "9999.00");

        assertEquals(1, ((Number) r.get("executedThisRun")).intValue());
        assertEquals(1, ((Number) r.get("recordsAddedThisRun")).intValue());
        assertEquals(1, ((Number) r.get("totalExecutions")).intValue());
        assertEquals(1, ((Number) r.get("totalExternalRecords")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rounds = (List<Map<String, Object>>) r.get("rounds");
        assertEquals(3, rounds.size());
        assertEquals("EXECUTED", rounds.get(0).get("source"));
        assertEquals("CACHED", rounds.get(1).get("source"));
        assertEquals("CACHED", rounds.get(2).get("source"));
    }

    @Test
    @DisplayName("半提交（RUNNING）走对账：查到外部记录就补账，不重复执行")
    void runningWithExternalRecordReconciles() {
        IdempotencyKey key = IdempotencyKey.of("INV-6", "金额=8600.00");
        IdempotentExecutor.Outcome crashed = f.executor.execute(key, 860_000L, true);

        assertEquals("CRASHED", crashed.source());
        assertEquals("RUNNING", f.ledger.get(key.value()).status());
        assertEquals(1, f.external.realExecutions());

        IdempotentExecutor.Outcome retry = f.executor.execute(key, 860_000L);
        assertEquals("RECONCILED", retry.source());
        assertFalse(retry.executed());
        assertEquals(1, f.external.realExecutions(), "对账命中后不允许再执行一次");
        assertEquals("DONE", f.ledger.get(key.value()).status());
        assertEquals(1, f.reconcile.queryCount());
    }

    @Test
    @DisplayName("RUNNING 但对账查不到 → 允许安全重做")
    void runningWithoutExternalRecordReExecutes() {
        IdempotencyKey key = IdempotencyKey.of("INV-7", "金额=100.00");
        f.ledger.begin(key.value(), key.businessKey(), key.contentHash());

        IdempotentExecutor.Outcome o = f.executor.execute(key, 10_000L);
        assertEquals("EXECUTED", o.source());
        assertEquals(1, f.external.realExecutions());
        assertEquals(1, f.external.recordCount());
    }

    @Test
    @DisplayName("FAILED 状态允许重新执行")
    void failedStatusAllowsRetry() {
        IdempotencyKey key = IdempotencyKey.of("INV-8", "金额=300.00");
        f.ledger.begin(key.value(), key.businessKey(), key.contentHash());
        f.ledger.fail(key.value(), "外部超时");

        IdempotentExecutor.Outcome o = f.executor.execute(key, 30_000L);
        assertEquals("EXECUTED", o.source());
        assertEquals("DONE", f.ledger.get(key.value()).status());
        assertEquals(1, f.external.realExecutions());
    }

    @Test
    @DisplayName("并发 5 个同 key 请求：只有 1 个真正执行")
    void concurrentSameKeyOnlyOneExecutes() {
        Map<String, Object> r = f.service.concurrent("INV-9", "金额=5200.00", "5200.00", 5);

        assertEquals(5, ((Number) r.get("completed")).intValue());
        assertEquals(1, ((Number) r.get("executedTimes")).intValue());
        assertEquals(1, ((Number) r.get("executionsThisRun")).intValue());
        assertEquals(1, ((Number) r.get("externalRecords")).intValue());
        assertTrue(((Number) r.get("blockedWaits")).intValue() >= 1, "至少应有一个请求排队等待锁");
    }

    @Test
    @DisplayName("账本落盘：重新加载后 DONE 记录仍在")
    void ledgerPersistsAcrossRestart() {
        IdempotencyKey key = IdempotencyKey.of("INV-10", "金额=700.00");
        f.executor.execute(key, 70_000L);

        Ledger reloaded = new Ledger(f.dataDir);
        assertTrue(reloaded.isDone(key.value()));
        assertEquals(1, reloaded.size());
        assertEquals("EXT", reloaded.get(key.value()).result().substring(0, 3));
    }

    @Test
    @DisplayName("流水线阶段齐全且时间单调不减")
    void pipelineStagesRecorded() {
        IdempotencyKey key = IdempotencyKey.of("INV-11", "金额=1200.00");
        IdempotentExecutor.Outcome o = f.executor.execute(key, 120_000L);

        List<String> names = o.stages().stream().map(IdempotentExecutor.Stage::name).toList();
        assertTrue(names.contains("SUBMITTED"));
        assertTrue(names.contains("LEDGER_LOOKUP"));
        assertTrue(names.contains("LEDGER_BEGIN"));
        assertTrue(names.contains("EXECUTED"));
        assertTrue(names.contains("LEDGER_COMMITTED"));

        long prev = -1;
        for (IdempotentExecutor.Stage s : o.stages()) {
            assertTrue(s.offsetMs() >= prev, "阶段时间不应回退");
            prev = s.offsetMs();
        }
    }

    @Test
    @DisplayName("同一业务键内容不同 → 视为新动作，允许产生第二条记录")
    void differentContentCreatesNewRecord() {
        IdempotencyKey k1 = IdempotencyKey.of("INV-12", "金额=100.00");
        IdempotencyKey k2 = IdempotencyKey.of("INV-12", "金额=150.00");
        f.executor.execute(k1, 10_000L);
        IdempotentExecutor.Outcome second = f.executor.execute(k2, 15_000L);

        assertEquals("EXECUTED", second.source());
        assertEquals(2, f.external.realExecutions());
        assertNotEquals(k1.value(), k2.value());
    }

    @Test
    @DisplayName("看板统计与实际执行次数一致")
    void dashboardCountersConsistent() {
        IdempotencyKey key = IdempotencyKey.of("INV-13", "金额=3400.00");
        f.executor.execute(key, 340_000L);
        f.service.submit("INV-13", "金额=3400.00", "3400.00");
        f.service.submit("INV-13", "金额=3400.00", "3400.00");

        Map<String, Object> d = f.service.dashboard();
        assertEquals(2, ((Number) d.get("submitCount")).intValue());
        assertEquals(1, ((Number) d.get("businessExecutions")).intValue());
        assertEquals(1, ((Number) d.get("externalRecords")).intValue());
        assertEquals(2, ((Number) d.get("cacheHits")).intValue());
        assertEquals(1, ((Number) d.get("ledgerSize")).intValue());
    }
}
