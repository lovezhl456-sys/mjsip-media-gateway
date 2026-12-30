package com.remond.speechgateway.provider.atd;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.llm.chat.ChatCompletionsModel;
import com.remond.speechgateway.llm.turn.LocalTenModel;
import com.remond.speechgateway.provider.atd.control.JavaSpeechController;
import com.remond.speechgateway.provider.atd.control.VoiceChannel;
import com.remond.speechgateway.provider.atd.diagnostic.AtdTrace;
import com.remond.speechgateway.provider.atd.inference.LoopbackInference;
import com.remond.speechgateway.provider.atd.store.ModelProfile;
import com.remond.speechgateway.provider.atd.store.MysqlVoiceStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** 装配本通依赖的唯一入口。变更文字模型协议时不改话轮、识别或合成控制器。 */
final class AtdComponents {
    private AtdComponents() {}

    static VoiceChannel local(AtdOptions options,ObjectMapper json,String pin,
                              Consumer<Runnable> loop,Consumer<Map<String,Object>> events) {
        return local(options,json,pin,loop,events,AtdTrace.OFF);
    }

    static VoiceChannel local(AtdOptions options,ObjectMapper json,String pin,
                              Consumer<Runnable> loop,Consumer<Map<String,Object>> events,AtdTrace trace) {
        var store=MysqlVoiceStore.fromEnvironment();
        return new JavaSpeechController(new LoopbackInference(
                options.voiceGateway() ? options.audioGatewayPort() : options.speechPort(),json,options.voiceGateway()),store,profile->{
            if (!pin.isEmpty() && !pin.equals(binding(profile)))
                throw new IllegalArgumentException("隔离电话模型绑定不匹配");
            if (options.voiceGateway() && options.gatewayPort()==0
                    && (!"http".equals(profile.endpoint().getScheme()) || !"127.0.0.1".equals(profile.endpoint().getHost())
                    || profile.endpoint().getPort()==options.audioGatewayPort()
                    || profile.inputUsdPerMillion().signum()!=0 || profile.outputUsdPerMillion().signum()!=0))
                throw new IllegalArgumentException("语音自检仅使用隔离零费率文字替身");
            String credential=profile.apiKey();
            if (options.gatewayPort()!=0) {
                if (proxyPort()!=0 || !credential.isEmpty())
                    throw new IllegalArgumentException("网关模式由统一出口管理凭据和代理");
                String provider=System.getenv().getOrDefault("MJSIP_ATD_GATEWAY_PROVIDER","qwen-phone");
                boolean compare="openai".equals(provider) && !profile.dailyGpt();
                if (compare && (pin.isEmpty() || !System.getenv().getOrDefault("MJSIP_ATD_PROBE_CHANNEL","").matches("[0-9a-f]{32}"))) throw new IllegalArgumentException("外部对照需要已绑定的回环探针");
                String workflow=compare?"mjsip.compare":profile.name().equals("mjsip_eval_gpt")?"eval.atd.answer":"mjsip.reply";
                return ChatCompletionsModel.gateway(profile.endpoint(),workflow,provider,profile.model(),
                        profile.timeoutMs(),profile.maxOutputTokens(),profile.disableThinking(),json);
            }
            return new ChatCompletionsModel(profile.endpoint(),profile.model(),credential,
                    profile.timeoutMs(),profile.maxOutputTokens(),profile.disableThinking(),json,proxyPort());
        },loop,events,trace);
    }

    /** 隔离于正式回答和 0.5B 承接语。缺少任何可选资源时保留原判轮。 */
    static TenEvidence ten(AtdOptions options,TurnMode turnMode,Map<String,String> env,ObjectMapper json,
                           Consumer<Runnable> loop,BiConsumer<String,Long> trace) {
        var mode=switch(env.getOrDefault("MJSIP_ATD_TEN_MODE","off")) {
            case "shadow" -> TenEvidence.Mode.SHADOW;
            case "guard" -> TenEvidence.Mode.GUARD;
            default -> null;
        };
        if (mode==null || !options.javaControl() || turnMode==TurnMode.ASR) return null;
        try {
            var dir=Path.of(env.getOrDefault("MJSIP_ATD_TEN_DIR",""));
            var key=dir.resolve("ten.key");
            if (!dir.isAbsolute() || !Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(key,LinkOption.NOFOLLOW_LINKS) || Files.size(key)!=65
                    || !Files.getPosixFilePermissions(dir,LinkOption.NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rwx------"))
                    || !Files.getPosixFilePermissions(key,LinkOption.NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rw-------")))
                return null;
            int port=Integer.parseInt(env.getOrDefault("MJSIP_ATD_TEN_PORT","19384"));
            if (Integer.toString(port).equals(env.get("MJSIP_ATD_SPEAKER_PORT"))) return null;
            if (port==options.speechPort() || port==options.atdPort() || port==19382
                    || port==options.audioGatewayPort() || port==options.gatewayPort()) return null;
            return new TenEvidence(mode,new LocalTenModel(json,port,Files.readString(key).strip()),
                    loop,trace,System::nanoTime);
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    private static int proxyPort() {
        return Integer.parseInt(System.getenv().getOrDefault("MJSIP_ATD_LLM_PROXY_PORT","0"));
    }

    /** 回环观测绑定到指定配置版本和模型，凭据不参与计算。 */
    static String binding(ModelProfile profile) {
        var data=String.join("\n",profile.name(),Long.toString(profile.version()),
                profile.endpoint().toASCIIString(),profile.model());
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(data.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
