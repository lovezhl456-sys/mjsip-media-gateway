package com.remond.speechgateway.diagnostics;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class CheckCaptureTest {
    @TempDir Path directory;

    @Test void verifiedCheckOnlyAndNeverReplaceAnswerByCue() throws Exception{
        ObjectMapper json=new ObjectMapper();
        var c=new CheckCapture(json,directory);
        var id=UUID.randomUUID().toString();
        var wav=directory.resolve(id+".wav");
        var meta=directory.resolve(id+".json");
        var audio=new byte[32*1000+44];
        Files.write(wav,audio);
        String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(audio));
        Files.write(meta,json.writeValueAsBytes(Map.of("id",id,"audioSha256",digest,"startAt",50,"endAt",300,
                "receivedAt",620,"receivedEndAt",990,"durationMs",1000,"rtpGap",0,"rtpPackets",47,"heardText","收到")));
        var daily=Map.<String,Object>of("id",id,"source","daily","status","closed");
        assertSame(daily,c.attach(daily));
        assertArrayEquals(audio,c.recording(id).orElseThrow());
        assertTrue(c.recording("../"+id).isEmpty());
        var voice=Map.of("at",590,"kind","first_sent");
        var row=Map.<String,Object>of("id",id,"source","check","status","closed","events",List.of(voice));
        assertEquals(620,((Map<?,?>)c.attach(row).get("capture")).get("replyAt"));
        var cue=Map.<String,Object>of("id",id,"source","check","status","closed","events",
                List.of(Map.of("at",550,"kind","ack_sent"),voice));
        var evidence=(Map<?,?>)c.attach(cue).get("capture");
        assertEquals(620,evidence.get("ackAt"));assertFalse(evidence.containsKey("replyAt"));
        audio[80]=3;Files.write(wav,audio);assertTrue(c.recording(id).isEmpty());
        var target=Files.move(meta,directory.resolve("other.json"));
        Files.createSymbolicLink(meta,target);
        assertSame(row,c.attach(row));
        assertTrue(c.recording(id).isEmpty());
    }
}
