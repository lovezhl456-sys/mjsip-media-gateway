package com.remond.speechgateway.voicetest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.routing.SipRoutingProperties;
import com.remond.speechgateway.diagnostics.CallJournal;
import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.WsRtpMediaSession;
import com.remond.speechgateway.service.GatewaySession;
import com.remond.speechgateway.service.SessionCreateCommand;
import com.remond.speechgateway.service.SessionManager;
import com.remond.speechgateway.sip.TelephoneSeat;
import com.remond.voicetest.MediaOffer;
import com.remond.voicetest.VoiceDialog;
import com.remond.voicetest.VoiceWriter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/** 每个连接一个对话。仅网关适配层知道开放的分机、会话准入、诊断和模型就绪条件。 */
final class VoiceTestCall implements VoiceDialog.Host {
    record Services(SessionManager sessions, GatewayProperties config, SipRoutingProperties routing,
                    TelephoneSeat seat, ObjectMapper json) {}

    private final WebSocketSession socket;
    private final Services services;
    private final VoiceWriter writer;
    private final VoiceDialog dialog = new VoiceDialog(this);
    private CallJournal journal = CallJournal.disabled();
    private SessionManager.Setup setup;
    private CompletableFuture<GatewaySession> prepared;
    private GatewaySession session;
    private WsRtpMediaSession media;
    private long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    private long lastInput, timeout, started, lastReport, rendered, cleared;
    private boolean answered, closed, keypad;
    private long lastKey;

    VoiceTestCall(WebSocketSession socket, Services services) {
        this.socket = socket;
        this.services = services;
        writer = new VoiceWriter(new VoiceWriter.Sink() {
            @Override public void text(String value) throws IOException { socket.sendMessage(new TextMessage(value));
                services.sessions().tracing().text("ws","out",value); }
            @Override public void binary(byte[] value) throws IOException { socket.sendMessage(new BinaryMessage(value)); }
        });
    }

    WebSocketSession socket() { return socket; }
    @Override public void send(String text) { writer.signal(text); }

    synchronized void text(String value) throws IOException {
        if (closed) return;
        if (!value.startsWith("{")) {
            services.sessions().tracing().text("ws","in",value);
            dialog.receive(value);
            return;
        }
        if (value.length() > 384) throw new IllegalArgumentException("event size");
        if (dialog.state() != VoiceDialog.State.ACTIVE) return;
        var event = services.json().readTree(value);
        String type = event.path("type").asText();
        if (type.equals("keypad")) {
            if (!keypad) throw new IllegalArgumentException("keypad unavailable");
            String digit = event.path("digit").asText("");
            long sequence = event.path("seq").asLong(-1);
            if (!digit.matches("[0-9*#]") || sequence < 1 || sequence > 2048)
                throw new IllegalArgumentException("invalid key");
            if (sequence > lastKey) {
                lastKey = sequence;
                media.key(digit);
            }
            return;
        }
        long generation = event.path("generation").asLong(-1);
        if (generation < 1) throw new IllegalArgumentException("missing generation");
        switch (type) {
            case "rendered" -> {
                rendered = Math.max(rendered, event.path("count").asLong());
                long now = System.nanoTime();
                if (lastReport == 0 || event.path("onset").asBoolean() && now - lastReport >= 250_000_000L) {
                    lastReport = now;
                    if (session!=null) session.trace().event("media","rendered","",Map.of("generation",generation,
                            "queueMs",event.path("queueMs").asInt(),"gaps",event.path("gaps").asInt(),
                            "refills",event.path("refills").asInt(),"stale",event.path("stale").asInt(),
                            "frames",event.path("frames").asInt(),"rendered",rendered));
                    journal.event("ws_rendered", 0, -1, "", Map.of("generation",generation,
                            "onset",event.path("onset").asBoolean(),
                            "sequence",event.path("seq").asLong(),"queueMs",event.path("queueMs").asInt()));
                }
            }
            case "cleared" -> {
                cleared += Math.max(0, event.path("discarded").asInt());
                journal.event("ws_cleared",0,-1,"",Map.of("generation",generation,"discarded",cleared));
            }
            default -> throw new IllegalArgumentException("event type");
        }
    }

    synchronized void audio(ByteBuffer packet) {
        if (closed || dialog.state() != VoiceDialog.State.ACTIVE) return;
        media.receive(packet);
        lastInput = System.nanoTime();
        if (media.receivedRtpPackets() == 1) journal.event("ws_first_rtp",0,-1,"",Map.of());
    }

    @Override public int prepare(String number, String callId, MediaOffer offer) {
        started = System.nanoTime();
        var route = services.routing().routes().get(number);
        if (route == null || !route.usesAtd()) return 404;
        keypad = "9988".equals(number) && route.playbook();
        if (!"9989".equals(number) && !keypad) return 404;
        int refusal = services.seat().admitBrowser(this, socket.getRemoteAddress());
        if (refusal != 0) return refusal;
        var codec = offer.payloadType() == 0 ? Codec.PCMU : Codec.PCMA;
        try {
            journal = CallJournal.begin(false,codec.name(),started);
            journal.event("sip_invite",0,-1,"",Map.of("transport","voice_test_ws"));
        } catch (RuntimeException unavailable) { journal = CallJournal.disabled(); }
        media = new WsRtpMediaSession(offer, writer);
        timeout = TimeUnit.SECONDS.toNanos(route.rtpTimeoutSeconds() != null ? route.rtpTimeoutSeconds()
                : services.config().media().rtpTimeoutSeconds());
        int rate = route.sampleRate() != null ? route.sampleRate() : services.config().agent().sampleRate();
        var command = SessionCreateCommand.webSocket(callId, media,
                new SessionCreateCommand.SpeechRoute(number, rate, null, route.uplinkDenoise()));
        try {
            journal.event("sip_setup",0,-1,"",Map.of());
            deadline = started + TimeUnit.MILLISECONDS.toNanos(services.sessions().sipTimeoutMs());
            setup = services.sessions().beginSipSession(command,number,journal);
            prepared = setup.completion().toCompletableFuture();
            return 0;
        } catch (RuntimeException unavailable) {
            return 503;
        }
    }

    synchronized boolean expired() {
        if (closed || !socket.isOpen()) return true;
        if (writer.unhealthy()) throw new IllegalStateException("WS writer stalled");
        long now = System.nanoTime();
        switch (dialog.state()) {
            case PREPARING -> {
                if (now >= deadline || prepared.isCompletedExceptionally()) dialog.reject(503);
                else if (prepared.isDone()) {
                    session = prepared.join();
                    var status = session.speechStatus().state();
                    if (!session.isActive() || status == SpeechStatus.State.UNAVAILABLE) dialog.reject(503);
                    else if (status != SpeechStatus.State.CONNECTING) {
                        deadline = now + TimeUnit.SECONDS.toNanos(5);
                        dialog.ready(session.sdpAnswer(),journal.id());
                        journal.event("sip_answer",0,-1,"",Map.of());
                        setup.timing().elapsed("sip.answer",0,started,true);
                    }
                }
            }
            case ACTIVE -> {
                if (!session.isActive() || media.failed() || session.speechStatus().state() == SpeechStatus.State.UNAVAILABLE)
                    dialog.hangup("speech_unavailable");
                else if (session.hangupRequested()) dialog.hangup("playbook_end");
                else if (now - lastInput >= timeout) dialog.hangup("rtp_timeout");
            }
            case WAIT_ACK -> {
                if (now >= deadline) {
                    dialog.end("ack_timeout");
                    return true;
                }
            }
            default -> { return now >= deadline; }
        }
        return false;
    }

    @Override public void answered() {
        answered = true;
        lastInput = System.nanoTime();
        journal.event("sip_ack",0,-1,"",Map.of());
        session.onSipAnswered(false); // WS 有自己的连续 20 ms 输出时钟。
    }

    @Override public void release(String reason) {
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        writer.stopAudio();
        if (media != null) {
            journal.event("ws_media",0,-1,"",Map.of("rx",media.receivedRtpPackets(),"tx",writer.sent(),
                    "discarded",media.discarded(),"skipped",media.skipped(),"overruns",writer.overruns(),
                    "rendered",rendered,"cleared",cleared));
        }
        boolean failed = !answered || "rtp_timeout".equals(reason) || "speech_unavailable".equals(reason);
        if (failed) journal.event("failed",0,-1,"",Map.of("stage","sip","reason",reason));
        journal.event("sip_end",0,-1,"",Map.of("reason",reason,"answered",answered));
        if (setup == null) {
            if (media != null) media.close();
            services.seat().release(this);
            journal.finish("failed");
            return;
        }
        services.seat().releaseAfter(this,setup.released());
        setup.released().whenComplete((unused,error) -> {
            media.close();
            if (session == null || error != null) journal.finish("failed");
        });
        setup.cancel();
    }

    synchronized void close() {
        if (closed) return;
        closed = true;
        try { dialog.end("closed"); }
        finally { writer.close(); }
    }
}
