package com.remond.speechgateway.provider.atd.store;

/** 未发出释放预占；已经可能发出却缺用量时保留整笔预占。 */
public record Usage(State state, long inputTokens, long outputTokens, long cachedTokens, long cacheWrites) {
    public enum State { ACTUAL, UNKNOWN, UNSENT }

    public Usage(State state, long inputTokens, long outputTokens) {
        this(state,inputTokens,outputTokens,0,0);
    }

    public Usage {
        if (state == null || inputTokens < 0 || outputTokens < 0
                || cachedTokens < 0 || cacheWrites < 0 || cachedTokens > inputTokens - cacheWrites
                || inputTokens > Integer.MAX_VALUE || outputTokens > Integer.MAX_VALUE
                || (state != State.ACTUAL && (inputTokens != 0 || outputTokens != 0)))
            throw new IllegalArgumentException("Invalid ATD usage");
    }

    public static Usage actual(long inputTokens, long outputTokens) {
        return new Usage(State.ACTUAL, inputTokens, outputTokens);
    }

    public static Usage unknown() { return new Usage(State.UNKNOWN, 0, 0); }

    public static Usage unsent() { return new Usage(State.UNSENT, 0, 0); }
}
