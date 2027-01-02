package com.remond.speechgateway.assembly;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.routing.SipRoutingProperties;
import com.remond.speechgateway.routing.SipRoutingProperties.Route;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.SpeechBackendProvider;
import com.remond.speechgateway.provider.openai.SpeechSettings;
import com.remond.speechgateway.provider.openai.SpeechSettings.Mode;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class BackendRouterTest {
    private final AtomicInteger bindings = new AtomicInteger();
    private final AtomicInteger calls = new AtomicInteger();
    private final Route extension = new Route(null, null, 8000, null, null, false,
            false, null, null, "demo", Map.of("locale", "zh"));

    private SpeechBackendProvider provider(String name) {
        return new SpeechBackendProvider() {
            @Override public String id() { return name; }
            @Override public Binding bind(SpeechBackendProvider.Route route) {
                if (!"zh".equals(route.options().get("locale"))) throw new IllegalArgumentException("locale");
                assertThatThrownBy(route.options()::clear).isInstanceOf(UnsupportedOperationException.class);
                assertThat(route.number()).isEqualTo("9907");
                bindings.incrementAndGet();
                return call -> {
                    calls.incrementAndGet();
                    return SpeechBackend.IDLE;
                };
            }
        };
    }

    private BackendRouter router(Route route, SpeechBackendProvider... providers) {
        var routing = new SipRoutingProperties(Map.of("9907", route), Map.of());
        var defaultSettings = new SpeechSettings(Mode.EXTERNAL, null, null, null, null, null, null, null, null, null);
        return new BackendRouter(defaultSettings, new ObjectMapper(), null, null, null, null, routing, null,
                List.of(providers));
    }

    @Test void bindsOncePerRouteAndOpensOncePerCallWithNoSilentFallback() {
        var router = router(extension, provider("demo"));
        try {
            var output = new SpeechBackend.Output() {
                @Override public void play(long g, byte[] bytes, int rate) {}
                @Override public void transcript(long g, String text) {}
                @Override public long interrupt(String reason) { return 2; }
            };
            var call = new SpeechBackendProvider.Call("test", 8000, null, output);
            router.open("9907", call).close();
            router.open("9907", call).close();
            router.open(null, call).close();
            assertThatThrownBy(() -> router.open("9999", call)).isInstanceOf(IllegalArgumentException.class);
            assertThat(bindings).hasValue(1);
            assertThat(calls).hasValue(2);
        } finally { router.shutdown(); }
    }

    @Test void rejectsUnknownDuplicateReservedAndMalformedNamesAtStartup() {
        assertThatThrownBy(() -> router(extension)).hasMessageContaining("未注册");
        assertThatThrownBy(() -> router(extension, provider("demo"), provider("demo"))).hasMessageContaining("重复");
        assertThatThrownBy(() -> router(extension, provider("local-echo"))).hasMessageContaining("重名");
        assertThatThrownBy(() -> router(extension, provider("Not valid"))).hasMessageContaining("无效");
    }

    @Test void rejectsMixedConfigAndMissingPluginOptionsBeforeTakingTraffic() {
        for (Route route : List.of(
                new Route(Mode.EXTERNAL, null, null, null, null, false, false, null, null, "demo", null),
                new Route(null, "shared", null, null, null, false, false, null, null, "demo", null),
                new Route(null, null, null, null, null, false, true, null, null, "demo", null),
                new Route(null, null, null, null, null, false, false, null, null, "demo", Map.of()),
                new Route(Mode.EXTERNAL, null, null, null, null, false, false, null, null, null, Map.of("x","1")))) {
            assertThatThrownBy(() -> router(route, provider("demo"))).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(calls).hasValue(0);
    }
}
