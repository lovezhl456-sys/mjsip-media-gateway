package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.audio.SpeechActivity;
import com.remond.speechgateway.provider.atd.audio.WebRtcVad;
import com.remond.speechgateway.provider.atd.inference.SpeakerVerifier;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** 旁路能力彼此独立。丢失原生库或声纹服务不改变主识别、ATD 和弱音处理。 */
final class CallerEvidence implements AutoCloseable {
    private final SpeechActivity activity;
    private final SpeakerWindow speaker;
    private final BiConsumer<String,Long> trace;
    private WebRtcVad vad;
    private boolean vadError,speakerError;
    private long currentTurn,risingAt=-1;

    CallerEvidence(boolean enabled,SpeechActivity.Marker marker,Consumer<Runnable> loop,
                   BiConsumer<String,Long> trace) {
        this.trace=trace;
        activity=new SpeechActivity(marker);
        String path=enabled ? System.getProperty("mjsip.atd.vadLibrary","") : "";
        if (!path.isBlank()) {
            try { vad=new WebRtcVad(path); }
            catch (LinkageError | RuntimeException unavailable) { vadError=true; }
        }
        SpeakerWindow selected=null;
        String port=enabled ? System.getProperty("mjsip.atd.speakerPort","") : "";
        if (!port.isBlank()) {
            try { selected=new SpeakerWindow(SpeakerVerifier.local(Integer.parseInt(port)),loop,trace); }
            catch (IllegalArgumentException unavailable) { speakerError=true; }
        }
        speaker=selected;
    }

    void begin(long turn,boolean isolated) {
        currentTurn=turn;
        if (speaker!=null) speaker.begin(turn,isolated);
    }

    void finish(long turn) {
        if (speaker!=null) speaker.finish(turn);
        if (currentTurn==turn) currentTurn=0;
    }

    void accepted(long turn,String text,boolean safe,long now) {
        if (speaker==null) return;
        if (Addressee.handoff(text)) {
            speaker.handoff();
            trace.accept("speaker_handoff",now);
        } else speaker.commit(turn,safe && !text.isBlank());
    }

    boolean rising(long now) { return risingAt==now && speaking(); }
    boolean speaking() { return vad!=null && activity.active(); }
    boolean other(long at) { return speaker!=null && speaker.other(at); }

    synchronized void frame(byte[] raw,byte[] pcm,long end,long timestampNs,boolean near,boolean echo) {
        if (vad!=null) {
            int result;
            try { result=vad.process(raw); } catch (LinkageError invalid) { result=-1; }
            if (result<0) {
                closeVad();
                vadError=true;
            } else {
                boolean previous=activity.active();
                if (activity.frame(result>0 && !echo,end,timestampNs,currentTurn) && !previous) risingAt=end;
            }
        }
        if (vadError) { trace.accept("vad_unavailable",end); vadError=false; }
        if (speakerError) { trace.accept("speaker_unavailable",end); speakerError=false; }
        if (speaker!=null) speaker.frame(pcm,end,near && (vad==null || activity.active()),echo);
    }

    private void closeVad() {
        if (vad!=null) try { vad.close(); } catch (LinkageError ignored) { }
        vad=null;
    }

    @Override public synchronized void close() {
        closeVad();
        if (speaker!=null) speaker.close();
    }
}
