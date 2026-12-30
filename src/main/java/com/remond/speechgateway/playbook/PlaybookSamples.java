package com.remond.speechgateway.playbook;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** 随包样例只有显式初始化时才可绑定到测试号码。 */
public final class PlaybookSamples {
    private PlaybookSamples() {}

    public static List<String> sources() { return List.of(read("service"), read("orders")); }

    private static String read(String name) {
        try (var stream = PlaybookSamples.class.getResourceAsStream("/playbooks/" + name + ".yaml")) {
            if (stream == null) throw new IllegalStateException("剧本样例缺失");
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("无法读取随包样例", failure);
        }
    }

    public static String order(String digits) {
        return switch (digits) {
            case "907042", "001020" -> "shipped";
            case "888888" -> "ambiguous";
            case "403403" -> "unauthorized";
            case "503503" -> "unavailable";
            default -> "missing";
        };
    }
}
