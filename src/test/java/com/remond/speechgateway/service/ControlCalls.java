package com.remond.speechgateway.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.operations.CallDesk;
import com.remond.speechgateway.operations.PromptLibrary;
import com.remond.speechgateway.operations.TraceHub;
import com.remond.speechgateway.provider.SpeechBackend;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 测试只替换媒体和后端，呼控、代次、清理池及诊断都走实际对象。 */
final class ControlCalls implements AutoCloseable {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final Map<String, SpeechBackend> plugins = new ConcurrentHashMap<>();
    final Map<String, ControlledMediaPort> ports = new ConcurrentHashMap<>();
    final TraceHub trace;
    final SessionManager sessions;
    final CallDesk desk;

    ControlCalls(Path storage) throws IOException {
        var config = new GatewayProperties(new GatewayProperties.Sip("127.0.0.1", 5060, "127.0.0.1"),
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", 42000, 42006, 50, 30),
                new GatewayProperties.Agent(16000, 2000));
        var pipeline = new SpeechPipeline(List.of(), List.of(), List.of(),
                (number, call) -> plugins.get(call.sessionId()), registry);
        sessions = new SessionManager(spec -> ports.computeIfAbsent(spec.sessionId(), key -> new ControlledMediaPort()),
                pipeline, config, registry);
        trace = new TraceHub(storage.toString(), new ObjectMapper());
        desk = new CallDesk(sessions, Optional.empty(), trace, new PromptLibrary(storage.toString()));
    }

    GatewaySession open(String id, SpeechBackend plugin) {
        plugins.put(id, plugin);
        var session = sessions.create(new SessionCreateCommand(id, UUID.randomUUID().toString(),
                "127.0.0.1:43000", Codec.PCMU, 16000, "v=0\r\n"));
        session.observe(trace.attach(session.callId(), null, "udp", id), true);
        session.onSipAnswered(false);
        return session;
    }

    CallDesk.Command command(GatewaySession session, String action) {
        var c = session.controls();
        var leg = session.trace();
        var target = new CallDesk.Target(leg.rootId(), leg.name(), c.revision(), c.generation());
        return new CallDesk.Command(UUID.randomUUID().toString(), action, target,
                System.currentTimeMillis() + 10000, "test", "ifIdle", c.playId(), "output",
                true, null, null, null, null);
    }

    @Override public void close() {
        desk.close();
        try { sessions.stop(); }
        finally { trace.close(); registry.close(); }
    }
}
