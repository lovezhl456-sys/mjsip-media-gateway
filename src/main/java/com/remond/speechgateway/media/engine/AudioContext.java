package com.remond.speechgateway.media.engine;

/** 仅伴随完整的单源 PCM 帧。宽带副本只交给支持原采样率的入口。 */
public record AudioContext(AudioOrigin origin, byte[] wide16) {
    public AudioContext {
        if (origin==null || wide16!=null && wide16.length!=640) throw new IllegalArgumentException("媒体来源无效");
        wide16=wide16==null?null:wide16.clone();
    }
    @Override public byte[] wide16(){return wide16==null?null:wide16.clone();}
}
