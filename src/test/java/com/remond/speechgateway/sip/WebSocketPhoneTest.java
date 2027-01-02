package com.remond.speechgateway.sip;

import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.routing.SipRoutingProperties;
import com.remond.speechgateway.domain.TranslationLanguages;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.openai.SpeechSettings;
import com.remond.speechgateway.service.SessionManager;
import com.remond.speechgateway.service.SpeechPipeline;
import com.remond.speechgateway.voicetest.VoiceTestSocket;
import com.remond.voicetest.RtpStream;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(classes=WebSocketPhoneTest.App.class, webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties={"gateway.voice-test.enabled=true","management.endpoint.health.group.readiness.include=readinessState"})
class WebSocketPhoneTest {
    @Configuration(proxyBeanMethods=false)
    @EnableAutoConfiguration
    @EnableWebSocket
    @Import({VoiceTestSocket.class, TelephoneSeat.class, SipUdpServer.class})
    static class App {
        @Bean GatewayProperties gateway() {
            return new GatewayProperties(new GatewayProperties.Sip("127.0.0.1",0,"127.0.0.1"),null,null);
        }
        @Bean SipRoutingProperties routing() {
            return new SipRoutingProperties(Map.of("9989",new SipRoutingProperties.Route(
                    SpeechSettings.Mode.ATD_CASCADE,null,16000,false,2),
                    "9988",new SipRoutingProperties.Route(SpeechSettings.Mode.ATD_CASCADE,null,16000,false,2,false,true)),
                    Map.of());
        }
        @Bean Keys keys() { return new Keys(new LinkedBlockingQueue<>()); }
        @Bean SessionManager manager(GatewayProperties props, Keys keys) {
            var pipeline = new SpeechPipeline(List.of(), List.of(), List.of()) {
                @Override public SpeechBackend openBackend(String id, int rate, TranslationLanguages languages,
                        String number, SpeechBackend.Output out) {
                    return new SpeechBackend() {
                        @Override public boolean usesTelephonePcm() { return true; }
                        @Override public void accept(long gen, PcmPacket packet) {
                            out.offerModelAudio(gen, packet.pcm16le(), 8000, null);
                        }
                        @Override public void dtmf(String digit) { keys.received().add(digit); }
                        @Override public void interrupt(long gen) {}
                        @Override public void close() {}
                    };
                }
            };
            return new SessionManager(spec -> { throw new AssertionError("WS cannot open UDP media"); },
                    pipeline, props, new SimpleMeterRegistry());
        }
    }

    record Keys(LinkedBlockingQueue<String> received) {}
    @Autowired Keys keys;
    @LocalServerPort int port;
    @Autowired SipUdpServer udp;
    @Autowired SessionManager sessions;
    private static final String ORIGIN = "http://127.0.0.1:8080";
    private static final String SDP="v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=test\r\nc=IN IP4 127.0.0.1\r\n"
            + "t=0 0\r\nm=audio 9 X-VOICE-WS/RTP/AVP 0\r\na=sendrecv\r\na=ptime:20\r\n";

    private final class Client implements WebSocket.Listener, AutoCloseable {
        final LinkedBlockingQueue<String> texts = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<byte[]> audio = new LinkedBlockingQueue<>();
        final String id = UUID.randomUUID().toString();
        final WebSocket ws;
        String tag = "", number = "9989";
        Client(HttpClient http) { this(http,ORIGIN); }
        Client(HttpClient http,String origin) {
            ws = http.newWebSocketBuilder().header("Origin",origin).subprotocols("voice-test.v1")
                    .connectTimeout(Duration.ofSeconds(3))
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/v1/voice-test/ws"),this).join();
        }
        void send(String method,String body) {
            String text = method + " sip:9989@voice.invalid SIP/2.0\r\n"
                    + "Via: SIP/2.0/WS client.invalid;branch=z9hG4bK-" + id + method
                    + "\r\nFrom: <sip:browser@voice.invalid>;tag=a\r\nTo: <sip:9989@voice.invalid>" + tag
                    + "\r\nCall-ID: " + id + "\r\nCSeq: " + (method.equals("BYE") ? "2 " : "1 ") + method
                    + "\r\nMax-Forwards: 1\r\n" + (body.isEmpty() ? "" : "Content-Type: application/sdp\r\n")
                    + "Content-Length: " + body.length() + "\r\n\r\n" + body;
            ws.sendText(text.replace("sip:9989@", "sip:" + number + "@"),true).join();
        }
        String await(int code) throws Exception {
            String text = texts.poll(4,TimeUnit.SECONDS);
            assertNotNull(text,"missing SIP " + code);
            assertTrue(text.startsWith("SIP/2.0 "+code),text);
            return text;
        }
        void dial(String sdp) throws Exception {
            send("INVITE",sdp);
            await(100);
            var m = Pattern.compile("To: [^\\r]+(;tag=[a-z0-9-]+)").matcher(await(200));
            assertTrue(m.find());
            tag = m.group(1);
            send("ACK","");
        }
        @Override public CompletionStage<?> onText(WebSocket s, CharSequence data, boolean last) {
            texts.add(data.toString());
            s.request(1);
            return null;
        }
        @Override public CompletionStage<?> onBinary(WebSocket s, ByteBuffer data, boolean last) {
            byte[] packet = new byte[data.remaining()];
            data.get(packet);
            audio.add(packet);
            s.request(1);
            return null;
        }
        @Override public void close() { ws.abort(); }
    }

    @Test void playbookUsesSharedSeatAndDeliversEachBrowserKeyOnce() throws Exception {
        try (var http = HttpClient.newHttpClient(); var client = new Client(http); var other = new Client(http)) {
            client.number = "9988";
            client.dial(SDP);
            other.send("INVITE", SDP);
            other.await(100);
            other.await(486);
            assertUdpBusy();
            for (int sequence : List.of(1, 1, 2, 3)) {
                String digit = sequence == 3 ? "#" : "0";
                client.ws.sendText("{\"type\":\"keypad\",\"seq\":" + sequence + ",\"digit\":\"" + digit + "\"}", true).join();
            }
            for (String expected : List.of("0", "0", "#"))
                assertEquals(expected, keys.received().poll(1, TimeUnit.SECONDS));
            assertTrue(keys.received().isEmpty());
            client.send("BYE", "");
            client.await(200);
        }
        awaitIdle();
    }

    @Test void simultaneousWsUdpAndRecovery() throws Exception {
        int free = sessions.availableMediaSlots();
        try (var http = HttpClient.newHttpClient()) {
            try (var first = new Client(http); var other = new Client(http)) {
                first.dial(SDP);
                assertEquals(free,sessions.availableMediaSlots());
                other.send("INVITE",SDP);
                other.await(100);
                other.await(486);
                assertUdpBusy();
                echo(first,0);
                first.send("BYE","");
                first.await(200);
            }
            awaitIdle();
            try (var again = new Client(http)) {
                again.dial(SDP.replace("AVP 0", "AVP 8"));
                echo(again,8);
            }
            awaitIdle();
            assertEquals(free,sessions.availableMediaSlots());
        }
    }

    @Autowired TelephoneSeat seat;
    private void awaitIdle() throws Exception {
        Object ticket = new Object();
        for (int i=0; i<200; i++) {
            if (seat.claim(ticket,"127.0.0.1:10000","") == 0) {
                seat.release(ticket);
                return;
            }
            Thread.sleep(10);
        }
        fail("WS seat leaked");
    }

    private void echo(Client call,int type) throws Exception {
        var tx = new RtpStream(type);
        var rx = new RtpStream(type);
        byte[] wave = new byte[160];
        Arrays.fill(wave,(byte)(type==0 ? 0x24 : 0x25));
        call.ws.sendBinary(ByteBuffer.wrap(tx.packet(wave,1)),true).join();
        for(int i=0;i<50;i++) {
            byte[] packet = call.audio.poll(1,TimeUnit.SECONDS);
            assertNotNull(packet);
            if (Arrays.equals(wave,rx.accept(ByteBuffer.wrap(packet)))) return;
        }
        fail("no audio echo");
    }

    private void assertUdpBusy() throws Exception {
        try(var client = new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))) {
            client.setSoTimeout(1500);
            String body = SDP.replace("9 X-VOICE-WS/RTP","18002 RTP");
            String host = "127.0.0.1:" + client.getLocalPort();
            String text = "INVITE sip:9989@127.0.0.1 SIP/2.0\r\nVia: SIP/2.0/UDP " + host
                    + ";branch=z9hG4bK-udp\r\nFrom: <sip:test@" + host + ">;tag=udp\r\n"
                    + "To: <sip:9989@127.0.0.1>\r\nCall-ID: " + UUID.randomUUID()
                    + "\r\nCSeq: 1 INVITE\r\nContact: <sip:test@" + host + ">\r\nMax-Forwards: 70\r\n"
                    + "Content-Type: application/sdp\r\nContent-Length: " + body.length() + "\r\n\r\n" + body;
            byte[] data = text.getBytes(StandardCharsets.US_ASCII);
            client.send(new DatagramPacket(data,data.length,InetAddress.getByName("127.0.0.1"),udp.boundPort()));
            var response = new DatagramPacket(new byte[4096],4096);
            for (int i=0;i<4;i++) {
                client.receive(response);
                String sip = new String(response.getData(),0,response.getLength(),StandardCharsets.US_ASCII);
                if (!sip.startsWith("SIP/2.0 100")) { assertTrue(sip.startsWith("SIP/2.0 486"),sip); return; }
            }
            fail("missing UDP refusal");
        }
    }

    @Test void malformedAudioClosesAndReleasesBeforeRedial() throws Exception {
        try (var http = HttpClient.newHttpClient(); var client = new Client(http)) {
            client.dial(SDP);
            // 只有 G.711 负载、没有 RTP 头，必须拒绝。
            client.ws.sendBinary(ByteBuffer.allocate(160),true).join();
            for (int i=0; i<100 && !client.ws.isInputClosed(); i++) Thread.sleep(20);
            assertTrue(client.ws.isInputClosed());
            awaitIdle();
        }
    }

    @Test void silenceOnTheWireIsDifferentFromMissingPackets() throws Exception {
        try (var http = HttpClient.newHttpClient(); var client = new Client(http)) {
            client.dial(SDP);
            String bye = client.texts.poll(4,TimeUnit.SECONDS);
            assertNotNull(bye);
            assertTrue(bye.startsWith("BYE sip:browser@voice.invalid SIP/2.0"));
            awaitIdle();
        }
    }

    @Test void untrustedOriginIsRejectedDuringUpgrade() {
        try(var http = HttpClient.newHttpClient()) {
            var error = assertThrows(java.util.concurrent.CompletionException.class,
                    () -> new Client(http,"https://example.org"));
            var cause = assertInstanceOf(java.net.http.WebSocketHandshakeException.class,error.getCause());
            assertEquals(403,cause.getResponse().statusCode());
        }
    }
}
