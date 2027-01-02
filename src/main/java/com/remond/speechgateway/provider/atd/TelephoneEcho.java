package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.media.PcmResampler;
import com.remond.speechgateway.media.dsp.EchoAligner;
import java.util.Map;

/**
 * 每通独立的窄带回声参考。只比较已发出的 20 ms 电话帧，按实际下采样方式取参考。
 * 同一事件循环调用。延迟可跨包变化，不按“播放中”整段屏蔽上行。
 */
final class TelephoneEcho {
    private static final int SAMPLES=160;
    private static final int MAX_MS=600;
    private final Reference[] recent=new Reference[MAX_MS/20+1];
    private int next;
    private long lastInput=-1, candidateDelay=-1, candidateAt=-1;
    private short[] previous;
    private boolean pathKnown, near;
    private final EchoAligner aligner;
    private final com.remond.speechgateway.media.signal.FrameCost cost=new com.remond.speechgateway.media.signal.FrameCost();

    TelephoneEcho() {this(true);}
    TelephoneEcho(boolean precise) {aligner=precise?new EchoAligner():null;}

    boolean nearPresent() {return near;}
    void counters(Map<String,Long> values) {
        if(aligner!=null) aligner.snapshot(values);
        cost.snapshot(values,"echo");
    }

    // 近端元音延续时，单个截面也可能与扬声器的另一段元音高度相似。
    // 检验前 10 ms 及整个 20 ms 帧，要求两个半帧在同一周期下都延续。无需等待下一帧。
    private static boolean continuous(short[] local,short[] current) {
        int n=SAMPLES/2;
        for (int start=0;start<=SAMPLES-n;start++) {
            long difference=0,power=0;
            for (int i=0;i<n;i++) {
                long a=local[start+i],b=current[i];
                difference+=(a-b)*(a-b);
                power+=a*a+b*b;
            }
            // 第一半已用尽两半合计的残差预算时，可跳过后半段计算。
            if (power<=n*2*115*115 || difference*10>power)continue;
            long tailDifference=0,tailPower=0;
            for (int i=n;i<SAMPLES;i++) {
                int offset=start+i;
                long a=offset<SAMPLES ? local[offset] : current[offset-SAMPLES],b=current[i];
                tailDifference+=(a-b)*(a-b);
                tailPower+=a*a+b*b;
            }
            // 两段等权，较响的半段不能掩盖末尾新出现的回声。
            if (tailPower>0 && (double)difference/power+(double)tailDifference/tailPower<=.10)return true;
        }
        return false;
    }

    private record Reference(long at,short[] data,double energy) {}

    private static short[] decode(byte[] pcm) {
        short[] data=new short[SAMPLES];
        for (int i=0;i<SAMPLES;i++)data[i]=(short)((pcm[2*i]&255) | pcm[2*i+1]<<8);
        return data;
    }

    private static double dot(short[] a,short[] b) {
        long sum=0;
        for (int i=0;i<SAMPLES;i++)sum+=(long)a[i]*b[i];
        return sum;
    }

    void sent(byte[] pcm24,long now) {
        if (pcm24.length!=SAMPLES*6)return;
        reference(PcmResampler.convert(pcm24,24000,8000), now);
    }

    void reference(byte[] pcm8,long now) {
        reference(pcm8,now,now*1_000_000L);
    }

    void reference(byte[] pcm8,long now,long sentNs) {
        if (pcm8.length!=2*SAMPLES) return;
        short[] data=decode(pcm8);
        if(aligner!=null) aligner.reference(data,now,sentNs);
        recent[next]=new Reference(now,data,dot(data,data));
        next=(next+1)%recent.length;
    }

    byte[] filter(byte[] incoming,long now) {
        near=false;
        if (incoming.length!=2*SAMPLES || recent[0]==null)return incoming;
        long started=System.nanoTime();
        try {return project(incoming,now);}
        finally {cost.elapsed(System.nanoTime()-started);}
    }

    private byte[] project(byte[] incoming,long now) {
        short[] samples=decode(incoming);
        double energy=dot(samples,samples);
        short[] prior=now-lastInput==20 ? previous : null;
        lastInput=now;
        previous=pathKnown ? null : samples;
        if(aligner!=null) {
            byte[] exact=aligner.subtract(samples,energy,now,prior!=null && continuous(prior,samples));
            near=aligner.nearPresent();
            if(exact!=null) {
                pathKnown=true;
                previous=null;
                return exact;
            }
            if(near) return incoming;
        }
        if (energy<SAMPLES*25*25)return incoming;
        Reference best=null;
        double gain=0;
        // 仅对极相似、且已明显衰减的帧做投影。保留低相关的用户插话、同频近端和原始噪声。
        double matched=energy*.94;
        for (Reference ref:recent) {
            if (ref==null || now<ref.at || now-ref.at>MAX_MS || ref.energy<energy)continue;
            double cross=dot(samples,ref.data);
            double scale=cross/ref.energy;
            double projection=scale*cross;
            if (Math.abs(scale)<=.80 && projection>matched) {
                best=ref;
                gain=scale;
                matched=projection;
            }
        }
        if (best==null)return incoming;
        if (!pathKnown) {
            long delay=now-best.at;
            boolean repeated=candidateAt>=0 && now-candidateAt==20 && Math.abs(delay-candidateDelay)<=40;
            if (!repeated && prior!=null && matched<energy*.99 && continuous(prior,samples)) {
                candidateAt=now;
                candidateDelay=delay;
                return incoming;
            }
            // 清晰回声、吻合的相邻匹配或缺少近端延续证据时使用原有扣除，保持已建立的回声路径。
            pathKnown=true;
            previous=null;
        }
        byte[] result=new byte[2*SAMPLES];
        // 两次 G.711 量化会留下微弱噪声。混有可辨近端音时只扣去投影，不清除整帧。
        if (energy-matched<=SAMPLES*28*28)return result;
        near=aligner!=null && energy-matched>energy*.006;
        for (int i=0;i<SAMPLES;i++) {
            int v=(int)Math.round(samples[i]-gain*best.data[i]);
            int safe=Math.max(Short.MIN_VALUE,Math.min(Short.MAX_VALUE,v));
            result[2*i]=(byte)safe;
            result[2*i+1]=(byte)(safe>>8);
        }
        return result;
    }
}
