package com.remond.speechgateway.provider.atd;

/**
 * 双路启动时，已经核对身份的检测器可能仍在处理首段。
 * 本地识别照常推进，不等检测结果。已过时的拍只校验协议，不回放业务事件。
 */
final class DetectorProgress {
    enum Step { CONTINUE, WARMING, DETACH }
    private static final long MAX_LAG_MS=1280;
    private static final long STARTUP_MS=3200;
    private static final long CURRENT_MS=640;
    private boolean warming;

    boolean warming() { return warming; }

    Step frame(long now,long through,boolean ready) {
        if (warming) return now>STARTUP_MS ? Step.DETACH : Step.CONTINUE;
        if (now-through<=MAX_LAG_MS) return Step.CONTINUE;
        // 未完成协议握手没有发送权限。正常推理开始后的断流也不重新享受启动余量。
        if (!ready || through!=0 || now>STARTUP_MS) return Step.DETACH;
        warming=true;
        return Step.WARMING;
    }

    boolean recent(long now,long through) {
        if (!warming) return true;
        if (now-through>CURRENT_MS) return false;
        warming=false;
        return true;
    }
}
