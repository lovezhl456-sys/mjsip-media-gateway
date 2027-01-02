package com.remond.speechgateway.media;

import com.remond.speechgateway.media.local.LocalDownlink;
import com.remond.speechgateway.media.engine.PacketEngine;
import com.remond.speechgateway.support.CleanupAccumulator;
import com.remond.speechgateway.support.CloseCompletion;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import org.restcomm.media.core.component.audio.AudioComponent;
import org.restcomm.media.core.component.audio.AudioSplitter;
import org.restcomm.media.core.component.oob.OOBComponent;
import org.restcomm.media.core.component.oob.OOBSplitter;
import org.restcomm.media.core.rtp.channels.AudioChannel;
import org.restcomm.media.core.scheduler.PriorityQueueScheduler;
import org.restcomm.media.core.spi.ConnectionMode;
import com.remond.speechgateway.media.rtp.RtpEndpoint;

final class MediaCoreSession implements MediaSessionPort {

    private final AudioChannel channel;
    private final int componentId;
    private final int rtpPort;
    private boolean protectedUplink;
    private volatile IdleUplinkRecovery idleRecovery;
    private volatile LocalDownlink.Sender downlink;
    private final AudioSplitter audioSplitter;
    private final OOBSplitter oobSplitter;
    private final AudioComponent gatewayAudio;
    private final OOBComponent gatewayOob;
    private final MediaCorePcmSource pcmSource;
    private final MediaCorePcmSink pcmSink;
    private final MediaCoreDtmfSink dtmfSink;
    private final CallRecording recording;
    private final boolean recordTransmittedPcm;
    private final BoundedMediaDispatcher callbacks;
    private final String localRtpAddress;
    private volatile PacketEngine engine;
    private volatile RtpEndpoint peer;
    private volatile long mediaEpoch;
    private volatile boolean transmitting=true;
    private int initialMs;
    private volatile long refreshes,moves,holds,resumes;
    private final com.remond.speechgateway.media.dsp.AcousticProcessor.Mode front;
    private final int payloadType;
    @Override public com.remond.speechgateway.media.dsp.AcousticProcessor.Mode frontend() {return front;}
    private final String sdpAnswer;
    private final Runnable onClose;
    private final Runnable onClosing;
    private final CloseCompletion closeCompletion = new CloseCompletion();
    private volatile Consumer<PcmPacket> pcmListener = ignored -> { };
    private volatile Consumer<DtmfPacket> dtmfListener = ignored -> { };

    MediaCoreSession(
            AudioChannel channel,
            PriorityQueueScheduler scheduler,
            ScheduledExecutorService rtpSendClock,
            int componentId,
            int outboundQueueFrames,
            String sdpAnswer,
            Runnable onClosing,
            Runnable onClose,
            LongConsumer callbackStarted,
            LongConsumer callbackDropRecorder,
            Runnable playbackDropRecorder,
            CallRecording recording, PacketEngine engine,String frontend,int payloadType) {
        this.payloadType=payloadType;
        front=com.remond.speechgateway.media.dsp.AcousticProcessor.Mode.valueOf(frontend.toUpperCase(java.util.Locale.ROOT));
        this.engine=engine;
        this.recording = recording;
        this.componentId = componentId;
        this.channel = Objects.requireNonNull(channel, "channel");
        this.channel.enableAudioPlayoutClock(rtpSendClock, playbackDropRecorder);
        this.channel.setPlaybackGeneration(MediaCorePcmSource.INITIAL_GENERATION);
        this.sdpAnswer = Objects.requireNonNull(sdpAnswer, "sdpAnswer");
        this.onClosing = Objects.requireNonNull(onClosing, "onClosing");
        this.onClose = Objects.requireNonNull(onClose, "onClose");
        this.localRtpAddress = channel.getRtpAddress() + ":" + channel.getRtpPort();
        this.callbacks = new BoundedMediaDispatcher(
                "speech-gateway-media-callback-" + componentId,
                Math.max(8, outboundQueueFrames),
                callbackDropRecorder);

        this.pcmSource = new MediaCorePcmSource(componentId, outboundQueueFrames, scheduler,
                playbackDropRecorder);
        this.pcmSink = new MediaCorePcmSink(
                "gateway-pcm-sink-" + componentId,
                componentId + 1,
                scheduler);
        // SRTP 发包回调中的负载已经加密。仅在发送收据到达后写入对应的编码前 PCM。
        this.recordTransmittedPcm = recording != null && (channel.isDtlsEnabled() || engine!=null && engine.outputType()>=0);
        rtpPort = channel.getRtpPort();
        FrameTimeline.mark(FrameTimeline.Step.OPEN, rtpPort, componentId, channel.isDtlsEnabled() ? 1 : 0);
        if (FrameTimeline.ACTIVE || recording != null && !recordTransmittedPcm) {
            channel.setSentAudioListener(this::sent);
        }
        this.pcmSink.setListener(packet -> {
            long epoch=mediaEpoch;
            if((epoch&1)!=0) return;
            if (FrameTimeline.ACTIVE) FrameTimeline.mark(FrameTimeline.Step.INPUT, componentId, packet.timestampNs(),
                    FrameTimeline.activity(packet.pcm16le()));
            if (recording != null) {
                recording.received(packet);
            }
            var recovery=idleRecovery;
            PcmPacket extra=recovery==null ? null : recovery.next(packet);
            if (extra!=null && FrameTimeline.ACTIVE) {
                FrameTimeline.mark(FrameTimeline.Step.IDLE_DRAIN,componentId,extra.timestampNs(),recovery.recovered());
                FrameTimeline.mark(FrameTimeline.Step.INPUT,componentId,extra.timestampNs(),FrameTimeline.activity(extra.pcm16le()));
            }
            callbacks.dispatch(() -> {
                if(epoch!=mediaEpoch) return;
                callbackStarted.accept(packet.timestampNs());
                pcmListener.accept(packet);
                if (extra!=null) {
                    callbackStarted.accept(extra.timestampNs());
                    pcmListener.accept(extra);
                }
            });
        });
        this.gatewayAudio = new AudioComponent(componentId);
        this.gatewayAudio.addInput(pcmSource.input());
        this.gatewayAudio.addOutput(pcmSink.output());
        this.gatewayAudio.updateMode(true, true);

        this.audioSplitter = new AudioSplitter(scheduler);
        this.audioSplitter.addInsideComponent(channel.getAudioComponent());
        this.audioSplitter.addOutsideComponent(gatewayAudio);

        this.dtmfSink = new MediaCoreDtmfSink(
                "gateway-dtmf-sink-" + componentId,
                componentId + 2,
                scheduler);
        this.dtmfSink.setListener(packet -> {
            long epoch=mediaEpoch;
            if((epoch&1)==0) callbacks.dispatchControl(() -> {
                if(epoch==mediaEpoch) dtmfListener.accept(packet);
            });
        });
        this.gatewayOob = new OOBComponent(componentId + 3);
        this.gatewayOob.addOutput(dtmfSink.output());
        this.gatewayOob.updateMode(true, true);
        this.oobSplitter = new OOBSplitter(scheduler);
        this.oobSplitter.addInsideComponent(channel.getAudioOobComponent());
        this.oobSplitter.addOutsideComponent(gatewayOob);

        startComponents();
    }

    @Override public java.util.Map<String,Long> audioMetrics() {
        var data=engine==null?java.util.Map.of("adaptive",0L,"payloadType",(long)payloadType,
                "clockRate",8000L,"pcmRate",8000L):engine.metrics();
        var result=new java.util.LinkedHashMap<>(data);
        if(recording!=null) recording.metrics(result);
        var endpoint=peer;
        if(endpoint!=null) {
            result.put("packetHintMs",(long)endpoint.packetMs());
            result.put("txPacketMs",20L);
            result.put("mediaRefreshes",refreshes);
            result.put("mediaMoves",moves);
            result.put("mediaHolds",holds);
            result.put("mediaResumes",resumes);
            result.put("mediaReceive",endpoint.direction().receive?1L:0L);
            result.put("mediaSend",endpoint.direction().send?1L:0L);
        }
        return java.util.Map.copyOf(result);
    }

    void initialPeer(RtpEndpoint endpoint,int initialMs) {
        peer=endpoint;
        this.initialMs=initialMs;
    }

    private void connect(RtpEndpoint endpoint) {
        channel.connectRtp(endpoint.address(),endpoint.port());
        channel.connectRtcp(endpoint.address(),endpoint.port()+1);
        if(!channel.connectedTo(endpoint.address(),endpoint.port())) throw new IllegalStateException("RTP 或 RTCP 不能连接");
    }

    private void restoreMode(RtpEndpoint endpoint) {
        channel.setConnectionMode(switch(endpoint.direction()) {
            case DUPLEX -> ConnectionMode.SEND_RECV;
            case RECEIVE -> ConnectionMode.RECV_ONLY;
            case SEND -> ConnectionMode.SEND_ONLY;
            case HELD -> ConnectionMode.INACTIVE;
        });
        transmitting=endpoint.direction().send;
    }

    @Override public synchronized boolean refreshRtp(RtpEndpoint requested,Runnable cut) {
        var previous=peer;
        if(previous==null || closeCompletion.hasStarted()) return false;
        if(requested.equals(previous)) {refreshes++;return true;}
        boolean moved=requested.moves(previous);
        if(moved && downlink!=null) return false;
        // 暂停收发后才改两只套接字。旧帧和排队中的按键不能穿越换端或保持边界。
        mediaEpoch++;
        transmitting=false;
        try {
            channel.setConnectionMode(ConnectionMode.INACTIVE);
            if(moved) {
                try {connect(requested);}
                catch(RuntimeException unavailable) {
                    connect(previous);
                    restoreMode(previous);
                    return false;
                }
            }
            cut.run();
            channel.discardQueuedG711();
            if(engine==null && requested.packetMs()!=20) {
                engine=PacketEngine.narrow(payloadType,initialMs,false);
                idleRecovery=null;
                channel.setAudioEngine(engine);
            }
            if(engine!=null) engine.changePeer();
            peer=requested;
            restoreMode(requested);
            refreshes++;
            if(moved) moves++;
            if(previous.direction()==RtpEndpoint.Direction.DUPLEX && requested.direction()!=previous.direction()) holds++;
            if(requested.direction()==RtpEndpoint.Direction.DUPLEX && requested.direction()!=previous.direction()) resumes++;
            return true;
        } finally {
            mediaEpoch++;
        }
    }

    @Override public void enableIdleRecovery(java.util.function.BooleanSupplier eligible) {
        if (engine==null && recording==null && !channel.isDtlsEnabled() && !protectedUplink)
            idleRecovery=new IdleUplinkRecovery(eligible,channel::pollIdleG711);
    }

    @Override public void protectG711Uplink() {
        if (engine!=null || !guardSelected(System.getenv())) return;
        protectedUplink = true;
        channel.setG711Overflow(index -> FrameTimeline.mark(FrameTimeline.Step.OVERFLOW, componentId, index, 0));
        FrameTimeline.mark(FrameTimeline.Step.GUARD, componentId, 1, 0);
    }

    static boolean guardSelected(java.util.Map<String,String> env) {
        return "on".equals(env.get("MJSIP_UPLINK_GUARD")) && "127.0.0.1".equals(env.get("HTTP_BIND_IP"))
                && "127.0.0.1".equals(env.get("RTP_BIND_IP")) && "127.0.0.1".equals(env.get("SIP_BIND_IP"));
    }

    @Override public void discardQueuedUplink() {
        if (engine==null && !protectedUplink) return;
        channel.discardQueuedG711();
        FrameTimeline.mark(FrameTimeline.Step.FLUSH, componentId, 0, 0);
    }

    void enableLocalDownlink(String id, int accessPort) {
        if (engine!=null && engine.outputType()>=0) return;
        downlink = LocalDownlink.publish(id,rtpPort,accessPort);
        if (downlink != null) channel.setSentAudioListener(this::sent);
    }

    private void sent(org.restcomm.media.core.rtp.RtpPacket packet) {
        if (FrameTimeline.ACTIVE)
            FrameTimeline.mark(FrameTimeline.Step.SEND,rtpPort,packet.getSeqNumber(),packet.getTimestamp());
        LocalDownlink.Sender sender = downlink;
        if (sender != null) sender.sent(packet);
        if (recording != null && !recordTransmittedPcm) recording.sent(packet);
    }

    private void startComponents() {
        boolean pcmSourceAttempted = false;
        boolean pcmSinkAttempted = false;
        boolean dtmfSinkAttempted = false;
        boolean channelModeAttempted = false;
        boolean audioSplitterAttempted = false;
        boolean oobSplitterAttempted = false;
        try {
            pcmSourceAttempted = true;
            pcmSource.activate();
            pcmSinkAttempted = true;
            pcmSink.activate();
            dtmfSinkAttempted = true;
            dtmfSink.activate();
            channelModeAttempted = true;
            channel.setConnectionMode(ConnectionMode.SEND_RECV);
            audioSplitterAttempted = true;
            audioSplitter.start();
            oobSplitterAttempted = true;
            oobSplitter.start();
        } catch (RuntimeException | Error startupFailure) {
            rollbackFailedStart(
                    pcmSourceAttempted,
                    pcmSinkAttempted,
                    dtmfSinkAttempted,
                    channelModeAttempted,
                    audioSplitterAttempted,
                    oobSplitterAttempted,
                    startupFailure);
            throw startupFailure;
        }
    }

    private void rollbackFailedStart(
            boolean pcmSourceAttempted,
            boolean pcmSinkAttempted,
            boolean dtmfSinkAttempted,
            boolean channelModeAttempted,
            boolean audioSplitterAttempted,
            boolean oobSplitterAttempted,
            Throwable startupFailure) {
        CleanupAccumulator cleanup = new CleanupAccumulator();
        if (oobSplitterAttempted) {
            cleanup.attempt(oobSplitter::stop);
        }
        if (audioSplitterAttempted) {
            cleanup.attempt(audioSplitter::stop);
        }
        if (channelModeAttempted) {
            cleanup.attempt(() -> channel.setConnectionMode(ConnectionMode.INACTIVE));
        }
        if (dtmfSinkAttempted) {
            cleanup.attempt(dtmfSink::deactivate);
        }
        if (pcmSinkAttempted) {
            cleanup.attempt(pcmSink::deactivate);
        }
        if (pcmSourceAttempted) {
            cleanup.attempt(pcmSource::deactivate);
        }
        cleanup.attempt(callbacks::close);

        cleanup.attempt(() -> audioSplitter.releaseInsideComponent(channel.getAudioComponent()));
        cleanup.attempt(() -> audioSplitter.releaseOutsideComponent(gatewayAudio));
        cleanup.attempt(() -> oobSplitter.releaseInsideComponent(channel.getAudioOobComponent()));
        cleanup.attempt(() -> oobSplitter.releaseOutsideComponent(gatewayOob));
        cleanup.attempt(() -> gatewayAudio.remove(pcmSource.input()));
        cleanup.attempt(() -> gatewayAudio.remove(pcmSink.output()));
        cleanup.attempt(() -> gatewayOob.remove(dtmfSink.output()));
        cleanup.attempt(() -> pcmSource.input().recycle());

        try {
            cleanup.rethrowIfFailed();
        } catch (RuntimeException | Error cleanupFailure) {
            if (cleanupFailure != startupFailure) {
                startupFailure.addSuppressed(cleanupFailure);
            }
        }
    }

    @Override
    public String localRtpAddress() {
        return localRtpAddress;
    }

    @Override
    public String sdpAnswer() {
        return sdpAnswer;
    }

    @Override
    public long receivedRtpPackets() {
        return channel.getPacketsReceived();
    }

    @Override
    public void setPcmListener(Consumer<PcmPacket> listener) {
        pcmListener = Objects.requireNonNull(listener, "listener");
    }

    @Override
    public void setDtmfListener(Consumer<DtmfPacket> listener) {
        dtmfListener = Objects.requireNonNull(listener, "listener");
    }

    @Override public int promptWindowFrames() { return pcmSource.promptWindowFrames(); }

    @Override
    public boolean offerPcm(long generation, byte[] pcm8kFrame) {
        return offerPcm(generation, pcm8kFrame, null);
    }

    private Runnable receipt(byte[] pcm,byte[] wide,Runnable transmitted) {
        if (!recordTransmittedPcm) {
            return transmitted;
        }
        byte[] copy = pcm.clone();
        byte[] actual=wide!=null && recording.wide()?wide.clone():null;
        return () -> {
            recording.sentPcm(copy,actual);
            if (transmitted != null) {
                transmitted.run();
            }
        };
    }

    @Override
    public boolean offerPcm(long generation, byte[] pcm8kFrame, Runnable transmitted) {
        return transmitting && !closeCompletion.hasStarted() && pcmSource.offer(generation, pcm8kFrame, receipt(pcm8kFrame,null, transmitted));
    }

    @Override
    public boolean offerModelPcm(long generation, byte[] pcm8kFrame, Runnable transmitted) {
        return transmitting && !closeCompletion.hasStarted() && pcmSource.offerModelAudio(generation, pcm8kFrame, receipt(pcm8kFrame,null, transmitted));
    }

    @Override
    public boolean offerWide(long generation,byte[] pcm,byte[] wide,Runnable transmitted,boolean model) {
        return transmitting && !closeCompletion.hasStarted() &&
                pcmSource.offerAligned(generation,pcm,wide,receipt(pcm,wide,transmitted),model);
    }

    @Override
    public boolean hasQueuedModelAudio(long generation) {
        return pcmSource.hasQueuedModelAudio(generation)
                || channel.hasPendingAudio(generation, receipt -> receipt instanceof MediaCorePcmSource.ModelAudioReceipt);
    }

    @Override
    public void advanceGeneration(long generation) {
        if (!closeCompletion.hasStarted()) {
            channel.setPlaybackGeneration(generation);
            pcmSource.advanceGeneration(generation);
        }
    }

    @Override
    public void dispatchSipAnswer(Runnable callback) {
        callbacks.dispatchSipAnswer(callback);
    }

    @Override
    public void enableIdleKeepalive() {
        if (!closeCompletion.hasStarted()) {
            pcmSource.enableIdleKeepalive(channel.isDtlsEnabled());
        }
    }

    @Override
    public CompletionStage<Void> callbacksStopped() {
        return callbacks.stopped();
    }

    @Override
    public void close() {
        if (!closeCompletion.tryBegin()) {
            closeCompletion.awaitUnlessOwner();
            return;
        }

        CleanupAccumulator cleanup = new CleanupAccumulator();
        Throwable failure = null;
        try {
            cleanup.attempt(onClosing);
            cleanup.attempt(callbacks::stopAccepting);
            cleanup.attempt(() -> channel.setConnectionMode(ConnectionMode.INACTIVE));
            cleanup.attempt(audioSplitter::stop);
            cleanup.attempt(oobSplitter::stop);
            cleanup.attempt(pcmSource::deactivate);
            cleanup.attempt(pcmSink::deactivate);
            cleanup.attempt(dtmfSink::deactivate);

            cleanup.attempt(() -> audioSplitter.releaseInsideComponent(channel.getAudioComponent()));
            cleanup.attempt(() -> audioSplitter.releaseOutsideComponent(gatewayAudio));
            cleanup.attempt(() -> oobSplitter.releaseInsideComponent(channel.getAudioOobComponent()));
            cleanup.attempt(() -> oobSplitter.releaseOutsideComponent(gatewayOob));

            cleanup.attempt(() -> gatewayAudio.remove(pcmSource.input()));
            cleanup.attempt(() -> gatewayAudio.remove(pcmSink.output()));
            cleanup.attempt(() -> gatewayOob.remove(dtmfSink.output()));
            cleanup.attempt(() -> pcmSource.input().recycle());
            cleanup.attempt(() -> {
                if (channel.isOpen()) {
                    channel.close();
                }
            });
            if (engine != null) cleanup.attempt(engine::close);
            if (downlink != null) cleanup.attempt(downlink::close);
            if (FrameTimeline.ACTIVE) FrameTimeline.mark(FrameTimeline.Step.CLOSE, componentId, 0, 0);
            if (recording != null) {
                cleanup.attempt(recording::close);
            }
            cleanup.attempt(onClose);
            cleanup.rethrowIfFailed();
        } catch (RuntimeException | Error error) {
            failure = error;
            throw error;
        } finally {
            closeCompletion.complete(failure);
        }
    }
}
