package com.remond.speechgateway.media.dsp;

import java.util.Map;

/**
 * 单通、单写者。使用已经收到发送回执的 8 kHz PCM，在 600 ms 内搜索任意样本偏移。
 * 先稀疏相关找峰，再用整帧估计一至两条回声路径。跟踪期间只搜索峰的邻域。
 */
public final class EchoAligner {
    private static final int STEP=160, MAX_DELAY=4800, HISTORY=MAX_DELAY+STEP;
    private final short[] sent=new short[HISTORY];
    private final int[] work=new int[STEP];
    private int frames,quiet,misses,added;
    private long previousSend;
    private long observedAt=Long.MIN_VALUE;
    private long at=Long.MIN_VALUE, lastScan=-100, tick;
    private Fit path;
    private int confidence;
    private boolean near;
    private volatile long used, secondary, changed, protectedFrames, drift, scans;
    private volatile int lastDelay=-1, lastOther=-1, suppression=-1;

    // lag 从最后一帧参考的起点向过去计。r2 为输入中可被这一组参考解释的能量比例。
    private record Fit(int lag,int other,double first,double second,double r2) {
        boolean closeTo(Fit b) {
            return b!=null && Math.abs(lag-b.lag)<=3 &&
                    (other==b.other || other>=0 && b.other>=0 && Math.abs(other-b.other)<=3);
        }
    }

    public void reference(short[] pcm,long now) {
        reference(pcm,now,now*1_000_000L);
    }

    public void reference(short[] pcm,long now,long sentNs) {
        if(pcm.length!=STEP) return;
        // now 由上行推进。两侧时钟错开时，相邻回执可能落入同一个上行帧。
        // 连续性应以实际下行回执的时钟为准，不跨越明显的停发或上行断点。
        long delta=sentNs-previousSend;
        if(frames>0 && (delta<10_000_000L || delta>30_000_000L || now<at || now-at>40)) clear();
        previousSend=sentNs;
        added=Math.min(HISTORY/STEP+1,added+1);
        int retained=Math.min(frames*STEP,MAX_DELAY);
        System.arraycopy(sent,HISTORY-retained,sent,HISTORY-retained-STEP,retained);
        System.arraycopy(pcm,0,sent,MAX_DELAY,STEP);
        frames=Math.min(HISTORY/STEP,frames+1);
        at=now;
    }

    private void clear() {
        frames=confidence=misses=quiet=added=0;
        observedAt=Long.MIN_VALUE;
        path=null;
        lastDelay=lastOther=-1;
        lastScan=tick-8;
    }

    public boolean nearPresent() {return near;}

    public void snapshot(Map<String,Long> data) {
        data.put("echoAligned",used);
        data.put("echoSecondary",secondary);
        data.put("echoTrackedChanges",changed);
        data.put("echoDriftSamples",drift);
        data.put("echoProtected",protectedFrames);
        data.put("echoSearches",scans);
        data.put("echoDelaySamples",(long)lastDelay);
        data.put("echoOtherSamples",(long)lastOther);
        data.put("echoReductionTenthsDb",(long)suppression);
    }

    private Fit fit(short[] in,double energy,int lag,int other) {
        int a=MAX_DELAY-lag, b=MAX_DELAY-other;
        long aa=0,ab=0,bb=0,ax=0,bx=0;
        for(int i=0;i<STEP;i++) {
            long s=sent[a+i],x=in[i];
            aa+=s*s;
            ax+=s*x;
            if(other>=0) {
                long y=sent[b+i];
                bb+=y*y;
                ab+=s*y;
                bx+=y*x;
            }
        }
        if(aa<STEP*25*25) return null;
        double scale=(double)ax/aa, echo=0;
        if(other>=0) {
            double det=(double)aa*bb-(double)ab*ab;
            if(bb<STEP*25*25 || det<=.12*aa*bb) return null;
            scale=((double)ax*bb-(double)bx*ab)/det;
            echo=((double)bx*aa-(double)ax*ab)/det;
        }
        if(Math.abs(scale)>.80 || Math.abs(echo)>.80 || Math.abs(scale)+Math.abs(echo)>1.05)
            return null;
        double score=(ax*scale+bx*echo)/energy;
        if(other>=0 && other<lag) return new Fit(other,lag,echo,scale,score);
        return new Fit(lag,other,scale,echo,score);
    }

    // 对每个可能的采样延迟取分散的 32 个样本，避免步长跨过宽带噪声的窄相关峰。
    private int locate(int max,int avoid) {
        double best=.30;
        int found=-1;
        long power=0;
        int start=(int)(tick%5);
        for(int i=start;i<STEP;i+=5) power+=(long)work[i]*work[i];
        if(power<32*20*20) return -1;
        for(int lag=0;lag<=max;lag++) {
            if(avoid>=0 && Math.abs(lag-avoid)<5) continue;
            long dot=0,norm=0;
            int pos=MAX_DELAY-lag;
            for(int i=start;i<STEP;i+=5) {
                long ref=sent[pos+i];
                dot+=ref*work[i];
                norm+=ref*ref;
            }
            if(norm<power || (double)dot*dot<=best*power*norm) continue;
            best=(double)dot*dot/(power*(double)norm);
            found=lag;
        }
        return found;
    }

    private Fit refine(short[] in,double energy,int center,int delta,int max,Fit best) {
        if(center<0) return best;
        for(int k=-3;k<=3;k++) {
            int lag=center+k;
            if(lag<0 || lag>max || delta>0 && lag+delta>max) continue;
            Fit f=fit(in,energy,lag,delta>0 ? lag+delta:-1);
            if(f!=null && (best==null || f.r2>best.r2)) best=f;
        }
        return best;
    }

    private Fit search(short[] in,double energy,int max) {
        Fit best=null;
        if(path!=null) {
            int offset=path.other<0?-1:path.other-path.lag;
            best=refine(in,energy,path.lag,offset,max,null);
            if(best!=null && best.r2>.965) return best;
        }
        if(tick-lastScan<(confidence>=3?6:2)) return best;
        lastScan=tick;
        scans++;
        for(int i=0;i<STEP;i++) work[i]=in[i];
        int main=locate(max,-1);
        Fit one=refine(in,energy,main,-1,max,null);
        if(one==null) return best;
        if(best==null || one.r2>best.r2) best=one;
        if(one.r2<.45 || one.r2>.981) return best;
        for(int i=0;i<STEP;i++)
            work[i]=in[i]-(int)Math.round(one.first*sent[MAX_DELAY-one.lag+i]);
        int tail=locate(max,one.lag);
        if(tail<0) return best;
        for(int b=Math.max(0,tail-2);b<=Math.min(max,tail+2);b++) {
            Fit two=fit(in,energy,one.lag,b);
            if(two!=null && two.r2>Math.max(best.r2,one.r2+.015)
                    && Math.min(Math.abs(two.first),Math.abs(two.second))>.015) best=two;
        }
        return best;
    }

    private double predicted(Fit f,int i) {
        return f.first*sent[MAX_DELAY-f.lag+i]+(f.other<0 ? 0:f.second*sent[MAX_DELAY-f.other+i]);
    }

    /** 在已锁定路径上寻找帧内发生的一次 ±1 样本漂移。分段点两侧都要有足够观测。 */
    private int slip(short[] in,Fit f,int max,double residual) {
        if(residual<STEP*28*28) return 0;
        double improvement=residual*.45;
        int cut=0;
        for(int dir:new int[]{-1,1}) {
            if(f.lag-dir<0 || (f.other>=0?f.other:f.lag)-dir>max) continue;
            double saved=0;
            for(int i=STEP-1;i>=8;i--) {
                double before=in[i]-predicted(f,i);
                double after=in[i]-predicted(f,i+dir);
                saved+=before*before-after*after;
                if(i<=STEP-8 && saved>improvement) {
                    improvement=saved;
                    cut=dir*i;
                }
            }
        }
        return cut;
    }

    private void learn(Fit best,boolean consistent) {
        if(consistent) {
            int delta=best.lag-path.lag;
            if(delta!=0) {changed++;drift+=delta;}
            double weight=confidence>=3?.15:.45;
            path=new Fit(best.lag,best.other,path.first+(best.first-path.first)*weight,
                    path.second+(best.second-path.second)*weight,best.r2);
        } else {
            path=best;
            confidence=0;
        }
        confidence=Math.min(12,confidence+1);
        misses=0;
    }

    /** 只返回有足够独立证据的残差。双讲时使用上次确认的增益，不把说话人训练到回声路径里。 */
    public byte[] subtract(short[] in,double energy,long now,boolean continuousNear) {
        near=false;
        if(observedAt!=Long.MIN_VALUE && (now<observedAt || now-at>600)) clear();
        // 参考窗随发包前移，近端随上行前移。两者进度之差是坐标变化，不是声学路径漂移。
        // 最后一帧发出后仍可继续命中留在房间里的回声。
        if(path!=null) {
            long offset=(long)added*STEP-(now-observedAt)*8;
            if(path.lag+offset<0 || Math.max(path.lag,path.other)+offset>MAX_DELAY) {
                path=null;
                confidence=0;
                lastScan=tick-8;
            } else if(offset!=0) path=new Fit(path.lag+(int)offset,
                    path.other<0?-1:path.other+(int)offset,path.first,path.second,path.r2);
        }
        added=0;
        observedAt=now;
        tick++;
        if(frames<2 || now<at || now-at>600 || in.length!=STEP) return null;
        if(energy<STEP*25*25) {quiet++;return null;}
        if(quiet>30) confidence=0;
        quiet=0;
        int max=Math.min((frames-1)*STEP,(int)(600-Math.max(0,now-at-20))*8);
        Fit best=search(in,energy,max);
        boolean locked=path!=null && confidence>=2;
        boolean same=best!=null && best.closeTo(path);
        boolean clear=best!=null && best.r2>=.978 && (!continuousNear || best.other<0 && best.r2>.995 || same);
        Fit use;
        // 反射支路短时静音时，单路径可能也能完全解释这一帧。保留双路径，
        // 避免每次词间停顿都丢失第二个延迟。两路均恢复时重新校验。
        boolean oneOfTwo=locked && path.other>=0 && best!=null && best.other<0 &&
                (Math.abs(best.lag-path.lag)<=2 || Math.abs(best.lag-path.other)<=2);
        if(clear && !oneOfTwo && (!locked || !same || best.r2>.996)) {
            learn(best,same);
            use=best;
        } else if(locked && path.lag<=max && path.other<=max) {
            use=same && best.r2>.45 ? new Fit(best.lag,best.other,path.first,path.second,best.r2):path;
        } else {
            if(best!=null && best.r2>.89 && !continuousNear) learn(best,same);
            return null;
        }
        double residual=0;
        for(int i=0;i<STEP;i++) {
            double x=in[i]-predicted(use,i);
            residual+=x*x;
        }
        int cut=locked && !clear ? slip(in,use,max,residual):0;
        if(cut!=0) residual=0;
        for(int i=0;i<STEP;i++) {
            int shift=cut!=0 && i>=Math.abs(cut)?Integer.signum(cut):0;
            double value=in[i]-predicted(use,i+shift);
            if(cut!=0) residual+=value*value;
            work[i]=(int)Math.round(value);
        }
        if(residual>energy*.85) {
            near=true;
            if(++misses>=15) {confidence=0;path=null;lastDelay=lastOther=-1;lastScan=tick-8;}
            return null;
        }
        near=residual>Math.max(STEP*32*32,energy*.006);
        if(near) {
            protectedFrames++;
            // 长时间都无法再收到纯回声时，放弃旧估计，避免用过时的系数吞掉新的人声。
            if(++misses>=40) {confidence=0;path=null;lastDelay=lastOther=-1;lastScan=tick-8;}
        }
        else {
            if(locked && !clear && same && cut==0 && best.r2>.988) learn(best,true);
            if(locked && cut!=0 && residual<energy*.03) {
                int delta=-Integer.signum(cut);
                path=new Fit(use.lag+delta,use.other<0?-1:use.other+delta,use.first,use.second,1);
                drift+=delta;
                changed++;
            }
            misses=0;
        }
        int tail=(int)Math.max(0,now-at-20)*8;
        lastDelay=use.lag+tail;
        lastOther=use.other<0?-1:use.other+tail;
        if(use.other>=0) secondary++;
        suppression=(int)Math.round(100*Math.log10(energy/Math.max(1,residual)));
        used++;
        byte[] data=new byte[2*STEP];
        if(residual<=STEP*28*28) return data;
        for(int i=0;i<STEP;i++) {
            int value=Math.clamp(work[i],-32768,32767);
            data[i*2]=(byte)value;
            data[i*2+1]=(byte)(value>>8);
        }
        return data;
    }
}
