package com.remond.voicetest;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class VoiceDialogTest implements VoiceDialog.Host {
    static final String SDP = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=test\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\n"
            + "m=audio 9 X-VOICE-WS/RTP/AVP 0 8\r\na=ptime:20\r\na=sendrecv\r\n";
    final List<String> sent = new ArrayList<>();
    final VoiceDialog dialog = new VoiceDialog(this);
    int requests, answered, releases;
    MediaOffer offer;
    @Override public int prepare(String number, String callId, MediaOffer media) {
        requests++;
        offer = media;
        return number.equals("9989") ? 0 : 404;
    }
    @Override public void send(String message) { sent.add(message); }
    @Override public void answered() { answered++; }
    @Override public void release(String reason) { releases++; }

    private String request(String name, String tag) {
        String body = name.equals("INVITE") ? SDP : "";
        return name + " sip:9989@voice.invalid SIP/2.0\r\nVia: SIP/2.0/WS client.invalid;branch=z9hG4bKtest\r\n"
                + "From: <sip:browser@voice.invalid>;tag=caller\r\nTo: <sip:9989@voice.invalid>" + tag
                + "\r\nCall-ID: same@voice.invalid\r\nCSeq: " + (name.equals("BYE") ? 2 : 1) + " " + name
                + "\r\nMax-Forwards: 1\r\n" + (body.isEmpty() ? "" : "Content-Type: application/sdp\r\n")
                + "Content-Length: " + body.length() + "\r\n\r\n" + body;
    }
    private String tag() {
        var match = Pattern.compile("To: [^\\r]+(;tag=[a-z0-9-]+)").matcher(sent.getLast());
        assertTrue(match.find(), sent.getLast());
        return match.group(1);
    }
    private void assertStatus(int code) {
        assertTrue(sent.getLast().startsWith("SIP/2.0 " + code), sent.getLast());
    }

    @Test void oneSessionIncludingRetransmitsAndForeignMessages() {
        String invite = request("INVITE", "");
        dialog.receive(invite);
        assertStatus(100);
        dialog.receive(invite);
        assertEquals(1, requests);
        dialog.ready(offer.answer(), "test");
        String response = sent.getLast();
        assertTrue(response.contains("X-Voice-Journal: test"));
        dialog.receive(invite);
        assertEquals(response, sent.getLast());
        assertEquals(0, MediaOffer.parse(response.split("\r\n\r\n")[1]).payloadType());
        var to = tag();
        dialog.receive(request("ACK", ";tag=wrong"));
        assertEquals(0, answered);
        dialog.receive(request("ACK", to));
        dialog.receive(request("ACK", to));
        assertEquals(1, answered);
        dialog.receive(request("BYE", ";tag=wrong"));
        assertStatus(481);
        assertEquals(0, releases);
        dialog.receive(request("BYE", to));
        dialog.receive(request("BYE", to));
        assertStatus(200);
        dialog.end("closed");
        assertEquals(1, releases);
    }

    @Test void cancelDuringSetupCannotResurrectOnLateCompletion() {
        dialog.receive(request("INVITE", ""));
        dialog.receive(request("CANCEL", "").replace("Ktest", "Kother"));
        assertStatus(481);
        dialog.receive(request("CANCEL", ""));
        assertTrue(sent.get(2).contains("200 OK"));
        assertStatus(487);
        dialog.ready(offer.answer(), "");
        dialog.receive(request("ACK", tag()));
        assertEquals(0, answered);
        assertEquals(1, releases);
    }

    @Test void cancelAfterSuccessStillNeedsBye() {
        dialog.receive(request("INVITE", ""));
        dialog.ready(offer.answer(), "");
        String tag = tag();
        dialog.receive(request("CANCEL", ""));
        assertStatus(200);
        assertEquals(0, releases);
        dialog.receive(request("ACK", tag));
        dialog.receive(request("BYE", tag));
        assertEquals(1, releases);
    }

    @Test void backendByeHasIndependentTransaction() {
        dialog.receive(request("INVITE", ""));
        dialog.ready(offer.answer(), "");
        dialog.receive(request("ACK", tag()));
        dialog.hangup("timeout");
        String bye = sent.getLast();
        assertTrue(bye.startsWith("BYE sip:browser@voice.invalid"));
        assertEquals(1, releases);
        dialog.receive(bye.replace("BYE sip:browser@voice.invalid SIP/2.0", "SIP/2.0 200 OK"));
        assertEquals(VoiceDialog.State.ENDED, dialog.state());
    }

    @Test void narrowSdpAndNoRelay() {
        assertEquals(8, MediaOffer.parse(SDP.replace("AVP 0 8", "AVP 8")).payloadType());
        for (String bad : List.of(SDP.replace("9 X-", "0 X-"), SDP.replace("0 8", "96"), SDP + "a=rtcp-mux\r\n",
                SDP.replace("127.0.0.1", "198.51.100.1"), SDP.replace("20", "30"))) {
            assertThrows(IllegalArgumentException.class, () -> MediaOffer.parse(bad));
        }
        String i = request("INVITE", "");
        for (String bad : List.of(i + i, i.replace("voice.invalid", "example.com"), i.replace("1 INVITE", "1 BYE"),
                i.replace("Call-ID:", "Call-ID: again\r\nCall-ID:"))) {
            assertThrows(IllegalArgumentException.class, () -> dialog.receive(bad));
        }
        dialog.receive(i.replace("ptime:20", "ptime:40"));
        assertStatus(488);
        assertEquals(0, requests);
    }

    @Test void unknownRouteDoesNotAnswer() {
        dialog.receive(request("INVITE", "").replace("9989","9999"));
        assertStatus(404);
        assertEquals(0, answered);
    }
}
