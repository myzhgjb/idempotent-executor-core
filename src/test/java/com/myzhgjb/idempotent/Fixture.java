package com.myzhgjb.idempotent;

import com.myzhgjb.idempotent.concurrency.ConcurrentGuard;
import com.myzhgjb.idempotent.engine.ExecutionService;
import com.myzhgjb.idempotent.executor.IdempotentExecutor;
import com.myzhgjb.idempotent.external.ExternalStub;
import com.myzhgjb.idempotent.external.ReconcileQuery;
import com.myzhgjb.idempotent.ledger.Ledger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.UUID;

/**
 * 测试夹具：手工装配组件，不启动 Spring 容器。
 */
public class Fixture {

    public final String dataDir;
    public final Ledger ledger;
    public final ExternalStub external;
    public final ReconcileQuery reconcile;
    public final ConcurrentGuard guard;
    public final IdempotentExecutor executor;
    public final ExecutionService service;

    public Fixture() {
        this.dataDir = "target/test-data/" + UUID.randomUUID();
        this.ledger = new Ledger(dataDir);
        this.external = new ExternalStub();
        this.reconcile = new ReconcileQuery(external);
        this.guard = new ConcurrentGuard();
        this.executor = new IdempotentExecutor(ledger, external, reconcile, guard);
        this.service = new ExecutionService(executor, external, ledger, reconcile, guard);
    }

    public void cleanup() {
        try {
            Path path = Path.of(dataDir);
            if (Files.exists(path)) {
                try (var walk = Files.walk(path)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (Exception ignore) {
                        }
                    });
                }
            }
        } catch (Exception ignore) {
        }
    }
}
