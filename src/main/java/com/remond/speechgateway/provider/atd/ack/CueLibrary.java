package com.remond.speechgateway.provider.atd.ack;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 预置同音色短语，通话中不与正式合成竞争。只读取安装方确认的三个本机 PCM 文件。 */
final class CueLibrary {
    static final List<String> WORDS=List.of("我想想。","我理一下。","稍等。");
    private static final List<String> JUDGMENT=List.of("我想想。","稍等。");
    private static final Pattern POLAR=Pattern.compile("[吗嘛]$|是否|([\\p{IsHan}])(?:不|没)\\1");
    private static final Pattern COMPOUND=Pattern.compile(
            "[，,、。！!？?；;：:…]|同时|分别|并且|[和与及或]|还是|又.+又|先.+再|怎么|如何|怎样|哪|什么|多少");
    private final Map<String,byte[]> clips;

    // 只问一项是否成立时，不暗示需要梳理多件事。多分句或有并列条件时让选择器自行判断。
    // 这里只限制提示素材，不授予插话、回答或确认业务的权限。选择器仍可以不说。
    static List<String> options(String question) {
        String words=question.strip().replaceFirst("[。！？!?]+$","").stripTrailing();
        if (COMPOUND.matcher(words).find()) return WORDS;
        var polar=POLAR.matcher(words);
        return polar.find() && !polar.find() ? JUDGMENT : WORDS;
    }

    CueLibrary(Path directory) throws IOException {
        var loaded=new LinkedHashMap<String,byte[]>();
        var files=List.of("think.pcm","sort.pcm","wait.pcm");
        for (int i=0;i<files.size();i++) {
            Path p=directory.resolve(files.get(i));
            if (!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS) || Files.size(p)>72000)
                throw new IOException("承接语素材无效");
            byte[] pcm;
            try (var data=Files.newInputStream(p)) { pcm=data.readNBytes(72001); }
            loaded.put(WORDS.get(i),clip(pcm));
        }
        clips=Map.copyOf(loaded);
    }

    byte[] lookup(String phrase) { return clips.get(phrase); }

    // 裁切原料和判断短语是否已经开口共用同一轻音边界。
    static boolean voicedAt(byte[] pcm,int offset) {
        return Math.abs((short)((pcm[offset]&255)|(pcm[offset+1]<<8)))>=96;
    }

    // 仅用于已知短语。轻音两端保留 30 / 60 毫秒，按 20 毫秒一帧补零。
    static byte[] clip(byte[] raw) throws IOException {
        if ((raw.length&1)!=0 || raw.length>72000) throw new IOException("异常短语长度");
        int first=-1,last=-1;
        for (int i=0;i<raw.length;i+=2) {
            if (!voicedAt(raw,i)) continue;
            if (first<0) first=i;
            last=i;
        }
        if (first<0 || last-first<7200) throw new IOException("短语无声或过短");
        int start=Math.max(0,first-1440);
        int length=Math.min(raw.length,last+2+2880)-start;
        if (length>48000) throw new IOException("短语超过一秒");
        return Arrays.copyOfRange(raw,start,start+(length+959)/960*960);
    }
}
