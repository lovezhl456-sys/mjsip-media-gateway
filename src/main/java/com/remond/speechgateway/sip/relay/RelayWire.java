package com.remond.speechgateway.sip.relay;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/** 有界全双工连接。每个音频包仅含一个 20 ms 的 8 kHz 单声道 PCM 帧，音频回调不做网络写。 */
final class RelayWire implements AutoCloseable {
    static final int PCM=1, PULSE=2, DIGIT=3, READY=4, REFUSED=5, END=6, BYE=7;
    private static final int MAGIC=0x524c5931;
    private final ArrayBlockingQueue<Packet> pending=new ArrayBlockingQueue<>(10);
    private final Socket socket;
    final DataInputStream in;
    private final DataOutputStream out;
    private final AtomicBoolean stopped=new AtomicBoolean();
    private Thread writer;
    record Packet(int type,long generation,byte[] audio,long at) {}

    RelayWire(Socket socket) throws IOException {
        this.socket=socket;
        in=new DataInputStream(socket.getInputStream());
        out=new DataOutputStream(socket.getOutputStream());
    }

    record Hello(String id,String pair,char mode) {
        Hello {
            if (id==null || !id.matches("probe-[a-f0-9]{32}") || pair==null || !pair.matches("[a-f0-9]{32}")
                    || "psr".indexOf(mode)<0) throw new IllegalArgumentException("Invalid media pair");
        }
    }

    void hello(Hello h) throws IOException {
        var buf=ByteBuffer.allocate(75).putInt(MAGIC).put((byte)h.mode)
                .put(h.id.getBytes(StandardCharsets.US_ASCII)).put(h.pair.getBytes(StandardCharsets.US_ASCII));
        out.write(buf.array());
    }

    Hello readHello() throws IOException {
        if (in.readInt()!=MAGIC) throw new IOException("Wrong relay protocol");
        char mode=(char)in.readUnsignedByte();
        byte[] id=new byte[38],pair=new byte[32];
        in.readFully(id);
        in.readFully(pair);
        return new Hello(new String(id,StandardCharsets.US_ASCII),new String(pair,StandardCharsets.US_ASCII),mode);
    }

    void respond(int type) throws IOException { out.writeByte(type); }

    void start(LongSupplier generation) throws IOException {
        socket.setSoTimeout(900);
        writer=new Thread(()->send(generation),"paired-media-output");
        writer.setDaemon(true);
        writer.start();
    }

    void offer(int type,long generation,byte[] body) {
        if (stopped.get()) return;
        var packet=new Packet(type,generation,body,System.nanoTime());
        if (!pending.offer(packet)) {
            pending.poll();
            pending.offer(packet);
        }
    }

    Packet read() throws IOException {
        int type=in.readUnsignedByte();
        long generation=in.readLong();
        int length=switch(type) {
            case PCM -> 320;
            case DIGIT -> 1;
            case PULSE,END,BYE -> 0;
            default -> throw new IOException("Unknown relay message");
        };
        if (generation<1) throw new IOException("Invalid media generation");
        byte[] body=new byte[length];
        in.readFully(body);
        return new Packet(type,generation,body,System.nanoTime());
    }

    private void send(LongSupplier generation) {
        var frame=ByteBuffer.allocate(329);
        try {
            while (!stopped.get()) {
                Packet packet=pending.poll(100,TimeUnit.MILLISECONDS);
                long current=generation.getAsLong();
                if (packet!=null && (current!=packet.generation || System.nanoTime()-packet.at>180_000_000L)) continue;
                int type=packet==null ? PULSE : packet.type;
                frame.clear().put((byte)type).putLong(current);
                if (packet!=null) frame.put(packet.audio);
                out.write(frame.array(),0,frame.position());
                if (type==END || type==BYE) return;
            }
        } catch (IOException disconnected) {
            // 读线程统一处理断链。
        } catch (InterruptedException done) {
            Thread.currentThread().interrupt();
        } finally { close(); }
    }

    void finish(int type,long generation) {
        pending.clear();
        offer(type,generation,new byte[0]);
        if (writer!=null && Thread.currentThread()!=writer) {
            try { writer.join(120); }
            catch (InterruptedException done) { Thread.currentThread().interrupt(); }
        }
        close();
    }

    @Override public void close() {
        if (!stopped.compareAndSet(false,true)) return;
        if (writer!=null && writer!=Thread.currentThread()) writer.interrupt();
        try { socket.close(); } catch (IOException ignored) { }
    }
}
