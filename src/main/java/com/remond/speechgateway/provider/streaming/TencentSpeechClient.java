package com.remond.speechgateway.provider.streaming;

import com.tencent.asrv2.SpeechRecognizerListener;
import com.remond.voice.trace.VoiceTrace;
import com.tencent.core.ws.Connection;
import com.tencent.core.ws.ConnectionListener;
import com.tencent.core.ws.ConnectionProfile;
import com.tencent.core.ws.SpeechClient;
import com.tencent.core.ws.WebsocketProfile;
import java.net.URI;
import java.net.http.HttpClient;
import java.util.Map;

/** Retains SDK signing and request/response handling while supplying its connection. */
final class TencentSpeechClient extends SpeechClient {
    private final HttpClient http;
    private final StreamingSpeechSettings settings;

    TencentSpeechClient(HttpClient http, StreamingSpeechSettings settings) {
        // The superclass initializes its own transport, which this override never uses.
        super("ws://127.0.0.1", unusedTransportProfile());
        this.http = http;
        this.settings = settings;
    }

    @Override
    public Connection connect(ConnectionProfile profile, ConnectionListener listener) throws Exception {
        var transport = (Listener) listener;
        URI signed = URI.create(profile.getUrl());
        URI endpoint = URI.create(StreamingSpeechSettings.append(settings.tencentUrl(),
                "/" + settings.tencentAppId()) + "?" + signed.getRawQuery());
        transport.connection.connect(http, endpoint,
                transport.timing.localHeaders(endpoint, Map.of("Authorization", profile.getSign()), 0));
        return transport.connection;
    }

    private static WebsocketProfile unusedTransportProfile() {
        WebsocketProfile profile = WebsocketProfile.defaultWebsocketProfile();
        profile.setEventGroupThreadNum(1);
        return profile;
    }

    abstract static class Listener extends SpeechRecognizerListener {
        VoiceTrace.Call timing = VoiceTrace.NOOP;
        final SdkConnection connection = new SdkConnection(false, this::onOpen, this::onMessage,
                this::onMessage, this::onClose);
    }
}
