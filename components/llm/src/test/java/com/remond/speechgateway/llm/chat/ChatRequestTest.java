package com.remond.speechgateway.llm.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class ChatRequestTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final URI OPENAI = URI.create("https://api.openai.com/v1/chat/completions");
    private static final List<Map<String, String>> INPUT = List.of(Map.of("role","user","content","合成问题"));

    @Test void providerOptionsDoNotCrossProtocolBoundaries() throws IOException {
        var gpt=JSON.readTree(ChatRequest.encode(JSON,OPENAI,"model",192,true,INPUT));
        assertEquals(192,gpt.path("max_completion_tokens").intValue());
        assertEquals("none",gpt.path("reasoning_effort").asText());
        assertFalse(gpt.path("store").asBoolean(true));
        assertTrue(gpt.at("/stream_options/include_usage").asBoolean());
        assertFalse(gpt.has("max_tokens") || gpt.has("thinking"));
        assertFalse(JSON.readTree(ChatRequest.encode(JSON,OPENAI,"model",192,false,INPUT)).has("reasoning_effort"));
        var other=URI.create("https://api.openai.com.example.invalid/v1/chat/completions");
        var body=JSON.readTree(ChatRequest.encode(JSON,other,"model",128,true,INPUT));
        assertEquals(128,body.path("max_tokens").intValue());
        assertEquals("disabled",body.at("/thinking/type").asText());
        assertFalse(body.has("reasoning_effort") || body.has("max_completion_tokens") || body.has("store"));
    }

    @Test void tunnelIsOptionalAndRestrictedToThePinnedHttpsOrigin() {
        assertNull(ConnectionRoute.of(OPENAI,0).getProxyHost());
        var route=ConnectionRoute.of(OPENAI,12345);
        assertTrue(route.isTunnelled() && route.isSecure() && route.isLayered());
        assertEquals("127.0.0.1",route.getProxyHost().getHostName());
        for (String target: List.of("http://api.openai.com","https://api.openai.com:8443",
                "https://other.invalid","http://127.0.0.1:8080"))
            assertThrows(IllegalArgumentException.class,()->ConnectionRoute.of(URI.create(target),12345));
        for (int port:List.of(1,-1,65536))
            assertThrows(IllegalArgumentException.class,()->ConnectionRoute.of(OPENAI,port));
    }

    @Test void rejectedTunnelGetsNoCredentialsOrModelDataAndDoesNotFallBackToPlaintext() throws Exception {
        try (var proxy=new ServerSocket(0,1,InetAddress.getByName("127.0.0.1"));
             var model=new ChatCompletionsModel(OPENAI,"unused","private-value",3200,64,true,JSON,proxy.getLocalPort())) {
            proxy.setSoTimeout(3000);
            var attempt=CompletableFuture.supplyAsync(()->assertThrows(IOException.class,model::warm));
            try (var socket=proxy.accept()) {
                socket.setSoTimeout(2500);
                var reader=new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                var lines=new ArrayList<String>();
                for (String line; (line=reader.readLine())!=null && !line.isEmpty();) lines.add(line);
                assertEquals(List.of("CONNECT api.openai.com:443 HTTP/1.1","Host: api.openai.com:443"),lines);
                socket.getOutputStream().write("HTTP/1.1 407 private-error\r\nContent-Length: 0\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                assertEquals("本机代理无法建立安全连接",attempt.get(3,TimeUnit.SECONDS).getMessage());
                // 连接池在握手失败时主动销毁套接字。操作系统可能发送 FIN，也可能发送 RST。
                try { assertEquals(-1,reader.read()); }
                catch (java.net.SocketException reset) { /* 主动关闭可能表现为 RST。 */ }
                proxy.setSoTimeout(150);
                assertThrows(java.net.SocketTimeoutException.class,proxy::accept);
            }
        }
    }
}
