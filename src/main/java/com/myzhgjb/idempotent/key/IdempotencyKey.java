package com.myzhgjb.idempotent.key;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 幂等键 = 业务键 + 内容摘要。
 *
 * <p>只用业务键不够：同一张发票改了金额再提交，属于"新的业务动作"，
 * 应该重新执行；如果只按业务键去重，这种变更会被误判为重复而吞掉。
 * 所以内容（金额、供应商等）必须参与哈希。</p>
 *
 * <p>{@code value} 取摘要前 24 位作为账本主键，{@code contentHash} 保留完整 64 位，
 * 方便对账时逐位比对。</p>
 */
public record IdempotencyKey(String businessKey, String contentHash, String value) {

    public static IdempotencyKey of(String businessKey, String content) {
        if (businessKey == null || businessKey.isBlank()) {
            throw new IllegalArgumentException("业务键不能为空");
        }
        String digest = sha256(businessKey + "|" + (content == null ? "" : content));
        return new IdempotencyKey(businessKey, digest, digest.substring(0, 24));
    }

    public static String sha256(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : bytes) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
