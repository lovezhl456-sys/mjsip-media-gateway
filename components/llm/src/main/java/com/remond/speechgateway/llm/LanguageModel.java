package com.remond.speechgateway.llm;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** 可替换的文本生成接口。不感知电话、判轮、存储和策略。调用者负责调度及计费。 */
public interface LanguageModel extends AutoCloseable {
    record Tokens(long input, long output, long cached, long cacheWrites) {
        public Tokens(long input, long output) { this(input,output,0,0); }
        public Tokens {
            if (input < 0 || output < 0 || cached < 0 || cacheWrites < 0 || cached > input - cacheWrites)
                throw new IllegalArgumentException("invalid token counts");
        }
    }

    enum Finish { STOP, LENGTH }

    /** 同一 JVM 的单调时钟。无法核对底层连接时省略复用结论。 */
    record TransportTiming(long submittedNanos, Boolean reused, Boolean upstreamReused) {
        public TransportTiming(long submittedNanos, Boolean reused) { this(submittedNanos,reused,null); }
    }

    interface Call {
        /** 未执行前可按此保守值预占一次请求的输入费用。 */
        long inputBound();
        Finish execute(Consumer<String> onText) throws IOException;
        void cancel();
        boolean mayHaveSent();
        /** 缺少可信用量时返回 null，包括已经发送后取消的调用。 */
        Tokens tokens();
        default TransportTiming transportTiming() { return null; }
    }

    Call prepare(List<Map<String,String>> messages) throws IOException;
    /** 默认关闭。仅在已授权的诊断会话中、首次预连接或生成前启用数值观测。 */
    default void enableTiming() {}
    /** 仅准备空连接，不发送鉴权头、提示词或其他应用请求。 */
    default void warm() throws IOException {}
    @Override void close();
}
