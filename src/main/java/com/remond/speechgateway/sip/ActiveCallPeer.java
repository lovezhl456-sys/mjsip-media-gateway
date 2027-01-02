package com.remond.speechgateway.sip;

import com.remond.speechgateway.diagnostics.signal.CallTrace;

import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.domain.TranslationLanguages;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.media.local.LocalDownlink;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.service.SdpMediaOfferBuilder;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** 外层继续使用 GatewaySession。对端独立的 SIP 对话负责早发 SDP、确认、取消及双方挂断。 */
final class ActiveCallPeer implements SpeechBackend {
    private final AtomicBoolean closing = new AtomicBoolean();
    private final AtomicLong generation = new AtomicLong(1);
    private final Thread worker;
    private final ManagedPeer managed;
    private final PeerHandoff pair;
    private final boolean guarded;
    private final ReadbackInput readback;
    private final String downlinkId;
    private final BusinessEpoch business;
    private volatile SpeechStatus status = SpeechStatus.CONNECTING;
    private volatile PeerAudio audio;
    private final CallTrace.Leg trace;
    private volatile String failure = "active_call_offline";

    ActiveCallPeer(int port, String route, String probe, TranslationLanguages languages, boolean record, Output out, ManagedPeer managed, String pairing, boolean guarded) {
        this(port,route,probe,languages,record,out,managed,pairing,guarded,null);
    }

    ActiveCallPeer(int port, String route, String probe, TranslationLanguages languages, boolean record, Output out,
                   ManagedPeer managed, String pairing, boolean guarded, BusinessEpoch business) {
        this(port,route,probe,languages,record,out,managed,pairing,guarded,business,CallTrace.Leg.OFF);
    }

    ActiveCallPeer(int port,String route,String probe,TranslationLanguages languages,boolean record,Output out,
                   ManagedPeer managed,String pairing,boolean guarded,BusinessEpoch business,
                   CallTrace.Leg trace) {
        this.trace=trace;
        this.business=business;
        this.guarded = guarded;
        downlinkId = "9989".equals(route) && pairing != null ? probe : null;
        this.managed = managed;
        pair = pairing == null ? null : new PeerHandoff(java.nio.file.Path.of("direct-pairs"), probe, route, pairing);
        readback = managed != null && "9927".equals(route) ? new ReadbackInput() : null;
        StringBuilder extra = new StringBuilder();
        if (probe != null) {
            extra.append("X-Mjsip-Probe: ").append(probe).append("\r\n");
            if (record) extra.append("X-Active-Call-Record: yes\r\n");
        }
        if (languages != null) {
            extra.append("X-Mjsip-Translation: ").append(languages.source()).append(",")
                    .append(languages.target()).append("\r\n");
        }
        worker = new Thread(() -> serve(port, route, extra.toString(), out), "gateway-local-ai-sip");
        worker.setDaemon(true);
        worker.start();
    }

    private void serve(int port, String route, String extra, Output out) {
        StandbyAudio warm = null;
        try {
            long revision = business!=null ? business.initial() : managed == null ? 1 : managed.revision();
            if (business!=null && (revision==0 || business.lost())) return;
            PeerBinding recovered = null;
            if (pair != null && pair.standby()) {
                var first = pair.read();
                if (first.revision() != revision) return;
                status = SpeechStatus.READY;
                SpeechBackend.trace(out).mark("peer.standby",generation.get());
                if (guarded && downlinkId != null && LocalDownlink.hot()) {
                    warm = new StandbyAudio(downlinkId,first,out,generation);
                }
                recovered = guarded ? pair.awaitGuarded(first,closing,warm) : pair.awaitExit(first,closing);
                if (recovered == null) {
                    // 原内线的 UDP 错误会先撤销交接目录，业务监督器可能还未发布退出。
                    // 仅标记已完成配对的受管备用，建呼拒绝、主动挂断与普通内线沿用原失败原因。
                    if (business != null && !closing.get()) failure = "active_call_standby_lost";
                    return;
                }
                if (changed(recovered.revision())) return;
                revision = recovered.revision();
                // 保留原内线，故障转移时不能再次提交业务或重复开启原生录音。
                extra = extra.replace("X-Active-Call-Record: yes\r\n","");
            } else if (pair != null) {
                pair.reserve();
            }
            for (int attempt = 0; revision != 0 && !closing.get(); attempt++) {
                call(port,route,extra,out,revision,attempt > 0,recovered,warm);
                recovered = null;
                if (managed == null || closing.get() || attempt >= 3 || !"active_call_media".equals(failure))
                    return;
                // 只在已接通的媒体腿意外消失后等待同一托管引擎重启。
                // 不重拨浏览器，只续送无状态复述的短缺口，不在明确 BYE、拒接或非法 SDP 后重试。
                status = SpeechStatus.degraded("local_engine_restarting");
                out.interruptIfCurrent(generation.get(),"local engine restart");
                SpeechBackend.trace(out).mark("peer.reconnecting",generation.get());
                long limit = LoopbackDialog.now()+6000;
                long previous = revision;
                revision = 0;
                while (!closing.get() && LoopbackDialog.now()<limit) {
                    long next = managed.revision();
                    if (next > previous) { revision = next; break; }
                    Thread.sleep(30);
                }
                failure = "active_call_restart_timeout";
                // 原生录音已使用该编号。Java 继续在原通话的两条轨上记录完整时间线。
                extra = extra.replace("X-Active-Call-Record: yes\r\n","");
            }
        } catch (java.io.IOException unavailable) {
            failure = "pair_unavailable";
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            if (warm != null) warm.close();
            if (pair != null) pair.release();
            if (!closing.get() && !failure.equals("active_call_hangup") && (pair == null || !pair.standby())) {
                org.slf4j.LoggerFactory.getLogger(ActiveCallPeer.class).info("Local leg ended on route {}: {}",route,failure);
            }
            status = SpeechStatus.unavailable(failure);
        }
    }

    private boolean changed(long revision) {
        return business!=null ? business.lost() : managed != null && managed.revision() != revision;
    }

    private void call(int port, String route, String extra, Output out, long revision, boolean resuming, PeerBinding recovered, StandbyAudio warm) {
        failure = "active_call_offline";
        try (var sockets = PeerSockets.open(out,generation,pair,recovered,closing)) {
            var sip = sockets.sip();
            var media = sockets.media();
            sip.connect(new InetSocketAddress("127.0.0.1", port));
            sip.setSoTimeout(60);
            var dialog = new LoopbackDialog(sip, route, port, recovered);
            String attempt=java.util.UUID.randomUUID().toString();
            dialog.trace=trace.attempt(attempt);
            dialog.trace.bind(dialog.call,"peer");
            dialog.trace.event("peer",recovered!=null?"takeover":resuming?"redial":"dial",attempt,
                    java.util.Map.of("revision",revision));
            if (recovered == null) {
                var local = new SdpMediaOfferBuilder.RemoteRtp("127.0.0.1", media.port());
                var result = dialog.invite(SdpMediaOfferBuilder.build(local, Codec.PCMU, 101), extra,
                        () -> closing.get() || changed(revision), resuming ? 3000 : 12500);
                if (result.answer() == null) {
                    failure = result.failure();
                    return;
                }
                dialog.ack = dialog.request("ACK", "-ack", "");
                dialog.send(dialog.ack);
                boolean started = false;
                try {
                    if (closing.get() || result.failure() != null) return;
                    failure = "active_call_sdp";
                    var response = result.answer();
                    if (!response.hasBody() || !"application/sdp".equalsIgnoreCase(response.getBodyType())) return;
                    var answer = SdpOffer.parseLocalAnswer(response.getStringBody());
                    if (!"127.0.0.1".equals(answer.connectionAddress()) || !answer.supports(SdpCodec.PCMU)
                            || answer.audioPort() < 1024 || answer.telephoneEventPayloadType().orElse(101) != 101) return;
                    boolean events = answer.telephoneEventPayloadType().isPresent();
                    if (pair != null) pair.publish(dialog,media,answer.audioPort(),events,revision);
                    media.start(answer.audioPort(), events, "9989".equals(route), downlinkId);
                    started = true;
                } finally {
                    if (!started && !changed(revision)) dialog.hangup();
                }
            } else {
                dialog.ack = dialog.request("ACK", "-ack", "");
                // 接管者也要发布自己的归属及发送时钟。后续补位只建立浏览器腿，不重拨业务。
                pair.publish(dialog,media,recovered.remote(),recovered.events(),revision);
                media.start(recovered.remote(), recovered.events(), "9989".equals(route), downlinkId,warm);
                SpeechBackend.trace(out).mark("peer.taken_over",generation.get());
            }
            boolean remoteEnded = false;
            try {
                audio = media;
                status = SpeechStatus.READY;
                failure = "active_call_media";
                if (resuming) SpeechBackend.trace(out).mark("peer.reconnected",generation.get());
                while (!closing.get() && media.healthy() && !changed(revision)) {
                    var m = dialog.receive();
                    if (m == null) continue;
                    if (m.isRequest()) {
                        dialog.acceptBye(m);
                        remoteEnded = true;
                        failure = "active_call_hangup";
                        return;
                    }
                    dialog.repeatAck(m);
                }
            } finally {
                audio = null;
                if (!remoteEnded && !changed(revision)) dialog.hangup();
            }
        } catch (Exception unavailable) {
            // 禁止记录 SDP、凭据和对端原始响应。只保留本机失败阶段与异常类型。
            if (!closing.get()) org.slf4j.LoggerFactory.getLogger(ActiveCallPeer.class)
                    .info("Local leg failure at {}: {}",failure,unavailable.getClass().getSimpleName());
        }
    }

    @Override public boolean usesTelephonePcm() { return true; }
    @Override public SpeechStatus status() {
        if (business!=null && business.lost()) {
            // 通知两端的 SIP 工作线程释放旧端口。巡检线程不等待 join，不向新业务发送旧 BYE。
            closing.set(true);
            return SpeechStatus.unavailable("managed_business_lost");
        }
        return status;
    }

    @Override public void accept(long current, PcmPacket packet) {
        var peer = audio;
        if (generation.get() != current || closing.get()) return;
        if (readback == null) {
            if (peer != null) peer.offer(current, packet.pcm16le());
            return;
        }
        boolean connected = peer != null && peer.healthy();
        byte[] next = readback.next(packet.timestampNs(), packet.pcm16le(), connected);
        if (connected && next != null) peer.offer(current, next);
    }

    @Override public void discardTelephoneInputBefore(long cutNanos) {
        // 外部打断、保持、桥接和返回均须清空，防止接续前一方或前一轮的话音。
        if (readback != null) readback.clear();
    }

    @Override public void dtmf(String digit) {
        var peer = audio;
        if (peer != null) peer.digit(digit);
    }

    @Override public void interrupt(long current) {
        generation.set(current);
    }

    @Override public void close() {
        if (!closing.compareAndSet(false, true) && business==null) return;
        try {
            worker.join(2600);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
