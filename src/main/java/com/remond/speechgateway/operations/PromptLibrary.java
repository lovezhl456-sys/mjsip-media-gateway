package com.remond.speechgateway.operations;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.UnsupportedAudioFileException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 启动时装入已登记的本地短提示。请求只能选编号，没有文件、URL 或自由文本入口。 */
@Component
public final class PromptLibrary {
    public record Prompt(String id,String label,int durationMs) {}
    private final Map<String,byte[]> clips=new LinkedHashMap<>();
    private final Map<String,Prompt> names=new LinkedHashMap<>();

    public PromptLibrary(@Value("${gateway.operations.directory:}") String directory) throws IOException {
        if (directory.isBlank()) return;
        byte[] tone=new byte[320*200];
        for(int i=0;i<tone.length/2;i++) {
            int p=i%8000;
            double gain=Math.min(1,Math.min(p,5600-p)/120.0);
            short value=(short)(Math.max(0,gain)*5600*Math.sin(2*Math.PI*(425+100*(i/8000))*i/8000));
            tone[i*2]=(byte)value;
            tone[i*2+1]=(byte)(value>>8);
        }
        register("test","四段测试音",tone);
        var dir=Path.of(directory).resolve("prompts");
        if (Files.isSymbolicLink(dir)) throw new IOException("提示目录不能为链接");
        load(dir,"wait","请稍候");
        load(dir,"repeat","请再说一次");
    }
    private void load(Path dir,String key,String label) throws IOException {
        var file=dir.resolve(key+".wav");
        if (!Files.exists(file)) return;
        if (!Files.isRegularFile(file) || Files.isSymbolicLink(file) || Files.size(file)>512000)
            throw new IOException("无效的本机提示文件");
        try(var input=AudioSystem.getAudioInputStream(file.toFile())) {
            if (!input.getFormat().matches(new AudioFormat(8000,16,1,true,false))) throw new IOException("需要 8 kHz 单声道 PCM16");
            var pcm=input.readAllBytes();
            if (pcm.length<320 || pcm.length>480000) throw new IOException("提示时长须在 20 ms 到 30 s");
            register(key,label,java.util.Arrays.copyOf(pcm,Math.ceilDiv(pcm.length,320)*320));
        } catch (UnsupportedAudioFileException e) { throw new IOException("不支持的本机提示格式",e); }
    }
    private void register(String key,String label,byte[] pcm) {
        clips.put(key,pcm);
        names.put(key,new Prompt(key,label,pcm.length/16));
    }
    public java.util.Collection<Prompt> prompts() { return names.values(); }
    byte[] require(String key) {
        if (!clips.containsKey(key)) throw new IllegalArgumentException("提示未登记");
        return clips.get(key);
    }
}
