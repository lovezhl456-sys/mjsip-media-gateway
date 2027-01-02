package com.remond.speechgateway.direct;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.util.Set;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;

/** 只取已在本机登记的对话的只读事件，主机、端口和资源均由服务端限定。 */
final class PeerProbes {
    private final ObjectMapper json;
    private final Set<String> routes;
    private final int port;
    private final Set<String> javaRoutes;
    private static final int LIMIT = 512 * 1024;

    PeerProbes(Environment env, ObjectMapper json, com.remond.speechgateway.routing.DirectPolicy policy) {
        this.json = json;
        routes = policy.activeRoutes();
        javaRoutes = policy.javaRoutes();
        port = env.getProperty("gateway.direct.active-http-port", Integer.class, 18131);
        if (port != 18131 && port != 18431) throw new IllegalArgumentException("Invalid local peer port");
    }

    boolean handles(String route) {
        return route != null && (routes.contains(route) || javaRoutes.contains(route));
    }

    private static boolean allowed(String route, String kind) {
        return switch (kind) {
            case "translation" -> route.equals("9925") || route.equals("9905");
            case "live-probe" -> Set.of("9923","9933","9903","9913").contains(route);
            case "speech-probe" -> route.equals("9920") || route.equals("9926");
            case "dialogue-probe" -> route.equals("9920");
            case "order-probe" -> route.equals("9924") || route.equals("9934");
            default -> false;
        };
    }

    ResponseEntity<?> fetch(String route, String id, String kind) {
        if (!handles(route) || !allowed(route,kind) || !id.matches("probe-[a-f0-9]{32}"))
            return ResponseEntity.notFound().build();
        int target = javaRoutes.contains(route) ? 18280 : port;
        var url = URI.create("http://127.0.0.1:" + target + "/v1/sessions/" + id + "/" + kind);
        HttpURLConnection peer = null;
        try {
            peer = (HttpURLConnection) url.toURL().openConnection(Proxy.NO_PROXY);
            peer.setInstanceFollowRedirects(false);
            peer.setUseCaches(false);
            peer.setConnectTimeout(240);
            peer.setReadTimeout(650);
            int code = peer.getResponseCode();
            if (code == 404) return ResponseEntity.notFound().build();
            if (code != 200 || peer.getContentLengthLong() > LIMIT) return ResponseEntity.status(502).build();
            try (var stream = peer.getInputStream()) {
                byte[] body = stream.readNBytes(LIMIT + 1);
                if (body.length > LIMIT) return ResponseEntity.status(502).build();
                JsonNode data = json.readTree(body);
                if (data == null || !data.isArray()) return ResponseEntity.status(502).build();
                return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data);
            }
        } catch (IOException unavailable) {
            return ResponseEntity.status(502).build();
        } finally {
            if (peer != null) peer.disconnect();
        }
    }
}
