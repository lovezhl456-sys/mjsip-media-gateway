package com.remond.speechgateway.media.engine;

import org.restcomm.media.core.spi.memory.Frame;

/** 一个实例只服务一条腿。解码输出为 8 或 16 kHz 单声道，按 20 ms 交付。 */
public interface PacketCodec extends AutoCloseable {
    int type();
    String name();
    int clockRate();
    int pcmRate();
    boolean valid(byte[] data);
    short[] decode(byte[] data);
    short[] conceal(byte[] following);
    default long recovered(){return 0;}
    default boolean hasFec() { return false; }
    default boolean redundant(byte[] data) {return false;}
    default boolean silence(byte[] data) { return false; }
    default boolean external() { return false; }
    default byte[] encode(Frame frame, int lossPercent) { return null; }
    void resetDecoder();
    @Override default void close() {}
}
