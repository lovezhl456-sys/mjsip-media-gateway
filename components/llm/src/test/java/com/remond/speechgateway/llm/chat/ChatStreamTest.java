package com.remond.speechgateway.llm.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.llm.LanguageModel.Finish;
import com.remond.speechgateway.llm.LanguageModel.Tokens;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ChatStreamTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String END="data: [DONE]\n\n";
    private static final String TEXT=event("{\"choices\":[{\"delta\":{\"content\":\"合成回复\"}}]}");
    private static final String STOP=event("{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}");
    private static final String USAGE=event("{\"choices\":[],\"usage\":{\"prompt_tokens\":4,\"completion_tokens\":3}}");
    private static final String MARKER="privateSyntheticText";
    private final ChatStream stream=new ChatStream(JSON,"fixture");
    private final List<String> received=new ArrayList<>();

    private static String event(String json) { return "data: "+json+"\n\n"; }

    @Test void reportsPromptCacheReadsAndWritesWithoutCountingThemTwice() throws Exception {
        var data=event("""
                {"choices":[],"usage":{"prompt_tokens":40,"completion_tokens":3,"prompt_tokens_details":{"cached_tokens":20,"cache_write_tokens":15}}}""");
        assertEquals(Finish.STOP,read(TEXT+STOP+data+END));
        assertEquals(new Tokens(40,3,20,15),stream.tokens());
        reject(TEXT+STOP+data.replace(":15",":25")+END,false);
    }

    private Finish read(String source) throws IOException {
        var bytes=new ByteArrayInputStream(source.getBytes(StandardCharsets.UTF_8));
        return stream.read(bytes,received::add,()->false);
    }

    @Test void commentsMultilineDataAndEmptyRoleDeltasDoNotBecomeSpokenText() throws Exception {
        var source=": heartbeat\r\n\r\nevent: message\r\ndata: {\"model\":\"fixture\",\r\n"
                +"data: \"choices\":[{\"delta\":{\"role\":\"assistant\",\"content\":null}}]}\r\n\r\n";
        assertEquals(Finish.STOP,read(source+TEXT+STOP+USAGE+END));
        assertEquals(List.of("合成回复"),received);
        assertEquals(new Tokens(4,3),stream.tokens());
    }

    @Test void emptyStoppedAnswerAndAnInterruptedStreamAreDistinguishable() throws Exception {
        assertEquals(Finish.STOP,read(STOP+USAGE.replace(":3",":0")+END));
        assertTrue(received.isEmpty());
        assertEquals(new Tokens(4,0),stream.tokens());
        for (String input:List.of("",": heartbeat\n\n",TEXT,END,TEXT+END,USAGE+END,TEXT+USAGE+END))
            reject(input,false);
    }

    @Test void noUsageCannotBecomeAFictitiousZeroCharge() throws Exception {
        assertEquals(Finish.STOP,read(TEXT+STOP+END));
        assertEquals(List.of("合成回复"),received);
        assertNull(stream.tokens());
        assertThrows(IllegalArgumentException.class,()->new Tokens(-1,0));
        assertThrows(IllegalArgumentException.class,()->new Tokens(1,-1));
    }

    @Test void incompleteDuplicateOrUntrustworthyUsageIsNotPublished() {
        String prefix=TEXT+STOP;
        for (String usage:List.of(USAGE+USAGE,USAGE.replace(":4",":0"),USAGE.replace(":4",":-1"),
                USAGE.replace(":3",":0"),USAGE.replace(":3",":3.5"),USAGE.replace(":3",":\"3\""),
                USAGE.replace(":4",":2147483648"),USAGE.replace(":3",":null"),USAGE.replace("prompt_tokens","other"),
                USAGE+TEXT,USAGE+STOP,USAGE+event(MARKER))) {
            reject(prefix+usage+END,false);
        }
    }

    @Test void malformedJsonAndUnknownModelDoNotDisclosePayloads() {
        for (String event:List.of(MARKER,"{\"choices\":[]} "+MARKER,"[]","null","{\"error\":\""+MARKER+"\"}",
                "{\"model\":\"wrong\",\"choices\":[{\"delta\":{\"content\":\""+MARKER+"\"}}]}",
                "{\"choices\":{}}","{\"choices\":[{},{}]}")) {
            reject(event(event)+STOP+END,true);
        }
    }

    @Test void unsupportedCandidatesAndNonTextDeltasAreRejectedBeforeDelivery() {
        for (String candidate:List.of("{\"index\":1}","{\"index\":-1}","{\"index\":\"x\"}","{\"index\":0.1}",
                "{\"delta\":\"plain string\"}","{\"delta\":{\"role\":\"user\"}}",
                "{\"delta\":{\"content\":[{\"text\":\"not a text delta\"}]}}",
                "{\"delta\":{\"tool_calls\":[]}}","{\"delta\":{\"function_call\":{}}}",
                "{\"delta\":{\"reasoning_content\":\""+MARKER+"\"}}","{\"delta\":{\"reasoning_content\":[1]}}")) {
            reject(event("{\"choices\":["+candidate+"]}")+STOP+END,true);
        }
        for (String reason:List.of("tool_calls","content_filter","unsupported")) {
            String candidate="{\"delta\":{\"content\":\""+MARKER+"\"},\"finish_reason\":\""+reason+"\"}";
            reject(event("{\"choices\":["+candidate+"]}")+END,true);
        }
        String invalidUsage="{\"choices\":[{\"delta\":{\"content\":\""+MARKER+"\"},\"finish_reason\":\"stop\"}],"
                +"\"usage\":{\"prompt_tokens\":-1,\"completion_tokens\":3}}";
        reject(event(invalidUsage)+END,true);
    }

    @Test void malformedUtf8CannotBeSilentlyReplaced() {
        byte[] corrupted=(TEXT+STOP+END).getBytes(StandardCharsets.UTF_8);
        corrupted[TEXT.substring(0,TEXT.indexOf("合成回复")).getBytes(StandardCharsets.UTF_8).length]=(byte)0xff;
        assertThrows(IOException.class,()->stream.read(new ByteArrayInputStream(corrupted),received::add,()->false));
        assertTrue(received.isEmpty());
        assertNull(stream.tokens());
    }

    @Test void lineTotalStreamAndTextLimitsAreIndependent() throws Exception {
        String limit=TEXT.replace("合成回复","字".repeat(4096));
        assertEquals(Finish.STOP,read(limit+STOP+END));
        assertEquals(4096,received.get(0).length());
        reject(TEXT.replace("合成回复","字".repeat(4097))+STOP+END,true);
        reject(limit+TEXT+STOP+END,false);
        reject(":"+"x".repeat(65536)+"\n\n"+STOP+END,true);
        reject((":"+"x".repeat(60000)+"\n\n").repeat(9)+STOP+END,true);
    }

    private static void reject(String input,boolean noText) {
        var stream=new ChatStream(JSON,"fixture");
        var received=new ArrayList<String>();
        var data=new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8));
        var ex=assertThrows(IOException.class,()->stream.read(data,received::add,()->false));
        for (Throwable cause=ex;cause!=null;cause=cause.getCause()) assertFalse(cause.toString().contains(MARKER));
        assertNull(stream.tokens());
        if (noText) assertTrue(received.isEmpty(),"无效事件不能产生正文");
    }
}
