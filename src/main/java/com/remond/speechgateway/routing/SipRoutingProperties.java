package com.remond.speechgateway.routing;

import com.remond.speechgateway.config.BufferPolicy;
import com.remond.speechgateway.playbook.PlaybookRoutes;
import java.util.Set;
import java.util.stream.Collectors;

import com.remond.speechgateway.provider.openai.LiveSettings;
import com.remond.speechgateway.provider.openai.SpeechSettings;
import com.remond.speechgateway.provider.streaming.StreamingSpeechSettings;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties("gateway.routing")
public record SipRoutingProperties(Map<String, Route> routes, Map<String, Profile> profiles) implements PlaybookRoutes {
    public static final SipRoutingProperties DISABLED = new SipRoutingProperties(Map.of(), Map.of());

    public SipRoutingProperties {
        routes = routes == null ? Map.of() : Map.copyOf(routes);
        profiles = profiles == null ? Map.of() : Map.copyOf(profiles);
        for (var entry : routes.entrySet()) {
            String number = entry.getKey();
            Route route = entry.getValue();
            if (!number.matches("[0-9]{1,20}") || (route.mode() == null) == (route.backend() == null)) {
                throw new IllegalArgumentException("Invalid SIP route number or missing route mode (choose mode or backend)");
            }
            if (route.backend() != null && (!route.backend().matches("[a-z][a-z0-9-]{0,47}") || route.profile() != null)) {
                throw new IllegalArgumentException("Invalid backend identifier or built-in profile on " + number);
            }
            if (route.backend() == null && !route.options().isEmpty()) {
                throw new IllegalArgumentException("Backend options require an explicit backend on " + number);
            }
            BufferPolicy.resolve(route.bufferProfile(), route.jitterBufferMs(), 50, "route");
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

    @Override public Set<String> playbookNumbers() {
        return routes.entrySet().stream().filter(entry -> entry.getValue().playbook())
                .map(Map.Entry::getKey).collect(Collectors.toUnmodifiableSet());
    }

    public record Route(SpeechSettings.Mode mode, String profile, Integer sampleRate, Boolean idleKeepalive,
            Integer rtpTimeoutSeconds, boolean uplinkDenoise, boolean playbook, String bufferProfile,
            Integer jitterBufferMs, String backend, Map<String,String> options) {
        public Route(SpeechSettings.Mode mode, String profile, Integer sampleRate, Boolean idleKeepalive,
                Integer rtpTimeoutSeconds, boolean uplinkDenoise, boolean playbook, String bufferProfile, Integer jitterBufferMs) {
            this(mode,profile,sampleRate,idleKeepalive,rtpTimeoutSeconds,uplinkDenoise,playbook,bufferProfile,
                    jitterBufferMs,null,Map.of());
        }
        public boolean usesAtd() { return mode == SpeechSettings.Mode.ATD_CASCADE; }
        public boolean acceptsAgent() { return mode == SpeechSettings.Mode.EXTERNAL; }
        public boolean localEcho() { return mode == SpeechSettings.Mode.LOCAL_ECHO; }

        public Route(SpeechSettings.Mode mode, String profile, Integer sampleRate, Boolean idleKeepalive,
                Integer rtpTimeoutSeconds, boolean uplinkDenoise, boolean playbook) {
            this(mode,profile,sampleRate,idleKeepalive,rtpTimeoutSeconds,uplinkDenoise,playbook,null,null);
        }

        @ConstructorBinding
        public Route {
            options = options == null ? Map.of() : Map.copyOf(options);
        }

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
