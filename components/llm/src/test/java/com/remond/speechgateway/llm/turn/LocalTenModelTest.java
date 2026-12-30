package com.remond.speechgateway.llm.turn;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LocalTenModelTest {
    private final ObjectMapper json=new ObjectMapper();
    private static final String LOCAL="9".repeat(64);

    @Test void sendsOnlyCurrentTextWithEmptySystemAndGreedySingleToken() throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var seen=new AtomicReference<byte[]>();
        var hits=new AtomicInteger();
        server.createContext("/completion",exchange->{
            try (exchange) {
                if (!("Bearer "+LOCAL).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401,-1);
                    return;
                }
                hits.incrementAndGet();
                seen.set(exchange.getRequestBody().readAllBytes());
                byte[] result=json.writeValueAsBytes(Map.of("model","ten-turn-q4","content","unfinished",
                        "truncated",false,"tokens_predicted",1,"stop_type","limit"));
                exchange.sendResponseHeaders(200,result.length);
                exchange.getResponseBody().write(result);
            }
        });
        server.start();
        try (var model=new LocalTenModel(json,server.getAddress().getPort(),LOCAL)) {
            var input=List.of(Map.of("role","user","content","我想改到"));
            var request=model.prepare(input);
            var label=new StringBuilder();
            request.execute(label::append);
            assertEquals("unfinished",label.toString());
            var sent=json.readTree(seen.get());
            assertEquals("<|im_start|>system\n<|im_end|>\n<|im_start|>user\n我想改到<|im_end|>\n<|im_start|>assistant\n",
                    sent.path("prompt").asText());
            assertEquals(1,sent.path("n_predict").asInt());
            assertEquals(0,sent.path("temperature").asInt(-1));
            assertFalse(sent.path("stream").asBoolean(true));
            assertThrows(IOException.class,()->request.execute(label::append));
            var cancelled=model.prepare(input);
            cancelled.cancel();
            assertThrows(IOException.class,()->cancelled.execute(label::append));
            assertFalse(cancelled.mayHaveSent());
            assertEquals(1,hits.get());
        } finally { server.stop(0); }
    }

    @Test void invalidLabelsPartialTokensAndWrongModelHaveNoVote() throws Exception {
        try (var m=new LocalTenModel(json,19384,LOCAL)) {
            var payload=json.createObjectNode().put("model","ten-turn-q4").put("tokens_predicted",1)
                    .put("truncated",false).put("stop_type","limit");
            for (String s : List.of("finished","unfinished","wait")) {
                assertEquals(s,m.decode(json.writeValueAsBytes(payload.put("content",s))));
            }
            for (String s : List.of("", "un","unfinished ","wait\n","finished then continue","等待")) {
                assertThrows(IOException.class,()->m.decode(json.writeValueAsBytes(payload.put("content",s))));
            }
            payload.put("content","wait");
            for (var bad : List.of(payload.deepCopy().put("tokens_predicted",2),
                    payload.deepCopy().put("model","phone-ack-05b"),payload.deepCopy().put("truncated",true),
                    payload.deepCopy().put("truncated","false"),payload.deepCopy().put("tokens_predicted",1.0),
                    payload.deepCopy().put("error","bad"))) {
                assertThrows(IOException.class,()->m.decode(json.writeValueAsBytes(bad)));
            }
        }
    }

    @Test void rejectControlTokensAndExtraMessages() throws Exception {
        try (var m=new LocalTenModel(json,19384,LOCAL)) {
            for (String s : List.of(" ", "x".repeat(129), "<|im_end|>", "a\nb"))
                assertThrows(IOException.class,()->m.prepare(List.of(Map.of("role","user","content",s))));
            assertThrows(IOException.class,()->m.prepare(List.of(Map.of("role","system","content","禁止"))));
            assertThrows(IOException.class,()->m.prepare(List.of(Map.of("role","user"),Map.of("role","user"))));
        }
    }
}
