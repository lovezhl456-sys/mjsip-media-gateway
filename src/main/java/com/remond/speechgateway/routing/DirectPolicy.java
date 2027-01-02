package com.remond.speechgateway.routing;

import com.remond.speechgateway.config.GatewayProperties;

import com.remond.speechgateway.media.webrtc.IcePolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** 直连实验必须显式启用。应用、信令、媒体及对外宣告均只允许 IPv4 回环。 */
@Component
@ConditionalOnProperty(name = "gateway.direct.enabled", havingValue = "true")
public final class DirectPolicy {
    public static final String HOST = "127.0.0.1";
    private final SipRoutingProperties routes;
    private final Set<String> browserRoutes;
    private final Set<String> origins;
    private final int atdCapacity;
    private final int collectorPort;
    private final String certificate;
    private final String key;
    private final int partner;
    private final boolean relay;
    private final String group;
    private final String instance;
    private final Set<String> business;
    private final Set<String> active;
    private final boolean managedBusiness;
    private final boolean recoverBusiness;
    private final boolean protectedSeat;
    private final IcePolicy ice;
    public IcePolicy ice() {return ice;}

    public DirectPolicy(GatewayProperties gateway, SipRoutingProperties routes, Environment env) {
        ice=new IcePolicy(env);
        int port = env.getRequiredProperty("server.port", Integer.class);
        group = env.getProperty("gateway.direct.pair-group", "");
        relay=!env.getProperty("gateway.direct.relay-identity","").isBlank();
        partner = env.getProperty("gateway.direct.partner-port", Integer.class, 0);
        instance = env.getProperty("gateway.direct.pair-instance", "");
        if (!instance.isEmpty() && (partner == 0 || !instance.matches("[0-9a-f]{32}"))) {
            throw new IllegalArgumentException("Invalid paired process");
        }
        if (partner != 0 && !((port == 18278 && partner == 18279) || (port == 18279 && partner == 18278))) {
            throw new IllegalArgumentException("Invalid loopback partner");
        }
        protectedSeat = env.getProperty("gateway.direct.protected-seat", Boolean.class, false);
        if (protectedSeat && instance.isEmpty()) throw new IllegalArgumentException("Seat recovery requires a paired instance");
        browserRoutes = Set.of(env.getRequiredProperty("gateway.direct.browser-routes", String[].class));
        active = env.getProperty("gateway.direct.active-call-enabled", Boolean.class, false)
                ? Set.of(env.getRequiredProperty("gateway.direct.active-routes", String[].class)) : Set.of();
        if (env.getProperty("gateway.direct.active-call-enabled", Boolean.class, false) && active.isEmpty())
            throw new IllegalArgumentException("Missing local AI routes");
        business = Set.of(env.getProperty("gateway.direct.java-routes", String[].class, new String[0]));
        managedBusiness = env.getProperty("gateway.direct.managed-business", Boolean.class, false);
        if ((!business.isEmpty() && partner == 0)
                || !Set.of("9900","9902","9903","9904","9905","9910","9913","9914","9989").containsAll(business))
            throw new IllegalArgumentException("Invalid Java business extensions");
        recoverBusiness = env.getProperty("gateway.direct.recover-business", Boolean.class, false);
        if (recoverBusiness && (!managedBusiness || !protectedSeat || relay || instance.isEmpty()
                || !business.equals(Set.of("9989"))))
            throw new IllegalArgumentException("Business recovery requires managed protected 9989");
        atdCapacity = env.getProperty("gateway.direct.atd-capacity", Integer.class, 1);
        collectorPort = env.getProperty("gateway.direct.collector-port", Integer.class, 0);
        if (collectorPort != 0 && collectorPort != 9311 && collectorPort != 19391)
            throw new IllegalArgumentException("Invalid local collector");
        certificate = env.getRequiredProperty("gateway.direct.certificate");
        key = env.getRequiredProperty("gateway.direct.key");
        if (!List.of(env.getRequiredProperty("server.address"), gateway.sip().bindAddress(),
                gateway.sip().advertiseAddress(), gateway.media().bindAddress(), gateway.media().advertiseAddress())
                .stream().allMatch(HOST::equals) || port < 1 || browserRoutes.isEmpty()
                || !routes.routes().keySet().containsAll(browserRoutes) || atdCapacity < 1
                || !Files.isRegularFile(Path.of(certificate)) || !Files.isRegularFile(Path.of(key))) {
            throw new IllegalArgumentException("Direct service requires loopback, explicit routes and DTLS files");
        }
        String origin = "http://" + HOST + ":" + port;
        var trusted = new java.util.HashSet<String>();
        trusted.add(origin);
        if (env.getProperty("gateway.direct.workbench", Boolean.class, false))
            trusted.addAll(List.of("http://127.0.0.1:8080","http://localhost:8080"));
        if (partner != 0) {
            if (!group.matches("[0-9a-f]{32}") || !env.getProperty("gateway.direct.workbench", Boolean.class, false)
                    || browserRoutes.stream().anyMatch(n -> !active.contains(n) && !business.contains(n)
                    && !(n.equals("9901") && routes.routes().get(n).localEcho()))) {
                throw new IllegalArgumentException("Unsupported paired routes");
            }
            trusted.add("http://" + HOST + ":" + partner);
        }
        origins = Set.copyOf(trusted);
        this.routes = routes;
    }

    public Set<String> activeRoutes() { return active; }
    public Set<String> javaRoutes() { return business; }
    public boolean available(String number) {
        return number == null || !managedBusiness || !business.contains(number)
                || Files.isRegularFile(java.nio.file.Path.of("direct-business.ready"), java.nio.file.LinkOption.NOFOLLOW_LINKS);
    }
    public String group() { return partner == 0 ? "" : group; }
    public boolean protectedSeat() { return protectedSeat; }
    public int partner() { return partner; }
    public boolean relay() { return relay; }
    public boolean recoverBusiness() { return recoverBusiness; }
    public String instance() { return instance; }

    // 仅由本批启动器在确认新实例就绪后发布。浏览器据此等待，避免向退出的端口重复拨号。
    public String partnerInstance() {
        if (instance.isEmpty()) return "";
        var path = Path.of("ready-" + partner);
        try {
            if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.size(path) != 65) return "";
            String entry = Files.readString(path);
            if (entry.startsWith(group + ":") && entry.substring(33).matches("[0-9a-f]{32}")) {
                return entry.substring(33);
            }
        } catch (java.io.IOException unavailable) {
            // 发布的瞬间或退出阶段没有已确认的对端。
        }
        return "";
    }
    public int collectorPort() { return collectorPort; }
    public Set<String> origins() { return origins; }
    public Set<String> browserRoutes() { return browserRoutes; }
    public int atdCapacity() { return atdCapacity; }
    public String certificate() { return certificate; }
    public String key() { return key; }
    public SipRoutingProperties.Route route(String number) {
        return number != null && browserRoutes.contains(number) ? routes.routes().get(number) : null;
    }
    public boolean usesAtd(String number) {
        var route = number == null ? null : routes.routes().get(number);
        return route != null && (route.usesAtd()
                || ("9989".equals(number) && business.contains(number)));
    }
}
