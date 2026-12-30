package com.remond.speechgateway.provider.atd.control;

import java.util.Map;

/** 单通语音控制接口。旧协议的消息名只允许在兼容适配器里组装。 */
public interface VoiceChannel extends AutoCloseable {
    enum Action { PREPARE, COMMIT, START }

    record Settings(String instruction, String binding, double limit, boolean prefetch, boolean draftTts,
                    boolean shortAsr, boolean fast, boolean lowLatency, boolean shortFollowup,
                    boolean refresh, boolean retain, boolean recheck) {}

    void open(Settings settings);
    void input(byte[] pcm);
    void listen(long id, long from, boolean overlap, boolean weak);
    void resume(long id);
    default void endWindow(long id) {}
    void recognize(long id, long end, boolean terminal);
    void reply(Action action,long id,long generation,long at,Map<String,Object> context);
    /** 只用于在提示首帧前确认当前请求仍无文字。旧通道和未知状态均不发提示。 */
    default boolean awaitingText(long id,long generation) { return false; }
    /** 只有 Java 控制通道支持已编译的业务话术。 */
    default void prompt(long id, long generation, String text) { throw new UnsupportedOperationException(); }
    void synthesize(long id,String sentence);
    void cancel(long id,boolean draftOnly);
    /** 已提交回答的第一个有效声音回执，或没有发出声音便失败的结果。普通撤销不报告。 */
    default void delivery(long id,boolean audible) {}
    default void retire(long id) {}
    default void invalidate() {}
    @Override void close();
}
