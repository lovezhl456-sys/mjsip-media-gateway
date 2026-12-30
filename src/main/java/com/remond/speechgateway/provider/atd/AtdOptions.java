package com.remond.speechgateway.provider.atd;

import java.net.URI;
import java.util.Map;

/** 两种入口互斥。配置了 MySQL 即选择 Java，出错时禁止静默退回旧的 /speech。 */
public record AtdOptions(int atdPort,int speechPort,boolean prefetch,String instruction,double limit,
                         boolean javaControl, int gatewayPort, int audioGatewayPort) {
    public AtdOptions(int atdPort,int speechPort,boolean prefetch,String instruction,double limit,boolean javaControl) {
        this(atdPort,speechPort,prefetch,instruction,limit,javaControl,0,0);
    }

    public AtdOptions(int atdPort,int speechPort,boolean prefetch,String instruction,double limit) {
        this(atdPort,speechPort,prefetch,instruction,limit,false);
    }

    public AtdOptions {
        if (atdPort < 1024 || atdPort > 65535 || speechPort < 1024 || speechPort > 65535
                || speechPort == atdPort || !Double.isFinite(limit) || limit < 0 || limit > 10
                || javaControl && limit!=0
                || gatewayPort!=0 && (!javaControl || gatewayPort<1024 || gatewayPort>65535
                    || gatewayPort==atdPort || gatewayPort==speechPort)
                || audioGatewayPort!=0 && (!javaControl || audioGatewayPort<1024 || audioGatewayPort>65535
                    || audioGatewayPort==atdPort || audioGatewayPort==speechPort)
                || gatewayPort!=0 && audioGatewayPort!=0 && gatewayPort!=audioGatewayPort)
            throw new IllegalArgumentException("ATD 连接或预算配置无效");
        if (instruction == null) instruction = "";
        if (instruction.length() > 24000) throw new IllegalArgumentException("任务指令过长");
    }

    public static AtdOptions local(String instruction) { return local(instruction,System.getenv()); }

    static AtdOptions local(String instruction,Map<String,String> env) {
        boolean java=switch (env.getOrDefault("MJSIP_ATD_CONTROL",
                env.containsKey("MJSIP_ATD_DB_URL") ? "java" : "legacy")) {
            case "java" -> true;
            case "legacy" -> false;
            default -> throw new IllegalArgumentException("ATD 控制模式无效");
        };
        int gateway=Integer.parseInt(env.getOrDefault("MJSIP_ATD_GATEWAY_PORT","0"));
        boolean direct=Boolean.parseBoolean(env.get("MJSIP_ATD_DIRECT_AUDIO"));
        int probe=Integer.parseInt(env.getOrDefault("MJSIP_ATD_PROBE_AUDIO_PORT","0"));
        if ((direct || probe!=0) && !env.getOrDefault("MJSIP_ATD_TEST_PIN","").matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("语音对照只允许已绑定的回环探针");
        if (direct && gateway==0 || probe!=0 && (gateway!=0 || !"true".equals(env.get("MJSIP_ATD_ALLOW_LOCAL_LLM"))))
            throw new IllegalArgumentException("回环对照模式冲突");
        return new AtdOptions(Integer.parseInt(env.getOrDefault("MJSIP_ATD_PORT",java ? "19300" : "9300")),
                Integer.parseInt(env.getOrDefault("MJSIP_SPEECH_PORT",java ? "19372" : "9372")),
                !"off".equalsIgnoreCase(env.get("MJSIP_ATD_PREFETCH")),instruction,
                Double.parseDouble(env.getOrDefault("MJSIP_SPEECH_LIMIT","0")),java,gateway,direct ? 0 : probe!=0 ? probe : gateway);
    }

    boolean localDraftEnabled(Map<String,String> env) {
        return javaControl && gatewayPort!=0 && "qwen-phone".equals(env.getOrDefault("MJSIP_ATD_GATEWAY_PROVIDER","qwen-phone"))
                && "on".equals(env.get("MJSIP_ATD_LOCAL_DRAFT"));
    }

    static boolean enabled(String name) { return !"off".equalsIgnoreCase(System.getenv(name)); }
    boolean draftTts() { return prefetch && enabled("MJSIP_ATD_DRAFT_TTS"); }
    boolean voiceGateway() { return audioGatewayPort!=0; }
    URI detector() {
        return URI.create(voiceGateway() ? "ws://127.0.0.1:"+audioGatewayPort+"/v1/voice/mjsip.atd?sr=16000"
                : "ws://127.0.0.1:" + atdPort + "/v1/atd/session?sr=16000");
    }
    URI speech() {
        if (javaControl) throw new IllegalStateException("推理模式不连接 /speech");
        return URI.create("ws://127.0.0.1:" + speechPort + "/speech");
    }
}
