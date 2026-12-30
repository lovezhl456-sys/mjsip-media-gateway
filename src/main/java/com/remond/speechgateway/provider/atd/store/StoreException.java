package com.remond.speechgateway.provider.atd.store;

/** 只对外暴露故障分类，避免把数据库配置、连接串或输入值写入日志。 */
public final class StoreException extends IllegalStateException {
    private static final long serialVersionUID = 1L;
    public enum Reason {
        CONFIGURATION, DISABLED, STALE_PROFILE, BUDGET, CALL_LIMIT, DUPLICATE_REQUEST,
        RESERVATION_MISMATCH, SETTLEMENT_CONFLICT, DATABASE
    }

    private final Reason reason;

    public StoreException(Reason reason) {
        super("ATD store " + reason.name());
        this.reason = reason;
    }

    public Reason reason() { return reason; }
}
