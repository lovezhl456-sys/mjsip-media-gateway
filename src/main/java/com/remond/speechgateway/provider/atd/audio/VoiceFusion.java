package com.remond.speechgateway.provider.atd.audio;

import java.util.Map;

/** 只融合声学证据，不直接决定打断。幅度均为未施加 AGC 的 PCM16 平均绝对值。 */
public final class VoiceFusion {
    private double floor=8;
    private int noiseRun,voiceTail;
    private boolean web,eligible;
    private int probability;
    private volatile long frames,weak,blocked,excluded;
    private volatile int threshold=115,noise=8;

    public void input(boolean original,boolean webActive,int tinyPermille) {
        eligible=original;
        web=webActive;
        probability=tinyPermille;
    }

    public boolean voiced(double level,double crossings) {
        if(!eligible) {
            noiseRun=0;
            voiceTail=0;
            excluded++;
            return false;
        }
        // 未积满模型窗口或检测库回退时，不提高原有能量门槛。
        if(probability<0) {
            noiseRun=0;
            threshold=115;
            return level>=115;
        }
        frames++;
        // 宽谱噪声刚接入时 WebRTC 可能短暂保持阳性。用低语音概率和高过零率识别这一段，
        // 不等待噪声底慢慢爬到输入幅度。语音概率恢复时立即解除，不吞掉随后的起声。
        if(web && probability>=500) voiceTail=4;
        else if(voiceTail>0) voiceTail--;
        boolean broadband=voiceTail==0 && crossings>=.18 && probability<200;
        boolean background=(!web || broadband) && probability<200;
        if(background) {
            noiseRun=Math.min(50,noiseRun+1);
            // 低概率且无语音支撑或呈宽谱特征才更新底噪。
            if(noiseRun>=4) {
                double speed=level<floor?.20:.05;
                floor+=speed*(Math.min(level,2048)-floor);
                noise=(int)Math.round(floor);
            }
        } else noiseRun=0;
        boolean supported=web && probability>=500;
        threshold=supported ? Math.clamp(Math.round(1.45*floor+5),12,115):115;
        // 可靠人声后的短尾音不按噪声丢弃，强噪声也不能仅凭幅度触发连续起声。
        if(broadband && level>=115) {
            blocked++;
            return false;
        }
        if(level<threshold) return false;
        if(level<115) weak++;
        return true;
    }

    public void snapshot(Map<String,Long> data) {
        data.put("fusionFrames",frames);
        data.put("weakSupported",weak);
        data.put("noiseRejected",blocked);
        data.put("fusionExcluded",excluded);
        data.put("noiseFloor",(long)noise);
        data.put("nearThreshold",(long)threshold);
    }
}
