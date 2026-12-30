package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.diagnostics.TurnProfile;
import com.remond.speechgateway.provider.atd.ack.WaitingCue;
import java.util.ArrayList;
import java.util.function.Predicate;

/** 把策略文件的请求、模式与运行条件归并为同一份结果。进程是否健康由监督器单独核对。 */
final class TurnFeatures {
    private TurnFeatures() {}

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
