package com.remond.speechgateway.config;

import com.remond.speechgateway.provider.openai.LiveSettings;
import com.remond.speechgateway.provider.openai.SpeechSettings;
import com.remond.speechgateway.provider.streaming.StreamingSpeechSettings;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties("gateway.routing")
public record SipRoutingProperties(Map<String, Route> routes, Map<String, Profile> profiles) {
    public static final SipRoutingProperties DISABLED = new SipRoutingProperties(Map.of(), Map.of());

    public SipRoutingProperties {
        routes = routes == null ? Map.of() : Map.copyOf(routes);
        profiles = profiles == null ? Map.of() : Map.copyOf(profiles);
        for (var entry : routes.entrySet()) {
            String number = entry.getKey();
            Route route = entry.getValue();
            if (!number.matches("[0-9]{1,20}") || route.mode() == null) {
                throw new IllegalArgumentException("Invalid SIP route number or missing route mode");
            }
            if (route.playbook() && route.mode() != SpeechSettings.Mode.ATD_CASCADE) {
                throw new IllegalArgumentException("Playbook requires Java ATD route " + number);
            }
            if (route.profile() != null && !profiles.containsKey(route.profile())) {
                throw new IllegalArgumentException("Unknown profile for SIP route " + number);
            }
            if (route.sampleRate() != null && route.sampleRate() != 8000 && route.sampleRate() != 16000) {
                throw new IllegalArgumentException("Invalid sample rate for SIP route " + number);
            }
            if (route.rtpTimeoutSeconds() != null
                    && (route.rtpTimeoutSeconds() < 1 || route.rtpTimeoutSeconds() > 3600)) {
                throw new IllegalArgumentException("Invalid RTP timeout for SIP route " + number);
            }
        }
    }

    public record Route(SpeechSettings.Mode mode, String profile, Integer sampleRate, Boolean idleKeepalive,
            Integer rtpTimeoutSeconds, boolean uplinkDenoise, boolean playbook) {
        @ConstructorBinding
        public Route {}

        public Route(SpeechSettings.Mode mode, String profile, Integer sampleRate, Boolean idleKeepalive,
                     Integer rtpTimeoutSeconds, boolean uplinkDenoise) {
            this(mode, profile, sampleRate, idleKeepalive, rtpTimeoutSeconds, uplinkDenoise, false);
        }

        public Route(SpeechSettings.Mode mode, String profile, Integer sampleRate, Boolean idleKeepalive,
                     Integer rtpTimeoutSeconds) {
            this(mode, profile, sampleRate, idleKeepalive, rtpTimeoutSeconds, false);
        }
    }

    public record Profile(StreamingSpeechSettings streaming, LiveSettings live) {}
}
