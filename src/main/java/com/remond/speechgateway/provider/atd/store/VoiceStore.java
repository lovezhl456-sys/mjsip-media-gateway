package com.remond.speechgateway.provider.atd.store;

/** 每通加载一次配置快照。数据库调用必须在网络工作线程执行，不占用电话媒体线程。 */
public interface VoiceStore {
    ModelProfile load();
    Reservation reserve(ModelProfile profile, String callId, String requestId, long inputTokenUpperBound);
    void settle(Reservation reservation, Usage usage);
}
