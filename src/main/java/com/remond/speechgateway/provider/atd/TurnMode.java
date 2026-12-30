package com.remond.speechgateway.provider.atd;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;

/** 接起一通时确定判轮来源。旧语音入口的协议和就绪条件保持不变。 */
enum TurnMode {
    REQUIRED, DUAL, ASR;

    static TurnMode configured(AtdOptions options) {
        var env=System.getenv();
        TurnMode requested=resolve(options.javaControl(),env,Boolean.getBoolean("mjsip.atd.dualTurn"));
        return requested.effective(env.get("MJSIP_ATD_READY_FILE"),System.currentTimeMillis());
    }

    // 受管日常电话只在本机监督器核准了路由、进程和协议时接入可选检测器。缺许可仍可用识别。
    TurnMode effective(String readyFile,long now) {
        if (this!=DUAL || readyFile==null) return this;
        try {
            Path path=Path.of(readyFile);
            if (!path.isAbsolute() || !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) || Files.size(path)!=5)
                return ASR;
            long age=now-Files.getLastModifiedTime(path,LinkOption.NOFOLLOW_LINKS).toMillis();
            return age>=0 && age<=8000 && "ready".equals(Files.readString(path)) ? DUAL : ASR;
        } catch (IOException | IllegalArgumentException | SecurityException unavailable) {
            return ASR;
        }
    }

    static TurnMode resolve(boolean javaControl,Map<String,String> env,boolean dual) {
        if (!javaControl) return REQUIRED;
        return switch (env.getOrDefault("MJSIP_ATD_TURN_MODE",dual?"dual":"required")) {
            case "required" -> REQUIRED;
            case "dual" -> DUAL;
            case "asr" -> ASR;
            default -> throw new IllegalArgumentException("话轮模式须为 required、dual 或 asr");
        };
    }
}
