package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.policy.ListeningReport;
import java.util.regex.Pattern;

/** 播放中只有确认让话才清空旧代。待确认期间保留待播帧，短暂停顿有上限。 */
final class OverlapFloor {
    private static final long MAX_PAUSE_MS=220;
    // 约一拍半先复核。仍在说话且新文字、判轮都支持时，至多再等一拍。
    private static final long CHECK_PAUSE_MS=480;
    private static final long MAX_PROGRESS_MS=CHECK_PAUSE_MS+3*320;
    // 两拍内等待正式开轮。只有后续音频上的新证据能续期，最多再等一拍。
    private static final long RESPONSE_WAIT_MS=2*320;
    private static final long REACTION_GRACE_MS=120;
    // 与判别受话人的上限相同，只覆盖完整短句和仍在增长的自述。
    private static final long LISTENING_LIMIT_MS=2200;
    private final AtdTurns.Sink sink;
    private final OverlapSignals signals;
    private final boolean latency, earlyPause, responsive, bargeGuard;
    private long questionThrough=-1;
    private boolean awaitingWords, stableAgreement;
    private long transcriptAt=-1, promptThrough=-1;
    private long pauseLimit=MAX_PAUSE_MS;
    private String inferredText="", lastMain="", pairedReaction="";
    private boolean overlapping, provisional, paused, shielding, beforeStart, quietVoice, supportedPause;
    private long onset=-1, pauseStart=-1, latestHint=-1;
    private long voiceSince=-1, lastVoice=-1;
    private long reactionUntil=-1;
    private boolean nearCommit;
    private Addressee.Target recipient=Addressee.Target.UNKNOWN;
    private long recipientThrough=-1;
    private boolean growingAddress;
    private Addressee.Fragment pendingAddress=Addressee.Fragment.NONE;
    private long coverageUntil=-1;
    private int voiceFrames,previousVoiceFrames,softFrames;
    private int spokenMs;
    private long countedThrough=-1;
    private long previousVoiceSince=-1,softAt=-1;
    private static final Pattern CLOSED=Pattern.compile(".*[。！.!]");
    private String intent="";
    private final WaitingReaction waitingReaction=new WaitingReaction();

    /** 只保存当前未播答复所需的覆盖位置，不拥有判轮、清队或发声权限。 */
    private static final class WaitingReaction {
        private static final long WAIT_AFTER_VOICE_MS=1440;
        private long covered=-1;
        private boolean paired;

        boolean observe(boolean eligible,boolean terminal,long through,long lastVoice,boolean same) {
            // 同一取音终点可能因缓存再次回调。重复不能增加票数，也不能抹去已有的两份证据。
            paired=eligible && covered>=lastVoice && same && (through>covered || through==covered && paired);
            boolean confirmed=terminal && paired;
            if (terminal || !eligible) clear();
            else covered=through;
            return confirmed;
        }

        boolean waiting(long now,long lastVoice) {
            return covered>=0 && covered>=lastVoice && now>=lastVoice && now-lastVoice<=WAIT_AFTER_VOICE_MS;
        }

        boolean canResume(long last,String text) {
            return paired && covered>=last && CLOSED.matcher(text).matches();
        }

        void clear() {
            paired=false;
            covered=-1;
        }
    }

    OverlapFloor(AtdTurns.Sink sink, boolean enabled) {
        this(sink,enabled,false);
    }

    OverlapFloor(AtdTurns.Sink sink, boolean enabled, boolean latency) {
        this(sink,enabled,latency,false);
    }

    OverlapFloor(AtdTurns.Sink sink, boolean enabled, boolean latency, boolean earlyPause) {
        this(sink,enabled,latency,earlyPause,false);
    }

    OverlapFloor(AtdTurns.Sink sink, boolean enabled, boolean latency, boolean earlyPause, boolean responsive) {
        this(sink,enabled,latency,earlyPause,responsive,Boolean.getBoolean("mjsip.atd.bargeGuard"));
    }

    OverlapFloor(AtdTurns.Sink sink, boolean enabled, boolean latency, boolean earlyPause,
                 boolean responsive,boolean guard) {
        this.responsive=responsive && latency && enabled;
        this.bargeGuard=this.responsive && guard;
        this.earlyPause=earlyPause && latency && enabled;
        this.sink=sink;
        this.signals=new OverlapSignals(enabled);
        this.latency=latency && enabled;
    }

    void begin(boolean overlap) { begin(overlap,false); }

    void begin(boolean overlap,boolean immediate) {
        reset();
        nearCommit=immediate;
        overlapping=overlap;
        // 承接语也占用音轨，但它结束时正文仍可能没有开始。按本轮起声时的正文状态保护旧请求。
        beforeStart=overlap && !(bargeGuard ? sink.bodyStarted() : sink.audible());
    }

    // 两个强音节之间的轻辅音只作连续性证据。它本身不累加强音帧，也不能授权清队。
    void softFrame(long now,double level) {
        if (!bargeGuard || !overlapping || beforeStart || quietVoice || lastVoice<0
                || level<56 || level>=115 || now<=lastVoice || now<=softAt) return;
        softFrames++;
        softAt=now;
    }

    void voice(long now) {
        if (!overlapping) return;
        // 只累计同一重叠窗口内真正出现人声的帧。弱音和正常音量可能在同一帧重复报告。
        if (now>countedThrough) {
            countedThrough=now;
            spokenMs+=20;
        }
        if (promptThrough>=0 && now>promptThrough) revokePrompt();
        if (responsive && now>lastVoice) {
            // 同一帧可能同时命中常规和弱音检测，只计一次。超过音节间短隙后重新累计。
            if (lastVoice<0 || now-lastVoice>120) {
                boolean continuous=bargeGuard && lastVoice>=0 && now-lastVoice<=180
                        && softFrames>=2 && now-softAt<=100;
                previousVoiceSince=continuous ? voiceSince : -1;
                previousVoiceFrames=continuous ? voiceFrames : 0;
                voiceSince=Math.max(0,now-60);
                voiceFrames=0;
                questionThrough=-1;
                awaitingWords=false;
            }
            if (now-voiceSince>480) questionThrough=-1;
            voiceFrames++;
            softFrames=0;
            lastVoice=now;
        }
        if (onset>=0) return;
        onset=Math.max(0, now-60);
        sink.trace("near_candidate",onset);
    }

    void soft() { quietVoice=overlapping && !beforeStart; }

    boolean active() { return overlapping; }
    // 还没答复时的简短催促不另开一轮。已交付、明确接管或有未覆盖发声时不接受复核。
    boolean addressed(long through,String text) {
        long limit=ListeningReport.needsReview(text) ? LISTENING_LIMIT_MS : 800;
        if (!bargeGuard || !overlapping || requested() || onset<0 || lastVoice<onset || lastVoice-onset>limit
                || through<lastVoice || through<latestHint) return false;
        // 解除挡帧后，只有相同发声范围内的定稿可以延续核实结果。
        if ((!beforeStart || sink.bodyStarted()) && promptThrough<lastVoice) return false;
        promptThrough=through;
        return true;
    }

    private void revokePrompt() {
        promptThrough=-1;
        if ("ack".equals(intent)) intent="";
    }

    boolean protectingPlayback() { return !beforeStart && protectedSpeech(); }

    // 只有带明确短段 ASR 标签的保护才可以跳过定稿。联合猜测仍接受后续修订。
    boolean confirmedProtection() {
        // “妈妈”可能是称呼，也可能是下一句提问的主语。新策略保留定稿改判机会。
        return protectingPlayback() && inferredText.isEmpty() && (!responsive || "echo".equals(intent));
    }

    boolean defer(long now) {
        return overlapping && !beforeStart && !requested() && sink.audible() && signals.defer(now);
    }

    void observe(String token,long end,long now,String text) {
        if (!overlapping || beforeStart || !sink.audible() || requested()) return;
        if ("speak".equals(token)) sink.trace("atd_speak",end);
        boolean classified=signals.observe(token,end,now,onset);
        if ("speak".equals(token) || "taken".equals(token)) quickPause(signals.wordsAt(now),now);
        if (classified) {
            sink.trace("atd_"+token,end);
            if (defer(now)) {
                resume(now);
                infer(text.isBlank() ? signals.wordsAt(now) : text,now);
            }
        }
    }

    boolean shortAsr(String text,long through,long now) {
        // 后到的短识别可能只多听到了静音。两次主稿已覆盖末声且一致时，单个起首音差异不撤销附和。
        if (bargeGuard && stableAgreement && "ack".equals(intent) && !quietVoice
                && transcriptAt>=lastVoice && transcriptAt>=softAt && through>=transcriptAt
                && OverlapSignals.sameResponse(lastMain,text)) return false;
        if (beforeStart || !sink.audible() || requested() || through<latestHint
                || !signals.shortAsr(text,through,now,onset)) return false;
        reviseQuestion(text,through);
        if (!text.equals(inferredText)) inferredText="";
        infer(text,now);
        return true;
    }

    Addressee.Target recipient(String text,long through) {
        if (through<recipientThrough || !overlapping || requested() || text.isBlank()) return Addressee.Target.UNKNOWN;
        var next=sink.target(text);
        // 片段中的称呼可能被改写。只阻止提前清队，复用现有音频时钟。
        growingAddress=false;
        pendingAddress=sink.checkAddress() && next==Addressee.Target.UNKNOWN
                ? Addressee.fragment(text) : Addressee.Fragment.NONE;
        if (next!=recipient) {
            sink.trace(switch (next) {
                case BYSTANDER -> "address_other";
                case ASSISTANT -> "address_ai";
                case UNKNOWN -> "address_unknown";
            },through);
            if (recipient==Addressee.Target.BYSTANDER && next==Addressee.Target.ASSISTANT
                    && "aside".equals(intent)) intent=inferredText="";
        }
        recipientThrough=through;
        return recipient=next;
    }

    // 短段分类器将“等”“我想”等片段也标为请求。仅完整叫停词可以独立走立即让话。
    String resolveShort(String type,String text,long through,long now) {
        if (!"echo".equals(type) && recipient(text,through)==Addressee.Target.BYSTANDER) return "aside";
        String resolved=text.isBlank() ? type : resolve(type,text,through,now,true);
        if (!"aside".equals(resolved) && !"ack".equals(resolved) && !"echo".equals(resolved))
            quickPause(text,now);
        if (responsive && "request".equals(resolved)
                && (text.isBlank() || TurnIntent.of(text,true)!=TurnIntent.PAUSE)) return "unknown";
        return resolved;
    }

    // 谁后到就由谁触发。只提前冻结已有帧，不增加清队权限。
    private void quickPause(String text,long now) {
        if (bargeGuard && overlapping && !beforeStart && !quietVoice && !provisional && !protectedSpeech()
                && !requested() && !defer(now) && sink.audible() && sink.vadSupportsPause()
                && voiceFrames>=6 && now>=lastVoice && now-lastVoice<=80 && signals.urgent(now,onset)
                && !text.isBlank() && Addressee.urgent(text)) {
            sink.trace("early_command",now);
            pauseResponse(now);
        }
    }

    String resolve(String type,String text,long through,long now) {
        return resolve(type,text,through,now,false);
    }

    private String resolve(String type,String text,long through,long now,boolean brief) {
        if (requested() || through<latestHint) return type;
        if (recipientThrough==through && recipient==Addressee.Target.BYSTANDER && !"echo".equals(type))
            return "aside";
        if (beforeStart) {
            // 只有主语和单个动词的局部稿，仍有新声未覆盖。不能凭动词包含叫停字样就永久撤销原答。
            if (bargeGuard && !brief && !sink.bodyStarted() && "request".equals(type)
                    && onset>=0 && through<lastVoice && now-onset<=MAX_PROGRESS_MS
                    && OverlapSignals.incompleteStatement(text)) return "unknown";
            // 尚未播出的原答仍然有效。只接纳完整主稿中的旁话或交回发言权，新稿改口时重新判定。
            // “妈妈”等高频称谓会让短稿先判为旁话。主稿明确在谈论某人时恢复普通判轮，仍由声音与开轮条件决定让话。
            if (bargeGuard && !brief && "aside".equals(type) && !"echo".equals(intent)
                    && OverlapSignals.askingAboutSomeone(text)) return "unknown";
            if (bargeGuard && !brief && "unknown".equals(type) && !"echo".equals(intent)) {
                if ("aside".equals(signals.listener(text))) return "aside";
                if (through>=lastVoice && signals.cedesTurn(text)) return "ack";
            }
            return type;
        }
        if (responsive && !"echo".equals(type) && !"echo".equals(intent)) {
            String main=brief ? lastMain : text;
            if (!brief && !pairedReaction.isEmpty()
                    && (!pairedReaction.equals(TurnIntent.words(text)) || text.matches(".*[?？].*")
                        || lastVoice-onset>1000)) {
                pairedReaction="";
                if ("ack".equals(intent)) intent="";
            }
            if (!"request".equals(type) && !"aside".equals(intent) && sink.audible()
                    && onset>=0 && lastVoice>=onset && lastVoice-onset<=1000
                    && signals.agreedReaction(main,brief ? transcriptAt : through,now,onset)) {
                pairedReaction=TurnIntent.words(main);
                return "ack";
            }
            String listener=signals.listener(text);
            if ("aside".equals(listener) || "ack".equals(listener)) return listener;
            if ("caller".equals(listener)) {
                if (!brief || "ack".equals(intent)) {
                    intent=inferredText="";
                }
                if ("aside".equals(type) || "ack".equals(type))
                    type=!brief && TurnIntent.requestsFloor(text) ? "request" : "unknown";
            }
        }
        // “等我…”可能继续为“等我再听”，先留给后续修订。完整叫停仍走原快速路径。
        if (responsive && "request".equals(type) && !TurnIntent.requestsFloor(text)
                && (TurnIntent.unfinished(text) || TurnIntent.words(text).matches("等(?:我再?)?|让我再?"))) return "unknown";
        // “哥哥，等一下”可能被短段识别只按“等”标成请求。称呼和旁话信号一致才保护。
        if (defer(now) && "request".equals(type)
                && (!signals.classify(text,now).isEmpty()
                    || (TurnIntent.unfinished(text) && !TurnIntent.requestsFloor(text)))) return "unknown";
        // “嗯”之后同一人开始提问。只允许新覆盖的有效提问解除旧的附和标记。
        if ("ack".equals(intent) && "unknown".equals(type) && through>latestHint
                && signals.question(text,now)) intent="";
        return type;
    }

    private void infer(String text,long now) {
        if (!intent.isEmpty() || !inferredText.isEmpty() || !defer(now)) return;
        if (!signals.classify(text,now).isEmpty()) {
            inferredText=text;
            resume(now);
            sink.trace("keep_speaking",now);
        }
    }

    void transcript(String type,long through,boolean terminal,String text,long now) {
        if (!overlapping || requested()) return;
        if (promptThrough>=0 && through>=promptThrough && !"ack".equals(type)) revokePrompt();
        reviseQuestion(text,through);
        if (reactionUntil>0 && (through>transcriptAt || !text.equals(lastMain) || terminal)) reactionUntil=0;
        stableAgreement=bargeGuard && !beforeStart && "ack".equals(type) && "ack".equals(intent)
                && lastVoice>=onset && transcriptAt>=lastVoice && through>=transcriptAt
                && (through>transcriptAt || stableAgreement) && lastMain.equals(text);
        // 正文还没送出时，单个“这样啊”片段只能暂缓让话。定稿还要覆盖末声且和前稿一致。
        boolean pending=bargeGuard && beforeStart && "unknown".equals(type)
                && onset>=0 && lastVoice>=onset && through>=lastVoice
                && (lastVoice-onset<=1000 && OverlapSignals.completeReaction(text)
                    || lastVoice-onset<=LISTENING_LIMIT_MS && OverlapSignals.waitingReport(text));
        boolean confirmedReaction=waitingReaction.observe(pending,terminal,through,lastVoice,pending && lastMain.equals(text));
        // 短识别、重复覆盖和等长改字均不能单独获得额外时间。仅核对当前播报的相邻主稿。
        growingAddress=bargeGuard && responsive && !beforeStart && !terminal
                && pendingAddress==Addressee.Fragment.OBJECT && recipientThrough==through
                && transcriptAt>=onset && through>transcriptAt && through-transcriptAt<=RESPONSE_WAIT_MS
                && Addressee.extendsObject(lastMain,text);
        if (bargeGuard && beforeStart) updateCoverage(type,through,terminal,text,now);
        transcriptAt=through;
        if (responsive) lastMain=text;
        if (!text.equals(inferredText)) inferredText="";
        if ("unknown".equals(type) && through>=onset) infer(text,now);
        // 播放中有时只收到说话和关轮投票，没有 backchannel。用完整主稿确认短应声；
        // 主稿尾部还有未覆盖发声、疑问或改口时仍沿用普通接管。
        if (!beforeStart && bargeGuard && terminal && "unknown".equals(type)
                && onset>=0 && lastVoice>=onset && lastVoice-onset<=1000 && through>=lastVoice
                && !"echo".equals(intent) && OverlapSignals.possibleAcknowledgement(text)) {
            hint("ack",through);
            return;
        }
        // 用户没有听到任何下行前，不可仅凭“嗯”判为附和。以完整转写为准。
        if (!beforeStart) return;
        if ("unknown".equals(type) && !text.isBlank() && (terminal || through>=latestHint)) {
            intent=bargeGuard && terminal && through>=lastVoice
                    && (confirmedReaction || lastVoice-onset<=1000 && OverlapSignals.possibleAcknowledgement(text)) ? "ack" : "";
        }
    }

    // 听记反馈和称呼都可能在半句里换字。仅延续正在更新的主识别，不能凭此确定应声或放出原答。
    private void updateCoverage(String type,long through,boolean terminal,String text,long now) {
        if (terminal || !"unknown".equals(type) || now-through>CHECK_PAUSE_MS
                || "caller".equals(signals.listener(text))) {
            coverageUntil=-1;
            return;
        }
        if (through<=transcriptAt || onset<0) return;
        boolean addressed=OverlapSignals.waitingForRecipient(text);
        // 超过一般称呼窗口后，要求相邻主稿都是现场请托，且后一份继续补充同一句。
        boolean growing=addressed && now<=coverageUntil && OverlapSignals.extendsRecipient(lastMain,text);
        if (lastVoice-onset>LISTENING_LIMIT_MS && !growing) coverageUntil=-1;
        else if (addressed || OverlapSignals.awaitingResponse(text) || OverlapSignals.waitingReport(text)
                || coverageUntil>=0) {
            coverageUntil=Math.min(now+CHECK_PAUSE_MS,through+RESPONSE_WAIT_MS);
        }
    }

    boolean protectedSpeech() {
        return !inferredText.isEmpty() || "ack".equals(intent) || "aside".equals(intent) || "echo".equals(intent);
    }

    boolean requested() { return "request".equals(intent); }

    void hint(String next,long through) {
        if (!overlapping || through<latestHint || requested()) return;
        if (!"request".equals(next) && !"ack".equals(next) && !"aside".equals(next) && !"echo".equals(next)) return;
        latestHint=through;
        inferredText="";
        if (next.equals(intent)) return;
        intent=next;
        if (protectedSpeech()) {
            if (!beforeStart) {
                resume(through);
                sink.trace("keep_speaking",through);
            }
        } else sink.trace("floor_requested",through);
    }

    // 给正在增长的“把、将”字句补齐末尾动词的机会。时限从首次起声计算，重复回调不能续期。
    private boolean reviewingAddress(String text,long now) {
        if (!bargeGuard || pendingAddress==Addressee.Fragment.NONE || onset<0
                || now<recipientThrough || now-recipientThrough>RESPONSE_WAIT_MS
                || TurnIntent.requestsFloor(text)) return false;
        long elapsed=now-onset;
        if (elapsed<LISTENING_LIMIT_MS) return true;
        if (pendingAddress!=Addressee.Fragment.OBJECT || lastVoice<onset || now<lastVoice) return false;
        if (now-lastVoice<=180 && elapsed<LISTENING_LIMIT_MS+RESPONSE_WAIT_MS) return true;
        return growingAddress && now-lastVoice<=320 && elapsed<LISTENING_LIMIT_MS+2*RESPONSE_WAIT_MS;
    }

    boolean shouldTake(boolean opened, String text, long at, long now) {
        if (!overlapping || protectedSpeech()) return false;
        if (requested()) return true;
        if (!opened || defer(now)) return false;
        if (reviewingAddress(text,now)) return false;
        if (responsive && (!beforeStart || bargeGuard) && onset>=0 && now-onset<2200
                && (OverlapSignals.waitingForRecipient(text)
                    || bargeGuard && signals.recentRecipient(text,now,onset))) return false;
        // 在主稿补齐前，既不把“好，我记……”当成完整应声，也不让它清掉尚未讲完的正文。
        if (bargeGuard && !beforeStart && onset>=0 && now-onset<=1440
                && (OverlapSignals.awaitingResponse(text)
                    || signals.waitingForResponse(text,transcriptAt,now,onset))) return false;
        // 从应声末帧起留出定稿时间。不能让较长的应声在定稿前耗尽期限。
        // 新发声使覆盖失效，异文、真实提问和明确接管仍立即走原判定。
        if (beforeStart && waitingReaction.waiting(now,lastVoice) && lastMain.equals(text)) return false;
        if (!sink.audible() || beforeStart && bargeGuard && !sink.bodyStarted()) {
            // 慢答还没开口时，旧的半句不能取消整份答复。直到短应声定稿仍暂停首帧，允许改口。
            if (bargeGuard && beforeStart && onset>=0) {
                boolean brief=lastVoice-onset<=1000;
                // 主稿还没听完现场请托或听记反馈。停声、识别或覆盖不再更新都能各自结束等待。
                if (now<=coverageUntil && now>=lastVoice && now-lastVoice<=320
                        && (lastVoice-onset<=LISTENING_LIMIT_MS || OverlapSignals.waitingForRecipient(text))
                        && transcriptAt<lastVoice && text.equals(lastMain)) return false;
                if (brief && OverlapSignals.possibleAcknowledgement(text)) return false;
                // 仍在说话而主稿还差最后一个窗口。沿用已有复核上限，等待下一份覆盖，不放行旧首帧。
                boolean catchingUp=now-onset<=MAX_PROGRESS_MS && now>=lastVoice && now-lastVoice<=320
                        && transcriptAt>=onset && lastVoice-transcriptAt<=CHECK_PAUSE_MS;
                // 已经辨认出交还发言权的整句，但识别尚未覆盖末音。最多一拍取音、一拍等结果。
                boolean pendingHandoff=transcriptAt>=onset && now>=lastVoice && now-lastVoice<=RESPONSE_WAIT_MS
                        && lastVoice-transcriptAt<=320 && signals.cedesTurn(text);
                if (transcriptAt<lastVoice && (brief || catchingUp || pendingHandoff)
                        && !OverlapSignals.directQuestion(TurnIntent.words(text))) return false;
            }
            return !text.isBlank();
        }
        if (onset<0) return false;
        // 已听到回答的来电人也会简短应声。让话票先到而主稿未覆盖末音时，
        // 借用一次原有的复核时间。完整的疑似应声等到定稿，新发声和明确修订仍可接走话轮。
        if (bargeGuard && !beforeStart && lastVoice>=onset && lastVoice-onset<=1000) {
            if (OverlapSignals.possibleAcknowledgement(text)) return false;
            if (reactionUntil<0 && transcriptAt<lastVoice && now>=lastVoice && now-lastVoice<=240
                    && signals.pendingAcknowledgement(text,transcriptAt,now,onset))
                reactionUntil=now+REACTION_GRACE_MS;
        }
        // 只延后本次正式清队，既不把片段标为附和，也不重置暂停预算。0 表示已复核。
        if (responsive && reactionUntil<0 && !beforeStart && !quietVoice && voiceFrames>=10
                && lastVoice-onset<=1000 && now>=lastVoice && now-lastVoice<=240
                && signals.pendingReaction(text,transcriptAt,now,onset)) {
            reactionUntil=now+REACTION_GRACE_MS;
            // 之前只因末音不明而保持连读。判轮给出接管票后，复核期间不能再送旧帧。
            if (bargeGuard && !provisional && !paused) pauseResponse(now);
        }
        if (bargeGuard && !beforeStart && reactionUntil<0 && lastVoice-onset<=1100
                && lastVoice>transcriptAt && now>=lastVoice && now-lastVoice<=180
                && signals.hearingFragment(text,transcriptAt,now,onset))
            reactionUntil=now+160;
        if (now<reactionUntil) return false;
        if (!text.isBlank() && at-onset>=560) return true;
        // 短段文字不进入普通兜底、任务上下文或回答。只有近期 taken 联合支持才可提前让话。
        return at-onset>=400 && signals.supportsTake(text.isBlank() ? signals.wordsAt(now) : text,now);
    }

    private boolean finishedResponse() {
        // 双识别支持的催促只在覆盖末声且用户确已停说后才能放行，续说会立即撤回。
        if (promptThrough>=0 && promptThrough>=lastVoice && "ack".equals(intent)) return true;
        // 一个语气词可能是待说的第一字。只接受完整、明确收句的短应声，仍保留最终改判。
        if (lastVoice<onset || lastVoice-onset>1000 || lastMain.length()>16
                || !CLOSED.matcher(lastMain).matches() || lastMain.indexOf('？')>=0 || lastMain.indexOf('?')>=0
                || TurnIntent.words(lastMain).length()<3) return false;
        return "ack".equals(intent) && "ack".equals(signals.listener(lastMain))
                || intent.isEmpty() && OverlapSignals.possibleAcknowledgement(lastMain);
    }

    // 旁话或明确的短应声结束。只解除挡帧，不提前关轮或提交。
    boolean resumeWaitingBody(long now,long last,long lastAtd,boolean stable) {
        return resumeWaitingBody(now,last,lastAtd,false,stable);
    }

    boolean resumeWaitingBody(long now,long last,long lastAtd,boolean independentQuiet,boolean stable) {
        if (!bargeGuard || !overlapping || !beforeStart || !stable
                || lastVoice<0 || last<lastVoice || now-last<640
                || !independentQuiet && (lastAtd-last<320 || now-lastAtd>480)
                || transcriptAt<last) return false;
        // 两份覆盖停声的主稿均为完整回应，可以先投递原答。是否结束话轮仍由定稿决定。
        boolean heardTwice=intent.isEmpty() && !quietVoice && waitingReaction.canResume(last,lastMain);
        if (!heardTwice && !("aside".equals(intent) && signals.completeAside(lastMain))
                && !finishedResponse()) return false;
        if (promptThrough>=0 && shielding) sink.trace("pending_ready",now);
        resume(now);
        return true;
    }

    boolean block(long now, long last, boolean playing, boolean opened, String partial, long lastAtd) {
        if (beforeStart && bargeGuard && sink.bodyStarted()
                && ("aside".equals(intent) || finishedResponse())) beforeStart=false;
        if (!overlapping || onset<0 || protectingPlayback()) return false;
        if (!playing) {
            // 新话已经开始而旧答还未放音。等当前识别或话轮撤回，静音间隙不能偷跑首帧。
            if (!shielding) { shielding=true; sink.trace("release_held",now); }
            return true;
        }
        // 暂停可以复核一次孤立的旁话投票，正式让话仍等待原保护期结束。
        if (responsive && !beforeStart) return blockResponsive(now,partial);
        if (defer(now)) {
            resume(now);
            return false;
        }
        // 收到新的判轮和识别证据时就续一次，避免刚好到期的一帧抢在下一拍前回流。
        if (paused && pauseLimit==CHECK_PAUSE_MS && now-pauseStart<=CHECK_PAUSE_MS
                && now-last<=80 && signals.advanced(pauseStart,transcriptAt)
                && signals.provisional(partial,transcriptAt,now,onset)) pauseLimit+=320;
        // 同一条短稿只能支持到它所覆盖的时间。判轮迟到时，持续说话且短稿内容递增，
        // 才允许保留已暂停的帧，避免正在插话时旧音突然恢复。不能据此清队。
        if (paused && supportedPause && !opened && now-last<=80 && now-lastAtd>=480
                && now-pauseStart<=pauseLimit) {
            long through=signals.extendedThrough(pauseStart,now,partial);
            if (through>pauseStart) pauseLimit=Math.max(pauseLimit,
                    Math.min(MAX_PROGRESS_MS,through-pauseStart+CHECK_PAUSE_MS));
        }
        if (paused && (now-pauseStart>=pauseLimit || now-last>120)) resume(now);
        // 开轮前，ATD 人声和本轮新鲜中文识别共同支持时，只冻住队列一次。
        // keep_speaking / defer / 静音 / 超时仍可恢复，清队权限仍在 shouldTake。
        boolean supported=earlyPause && !opened && !provisional && !quietVoice && !beforeStart
                && now-onset>=380 && now-last<=80 && now-onset<=900
                && signals.provisional(partial,transcriptAt,now,onset);
        // 两路中文识别先于 ATD 开轮到达时，保留队列等当前拍。弱音与旧证据不适用。
        boolean early=latency && !opened && !quietVoice && !provisional && now-onset>=460
                && now-last<=60 && transcriptAt>onset && now>=transcriptAt && now-transcriptAt<=340
                && signals.likelyFollowUp(partial,now);
        // 中文连续追问有主识别支持时暂缓下行。不得仅凭短稿清队或替用户结束话轮。
        boolean question=MandarinTurnPolicy.ENABLED && latency && !opened && !quietVoice && !provisional
                && MandarinTurnPolicy.provisional(partial,now,onset,last,transcriptAt);
        // 只有短音识别时，开头可能只是对旁人说出的称呼。明确请求已走快速让话路径。
        // 低幅连续语音可能不足以打开 ATD。短稿出现且仍在发声时，允许一次可逆等待。
        boolean sustainedSoft=quietVoice && now-onset>=700 && now-last<=80;
        if (supported || (!provisional && !partial.isBlank() &&
                (early || question || (opened && now-onset>=340 && now-last<=60) || sustainedSoft))) {
            supportedPause=supported;
            provisional=paused=true;
            pauseLimit=supported ? CHECK_PAUSE_MS : question ? 520 : early ? 340 : MAX_PAUSE_MS;
            if (question) sink.trace("question_pause",now);
            pauseStart=now;
            sink.trace("playback_paused",now);
        }
        return paused;
    }

    // 起声撞上上一轮结束时，检测器可能只给 speak 而没有正式开轮。
    // 只对已经暂停的答复核对两路独立转写，不允许重新打断一份已恢复的答复。
    boolean confirmedCondition(long now) {
        return responsive && nearCommit && overlapping && paused && !beforeStart && !protectedSpeech()
                && !requested() && sink.audible() && voiceFrames>=10 && lastVoice-onset>=520
                && now-lastVoice>=60 && now-lastVoice<=420 && now-pauseStart<=RESPONSE_WAIT_MS+320
                && transcriptAt>=lastVoice && signals.condition(lastMain,transcriptAt,now,onset,true);
    }

    private void reviseQuestion(String text,long through) {
        if (questionThrough>=0 && through>=questionThrough)
            questionThrough=OverlapSignals.directQuestion(TurnIntent.words(text)) ? through : -1;
    }

    // 只有识别证据时，主稿的稳定和音频末端的安静都不能单独证明来电人在接话。
    // 复用既有受话人和改口判定。没有明确意图的陈述，待定稿后再看真实发声或双识别支持。
    boolean independentRequest(String text,long voicedThrough,boolean terminal) {
        if (!overlapping || protectedSpeech() || onset<0 || voicedThrough<onset || text.isBlank()) return false;
        if (requested()) return true;
        String target=signals.listener(text);
        if (!target.isEmpty()) return "caller".equals(target);
        if (TurnIntent.requestsFloor(text)) return true;
        if (!terminal || TurnIntent.unfinished(text)) return false;
        if (text.endsWith("？") || text.endsWith("?")) return true;
        return spokenMs>1000 || signals.confirmsStatement(text,voicedThrough);
    }

    boolean recognitionAdvanced(long now,long through) {
        return responsive && bargeGuard && overlapping && paused && !awaitingWords
                && !beforeStart && !quietVoice && !protectedSpeech() && !defer(now)
                && lastVoice>=pauseStart-80 && transcriptAt==through && through>pauseStart
                && now>=through && now-through<=340 && now-pauseStart<=pauseLimit;
    }

    private boolean blockResponsive(long now,String partial) {
        if (provisional && !paused) return false;
        if (paused && now<reactionUntil && now-pauseStart<RESPONSE_WAIT_MS+320) return true;
        boolean verifying=paused && nearCommit && now-lastVoice<=420
                && signals.condition(lastMain,transcriptAt,now,onset,false);
        boolean awaitingQuestion=questionThrough>=0 && now-pauseStart<RESPONSE_WAIT_MS;
        if (paused && (now-pauseStart>=pauseLimit || now-lastVoice>180 && !verifying && !awaitingQuestion)) {
            resume(now);
            return false;
        }
        // 近端检测每 20 ms 最多贡献一帧。单次冲击和两段相隔很远的语音都不算持续发声。
        boolean guard=bargeGuard && !quietVoice;
        boolean joined=guard && !paused && previousVoiceSince>=0 && now-previousVoiceSince<=860
                && (voiceFrames<10 || now-voiceSince<360);
        long since=joined ? previousVoiceSince : voiceSince;
        int strong=voiceFrames+(joined ? previousVoiceFrames : 0);
        if (!paused && (strong<10 || now-since<(quietVoice ? 520 : guard ? 260 : 360)
                || now-lastVoice>(guard ? 140 : 80) || now<lastVoice || requested())) return false;
        // 自述听记的两次短稿可暂缓第一次停播，避免主稿追上前把一个字切成两半。
        // 已经暂停的真插话仍按原判轮恢复，不能只凭这两次短稿重新放出旧声。
        if (!paused && guard && (signals.waitingForResponse(partial,transcriptAt,now,since)
                || signals.sameActivity(partial,transcriptAt,now,since))) return false;
        var evidence=signals.pauseEvidence(partial,transcriptAt,now,since,quietVoice,guard,
                paused && now-lastVoice<=60);
        if (joined && evidence.speechOnly()) return false;
        if (evidence==OverlapSignals.PauseEvidence.SOCIAL) {
            resume(now);
            return false;
        }
        if (evidence==OverlapSignals.PauseEvidence.NONE) return paused;
        // 先收到 speak、后收到识别时，首份有效文字也能确认短问。沿用原暂停起点，不能续开一轮。
        if (awaitingWords && !evidence.speechOnly()) {
            awaitingWords=false;
            if (now-pauseStart<=120 && now-voiceSince<=480 && now-lastVoice<=140
                    && signals.compactQuestion(partial,transcriptAt,now,voiceSince))
                questionThrough=evidence.through();
        }
        if (!paused) {
            if (guard) {
                // 单拍 speak 可能先于附和转写到达。文字或 taken 到达时不必等下一拍。
                if (evidence.speechOnly() && (now!=lastVoice || !signals.repeatedSpeech(voiceSince))) return false;
                // 说完才到的短问句不能只靠末音保留。复核期间由新稿或原暂停上限控制恢复。
                if (now-voiceSince<=480 && signals.compactQuestion(partial,transcriptAt,now,voiceSince))
                    questionThrough=evidence.through();
                else if (now-since<360 || now-lastVoice>80) return false;
                awaitingWords=evidence.speechOnly();
            }
            sink.trace(evidence.trace(),evidence.through());
            pauseResponse(now);
        } else if (evidence.through()>pauseStart && now-lastVoice<=80) {
            pauseLimit=Math.max(pauseLimit,Math.min(RESPONSE_WAIT_MS+320,
                    evidence.through()-pauseStart+RESPONSE_WAIT_MS));
        }
        return true;
    }

    private void pauseResponse(long now) {
        provisional=paused=true;
        pauseStart=now;
        pauseLimit=RESPONSE_WAIT_MS;
        sink.trace("playback_paused",now);
    }

    private void resume(long at) {
        if (paused || shielding) sink.trace("playback_resumed",at);
        questionThrough=-1;
        awaitingWords=paused=shielding=false;
    }

    void taken(long at) {
        sink.trace("floor_taken",at);
        reset();
    }

    void dismiss(long at) {
        resume(at);
        reset();
    }

    private void reset() {
        recipient=Addressee.Target.UNKNOWN;
        recipientThrough=-1;
        growingAddress=false;
        pendingAddress=Addressee.Fragment.NONE;
        coverageUntil=-1;
        stableAgreement=awaitingWords=nearCommit=overlapping=provisional=paused=shielding=beforeStart=quietVoice=supportedPause=false;
        onset=pauseStart=latestHint=transcriptAt=promptThrough=-1;
        voiceSince=lastVoice=reactionUntil=questionThrough=-1;
        voiceFrames=previousVoiceFrames=softFrames=spokenMs=0;
        countedThrough=-1;
        previousVoiceSince=softAt=-1;
        pauseLimit=MAX_PAUSE_MS;
        intent=inferredText=lastMain=pairedReaction="";
        waitingReaction.clear();
        signals.clear();
    }
}
