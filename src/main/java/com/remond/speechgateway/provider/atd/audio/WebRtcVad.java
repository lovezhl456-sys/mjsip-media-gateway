package com.remond.speechgateway.provider.atd.audio;

/** 每通独占滤波历史。挂断可来自通话线程以外，销毁和推理必须互斥。 */
public final class WebRtcVad implements AutoCloseable {
    private static native long open();
    private static native int classify(long handle,byte[] frame);
    private static native void release(long handle);
    private long handle;

    public WebRtcVad(String library) {
        if (library.isBlank()) {
            if (!com.remond.speechgateway.media.dsp.NativeMedia.available())
                throw new IllegalStateException("未安装内置 WebRTC VAD");
        } else System.load(library);
        handle=open();
        if (handle==0) throw new IllegalStateException("WebRTC VAD 初始化失败");
    }

    public synchronized int process(byte[] frame) {
        return handle==0 ? -1 : classify(handle,frame);
    }

    @Override public synchronized void close() {
        if (handle!=0) release(handle);
        handle=0;
    }
}
