package com.remond.speechgateway.provider;

/** 会话只选择已绑定的号码。手工媒体会话没有被叫号码，沿用默认配置。 */
@FunctionalInterface
public interface BackendOpener {
    SpeechBackend open(String calledNumber, SpeechBackendProvider.Call call);
}
