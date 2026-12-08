package com.myzhgjb.idempotent.external;

/**
 * 外部系统里的一条记录（模拟 ERP 的应付单）。
 *
 * <p>外部系统按 (businessKey, contentHash) 联合主键去重：
 * 同样的入参重复调用不会产生第二条记录。</p>
 */
public record ExternalRecord(
        String extId,
        String businessKey,
        String contentHash,
        long amountCents,
        String createdAt) {

    public String amountYuan() {
        return String.format("%.2f", amountCents / 100.0);
    }
}
