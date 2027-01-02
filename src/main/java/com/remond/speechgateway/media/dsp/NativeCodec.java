package com.remond.speechgateway.media.dsp;

import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.domain.CodecProfile;
import com.remond.speechgateway.media.engine.AudioContext;
import com.remond.speechgateway.media.engine.PacketCodec;
import com.remond.speechgateway.media.signal.StreamingResampler;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.restcomm.media.core.spi.memory.Frame;

/** 逐腿独占。编解码状态互相独立，外发只在媒体代次和节拍核验通过后编码。 */
public final class NativeCodec implements PacketCodec {
    private final CodecProfile format;
    private final StreamingResampler resample=new StreamingResampler();
    private long handle, generation=Long.MIN_VALUE, recovered;

    public NativeCodec(CodecProfile format) {
        this.format=format;
        if (!format.codec().extension() || !NativeMedia.available()) throw new IllegalArgumentException("编码器未启用");
        handle=create(format.codec().payloadType(),format.bitrate(),format.fec(),format.playbackRate());
        if (handle==0) throw new IllegalStateException("原生编码器初始化失败");
    }

    @Override public boolean external(){return true;}
    @Override public String name(){return format.codec().name();}
    @Override public int type(){return format.pt();}
    @Override public int clockRate(){return format.codec().clockRate();}
    @Override public int pcmRate(){return format.codec().pcmRate();}
    @Override public boolean hasFec(){return format.codec()==Codec.OPUS;}
    @Override public boolean redundant(byte[] data) {
        return hasFec() && valid(data) && containsLbrr(data);
    }
    @Override public long recovered(){return recovered;}
    @Override public boolean valid(byte[] data) {
        return switch (format.codec()) {
            case G722 -> data.length==160;
            case G729 -> data.length==20;
            case OPUS -> data.length>0 && data.length<=1275;
            default -> false;
        };
    }

    @Override public boolean silence(byte[] data) {return hasFec() && data.length<=2;}

    @Override public synchronized short[] decode(byte[] data) {
        if (handle==0 || !valid(data)) return null;
        short[] pcm=new short[pcmRate()/50];
        return expand(handle,data,false,pcm)==pcm.length?pcm:null;
    }

    @Override public synchronized short[] conceal(byte[] following) {
        if (handle==0) return null;
        short[] pcm=new short[pcmRate()/50];
        int result=expand(handle,hasFec()?following:null,true,pcm);
        if (result>0) recovered++;
        return Math.abs(result)==pcm.length?pcm:null;
    }

    @Override public synchronized byte[] encode(Frame frame,int lossPercent) {
        if (handle==0 || frame.getLength()!=320 || frame.getOffset()!=0) return null;
        if (generation!=frame.getPlaybackGeneration()) {
            if (generation!=Long.MIN_VALUE && !reset(handle,true)) return null;
            generation=frame.getPlaybackGeneration();
            resample.reset();
        }
        byte[] data=frame.getData();
        if (pcmRate()==16000) {
            byte[] original=frame.getAudioContext() instanceof AudioContext ctx ? ctx.wide16():null;
            if (original!=null) {
                resample.reset();
                data=original;
            } else data=resample.convert(data,8000,16000);
        }
        short[] pcm=new short[pcmRate()/50];
        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm);
        return compress(handle,pcm,lossPercent);
    }
    @Override public synchronized void resetDecoder() {
        if (handle!=0 && !reset(handle,false)) close();
    }
    @Override public synchronized void close() {
        if (handle!=0) release(handle);
        handle=0;
        resample.reset();
    }
    private static native boolean containsLbrr(byte[] data);
    private static native long create(int type,int bitrate,boolean fec,int playbackRate);
    private static native boolean reset(long ptr,boolean encoding);
    private static native byte[] compress(long ptr,short[] samples,int loss);
    private static native int expand(long ptr,byte[] data,boolean missing,short[] out);
    private static native void release(long ptr);
}
