package com.myzhgjb.idempotent.ledger;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 幂等账本：JSON 落盘，记录每个幂等键走到哪一步。
 *
 * <p>状态只有三种，但意义差别很大：</p>
 * <ul>
 *   <li>RUNNING：已经决定要执行，但结果未知（崩溃就卡在这里）；</li>
 *   <li>DONE：外部已确认成功，结果可直接复用；</li>
 *   <li>FAILED：明确失败，允许重试。</li>
 * </ul>
 * <p>账本必须落盘，否则重启后 RUNNING 变"没有"，重跑就会产生重复副作用。</p>
 */
@Component
public class Ledger {

    public enum Status { RUNNING, DONE, FAILED }

    public record Entry(String key, String businessKey, String contentHash, String status,
                        String result, String error, String createdAt, String updatedAt) {

        public Entry withStatus(Status next, String result, String error) {
            return new Entry(key, businessKey, contentHash, next.name(), result, error,
                    createdAt, Instant.now().toString());
        }

        public Map<String, Object> toView() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", key);
            m.put("businessKey", businessKey);
            m.put("contentHash", contentHash == null ? "" : contentHash.substring(0, 12) + "…");
            m.put("status", status);
            m.put("result", result);
            m.put("error", error);
            m.put("createdAt", createdAt);
            m.put("updatedAt", updatedAt);
            return m;
        }
    }

    private final Path ledgerPath;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();

    public Ledger(@Value("${agent.data-dir:./data}") String dataDir) {
        this.ledgerPath = Path.of(dataDir, "ledger", "ledger.json");
        load();
    }

    private void load() {
        try {
            Files.createDirectories(ledgerPath.getParent());
            if (!Files.exists(ledgerPath)) {
                return;
            }
            Map<String, Entry> loaded = mapper.readValue(ledgerPath.toFile(),
                    new TypeReference<LinkedHashMap<String, Entry>>() {
                    });
            entries.putAll(loaded);
        } catch (IOException e) {
            throw new IllegalStateException("幂等账本加载失败: " + e.getMessage(), e);
        }
    }

    public Entry begin(String key, String businessKey, String contentHash) {
        String now = Instant.now().toString();
        Entry entry = new Entry(key, businessKey, contentHash, Status.RUNNING.name(), null, null, now, now);
        entries.put(key, entry);
        persist();
        return entry;
    }

    public Entry done(String key, String result) {
        Entry entry = require(key).withStatus(Status.DONE, result, null);
        entries.put(key, entry);
        persist();
        return entry;
    }

    public Entry fail(String key, String error) {
        Entry entry = require(key).withStatus(Status.FAILED, null, error);
        entries.put(key, entry);
        persist();
        return entry;
    }

    public Entry get(String key) {
        return entries.get(key);
    }

    public boolean isDone(String key) {
        Entry e = entries.get(key);
        return e != null && Status.DONE.name().equals(e.status());
    }

    public Entry require(String key) {
        Entry e = entries.get(key);
        if (e == null) {
            throw new IllegalArgumentException("账本中不存在该幂等键: " + key);
        }
        return e;
    }

    public List<Entry> list() {
        List<Entry> list = new ArrayList<>(entries.values());
        list.sort(Comparator.comparing(Entry::updatedAt).reversed());
        return list;
    }

    public List<Map<String, Object>> viewList() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Entry e : list()) {
            list.add(e.toView());
        }
        return list;
    }

    public long countByStatus(Status status) {
        return entries.values().stream().filter(e -> status.name().equals(e.status())).count();
    }

    public int size() {
        return entries.size();
    }

    public void clear() {
        entries.clear();
        synchronized (writeLock) {
            try {
                Files.deleteIfExists(ledgerPath);
            } catch (IOException e) {
                throw new IllegalStateException("清空账本失败", e);
            }
        }
    }

    private void persist() {
        synchronized (writeLock) {
            try {
                Files.createDirectories(ledgerPath.getParent());
                mapper.writerWithDefaultPrettyPrinter().writeValue(ledgerPath.toFile(), entries);
            } catch (IOException e) {
                throw new IllegalStateException("幂等账本写入失败，已中止外部动作", e);
            }
        }
    }

    public Path getLedgerPath() {
        return ledgerPath;
    }
}
