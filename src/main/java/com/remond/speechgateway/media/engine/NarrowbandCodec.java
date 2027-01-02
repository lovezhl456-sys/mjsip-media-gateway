package com.remond.speechgateway.media.engine;


/** 20 ms G.711。只在缺包时搜索音高，不按能量放大原始噪声。 */
final class NarrowbandCodec implements PacketCodec {
    private final int pt;
    private final PitchConcealer pitch = new PitchConcealer();
    NarrowbandCodec(int pt) {
        if (pt!=0 && pt!=8) throw new IllegalArgumentException("G.711 PT");
        this.pt=pt;
    }

    @Override public int type() {return pt;}
    @Override public String name() {return pt==0 ? "PCMU":"PCMA";}
    @Override public int clockRate() {return 8000;}
    @Override public int pcmRate() {return 8000;}
    @Override public boolean valid(byte[] data) {return data.length==160;}
    @Override public short[] decode(byte[] data) {return pitch.good(Pcm.unpack(G711.decode(data,pt)));}
    @Override public short[] conceal(byte[] following) {return pitch.replace();}
    short[] partial(Arrival item) {
        // 不把补齐的半帧用于下一次音高估计，也不把整帧当作独立起声证据。
        short[] replacement=pitch.replace();
        short[] received=Pcm.unpack(G711.decode(item.data(),pt));
        int start=item.halves()==1?0:80;
        System.arraycopy(received,start,replacement,start,80);
        return replacement;
    }
    @Override public void resetDecoder() {pitch.reset();}
}
