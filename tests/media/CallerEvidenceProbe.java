package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.audio.WebRtcVad;
import com.remond.speechgateway.provider.atd.inference.SpeakerVerifier;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.AudioFormat;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** 合成录音本机预检，独立于电话和在线模型。 */
public final class CallerEvidenceProbe {
    private static byte[] pcm(String file) throws Exception {
        try (var audio=AudioSystem.getAudioInputStream(Path.of(file).toFile())) {
            var format=audio.getFormat();
            if (!format.getEncoding().equals(AudioFormat.Encoding.PCM_SIGNED) || format.getChannels()!=1
                    || format.getSampleRate()!=16000 || format.getSampleSizeInBits()!=16 || format.isBigEndian())
                throw new IllegalArgumentException("输入必须为 16k 单通道 PCM16LE");
            byte[] data=audio.readNBytes(96000);
            if (data.length!=96000) throw new IllegalArgumentException("至少三秒");
            return data;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=5) throw new IllegalArgumentException("VAD库 声纹端口 参考音 本人另一句 他人语音");
        var ref=pcm(args[2]);
        var same=pcm(args[3]);
        var other=pcm(args[4]);
        try (var vad=new WebRtcVad(args[0])) {
            byte[] frame=new byte[320];
            if (vad.process(frame)!=0 || vad.process(new byte[318])!=-1) throw new AssertionError();
            for(int i=0;i<frame.length;i+=2) frame[i]=8;
            for(int i=0;i<10;i++) if(vad.process(frame)!=0) throw new AssertionError("PCMA 数字静音误报");
            int active=0;
            for (int k=0;k<150;k++) {
                for (int i=0;i<160;i++) System.arraycopy(same,k*640+4*i,frame,2*i,2);
                if (vad.process(frame)==1) active++;
            }
            if (active<20) throw new AssertionError("人声未检出");
            Arrays.fill(frame,(byte)0);
            for (int k=0;k<30;k++) vad.process(frame);
            if (vad.process(frame)!=0) throw new AssertionError("停声未恢复");
            System.out.println("vad_active_frames="+active+"/150");
        }
        var compare=SpeakerVerifier.local(Integer.parseInt(args[1]));
        for (int i=0;i<3;i++) {
            long start=System.nanoTime();
            double a=compare.compare(ref,same).get(1,TimeUnit.SECONDS);
            long mid=System.nanoTime();
            double b=compare.compare(ref,other).get(1,TimeUnit.SECONDS);
            System.out.printf("same=%.3f other=%.3f same_ms=%.1f other_ms=%.1f%n",
                    a,b,(mid-start)/1e6,(System.nanoTime()-mid)/1e6);
            if (!(a>b && a>=.55 && b<.55)) throw new AssertionError("无法区分两段参考");
        }
    }
}
