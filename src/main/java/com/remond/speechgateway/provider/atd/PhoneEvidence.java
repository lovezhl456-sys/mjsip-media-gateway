package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.JsonNode;
import com.remond.speechgateway.provider.atd.control.CallFailure;
import java.io.PrintStream;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** 只有隔离拨测显式启用。只记次数和时序，禁止记录音频、任务、模型原文和凭据。 */
final class PhoneEvidence implements AtdSpeechCall.Monitor {
    private static final Set<String> MARKS=Set.of(
            "ten_request","ten_finished","ten_unfinished","ten_wait","ten_pending","ten_no_match",
            "ten_late","ten_unavailable","ten_hold","ten_release","ten_shadow_hold","ten_resumed",
            "vad_start","vad_end","vad_limit","vad_unavailable","early_command",
            "speaker_match","speaker_other","speaker_unknown","speaker_reference","speaker_unavailable","speaker_handoff",
            "address_ai","address_other","address_unknown",
            "pending_ready","pending_address","local_question","tail_check","stable_followup","tail_refresh","measurement_conflict","asr_partial","asr_stable","draft_revised","draft_continued",
            "first_check","first_ready","first_blocked","first_unstable","last_voice",
            "end_voice_pending","end_voice_released","end_voice_resumed","end_voice_timeout",
            "eot_dynamic","eot_dynamic_low","eot_dynamic_guarded",
            "eot_low","eot_measured","eot_unstable","eot_guarded","responsive_asr","responsive_atd","paired_question","asr_first","asr_superseded",
            "detector_ready","detector_warming","detector_current","dual_turn","asr_only","asr_fallback","atd_rejected","atd_stalled","atd_disconnected","atd_protocol",
            "asr_open","asr_no_takeover","asr_end_stable","asr_end_safe","asr_confirm","first_tick","detector_late","turn_start","eager","turn_end","recovered_end","handoff_end_recovered","resumed","asr_final","asr_cached","asr_decoding","recovery_needed",
            "eot_hold","eot_release","atd_speak","overlap_short","atd_taken","atd_backchannel","atd_third_party",
            "draft_audio_hit","draft_audio_join","draft_audio_miss","draft_audio_fallback","draft_audio_unavailable",
            "reply_local","local_draft_reuse","draft","draft_first","draft_reuse","draft_miss","draft_failed","withdraw","commit_final",
            "commit_draft","llm_first","first_clause","tts_request","tts_audio","synthesis_failed","release","first_sent",
            "first_content","sentence_sent","queue_cleared","floor_requested","floor_taken","near_candidate",
            "weak_candidate","breath_hold","breath_resume","voiced_after_breath","shadow_hold","shadow_resume","shadow_voice",
            "playback_paused","playback_resumed","keep_speaking","wait_for_user","near_request","stale_output","echo_filtered",
            "field_changed","field_preserved","field_cleared","response_limited","response_complete",
            "goal_follow_up","goal_switch","goal_correction","goal_normal","goal_resume","goal_cancel",
            "notice_requested","notice_first_sent","notice_done","notice_failed","notice_timeout","notice_interrupted");
    private static final Set<String> AUDIO_REASONS=Set.of("no_clause","queued","running","text_changed",
            "unauthorized","ready","failed","cancelled");
    private static final Set<String> AUDIO_CLOCKS=Set.of("queued_at_us","started_at_us","finished_at_us",
            "decision_at_us","final_at_us","authorized_at_us");
    private static final AtdSpeechCall.Monitor NONE=new AtdSpeechCall.Monitor(){};
    private final String channel=UUID.randomUUID().toString();
    private final String pin;
    private final PrintStream out;
    private final LongSupplier clock;

    static AtdSpeechCall.Monitor local() {
        return select(System.getenv("MJSIP_ATD_TEST_PIN"),System.getenv("SIP_BIND_IP"),
                System.getenv("RTP_BIND_IP"),System.getenv("HTTP_BIND_IP"),System.out,System::nanoTime);
    }

    static AtdSpeechCall.Monitor select(String pin,String sip,String rtp,String http,PrintStream out,LongSupplier clock) {
        if (pin==null || pin.isEmpty())return NONE;
        if (!pin.matches("[0-9a-f]{64}") || !"127.0.0.1".equals(sip)
                || !"127.0.0.1".equals(rtp) || !"127.0.0.1".equals(http))
            throw new IllegalArgumentException("测试计时需要隔离回环与版本绑定");
        return new PhoneEvidence(pin,out,clock);
    }

    private PhoneEvidence(String pin,PrintStream out,LongSupplier clock) {
        this.pin=pin;
        this.out=out;
        this.clock=clock;
    }
    @Override public String binding(){return pin;}

    // 仅有显式回环拨测时才创建。输出阻塞或积压时舍弃观测，绝不阻塞媒体事件队列。
    private static final class ModelRows {
        private static final ThreadPoolExecutor WRITER=new ThreadPoolExecutor(0,1,15,TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(128),r->{
                    var thread=new Thread(r,"mjsip-model-timing");
                    thread.setDaemon(true);
                    return thread;
                },new ThreadPoolExecutor.DiscardPolicy());

        static void send(PrintStream output,String line) {
            WRITER.execute(()->output.println(line));
        }
    }

    @Override public void modelTiming(long id,long at,ModelTrace timing) {
        if (timing==null || id<=0) return;
        // 文字阶段没有 ASR 的音频覆盖位置。沿用七列头部，through 固定为 0。
        StringBuilder row=new StringBuilder("ATD_TIMING ").append(channel).append(' ')
                .append(clock.getAsLong()).append(" model ").append(id).append(" 0 ").append(at);
        timing.fields.forEach((key,value)->row.append(' ').append(key).append('=').append(value));
        ModelRows.send(out,row.toString());
    }

    @Override public void draftAudio(long id,long at,String reason,JsonNode timing) {
        // 独立于模型推理耗时。各字段只允许同一候选相对创建时刻的微秒数。
        if (id<=0 || reason==null || !AUDIO_REASONS.contains(reason) || timing==null
                || !timing.isObject() || !timing.has("decision_at_us") || timing.size()>AUDIO_CLOCKS.size()) return;
        StringBuilder row=new StringBuilder("ATD_TIMING ").append(channel).append(' ')
                .append(clock.getAsLong()).append(" draft_audio_").append(reason).append(' ').append(id)
                .append(" 0 ").append(at);
        var fields=timing.fields();
        while (fields.hasNext()) {
            var entry=fields.next();
            var value=entry.getValue();
            if (!AUDIO_CLOCKS.contains(entry.getKey()) || !value.isIntegralNumber() || !value.canConvertToLong()
                    || value.longValue()<0 || value.longValue()>600_000_000L) return;
            row.append(' ').append(entry.getKey()).append('=').append(value.longValue());
        }
        ModelRows.send(out,row.toString());
    }

    private void mark(String name,long through,long now,long owner) {
        out.println("ATD_PROBE "+channel+" "+clock.getAsLong()+" "+name+" "+owner+" "+through+" "+now);
    }
    @Override public void trace(String name,long through,long now,long owner) {
        if (MARKS.contains(name))mark(name,through,now,owner);
    }
    @Override public void timing(boolean asr,long id,long through,long at,Map<String,Long> fields) {
        // 固定格式与旧 ATD_PROBE 分开。只由本机隔离的电话测试端读取。
        StringBuilder row=new StringBuilder("ATD_TIMING ").append(channel).append(' ')
                .append(clock.getAsLong()).append(asr?" recognition ":" synthesis ")
                .append(id).append(' ').append(through).append(' ').append(at);
        fields.forEach((key,value)->row.append(' ').append(key).append('=').append(value));
        out.println(row);
    }
    @Override public void ready() {mark("ready",0,0,0);}
    @Override public void failed(String reason) {
        // 保留原失败标记。仅将代码中写死的故障分类发给显式启用的本机观测端。
        mark("failed",0,0,0);
        if (reason==null) return;
        if (CallFailure.known(reason)!=null) { mark(reason,0,0,0); return; }
        switch (reason) {
            case "atd_stalled","atd_disconnected","atd_rejected","speech_disconnected",
                 "speech_provider_failed","atd_protocol","atd_reply_timeout","atd_uplink_backlog",
                 "atd_audio_backlog","atd_setup_timeout","atd_frame_size","atd_output_rejected" -> mark(reason,0,0,0);
        }
    }
    @Override public void event(String kind,long id,String text) {
        if ("done".equals(kind) || "cancel".equals(kind))mark(kind,0,0,id);
    }
    @Override public void cost(JsonNode usage) {
        mark(usage.path("confirmed").asBoolean()?"metered":"reserved",0,0,usage.path("id").asLong());
    }
}
