package com.myzhgjb.idempotent.external;

import com.myzhgjb.idempotent.key.IdempotencyKey;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 对账查询：崩溃后唯一的"真相来源"。
 *
 * <p>账本里是 RUNNING，说明"执行过、但没确认结果"。这时候不能猜，
 * 必须去外部系统按同一个幂等键查一次：查到了就认账，查不到才允许重做。</p>
 */
@Component
public class ReconcileQuery {

    private final ExternalStub stub;
    private final AtomicInteger queries = new AtomicInteger();

    public ReconcileQuery(ExternalStub stub) {
        this.stub = stub;
    }

    public Optional<ExternalRecord> find(IdempotencyKey key) {
        queries.incrementAndGet();
        return stub.find(key.businessKey(), key.contentHash());
    }

    public int queryCount() {
        return queries.get();
    }

    public void reset() {
        queries.set(0);
    }
}
