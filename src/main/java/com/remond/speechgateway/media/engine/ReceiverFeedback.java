package com.remond.speechgateway.media.engine;

/** 只采纳对端报告本 SSRC 的丢包率。无新报告时回到保守初始值，不把本端欠载反馈给本端编码器。 */
final class ReceiverFeedback {
    private volatile int level;
    private volatile long last;
    private double average;
    private int reports, permille = -1;

    synchronized void reset() {
        level=reports=0;
        last=0;
        average=0;
        permille=-1;
    }

    synchronized void observe(int fraction, long now) {
        if (fraction<0 || fraction>255) return;
        double value=fraction*100.0/256.0;
        long dt=now-last;
        average=reports==0 || dt>30_000_000_000L ? value :
                average+(value-average)*(1-Math.exp(-Math.max(0,dt)/10_000_000_000.0));
        permille = (int)Math.round(value * 10);
        reports++;
        int next=0;
        for (int step:new int[]{1,5,10,20}) {
            double margin=step>=10 ? 1:step*.1;
            if (average>=step+(level>=step?-margin:margin)) next=step;
        }
        level=next;
        last=now;
    }

    int estimate(long now) { return now-last>30_000_000_000L ? 0:level; }
    synchronized void snapshot(java.util.Map<String,Long> metrics, long now) {
        long elapsed = Math.max(0, now - last);
        metrics.put("rtcpReports", (long)reports);
        metrics.put("reportAgeMs", reports == 0 ? -1L : elapsed / 1_000_000L);
        metrics.put("reportedLossPermille", (long)permille);
        metrics.put("remoteLossPct", (long)estimate(now));
    }
}
