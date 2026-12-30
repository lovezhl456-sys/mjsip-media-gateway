package com.remond.speechgateway.provider.atd;

/** 只记录本轮已处理的近端静音和定稿前的相同转写。输入时钟跳跃、弱起音或判轮分歧都不补票。 */
final class EndEvidence {
    private static final long TICK=320;
    private long quietFrom=-1, through=-1, stableFrom=-1, due=-1;
    private int silentTicks,windows;
    private long newest=-1;
    private boolean verified;

    void clear() {
        quietFrom=through=stableFrom=due=-1;
        silentTicks=windows=0;
        newest=-1;
        verified=false;
    }

    void frame(long at,double level,boolean rising) {
        if (rising || !(level>=0 && level<56)) {
            quietFrom=through=due=-1;
            return;
        }
        if (at!=through+20) {
            quietFrom=at-20;
            due=-1;
        }
        through=at;
    }

    void partial(long covered,long speech,boolean same,boolean guarded) {
        if (guarded || covered<speech) {
            stableFrom=newest=-1;
            windows=0;
        } else if (!same || stableFrom<0) {
            stableFrom=newest=covered;
            windows=1;
        } else if (covered>newest) {
            newest=covered;
            windows++;
        }
    }

    // 判轮回调落后于近端输入。包括既有的当拍确认在内，不能忽略两者之间出现的微弱续声。
    boolean quietAtEnd(long end,long speech,long input) {
        return quietFrom>=speech && through==input && through>=end && through-end<TICK
                && end-quietFrom>=2*TICK && (quietFrom==speech || stableFrom>=quietFrom);
    }

    // 发言权确认时可能已过常规复核窗口。不得补拍，只能用两份已覆盖末声的主稿和当前连续静音。
    boolean stableAfterSpeech(long speech,long covered,long input) {
        return windows>=2 && newest==covered && covered>stableFrom && covered<=input
                && stableFrom>=quietFrom && quietFrom>=speech && through==input
                && input-quietFrom>=TICK && input-speech<=3*TICK;
    }

    // 仅恢复日常追问已有的确认时刻。关轮前已完整听过五拍，仍需关轮后首个真实静音投票。
    boolean longPause(long terminal,long tick,long speech,long input) {
        return tick==terminal+TICK && quietAtEnd(tick,speech,input) && terminal-quietFrom>=5*TICK;
    }

    void begin(long end,long speech,long eager,long covered,long input,boolean low,boolean silentAfterEager) {
        due=-1;
        verified=false;
        if (!quietAtEnd(end,speech,input)
                || stableFrom<speech || covered<eager || eager-speech<TICK/2 || end-eager<TICK) return;
        if (low) {
            // 默认等关轮后两次实际静音票。至少三份稳定增量覆盖完整尾音时才可用
            // 第二拍本机实收静音加三帧起声保护，省去判轮回调落后。发生分歧仍保留第三拍。
            if (end-quietFrom<3*TICK || !silentAfterEager || end-eager<2*TICK || covered-stableFrom<TICK) return;
            verified=windows>=3 && newest==covered && covered-stableFrom>=TICK && stableFrom>=quietFrom;
            due=end+2*TICK;
            silentTicks=2;
        } else {
            // 关轮时仅缺少部分静音证据。逐帧听满三拍，无需等下一次 ATD 回调。
            if (end-speech>=5*TICK/2 || covered-stableFrom<TICK/2) return;
            due=quietFrom+3*TICK;
            silentTicks=0;
        }
    }

    void tick(String token) {
        if (due<0) return;
        if (!"silent".equals(token)) due=-1;
        else if (silentTicks>0) silentTicks--;
    }

    boolean pending() { return due>=0; }

    boolean ready(long input) {
        if (due<0 || through!=input || through<due || through-due>=TICK) return false;
        return silentTicks==0 || verified && silentTicks==1 && through-due>=60;
    }
}
