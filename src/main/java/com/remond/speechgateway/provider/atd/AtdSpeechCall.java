package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.media.FrameTimeline;
import com.remond.speechgateway.media.FrameTimeline.Turn;
import com.remond.speechgateway.media.PcmResampler;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.playbook.FlowPort;
import com.remond.speechgateway.playbook.runtime.LivePlaybook;
import com.remond.speechgateway.provider.atd.control.CallFailure;
import com.remond.speechgateway.provider.atd.ack.WaitingCue;
import com.remond.speechgateway.provider.atd.ack.CuePlayback;
import com.remond.speechgateway.provider.atd.audio.FirstAudio;
import com.remond.speechgateway.provider.atd.audio.OverlapLevel;
import com.remond.speechgateway.provider.atd.audio.PlaybackWindow;
import com.remond.speechgateway.provider.atd.control.DetectorEvents;
import com.remond.speechgateway.provider.atd.control.VoiceChannel;
import com.remond.speechgateway.provider.atd.control.VoiceChannel.Action;
import com.remond.speechgateway.provider.atd.diagnostic.AtdTrace;
import com.remond.speechgateway.provider.atd.store.StoreException;
import java.net.http.HttpClient;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** 电话与评测入口共用。只有 loop 线程能修改话轮、推理请求和播报进度。 */
public final class AtdSpeechCall implements SpeechBackend.MeasuredInput, AtdTurns.Sink {
    interface Monitor {
        default void trace(String kind, long position, long at, long owner) {}
        default void event(String kind, long id, String text) {}
        default void timing(boolean asr, long id, long through, long at, Map<String,Long> fields) {}
        default void modelTiming(long id,long at,ModelTrace timing) {}
        default void draftAudio(long id,long at,String reason,JsonNode timing) {}
        default void cost(JsonNode usage) {}
        default void resource(double physicalGiB) {}
        default void failed(String reason) {}
        default void ready() {}
        default String binding() { return ""; }
    }

    // 日常观测不提供测试绑定，也不消费评测专用的模型原文、验证信息和音频。
    private record Daily(AtdTrace capture) implements Monitor {
        @Override public void trace(String kind,long position,long at,long owner) {
            if (!"sentence_sent".equals(kind)) capture.mark(kind,owner,position);
        }
        @Override public void timing(boolean asr,long id,long through,long at,Map<String,Long> fields) {
            capture.event(asr?"asr_timing":"tts_timing",id,through,"",fields);
        }
        @Override public void modelTiming(long id,long at,ModelTrace timing) {
            capture.event("model_timing",id,at,"",timing.fields);
        }
        @Override public void draftAudio(long id,long at,String reason,JsonNode timing) {
            capture.preview(id,at,reason,timing);
        }
        @Override public void cost(JsonNode usage) { capture.usage(usage); }
        @Override public void ready() { capture.mark("ready",0,0); }
    }

    private static final int SAMPLES = 480;
    private static final int MAX_IN_FLIGHT = PlaybackWindow.CAPACITY;
    // 通话队列空闲时只等新事件，不把播放回执和一秒巡检放在同一条定时等待队列。
    // 巡检只负责投递。所有对话和播放状态仍由该通话唯一的工作线程访问。
    private static final ScheduledThreadPoolExecutor CHECKS = checks();
    private static ScheduledThreadPoolExecutor checks() {
        var timer=new ScheduledThreadPoolExecutor(1,task -> {
            Thread thread=new Thread(task,"mjsip-atd-watch");
            thread.setDaemon(true);
            return thread;
        });
        timer.setRemoveOnCancelPolicy(true);
        timer.setKeepAliveTime(10,TimeUnit.SECONDS);
        timer.allowCoreThreadTimeOut(true);
        return timer;
    }
    private volatile ScheduledFuture<?> check;
    private final OnsetTimer onsetTimer=new OnsetTimer(CHECKS);
    private final ExecutorService loop = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "mjsip-atd-call");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicInteger backlog = new AtomicInteger();
    private final AtomicLong allowed = new AtomicLong(1);
    private final Output output;
    private final AtdOptions options;
    private final AtdTurns turns;
    private final TenEvidence ten;
    private final CallerEvidence caller;
    private final boolean detectRecipient;
    private final NearSpeech vad = new NearSpeech();
    private final WeakSpeech weak;
    private final TelephoneEcho echo = new TelephoneEcho();
    private boolean telephone, echoObserved;
    private final Monitor monitor;
    private final AtdTrace capture;
    private final int traceTag = System.identityHashCode(this);
    private final AtdDialogue dialogue;
    private final boolean contextFocus;
    private final ArrayDeque<Frame> frames = new ArrayDeque<>();
    private final TurnMode turnMode;
    private final DetectorProgress detectorProgress=new DetectorProgress();
    private boolean detectorOffline;
    private final AtdSocket atd;
    private final VoiceChannel speech;
    private final DetectorEvents detectorEvents;
    private final long created = System.nanoTime();
    private final boolean ahead, freshTail;
    private final QuestionTiming timing;
    private final boolean trimFirst;
    private final boolean stopCue;
    private final OverlapLevel overlapLevel=new OverlapLevel();
    private final WaitingCue waiting;
    private long lastNearNs;
    private boolean playbackClosed;
    private final boolean confirmQuestion;
    private final boolean focusAfterAudio, replyHead;
    private volatile SpeechStatus status = SpeechStatus.CONNECTING;
    private volatile long cutoff;
    private long generation = 1, now, lastTick, listening;
    private boolean speechReady, detectorReady;
    private Answer answer;
    private final LivePlaybook playbook;
    private boolean answered;
    private volatile boolean finishRequested;
    private long lastAnswerEnd=-1;
    private FailureNotice notice;

    private enum Source { REPLY, CUE, CUE_END }
    private enum CueFailure { EMPTY, SYNTHESIS }
    private record Frame(byte[] pcm, String sentence, boolean meaningful, Source source) {}
    private static final class Answer {
        final long id;
        final String user;
        long prompt;
        String expected;
        final StringBuilder heard = new StringBuilder();
        long lastActivity = System.nanoTime();
        final SynthesisQueue synthesis = new SynthesisQueue();
        final PlaybackWindow window = new PlaybackWindow();
        final PlaybackEvidence evidence = new PlaybackEvidence();
        int inFlight;
        final CuePlayback cue=new CuePlayback();
        boolean started, ended, soundSent, firstPcm;
        CueFailure failureDuringCue;
        boolean playing() { return started || cue.playing(); }
        Answer(long id, String user) { this.id = id; this.user = user; }
    }

    public AtdSpeechCall(AtdOptions options, HttpClient http, ObjectMapper json, Output output) {
        this(options,http,json,output,PhoneEvidence.local(),true,null);
    }

    public AtdSpeechCall(AtdOptions options, HttpClient http, ObjectMapper json, Output output, LivePlaybook playbook) {
        this(options,http,json,output,PhoneEvidence.local(),true,playbook);
    }

    AtdSpeechCall(AtdOptions options, HttpClient http, ObjectMapper json, Output output, Monitor monitor) {
        this(options,http,json,output,monitor,false,null);
    }

    private AtdSpeechCall(AtdOptions options,HttpClient http,ObjectMapper json,Output output,Monitor observer,boolean phone,
                          LivePlaybook playbook) {
        this.playbook = playbook;
        this.options = options;
        this.output = output;
        capture=phone && options.javaControl() && observer.binding().isEmpty()
                && System.getenv().getOrDefault("MJSIP_ATD_PROBE_CHANNEL","").isEmpty()
                ? AtdTrace.attach(output) : AtdTrace.OFF;
        monitor=capture.enabled() ? new Daily(capture) : observer;
        detectRecipient=options.javaControl() && Boolean.getBoolean("mjsip.atd.addressee");
        caller=new CallerEvidence(options.javaControl(),this::activityMarker,this::dispatch,this::trace);
        try {
            if (playbook != null) playbook.bind(new PlaybookPhone(), new PlaybookBooking());
            turnMode=TurnMode.configured(options);
            detectorOffline=turnMode==TurnMode.ASR;
            weak=new WeakSpeech(WeakSpeech.Mode.local());
            contextFocus=options.javaControl() && Boolean.getBoolean("mjsip.atd.contextFocus");
            dialogue=new AtdDialogue(contextFocus);
            stopCue=options.javaControl() && Boolean.getBoolean("mjsip.atd.responsivePause")
                    && AtdOptions.enabled("MJSIP_ATD_OVERLAP");
            trimFirst=options.javaControl() && Boolean.getBoolean("mjsip.atd.trimFirst");
            waiting=playbook==null && options.javaControl() && Boolean.getBoolean("mjsip.atd.localAck")
                    ? WaitingCue.local(System.getenv("MJSIP_ATD_ACK_DIR"),json,this::dispatch).orElse(null) : null;
            ten=phone ? AtdComponents.ten(options,turnMode,System.getenv(),json,this::dispatch,this::trace) : null;
            // 测试分机不覆盖日常 9989 的生效策略快照。
            if (playbook == null) capture.policy(()->TurnFeatures.current(options,waiting,turnMode,ten));
            boolean fast = AtdOptions.enabled("MJSIP_ATD_FAST");
            boolean latency = fast && AtdOptions.enabled("MJSIP_ATD_LATENCY");
            ahead=latency && options.prefetch() && AtdOptions.enabled("MJSIP_ATD_EARLY_QUESTION");
            focusAfterAudio=latency && options.prefetch() && Boolean.getBoolean("mjsip.atd.focusAfterAudio");
            replyHead=latency && options.prefetch() && Boolean.getBoolean("mjsip.atd.replyHead");
            confirmQuestion=ahead && AtdOptions.enabled("MJSIP_ATD_FOLLOWUP_END");
            boolean local=latency && options.prefetch() && options.localDraftEnabled(System.getenv());
            boolean tailCheck=options.javaControl() && Boolean.getBoolean("mjsip.atd.tailCheck");
            // 复核声学证据与是否允许单份本机转写起草是不同决策。两份稳定转写仍须遵守预取总开关。
            boolean verify=options.javaControl() && latency && options.prefetch();
            freshTail=verify && ahead && tailCheck;
            timing=new QuestionTiming(verify && ahead && Boolean.getBoolean("mjsip.atd.firstQuestion"),
                    verify && AtdOptions.enabled("MJSIP_ATD_EOT") && Boolean.getBoolean("mjsip.atd.measuredEnd"));
            this.turns = new AtdTurns(this, playbook == null && options.prefetch(),
                    AtdOptions.enabled("MJSIP_ATD_EOT"), AtdOptions.enabled("MJSIP_ATD_OVERLAP"),
                    fast, latency, new AtdTurns.FollowUp(Boolean.getBoolean("mjsip.atd.earlyPause"),
                            Boolean.getBoolean("mjsip.atd.earlyRefresh"),
                            Boolean.getBoolean("mjsip.atd.confirmedEnd"),
                            tailCheck,
                            local,options.javaControl() && Boolean.getBoolean("mjsip.atd.responsivePause")),timing,turnMode,ten);
            detectorEvents=options.javaControl() ? new DetectorEvents() : null;
            VoiceChannel selected;
            try {
                if (options.javaControl()) {
                    Consumer<Map<String,Object>> events=event->dispatch(()->model(json.valueToTree(event)));
                    selected=capture.enabled()
                            ? AtdComponents.local(options,json,monitor.binding(),this::dispatch,events,capture)
                            : AtdComponents.local(options,json,monitor.binding(),this::dispatch,events);
                } else {
                    selected=new LegacySpeechChannel(new AtdSocket(http,json,options.speech(),
                            obj->dispatch(()->model(obj)),()->{},()->dispatch(()->fail("speech_disconnected"))));
                }
            } catch (StoreException invalidConfiguration) {
                speech=null;
                atd=null;
                fail(CallFailure.CONFIGURATION.code());
                return;
            }
            speech=selected;
            atd=detectorOffline ? null : new AtdSocket(json,obj->dispatch(()->detector(obj)),
                    ()->{ if (!options.javaControl()) dispatch(()->{ detectorReady=true; ready(); }); },
                    ()->dispatch(()->detectorFailed("atd_disconnected")),turnMode==TurnMode.DUAL);
            if (atd!=null) atd.connect(http,options.detector());
            boolean refresh=ahead && AtdOptions.enabled("MJSIP_ATD_FOLLOWUP_WARM");
            boolean retain=refresh && Boolean.getBoolean("mjsip.atd.retainWarm");
            boolean preload = playbook == null && options.prefetch();
            var settings=new VoiceChannel.Settings(playbook == null ? options.instruction() : "",monitor.binding(),options.limit(),
                    preload,playbook == null && options.draftTts(),AtdOptions.enabled("MJSIP_ATD_OVERLAP"),
                    fast && preload,latency && preload,
                    latency && preload && "on".equals(System.getenv("MJSIP_ATD_SHORT_FOLLOWUP")),
                    refresh && preload,retain && preload,retain && preload && Boolean.getBoolean("mjsip.atd.recheckWarm"));
            dispatch(()->speech.open(settings));
            check=CHECKS.scheduleWithFixedDelay(()->dispatch(this::watch),1,1,TimeUnit.SECONDS);
            if (closed.get()) check.cancel(false);
        } catch (RuntimeException setup) {
            capture.failed(CallFailure.CONFIGURATION.code(),0,0);
            try { close(); } catch (RuntimeException cleanup) { setup.addSuppressed(cleanup); }
            throw setup;
        }
    }

    /** 来电已 ACK 且推理就绪后才能开口。提示编号与语音窗口独立，二者共用播放代次。 */
    private final class PlaybookPhone implements LivePlaybook.Phone {
        @Override public void post(Runnable task) { dispatch(task); }

        @Override public void speak(long id, String text) {
            if (closed.get() || notice != null || finishRequested || generation != allowed.get()) return;
            if (answer != null && !cancelOutput("playbook transition")) return;
            long turn = 1_000_000L + id;
            answer = new Answer(turn, "");
            answer.prompt = id;
            answer.expected = text;
            speech.prompt(turn, generation, text);
        }

        @Override public void interrupt(long id) {
            if (answer != null && answer.prompt == id) cancelOutput("playbook input");
        }

        @Override public void trace(String book, int version, String call, FlowPort.Event event) {
            long turn = switch (event.event()) {
                case "prompt", "prompt_revoked", "delivered" -> 1_000_000L + event.reference();
                default -> 0;
            };
            if (capture.enabled()) capture.event("playbook", turn, now, "", Map.of(
                    "book", book, "version", version, "run", "p-" + call, "scene", event.scene(),
                    "event", event.event(), "target", event.target(), "detail", event.detail(),
                    "sequence", event.sequence(), "generation", generation, "reference", event.reference()));
        }

        @Override public void finish() { finishRequested = true; }
    }

    @Override public void answered() {
        if (playbook != null) dispatch(() -> {
            answered = true;
            telephone = true;
            if (status == SpeechStatus.READY) playbook.answered();
        });
    }

    @Override public void dtmf(String digit) {
        if (playbook != null) dispatch(() -> {
            if (!answered || notice != null || finishRequested || generation != allowed.get()) return;
            // 按键优先于已经开启但尚未正式采纳的口述窗口，旧 ASR 定稿不能重复查询。
            turns.reset(now);
            playbook.key(digit);
        });
    }

    @Override public void heldDtmf(String digit) {
        if (playbook != null && "*".equals(digit)) dispatch(() -> playbook.key(digit));
    }

    @Override public boolean hangupRequested() { return finishRequested; }

    private void dispatch(Runnable task) {
        if (closed.get()) return;
        try {
            loop.execute(() -> {
                if (closed.get()) return;
                try { task.run(); } catch (RuntimeException e) { fail("atd_protocol"); }
            });
        } catch (RejectedExecutionException stopped) { /* 挂断后不再收回调 */ }
    }

    private void watch() {
        if (closed.get()) return;
        long t = System.nanoTime();
        if (notice!=null) { notice.watch(t); return; }
        if (status == SpeechStatus.CONNECTING && t-created>8_000_000_000L) fail("atd_setup_timeout");
        else if (!detectorOffline && now-lastTick > 3200) {
            if (telephone) monitor.trace("detector_late",lastTick,now,listening);
            detectorFailed("atd_stalled");
        }
        else if (answer != null && current(answer.id) && t-answer.lastActivity>18_000_000_000L) {
            // 链路和判轮正常、播放无欠账，只有生成或合成迟迟没有结束。撤销该轮，允许来电人重新开口。
            if (answer.inFlight!=0 || !frames.isEmpty()) { fail("atd_reply_timeout"); return; }
            if (telephone) FrameTimeline.decision(traceTag,Turn.REPLY_TIMEOUT,answer.id,now);
            capture.mark("reply_timeout",answer.id,now);
            monitor.trace("recovery_needed",now,now,answer.id);
            speech.delivery(answer.id,false);
            retire(true);
        }
    }

    @Override public SpeechStatus status() { return status; }
    @Override public boolean usesTelephonePcm() { return true; }

    @Override public boolean acceptsIdleBurst() {
        return options.javaControl() && Boolean.getBoolean("mjsip.atd.idleCatchUp");
    }

    @Override public boolean offerInput(long offered, PcmPacket packet) {
        return offered==allowed.get() && enqueueInput(packet);
    }

    // 电话端携带外部代次。工作台的单路上行 PCM 只按输入序号排列，不能从播放端取代次。
    boolean enqueueInput(PcmPacket packet) {
        if (closed.get() || packet.timestampNs()<cutoff) return false;
        if (backlog.incrementAndGet()>75) {
            backlog.decrementAndGet();
            dispatch(() -> fail("atd_uplink_backlog"));
            return false;
        }
        dispatch(() -> {
            backlog.decrementAndGet();
            if (notice!=null || packet.timestampNs()<cutoff) return;
            byte[] source=packet.pcm16le();
            telephone=packet.sampleRate()==8000;
            boolean echoFrame=false;
            if (telephone) {
                byte[] filtered=echo.filter(source,now+20);
                echoFrame=filtered!=source;
                if (!echoObserved && echoFrame) {
                    echoObserved=true;
                    monitor.trace("echo_filtered",now+20,now+20,answer==null?0:answer.id);
                }
                source=filtered;
            }
            byte[] pcm = PcmResampler.convert(source,packet.sampleRate(),16000);
            if (pcm.length!=640) { fail("atd_frame_size"); return; }
            now+=20;
            if (!detectorOffline && turnMode==TurnMode.DUAL) {
                switch (detectorProgress.frame(now,lastTick,detectorReady)) {
                    case DETACH -> {
                        monitor.trace("detector_late",lastTick,now,listening);
                        detectorFailed("atd_stalled");
                    }
                    case WARMING -> monitor.trace("detector_warming",lastTick,now,listening);
                    case CONTINUE -> { }
                }
            }
            if (!detectorOffline) atd.send(telephone && stopCue ? overlapLevel.detector(pcm,audible()) : pcm);
            speech.input(pcm);
            boolean loud = vad.voiced(pcm,now, !telephone && audible());
            boolean voiced = loud && vad.sustained();
            if (telephone) caller.frame(source,pcm,now,packet.timestampNs(),loud,echoFrame);
            if (telephone) FrameTimeline.detector(traceTag,packet.timestampNs(),pcm,voiced);
            if (waiting!=null && telephone && (loud || vad.faintOnset(now) || vad.level()>=56)) {
                lastNearNs=System.nanoTime();
                if (waiting.cancel() && answer!=null) capture.mark("ack_skip",answer.id,now);
            }
            if (!loud && timing.enabled()) turns.quietFrame(vad.level());
            if (voiced) {
                turns.voice(now);
                if (stopCue && telephone && answer!=null) cutCue(answer);
            }
            else if (ahead && dialogue.ordinaryFollowUp()) {
                if (freshTail) turns.refreshTail(now,vad.level());
                if (!freshTail || !loud) turns.quietQuestion(now,confirmQuestion);
            }
            else if (timing.firstQuestion() && dialogue.initial()) turns.quietFirst(now);
            weakInput();
            turns.inputFrame(now,vad.level());
            if (capture.enabled() && turns.voicedAt(now)) capture.voiced(now,packet.timestampNs());
            if (waiting!=null && telephone) waiting.tick();
            play();
        });
        return true;
    }

    private void activityMarker(String kind,long position,long timestampNs,long turn) {
        if (capture.enabled()) {
            long lag=Math.max(0,(System.nanoTime()-timestampNs)/1_000_000L);
            capture.event(kind,turn,position,"",Map.of("lagMs",lag,"overlap",audible()));
        } else monitor.trace(kind,position,now,turn);
    }

    @Override public boolean checkAddress() { return detectRecipient && telephone && answer!=null; }
    @Override public boolean vadSupportsPause() { return telephone && caller.speaking(); }
    @Override public Addressee.Target target(String text) {
        if (!detectRecipient || answer==null || !telephone) return Addressee.Target.UNKNOWN;
        return Addressee.infer(text,answer.user,answer.heard.toString(),caller.other(now));
    }

    private void weakInput() {
        long onset=weak.onset();
        boolean listeningForOverlap=audible() && !turns.protectedPlayback();
        var step=weak.feed(now,vad.level(),vad.crossings(),vad.reflected(),
                listeningForOverlap,!telephone);
        switch(step) {
            case WATCH -> trace("weak_candidate",weak.onset());
            case SOFT -> {
                if (weak.active()) turns.softVoice(now,weak.onset());
                else if (onset<0 || now-onset==60) trace("weak_candidate",weak.onset());
            }
            case HOLD -> trace(weak.active()?"breath_hold":"shadow_hold",now);
            case RESUME -> trace(weak.active()?"breath_resume":"shadow_resume",now);
            case CLAIM -> {
                trace(weak.active()?"voiced_after_breath":"shadow_voice",now);
                if (weak.active() && audible() && vad.sustained()) turns.afterBreath(now);
            }
            case NONE -> { }
        }
    }

    @Override public long inputTime() { return now; }

    @Override public long ordinaryVersion(String text) {
        if (generation!=allowed.get() || closed.get() || replying()) return -1;
        return dialogue.ordinaryVersion(text);
    }

    @Override public boolean quietSince(long lastSpeech) { return vad.last()<=lastSpeech; }

    @Override public boolean speechStarting() { return vad.last()==now && !vad.sustained(); }
    @Override public boolean faintSpeechStarting() {
        // 只让新起声进入现有的句末复核，VAD 尾部滞留不能延长等待或单独发起一轮。
        return telephone && (vad.faintOnset(now) || caller.rising(now) && vad.level()>=56 && !vad.sustained());
    }
    @Override public boolean softEnding() { return telephone && vad.softEnding(); }

    @Override public long commitVersion(String text) {
        if (generation!=allowed.get() || closed.get() || replying()) return -1;
        return dialogue.request(text).revision();
    }

    @Override public void cancelVoiceCheck() { onsetTimer.cancel(); }

    @Override public void checkVoiceAfter(long delayMs,Runnable task) {
        long expected=generation;
        onsetTimer.after(delayMs,()->dispatch(()->{
            if (generation==expected && allowed.get()==expected) task.run();
        }));
    }

    // 只允许判轮支路降级。已迟到的判定无法安全地对齐本通，恢复从下一通开始。
    private void detectorFailed(String reason) {
        if (notice!=null || detectorOffline) return;
        if (turnMode==TurnMode.REQUIRED) { fail(reason); return; }
        detectorOffline=true;
        detectorReady=false;
        atd.close();
        turns.detectorLost();
        monitor.trace("asr_fallback",lastTick,now,listening);
        monitor.trace(reason,lastTick,now,listening);
    }

    private void detector(JsonNode obj) {
        if (notice!=null || detectorOffline) return;
        String type = obj.path("type").asText();
        if ("error".equals(type)) { detectorFailed("atd_rejected"); return; }
        if ("ready".equals(type)) {
            if (detectorEvents!=null && (detectorReady || !"atd-detector/1".equals(obj.path("protocol").asText()))) {
                detectorFailed("atd_rejected");
                return;
            }
            detectorReady=true;
            atd.accepted();
            if (turnMode==TurnMode.DUAL) monitor.trace("detector_ready",0,now,listening);
            ready();
            return;
        }
        if (!"tick".equals(type)) return;
        boolean current=true;
        if (detectorEvents!=null) {
            if (!detectorReady) { detectorFailed("atd_rejected"); return; }
            if (turnMode==TurnMode.DUAL && obj.path("end_ms").asLong(-1)>now) {
                detectorFailed("atd_rejected");
                return;
            }
            long end=obj.path("end_ms").asLong(-1);
            boolean warming=detectorProgress.warming();
            current=detectorProgress.recent(now,end);
            try { obj=detectorEvents.accept(obj,current ? turns.consumedThrough() : end); }
            catch (IllegalStateException invalid) { detectorFailed("atd_protocol"); return; }
            if (warming && current) monitor.trace("detector_current",end,now,listening);
        }
        if (!detectorReady) { detectorReady = true; ready(); }
        lastTick = obj.path("end_ms").asLong();
        if (telephone && lastTick==320) monitor.trace("first_tick",lastTick,now,listening);
        turns.tick(obj,current);
    }

    private void ready() {
        if (speechReady && (detectorReady || turnMode!=TurnMode.REQUIRED) && status==SpeechStatus.CONNECTING) {
            if (turnMode!=TurnMode.REQUIRED)
                monitor.trace(turnMode==TurnMode.ASR ? "asr_only" : "dual_turn",0,now,0);
            status = SpeechStatus.READY;
            monitor.ready();
            if (answered && playbook != null) playbook.answered();
        }
    }

    private void model(JsonNode obj) {
        long id = obj.path("id").asLong();
        long end = obj.path("through").asLong();
        String type = obj.path("type").asText();
        String text = obj.path("text").asText("");
        if (notice!=null) {
            if (notice.id!=id) return;
            if ("notice.failed".equals(type)) notice.accept(null);
            if ("notice.pcm".equals(type))
                notice.accept(obj.path("pcm") instanceof com.fasterxml.jackson.databind.node.BinaryNode binary
                        ? binary.binaryValue() : null);
            return;
        }
        // 本轮失败已经定案，仅剩原提示的媒体回执。迟到的正文或合成不得复活这一轮。
        if (answer!=null && answer.id==id && answer.failureDuringCue!=null
                && (type.startsWith("reply.") || type.startsWith("tts."))) {
            trace("stale_output",now);
            return;
        }
        switch (type) {
            case "ready" -> {
                if (playbook == null && options.draftTts() && !obj.path("draft_tts").asBoolean(false))
                    trace("draft_audio_unavailable",now);
                speechReady = true;
                ready();
            }
            case "error" -> {
                var reason=options.javaControl() ? CallFailure.known(obj.path("reason").asText()) : null;
                fail(reason==null ? "speech_provider_failed" : reason.code());
            }
            case "call.failed" -> {
                var reason=CallFailure.known(obj.path("reason").asText());
                if (!options.javaControl() || reason==null) { fail("atd_protocol"); return; }
                endWithNotice(id,reason);
            }
            case "asr.superseded" -> {
                if (options.javaControl() && id==listening) monitor.trace("asr_superseded",end,now,id);
            }
            case "asr.failed" -> { if (id==listening) monitor.trace("asr_failed",end,now,id); }
            case "reply.failed" -> {
                if (!current(id)) return;
                if (capture.enabled()) {
                    String reason=switch (obj.path("reason").asText()) {
                        case "draft_failed" -> "draft_failed";
                        case "revision" -> "revision";
                        case "length" -> "length";
                        default -> "model";
                    };
                    capture.event("reply_failed",id,now,"",Map.of("reason",reason));
                }
                monitor.trace("recovery_needed",now,now,id);
                if (!"draft_failed".equals(obj.path("reason").asText())) speech.delivery(id,false);
                if (answer.playing()) cancelOutput("reply failed");
                else retire(true);
            }
            case "asr.progress" -> { if (id==listening) measured(obj,true,id,end); }
            case "asr.hint" -> turns.shortHint(id,obj.path("intent").asText(),end,text);
            case "asr.cached","asr.decoding" -> {
                if (id==listening) monitor.trace("asr.cached".equals(type)?"asr_cached":"asr_decoding",end,now,id);
            }
            case "asr.partial","asr.final" -> {
                if (telephone && id==listening && type.equals("asr.final"))
                    FrameTimeline.decision(traceTag,Turn.RESULT,id,end);
                if (id==listening) measured(obj,true,id,end);
                turns.result(id,obj.path("revision").asLong(),end,
                        text,"asr.final".equals(type),obj.path("intent").asText("unknown"),
                        options.javaControl() && obj.path("measurement_conflict").asBoolean(false));
            }
            case "usage" -> monitor.cost(obj);
            case "draft.audio" -> {
                if (options.javaControl() && (capture.enabled() || !monitor.binding().isEmpty()) && id>0)
                    monitor.draftAudio(id,now,obj.path("reason").asText(""),obj.path("timing"));
            }
            case "model.timing" -> {
                if (!options.javaControl() || !capture.enabled() && monitor.binding().isEmpty() || id<=0) return;
                var timing=ModelTrace.read(obj.path("timing"));
                if (timing!=null) monitor.modelTiming(id,now,timing);
            }
            case "resource" -> monitor.resource(obj.path("physical_gib").asDouble());
            case "draft.failed" -> {
                // 可能与正式提交在两个方向交叉。语音端会在未命中时按定稿请求。
                turns.draftFailed(id);
                monitor.trace("draft_failed",now,now,id);
            }
            case "draft.reuse" -> monitor.trace("draft_reuse",now,now,id);
            case "draft.miss" -> monitor.trace("draft_miss",now,now,id);
            case "reply.local.reuse" -> {
                if (options.javaControl() && (capture.enabled() || !monitor.binding().isEmpty()) && current(id))
                    monitor.trace("local_draft_reuse",now,now,id);
            }
            case "reply.local" -> { if (options.javaControl() && current(id)) monitor.trace("reply_local",now,now,id); }
            case "draft.first" -> monitor.trace("draft_first",now,now,id);
            case "reply.segment","reply.done","tts.pcm","tts.failed","reply.first" -> {
                if (!current(id)) { trace("stale_output",now); return; }
                answer.lastActivity = System.nanoTime();
                switch (type) {
                    case "reply.segment" -> {
                        if (answer.ended || !obj.path("text").isTextual() || text.length()>1500)
                            throw new IllegalArgumentException("invalid segment");
                        // 分隔符可单独到达。它不构成可授权的分句，也不代表本轮已经结束。
                        if (text.isBlank()) return;
                        if (waiting!=null && waiting.cancel()) capture.mark("ack_skip",id,now);
                        answer.synthesis.add(text);
                        if (answer.evidence.clause()) monitor.trace("first_clause",now,now,id);
                        synthesizeNext(answer);
                    }
                    case "reply.done" -> {
                        String stop=obj.path("finish").asText("");
                        if (answer.ended) throw new IllegalArgumentException("duplicate done");
                        if (!answer.synthesis.hasSegments()) {
                            // 有的上游在空流上也报 stop 或不报结束原因。先看实际内容，再判断是否完成。
                            emptyReply();
                            return;
                        }
                        if ("empty".equals(stop)) throw new IllegalArgumentException("空回答与已授权分句冲突");
                        answer.ended = true;
                        if ("length".equals(stop) || "stop".equals(stop))
                            monitor.trace("length".equals(stop)?"response_limited":"response_complete",now,now,id);
                        String audit=obj.path("audit").asText("");
                        if (!audit.isBlank() && audit.length()<=512) monitor.event("validation",id,audit);
                        String raw = obj.path("raw").asText("");
                        if (!raw.isBlank() && raw.length()<=1500) monitor.event("original",id,raw);
                    }
                    case "tts.failed" -> {
                        // 只撤销匹配分句所属的答复，保留当前通话和已收取的语音。
                        answer.synthesis.returned(text);
                        synthesisFailed(Turn.SYNTH_FAILED);
                        return;
                    }
                    case "tts.pcm" -> {
                        String preview = obj.path("draft_audio").asText("");
                        if ("hit".equals(preview) || "join".equals(preview)
                                || "miss".equals(preview) || "fallback".equals(preview))
                            monitor.trace("draft_audio_"+preview,now,now,id);
                        measured(obj,false,id,now);
                        answer.synthesis.returned(text);
                        byte[] pcm;
                        if (obj.path("pcm") instanceof com.fasterxml.jackson.databind.node.BinaryNode binary)
                            pcm=binary.binaryValue();
                        else if (obj.path("pcm").isTextual()) pcm=Base64.getDecoder().decode(obj.path("pcm").asText());
                        else throw new IllegalArgumentException("missing PCM");
                        if (pcm.length%2!=0) throw new IllegalArgumentException("misaligned PCM");
                        if (silent(pcm)) {
                            synthesisFailed(Turn.SILENT);
                            return;
                        }
                        if (telephone) FrameTimeline.decision(traceTag,Turn.AUDIO,id,now);
                        if (telephone && !answer.firstPcm && !preview.isEmpty())
                            FrameTimeline.decision(traceTag,Turn.PREVIEW,id,switch (preview) {
                                case "hit" -> 1; case "join" -> 2; case "miss" -> 3; default -> 4;
                            });
                        int offset=telephone && trimFirst && !answer.firstPcm ? FirstAudio.offset(pcm) : 0;
                        answer.firstPcm=true;
                        if (offset>0) {
                            FrameTimeline.decision(traceTag,Turn.TRIM,id,offset/48);
                            if (capture.enabled()) capture.event("trim",id,now,"",Map.of("durationMs",offset/48));
                        }
                        enqueue(pcm,text,offset);
                        synthesizeNext(answer);
                        // 已授权的电话回答即使恰逢上行断流，也能提交首帧。首声仍需通过让话检查。
                        if (telephone) play();
                    }
                    case "reply.first" -> {
                        // 只要本轮已开始产出正文，就把播放机会留给正式回答，不等到整句返回。
                        if (waiting!=null && waiting.cancel() && telephone) skipCue(id);
                        trace("llm_first",now);
                    }
                    default -> throw new IllegalArgumentException();
                }
                completeIfDrained();
            }
            default -> throw new IllegalArgumentException();
        }
    }

    private void endWithNotice(long id, CallFailure reason) {
        capture.failed(reason.code(),id,now);
        if (status!=SpeechStatus.READY || allowed.get()!=generation) { fail(reason.code()); return; }
        if (answer!=null && answer.playing()) {
            if (!cancelOutput("service unavailable")) { fail(reason.code()); return; }
        } else retire(true);
        // 后续仅收本地提示和媒体回执。终止后端由原有 SIP 生命周期收尾，不自动转接。
        if (atd!=null) atd.close();
        monitor.trace("notice_requested",now,now,id);
        notice=new FailureNotice(id,generation,System.nanoTime(),allowed::get,output,this::dispatch,
                mark->monitor.trace(mark,now,now,id),()->fail(reason.code()));
    }

    private void measured(JsonNode obj, boolean asr, long id, long through) {
        var fields=InferenceTrace.fields(obj.path("timing"),asr);
        if (!fields.isEmpty()) monitor.timing(asr,id,through,now,fields);
    }

    private boolean current(long id) {
        return !closed.get() && !playbackClosed && answer!=null && answer.id==id && allowed.get()==generation;
    }

    private void synthesizeNext(Answer active) {
        if (!current(active.id)) return;
        String text = active.synthesis.next(frames.size() + active.inFlight);
        if (text==null) return;
        trace("tts_request",now);
        if (telephone) FrameTimeline.decision(traceTag,Turn.SYNTH,active.id,now);
        speech.synthesize(active.id,text);
    }

    private void enqueue(byte[] pcm, String sentence, int first) {
        if (frames.size()+(pcm.length+959)/960>1800) {
            fail("atd_audio_backlog");
            return;
        }
        trace("tts_audio",now);
        boolean meaningful=PlaybackEvidence.meaningful(sentence);
        for (int offset=first; offset<pcm.length; offset+=2*SAMPLES) {
            int end = offset+2*SAMPLES;
            frames.add(new Frame(Arrays.copyOfRange(pcm,offset,end),end>=pcm.length?sentence:null,meaningful,Source.REPLY));
        }
    }

    private void skipCue(long id) {
        FrameTimeline.decision(traceTag,Turn.ACK_SKIP,id,now);
        capture.mark("ack_skip",id,now);
    }

    // 等待提示只借用当前播放代次和回声参考，不产生回答、合成或办理回执。
    private boolean offerCue(Answer active,byte[] pcm) {
        if (active!=answer || !current(active.id) || active.ended || active.playing()
                || active.synthesis.hasSegments() || active.inFlight!=0 || !frames.isEmpty()
                || weak.holding() || now-vad.last()<320 || turns.deferPlayback(now,false)) {
            if (active==answer && current(active.id)) skipCue(active.id);
            return false;
        }
        // 文字工作线程可能已收到首字，通知还排在本次回调之后。发首帧前取本代请求的实际状态。
        if (!speech.awaitingText(active.id,generation)) {
            skipCue(active.id);
            return false;
        }
        for (int i=0;i<pcm.length;i+=2*SAMPLES) {
            int end=i+2*SAMPLES;
            frames.add(new Frame(Arrays.copyOfRange(pcm,i,end),null,false,
                    end==pcm.length ? Source.CUE_END : Source.CUE));
        }
        FrameTimeline.decision(traceTag,Turn.ACK_BEGIN,active.id,pcm.length/48);
        if (capture.enabled()) capture.event("ack_begin",active.id,now,"",Map.of("durationMs",pcm.length/48));
        play();
        if (active.cue.playing()) return true;
        // 在首帧进入发送前失去播放条件时，不让未播提示残留在正文前面。
        frames.removeIf(frame->frame.source()!=Source.REPLY);
        return false;
    }

    private void cutCue(Answer active) {
        if (!active.cue.withdraw()) return;
        Frame next=frames.peek();
        frames.removeIf(frame->frame.source()!=Source.REPLY);
        FrameTimeline.decision(traceTag,Turn.ACK_CUT,active.id,now);
        capture.mark("ack_cut",active.id,now);
        // 只用在途预算内最后一个位置平滑收声。队列已空时不补发，不碰正文和其他代次。
        if (active.inFlight<MAX_IN_FLIGHT && next!=null && next.source()!=Source.REPLY && current(active.id)) {
            byte[] fade=active.cue.fade(next.pcm());
            if (fade!=null && !submitFrame(active,new Frame(fade,null,false,Source.CUE_END))) return;
        }
        finishCue(active);
    }

    private void finishCue(Answer active) {
        if (active.cue.finish()) {
            if (!detectorOffline && !active.started) atd.send(Map.of("type","playing","value",false));
            FrameTimeline.decision(traceTag,Turn.ACK_END,active.id,now);
            capture.mark("ack_end",active.id,now);
            if (active.failureDuringCue!=null && answer==active) retire(active.failureDuringCue==CueFailure.SYNTHESIS);
        }
    }

    private void play() {
        Answer active = answer;
        if (active==null || frames.isEmpty() || active.cue.draining() || !current(active.id)) return;
        int capacity=stopCue && telephone ? active.window.capacity(now,
                active.cue.playing() && now-vad.last()<=20,
                active.started && vad.sustained() && !turns.protectedPlayback()) : MAX_IN_FLIGHT;
        if (active.inFlight>=capacity) return;
        // 首声响起前若用户又开始说话，暂停投递，等识别和 ATD 仲裁。
        if (weak.holding() || turns.deferPlayback(now,active.playing()) || (!active.playing() && now-vad.last()<120)) return;
        // 真正发完一帧才有一个新位置。正常最多三帧，近端连续起声后保留两帧避免继续堆积。
        // 工作台的回调是同步确认，仍由上行每拍只送一帧，不能在回调里续播。
        do {
            Frame frame = frames.remove();
            if (!detectorOffline && !active.playing()) atd.send(Map.of("type","playing","value",true));
            if (frame.source()!=Source.REPLY) active.cue.offer(frame.source()==Source.CUE_END);
            else if (!active.started) {
                active.started=true;
                monitor.event("start",active.id,"");
                monitor.event("release",active.id,"");
                trace("release",now);
            }
            if (!submitFrame(active,frame)) return;
        } while (telephone && active.inFlight<capacity && !frames.isEmpty() && current(active.id));
    }

    private boolean submitFrame(Answer active,Frame frame) {
        active.inFlight++;
        var admission=output.admitModelAudio(generation,frame.pcm(),24000,()->receipt(active,frame));
        if (admission==SpeechBackend.FrameAdmission.QUEUED) return true;
        active.inFlight--;
        if (admission==SpeechBackend.FrameAdmission.CLOSED) {
            // 用户已挂断，不能再投递或补造回执。仍由会话的业务关闭路径取消任务、结算和收尾。
            playbackClosed=true;
            frames.clear();
        } else if (current(active.id)) fail("atd_output_rejected");
        return false;
    }

    private void receipt(Answer active, Frame frame) {
        long sent=System.nanoTime();
        dispatch(()-> {
            if (telephone) {
                long delay=System.nanoTime()-sent;
                active.window.receipt(now,delay);
                FrameTimeline.decision(traceTag,Turn.REFILL,active.id,delay);
            }
            transmitted(active,frame);
        });
    }

    private void transmitted(Answer active, Frame frame) {
        if (answer!=active || !current(active.id)) return;
        active.inFlight--;
        if (frame.source()!=Source.REPLY) {
            echo.sent(frame.pcm(),now);
            if (!active.cue.sent()) {
                FrameTimeline.decision(traceTag,Turn.ACK_SENT,active.id,now);
                if (capture.enabled()) capture.event("ack_sent",active.id,now,"",Map.of("generation",generation));
            }
            active.cue.receipt(frame.pcm());
            finishCue(active);
            play();
            return;
        }
        if (!active.soundSent && !silent(frame.pcm())) {
            active.soundSent=true;
            speech.delivery(active.id,true);
        }
        if (active.evidence.frame()) {
            if (telephone) FrameTimeline.decision(traceTag,Turn.REPLY_SENT,active.id,now);
            monitor.trace("first_sent",now,now,active.id);
        }
        if (active.evidence.audible(frame.meaningful(),frame.pcm())) monitor.trace("first_content",now,now,active.id);
        synthesizeNext(active);
        active.lastActivity = System.nanoTime();
        if (telephone) echo.sent(frame.pcm(),now);
        else vad.transmitted(PcmResampler.convert(frame.pcm(),24000,16000));
        if (frame.sentence()!=null) {
            active.heard.append(frame.sentence());
            monitor.event("text.delta",active.id,frame.sentence());
            if (capture.enabled()) capture.event("sentence_sent",active.id,now,
                    playbook == null ? frame.sentence() : "",Map.of("generation",generation));
            trace("sentence_sent",now);
        }
        completeIfDrained();
        // 只在原回答仍有效时续送。代次变化、人工保持、暂缓让话和结束均保留原有边界。
        if (telephone && answer==active) play();
    }

    // 仅判断整段数字静音，低音量、前导空白和正常句间停顿仍按原样发送。
    private static boolean silent(byte[] pcm) {
        for (byte value:pcm) if (value!=0) return false;
        return true;
    }

    private void synthesisFailed(Turn reason) {
        if (telephone) FrameTimeline.decision(traceTag,reason,answer.id,now);
        if (reason==Turn.SILENT) capture.mark("silent",answer.id,now);
        monitor.trace("synthesis_failed",now,now,answer.id);
        failedReply(CueFailure.SYNTHESIS);
    }

    private void emptyReply() {
        if (telephone) FrameTimeline.decision(traceTag,Turn.EMPTY,answer.id,now);
        capture.mark("empty",answer.id,now);
        monitor.trace("recovery_needed",now,now,answer.id);
        failedReply(CueFailure.EMPTY);
    }

    private void failedReply(CueFailure reason) {
        Answer active=answer;
        // 只保留已开口、尚无任何正文入队的短语。拒绝迟到正文，来电插话和故障通知仍可抢占。
        if (!active.firstPcm && active.cue.playing() && active.cue.voiced()) active.failureDuringCue=reason;
        speech.delivery(active.id,false);
        if (active!=answer || active.failureDuringCue!=null) return;
        boolean synthesis=reason==CueFailure.SYNTHESIS;
        if (active.playing()) cancelOutput(synthesis?"synthesis failed":"empty reply");
        else retire(synthesis);
    }

    private void completeIfDrained() {
        if (answer==null || !answer.ended || answer.inFlight>0 || !answer.synthesis.drained() || !frames.isEmpty()) return;
        if (!answer.started) { emptyReply(); return; }
        retire(false);
    }

    private void retire(boolean interrupted) {
        Answer old = answer;
        if (old==null) return;
        if (!interrupted || !weak.canContinue(now)) weak.clear();
        if (waiting!=null) waiting.cancel();
        answer = null;
        frames.clear();
        if (interrupted) speech.cancel(old.id,false);
        else speech.retire(old.id);
        lastAnswerEnd=!interrupted && old.started ? now : -1;
        if (playbook == null) dialogue.finished(old.user,old.heard.toString(),interrupted,old.evidence.contentSent());
        if (interrupted) monitor.trace("queue_cleared",now,now,old.id);
        else if (old.started) capture.mark("reply_done",old.id,now);
        capture.mark("utt_end",old.id,now);
        if (!detectorOffline && old.playing()) atd.send(Map.of("type","playing","value",false));
        if (old.started) monitor.event(interrupted?"cancel":"done",old.id,"");
        if (playbook != null && old.prompt != 0) {
            if (!interrupted && old.soundSent && old.expected.contentEquals(old.heard)
                    && generation == allowed.get() && !closed.get()) playbook.sent(old.prompt);
            else playbook.interrupted(old.prompt);
        }
    }

    @Override public boolean replying() { return answer!=null; }
    @Override public boolean audible() { return answer!=null && answer.playing(); }
    @Override public boolean closingReaction(long onset,String text) {
        return lastAnswerEnd>=0 && onset>=lastAnswerEnd && onset-lastAnswerEnd<=640
                && answer==null && dialogue.closingReaction(text);
    }
    @Override public boolean bodyStarted() { return answer!=null && answer.started; }

    @Override public boolean interruptReply(String reason) {
        if (answer==null) return true;
        Answer interrupted=answer;
        if (!cancelOutput("caller speech")) return false;
        if (capture.enabled() && (interrupted.soundSent || interrupted.cue.sent()))
            capture.event("barge",listening,now,"",Map.of("priorTurn",interrupted.id,"reason",reason));
        trace(reason, now);
        return true;
    }

    private boolean cancelOutput(String cause) {
        long advanced = output.interruptIfCurrent(generation,cause);
        if (advanced==0) return false;
        allowed.accumulateAndGet(advanced,Math::max);
        generation = advanced;
        retire(true);
        return true;
    }

    @Override public void resumedAfterHold() {
        // 与前一次 interrupt/reset 同队列，先设回切边界，再接受新音频。
        dispatch(turns::afterHandoff);
    }

    @Override public void discardTelephoneInputBefore(long cutNanos) { cutoff = cutNanos; }

    @Override public void interrupt(long next) {
        allowed.accumulateAndGet(next,Math::max);
        dispatch(()-> {
            if (next<=generation) return;
            if (notice!=null) { notice.interrupt(); return; }
            capture.mark("external_interrupt",answer==null?listening:answer.id,now);
            generation=next;
            turns.reset(now);
            speech.invalidate();
            retire(true);
        });
    }

    @Override public void listen(long epoch, long fromMs) {
        if (telephone) FrameTimeline.decision(traceTag,Turn.LISTEN,epoch,now);
        listening = epoch;
        if (playbook != null) playbook.beginSpeech();
        if (telephone) caller.begin(epoch,answer==null && dialogue.initial());
        if (capture.enabled()) capture.event("listen",epoch,now,"",Map.of("fromMs",fromMs,"weak",false,"overlap",audible()));
        speech.listen(epoch,fromMs,audible(),false);
    }

    @Override public void listenWeak(long epoch, long fromMs) {
        listening=epoch;
        if (playbook != null) playbook.beginSpeech();
        if (telephone) caller.begin(epoch,false);
        if (capture.enabled()) capture.event("listen",epoch,now,"",Map.of("fromMs",fromMs,"weak",true,"overlap",true));
        speech.listen(epoch,fromMs,true,true);
    }

    @Override public void endWindow(long epoch) { caller.finish(epoch); speech.endWindow(epoch); }

    @Override public void resumeRecognition(long epoch) {
        speech.resume(epoch);
    }

    @Override public void recognize(long epoch, long end, boolean terminal) {
        if (telephone && terminal) FrameTimeline.decision(traceTag,Turn.FINAL,epoch,end);
        if (terminal) capture.mark("asr_request",epoch,end);
        speech.recognize(epoch,end,terminal);
    }

    private void call(Action method, long epoch, String text,boolean measurementConflict) {
        var request = new LinkedHashMap<String,Object>();
        request.put("text",text);
        if (contextFocus) request.put("flow_aware",true);
        if (measurementConflict) request.put("measurement_conflict",true);
        AtdDialogue.Request context = dialogue.request(text);
        dialogue.describe(request,context);
        // 准备和提交使用同一份回执条件。只传布尔信号，不把没发完的句子塞进历史。
        if ((focusAfterAudio || replyHead) && dialogue.interruptedAfterAudio(context)) {
            if (focusAfterAudio) request.put("focus_after_audio",true);
            if (replyHead) request.put("reply_head",true);
            if (method!=Action.PREPARE) trace("followup_after_audio",now);
        }
        if (method!=Action.PREPARE) {
            trace("goal_"+request.get("transition"),now);
            dialogue.accept(context);
            if (!context.update().event().isEmpty()) trace(context.update().event(),now);
        }
        speech.reply(method,epoch,generation,now,request);
    }

    @Override public void prepare(long epoch, String text) {
        if (playbook != null) return;
        if (telephone) FrameTimeline.decision(traceTag,Turn.DRAFT,epoch,now);
        trace("draft",now);
        call(Action.PREPARE,epoch,text,false);
    }

    @Override public void waitForUser() {
        if (playbook != null) playbook.paused();
        else dialogue.pause();
    }

    @Override public void discard(long epoch) {
        if (telephone) FrameTimeline.decision(traceTag,Turn.WITHDRAW,epoch,now);
        trace("withdraw",now);
        speech.cancel(epoch,true);
    }

    @Override public void commit(long epoch, String text, boolean reuse) {
        commit(epoch,text,reuse,false);
    }

    @Override public void clarifyMeasurement(long epoch,String text) {
        commit(epoch,text,false,true);
    }

    private void commit(long epoch,String text,boolean reuse,boolean measurementConflict) {
        if (generation != allowed.get() || closed.get()) return;
        if (telephone) caller.accepted(epoch,text,!measurementConflict,now);
        if (playbook != null) {
            if (capture.enabled()) capture.event("commit",epoch,now,"",Map.of("generation",generation));
            if (telephone) FrameTimeline.decision(traceTag,Turn.COMMIT,epoch,now);
            if (answer != null && !cancelOutput("playbook speech")) return;
            playbook.commit(measurementConflict ? "" : text);
            return;
        }
        output.transcript(generation,text);
        if (telephone) FrameTimeline.decision(traceTag,Turn.COMMIT,epoch,now);
        answer = new Answer(epoch,text);
        if (capture.enabled()) capture.event("commit",epoch,now,text,
                Map.of("reuseRequested",reuse,"measurementConflict",measurementConflict,"generation",generation));
        trace(reuse?"commit_draft":"commit_final",now);
        boolean canWait=waiting!=null && telephone && !measurementConflict && lastNearNs>0
                && dialogue.mayOfferCue(text);
        call(reuse?Action.COMMIT:Action.START,epoch,text,measurementConflict);
        if (canWait && current(epoch)) {
            Answer active=answer;
            long quietMs=(System.nanoTime()-lastNearNs)/1_000_000L;
            boolean armed=waiting.arm(text,quietMs,clip->offerCue(active,clip),reason->{
                if (active==answer && current(epoch)) {
                    capture.mark(switch(reason) {
                        case NO_CHOICE -> "ack_none";
                        case UNAVAILABLE -> "ack_unavailable";
                        case LATE -> "ack_late";
                    },epoch,now);
                }
            });
            if (armed) {
                FrameTimeline.decision(traceTag,Turn.ACK_QUERY,epoch,now);
                if (capture.enabled()) capture.event("ack_query",epoch,now,"",
                        Map.of("afterMs",waiting.afterMs(),"quietMs",quietMs));
            }
        }
    }

    @Override public void trace(String kind, long position) {
        long owner = switch (kind) {
            case "release", "tts_request", "tts_audio", "sentence_sent", "llm_first" ->
                    answer==null ? listening : answer.id;
            default -> listening;
        };
        if (telephone) {
            Turn point=switch (kind) {
                case "eot_dynamic" -> Turn.DYNAMIC;
                case "eot_dynamic_low" -> Turn.DYNAMIC_LOW;
                case "eot_dynamic_guarded" -> Turn.GUARDED;
                case "turn_end" -> Turn.EOT;
                case "last_voice" -> Turn.LAST_VOICE;
                case "playback_paused" -> Turn.PAUSE_OK;
                case "playback_resumed" -> Turn.RESUME_OK;
                case "atd_speak" -> Turn.SPEECH_VOTE;
                case "atd_taken" -> Turn.TAKE_VOTE;
                case "responsive_atd" -> Turn.PAUSE_VOICE;
                case "responsive_asr" -> Turn.PAUSE_WORDS;
                case "pending_address", "keep_speaking", "atd_backchannel", "closing_ack" -> Turn.BACKCHANNEL;
                case "asr_partial" -> Turn.PART_TEXT;
                case "overlap_short" -> Turn.SHORT_TEXT;
                case "eot_low" -> Turn.LOW_END;
                case "eot_release" -> Turn.HOLD_RELEASE;
                case "floor_taken" -> Turn.FLOOR_TAKEN;
                default -> null;
            };
            if (point!=null) FrameTimeline.decision(traceTag,point,owner,position);
        }
        monitor.trace(kind,position,now,owner);
    }

    private void fail(String reason) {
        if (closed.get()) return;
        capture.failed(reason,answer==null?listening:answer.id,now);
        status = SpeechStatus.unavailable(reason);
        if (telephone) FrameTimeline.decision(traceTag,Turn.FAILED,listening,now);
        monitor.failed(reason);
        close();
    }

    @Override public void close() {
        if (!closed.compareAndSet(false,true)) return;
        try {
            var timer=check;
            if (timer!=null) timer.cancel(false);
            if (playbook != null) playbook.close();
            onsetTimer.close();
            caller.close();
            if (ten!=null) ten.close();
            if (waiting!=null) waiting.close();
            if (atd!=null) atd.close();
            if (speech!=null) speech.close();
        } finally {
            loop.shutdownNow();
            capture.finish();
        }
    }
}
