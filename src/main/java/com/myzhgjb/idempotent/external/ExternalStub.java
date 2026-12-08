package com.myzhgjb.idempotent.external;

import com.myzhgjb.idempotent.key.IdempotencyKey;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 模拟外部服务（ERP / 支付网关）。
 *
 * <p>它自己也有一层去重：按 (businessKey, contentHash) 联合主键插入，
 * 已存在就返回旧记录并计一次"重复请求"。这层去重是最后一道保险——
 * 即使幂等账本丢了，重复调用也不会真的建出第二张应付单。</p>
 */
@Component
public class ExternalStub {

    private final Map<String, ExternalRecord> records = new ConcurrentHashMap<>();
    /** 真正产生外部副作用的次数 */
    private final AtomicInteger realExecutions = new AtomicInteger();
    /** 命中外部去重、没有新建记录的次数 */
    private final AtomicInteger duplicateAttempts = new AtomicInteger();

    private static String composite(String businessKey, String contentHash) {
        return businessKey + "@" + contentHash;
    }

    public ExternalRecord create(String businessKey, String contentHash, long amountCents) {
        String id = composite(businessKey, contentHash);
        ExternalRecord existing = records.get(id);
        if (existing != null) {
            duplicateAttempts.incrementAndGet();
            return existing;
        }
        String extId = "EXT-" + IdempotencyKey.sha256(id).substring(0, 8).toUpperCase();
        ExternalRecord created = new ExternalRecord(extId, businessKey, contentHash, amountCents,
                Instant.now().toString());
        ExternalRecord raced = records.putIfAbsent(id, created);
        if (raced != null) {
            duplicateAttempts.incrementAndGet();
            return raced;
        }
        realExecutions.incrementAndGet();
        return created;
    }

    public Optional<ExternalRecord> find(String businessKey, String contentHash) {
        return Optional.ofNullable(records.get(composite(businessKey, contentHash)));
    }

    public int recordCount() {
        return records.size();
    }

    public int realExecutions() {
        return realExecutions.get();
    }

    public int duplicateAttempts() {
        return duplicateAttempts.get();
    }

    public List<Map<String, Object>> list() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (ExternalRecord r : records.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("extId", r.extId());
            m.put("businessKey", r.businessKey());
            m.put("amountYuan", r.amountYuan());
            m.put("createdAt", r.createdAt());
            list.add(m);
        }
        return list;
    }

    public void reset() {
        records.clear();
        realExecutions.set(0);
        duplicateAttempts.set(0);
    }
}
