package com.remond.speechgateway.provider.openai;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class LiveNativeTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(2));
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final BlockingQueue<String> requests = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> output = new LinkedBlockingQueue<>();
    private final LiveClientDialogue control = new LiveClientDialogue("test", new LiveClientDialogue.NativeReply(){
        public String request(String id, List<LunaOrderAgent.Message> messages) throws Exception {
            requests.add(id+":"+messages);
            if (id.equals("slow")) Thread.sleep(6000);
            return "后台建议";
        }
        public void completed(String id, String reply) { output.add(id+":"+reply); }
        public void failed(String id, String reason) { output.add(id+":"+reason); }
    },new LiveClientDialogue.Workers(pool, pool, new Semaphore(1)),timer);
    private void input(String text, int start) {
        control.transcript(JSON.createObjectNode().put("event_id","e"+start).put("delta",text)
                .put("start_ms",start).put("end_ms",start+80));
    }
    private void ask(String id, int offset) {
        var e=JSON.createObjectNode().put("offset_ms",offset);
        e.putObject("delegation").put("target","client").put("id",id);
        control.delegated(e);
    }
    @AfterEach void close() { control.close();pool.shutdownNow();timer.shutdownNow(); }
    @Test void delayedTranscriptAndOnlySpokenHistory() throws Exception {
        ask("one",400);ask("one",400);input("第一问",200);
        assertEquals("one:后台建议",output.poll(2,TimeUnit.SECONDS));
        assertTrue(requests.remove().contains("第一问"));
        control.spoken("实际回答");
        input("它呢",2800);ask("two",3000);
        var prompt=requests.poll(2,TimeUnit.SECONDS);
        assertTrue(prompt.contains("实际回答") && prompt.contains("它呢") && !prompt.contains("后台建议"));
        assertEquals("two:后台建议",output.poll(1,TimeUnit.SECONDS));
        assertTrue(output.isEmpty());
    }
    @Test void lateSpokenReceiptKeepsTheNextQuestion() throws Exception {
        input("订五点",100);
        ask("first",300);
        assertEquals("first:后台建议",output.poll(2,TimeUnit.SECONDS));
        requests.remove();
        input("改成七点",1900);
        control.spoken("先为您核对五点");
        ask("later",2100);
        String next=requests.poll(2,TimeUnit.SECONDS);
        assertNotNull(next);
        assertTrue(next.indexOf("先为您核对五点")<next.indexOf("改成七点"),next);
        assertTrue(next.contains("先为您核对五点") && !next.contains("后台建议"));
        assertEquals("later:后台建议",output.poll(2,TimeUnit.SECONDS));
    }

    @Test void localPipeStdoutContainsOnlyProtocolMessages() throws Exception {
        String java=Path.of(System.getProperty("java.home"),"bin","java").toString();
        Process child=new ProcessBuilder(java,"-cp",System.getProperty("java.class.path"),
                LiveTextController.class.getName()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            try (var input=child.getOutputStream()) {
                input.write("""
                        {"type":"session.delegation.created","offset_ms":300,"delegation":{"target":"client","id":"first"}}
                        {"type":"interrupt"}
                        """.getBytes(StandardCharsets.UTF_8));
            }
            assertTrue(child.waitFor(10,TimeUnit.SECONDS));
            assertEquals(0,child.exitValue());
            try (var output=new BufferedReader(new InputStreamReader(child.getInputStream(),StandardCharsets.UTF_8))) {
                var ready=JSON.readTree(output.readLine());
                assertEquals("ready",ready.path("type").asText());
                assertEquals("mjsip-live-text-1",ready.path("version").asText());
                assertNull(output.readLine(),"普通日志不能混入管道协议");
            }
        } finally {
            child.destroyForcibly();
        }
    }

    @Test void obsoleteReplyCannotReturn() throws Exception {
        input("第一个请求",200);ask("slow",500);
        assertNotNull(requests.poll(2,TimeUnit.SECONDS));
        input("新问题",3400);ask("new",3700);
        assertEquals("new:后台建议",output.poll(3,TimeUnit.SECONDS));
        assertTrue(output.isEmpty());
    }
    @Test void lackOfAudioTranscriptIsExplicit() throws Exception {
        ask("empty",500);
        assertEquals("empty:missing_transcript",output.poll(3,TimeUnit.SECONDS));
        assertTrue(requests.isEmpty());
    }
    @Test void interruptionStopsWorkerAndReleasesSeat() throws Exception {
        input("在途",200);ask("slow",500);
        assertNotNull(requests.poll(2,TimeUnit.SECONDS));
        control.interruptExternally(()->2);
        input("另问",1600);ask("next",1900);
        assertEquals("next:后台建议",output.poll(2,TimeUnit.SECONDS));
    }
}
