package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.control.VoiceChannel;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** 仅供已有 /speech 部署使用。新推理端不接收指令、模型绑定和通话控制命令。 */
final class LegacySpeechChannel implements VoiceChannel {
    private final AtdSocket socket;
    LegacySpeechChannel(AtdSocket socket) { this.socket=socket; }

    @Override public void open(Settings s) {
        var hello=new LinkedHashMap<String,Object>(Map.of("type","open","instruction",s.instruction(),
                "usd_limit",s.limit(),"prefetch",s.prefetch(),"draft_tts",s.draftTts(),"model_pin",s.binding(),
                "measure_inflight",true,"short_asr",s.shortAsr(),"java_pid",ProcessHandle.current().pid(),
                "fast_start",s.fast()));
        hello.put("low_latency",s.lowLatency());
        hello.put("short_followup",s.shortFollowup());
        hello.put("refresh_followup",s.refresh());
        if (s.retain()) hello.put("retain_followup",true);
        if (s.recheck()) hello.put("recheck_warm",true);
        hello.put("recover_tts",true);
        socket.send(hello);
    }

    @Override public void input(byte[] pcm) { socket.send(pcm); }
    @Override public void listen(long id,long from,boolean overlap,boolean weak) {
        if (weak) socket.send(Map.of("type","asr.open","id",id,"from",from,"overlap",overlap,"weak",true));
        else socket.send(Map.of("type","asr.open","id",id,"from",from,"overlap",overlap));
    }
    @Override public void resume(long id) { socket.send(Map.of("type","asr.resume","id",id)); }
    @Override public void recognize(long id,long end,boolean terminal) {
        socket.send(Map.of("type",terminal?"asr.finalize":"asr.refresh","id",id,"through",end));
    }
    @Override public void reply(Action action,long id,long generation,long at,Map<String,Object> context) {
        var request=new LinkedHashMap<>(context);
        request.put("type","speech.reply."+action.name().toLowerCase(Locale.ROOT));
        request.put("id",id);
        request.put("generation",generation);
        request.put("at_ms",at);
        socket.send(request);
    }
    @Override public void synthesize(long id,String sentence) {
        socket.send(Map.of("type","tts.start","text",sentence,"id",id));
    }
    @Override public void cancel(long id,boolean draftOnly) {
        socket.send(Map.of("type",draftOnly?"speech.draft.cancel":"speech.reply.cancel","id",id));
    }
    @Override public void close() { socket.close(); }
}
