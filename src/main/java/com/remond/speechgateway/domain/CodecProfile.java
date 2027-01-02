package com.remond.speechgateway.domain;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** 一次协商选中的音频格式。参数只从本条音频 m 行的白名单字段生成，禁止透传对端原文。 */
public record CodecProfile(Codec codec,int pt,boolean fec,int bitrate,int playbackRate) {
    public CodecProfile {
        Objects.requireNonNull(codec);
        if (codec==Codec.OPUS ? pt<96 || pt>127 : pt!=codec.payloadType())
            throw new IllegalArgumentException("编码与 RTP 负载号不一致");
        if (bitrate<6000 || bitrate>64000 || playbackRate<8000 || playbackRate>48000)
            throw new IllegalArgumentException("音频带宽参数越界");
    }

    public static CodecProfile of(Codec codec,int pt,String fmtp) {
        if (codec!=Codec.OPUS) return new CodecProfile(codec,pt,false,64000,codec.pcmRate());
        Map<String,String> fields=new HashMap<>();
        if (fmtp!=null) for(String entry:fmtp.split(";")) {
            String[] kv=entry.trim().split("=",2);
            if(kv.length!=2) continue;
            String k=kv[0].trim().toLowerCase(Locale.ROOT);
            if(!k.equals("useinbandfec") && !k.equals("maxaveragebitrate") && !k.equals("maxplaybackrate"))continue;
            if(fields.putIfAbsent(k,kv[1].trim())!=null)
                throw new IllegalArgumentException("重复的 Opus 参数");
        }
        int fec=number(fields,"useinbandfec",0,0,1);
        int bps=number(fields,"maxaveragebitrate",32000,6000,510000);
        int rate=number(fields,"maxplaybackrate",16000,8000,48000);
        return new CodecProfile(codec,pt,fec==1,Math.min(64000,bps),rate);
    }

    private static int number(Map<String,String> fields,String key,int fallback,int min,int max) {
        String value=fields.get(key);
        if (value==null) return fallback;
        if(!value.matches("[0-9]{1,6}")) throw new IllegalArgumentException("无法读取 Opus 参数");
        int n=Integer.parseInt(value);
        if(n<min || n>max) throw new IllegalArgumentException("Opus 参数越界");
        return n;
    }

    public String mapping() {
        return "a=rtpmap:"+pt+" "+(codec==Codec.OPUS?"opus/48000/2":codec.name()+"/8000");
    }

    /** offer 约束我方编码器。应答声明本端能够解码的特性。 */
    public String parameters(boolean answer) {
        String value=switch(codec) {
            case OPUS -> answer ? "useinbandfec=1;maxplaybackrate=16000;stereo=0":
                    "useinbandfec="+(fec?1:0)+";maxaveragebitrate="+bitrate+";maxplaybackrate="+playbackRate;
            case G729 -> "annexb=no";
            default -> "";
        };
        return value.isEmpty() ? "" : "a=fmtp:"+pt+" "+value;
    }
}
