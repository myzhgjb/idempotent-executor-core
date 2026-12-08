package com.myzhgjb.idempotent.executor;

import com.myzhgjb.idempotent.concurrency.ConcurrentGuard;
import com.myzhgjb.idempotent.external.ExternalRecord;
import com.myzhgjb.idempotent.external.ExternalStub;
import com.myzhgjb.idempotent.external.ReconcileQuery;
import com.myzhgjb.idempotent.key.IdempotencyKey;
import com.myzhgjb.idempotent.ledger.Ledger;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 幂等执行器：一条请求的完整流水线。
 *
 * <pre>
 * 提交 → 查账本 → （命中 DONE 直接返回 / 命中 RUNNING 先对账）→ 执行 → 落账 DONE
 * </pre>
 *
 * <p>最危险的窗口是"外部已经执行、账本还没写 DONE"。这时候进程被杀，
 * 重启后看到的是 RUNNING：既不能当成没做过（会重复执行），也不能当成成功（可能其实失败了），
 * 只能去外部对账。这就是本类里 reconcile 存在的唯一原因。</p>
 */
@Service
public class IdempotentExecutor {

    /** 一条流水线阶段，offsetMs 是相对本次提交的时间偏移 */
    public record Stage(String name, String label, long offsetMs, String note) {
        public Map<String, Object> toView() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("label", label);
            m.put("offsetMs", offsetMs);
            m.put("note", note);
            return m;
        }
    }

    /** 一次执行结果 */
    public record Outcome(String key, String businessKey, String source, boolean executed,
                          String extId, String amountYuan, String message,
                          String ledgerStatus, List<Stage> stages) {
        public Map<String, Object> toView() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", key);
            m.put("businessKey", businessKey);
            m.put("source", source);
            m.put("executed", executed);
            m.put("extId", extId);
            m.put("amountYuan", amountYuan);
            m.put("message", message);
            m.put("ledgerStatus", ledgerStatus);
            m.put("stages", stages.stream().map(Stage::toView).toList());
            return m;
        }
    }

    /** 模拟"外部已执行、账本未 DONE"时被强杀 */
    public static class CrashSimulatedException extends RuntimeException {
        private final String extId;

        public CrashSimulatedException(String message, String extId) {
            super(message);
            this.extId = extId;
        }

        public String extId() {
            return extId;
        }
    }

    private final Ledger ledger;
    private final ExternalStub external;
    private final ReconcileQuery reconcile;
    private final ConcurrentGuard guard;

    public IdempotentExecutor(Ledger ledger, ExternalStub external, ReconcileQuery reconcile,
                              ConcurrentGuard guard) {
        this.ledger = ledger;
        this.external = external;
        this.reconcile = reconcile;
        this.guard = guard;
    }

    public Outcome execute(IdempotencyKey key, long amountCents) {
        return execute(key, amountCents, false);
    }

    public Outcome execute(IdempotencyKey key, long amountCents, boolean crashAfterExternal) {
        long t0 = System.currentTimeMillis();
        List<Stage> stages = new ArrayList<>();
        addStage(stages, t0, "SUBMITTED", "提交", "业务键 " + key.businessKey() + " · 幂等键 " + key.value());

        Ledger.Entry existing = ledger.get(key.value());
        addStage(stages, t0, "LEDGER_LOOKUP", "查账本", describeLedger(existing));

        if (existing != null && Ledger.Status.DONE.name().equals(existing.status())) {
            return new Outcome(key.value(), key.businessKey(), "CACHED", false,
                    existing.result(), yuan(amountCents),
                    "账本已 DONE，直接返回历史结果 " + existing.result() + "，不再执行",
                    existing.status(), stages);
        }

        if (existing != null && Ledger.Status.RUNNING.name().equals(existing.status())) {
            Optional<ExternalRecord> found = reconcile.find(key);
            if (found.isPresent()) {
                ExternalRecord rec = found.get();
                ledger.done(key.value(), rec.extId());
                addStage(stages, t0, "RECONCILED", "对账认账",
                        "外部已存在 " + rec.extId() + "，直接补记账本，不重复执行");
                return new Outcome(key.value(), key.businessKey(), "RECONCILED", false,
                        rec.extId(), yuan(amountCents),
                        "半提交恢复：对账查到外部已成功，补记 DONE", Ledger.Status.DONE.name(), stages);
            }
            addStage(stages, t0, "RECONCILED", "对账未命中",
                    "外部没有该记录，说明上次确实没成功，允许重做");
        }

        try {
            return guard.runExclusive(key.value(), () -> {
                // 双重检查：排队期间别的请求可能已经把这件事做完了
                Ledger.Entry again = ledger.get(key.value());
                if (again != null && Ledger.Status.DONE.name().equals(again.status())) {
                    addStage(stages, t0, "LEDGER_LOOKUP", "复查账本", "排队期间已被其它请求完成");
                    return new Outcome(key.value(), key.businessKey(), "CACHED", false,
                            again.result(), yuan(amountCents), "并发下的重复请求被账本拦下",
                            again.status(), stages);
                }

                ledger.begin(key.value(), key.businessKey(), key.contentHash());
                addStage(stages, t0, "LEDGER_BEGIN", "记 RUNNING", "先落 RUNNING 再碰外部系统");

                ExternalRecord rec = external.create(key.businessKey(), key.contentHash(), amountCents);
                addStage(stages, t0, "EXECUTED", "执行外部动作",
                        "外部记录 " + rec.extId() + "（联合主键去重）");

                if (crashAfterExternal) {
                    throw new CrashSimulatedException(
                            "模拟强杀：外部已建单 " + rec.extId() + "，账本仍停在 RUNNING", rec.extId());
                }

                ledger.done(key.value(), rec.extId());
                addStage(stages, t0, "LEDGER_COMMITTED", "落账 DONE", "结果 " + rec.extId() + " 已持久化");
                return new Outcome(key.value(), key.businessKey(), "EXECUTED", true,
                        rec.extId(), yuan(amountCents), "首次执行成功并落账", Ledger.Status.DONE.name(), stages);
            });
        } catch (CrashSimulatedException e) {
            return new Outcome(key.value(), key.businessKey(), "CRASHED", true,
                    e.extId(), yuan(amountCents), e.getMessage(),
                    Ledger.Status.RUNNING.name(), stages);
        }
    }

    private static void addStage(List<Stage> stages, long t0, String name, String label, String note) {
        stages.add(new Stage(name, label, System.currentTimeMillis() - t0, note));
    }

    private static String describeLedger(Ledger.Entry e) {
        if (e == null) {
            return "无历史，可安全执行";
        }
        return "已有记录，状态 " + e.status() + (e.result() == null ? "" : "，结果 " + e.result());
    }

    public static String yuan(long cents) {
        return String.format("%.2f", cents / 100.0);
    }
}
