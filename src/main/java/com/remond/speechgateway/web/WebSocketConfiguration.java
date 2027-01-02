package com.remond.speechgateway.web;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

@Configuration
@EnableWebSocket
public class WebSocketConfiguration implements WebSocketConfigurer {

    private final GatewayWebSocketHandler handler;

    public WebSocketConfiguration(GatewayWebSocketHandler handler) {
        this.handler = handler;
    }

    /** 绑定单个 Agent。星号为会话 ID，使用 JSON 控制消息和带有 28 字节头的二进制 PCM 帧。 */
    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/v1/sessions/*/media")
                .setAllowedOriginPatterns("http://127.0.0.1:*", "http://localhost:*");
    }

    @Bean
    public ServletServerContainerFactoryBean webSocketContainer() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        container.setMaxBinaryMessageBufferSize(131_072);
        container.setMaxTextMessageBufferSize(8_192);
        container.setAsyncSendTimeout(10_000L);
        return container;
    }
}
