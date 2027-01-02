package com.remond.speechgateway.assembly;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.routing.SipRoutingProperties;
import com.remond.speechgateway.playbook.runtime.PlaybookService;
import com.remond.speechgateway.provider.BackendOpener;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.SpeechBackendProvider;
import com.remond.speechgateway.provider.SpeechBackendProvider.Binding;
import com.remond.speechgateway.provider.SpeechBackendProvider.Call;
import com.remond.speechgateway.provider.moss.MossSettings;
import com.remond.speechgateway.provider.openai.LiveSettings;
import com.remond.speechgateway.provider.openai.SpeechBackendFactory;
import com.remond.speechgateway.provider.openai.SpeechSettings;
import com.remond.speechgateway.provider.streaming.StreamingSpeechSettings;
import com.remond.speechgateway.support.CleanupAccumulator;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;

/** 在启动期装配路由。媒体线程不执行发现、配置读取或供应商分派。 */
@Component
public final class BackendRouter implements BackendOpener {
    private final List<SpeechBackendFactory> builtIns = new ArrayList<>();
    private final Map<String, Binding> routes = new HashMap<>();
    private final Binding defaultRoute;

    public BackendRouter(SpeechSettings settings, ObjectMapper json, StreamingSpeechSettings streaming,
            MossSettings moss, MeterRegistry meters, LiveSettings live, SipRoutingProperties routing,
            PlaybookService playbooks, List<SpeechBackendProvider> providers) {
        var registered = index(providers);
        try {
            defaultRoute = builtin(routing.routes().isEmpty() ? null : "default", settings, json,
                    streaming, moss, meters, live, null);
            for (var entry : routing.routes().entrySet()) {
                String number = entry.getKey();
                var route = entry.getValue();
                if (route.backend() != null) {
                    var plugin = registered.get(route.backend());
                    if (plugin == null) throw new IllegalArgumentException("未注册的语音后端 " + route.backend());
                    var binding = plugin.bind(new SpeechBackendProvider.Route(number, route.options()));
                    routes.put(number, Objects.requireNonNull(binding, "语音后端没有返回路由"));
                    continue;
                }
                var profile = route.profile() == null ? null : routing.profiles().get(route.profile());
                var speech = new SpeechSettings(route.mode(), settings.apiBase(), settings.realtimeUrl(),
                        settings.apiKey(), settings.asrModel(), settings.ttsModel(), settings.realtimeModel(),
                        settings.voice(), settings.replyUrl(), settings.instructions());
                var streamConfig = profile != null && profile.streaming() != null ? profile.streaming() : streaming;
                var liveConfig = profile != null && profile.live() != null ? profile.live() : live;
                routes.put(number, builtin(number, speech, json, streamConfig, moss, meters, liveConfig, playbooks));
            }
        } catch (RuntimeException | Error failure) {
            try { shutdown(); }
            catch (RuntimeException | Error closing) {
                if (failure != closing) failure.addSuppressed(closing);
            }
            throw failure;
        }
    }

    private static Map<String, SpeechBackendProvider> index(List<SpeechBackendProvider> providers) {
        var index = new HashMap<String, SpeechBackendProvider>();
        for (var provider : providers) {
            String name = provider.id();
            if (name == null || !name.matches("[a-z][a-z0-9-]{0,47}"))
                throw new IllegalArgumentException("语音后端名称无效");
            for (var mode : SpeechSettings.Mode.values()) {
                if (mode.name().toLowerCase(Locale.ROOT).replace('_', '-').equals(name))
                    throw new IllegalArgumentException("语音后端与内建模式重名 " + name);
            }
            if (index.putIfAbsent(name, provider) != null)
                throw new IllegalArgumentException("语音后端重复注册 " + name);
        }
        return index;
    }

    private Binding builtin(String number, SpeechSettings settings, ObjectMapper mapper,
            StreamingSpeechSettings streaming, MossSettings moss, MeterRegistry registry,
            LiveSettings live, PlaybookService playbooks) {
        var factory = new SpeechBackendFactory(number, settings, mapper, streaming, moss, registry, live);
        builtIns.add(factory);
        if (playbooks != null && playbooks.manages(number)) {
            return call -> factory.openPlaybook(number, call.sessionId(), call.output(), playbooks);
        }
        return call -> factory.open(call.sessionId(), call.sampleRate(), call.languages(), call.output());
    }

    @Override public SpeechBackend open(String calledNumber, Call call) {
        Binding binding = calledNumber == null ? defaultRoute : routes.get(calledNumber);
        if (binding == null) throw new IllegalArgumentException("Unconfigured SIP route");
        return Objects.requireNonNull(binding.open(call), "语音后端没有返回会话");
    }

    @PreDestroy
    void shutdown() {
        var cleanup = new CleanupAccumulator();
        for (var factory : builtIns.reversed()) cleanup.attempt(factory::close);
        builtIns.clear();
        cleanup.rethrowIfFailed();
    }
}
