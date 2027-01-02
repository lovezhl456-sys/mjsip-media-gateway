package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.diagnostics.TurnProfile;
import com.remond.speechgateway.provider.atd.ack.WaitingCue;
import com.remond.speechgateway.provider.atd.control.VoiceChannel;
import java.util.Map;
import java.util.ArrayList;
import java.util.function.Predicate;

/** 把策略文件的请求、模式与运行条件归并为同一份结果。进程是否健康由监督器单独核对。 */
final class TurnFeatures {
    private TurnFeatures() {}

    record Preparation(boolean ahead, boolean freshTail, boolean confirmQuestion, QuestionTiming timing,
                       AtdTurns.FollowUp followUp, boolean fast, boolean latency, boolean eot) {}
    record Playback(boolean contextFocus, boolean focusAfterAudio, boolean replyHead,
                    boolean trimFirst, boolean stopCue, boolean localAck, boolean detectRecipient) {}

    record Startup(Preparation preparation, Playback playback, VoiceChannel.Settings channel) {
        AtdTurns turns(TurnSink sink, TurnMode mode, TenEvidence ten) {
            var p = preparation;
            return new AtdTurns(sink, channel.prefetch(), p.eot(), channel.shortAsr(), p.fast(), p.latency(),
                    p.followUp(), p.timing(), mode, ten);
        }
    }

    static Startup startup(AtdOptions options, String binding, boolean scripted) {
        return startup(options, binding, scripted, System.getenv(), Boolean::getBoolean);
    }

    /** 每通读取一次配置。探针绑定、剧本和兼容模式各自保留原来的推理与预取边界。 */
    static Startup startup(AtdOptions options, String binding, boolean scripted,
                           Map<String, String> env, Predicate<String> flags) {
        Predicate<String> enabled = name -> !"off".equalsIgnoreCase(env.get("MJSIP_ATD_" + name));
        boolean java = options.javaControl();
        boolean overlap = enabled.test("OVERLAP");
        boolean fast = enabled.test("FAST");
        boolean latency = fast && enabled.test("LATENCY");
        boolean eot = enabled.test("EOT");
        boolean prepare = latency && options.prefetch();
        boolean ahead = prepare && enabled.test("EARLY_QUESTION");
        boolean tail = java && flags.test("mjsip.atd.tailCheck");
        boolean pause = java && flags.test("mjsip.atd.responsivePause");
        boolean verify = java && prepare;
        var timing = new QuestionTiming(verify && ahead && flags.test("mjsip.atd.firstQuestion"),
                verify && eot && flags.test("mjsip.atd.measuredEnd"), flags.test("mjsip.atd.dynamicEnd"));
        // 声学复核与单份本地转写起草分开决策。稳定转写也要遵守预取总开关。
        var follow = new AtdTurns.FollowUp(flags.test("mjsip.atd.earlyPause"), flags.test("mjsip.atd.earlyRefresh"),
                flags.test("mjsip.atd.confirmedEnd"), tail, prepare && options.localDraftEnabled(env), pause);
        var preparation = new Preparation(ahead, verify && ahead && tail, ahead && enabled.test("FOLLOWUP_END"),
                timing, follow, fast, latency, eot);
        var playback = new Playback(java && flags.test("mjsip.atd.contextFocus"), prepare && flags.test("mjsip.atd.focusAfterAudio"),
                prepare && flags.test("mjsip.atd.replyHead"), java && flags.test("mjsip.atd.trimFirst"), pause && overlap,
                !scripted && java && flags.test("mjsip.atd.localAck"), java && flags.test("mjsip.atd.addressee"));
        boolean preload = !scripted && options.prefetch();
        boolean refresh = preload && ahead && enabled.test("FOLLOWUP_WARM");
        boolean retain = refresh && flags.test("mjsip.atd.retainWarm");
        var channel = new VoiceChannel.Settings(scripted ? "" : options.instruction(), binding, options.limit(),
                preload, preload && enabled.test("DRAFT_TTS"), overlap, fast && preload, latency && preload,
                latency && preload && "on".equals(env.get("MJSIP_ATD_SHORT_FOLLOWUP")),
                refresh, retain, retain && flags.test("mjsip.atd.recheckWarm"));
        return new Startup(preparation, playback, channel);
    }

    static TurnProfile current(AtdOptions input, WaitingCue cue,TurnMode turnMode,TenEvidence ten) {
        var profile=resolve(input, System.getenv().getOrDefault("ATD_TURN_POLICY","standard"),
                name -> Boolean.getBoolean("mjsip.atd."+name), AtdOptions::enabled, cue!=null);
        var features=new ArrayList<>(profile.features());
        if (ten!=null) {
            features.add(feature(name->true,ten.mode()==TenEvidence.Mode.GUARD ? "tenGuard":"tenShadow",""));
        } else if (!"off".equals(System.getenv().getOrDefault("MJSIP_ATD_TEN_MODE","off"))) {
            features.add(new TurnProfile.Feature("ten",true,"ten_unavailable"));
        }
        if (turnMode!=TurnMode.REQUIRED)
            features.add(feature(name->true,turnMode==TurnMode.ASR ? "asrOnly":"dualTurn",""));
        return new TurnProfile(profile.policy(),features,new TurnProfile.AckTiming(
                cue==null ? 0 : cue.afterMs(), WaitingCue.defaultAfterMs(),WaitingCue.managed()));
    }

    static TurnProfile resolve(AtdOptions input, String policy, Predicate<String> flags,
                               Predicate<String> env, boolean cueLoaded) {
        var rows=new ArrayList<TurnProfile.Feature>();
        var mode=input.javaControl() ? "" : "legacy";
        var latency=!env.test("MJSIP_ATD_FAST") ? "fast_off"
                : !env.test("MJSIP_ATD_LATENCY") ? "latency_off" : "";
        var prefetch=input.prefetch() ? "" : "prefetch_off";
        var eot=env.test("MJSIP_ATD_EOT") ? "" : "eot_off";
        var overlap=env.test("MJSIP_ATD_OVERLAP") ? "" : "overlap_off";
        var timing=first(mode,latency,prefetch,eot);
        var pause=first(mode,latency,overlap);
        rows.add(feature(flags,"measuredEnd",timing));
        rows.add(feature(flags,"dynamicEnd",first(timing,flags.test("measuredEnd") ? "" : "measured_off")));
        rows.add(feature(flags,"previewHead",first(mode,prefetch,env.test("MJSIP_ATD_DRAFT_TTS") ? "" : "draft_tts_off")));
        rows.add(feature(flags,"trimFirst",mode));
        rows.add(feature(flags,"localAck",first(mode,cueLoaded ? "" : "cue_unavailable")));
        rows.add(feature(flags,"responsivePause",pause));
        rows.add(feature(flags,"bargeGuard",first(pause,flags.test("responsivePause") ? "" : "pause_off")));
        rows.add(feature(flags,"contextFocus",mode));
        if (flags.test("firstQuestion")) rows.add(feature(flags,"firstQuestion",first(mode,latency,prefetch,
                env.test("MJSIP_ATD_EARLY_QUESTION") ? "" : "early_off")));
        if (flags.test("focusAfterAudio")) rows.add(feature(flags,"focusAfterAudio",first(mode,latency,prefetch)));
        rows.add(feature(flags,"confirmedEnd",first(latency,prefetch,eot,
                env.test("MJSIP_ATD_EARLY_QUESTION") && env.test("MJSIP_ATD_FOLLOWUP_END") ? "" : "followup_off")));
        rows.add(feature(flags,"tailCheck",first(mode,latency,prefetch)));
        if (flags.test("idleCatchUp")) rows.add(feature(flags,"idleCatchUp",mode));
        return new TurnProfile(policy,rows);
    }

    private static TurnProfile.Feature feature(Predicate<String> flags, String name,String blocked) {
        boolean requested=flags.test(name);
        return new TurnProfile.Feature(name,requested,requested ? blocked : "not_requested");
    }
    private static String first(String... reasons) {
        for (String reason:reasons) if (!reason.isEmpty()) return reason;
        return "";
    }
}
