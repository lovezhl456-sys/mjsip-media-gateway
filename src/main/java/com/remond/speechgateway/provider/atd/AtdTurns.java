package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.JsonNode;
import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.regex.Pattern;

/** 只有通话事件循环可以推进本轮。ASR 和 ATD 提供独立证据，共用一次定稿、一次交付。 */
final class AtdTurns {
    interface Sink {
        default long inputTime() { return 0; }
        default long ordinaryVersion(String text) { return -1; }
        default boolean closingReaction(long onset,String text) { return false; }
        default boolean quietSince(long lastSpeech) { return false; }
        default boolean speechStarting() { return false; }
        default boolean faintSpeechStarting() { return false; }
        default boolean checkAddress() { return false; }
        default boolean vadSupportsPause() { return false; }
        default Addressee.Target target(String text) { return Addressee.Target.UNKNOWN; }
        default boolean softEnding() { return false; }
        default long commitVersion(String text) { return ordinaryVersion(text); }
        default void checkVoiceAfter(long delayMs,Runnable task) { task.run(); }
        default void cancelVoiceCheck() {}
        boolean replying();
        boolean audible();
        default boolean bodyStarted() { return audible(); }
        boolean interruptReply(String reason);
        void listen(long epoch, long fromMs);
        default void listenWeak(long epoch,long fromMs) { listen(epoch,fromMs); }
        void recognize(long epoch, long endMs, boolean terminal);
        void resumeRecognition(long epoch);
        default void endWindow(long epoch) {}
        void prepare(long epoch, String text);
        void discard(long epoch);
        void commit(long epoch, String text, boolean reuse);
        default void clarifyMeasurement(long epoch,String text) { commit(epoch,text,false); }
        void trace(String kind, long value);
        void waitForUser();
    }

    private static final Pattern RISK = Pattern.compile(
            "(?iu)\\b(?:transfer|pay|cancel|purchase|delete|refund|password|confirm|never mind|don't)\\b|转账|支付|取消|撤销|删除|不要|密码|确认办理");
    private static final Pattern OPEN = Pattern.compile(
            "(?iu)(?:\\b(?:and|but|because|let me|wait|hang on|hold on|um|uh|actually)|还有|我想|等一下|等等|然后|不对|改成|是这样的|[，,、…-])\\s*[.。!?！?]*$");
    private final Sink sink;
    record FollowUp(boolean earlyPause, boolean earlyRefresh, boolean confirmedEnd, boolean tailCheck,
                    boolean localDraft, boolean responsivePause) {
        FollowUp(boolean pause,boolean refresh,boolean confirmed,boolean tail,boolean local) {
            this(pause,refresh,confirmed,tail,local,false);
        }
        FollowUp(boolean pause,boolean refresh,boolean confirmed,boolean tail) { this(pause,refresh,confirmed,tail,false); }
        FollowUp(boolean pause,boolean refresh,boolean confirmed) { this(pause,refresh,confirmed,false); }
        static final FollowUp OFF = new FollowUp(false,false,false);
    }

    private final boolean prefetch, fast, earlyRefresh, confirmedEnd, tailCheck, localDraft;
    // 只容许末尾两个 20 ms 帧尚待核验。更早的周期识别可能缺失完整音节。
    private static final long PREVIEW_TAIL_MS = 40;
    private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
    private static final Pattern OPEN_ZH = Pattern.compile(
            "(?:就是|比如说?|比方说|还有一个|说到|然后呢|要么|或者|譬如|我觉得|我准备|请帮我|麻烦你|我需要)$");
    private static final Pattern UNSAFE_END = Pattern.compile(
            "(?:\\d|[零〇一二三四五六七八九十两幺]|号码|编号|地址|密码|改到|换成|改为|不是|以及|包括|还有)$");
    private long serial, epoch, start, lastAtd, lastSpeech = -2000, previousEnd, begin = -1;
    private long committedAt=-1;
    private long eager = -1, terminal = -1, requested = -1, covered = -1, revision = -1;
    private final OverlapFloor floor;
    private final EndHold hold;
    private final EndEvidence evidence;
    private final AsrEndpoint asr;
    private final TenEvidence ten;
    private final QuestionTiming timing;
    private record VoiceCheck(long owner,long end,long version) {}
    private VoiceCheck pendingVoice;
    private boolean checkOnset;
    private long firstAt=-1, draftVersion=-1;
    private boolean firstRefreshed, firstBlocked, protectedHint, stableDraft, stableEnd, conflictingEnd, checkedEnd;
    private long fastAt = -1, questionAt = -1, refreshedTail = -1;
    private boolean checkQuestion, rechecked, yielded, draftAfterOnset, latePreparation;
    private static final Pattern EXACT_DETAIL=Pattern.compile(
            "(?:[0-9零〇一二三四五六七八九十两幺百千万亿]+(?:月|日|号|点|时|分|元|块|万|公里|个)|星期|周[一二三四五六日天]|"
            + "日期|改成|改为|更正|换成|金额|价钱|电话|账号|地址|订单|密码|编号|号码|验证码|预订|预约)");
    private static final Pattern QUESTION=Pattern.compile(
            "(?:吗|呢|么|怎么办|怎么做|怎么样|多久|多少|多长时间|多远|哪里|几次|几点)[。？?！!]*$|[？?]$");
    private String partial = "", draft = "", confirmed;
    private boolean measurementConflict;
    private int repeats;
    private boolean opened, attempted, silentNext, weakWindow, detectorEvidence;
    private boolean afterHandoff, recoveringEnd, extendedWait;
    private int silentTicks;

    void afterHandoff() {
        afterHandoff = true;
    }

    AtdTurns(Sink sink, boolean prefetch) {
        this(sink,prefetch,true,true);
    }

    AtdTurns(Sink sink, boolean prefetch, boolean eot, boolean overlapSignals) {
        this(sink,prefetch,eot,overlapSignals,false);
    }

    AtdTurns(Sink sink, boolean prefetch, boolean eot, boolean overlapSignals, boolean fast) {
        this(sink,prefetch,eot,overlapSignals,fast,false);
    }

    AtdTurns(Sink sink, boolean prefetch, boolean eot, boolean overlapSignals, boolean fast, boolean latency) {
        this(sink,prefetch,eot,overlapSignals,fast,latency,FollowUp.OFF);
    }

    AtdTurns(Sink sink, boolean prefetch, boolean eot, boolean overlapSignals, boolean fast, boolean latency,
             FollowUp followUp) {
        this(sink,prefetch,eot,overlapSignals,fast,latency,followUp,QuestionTiming.OFF);
    }

    AtdTurns(Sink sink, boolean prefetch, boolean eot, boolean overlapSignals, boolean fast, boolean latency,
             FollowUp followUp, QuestionTiming timing) {
        this(sink,prefetch,eot,overlapSignals,fast,latency,followUp,timing,TurnMode.REQUIRED);
    }

    AtdTurns(Sink sink, boolean prefetch, boolean eot, boolean overlapSignals, boolean fast, boolean latency,
             FollowUp followUp, QuestionTiming timing, TurnMode mode) {
        this(sink,prefetch,eot,overlapSignals,fast,latency,followUp,timing,mode,null);
    }

    AtdTurns(Sink sink, boolean prefetch, boolean eot, boolean overlapSignals, boolean fast, boolean latency,
             FollowUp followUp, QuestionTiming timing, TurnMode mode,TenEvidence ten) {
        this.ten=ten;
        asr=mode==TurnMode.REQUIRED ? null : new AsrEndpoint(mode==TurnMode.ASR);
        this.timing=fast && latency && prefetch ? timing : QuestionTiming.OFF;
        evidence=this.timing.dynamicEnd() ? new EndEvidence() : null;
        tailCheck=fast && latency && followUp.tailCheck();
        localDraft=tailCheck && followUp.localDraft();
        earlyRefresh=tailCheck || fast && latency && followUp.earlyRefresh();
        confirmedEnd=fast && latency && followUp.confirmedEnd();
        this.sink = sink;
        this.prefetch = prefetch;
        this.fast = fast;
        hold = new EndHold(eot);
        floor = new OverlapFloor(sink,overlapSignals,latency,followUp.earlyPause(),followUp.responsivePause());
    }

    boolean deferPlayback(long now,boolean playing) {
        // 需要有不同覆盖的稳定主稿，后续仍接收定稿、改口和叫停。启动正文前再核对近端实际静音。
        if (!playing && opened && repeats>=2 && covered>=lastSpeech && lastSpeech>=start
                && floor.resumeWaitingBody(now,lastSpeech,lastAtd,
                        asr!=null && asr.alone() && asr.hasQuiet(lastSpeech,now,640) && asr.stable(lastSpeech,now),
                        sink.quietSince(lastSpeech) && !sink.speechStarting() && !sink.faintSpeechStarting()))
            return false;
        return floor.block(now,lastSpeech,playing,opened,partial,lastAtd);
    }

    boolean voicedAt(long position) { return lastSpeech==position; }

    void voice(long now) {
        if (ten!=null) {
            if (ten.holding()) {
                sink.trace("ten_resumed",now);
                resume();
            } else ten.reset();
        }
        if (evidence!=null) evidence.clear();
        refreshedTail=-1;
        if (now-lastSpeech > 250) begin = now-60;
        lastSpeech = now;
        if (pendingVoice!=null) sink.trace("end_voice_resumed",now);
        if (pendingVoice!=null || questionAt>=0 || firstAt>=0) resume();
        if (epoch == 0) listen(Math.max(previousEnd, begin-160));
        floor.voice(now);
        if (eager >= 0 && now > eager+100) resume();
        if (terminal >= 0 && (recoveringEnd || now > terminal+120 || asr!=null && (asr.ownsEnd() || asr.alone()))) resume();
        silentTicks = 0;
    }

    void detectorLost() {
        if (asr==null) return;
        asr.detectorLost();
        if (ten!=null) ten.reset();
        // 判停后的首几帧可能已在通道中。检测器退出后不会再有 resumed 事件，不能沿用旧终点。
        if (terminal>=0 && lastSpeech>terminal) resume();
    }

    long consumedThrough() {
        return asr==null ? 0 : asr.ownsEnd() ? Math.max(previousEnd,terminal) : previousEnd;
    }

    // 近端时钟只由本通已经接收的 PCM 帧推进。没有 ATD 事件时也能听完、请求定稿和结束等待。
    void inputFrame(long now,double level) {
        // 由真实媒体帧推进额外等待，不能等下一拍 ATD 或人为补造静音。
        if (ten!=null && ten.holding() && epoch!=0 && now==sink.inputTime()) {
            if (!sink.speechStarting() && !sink.faintSpeechStarting()) complete(now);
            return;
        }
        if (asr==null || epoch==0 || now!=sink.inputTime()) return;
        boolean rising=sink.speechStarting() || sink.faintSpeechStarting();
        asr.frame(now,lastSpeech,rising,level);
        // 判轮器只报静音时，已经由识别触发暂停、且主转写随后又向前推进，可独立申请接话。
        // 仍由同一个发言权检查处理附和、旁话、语义不全和音频覆盖。
        if (!opened && !partial.isBlank() && (!floor.active() || covered>=start+600
                && !protectedHint && (asr.alone() || !detectorEvidence && floor.recognitionAdvanced(now,covered))
                && floor.independentRequest(partial,lastSpeech,false))) {
            opened=true;
            sink.trace("asr_open",covered);
            if (floor.active() && !floor.protectedSpeech()) takeFloor(covered);
        }
        if (rising || now<=lastSpeech || pendingVoice!=null) return;
        if (terminal>=0 && (asr.ownsEnd() || asr.alone())) {
            if (confirmed!=null) {
                if (hold.release(now)) sink.trace("eot_release",now);
                complete(now);
            }
            return;
        }
        if (lastSpeech<start || now-lastSpeech<AsrEndpoint.MIN_QUIET_MS) return;
        boolean guarded=weakWindow || sink.softEnding() || protectedHint;
        boolean clean=!guarded && asr.stable(lastSpeech,now) && !floor.active() && !sink.replying()
                && !conflictingEnd && !measurementConflict && !afterHandoff && !recoveringEnd
                && sink.quietSince(lastSpeech) && safeToRefresh();
        // 对语气较复杂的咨询或完整讲解请求，须三次覆盖相同，且任务没有修订。只请求定稿。
        boolean safe=clean && (AsrEndpoint.ordinary(partial) || terminal<0 && asr.reviewable(lastSpeech,now,partial)
                && sink.ordinaryVersion(partial)>=0);
        var decision=asr.decide(now,lastSpeech,safe,guarded);
        if (decision==AsrEndpoint.Decision.LISTEN) return;
        if (terminal>=0) {
            // ATD 已经请求过定稿时只能使用原回执。ASR 一致且已听足静音才可停止可选等待。
            if (decision==AsrEndpoint.Decision.STABLE && confirmed!=null && confirmed.equals(partial)
                    && !draft.isBlank() && draft.equals(confirmed) && safeEnd() && hold.holding(lastAtd)) {
                asr.claim();
                sink.trace("asr_confirm",now);
                hold.confirm(now);
                if (hold.release(now)) sink.trace("eot_release",now);
                complete(now);
            }
            return;
        }
        // 静音只说明可以取定稿。原答尚在播放时，不能用它代替开轮或接话证据。
        asr.claim();
        hold.reset();
        terminal=now;
        checkOnset=true;
        sink.trace("last_voice",lastSpeech);
        sink.trace(decision==AsrEndpoint.Decision.STABLE ? "asr_end_stable":"asr_end_safe",now);
        sink.trace("turn_end",now);
        requestFinal();
    }

    // 定稿恰好赶上近端起声。帧尾弱起音只允许再看一帧，不计作有效发声。
    private boolean waitForOnset(long now) {
        if (!checkOnset || now!=terminal || clock(now)-terminal>=320 || lastSpeech<start || lastSpeech>=terminal
                || weakWindow || floor.active() || sink.replying()) return false;
        boolean faint=sink.faintSpeechStarting();
        if (!faint && !sink.speechStarting()) return false;
        long version=sink.commitVersion(confirmed);
        if (version<0) return false;
        checkOnset=false;
        var check=new VoiceCheck(epoch,terminal,version);
        pendingVoice=check;
        sink.trace("end_voice_pending",sink.inputTime());
        // 同拍出现微弱起音时，回调定时器可能先于三帧上行一起被唤醒。没有输入不算静音。
        // 下一帧静音立即解除。只有断流才等到上限，给拥塞后成批到达的上行帧留出余量。
        boolean delayed=faint && timing.measuredEnd();
        long deadline=delayed ? Math.clamp(320-(clock(now)-terminal),60,220) : 60;
        sink.checkVoiceAfter(deadline,()->{
            // 已见一两帧强音，给续声留出本判轮周期剩余的时间。只许追加一次，断流也有界。
            if (faint && pendingVoice==check && sink.speechStarting())
                sink.checkVoiceAfter(delayed ? 320-deadline : 20,()->releaseVoice(check,true));
            else releaseVoice(check,true);
        });
        return true;
    }

    void quietFrame() {
        if (pendingVoice!=null) releaseVoice(pendingVoice,false);
    }

    void quietFrame(double level) {
        floor.softFrame(sink.inputTime(),level);
        quietFrame();
        if (evidence==null || epoch==0) return;
        long input=sink.inputTime();
        evidence.frame(input,level,sink.faintSpeechStarting());
        if (terminal>=0 && confirmed!=null && evidence.ready(input)) complete(lastAtd);
    }

    private void clearVoiceCheck() {
        if (pendingVoice!=null) sink.cancelVoiceCheck();
        pendingVoice=null;
    }

    private void releaseVoice(VoiceCheck check,boolean timeout) {
        if (pendingVoice!=check || epoch!=check.owner() || terminal!=check.end() || confirmed==null
                || check.version()!=sink.commitVersion(confirmed)) return;
        clearVoiceCheck();
        sink.trace(timeout?"end_voice_timeout":"end_voice_released",sink.inputTime());
        complete(lastAtd);
    }

    // 初次来电没有被打断的前一轮。先补齐停声后的音频窗口，绝不沿用本机追问的单稿例外。
    void quietFirst(long now) {
        long quiet=now-lastSpeech;
        if (!timing.firstQuestion() || attempted || !opened || epoch==0 || terminal>=0 || eager>=0
                || afterHandoff || yielded || weakWindow || floor.active() || floor.protectedSpeech() || sink.replying()
                || lastSpeech<start+360 || quiet<60 || quiet>420 || partial.isBlank() || partial.length()>96
                || !HAN.matcher(partial).find()) return;
        if (firstAt<0) {
            if (quiet>300) return;
            if (protectedHint || QuestionTiming.field(partial) || RISK.matcher(partial).find()) {
                if (!firstBlocked) sink.trace("first_blocked",lastSpeech);
                firstBlocked=true;
                return;
            }
            firstAt=now;
            sink.trace("first_check",lastSpeech);
            if (covered<now) sink.recognize(epoch,now,false);
        }
        refreshFirst(now);
        considerDraft();
    }

    private void refreshFirst(long now) {
        // 复核允许识别端复用相同 PCM，但必须确实收到了新帧。同一覆盖位置的重复回调不算第二票。
        if (firstAt<0 || firstRefreshed || attempted || repeats!=1 || covered<firstAt || now-covered<20
                || now-lastSpeech<100 || now-lastSpeech>420 || terminal>=0 || eager>=0
                || protectedHint || !QuestionTiming.ordinary(partial)) return;
        firstRefreshed=true;
        sink.recognize(epoch,now,false);
    }

    private boolean canCheckQuestion() {
        return prefetch && fast && !attempted && opened && epoch!=0 && terminal<0 && eager<0
                && lastSpeech>=start+360 && !sink.replying() && !floor.active() && !floor.protectedSpeech()
                && partial.length()<=180 && HAN.matcher(partial).find();
    }

    // 让话后的第一帧只申请本机转写（与本地单稿起草独立），不设置 questionAt，不改变起草、定稿或放音的门槛。
    void refreshTail(long now,double level) {
        // 普通窗口在 AudioHistory 中只裁掉平均幅度不超过 55 的帧。有新内容仍按原时机复核。
        if (refreshedTail>=0 && now>refreshedTail && level>=56) refreshedTail=-1;
        if (!tailCheck || now-lastSpeech!=20 || refreshedTail>=0 || questionAt>=0 || covered>=lastSpeech
                || weakWindow || protectedHint || afterHandoff || !sink.quietSince(lastSpeech) || !canCheckQuestion()
                || RISK.matcher(partial).find() || TaskState.bookingPrefix(partial)
                || TurnIntent.of(partial,true)!=TurnIntent.FOLLOW_UP) return;
        refreshedTail=now;
        sink.trace("tail_refresh",lastSpeech);
        sink.recognize(epoch,now,false);
    }

    // 只核对已让话的普通中文追问。并行准备可以撤销，不能触发提交或发声。
    void quietQuestion(long now,boolean shorten) {
        long quiet=now-lastSpeech;
        if (quiet<(tailCheck ? 40 : 60) || (quiet>420 && questionAt>=0)) return;
        if (questionAt<0 && quiet>300 && (evidence==null || !evidence.stableAfterSpeech(lastSpeech,covered,now))) return;
        if (!canCheckQuestion()) return;
        if (questionAt>=0) {
            // 单帧噪声消退后按当前识别结果重验，持续发声则由 resume 清空。
            if (draftAfterOnset && !sink.speechStarting() && !sink.faintSpeechStarting()) {
                draftAfterOnset=false;
                if (!protectedHint) considerDraft();
                if (attempted) return;
            }
            // 首份完整问句若恰好与周期识别覆盖同一帧，不能当两票。再取一次更新的真实窗口，
            // 无新增语音时由识别端精确复用原 PCM，避免等下个 360 ms 周期。
            if (!rechecked && earlyRefresh && !weakWindow && repeats==1 && covered>=questionAt
                    && now-covered>=(tailCheck ? 20 : 60) && quiet>=(tailCheck ? 100 : 140) && completeQuestion() && safeToRefresh()) {
                rechecked=true;
                sink.recognize(epoch,now,false);
            }
            return;
        }
        if (quiet>300) {
            if (!tailCheck || weakWindow || protectedHint || afterHandoff || recoveringEnd
                    || sink.inputTime()!=now || sink.speechStarting() || sink.faintSpeechStarting() || !sink.quietSince(lastSpeech)
                    || !questionText()
                    || RISK.matcher(partial).find() || MandarinTurnPolicy.unfinished(partial)
                    || ReplyPolicy.protectedQuestion(partial) || ReplyPolicy.needsMeasurementCheck(partial)) return;
            // 无需再拉识别，也不能授权提前发声。实际关轮和来电再起声仍走原仲裁。
            sink.trace("stable_followup",now);
        } else if (quiet<180 && (!earlyRefresh || weakWindow || !safeToRefresh())) return;
        questionAt=refreshedTail>=0 ? refreshedTail : now;
        if (tailCheck) sink.trace("tail_check",lastSpeech);
        // 补回私有准备的机会，不能顺带让一拍或三拍确认提前结束。
        latePreparation=quiet>300;
        checkQuestion=shorten && !latePreparation;
        if (refreshedTail<0 && (covered<lastSpeech || repeats<2)) sink.recognize(epoch,now,false);
        considerDraft();
    }

    private boolean safeToRefresh() {
        return !RISK.matcher(partial).find() && !EXACT_DETAIL.matcher(partial).find()
                && !TaskState.bookingPrefix(partial) && !MandarinTurnPolicy.unfinished(partial);
    }

    private boolean completeQuestion() {
        return questionAt>=0 && terminal<0 && eager<0 && covered>=lastSpeech && !floor.active()
                && (!earlyRefresh || clock(covered)-lastSpeech>=180 || safeToRefresh())
                && (questionText() || tailCheck && !weakWindow && !afterHandoff && !protectedHint
                    && !measurementConflict && safeToRefresh() && sink.quietSince(lastSpeech)
                    && TurnIntent.of(partial,true)==TurnIntent.FOLLOW_UP && QuestionTiming.instruction(partial)
                    && sink.ordinaryVersion(partial)>=0);
    }

    private boolean questionText() {
        return partial.length()>=5 && partial.length()<=180 && QUESTION.matcher(partial).find()
                && !UNSAFE_END.matcher(TurnIntent.words(partial)).find()
                && TurnIntent.of(partial,true)==TurnIntent.FOLLOW_UP && !TaskState.bookingPrefix(partial);
    }

    boolean protectedPlayback() { return floor.protectingPlayback(); }

    void softVoice(long now, long onset) {
        if (epoch==0) {
            if (!sink.audible()) return;
            epoch=++serial;
            start=Math.max(previousEnd,onset-160);
            floor.begin(true);
            floor.soft();
            weakWindow=true;
            sink.listenWeak(epoch,start);
            sink.trace("weak_candidate",onset);
        }
        // 只能延续同一个弱音窗口。已确认附和不撤销正在播的回答。
        if (floor.protectingPlayback()) return;
        voice(now);
    }

    void afterBreath(long now) {
        if (!floor.active() || floor.protectedSpeech() || floor.defer(now) || !sink.audible()) return;
        if (!sink.interruptReply("near_request")) return;
        yielded=true;
        fastAt=now;
        opened=true;
        floor.taken(now);
    }

    private void listen(long from) {
        epoch = ++serial;
        start = Math.max(0,from);
        long elapsed=sink.inputTime()-committedAt;
        floor.begin(sink.replying(),committedAt>=0 && elapsed>=0 && elapsed<=320);
        sink.listen(epoch, start);
    }

    void tick(JsonNode tick) {
        tick(tick,true);
    }

    void tick(JsonNode tick,boolean current) {
        long end = tick.path("end_ms").asLong();
        if (end != lastAtd+320) throw new IllegalStateException("ATD 采样序号不连续");
        lastAtd = end;
        if (!current) return;
        // ASR 已锁定本次定稿。保留真实判轮时标，禁止同一段迟到的开轮或结束事件再提交一次。
        if (asr!=null && (asr.ownsEnd() || end<=previousEnd || epoch!=0 && end<=start)) return;
        String token = tick.path("token").asText();
        if (asr!=null && epoch!=0 && !"silent".equals(token)) detectorEvidence=true;
        if (evidence!=null && terminal>=0 && end>terminal) evidence.tick(token);
        if (eager>=0 && !token.equals("silent") && !token.equals("turn_end") && !token.equals("eager"))
            conflictingEnd=true;
        if (terminal >= 0 && end > terminal && (hold.continued(token)
                || (recoveringEnd && !token.equals("silent") && !token.equals("turn_end")))) resume();
        if (epoch != 0 && terminal < 0) floor.observe(token,end,clock(end),partial);
        for (JsonNode e : tick.path("events")) {
            String event = e.path("type").asText();
            if (event.equals("context_reset")) { sink.trace("context_reset", end); continue; }
            if (end <= previousEnd || (epoch != 0 && end <= start)) continue;
            if (event.equals("turn_start")) {
                long origin = Math.max(previousEnd, e.path("start_ms").asLong(end-320)-160);
                if (epoch == 0) listen(origin);
                if (terminal >= 0) resume();
                hold.reset();
                opened = true;
                sink.trace("turn_start", end);
                if (floor.active() && sink.replying()) takeFloor(end);
            }
            if (epoch == 0 || !opened) continue;
            switch (event) {
                case "eager" -> {
                    if (eager < 0 && terminal < 0 && lastSpeech <= end+100) {
                        eager = end;
                        if (firstAt>=0 && !attempted)
                            sink.trace(QuestionTiming.ordinary(partial)?"first_unstable":"first_blocked",end);
                        sink.trace("eager", end);
                        sink.recognize(epoch,end,false);
                        considerDraft();
                    }
                }
                case "resumed" -> resume();
                case "turn_end" -> {
                    boolean realEnd=token.equals("turn_end") && !"timeout".equals(e.path("trigger").asText());
                    boolean pending = hold.begin(end,tick.path("p_eot"),realEnd);
                    if (lastSpeech > end+120) {
                        hold.reopen(lastSpeech);
                        resume();
                        break;
                    }
                    terminal = end;
                    clearVoiceCheck();
                    checkOnset=timing.enabled() && realEnd;
                    if (lastSpeech>=start) sink.trace("last_voice",lastSpeech);
                    sink.trace("turn_end",end);
                    if (floor.active() && floor.confirmedProtection()) { ignore(); return; }
                    if (pending) {
                        sink.trace("eot_hold",end);
                        if (!hold.singleTick(end)) sink.trace("eot_low",end);
                        if (timing.measuredEnd()) {
                            // 快照必须在请求定稿前取得。不能把定稿本身当作第二份稳定的增量识别。
                            stableDraft=!latePreparation && !conflictingEnd && !protectedHint && repeats>=2 && covered>=lastSpeech
                                    && covered<=end && !draft.isBlank() && draft.equals(partial);
                            stableEnd=realEnd && stableDraft;
                            if (evidence!=null && stableEnd)
                                evidence.begin(end,lastSpeech,eager,covered,sink.inputTime(),hold.threeTicks(end),silentNext);
                        }
                    }
                    // 定稿与确认并行。可以准备可撤销的草稿，等待期间不能提交或放音。
                    requestFinal();
                }
                default -> { }
            }
        }
        if (epoch == 0) return;
        if (eager >= 0 && end == eager+320 && token.equals("silent") && terminal < 0) {
            silentNext = true;
            considerDraft();
        }
        if (afterHandoff && terminal < 0 && eager >= 0) {
            silentTicks = token.equals("silent") ? silentTicks + 1 : 0;
            if (canRecoverHandoff(end, token)) {
                // 只补发定稿请求，不能让草稿绕过正式文字确认与续说撤销。
                recoveringEnd = true;
                terminal = end;
                if (token.equals("turn_end")) hold.begin(end, tick.path("p_eot"),true);
                sink.trace("handoff_end_recovered", end);
                requestFinal();
            }
        }
        if (floor.active() && opened && sink.replying()) takeFloor(end);
        // 只在真实判停后缩短额外等待。输入音频比检测快时也必须等下一次真实静音事件。
        if (checkQuestion && questionAt>=0 && terminal>=0 && "silent".equals(token)
                && (!timing.measuredEnd() || settledFollowUp(end))
                && end-terminal>=320 && end-lastSpeech>=960 && !floor.active() && !sink.replying()
                && !draft.isEmpty() && draft.equals(confirmed) && QUESTION.matcher(confirmed).find()
                && TurnIntent.of(confirmed,true)==TurnIntent.FOLLOW_UP && !MandarinTurnPolicy.unfinished(confirmed))
            hold.confirm(end);
        if (hold.release(end)) sink.trace("eot_release",end);
        // 明确叫停或关轮后重新说话，都可能漏掉下一次 turn_start。
        boolean quietAfterRequest = !hold.awaitingRecovery() && fastAt >= 0 && end-fastAt >= 960 && end-lastSpeech >= 960
                && token.equals("silent");
        if (terminal < 0 && (quietAfterRequest || hold.recover(token,end,lastSpeech))) {
            if (quietAfterRequest) hold.reset();
            recoveringEnd=!quietAfterRequest;
            terminal = end;
            sink.trace("recovered_end", end);
            requestFinal();
        }
        // 有近端发声时，连续 silent 只能说明检测器没开轮。不能先于识别自己的保守定稿清掉窗口。
        if (!opened && end-lastSpeech > 1600 && end-start>1920 && (asr==null || lastSpeech<start)) clear();
        complete(end);
    }

    private boolean canRecoverHandoff(long end, String token) {
        if (!opened || epoch == 0 || sink.replying() || floor.active() || !silentNext
                || lastSpeech > eager + 100 || end - lastSpeech < 640 || sink.inputTime() > end + 320) return false;
        // 原始判定已到，只缺派生事件。此前的草稿可能早已因续说撤回，需重新定稿。
        if (token.equals("turn_end")) return true;
        // 连原始判定也未到时，只接受已有稳定、完整、非敏感草稿的长静音。
        if (silentTicks < 5 || draft.isBlank() || !draft.equals(partial) || repeats < 2
                || covered < lastSpeech) return false;
        String words = TurnIntent.words(partial);
        return words.length() >= 4 && !UNSAFE_END.matcher(words).find()
                && !TurnIntent.unfinished(partial) && !RISK.matcher(partial).find();
    }

    private void requestFinal() {
        if (requested == terminal) return;
        requested = terminal;
        sink.recognize(epoch, terminal, true);
    }

    void shortHint(long owner, String type, long through, String text) {
        if (owner==0 || owner!=epoch || through<start || !floor.active()) return;
        long now=clock(through);
        if (sink.inputTime()>0 && through>sink.inputTime()) return;
        if (!text.isBlank() && (through<covered || !floor.shortAsr(text,through,now))) return;
        if (!text.isBlank()) sink.trace("overlap_short",through);
        type=floor.resolveShort(type,text,through,now);
        hint(owner,type,through);
        if (opened && floor.active() && !text.isBlank()) takeFloor(through);
    }

    void hint(long owner, String type, long through) {
        if (owner != epoch || owner == 0 || through<start || !floor.active()) return;
        floor.hint(type,through);
        if (floor.requested()) takeFloor(through);
    }

    private long clock(long at) { return Math.max(at,Math.max(lastAtd,sink.inputTime())); }

    private void takeFloor(long at) {
        if (!floor.shouldTake(opened,partial,at,clock(at))) return;
        boolean fast=floor.requested(), audible=sink.audible();
        if (sink.replying() && !sink.interruptReply(fast ? "near_request" : "turn_start")) return;
        yielded=audible;
        if (fast) {
            fastAt=at;
            opened=true;
        }
        floor.taken(at);
    }

    private void resume() {
        if (ten!=null) ten.reset();
        if (asr!=null) asr.reset();
        if (evidence!=null) evidence.clear();
        clearVoiceCheck();
        checkOnset=false;
        firstAt=draftVersion=-1;
        firstRefreshed=protectedHint=stableDraft=stableEnd=conflictingEnd=checkedEnd=false;
        latePreparation=false;
        recoveringEnd = false;
        silentTicks = 0;
        extendedWait = false;
        long resumedAt=asr!=null && (asr.alone() || terminal>lastAtd) ? sink.inputTime() : lastAtd;
        if (terminal >= 0 || eager >= 0) sink.trace("resumed",resumedAt);
        if (terminal >= 0) {
            hold.reopen(Math.max(lastAtd,lastSpeech));
            sink.resumeRecognition(epoch);
        }
        if (!draft.isEmpty()) sink.trace("draft_continued",resumedAt);
        withdraw();
        rechecked=draftAfterOnset=false;
        refreshedTail = questionAt = terminal = eager = requested = -1;
        confirmed = null;
        measurementConflict=false;
        silentNext = false;
        repeats = 0;
    }

    void result(long owner, long rev, long through, String text, boolean isFinal, String hint) {
        result(owner,rev,through,text,isFinal,hint,false);
    }

    void result(long owner,long rev,long through,String text,boolean isFinal,String hint,boolean conflict) {
        if (owner == 0 || owner != epoch || rev<=revision || (!isFinal && through<covered) || through<start
                || timing.enabled() && sink.inputTime()>0 && through>sink.inputTime()) {
            sink.trace("stale_asr",through);
            return;
        }
        if (isFinal && (terminal < 0 || through != terminal)) {
            sink.trace("stale_final",through);
            return;
        }
        revision = rev;
        text = text.strip();
        boolean same = partial.equals(text);
        if (floor.active() && !"echo".equals(hint)
                && floor.recipient(text,through)==Addressee.Target.BYSTANDER) hint="aside";
        if ("address".equals(hint)) {
            boolean retain=floor.addressed(through,text);
            hint=retain ? "ack" : "unknown";
            if (isFinal && retain) sink.trace("pending_address",through);
        }
        // 同一份旁话的重复识别或缓存定稿不能把保护标签洗掉。只有新覆盖的修订或续说才可重判。
        protectedHint="aside".equals(hint) || "echo".equals(hint) || "ack".equals(hint)
                || protectedHint && (same || through<=covered);
        if (evidence!=null && !isFinal) evidence.partial(through,lastSpeech,same,protectedHint);
        if (asr!=null && !isFinal) asr.transcript(through,lastSpeech,same,!protectedHint && !text.isBlank());
        if (protectedHint && firstAt>=0 && !draft.isEmpty()) withdraw();
        if (!same) {
            if (!draft.isEmpty()) sink.trace("draft_revised",through);
            withdraw();
        }
        if (through>covered || !same) repeats = same ? repeats+1 : 1;
        if (partial.isEmpty() && !text.isEmpty()) sink.trace("asr_first", through);
        if (repeats == 2 && !text.isEmpty() && through > covered) sink.trace("asr_stable", through);
        covered = through;
        partial = text;
        if (isFinal) {
            confirmed=text;
            measurementConflict=conflict;
            if (conflict) {
                sink.trace("measurement_conflict",through);
                withdraw();
            }
        }
        // 短音识别有时先给出“嗯”。同一人接着完整说出改口指令时允许改判。
        if (floor.active() && !"aside".equals(hint) && !"echo".equals(hint)
                && TurnIntent.requestsFloor(text)) hint="request";
        if (floor.active()) hint=floor.resolve(hint,text,through,clock(through));
        floor.transcript(hint,through,isFinal,text,clock(through));
        if (!opened && !isFinal && "unknown".equals(hint) && floor.confirmedCondition(clock(through))) {
            sink.trace("paired_question",through);
            hint="request";
        }
        hint(owner,hint,through);
        if (isFinal && asr!=null && asr.ownsEnd() && !opened && !text.isBlank()
                && (!floor.active() || !protectedHint && floor.independentRequest(text,lastSpeech,true))) {
            opened=true;
            sink.trace("asr_open",through);
        }
        if (opened && floor.active() && !floor.protectedSpeech()) takeFloor(through);
        sink.trace(isFinal ? "asr_final" : "asr_partial", through);
        if (!isFinal && firstAt>=0) refreshFirst(sink.inputTime());
        // 新窗口到达后立即尝试复核。只提前取转写，仍要求两次不同覆盖的相同问句和最终逐字命中。
        // 复核可由识别端同步命中缓存，先置 rechecked，防止回调重入。
        if (tailCheck && !isFinal && questionAt>=0 && !rechecked && !weakWindow && !attempted
                && repeats==1 && covered>=questionAt && clock(covered)-covered>=20
                && clock(covered)-lastSpeech>=100 && clock(covered)-lastSpeech<=420
                && safeToRefresh() && completeQuestion()) {
            long at=sink.inputTime();
            if (at>covered) {
                rechecked=true;
                sink.recognize(epoch,at,false);
            }
        }
        if (ten!=null) {
            if (!tenEligible() || protectedHint || conflict) ten.reset();
            else ten.observe(epoch,lastSpeech,through,text,!isFinal && through>=lastSpeech
                    && (repeats>=2 || eager>=0 && through>=eager));
        }
        if (isFinal) complete(asr!=null && (asr.alone() || asr.ownsEnd()) ? sink.inputTime() : lastAtd);
        else considerDraft();
    }

    // 预判已覆盖且近端停声时，可以把推理与下一拍重叠。没有预判时只利用句末复核的余量。
    // 两条路径都不能提前提交，遇到续说、修订和代次变化仍使用原撤销流程。
    private boolean canOverlapWait() {
        long edge=terminal>=0 ? terminal : eager;
        if (!fast || edge<0 || lastSpeech<start || edge-lastSpeech<160 || covered<edge
                || floor.active() || !HAN.matcher(partial).find()) return false;
        if (terminal>=0 ? confirmed==null || !hold.holding(lastAtd) : lastAtd!=eager) return false;
        String words=TurnIntent.words(partial);
        return words.length()>=4 && !UNSAFE_END.matcher(words).find();
    }

    private boolean waitForCaller(String text) {
        return TurnIntent.of(text,false)==TurnIntent.PAUSE
                || (yielded && lastSpeech>=start && lastSpeech-start<=2200 && TurnIntent.waitAfterYield(text));
    }

    // 只允许零费率本机线路利用临近末音的完整普通问句。复核依旧并行，续说或修订立即撤回。
    // 一个窗口最多一次私有草稿，确认、释放音频与播放回执仍走通用路径。
    private boolean localQuestion() {
        return localDraft && questionAt>=0 && terminal<0 && eager<0 && !weakWindow && !floor.active()
                && covered>=lastSpeech-PREVIEW_TAIL_MS && clock(covered)-lastSpeech>=40 && clock(covered)-lastSpeech<=420
                && questionText() && safeToRefresh();
    }

    private boolean closingReaction(String text) {
        // 同一次起声、无停顿后的二次起声，完整主识别至少两次一致。用户续说即失效。
        return !floor.active() && !weakWindow && !yielded && !afterHandoff && repeats>=2 && covered>=lastSpeech
                && begin>=start && begin-start<=180 && lastSpeech>=begin && lastSpeech-begin<=1200
                && sink.closingReaction(begin,text);
    }

    private void considerDraft() {
        if (!prefetch || attempted || !opened || measurementConflict || sink.replying() || partial.isBlank() || floor.protectedSpeech()) return;
        if (timing.enabled() && tailCheck && protectedHint || closingReaction(partial)) return;
        boolean first=firstAt>=0 && terminal<0 && eager<0;
        if (first) {
            long now=clock(covered);
            if (repeats<2 || covered<firstAt || covered>sink.inputTime() || now-lastSpeech>420
                    || protectedHint || weakWindow || floor.active() || !sink.quietSince(lastSpeech) || !safeToRefresh()
                    || !QuestionTiming.ordinary(partial)) return;
        }
        boolean local=localQuestion();
        if (!first && !local && (repeats<2 || covered<lastSpeech
                || ((terminal>=0 || !silentNext) && !canOverlapWait() && !completeQuestion()))
                || (fast && OPEN_ZH.matcher(TurnIntent.words(partial)).find())
                || (timing.firstQuestion() && !afterHandoff && !weakWindow && !local && !floor.active()
                    && QuestionTiming.openAction(partial))
                // 只抑制字段停顿处的首个猜测。续说可重新起草，不延长端点或最终提交。
                || (fast && terminal<0 && !silentNext && HAN.matcher(partial).find()
                    && TaskState.bookingPrefix(partial))
                || (MandarinTurnPolicy.ENABLED && MandarinTurnPolicy.unfinished(partial))
                || RISK.matcher(partial).find() || OPEN.matcher(partial).find()
                || TurnIntent.unfinished(partial) || waitForCaller(partial)
                || partial.matches(".*\\d(?:[ -]?\\d){1,}[.,，。]?$")) return;
        // 延迟返回的两份相同转写可能刚好碰上续声的前两帧。此时先保留本轮唯一的预取机会。
        if (timing.enabled() && tailCheck && questionAt>=0 && terminal<0 && eager<0
                && (sink.speechStarting() || sink.faintSpeechStarting())) {
            draftAfterOnset=true;
            return;
        }
        if (first || timing.measuredEnd()) draftVersion=sink.ordinaryVersion(partial);
        if (first && draftVersion<0) return;
        attempted = true;
        draft = partial;
        if (first) sink.trace("first_ready",covered);
        if (local && (repeats<2 || covered<lastSpeech)) sink.trace("local_question",covered);
        sink.prepare(epoch,partial);
    }

    private boolean safeEnd() {
        return !weakWindow && !afterHandoff && !recoveringEnd && !protectedHint && lastSpeech>=start+360
                && !floor.active() && !floor.protectedSpeech() && !sink.replying() && safeToRefresh()
                && draftVersion>=0 && sink.quietSince(lastSpeech) && draftVersion==sink.ordinaryVersion(confirmed);
    }

    // 晚关轮时允许保留原有追问速度。草稿、真实定稿和近端连续静音缺一不可。
    private boolean settledFollowUp(long tick) {
        return evidence!=null && confirmedEnd && terminal>=0 && hold.threeTicks(terminal)
                && stableDraft && !conflictingEnd && !measurementConflict && !protectedHint
                && !weakWindow && !recoveringEnd && !afterHandoff && !floor.protectedSpeech()
                && pendingVoice==null && !sink.speechStarting() && !sink.faintSpeechStarting()
                && confirmed!=null && confirmed.equals(partial) && questionText()
                && !RISK.matcher(confirmed).find() && sink.quietSince(lastSpeech)
                && evidence.longPause(terminal,tick,lastSpeech,sink.inputTime());
    }

    private boolean quietAtEnd() {
        return evidence==null || !sink.softEnding() && evidence.quietAtEnd(terminal,lastSpeech,sink.inputTime());
    }

    private void dynamicEnd(long now) {
        if (!evidence.ready(sink.inputTime())) return;
        evidence.clear();
        if (!stableEnd || conflictingEnd || measurementConflict || sink.softEnding() || !draft.equals(confirmed)
                || !confirmed.equals(partial) || !QuestionTiming.settledQuestion(confirmed) || !safeEnd()) {
            sink.trace("eot_dynamic_guarded",terminal);
            return;
        }
        sink.trace(hold.threeTicks(terminal)?"eot_dynamic_low":"eot_dynamic",terminal);
        hold.confirm(now);
        if (hold.release(now)) sink.trace("eot_release",sink.inputTime());
    }

    private void measureEnd(long now) {
        if (checkedEnd || !hold.singleTick(terminal) || !hold.holding(now)) return;
        checkedEnd=true;
        if (now!=terminal || !stableEnd || !draft.equals(confirmed) || !hold.measured(terminal,lastSpeech,eager,clock(now))) {
            sink.trace("eot_unstable",terminal);
            return;
        }
        if (!quietAtEnd() || !QuestionTiming.ordinary(confirmed) || !safeEnd()) {
            sink.trace("eot_guarded",terminal);
            return;
        }
        sink.trace("eot_measured",terminal);
        hold.confirm(terminal);
        if (hold.release(terminal)) sink.trace("eot_release",terminal);
    }

    private boolean tenEligible() {
        return lastSpeech>=start && (asr==null || !asr.alone()) && !weakWindow && !yielded
                && !afterHandoff && !recoveringEnd && !floor.active() && !floor.protectedSpeech()
                && !sink.replying() && !measurementConflict && !protectedHint;
    }

    private void complete(long now) {
        if (epoch == 0 || terminal<0 || confirmed == null || pendingVoice!=null) return;
        if (asr!=null && asr.ownsEnd() && (sink.speechStarting() || sink.faintSpeechStarting())) return;
        // 只允许真实 turn_end 当拍、连续静音已足、定稿精确命中已起草的普通问句。
        // 三拍低置信复核、弱音、补判、续说、字段及延迟回调不走此路。
        if (confirmedEnd && checkQuestion && questionAt>=0 && !weakWindow && !recoveringEnd
                && now==terminal && terminal-lastSpeech>=960 && clock(now)-terminal<=180
                && hold.singleTick(terminal) && quietAtEnd() && !floor.active() && !sink.replying()
                && !draft.isBlank() && draft.equals(confirmed) && repeats>=2 && safeToRefresh()
                && QUESTION.matcher(confirmed).find() && TurnIntent.of(confirmed,true)==TurnIntent.FOLLOW_UP) {
            hold.confirm(terminal);
            if (hold.release(terminal)) sink.trace("eot_release",terminal);
        }
        if (evidence!=null && evidence.pending() && hold.holding(now)) dynamicEnd(now);
        else if (timing.measuredEnd()) measureEnd(now);
        if (hold.holding(now)) {
            considerDraft();
            return;
        }
        if (closingReaction(confirmed)) {
            sink.trace("closing_ack",terminal);
            ignore();
            return;
        }
        if (floor.active() && floor.protectedSpeech()) { ignore(); return; }
        if (asr!=null && asr.ownsEnd() && !opened && floor.active() && !confirmed.isBlank()) {
            // 复核期间原答可能自然结束。仍按用户起声当时的重叠关系处理。
            sink.trace("asr_no_takeover",terminal);
            ignore();
            return;
        }
        if (floor.active() && sink.replying() && floor.defer(clock(now))) return;
        if (confirmed.isBlank()) { sink.trace("empty_asr",terminal); ignore(); return; }
        if (waitForCaller(confirmed) ||
                (weakWindow && fastAt>=0 && TurnIntent.shortPause(confirmed))) {
            if (sink.replying()) takeFloor(now);
            if (sink.replying()) return;
            sink.trace("wait_for_user",terminal);
            sink.waitForUser();
            ignore();
            return;
        }
        if (MandarinTurnPolicy.ENABLED && MandarinTurnPolicy.waiting(confirmed,now,lastSpeech,terminal)) {
            if (!extendedWait) sink.trace("continuation_wait", now);
            extendedWait = true;
            return;
        }
        if ((OPEN.matcher(confirmed).find() || TurnIntent.unfinished(confirmed)
                || (fast && OPEN_ZH.matcher(TurnIntent.words(confirmed)).find())) && now-terminal<1600) return;
        if (floor.active() && sink.replying()) {
            takeFloor(now);
            if (sink.replying()) { ignore(); return; }
        }
        if (ten!=null && ten.hold(epoch,lastSpeech,terminal,confirmed,sink.inputTime(),
                tenEligible(),sink.speechStarting() || sink.faintSpeechStarting())) return;
        if (waitForOnset(now)) return;
        boolean reuse = !draft.isEmpty() && draft.equals(confirmed);
        // 孤立响声只阻止提前起草和提前确认。正式定稿仍核对版本，连续近端语音已在 voice 中撤回。
        if (reuse && draftVersion>=0 && draftVersion!=sink.ordinaryVersion(confirmed)) reuse=false;
        if (!reuse) withdraw();
        long owner = epoch;
        String text = confirmed;
        draft = "";
        boolean clarify=measurementConflict;
        previousEnd = terminal;
        clear();
        committedAt=sink.inputTime();
        if (clarify) sink.clarifyMeasurement(owner,text);
        else sink.commit(owner,text,reuse);
    }

    void draftFailed(long owner) {
        if (epoch == owner) draft = "";
    }

    private void withdraw() {
        if (!draft.isEmpty()) sink.discard(epoch);
        draft = "";
    }

    private void ignore() {
        previousEnd = Math.max(previousEnd,terminal);
        clear();
    }

    void reset(long cutoff) {
        committedAt=-1;
        previousEnd = cutoff;
        lastSpeech = cutoff;
        begin = cutoff;
        clear();
    }

    private void clear() {
        if (ten!=null) ten.reset();
        if (asr!=null) asr.reset();
        if (evidence!=null) evidence.clear();
        clearVoiceCheck();
        checkOnset=false;
        extendedWait = false;
        afterHandoff = recoveringEnd = false;
        silentTicks = 0;
        withdraw();
        if (epoch!=0) sink.endWindow(epoch);
        epoch = 0;
        hold.reset();
        floor.dismiss(asr!=null && asr.alone() ? sink.inputTime() : lastAtd);
        partial = "";
        confirmed = null;
        measurementConflict=false;
        refreshedTail = questionAt = fastAt = eager = terminal = requested = revision = covered = -1;
        firstAt=draftVersion=-1;
        firstRefreshed=firstBlocked=protectedHint=stableDraft=stableEnd=conflictingEnd=checkedEnd=false;
        latePreparation=false;
        repeats = 0;
        detectorEvidence = attempted = opened = silentNext = weakWindow = rechecked = yielded = draftAfterOnset = false;
    }
}
