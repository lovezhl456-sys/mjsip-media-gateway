package com.remond.speechgateway.llm.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.llm.LanguageModel;
import com.remond.speechgateway.llm.LanguageModel.Finish;
import com.remond.speechgateway.llm.LanguageModel.Tokens;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static com.remond.speechgateway.llm.chat.LoopbackChatServer.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(12)
class ChatCompletionsModelTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final List<Map<String,String>> MESSAGES=List.of(
            Map.of("role","system","content","请简答。"),Map.of("role","user","content","合成测试：请报时。"));
    private static final String TEXT="data: {\"model\":\"local-model\",\"choices\":[{\"index\":0,"
            +"\"delta\":{\"role\":\"assistant\",\"content\":\"下午\"}}]}\r\n\r\n";
    private static final String END="data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"两点。\"},"
            +"\"finish_reason\":\"stop\"}]}\n\ndata: {\"choices\":[],\"usage\":{\"prompt_tokens\":21,"
            +"\"completion_tokens\":5}}\n\ndata: [DONE]\n\n";
    private static final String PRIVATE="privateSyntheticResponse";

    private static LanguageModel model(LoopbackChatServer server,int timeout,boolean disableThinking) {
        return new ChatCompletionsModel(server.endpoint(),"local-model","",timeout,128,disableThinking,JSON);
    }

    @Test void workflowIsSeparatedFromActualModelAndBothAreCheckedBeforeDeltas() throws Exception {
        for (String mismatch:List.of("","Model","Provider","Workflow","Revision","SSE")) {
            try (var server=new LoopbackChatServer(); var model=ChatCompletionsModel.gateway(
                    server.endpoint().resolve("/v1/chat/completions"),"voice.reply","openai","local-model",
                    3500,192,true,JSON)) {
                model.enableTiming();
                var call=model.prepare(MESSAGES);
                var reply=new StringBuilder();
                var future=server.execute(call,reply::append);
                try (var socket=server.accept()) {
                    var req=read(socket);
                    assertFalse(req.headers().containsKey("authorization"));
                    assertEquals("openai",req.headers().get("x-gateway-expected-provider"));
                    assertEquals("local-model",req.headers().get("x-gateway-expected-model"));
                    var json=JSON.readTree(req.body());
                    assertEquals("voice.reply",json.path("model").asText());
                    assertEquals("none",json.path("reasoning_effort").asText());
                    assertEquals(192,json.path("max_completion_tokens").asInt());
                    assertFalse(json.has("thinking"));
                    String data=(mismatch.equals("SSE")?TEXT.replace("local-model","bad-model"):TEXT)+END;
                    StringBuilder headers=new StringBuilder("HTTP/1.1 200 OK\r\n");
                    Map.of("Workflow","voice.reply","Model","local-model","Provider","openai",
                            "Revision","24","Upstream-Reused","true").forEach((k,v)->headers
                            .append("X-Gateway-").append(k).append(": ").append(k.equals(mismatch)?"bad":v).append("\r\n"));
                    var body=data.getBytes(StandardCharsets.UTF_8);
                    var out=socket.getOutputStream();
                    out.write(headers.append("Content-Type: text/event-stream\r\nContent-Length: ")
                            .append(body.length).append("\r\n\r\n").toString().getBytes(StandardCharsets.US_ASCII));
                    out.write(body);
                    out.flush();
                    if (mismatch.isEmpty()) {
                        future.get(4,TimeUnit.SECONDS);
                        assertEquals("下午两点。",reply.toString());
                        assertEquals(Boolean.TRUE,call.transportTiming().upstreamReused());
                    } else {
                        assertThrows(ExecutionException.class,()->future.get(4,TimeUnit.SECONDS));
                        assertEquals(0,reply.length());
                        assertNull(call.tokens());
                    }
                }
            }
        }
    }

    @Test void warmAndPrepareSendZeroBytesAndTwoRealCallsUseTheOriginalSocket() throws Exception {
        try (var server=new LoopbackChatServer(); var model=model(server,3500,true)) {
            model.enableTiming();
            model.warm();
            try (var socket=server.accept()) {
                var messages=new ArrayList<>(MESSAGES);
                var first=model.prepare(messages);
                messages.clear();
                model.warm();
                socket.setSoTimeout(120);
                assertThrows(SocketTimeoutException.class,()->socket.getInputStream().read());
                socket.setSoTimeout(3000);
                assertFalse(first.mayHaveSent());
                assertNull(first.tokens());
                var calls=List.of(first,model.prepare(MESSAGES));
                for (var call:calls) {
                    var text=new StringBuilder();
                    assertNull(call.transportTiming());
                    long before=System.nanoTime();
                    var result=server.execute(call,text::append);
                    var request=read(socket);
                    long received=System.nanoTime();
                    assertEquals("POST /models/chat HTTP/1.1",request.firstLine());
                    assertFalse(request.headers().containsKey("authorization"));
                    assertEquals("text/event-stream",request.headers().get("accept"));
                    assertTrue(request.headers().get("content-type").startsWith("application/json"));
                    var payload=JSON.readTree(request.body());
                    assertEquals("local-model",payload.path("model").asText());
                    assertEquals(JSON.valueToTree(MESSAGES),payload.get("messages"));
                    assertEquals(128,payload.path("max_tokens").asInt());
                    assertTrue(payload.path("stream").asBoolean());
                    assertTrue(payload.at("/stream_options/include_usage").asBoolean());
                    assertEquals("disabled",payload.at("/thinking/type").asText());
                    assertTrue(call.inputBound()>=request.body().length);
                    assertTrue(call.mayHaveSent());
                    send(socket,TEXT+END);
                    assertEquals(Finish.STOP,result.get(3,TimeUnit.SECONDS));
                    assertEquals(Boolean.TRUE,call.transportTiming().reused());
                    assertTrue(call.transportTiming().submittedNanos()>=before);
                    assertTrue(call.transportTiming().submittedNanos()<=received);
                    assertEquals("下午两点。",text.toString());
                    assertEquals(new Tokens(21,5),call.tokens());
                    assertThrows(InterruptedIOException.class,()->call.execute(text::append));
                }
            }
        }
    }

    @Test void observedColdConnectionIsOnlyReusedByTheSecondPost() throws Exception {
        try (var server=new LoopbackChatServer(); var model=model(server,3500,false)) {
            model.enableTiming();
            var cold=model.prepare(MESSAGES);
            var first=server.execute(cold,delta->{});
            try (var socket=server.accept()) {
                read(socket);
                send(socket,TEXT+END);
                assertEquals(Finish.STOP,first.get(3,TimeUnit.SECONDS));
                assertEquals(Boolean.FALSE,cold.transportTiming().reused());
                var next=model.prepare(MESSAGES);
                var second=server.execute(next,delta->{});
                read(socket);
                send(socket,TEXT+END);
                assertEquals(Finish.STOP,second.get(3,TimeUnit.SECONDS));
                assertEquals(Boolean.TRUE,next.transportTiming().reused());
            }
        }
    }

    @Test void utf8SplitAcrossChunksIsDeliveredBeforeTheFinishAndUsageEvents() throws Exception {
        try (var server=new LoopbackChatServer(); var model=model(server,3500,false)) {
            var first=new CompletableFuture<String>();
            var text=new StringBuilder();
            var call=model.prepare(MESSAGES);
            var result=server.execute(call,delta->{
                text.append(delta);
                first.complete(delta);
            });
            try (var socket=server.accept()) {
                assertFalse(JSON.readTree(read(socket).body()).has("thinking"));
                startStream(socket);
                byte[] event=TEXT.getBytes(StandardCharsets.UTF_8);
                int split=TEXT.substring(0,TEXT.indexOf("下午")).getBytes(StandardCharsets.UTF_8).length+1;
                chunk(socket,Arrays.copyOf(event,split));
                chunk(socket,Arrays.copyOfRange(event,split,event.length));
                assertEquals("下午",first.get(2,TimeUnit.SECONDS));
                assertFalse(result.isDone());
                assertNull(call.tokens());
                chunk(socket,END.replace("\"stop\"","\"length\"").getBytes(StandardCharsets.UTF_8));
                chunk(socket,new byte[0]);
                assertEquals(Finish.LENGTH,result.get(3,TimeUnit.SECONDS));
                assertNull(call.transportTiming(),"默认不保留传输时间或连接复用证据");
                assertEquals("下午两点。",text.toString());
                assertEquals(new Tokens(21,5),call.tokens());
            }
        }
    }

    @Test void cancellationBeforeExecutionCannotSendAndAfterSendingIsNotFree() throws Exception {
        try (var server=new LoopbackChatServer(); var model=model(server,5000,false)) {
            var pending=model.prepare(MESSAGES);
            pending.cancel();
            pending.cancel();
            assertThrows(InterruptedIOException.class,()->pending.execute(delta->fail()));
            assertFalse(pending.mayHaveSent());
            assertNull(pending.tokens());

            var running=model.prepare(MESSAGES);
            var first=new CompletableFuture<String>();
            var result=server.execute(running,first::complete);
            try (var socket=server.accept()) {
                read(socket);
                startStream(socket);
                chunk(socket,TEXT.getBytes(StandardCharsets.UTF_8));
                assertEquals("下午",first.get(2,TimeUnit.SECONDS));
                running.cancel();
                failed(result);
                assertTrue(running.mayHaveSent());
                assertNull(running.tokens());
            }
            // 被中止的半条流不能污染下一次请求。
            var next=model.prepare(MESSAGES);
            var fresh=server.execute(next,delta->{});
            try (var socket=server.accept()) {
                read(socket);
                send(socket,END);
                assertEquals(Finish.STOP,fresh.get(3,TimeUnit.SECONDS));
                assertEquals(new Tokens(21,5),next.tokens());
            }
        }
    }

    @Test void cancellingInsideCallbackDropsAlreadyBufferedRemainingTextAndUsage() throws Exception {
        try (var server=new LoopbackChatServer(); var model=model(server,3500,false)) {
            var call=model.prepare(MESSAGES);
            var seen=new ArrayList<String>();
            var result=server.execute(call,delta->{
                seen.add(delta);
                call.cancel();
            });
            try (var socket=server.accept()) {
                read(socket);
                send(socket,TEXT+END);
                failed(result);
                assertEquals(List.of("下午"),seen);
                assertNull(call.tokens());
            }
        }
    }

    @Test void errorsWrongMimeAndRedirectsNeverExposeTheResponseOrReplayThePost() throws Exception {
        for (int status:List.of(200,307,401,429,500)) {
            try (var server=new LoopbackChatServer(); var model=model(server,3500,false)) {
                var call=model.prepare(MESSAGES);
                var result=server.execute(call,delta->fail("错误响应不能成为正文"));
                try (var socket=server.accept()) {
                    read(socket);
                    respond(socket,status,status==200 ? "application/json" : "text/event-stream",PRIVATE);
                    var error=failed(result);
                    assertFalse(error.getMessage().contains(PRIVATE));
                    assertFalse(error.getMessage().contains("合成测试"));
                    assertTrue(call.mayHaveSent());
                    assertNull(call.tokens());
                }
            }
        }
    }

    @Test void stalledServerMustReleaseTheCallWithoutClaimingSuccessfulUsage() throws Exception {
        try (var server=new LoopbackChatServer(); var model=model(server,700,false)) {
            var call=model.prepare(MESSAGES);
            var result=server.execute(call,delta->fail());
            try (var socket=server.accept()) {
                read(socket);
                startStream(socket);
                failed(result);
                assertTrue(call.mayHaveSent());
                assertNull(call.tokens());
            }
        }
    }

    @Test void peerClosingAnUnusedWarmSocketDoesNotLoseTheFirstRealPost() throws Exception {
        try (var server=new LoopbackChatServer(); var model=model(server,3500,false)) {
            model.enableTiming();
            var call=model.prepare(MESSAGES);
            model.warm();
            try (var unused=server.accept()) {
                // 服务端在首个 POST 前关闭预连接，此时没有任何已付费或可能已付费的请求。
                assertTrue(unused.isConnected());
            }
            assertFalse(server.hasAdditionalConnection());
            assertFalse(call.mayHaveSent());
            var text=new StringBuilder();
            var result=server.execute(call,text::append);
            try (var fresh=server.accept()) {
                assertEquals("POST /models/chat HTTP/1.1",read(fresh).firstLine());
                send(fresh,TEXT+END);
                assertEquals(Finish.STOP,result.get(3,TimeUnit.SECONDS));
                assertEquals(Boolean.FALSE,call.transportTiming().reused(),"预热成功但连接已换新");
                assertEquals("下午两点。",text.toString());
                assertEquals(new Tokens(21,5),call.tokens());
            }
        }
    }

    @Test void droppedConnectionAfterThePostIsNeverAutomaticallyRetried() throws Exception {
        try (var server=new LoopbackChatServer(); var model=model(server,3500,false)) {
            model.enableTiming();
            var call=model.prepare(MESSAGES);
            var result=server.execute(call,delta->fail());
            try (var socket=server.accept()) {
                assertEquals("POST /models/chat HTTP/1.1",read(socket).firstLine());
                // 服务端已收到完整请求，却在返回任何 HTTP 头之前关掉了连接。
            }
            failed(result);
            assertTrue(call.mayHaveSent());
            assertNull(call.tokens());
            assertNotNull(call.transportTiming());
            assertNull(call.transportTiming().reused(),"没有返回响应头，不能推断是否复用");
            assertFalse(server.hasAdditionalConnection());
        }
    }

    @Test void plainHttpRequiresAnUncredentialedLoopbackAndSecretsStayOutOfExceptions() throws Exception {
        for (String invalid:List.of("http://example.invalid/models","http://localhost/models","file:///models",
                "https://user:privateSyntheticResponse@example.invalid/chat",
                "https://example.invalid/chat?key=privateSyntheticResponse","https://example.invalid/chat#privateSyntheticResponse")) {
            var ex=assertThrows(IllegalArgumentException.class,
                    ()->new ChatCompletionsModel(URI.create(invalid),"model","",1000,128,false,JSON));
            assertFalse(ex.toString().contains(PRIVATE));
        }
        try (var server=new LoopbackChatServer(); var model=model(server,2000,false)) {
            var ex=assertThrows(IllegalArgumentException.class,
                    ()->new ChatCompletionsModel(server.endpoint(),"model",PRIVATE,1000,128,false,JSON));
            assertFalse(ex.toString().contains(PRIVATE));
            assertThrows(IllegalArgumentException.class,()->model(server,0,false));
            assertThrows(IllegalArgumentException.class,
                    ()->new ChatCompletionsModel(server.endpoint(),"model","",1000,0,false,JSON));
            assertThrows(IOException.class,()->model.prepare(List.of()));
            assertThrows(IOException.class,()->model.prepare(Collections.nCopies(23,MESSAGES.get(1))));
            assertNotNull(model.prepare(Collections.nCopies(22,MESSAGES.get(1))));
            assertThrows(IOException.class,()->model.prepare(List.of(Map.of("role","user","content","中".repeat(45000)))));
        }
    }

    private static IOException failed(Future<Finish> result) {
        var exception=assertThrows(ExecutionException.class,()->result.get(2,TimeUnit.SECONDS));
        return assertInstanceOf(IOException.class,exception.getCause());
    }
}
