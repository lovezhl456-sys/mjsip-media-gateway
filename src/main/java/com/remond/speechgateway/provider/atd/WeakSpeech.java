package com.remond.speechgateway.provider.atd;

/**
 * 只观察本通 16 kHz 上行和近期下行。弱音只打开短段识别，不授权模型回答。
 * 持续高频气流在衰减结束时可试让一次，只有随后的近端浊音才允许接管。
 */
final class WeakSpeech {
    enum Mode {
        OFF, OBSERVE, ACTIVE;
        static Mode local() {
            return switch (System.getenv().getOrDefault("MJSIP_ATD_WEAK","observe")) {
                case "active" -> ACTIVE;
                case "observe" -> OBSERVE;
                case "off" -> OFF;
                default -> throw new IllegalArgumentException("未知的弱音处理方式");
            };
        }
    }
    enum Step { NONE, WATCH, SOFT, HOLD, RESUME, CLAIM }

    private static final int HOLD_MS=220;
    private final Mode mode;
    private long since=-1, last, pause=-1, cooldown, continuedUntil;
    private int voiced, breaths, near, quiet;
    private double noise=3, peak;
    private boolean watching, soft, beganWithAir, eligible;

    WeakSpeech(Mode mode) { this.mode=mode; }
    boolean active() { return mode==Mode.ACTIVE; }
    boolean holding() { return active() && pause>=0; }
    long onset() { return since; }
    boolean canContinue(long now) { return soft && now<continuedUntil; }

    void clear() {
        since=pause=-1;
        voiced=breaths=near=quiet=0;
        peak=0;
        watching=soft=beganWithAir=eligible=false;
    }

    private Step release(long now) {
        clear();
        cooldown=now+360;
        return Step.RESUME;
    }

    Step feed(long now, double level, double crossings, boolean echo, boolean playing, boolean wide) {
        if (mode==Mode.OFF) return Step.NONE;
        if (pause>=0 && (!playing || echo || now-pause>=HOLD_MS)) return release(now);
        if ((!playing && !canContinue(now)) || echo || now<cooldown) {
            clear();
            if (!echo && level<45) updateNoise(level);
            return Step.NONE;
        }
        if (pause>=0) {
            // 留有极短的静音间隙。单次冲击、持续摩擦和远端回放均不足以确认。
            near = level>=Math.max(180,peak*3) && crossings<.24 ? near+1 : 0;
            if (near>=4) {
                clear();
                cooldown=now+360;
                return Step.CLAIM;
            }
            return Step.NONE;
        }
        if (since<0) {
            if (level>=115 || level<Math.max(13,noise*2.7)) {
                if (level<65) updateNoise(level);
                return Step.NONE;
            }
            since=now-20;
            last=now;
        }
        // 气流频带信息只用于宽带原音。电话弱音依靠真实窄带语音和识别提示。
        if (!soft && level>=115) {
            clear();
            return Step.NONE;
        }
        if (level>=Math.max(11,noise*1.8)) {
            last=now;
            if (!soft) peak=Math.max(peak,level);
            if (wide && crossings>.53 && level<115) breaths++;
            if (crossings>.006 && crossings<.36) {
                voiced++;
                if (soft) continuedUntil=now+420;
            } else if (!beganWithAir) voiced=Math.max(0,voiced-1);
        }
        if (!watching && (voiced>=3 || breaths>=8)) {
            watching=true;
            beganWithAir=breaths>=8;
            if (beganWithAir) return Step.WATCH;
        }
        if (watching && !beganWithAir && voiced>=3 && now==last && level<115) {
            soft=true;
            continuedUntil=now+420;
            return Step.SOFT;
        }
        if (beganWithAir) {
            // 连续气流需要有起伏和可见衰减。静音恢复后只短暂停送，未发帧原样保留。
            if (breaths>=10 && now-since>=320 && peak>noise*5 && level<peak*.55) eligible=true;
            quiet = level<Math.max(6,peak*.11) ? quiet+1 : 0;
            if (eligible && quiet>=5 && now-since<=1400) {
                pause=now;
                return Step.HOLD;
            }
        }
        if (now-last>=(beganWithAir?320:200) || (!soft && now-since>=1400)) clear();
        return Step.NONE;
    }

    private void updateNoise(double level) {
        noise=Math.max(2,noise+(level-noise)*(level<noise?.18:.035));
    }
}
