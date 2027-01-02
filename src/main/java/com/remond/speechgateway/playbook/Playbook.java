package com.remond.speechgateway.playbook;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** 由校验器构建的不可变快照。已接通的电话从不按号码重新查询发布表。 */
public final class Playbook {
    enum Kind { MENU, COLLECT, SAY, LOOKUP, TRANSFER, SERVICE, BOOKING, SUBMIT, END }

    record Scene(Kind kind, String say, Map<String, String> on, String afterSent, Set<String> accept,
                 com.remond.speechgateway.digits.DigitCollector.Rule rule, int digits, int timeoutMs, int gapMs, int retries, String retrySay) {
        Scene {
            on = Map.copyOf(on);
            accept = Set.copyOf(accept);
        }

        String target(String event) { return on.get(event); }
        List<String> exits() { return afterSent.isEmpty() ? List.copyOf(on.values()) : List.of(afterSent); }
    }

    private final String id, name, initial;
    private final int version;
    private final Map<String, Scene> scenes;

    Playbook(String id, String name, int version, String initial, Map<String, Scene> scenes) {
        this.id = id;
        this.name = name;
        this.version = version;
        this.initial = initial;
        this.scenes = Map.copyOf(scenes);
    }

    public static Playbook compile(String source) { return new PlaybookCompiler().compile(PlaybookYaml.read(source)); }

    public String id() { return id; }
    public String name() { return name; }
    public int version() { return version; }
    public String initial() { return initial; }
    public int size() { return scenes.size(); }
    Scene scene(String name) { return scenes.get(name); }
}
