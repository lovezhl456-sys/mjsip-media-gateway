package com.remond.speechgateway.provider.atd.ack;

/** 承接语与正式回答各自结算。仅跟踪短语已投递的帧，在通话串行队列中使用。 */
public final class CuePlayback {
    private int inFlight;
    private boolean started, withdrawn, tailSent, finished, sent, voiced;
    public boolean playing() { return started && !finished; }

    public void offer(boolean last) {
        if (withdrawn || tailSent) throw new IllegalStateException("短语已结束");
        started=true;
        inFlight++;
        tailSent=last;
    }

    /** 用户重新开口时仅舍弃未发的提示，不撤销正式回答，由话轮引擎决定是否让话。 */
    public boolean withdraw() {
        if (!playing() || withdrawn || tailSent) return false;
        withdrawn=true;
        return true;
    }

    /** 只消耗紧接在途声音的下一帧，20 ms 内衰减至零。短语素材保持原样。 */
    public byte[] fade(byte[] pcm) {
        if (!draining() || inFlight==0 || tailSent) return null;
        if (pcm.length!=960) throw new IllegalArgumentException("提示帧长度错误");
        byte[] end=new byte[pcm.length];
        for (int i=0;i<end.length;i+=2) {
            double t=(double)i/(end.length-2);
            int sample=(short)((pcm[i]&255)|(pcm[i+1]<<8));
            int value=(int)Math.round(sample*(1-t)*(1-t)*(1+2*t));
            end[i]=(byte)value;
            end[i+1]=(byte)(value>>8);
        }
        inFlight++;
        tailSent=true;
        return end;
    }

    public boolean draining() { return withdrawn && playing(); }

    public boolean sent() { return sent; }
    public boolean voiced() { return voiced; }

    // 预置素材留有自然起音。开头的静音回执可计入发送，但不能证明已经开口。
    public void receipt(byte[] pcm) {
        if (inFlight<=0) throw new IllegalStateException("短语回执不匹配");
        inFlight--;
        sent=true;
        if (voiced) return;
        for (int i=0;i+1<pcm.length;i+=2) {
            if (CueLibrary.voicedAt(pcm,i)) {
                voiced=true;
                return;
            }
        }
    }

    public boolean finish() {
        if (playing() && inFlight==0 && (tailSent || withdrawn)) {
            finished=true;
            return true;
        }
        return false;
    }
}
