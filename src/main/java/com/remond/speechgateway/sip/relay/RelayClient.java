package com.remond.speechgateway.sip.relay;

import com.remond.speechgateway.domain.SpeechStatus;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** 接入端复用相同的认证上下文，每通话一根独立连接。第一次邀请以外的重连只能恢复既有业务。 */
public final class RelayClient {
    private final RelayTls tls;

    public RelayClient(Path dir) {
        try { tls=new RelayTls(dir,false); }
        catch (IOException | GeneralSecurityException invalid) {
            throw new IllegalArgumentException("Cannot initialize paired media identity",invalid);
        }
    }

    public SpeechBackend open(String id,String pairing,SpeechBackend.Output output) {
        if (pairing==null || !pairing.matches("[ps]-[a-f0-9]{32}")) throw new IllegalArgumentException("Missing paired call");
        return new Call(new RelayWire.Hello(id,pairing.substring(2),pairing.charAt(0)),output);
    }

    private final class Call implements SpeechBackend {
        private final AtomicBoolean closed=new AtomicBoolean();
        private final AtomicLong epoch=new AtomicLong(1);
        private final Thread worker;
        private volatile RelayWire link;
        private volatile SpeechStatus state=SpeechStatus.CONNECTING;

        Call(RelayWire.Hello first,Output output) {
            worker=new Thread(()->run(first,output),"paired-media-input");
            worker.setDaemon(true);
            worker.start();
        }

        private void run(RelayWire.Hello first,Output output) {
            var request=first;
            long expiry=0;
            try {
                while (!closed.get()) {
                    try (var connection=tls.connect(); var wire=new RelayWire(connection)) {
                        if (closed.get()) break;
                        wire.hello(request);
                        request=new RelayWire.Hello(first.id(),first.pair(),'r');
                        connection.setSoTimeout(6500);
                        if (wire.in.readUnsignedByte()!=RelayWire.READY) return;
                        if (closed.get()) return;
                        wire.start(epoch::get);
                        link=wire;
                        state=SpeechStatus.READY;
                        expiry=0;
                        while (!closed.get()) {
                            var packet=wire.read();
                            if (packet.type()==RelayWire.END) return;
                            if (packet.type()==RelayWire.PULSE) continue;
                            if (packet.type()!=RelayWire.PCM) return;
                            if (packet.generation()==epoch.get() && !closed.get())
                                output.play(packet.generation(),packet.audio(),8000);
                        }
                    } catch (IOException failure) {
                        if (closed.get() || state==SpeechStatus.CONNECTING) break;
                        if (expiry==0) expiry=System.nanoTime()+6_000_000_000L;
                        if (System.nanoTime()>=expiry) break;
                        state=SpeechStatus.degraded("media_reconnecting");
                    } finally { link=null; }
                    if (!closed.get()) Thread.sleep(120);
                }
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            } finally {
                state=SpeechStatus.unavailable("media_relay_closed");
            }
        }

        @Override public boolean usesTelephonePcm() { return true; }
        @Override public SpeechStatus status() { return state; }
        @Override public void accept(long generation,PcmPacket packet) {
            var wire=link;
            if (wire==null || generation!=epoch.get() || closed.get() || packet.sampleRate()!=8000) return;
            var body=packet.pcm16le();
            if (body.length==320) wire.offer(RelayWire.PCM,generation,body);
        }

        @Override public void dtmf(String digit) {
            var wire=link;
            if (wire!=null && !closed.get() && digit!=null && digit.matches("[0-9*#A-D]"))
                wire.offer(RelayWire.DIGIT,epoch.get(),new byte[]{(byte)digit.charAt(0)});
        }

        @Override public void interrupt(long generation) { epoch.accumulateAndGet(generation,Math::max); }

        @Override public void close() {
            if (!closed.compareAndSet(false,true)) return;
            var wire=link;
            if (wire!=null) wire.finish(RelayWire.BYE,epoch.get());
            worker.interrupt();
        }
    }
}
