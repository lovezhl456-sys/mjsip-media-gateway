package com.remond.speechgateway.media.engine;

import com.remond.speechgateway.media.signal.StreamingResampler;
import com.remond.speechgateway.media.signal.FrameCost;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.LongSupplier;
import org.restcomm.media.core.rtp.AudioPacketEngine;
import org.restcomm.media.core.rtp.RtpPacket;
import org.restcomm.media.core.spi.format.AudioFormat;
import org.restcomm.media.core.spi.format.FormatFactory;
import org.restcomm.media.core.spi.memory.Frame;
import org.restcomm.media.core.spi.memory.Memory;

/** 一条接收腿，一个按时间戳排序的有界队列。所有音频读取仍由 Media Core 每 20 ms 调度。 */
public final class PacketEngine implements AudioPacketEngine, AutoCloseable {
    private static final AudioFormat LINEAR = FormatFactory.createAudioFormat("LINEAR",8000,16,1);
    private static final int LIMIT=10, MAX_MISSES=3;
    private static final long NONE=Long.MIN_VALUE;
    private final TreeMap<Long,Arrival> pending=new TreeMap<>();
    private final PacketCodec codec;
    private final DelayTarget target;
    private final PlayoutClock clock=new PlayoutClock();
    // 只保留队列时间跨度内错过的后包。截止点取实际出队决策时刻，和到包使用同一单调时钟。
    private final LinkedHashMap<Long,Long> fecDeadlines=new LinkedHashMap<>();
    private long lastOpportunity=NONE;
    private long fecLeadNs,fecLagNs,fecMaxLateNs;
    private long noFollowing,followingLate,lateRedundant,lookaheadRaised;
    private final TimeScaler scaler;
    private final StreamingResampler down=new StreamingResampler();
    private final ReceiverFeedback feedback=new ReceiverFeedback();
    private final int ticks;
    private G711Framer g711;
    private long wireNewest=NONE,partialFrames,completedBeforeReset,lateBeforeReset;
    private int packetMs=20;
    private final long[] durations=new long[5];
    private final boolean adaptive;
    private final LongSupplier time;
    private long source=-1, former=-1, newest=NONE, next=NONE, lastArrival;
    private long received, played, duplicates, late, outOfOrder, overflows, invalid, failures;
    private long missing, empty, plc, silence, fecAttempts, resets, refills, stretchMs, shrinkMs;
    private long dwellTotal, dwellMax;
    private final FrameCost readCost=new FrameCost(),writeCost=new FrameCost();
    private long lastRead=NONE,playoutGap,slowTicks,fastTicks,arrivalDelay,slowArrivals;
    private long lastOnTime=NONE;
    private final long[] residence=new long[101];
    private int misses,depthMs,peakTarget,stable;
    private int lastSequence=-1;
    private int recoveryTicks,settleTicks;
    private boolean afterUnderflow;
    private boolean playing, paused, control, closed, resuming;
    private long discontinuity=NONE;
    private AudioOrigin tail=AudioOrigin.ORIGINAL;

    public static PacketEngine narrow(int pt,int initialMs) {
        return narrow(pt,initialMs,true);
    }
    public static PacketEngine narrow(int pt,int initialMs,boolean adaptive) {
        return new PacketEngine(new NarrowbandCodec(pt),initialMs,System::nanoTime,adaptive);
    }

    public PacketEngine(PacketCodec codec,int initialMs,LongSupplier time) {
        this(codec,initialMs,time,true);
    }
    public PacketEngine(PacketCodec codec,int initialMs,LongSupplier time,boolean adaptive) {
        this.adaptive=adaptive;
        this.codec=codec;
        this.time=time;
        this.ticks=codec.clockRate()/50;
        target=new DelayTarget(initialMs);
        scaler=new TimeScaler(codec.pcmRate());
        peakTarget=target.ms();
    }

    @Override public int clockRate(){return codec.clockRate();}
    @Override public int outputType(){return codec.external() ? codec.type():-1;}
    @Override public boolean accepts(int pt){return pt==codec.type();}
    @Override public synchronized void event(RtpPacket packet){
        if (packet.getSyncSource()==source) control=true;
    }

    @Override public synchronized boolean enqueue(RtpPacket packet) {
        if (closed) return false;
        Arrival item=Arrival.copy(packet,time.getAsLong());
        boolean narrow=codec instanceof NarrowbandCodec;
        if (item==null || !(narrow ? G711Framer.supported(item.data().length):codec.valid(item.data()))) {
            invalid++;
            return false;
        }
        packetMs=narrow?item.data().length/8:20;
        durations[packetMs/10]++;
        received++;
        if (source!=item.ssrc()) {
            if (item.ssrc()==former && item.at()-lastArrival<2_000_000_000L) {late++;return false;}
            if (source!=-1) restart();
            former=source;
            source=item.ssrc();
        }
        long stamp=wireNewest==NONE ? item.timestamp() : wireNewest+(int)(item.timestamp()-wireNewest);
        if (wireNewest!=NONE && (stamp-wireNewest>ticks*50L ||
                item.marker() && wireNewest-stamp>ticks*50L && item.at()-lastArrival>200_000_000L)) {
            restart();
            stamp=item.timestamp();
        }
        if(narrow && packetMs!=20 && g711==null) g711=new G711Framer(newest==NONE?stamp:newest);
        // 换了分帧起点后，旧段迟到的数据不能写到新槽的非半帧位置。
        if(g711!=null && stamp<=wireNewest && !g711.aligned(stamp)) {
            invalid++;
            return false;
        }
        if (g711==null && pending.containsKey(stamp)) {duplicates++;return false;}
        if (wireNewest!=NONE && stamp<wireNewest) outOfOrder++;
        if(adaptive) {
            long before=target.returns();
            target.sample(stamp*20L/ticks,item.at());
            if(afterUnderflow && target.returns()>before) {
                settleTicks=60;
                afterUnderflow=false;
            }
            if(stamp>wireNewest) clock.sample(stamp*20L/ticks,item.at());
        }
        Long deadline=fecDeadlines.isEmpty()?null:fecDeadlines.remove(stamp);
        if(deadline!=null) {
            long lag=Math.max(0,item.at()-deadline);
            fecLagNs+=lag;
            fecMaxLateNs=Math.max(fecMaxLateNs,lag);
            followingLate++;
            // 只为真实带冗余的下一包付出额外等待。一般迟到、PLC 和无 FEC 发送端都不扩窗。
            if(codec.redundant(item.data())) {
                lateRedundant++;
                if(adaptive && lastOpportunity!=NONE && stamp>lastOpportunity && stamp-lastOpportunity<=ticks*150L) {
                    if(target.reservationMs()==0) lookaheadRaised++;
                    target.reserveFollowing();
                }
                lastOpportunity=stamp;
            }
        }
        while(!fecDeadlines.isEmpty() && stamp-fecDeadlines.firstEntry().getKey()>LIMIT*ticks) fecDeadlines.pollFirstEntry();
        peakTarget=Math.max(peakTarget,target.ms());
        long end=g711==null?stamp:stamp+item.data().length-1;
        if (next!=NONE && end<next) {
            late++;
            if (playing && next-stamp<=LIMIT*ticks) recoveryTicks=600;
            return false;
        }
        if (wireNewest!=NONE && stamp>wireNewest) {
            boolean sequential=((item.sequence()-lastSequence)&65535)==1;
            if(lastOnTime!=NONE && sequential && !item.marker() && !control && stamp-wireNewest<=ticks*2) {
                long excess=item.at()-lastOnTime-(stamp-wireNewest)*20_000_000L/ticks;
                arrivalDelay=Math.max(arrivalDelay,excess);
                if(excess>20_000_000L) slowArrivals++;
            }
            boolean possibleBreak=control || sequential || item.marker() || stamp-wireNewest>ticks*10L;
            if (g711!=null ? g711.jump(stamp,wireNewest,possibleBreak)
                    : (stamp-newest)%ticks!=0 || (stamp-newest>ticks && possibleBreak)) {
                // 发端静音抑制、按键或重启。停止给这段非语音时间外推。
                if(g711!=null) g711.align(stamp);
                discontinuity=stamp;
            }
            control=false;
        }
        if(g711==null) pending.put(stamp,item);
        else if(!g711.insert(pending,item,stamp,next)) {duplicates++;return false;}
        if (stamp>wireNewest) {
            lastOnTime=item.at();
            wireNewest=stamp;
            newest=g711==null?stamp:g711.slot(end);
            if(g711!=null) g711.latest(item.data().length);
            lastSequence=item.sequence();
        }
        lastArrival=item.at();
        while (pending.size()>LIMIT) {
            // 优先保留仍可按时交付的原包。过载时不回放已过期的时间线。
            pending.pollFirstEntry();
            overflows++;
            next=pending.firstKey();
            resetSignal();
        }
        return playing || filled();
    }

    private boolean filled() {
        if (pending.size()<2) return false;
        // 一只 30/40 ms 大包内的多个槽并不代表已经建立抗抖动余量。
        if(g711!=null && pending.firstEntry().getValue().sequence()==pending.lastEntry().getValue().sequence())
            return false;
        long queuedNs=time.getAsLong()-pending.firstEntry().getValue().at();
        // 极慢发送者可能始终凑不齐目标跨度。首包的真实驻留时间也给出起播上界。
        // 连续欠载已经花过三拍。重起播时避免再把新抖动目标完整叠加一次。
        int start=resuming?target.restartMs():target.ms();
        return (pending.lastKey()-pending.firstKey())*20>=start*ticks
                || queuedNs>=start*1_000_000L || pending.size()==LIMIT;
    }

    /** 来电按键与记号位可造成时间戳跳变。先放完原片段，再从下一个实际语音时隙继续。 */
    private boolean selectSlot() {
        // 非 10 ms 对齐的静音跳变可能使旧槽落在当前游标之前。禁止在重起播时重放。
        if(next!=NONE) while(!pending.isEmpty() && pending.firstKey()<next) {
            pending.pollFirstEntry();
            late++;
        }
        if (!playing) {
            if (!filled()) return false;
            playing=true;
            resuming=false;
            next=pending.firstKey();
            misses=0;
            stable=0;
        }
        if (!pending.isEmpty() && pending.firstKey()>next && (paused || pending.firstKey()==discontinuity || (pending.firstKey()-next)%ticks!=0)) {
            next=pending.firstKey();
            paused=false;
            resetSignal();
        }
        return true;
    }

    @Override public synchronized Frame read() {
        if (closed) return null;
        if (!selectSlot()) {lastRead=NONE;return null;}
        long start=System.nanoTime();
        if(lastRead!=NONE) {
            long gap=start-lastRead;
            playoutGap=Math.max(playoutGap,gap);
            if(gap>30_000_000L) slowTicks++;
            if(gap<10_000_000L) fastTicks++;
        }
        lastRead=start;
        try {
            return playout();
        } finally {
            if(!playing) lastRead=NONE;
            readCost.elapsed(System.nanoTime()-start);
        }
    }

    private Frame playout() {
        while (!scaler.ready()) {
            int depth=buffered();
            depthMs=depth;
            Arrival original=pending.remove(next);
            short[] pcm=null;
            AudioOrigin origin=AudioOrigin.ORIGINAL;
            if (original!=null) {
                paused=codec.silence(original.data());
                long elapsed=Math.max(0,time.getAsLong()-original.at());
                dwellTotal+=elapsed;
                dwellMax=Math.max(dwellMax,elapsed);
                residence[(int)Math.min(100,elapsed/5_000_000L)]++;
                if(original.halves()!=3 && codec instanceof NarrowbandCodec narrow) {
                    pcm=narrow.partial(original);
                    partialFrames++;
                    origin=AudioOrigin.PLC;
                } else pcm=codec.decode(original.data());
                if (pcm==null || pcm.length!=codec.pcmRate()/50) {
                    failures++;
                    pcm=null;
                } else {
                    played++;
                    misses=0;
                }
            }
            if (pcm==null) {
                if (misses>=MAX_MISSES || control || paused) {
                    playing=false;
                    refills++;
                    resuming=adaptive && misses>=MAX_MISSES;
                    if (resuming) target.starving();
                    resetSignal();
                    afterUnderflow=resuming;
                    if (filled()) {
                        next=pending.firstKey();
                        playing=true;
                        paused=control=resuming=false;
                        continue;
                    }
                    return null;
                }
                if (pending.isEmpty()) empty++;
                else missing++;
                misses++;
                Arrival following=codec.hasFec()?pending.get(next+ticks):null;
                if (following!=null) {
                    fecAttempts++;
                    fecLeadNs+=Math.max(0,time.getAsLong()-following.at());
                } else if(codec.hasFec()) {
                    noFollowing++;
                    fecDeadlines.put(next+ticks,time.getAsLong());
                    if(fecDeadlines.size()>LIMIT) fecDeadlines.pollFirstEntry();
                }
                long before=codec.recovered();
                pcm=codec.conceal(following==null?null:following.data());
                if (pcm==null || pcm.length!=codec.pcmRate()/50 || silent(pcm)) {
                    pcm=new short[codec.pcmRate()/50];
                    origin=AudioOrigin.GAP_SILENCE;
                    silence++;
                } else if (codec.recovered()>before) {
                    origin=AudioOrigin.FEC;
                    if(adaptive && target.reservationMs()>0) target.reserveFollowing();
                } else {
                    origin=AudioOrigin.PLC;
                    plc++;
                }
            }
            next+=ticks;
            int correction=adaptive && origin==AudioOrigin.ORIGINAL ? correction(depth,pcm):0;
            if (correction>0) stretchMs+=correction;
            if (correction<0) shrinkMs-=correction;
            scaler.append(pcm,origin,correction);
            tail=origin;
        }
        AudioOrigin origin=scaler.origin();
        byte[] decoded=Pcm.pack(scaler.take(tail));
        byte[] narrow=codec.pcmRate()==8000 ? decoded : down.convert(decoded,codec.pcmRate(),8000);
        Frame out=Memory.allocate(320);
        System.arraycopy(narrow,0,out.getData(),0,320);
        out.setOffset(0);
        out.setLength(320);
        out.setFormat(LINEAR);
        out.setDuration(20_000_000L);
        out.setAudioContext(new AudioContext(origin,codec.pcmRate()==16000?decoded:null));
        return out;
    }

    private int correction(int depth,short[] pcm) {
        int error=target.ms()-depth;
        // 欠载重起后可能残留一整帧。目标回落后的 60 次原音读取内允许回收，
        // 仍须满足连续同向、下一包可用等条件。遇到新的排队立即退出。
        if(target.raised()) settleTicks=0;
        boolean settling=settleTicks>0 && error<=-20;
        if(settleTicks>0) settleTicks--;
        if(clock.ppm()!=0 && Math.abs(error)<=40 && !paused && !control && !target.raised()) {
            stable=0;
            return clock.adjust(pending.containsKey(next) || scaler.remainingMs()>=2);
        }
        // 收发相位差会在相邻档位间波动。没有错过截止时间时，保留整帧，
        // 在静音或偏差超过一包时再动时钟。已经开始的跨帧调整允许收尾。
        boolean aligned = !settling && scaler.remainingMs()==0 && Math.abs(error)<=20 && recoveryTicks==0
                && target.reservationMs()==0 && !silent(pcm);
        if (recoveryTicks>0) recoveryTicks--;
        if (aligned || error==0 || paused || control ||
                (pending.isEmpty()?error<0 || !target.raised():pending.firstKey()!=next)) {
            stable=0;
            return 0;
        }
        // 连续同方向偏差才调整。单个乱序包以及接收/播放线程的相位交替不改变音长。
        int direction = Integer.signum(error);
        stable = Integer.signum(stable) == direction ? stable + direction : direction;
        // 近期尾部已迫使目标上调时尽早补足，降低目标则留出更长的稳定观察期。
        int required = error < 0 ? 10 : target.raised() ? 2 : 5;
        if (Math.abs(stable) < required) return 0;
        int step=Math.min(Math.abs(error), silent(pcm) || Math.abs(error)>=20 ? 2 : 1);
        // 收尾只需 1 ms 时，已有 1 ms 余量就能拼出完整的一帧，不必再借下一包。
        if (error<0 && pending.size()<2 && scaler.remainingMs()<step) return 0;
        return direction*step;
    }

    private int buffered() {
        if (pending.isEmpty()) return scaler.remainingMs();
        return Math.clamp((pending.lastKey()-next)*20/ticks,0,200)+scaler.remainingMs();
    }
    private static boolean silent(short[] data) {
        for (short sample:data) if (Math.abs((int)sample)>8) return false;
        return true;
    }
    private void resetSignal() {
        scaler.reset();
        down.reset();
        codec.resetDecoder();
        stable=misses=recoveryTicks=settleTicks=0;
        afterUnderflow=false;
        tail=AudioOrigin.ORIGINAL;
    }
    private void restart() {
        pending.clear();
        resetSignal();
        playing=control=paused=false;
        newest=next=wireNewest=discontinuity=NONE;
        if(g711!=null) {
            completedBeforeReset+=g711.complete();
            lateBeforeReset+=g711.lateHalves();
            g711=null;
        }
        lastSequence=-1;
        target.reset();
        clock.reset();
        fecDeadlines.clear();
        lastOpportunity=lastRead=lastOnTime=NONE;
        resuming=false;
        resets++;
    }
    public synchronized void changePeer() {
        if(closed) return;
        restart();
        former=source=-1;
        lastArrival=0;
        feedback.reset();
    }
    @Override public synchronized void discard() {
        if (closed) return;
        if (newest!=NONE) next=Math.max(next,newest+ticks);
        pending.clear();
        resetSignal();
        target.reset();
        clock.reset();
        fecDeadlines.clear();
        lastOpportunity=lastRead=lastOnTime=NONE;
        resuming=false;
        discontinuity=NONE;
        playing=paused=control=false;
    }
    @Override public void report(int fraction) {feedback.observe(fraction,time.getAsLong());}
    @Override public synchronized byte[] encode(Frame pcm) {
        if (closed) return null;
        long start=System.nanoTime();
        byte[] data=codec.encode(pcm,feedback.estimate(time.getAsLong()));
        writeCost.elapsed(System.nanoTime()-start);
        if (data==null || data.length==0) failures++;
        return data;
    }
    public String codec(){return codec.name();}
    @Override public synchronized void close() {
        if (!closed) {
            closed=true;
            pending.clear();
            codec.close();
        }
    }
    public synchronized Map<String,Long> metrics() {
        var info=new LinkedHashMap<String,Long>();
        info.put("adaptive",adaptive?1L:0L);
        info.put("targetMs",(long)target.ms());
        info.put("clockPpm",(long)clock.ppm());
        info.put("clockAdjustMs",clock.adjustmentMs());
        info.put("targetReturns",target.returns());
        info.put("lastRaisedSpanMs",target.lastReturnMs());
        info.put("fecNoNext",noFollowing);
        info.put("fecLateNext",followingLate);
        if(fecAttempts>0) info.put("fecLeadAvgUs",fecLeadNs/fecAttempts/1000);
        if(followingLate>0) {
            info.put("fecLateAvgUs",fecLagNs/followingLate/1000);
            info.put("fecLateMaxUs",fecMaxLateNs/1000);
        }
        info.put("fecLateRedundant",lateRedundant);
        info.put("fecReserveMs",(long)target.reservationMs());
        info.put("fecReserveEvents",lookaheadRaised);
        info.put("peakTargetMs",(long)Math.max(peakTarget,target.ms()));
        info.put("depthMs",(long)depthMs);
        info.put("jitterTenthsMs",(long)target.jitterTenths());
        info.put("arrived",received);
        info.put("decoded",played);
        info.put("late",late);
        info.put("reordered",outOfOrder);
        info.put("duplicate",duplicates);
        info.put("overflow",overflows);
        info.put("invalid",invalid);
        info.put("codecErrors",failures);
        info.put("gaps",missing);
        info.put("underruns",empty);
        info.put("plcMs",plc*20+partialFrames*10);
        info.put("partialLossMs",partialFrames*10);
        info.put("rxPacketMs",(long)packetMs);
        info.put("txPacketMs",20L);
        for(int i=1;i<=4;i++) info.put("packets"+(i*10)+"Ms",durations[i]);
        info.put("reframed",completedBeforeReset+(g711==null?0:g711.complete()));
        info.put("clippedHalves",lateBeforeReset+(g711==null?0:g711.lateHalves()));
        info.put("fecAttemptMs",fecAttempts*20);
        info.put("fecDecodedMs",codec.recovered()*20);
        info.put("payloadType",(long)codec.type());
        info.put("clockRate",(long)codec.clockRate());
        info.put("pcmRate",(long)codec.pcmRate());
        info.put("gapSilenceMs",silence*20);
        info.put("rebuffer",refills);
        info.put("resets",resets);
        info.put("stretchMs",stretchMs);
        info.put("shrinkMs",shrinkMs);
        info.put("residenceAvgMs",played==0 ? 0 : dwellTotal/played/1_000_000);
        info.put("residenceMaxMs",dwellMax/1_000_000);
        long q95=0,n=0;
        for (int i=0;i<residence.length;i++) {
            n+=residence[i];
            if (n*100>=95*played) {q95=i*5L;break;}
        }
        info.put("residenceP95Ms",q95);
        info.put("rxExcessMaxUs",arrivalDelay/1000);
        info.put("rxExcess20Ms",slowArrivals);
        info.put("tickGapMaxUs",playoutGap/1000);
        info.put("tickGaps",slowTicks);
        info.put("tickCatchups",fastTicks);
        readCost.snapshot(info,"playout");
        writeCost.snapshot(info,"encode");
        feedback.snapshot(info, time.getAsLong());
        return Map.copyOf(info);
    }
}
