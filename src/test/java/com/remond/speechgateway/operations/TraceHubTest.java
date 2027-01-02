package com.remond.speechgateway.operations;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TraceHubTest {
    @TempDir Path dir;
    private static String response(String method) {
        return "SIP/2.0 200 OK\r\nVia: SIP/2.0/UDP 127.0.0.1;branch=z9hG4bK-secret\r\n"
            +"From: <sip:123456@localhost>;tag=secret\r\nTo: <sip:user@localhost>;tag=other\r\n"
            +"Call-ID: private-id\r\nCSeq: 1 "+method+"\r\nContent-Length: 0\r\n\r\n";
    }
    @Test void failedAttemptsAndRetransmissionsSurviveRestartWithoutRawSip() throws Exception {
        var h=new TraceHub(dir.toString(),new ObjectMapper());
        var a=h.attach("incoming","","udp","s1");
        var b=a.attempt(UUID.randomUUID().toString());
        b.bind("private-id","udp");
        b.text("in",response("CANCEL"));
        b.text("in",response("CANCEL"));
        b.text("in",response("INVITE"));
        a.release(true);
        h.close();
        var h2=new TraceHub(dir.toString(),new ObjectMapper());
        var t=h2.trace(a.rootId());
        assertFalse(t.head().legs().get(1).live());
        assertEquals("CANCEL",t.events().get(2).state());
        assertEquals(2,t.events().get(2).repeat());
        assertEquals("INVITE",t.events().get(3).state());
        String data=Files.readString(dir.resolve("signals.json"));
        assertFalse(data.matches("(?s).*(secret|123456|private-id|localhost).*"));
        h2.close();
    }
    @Test void damagedArchiveIsPreservedAndLiveControlIsAvailable() throws Exception {
        var f=dir.resolve("signals.json");
        Files.writeString(f,"broken");
        var h=new TraceHub(dir.toString(),new ObjectMapper());
        var a=h.attach("call","","ws","session");
        assertEquals(true,h.health().get("writeError"));
        assertEquals("A",a.name());
        assertFalse(h.heads().isEmpty());
        h.close();
        assertEquals("broken",Files.readString(f));
    }
    @Test void bounded() throws Exception {
        var h=new TraceHub(dir.toString(),new ObjectMapper());
        var a=h.attach("incoming","","udp","s1");
        for(int i=0;i<300;i++) a.event("media","frame","",Map.of());
        assertEquals(45,h.trace(a.rootId()).head().lost());
        h.close();
    }
}
