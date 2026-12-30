package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.media.PcmPacket;
import com.remond.speechgateway.provider.SpeechBackend;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/** 独立的编排入口，正常 SIP 启动不会监听评测端口。版本由启动参数决定，客户端不能更改策略。 */
public final class AtdEvaluation {
    private static final String PROTOCOL = "voice-eval/1";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public static void main(String[] args) throws IOException {
        if (args.length!=2 || !("prefetch".equals(args[1]) || "final".equals(args[1])))
            throw new IllegalArgumentException("参数为回环 TCP 端口和 prefetch 或 final");
        int port = Integer.parseInt(args[0]);
        if (port<1024 || port>65535) throw new IllegalArgumentException("端口不正确");
        boolean pref = "prefetch".equals(args[1]);
        String version = "eval-gpt".equals(System.getenv("MJSIP_ATD_GATEWAY_MODE")) ?
                "mjsip-atd-gpt-r3" : "mjsip-atd-v8-"+args[1]+(MandarinTurnPolicy.ENABLED ? "-zh2" : "");
        try (var server = new ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))) {
            System.out.println("ready " + version+" port="+port);
            while (!Thread.currentThread().isInterrupted()) {
                try (var s = server.accept()) {
                    s.setSoTimeout(5000);
                    s.setTcpNoDelay(true);
                    serve(s, version, pref);
                } catch (IOException | RuntimeException e) {
                    System.err.println("evaluation connection closed: "+e.getClass().getSimpleName());
                }
            }
        }
    }

    private static JsonNode read(BufferedInputStream input) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int n=0;n<131072;n++) {
            int c = input.read();
            if (c==-1) return null;
            if (c=='\n') return JSON.readTree(line.toByteArray());
            line.write(c);
        }
        throw new IOException("frame too long");
    }

    private static void serve(Socket s, String version, boolean pref) throws IOException {
        var input = new BufferedInputStream(s.getInputStream());
        var output = new Media(s, version);
        JsonNode open = read(input);
        if (open==null) return;
        if ("probe".equals(open.path("type").asText())) {
            output.send(Map.of("type","available","protocol",PROTOCOL,"version",version));
            return;
        }
        if (!"open".equals(open.path("type").asText()) || !version.equals(open.path("version").asText())
                || !PROTOCOL.equals(open.path("protocol").asText()) || !"agent".equals(open.path("role_name").asText())
                || open.path("rate").asInt()!=24000 || !open.path("usd_limit").isNumber()) {
            output.failed("invalid_open");
            return;
        }
        output.binding = open.path("model_pin").asText("");
        if (!output.binding.matches("[a-f0-9]{64}")) {
            output.failed("missing_authorization");
            return;
        }
        var base = AtdOptions.local(open.path("instruction").asText(""));
        // 评测子进程使用工作台签发的模型授权与临时额度，不能自动借用电话账户。
        AtdOptions conf;
        if (base.javaControl()) {
            if (!evaluationEnabled(System.getenv(),output.binding,open.path("usd_limit").decimalValue())
                    || !version.equals("mjsip-atd-gpt-r3") || !base.voiceGateway() || !pref) {
                output.failed("unsupported_control");
                return;
            }
            // 入站许可只在本机启动器和本进程之间使用，不能进入指令或下游协议。
            output.binding="";
            conf=base;
        } else {
            if (version.equals("mjsip-atd-gpt-r3")) { output.failed("unsupported_control"); return; }
            conf=new AtdOptions(base.atdPort(),base.speechPort(),pref,base.instruction(),
                    Math.min(base.limit(), open.path("usd_limit").asDouble()));
        }
        try (var call = new AtdSpeechCall(conf, HTTP, JSON, output, output)) {
            readUplink(input,call::enqueueInput);
        }
    }

    static boolean evaluationEnabled(Map<String,String> env,String ticket,java.math.BigDecimal limit) {
        return "eval-gpt".equals(env.get("MJSIP_ATD_GATEWAY_MODE"))
                && "mjsip_eval_gpt".equals(env.get("MJSIP_ATD_DB_PROFILE"))
                && "openai".equals(env.get("MJSIP_ATD_GATEWAY_PROVIDER"))
                && "8790".equals(env.get("MJSIP_ATD_GATEWAY_PORT"))
                && ticket!=null && ticket.matches("[0-9a-f]{64}") && ticket.equals(env.get("MJSIP_ATD_EVAL_PIN"))
                && limit!=null && limit.compareTo(new java.math.BigDecimal("0.05"))==0;
    }

    /** 上行即使在下行切代时也保持连续。仍严格限制帧长、顺序、会话和积压。 */
    static void readUplink(BufferedInputStream input, Predicate<PcmPacket> offer) throws IOException {
        for (long index=0;index<30_000;index++) {
            JsonNode data = read(input);
            if (data==null || "close".equals(data.path("type").asText()) || "stop".equals(data.path("type").asText())) return;
            if (!"input.audio".equals(data.path("type").asText()) || !data.path("index").isIntegralNumber()
                    || !data.path("index").canConvertToLong() || data.path("index").longValue()!=index)
                throw new IOException("input sequence");
            byte[] f = Base64.getDecoder().decode(data.path("pcm").asText());
            if (f.length!=960) throw new IOException("input size");
            if (!offer.test(new PcmPacket(f,24000,System.nanoTime()))) throw new IOException("uplink rejected");
        }
    }

    private static final class Media implements SpeechBackend.Output, AtdSpeechCall.Monitor {
        private final Socket socket;
        private final String version;
        private final AtomicLong generation = new AtomicLong(1);
        private long response;
        private String binding;
        @Override public String binding() { return binding; }

        Media(Socket socket,String version) { this.socket=socket; this.version=version; }
        private void send(Map<String,?> row) {
            if (socket.isClosed()) return;
            try {
                var out = socket.getOutputStream();
                out.write(JSON.writeValueAsBytes(row));
                out.write('\n');
            } catch (IOException e) { dispose(); }
        }

        private void dispose() {
            try { socket.close(); } catch (IOException ignored) {}
        }

        @Override public void ready() {
            send(Map.of("type","ready","protocol",PROTOCOL,"version",version));
        }

        @Override public void timing(boolean asr, long id, long through, long at, Map<String,Long> fields) {
            send(Map.of("type","timing","name",asr?"recognition":"synthesis",
                    "through",through,"at_ms",at,"owner",id,"values",fields));
        }

        @Override public void trace(String name, long position, long now, long owner) {
            send(Map.of("type","trace","name",name,"through",position,"at_ms",now,"owner",owner));
        }

        @Override public void event(String kind,long id,String text) {
            response = id;
            send(Map.of("type",kind,"id","r"+id,"text",text));
        }

        @Override public void cost(JsonNode u) {
            var packet = new LinkedHashMap<String,Object>(Map.of("type","usage","usd",u.path("usd").asDouble(),"confirmed",u.path("confirmed").asBoolean(),
                    "owner",u.path("id").asLong(),"draft",u.path("draft").asBoolean(),
                    "input",u.path("input").asInt(),"output",u.path("output").asInt(),
                    "cache",u.path("cache").asInt(),"first_ms",u.path("first_ms").asInt(-1)));
            for (String key:new String[]{"queued_ms","connected_ms","sent_ms"})
                if (u.path(key).isIntegralNumber()) packet.put(key,u.path(key).asInt());
            if (u.path("unsent").asBoolean()) packet.put("unsent",true);
            send(packet);
        }

        @Override public void resource(double physicalGiB) {
            send(Map.of("type","resource","physical_gib",physicalGiB));
        }

        @Override public void failed(String reason) {
            send(Map.of("type","error","reason",reason));
            dispose();
        }

        @Override public void play(long g,byte[] samples,int rate) { throw new UnsupportedOperationException(); }

        @Override public boolean offerModelAudio(long g, byte[] samples,int rate,Runnable sent) {
            if (g!=generation.get() || rate!=24000 || socket.isClosed()) return false;
            send(Map.of("type","audio.delta","id","r"+response,"pcm",Base64.getEncoder().encodeToString(samples)));
            if (socket.isClosed()) return false;
            sent.run();
            return true;
        }

        @Override public void transcript(long g,String text) { /* 本机评测只记录转写修订时刻。 */ }
        @Override public long interrupt(String reason) { return generation.incrementAndGet(); }
        @Override public long interruptIfCurrent(long g,String reason) {
            return generation.compareAndSet(g,g+1) ? g+1 : 0;
        }
    }
}
