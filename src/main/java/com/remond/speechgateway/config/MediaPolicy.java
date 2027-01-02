package com.remond.speechgateway.config;

import java.util.Set;

/** 每条腿的处理策略与缓冲初始深度正交。缺少新字段的已存档规则按继承处理。 */
public record MediaPolicy(String pacing,String codecs,String frontend) {
    public static final MediaPolicy INHERIT=new MediaPolicy("inherit","inherit","inherit");

    public MediaPolicy {
        pacing=option(pacing,Set.of("fixed","adaptive"));
        codecs=option(codecs,Set.of("g711","auto","wide"));
        frontend=option(frontend,Set.of("off","monitor","balanced"));
    }

    private static String option(String value,Set<String> allowed) {
        if(value==null || "inherit".equals(value)) return "inherit";
        if(!allowed.contains(value)) throw new IllegalArgumentException("媒体策略选项无效");
        return value;
    }
    public MediaPolicy resolve(String transport, boolean library, boolean extended) {
        boolean ws="ws".equals(transport);
        String pace="inherit".equals(pacing)?Boolean.getBoolean("mjsip.media.adaptive")?"adaptive":"fixed":pacing;
        String choice="inherit".equals(codecs)?
                ("webrtc".equals(transport) || Boolean.getBoolean("mjsip.media.preferWide")?"wide":"auto"):codecs;
        String front="inherit".equals(frontend)?System.getProperty("mjsip.media.frontend","off"):frontend;
        if (!Set.of("monitor","balanced").contains(front)) front="off";
        return new MediaPolicy(ws?"fixed":pace,ws || !extended?"g711":choice,library?front:"off");
    }
    public boolean adaptive(){return "adaptive".equals(pacing);}
    public boolean extended(){return !"g711".equals(codecs);}
    public boolean preferWide(){return "wide".equals(codecs);}
}
