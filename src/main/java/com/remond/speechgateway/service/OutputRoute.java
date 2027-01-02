package com.remond.speechgateway.service;

import com.remond.speechgateway.domain.SessionState;

/** 纯状态判断。原服务（含外接 Agent）、提示、对端三者只允许当前持有人提交音频。 */
enum OutputRoute {
    ORIGINAL, PROMPT, BRIDGE, BLOCKED;

    static OutputRoute select(SessionState state, boolean ending, boolean muted, boolean redirected,
                              boolean localHold, boolean playing) {
        if (state != SessionState.ACTIVE || ending || muted) return BLOCKED;
        if (!redirected) return ORIGINAL;
        if (!localHold) return BRIDGE;
        return playing ? PROMPT : BLOCKED;
    }

    boolean accepts(OutputRoute source, long current, long offered) {
        return this != BLOCKED && this == source && current == offered;
    }
}
