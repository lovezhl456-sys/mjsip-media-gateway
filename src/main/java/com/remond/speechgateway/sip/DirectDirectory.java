package com.remond.speechgateway.sip;

import com.remond.speechgateway.config.DirectPolicy;
import com.remond.speechgateway.config.SipRoutingProperties;
import com.remond.speechgateway.provider.openai.SpeechSettings;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.mjsip.sip.header.ExpiresHeader;
import org.mjsip.sip.message.SipMessage;
import org.mjsip.sip.provider.SipProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** 单一 Contact 的本机分机登记表。实际拨号地址始终取自 UDP 来源或静态回环中继。 */
@Component
@ConditionalOnProperty(prefix = "gateway.direct", name = {"enabled", "control-enabled"}, havingValue = "true")
public final class DirectDirectory {
    private final Map<String, Binding> bindings = new HashMap<>();
    private final Map<String, String> secrets = new HashMap<>();
    private final String trunk;
    private final int trunkPort;
    private final String control;
    private final String bridgeRoute;
    private final Set<String> webSeats;
    private final String assistance;
    private final String playbookSeat;
    private final Set<String> assistancePool;
    private final SipRoutingProperties routes;
    private record Binding(int port, String callId, long sequence, long until) {}

    public DirectDirectory(DirectPolicy policy, SipRoutingProperties routing, Environment env) {
        control = secret(env, "control-token");
        routes = routing;
        webSeats = Set.of(env.getProperty("gateway.direct.web-seats", String[].class, new String[0]));
        assistance = env.getProperty("gateway.direct.assistance-seat", "");
        if (!assistance.isEmpty() && !webSeats.contains(assistance)) {
            throw new IllegalArgumentException("Assistance seat must be an enabled browser seat");
        }
        var fallback = assistance.isEmpty() ? new String[0] : new String[]{assistance};
        assistancePool = Set.of(env.getProperty("gateway.direct.assistance-pool", String[].class, fallback));
        if (!webSeats.containsAll(assistancePool) || (assistance.isEmpty()
                ? !assistancePool.isEmpty() : !assistancePool.contains(assistance))) {
            throw new IllegalArgumentException("Assistance pool must include the default and only browser seats");
        }
        trunk = env.getProperty("gateway.direct.trunk-number", "");
        trunkPort = env.getProperty("gateway.direct.trunk-port", Integer.class, -1);
        bridgeRoute = env.getRequiredProperty("gateway.direct.bridge-route");
        var bridge = routing.routes().get(bridgeRoute);
        boolean localOnly = trunk.isEmpty() && trunkPort == -1;
        if ((!localOnly && (!trunk.matches("[0-9]{1,20}") || trunkPort < 1024 || trunkPort > 65535
                || !routing.routes().containsKey(trunk))) || bridge == null || bridge.mode() != SpeechSettings.Mode.EXTERNAL
                || bridgeRoute.equals(trunk) || policy.route(bridgeRoute) != null || policy.route(trunk) != null) {
            throw new IllegalArgumentException("Invalid direct trunk or bridge route");
        }
        var numbers = new java.util.HashSet<>(webSeats);
        for (String id : env.getProperty("gateway.direct.agents", String[].class, new String[0])) {
            if (!numbers.add(id)) throw new IllegalArgumentException("Duplicate direct extension");
        }
        playbookSeat = env.getProperty("gateway.direct.playbook-seat", assistance);
        if (!playbookSeat.isEmpty() && !numbers.contains(playbookSeat))
            throw new IllegalArgumentException("剧本坐席必须是已登记的本地坐席");
        if (numbers.isEmpty() && localOnly) throw new IllegalArgumentException("No call destination configured");
        for (String number : numbers) {
            if (!number.matches("[0-9]{1,20}") || routing.routes().containsKey(number)) {
                throw new IllegalArgumentException("Invalid extension");
            }
            String token = secret(env, "agent-key-" + number);
            if (control.equals(token) || secrets.containsValue(token)) throw new IllegalArgumentException("Duplicate key");
            secrets.put(number, token);
        }
    }

    private static String secret(Environment env, String name) {
        String token = env.getRequiredProperty("gateway.direct." + name);
        if (!token.matches("[a-zA-Z0-9_-]{32,128}")) throw new IllegalArgumentException("Invalid direct key");
        return token;
    }

    private static boolean matches(String expected, String actual) {
        return expected != null && actual != null && MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }

    public boolean authorized(String value) { return matches("Bearer " + control, value); }
    public String bridgeRoute() { return bridgeRoute; }
    public boolean known(String number) {
        return number != null && !number.isEmpty() && (trunk.equals(number) || secrets.containsKey(number));
    }
    public boolean browser(String number) { return number != null && webSeats.contains(number); }
    public boolean seatAccess(String number, String authorization) {
        return browser(number) && matches("Bearer " + secrets.get(number), authorization);
    }
    public String playbookSeat() { return playbookSeat; }
    public String assistanceSeat() { return assistance; }
    public Set<String> assistancePool() { return assistancePool; }
    public SipRoutingProperties.Route route(String number) { return routes.routes().get(number); }

    public synchronized int port(String number) {
        if (trunk.equals(number)) return trunkPort;
        Binding binding = bindings.get(number);
        return binding != null && binding.until > System.nanoTime() ? binding.port : -1;
    }

    boolean accepts(String number, SipMessage request) {
        return DirectPolicy.HOST.equals(request.getRemoteAddress()) && !bridgeRoute.equals(number)
                && (!trunk.equals(number) || request.getRemotePort() == trunkPort);
    }

    synchronized SipMessage register(SipProvider stack, SipMessage r) {
        int status = 400;
        int ttl = 0;
        try {
            var to = r.getToHeader().getNameAddress().getAddress().toSipURI();
            String user = to.getUserName();
            var key = r.getHeader("X-Direct-Token");
            int port = r.getRemotePort();
            if (!DirectPolicy.HOST.equals(r.getRemoteAddress()) || port < 1024 || port == trunkPort
                    || browser(user) || key == null || !matches(secrets.get(user), key.getValue().trim())) {
                status = 403;
            } else if (r.hasContactHeader() && r.hasExpiresHeader() && !r.getExpiresHeader().isDate()
                    && r.getContactHeader().getValue().trim().equals("<sip:" + user + "@127.0.0.1:" + port + ">")
                    && to.toString().equals("sip:" + user + "@127.0.0.1")
                    && r.getFromHeader().getNameAddress().getAddress().toString().equals(to.toString())) {
                ttl = r.getExpiresHeader().getDeltaSeconds();
                String call = r.getCallIdHeader().getCallId();
                long seq = r.getCSeqHeader().getSequenceNumber();
                Binding old = bindings.get(user);
                if (ttl < 0 || ttl > 3600 || seq < 1 || call.isBlank()) status = 400;
                else if (old != null && old.callId.equals(call) && seq <= old.sequence) status = 500;
                else if (old != null && old.until > System.nanoTime() && old.port != port) status = 403;
                else {
                    // 注销也保留最后序号，拒绝迟到的旧续约。
                    bindings.put(user, new Binding(port, call, seq, System.nanoTime() + TimeUnit.SECONDS.toNanos(ttl)));
                    status = 200;
                }
            }
        } catch (RuntimeException malformed) {
            status = 400;
        }
        var response = stack.messageFactory().createResponse(r, status, null, null);
        if (status == 200) {
            response.setExpiresHeader(new ExpiresHeader(ttl));
            if (ttl > 0) response.setContactHeader(r.getContactHeader());
        }
        return response;
    }
}
