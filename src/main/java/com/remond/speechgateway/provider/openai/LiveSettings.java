package com.remond.speechgateway.provider.openai;

import java.net.URI;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "gateway.speech.live")
public record LiveSettings(URI endpoint, String apiKey, URI httpProxy) {
    private static final URI OPENAI = URI.create("wss://api.openai.com/v1/live/sessions");

    boolean officialEndpoint() {
        return OPENAI.equals(endpoint);
    }

    void validate() {
        if (officialEndpoint()) {
            if (apiKey == null || apiKey.isBlank()) {
                throw new IllegalArgumentException("Missing OPENAI_API_KEY for openai-live");
            }
            if (httpProxy != null && (!"http".equals(httpProxy.getScheme())
                    || !"127.0.0.1".equals(httpProxy.getHost()) || httpProxy.getPort() < 1
                    || httpProxy.getPort() > 65535 || !httpProxy.getRawPath().isEmpty()
                    || httpProxy.getRawUserInfo() != null || httpProxy.getRawQuery() != null
                    || httpProxy.getRawFragment() != null)) {
                throw new IllegalArgumentException("OPENAI_LIVE_HTTP_PROXY must be a local HTTP proxy URL");
            }
            return;
        }
        if (endpoint == null || !"127.0.0.1".equals(endpoint.getHost()) || !"ws".equals(endpoint.getScheme())
                || endpoint.getUserInfo() != null || endpoint.getRawQuery() != null || endpoint.getFragment() != null
                || !OPENAI.getPath().equals(endpoint.getPath())) {
            throw new IllegalArgumentException("Invalid OpenAI Live endpoint");
        }
    }

    ProxySelector proxySelector() {
        return ProxySelector.of(new InetSocketAddress(httpProxy.getHost(), httpProxy.getPort()));
    }

    @Override
    public String toString() {
        return "LiveSettings[endpoint=" + endpoint + "]";
    }
}
