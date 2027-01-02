package com.remond.speechgateway.provider;

import com.remond.speechgateway.media.PcmPacket;

/**
 * 允许丢帧的只读旁路。open 在媒体接入前执行，必须限时。
 * 同一会话和提供方的 accept、interrupt、close 串行。积压时丢弃最旧帧，外部打断取消排队旧音频。
 * 正在处理的帧允许结束，连续切代可能合并通知。关闭会请求中断，SDK 需遵守取消和 I/O 超时。
 * 有严格交付或播放回执要求的主处理链请使用 SpeechBackend。
 */
public interface StreamingInputProvider {

    default void open(String sessionId, int sampleRate) {
    }

    void accept(String sessionId, long generation, PcmPacket packet);

    default void interrupt(String sessionId, long generation, String reason) {
    }

    default void close(String sessionId) {
    }
}
