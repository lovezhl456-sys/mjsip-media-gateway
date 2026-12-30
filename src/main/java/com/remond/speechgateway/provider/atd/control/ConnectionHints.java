package com.remond.speechgateway.provider.atd.control;

import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** 只提示文字组件准备空连接。按本轮采样位置计时，不能发正文或延长旧票寿命。 */
final class ConnectionHints {
    private static final Pattern CHINESE=Pattern.compile("[一-鿿]{3}");
    private final BooleanSupplier warm;
    private final boolean early, refresh, retain, recheck;
    private long start, last=-1;
    private boolean sent, overlap, chinese, checked, waiting;
    private int hints;

    ConnectionHints(BooleanSupplier warm, boolean early, boolean refresh, boolean retain, boolean recheck) {
        this.warm=warm;
        this.early=early;
        this.refresh=refresh && early;
        this.retain=retain && this.refresh;
        this.recheck=recheck && this.retain;
    }
    void begin(long start, boolean overlap) {
        this.start=start;
        this.overlap=overlap;
        last=-1;
        hints=0;
        sent=chinese=checked=waiting=false;
    }
    void requested() { sent=true; waiting=false; }
    void resumed(long now) {
        if (sent) return;
        if (recheck && retained() && (waiting || last>=0 && now-last<2500)) return;
        waiting=checked=chinese=false;
        last=-1;
    }
    void partial(long through, String text) {
        if (sent || !early || hints>=2 || through-start<800 || !CHINESE.matcher(text).find()) return;
        chinese=true;
        if (last<0 || !retained() && through-last>=2500) hint(through,false);
    }
    void progress(long now, long lastVoice) {
        if (sent || last<0 && !waiting || !refresh || !chinese || hints>=3) return;
        if (waiting) { hint(now,false); return; }
        long age=now-last;
        if (recheck && retained() && hints==1 && age>=640 && age<1900 && now-lastVoice<=80) {
            hint(now,true);
        } else if (age>=(checked ? 2500 : 2820) && now-lastVoice<=40 &&
                (hints==1 || checked || now-start>=6000)) hint(now,false);
    }
    void eager(long through) {
        if (!sent && (last<0 || through-last>=(retained()?2500:2200))) hint(through,false);
    }
    private boolean retained() { return retain && chinese && overlap; }
    private void hint(long through,boolean same) {
        if (hints>=3) return;
        if (!warm.getAsBoolean()) { waiting=recheck && retained() && !same; return; }
        hints++;
        waiting=false;
        checked=same;
        if (!same) last=through;
    }
}
