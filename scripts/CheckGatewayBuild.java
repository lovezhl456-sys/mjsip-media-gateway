import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.jar.JarFile;
import java.util.zip.ZipInputStream;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathFactory;

/** 只读检查本地依赖或打包结果，不执行 JAR，不读取数据库配置。 */
class CheckGatewayBuild {
    private static final String JAVA = "com/remond/speechgateway/";
    private static final String MEDIA = "org/restcomm/media/core/";
    private static final String LIB = "BOOT-INF/lib/";
    private static final String CLASSES = "BOOT-INF/classes/";
    private static final String MODEL = JAVA + "llm/";
    private static final String ATD = CLASSES + JAVA + "provider/atd/";

    private record Artifact(String group, String name, String version, String entry, String... symbols) {
        void checkRepository(List<Path> repositories) throws IOException {
            String base = group + "/" + name + "/" + version + "/" + name + "-" + version;
            for (Path repo : repositories) {
                if (!Files.isRegularFile(repo.resolve(base + ".pom"))) continue;
                if (entry == null) return;
                Path file = repo.resolve(base + ".jar");
                if (Files.isRegularFile(file)) {
                    checkClass(Files.readAllBytes(file));
                    return;
                }
            }
            throw new IOException("本地仓缺少 " + name + ":" + version + " 的 POM 或 JAR");
        }

        void checkClass(byte[] bytes) throws IOException {
            try (var jar = new ZipInputStream(new ByteArrayInputStream(bytes))) {
                for (var item = jar.getNextEntry(); item != null; item = jar.getNextEntry()) {
                    if (!item.getName().equals(entry + ".class")) continue;
                    // 同一个 SNAPSHOT 坐标可能指向未打补丁的 JAR。检查类文件中的关键接口名。
                    String data = new String(jar.readAllBytes(), StandardCharsets.ISO_8859_1);
                    for (String symbol : symbols)
                        require(data.contains(symbol), name + " 缺少接口标记 " + symbol);
                    return;
                }
            }
            throw new IOException(name + " 缺少类 " + entry);
        }
    }

    private static String property(String file, String expression) throws Exception {
        var factory = DocumentBuilderFactory.newDefaultInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        var pom = factory.newDocumentBuilder().parse(Path.of(file).toFile());
        String value = XPathFactory.newInstance().newXPath().evaluate("/project/" + expression, pom).strip();
        require(!value.isEmpty(), file + " 缺少版本 " + expression);
        return value;
    }

    private static void require(boolean ok, String problem) throws IOException {
        if (!ok) throw new IOException(problem);
    }

    private static byte[] library(JarFile gateway, String artifact, String version) throws IOException {
        String prefix = LIB + artifact + "-";
        var entries = gateway.stream().filter(e -> e.getName().startsWith(prefix)
                && e.getName().endsWith(".jar") && Character.isDigit(e.getName().charAt(prefix.length()))).toList();
        require(entries.size() == 1, "网关必须且只能携带一份 " + artifact);
        var item = entries.get(0);
        require(version == null || item.getName().equals(prefix + version + ".jar"), "依赖版本不符 " + item.getName());
        try (var input = gateway.getInputStream(item)) { return input.readAllBytes(); }
    }

    // 只约束自有代码。Spring Boot 加载器和上游依赖可保留较低的字节码版本。
    private static void verifyJava21(JarFile jar, String prefix) throws IOException {
        for (var entry : jar.stream().filter(e -> e.getName().startsWith(prefix)
                && e.getName().endsWith(".class")).toList()) {
            try (var input = new DataInputStream(jar.getInputStream(entry))) {
                require(input.readInt() == 0xcafebabe && input.readUnsignedShort() == 0
                        && input.readUnsignedShort() == 65, "预期 Java 21 正式版字节码 " + entry.getName());
            }
        }
    }

    public static void main(String[] args) throws Exception {
        String version = property("pom.xml", "version");
        String sip = property("src/pom.xml", "properties/mjsip.version");
        String core = property("src/pom.xml", "properties/media-core.version");
        String trace = property("src/pom.xml", "dependencies/dependency[artifactId='voice-trace-sdk']/version");
        var local = List.of(
                new Artifact("org/mjsip", "mjsip-parent", sip, null),
                new Artifact("org/mjsip", "mjsip-sip", sip, "org/mjsip/sip/provider/SipProvider"),
                new Artifact("org/restcomm/media", "media-parent", "8.0.0-32", null),
                new Artifact("org/restcomm/media", "media-core", core, null),
                new Artifact(MEDIA + "codec", "media-core-codec-g711", core, MEDIA + "codec/g711/alaw/Decoder"),
                new Artifact("org/restcomm/media/core", "media-core-scheduler", core,
                        MEDIA + "scheduler/PriorityQueueScheduler$Run$Lane", "mediaDeadline"),
                new Artifact("org/restcomm/media/core", "media-core-rtp", core, MEDIA + "rtp/RtpChannel",
                        "setAudioEngine", "setG711Overflow", "discardQueuedG711", "pollIdleG711", "setPlaybackGeneration", "hasPendingAudio"),
                new Artifact("org/restcomm/media/core", "media-core-rtp", core, MEDIA + "rtp/channels/MediaChannel", "connectedTo"),
                new Artifact("org/restcomm/media/core", "media-core-network", core, MEDIA + "network/deprecated/channel/MultiplexedChannel", "receiveOne"),
                new Artifact("org/restcomm/media/core", "media-core-spi", core, MEDIA + "spi/memory/Frame",
                        "getTransmitCallback", "setPlaybackGeneration", "getAudioContext", "setAudioContext"),
                new Artifact("org/restcomm/media/core", "media-core-network", core, MEDIA + "network/deprecated/UdpManager$PollObserver"),
                new Artifact("com/remond", "voice-trace-sdk", trace, "com/remond/voice/trace/VoiceTrace"));
        if (args.length > 0 && args[0].equals("--dependencies")) {
            var repos = Arrays.stream(args).skip(1).map(Path::of).toList();
            if (repos.isEmpty()) repos = List.of(Path.of(System.getenv().getOrDefault("MAVEN_REPO_LOCAL", ".m2/repository")));
            for (Artifact dependency : local) dependency.checkRepository(repos);
            System.out.println("已核对 MjSIP、Media Core 与 Voice Trace SDK 的关键依赖和补丁接口。");
            return;
        }
        require(args.length == 0, "用法 java scripts/CheckGatewayBuild.java [--dependencies [本地仓目录 ...]]");
        Path voice = Path.of("components/voice-test-ws/target/voice-test-ws-" + version + ".jar");
        Path model = Path.of("components/llm/target/voice-llm-" + version + ".jar");
        Path executable = Path.of("target/mjsip-media-gateway-" + version + ".jar");
        try (var gateway = new JarFile(executable.toFile()); var component = new JarFile(model.toFile());
                var dial = new JarFile(voice.toFile())) {
            verifyJava21(gateway, CLASSES + JAVA);
            verifyJava21(component, MODEL);
            verifyJava21(dial, "com/remond/voicetest/");
            for (String name : List.of("VoiceDialog", "VoiceWriter", "MediaOffer", "RtpStream"))
                require(dial.getEntry("com/remond/voicetest/" + name + ".class") != null, "拨测组件缺少 " + name);
            require(gateway.getEntry(CLASSES + JAVA + "voicetest/VoiceTestSocket.class") != null
                    && gateway.getEntry(CLASSES + JAVA + "media/WsRtpMediaSession.class") != null,
                    "网关缺少拨测适配器");
            require(Arrays.equals(Files.readAllBytes(voice), library(gateway,"voice-test-ws",version)),
                    "网关中的拨测组件与本次构建结果不一致");
            var manifest = gateway.getManifest().getMainAttributes();
            require("org.springframework.boot.loader.launch.JarLauncher".equals(manifest.getValue("Main-Class"))
                    && "com.remond.speechgateway.SpeechGatewayApplication".equals(manifest.getValue("Start-Class")),
                    "网关入口不匹配");
            require(gateway.getEntry(CLASSES + JAVA + "SpeechGatewayApplication.class") != null, "缺少应用主类");
            for (String name : List.of("AtdSpeechCall", "AtdComponents", "LegacySpeechChannel", "control/JavaSpeechController",
                    "control/DetectorEvents", "inference/LoopbackInference", "store/MysqlVoiceStore"))
                require(gateway.getEntry(ATD + name + ".class") != null, "网关缺少 " + name);
            for (String name : List.of("media/engine/G711Framer","media/engine/PlayoutClock","media/dsp/EchoAligner",
                    "media/webrtc/IcePolicy","operations/RtcProbe","provider/atd/audio/VoiceFusion","sip/SipMediaRefresh"))
                require(gateway.getEntry(CLASSES + JAVA + name + ".class")!=null,"缺少音频组件 "+name);
            for (String name : List.of("playbook/CallFlow", "playbook/PlaybookCompiler", "web/PlaybookController",
                    "playbook/runtime/LivePlaybook", "playbook/store/PlaybookCatalog"))
                require(gateway.getEntry(CLASSES + JAVA + name + ".class") != null, "缺少剧本组件 " + name);
            for (String name : List.of("media/engine/PacketEngine", "media/dsp/NativeCodec", "media/dsp/AcousticProcessor",
                    "media/signal/StreamingResampler", "config/MediaPolicy"))
                require(gateway.getEntry(CLASSES + JAVA + name + ".class") != null, "缺少媒体组件 " + name);
            var natives = gateway.stream().filter(e -> e.getName().startsWith(CLASSES + "native-media/")
                    && !e.isDirectory()).toList();
            if (!natives.isEmpty()) {
                String file = CLASSES + "native-media/" + System.mapLibraryName("mjsip_media");
                var lib = gateway.getEntry(file);
                var signature = gateway.getEntry(file + ".sha256");
                require(natives.size() == 2 && lib != null && signature != null, "媒体扩展平台或清单错误");
                try (var data = gateway.getInputStream(lib); var sum = gateway.getInputStream(signature)) {
                    byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(data.readAllBytes());
                    require(java.util.HexFormat.of().formatHex(digest).equals(
                            new String(sum.readAllBytes(), StandardCharsets.US_ASCII).strip()), "媒体扩展摘要错误");
                }
            }
            for (String sample : List.of("service", "orders"))
                require(gateway.getEntry(CLASSES + "playbooks/" + sample + ".yaml") != null, "缺少剧本样例 " + sample);
            library(gateway, "snakeyaml", null);
            require(component.getEntry(MODEL + "LanguageModel.class") != null
                    && component.getEntry(MODEL + "chat/ChatCompletionsModel.class") != null,
                    "独立文字组件缺少接口或实现");
            require(component.stream().noneMatch(e -> e.getName().endsWith(".class") && !e.getName().startsWith(MODEL)),
                    "文字组件混入其他模块");
            require(gateway.stream().noneMatch(e -> e.getName().startsWith(CLASSES + MODEL)
                    || e.getName().startsWith(LIB + "sqlite-jdbc-")), "网关内存在重复文字类或 SQLite 驱动");
            require(Arrays.equals(Files.readAllBytes(model), library(gateway, "voice-llm", version)),
                    "网关中的文字组件与本次构建结果不一致");
            for (Artifact dependency : local)
                if (dependency.entry != null) dependency.checkClass(library(gateway, dependency.name, dependency.version));
            new Artifact("com/mysql", "mysql-connector-j", null, "com/mysql/cj/jdbc/Driver")
                    .checkClass(library(gateway, "mysql-connector-j", null));
            library(gateway, "httpclient", property("pom.xml", "properties/httpclient.version"));
            library(gateway, "jackson-databind", null);
        }
        System.out.println("文字和拨测组件均与网关一致，已核对 Java 21 字节码、ATD、兼容入口、MySQL 驱动和媒体依赖。");
    }
}
