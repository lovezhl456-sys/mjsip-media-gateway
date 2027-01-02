package com.remond.speechgateway.playbook;

import static com.remond.speechgateway.playbook.Playbook.Kind;
import static com.remond.speechgateway.playbook.Playbook.Scene;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 先检查每个场景的输入合同，再检查整条路径。运行时不会执行剧本内的表达式或正则。 */
final class PlaybookCompiler {
    private static final Pattern DIGITS = Pattern.compile("\\^\\[0-9]\\{([1-9]|1[0-8])}\\$");
    private static final Set<String> LOOKUP = Set.of("shipped", "missing", "ambiguous", "unauthorized", "unavailable");
    private static final Set<String> SUBMIT = Set.of("accepted", "rejected", "unknown", "unavailable");
    private static final Set<String> CHANNELS = Set.of("spoken_digits", "keypad");
    private final Map<String, Scene> scenes = new LinkedHashMap<>();

    Playbook compile(Map<String, Object> data) {
        var root = new Fields("剧本", data);
        root.only("id", "name", "version", "initial", "scenes");
        String id = root.identifier("id");
        String name = root.text("name", id, 40);
        int version = root.integer("version", 1, 1, 999999);
        String initial = root.identifier("initial");
        var definitions = root.mapping("scenes");
        if (definitions.isEmpty() || definitions.size() > 64) throw error("需要 1 至 64 个场景");
        definitions.forEach((key, value) -> {
            if (key.equals("resume_previous")) throw error("resume_previous 是转人工恢复指令");
            scenes.put(key, scene(new Fields(key, object(key, value))));
        });
        if (!scenes.containsKey(initial)) throw error("初始场景不存在 " + initial);
        validate(initial);
        return new Playbook(id, name, version, initial, scenes);
    }

    private Scene scene(Fields f) {
        String action = f.optional("action");
        String say = f.optional("say");
        String next = f.optional("after_sent");
        var on = new LinkedHashMap<String, String>();
        if (f.has("on")) {
            var events = new Fields(f.path + ".on", f.mapping("on"));
            events.data.keySet().forEach(k -> on.put(k, events.identifier(k)));
        }
        Kind kind;
        Set<String> accept = Set.of();
        com.remond.speechgateway.digits.DigitCollector.Rule rule=null;
        int digits = 0, gap = 0, total = 0, retries = 0;
        String retry = "";
        if (!action.isEmpty()) {
            kind = switch (action) {
                case "order_status_read" -> Kind.LOOKUP;
                case "request_after_sales_seat" -> Kind.TRANSFER;
                case "collect_booking" -> Kind.BOOKING;
                case "submit_booking" -> Kind.SUBMIT;
                case "end_call" -> Kind.END;
                default -> throw f.error("未知动作，请选择已登记的业务");
            };
        } else if (f.has("field")) kind = Kind.COLLECT;
        else if (!next.isEmpty()) kind = Kind.SAY;
        else if (on.containsKey("returned_to_ai")) kind = Kind.SERVICE;
        else kind = Kind.MENU;
        switch (kind) {
            case LOOKUP -> {
                f.only("action", "argument", "on");
                if (!"order_suffix".equals(f.optional("argument"))) throw f.error("查询只接受已收集的 order_suffix");
                f.branches(on, LOOKUP);
            }
            case TRANSFER -> {
                f.only("action", "on");
                f.branches(on, Set.of("bridged", "unavailable", "cancelled"), "busy", "rejected", "timeout");
            }
            case SERVICE -> {
                f.only("on");
                f.branches(on, Set.of("returned_to_ai"));
            }
            case SUBMIT -> {
                f.only("action", "on");
                f.branches(on, SUBMIT);
            }
            case END -> f.only("action", "say");
            case SAY -> f.only("say", "after_sent");
            case COLLECT, MENU, BOOKING -> {
                if (kind == Kind.COLLECT) {
                    f.only("say", "field", "accept", "pattern", "keypad_finish", "star", "also_digits", "total_timeout_ms",
                            "inter_digit_timeout_ms", "retries", "retry_say", "on");
                    String field=f.identifier("field");
                    var pattern = DIGITS.matcher(String.valueOf(f.data.get("pattern")));
                    if (!pattern.matches()) throw f.error("仅支持 1 至 18 位数字，例如 ^[0-9]{6}$");
                    digits = Integer.parseInt(pattern.group(1));
                    if (!(f.data.get("accept") instanceof List<?> list) || list.isEmpty() ||
                            !CHANNELS.containsAll(list) || new HashSet<>(list).size() != list.size())
                        throw f.error("accept 应选 spoken_digits 或 keypad，不能重复");
                    accept = Set.copyOf(list.stream().map(Object::toString).toList());
                    String finish=f.optional("keypad_finish");
                    if (accept.contains("keypad") && !Set.of("#","full").contains(finish))
                        throw f.error("请选择井号结束或满位完成");
                    if (!accept.contains("keypad") && (f.has("keypad_finish") || f.has("inter_digit_timeout_ms") || f.has("star")))
                        throw f.error("仅口述收号不接受按键参数");
                    if (!Set.of("","clear","back").contains(f.optional("star"))) throw f.error("星号须选择返回或清空");
                    Set<Integer> lengths=new HashSet<>();
                    lengths.add(digits);
                    if (f.has("also_digits")) {
                        for (var length:f.optional("also_digits").split(",",-1))
                            if (!length.matches("[1-9]|1[0-8]") || !lengths.add(Integer.valueOf(length)))
                                throw f.error("其他位数请输入不重复的 1 至 18，以逗号分隔");
                    }
                    rule=new com.remond.speechgateway.digits.DigitCollector.Rule(field,lengths,
                            finish.equals("full"),"clear".equals(f.optional("star")),false);
                    if ("extension".equals(field)) {
                        var entries=on.keySet().stream().filter(k->k.startsWith("match_")).toList();
                        if (entries.isEmpty() || entries.size()>32) throw f.error("分机目录需要 1 至 32 个按键去向");
                        var required=new HashSet<>(Set.of("exhausted","cancelled"));
                        for (String entry:entries) {
                            if (!rule.valid(entry.substring(6))) throw f.error("分机目录号码与位数规则不一致");
                            required.add(entry);
                        }
                        f.branches(on, required, "intent_human");
                    } else f.branches(on, Set.of("valid", "exhausted", "cancelled"), "intent_human");
                } else if (kind == Kind.BOOKING) {
                    f.only("say", "action", "total_timeout_ms", "retries", "retry_say", "on");
                    f.branches(on, Set.of("confirmed", "cancelled", "exhausted"), "intent_human");
                } else {
                    f.only("say", "total_timeout_ms", "retries", "retry_say", "on");
                    if (on.keySet().stream().noneMatch(k -> k.startsWith("key_") || k.startsWith("intent_")))
                        throw f.error("菜单至少需要一个按键或意图");
                    for (String key : on.keySet()) {
                        if (!key.matches("key_[0-9]|intent_(query_order|booking|human)|exhausted|cancelled"))
                            throw f.error("不支持菜单事件 " + key);
                    }
                }
                total = f.integer("total_timeout_ms", 15000, 500, 120000);
                if (accept.contains("keypad"))
                    gap = f.integer("inter_digit_timeout_ms", Math.min(5000, total), 200, total);
                retries = f.integer("retries", 1, 0, 3);
                retry = f.optional("retry_say");
            }
        }
        if (say.isEmpty() && Set.of(Kind.SAY, Kind.MENU, Kind.COLLECT, Kind.BOOKING).contains(kind))
            throw f.error("缺少提示语 say");
        for (String line : List.of(say, retry)) {
            if (line.isEmpty()) continue;
            String checked = line;
            if (kind == Kind.COLLECT) checked = checked.replace("{{digits}}", "6");
            if (kind == Kind.COLLECT || kind == Kind.MENU || kind == Kind.BOOKING)
                checked = checked.replace("{{remaining}}", "1");
            if (checked.contains("{") || checked.contains("}")) throw f.error("未知的提示变量");
            if (!checked.matches("(?s).*[\\p{L}\\p{N}].*")) throw f.error("话术至少需要一个可读的字或数字");
        }
        return new Scene(kind, say, on, next, accept, rule, digits, total, gap, retries, retry);
    }

    private void validate(String initial) {
        if (!Set.of(Kind.SAY, Kind.MENU, Kind.BOOKING, Kind.COLLECT).contains(scenes.get(initial).kind()))
            throw error("初始场景必须是提示或输入，不能直接发起动作");
        scenes.forEach((name, scene) -> {
            if (!scene.afterSent().isEmpty()) edge(name, scene, "after_sent", scene.afterSent());
            scene.on().forEach((event, target) -> edge(name, scene, event, target));
        });
        Set<String> seen = new HashSet<>();
        var pending = new ArrayDeque<>(List.of(initial));
        while (!pending.isEmpty()) {
            String key = pending.remove();
            if (seen.add(key) && scenes.containsKey(key)) pending.addAll(scenes.get(key).exits());
        }
        var checked = new HashSet<String>();
        for (String name : scenes.keySet()) {
            if (!seen.contains(name)) throw error("不可达场景 " + name);
            // 输入节点有独立超时和全局退出上限。纯提示或动作的闭环不能靠用户打断来脱离。
            automatic(name, new HashSet<>(), checked);
        }
    }

    private void edge(String name, Scene from, String event, String target) {
        String path = name + "." + event + " → " + target;
        if (target.equals("resume_previous") && from.kind() == Kind.SERVICE) return;
        if (!scenes.containsKey(target)) throw error("目标场景不存在 " + path);
        Kind to = scenes.get(target).kind();
        if (to == Kind.LOOKUP && !(from.kind() == Kind.COLLECT && from.rule().field().equals("order_suffix") && event.equals("valid")))
            throw error("查询必须由有效收号触发 " + path);
        if ((to == Kind.SUBMIT) != (from.kind() == Kind.BOOKING && event.equals("confirmed")))
            throw error("提交必须紧随完整的预约确认 " + path);
        if ((to == Kind.SERVICE) != (from.kind() == Kind.TRANSFER && event.equals("bridged")))
            throw error("人工服务必须由桥接成功触发 " + path);
    }

    private void automatic(String key, Set<String> path, Set<String> checked) {
        if (checked.contains(key)) return;
        Scene scene = scenes.get(key);
        if (scene == null || switch (scene.kind()) {
            case MENU, COLLECT, BOOKING, SERVICE, END -> true;
            default -> false;
        }) return;
        if (!path.add(key)) throw error("场景 " + key + " 存在无输入、无退出循环");
        for (var next : scene.exits()) automatic(next, path, checked);
        checked.add(key);
        path.remove(key);
    }

    private static IllegalArgumentException error(String cause) { return new IllegalArgumentException(cause); }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(String name, Object value) {
        if (!(value instanceof Map<?, ?>)) throw error(name + " 需要键值表");
        return (Map<String, Object>) value;
    }

    private record Fields(String path, Map<String, Object> data) {
        IllegalArgumentException error(String cause) { return PlaybookCompiler.error(path + " · " + cause); }
        boolean has(String field) { return data.containsKey(field); }
        Map<String, Object> mapping(String field) { return object(path + "." + field, data.get(field)); }
        String optional(String field) { return text(field, "", 140); }

        String text(String field, String fallback, int limit) {
            if (!has(field)) return fallback;
            if (!(data.get(field) instanceof String value) || value.isBlank() || value.length() > limit ||
                    value.matches("(?s).*[\\p{Cntrl}<>].*") || value.matches("(?is).*(?:https?://|sips?:).*"))
                throw error(field + " 需为 1 至 " + limit + " 字的纯文本，不能含地址、代码或换行");
            return value.strip();
        }

        String identifier(String field) {
            String id = optional(field);
            if (!id.matches("[a-z][a-z0-9_]{0,47}")) throw error(field + " 需要小写字母开头的标识符");
            return id;
        }

        int integer(String field, int fallback, int min, int max) {
            if (!has(field)) return fallback;
            String value = optional(field);
            if (value.matches("0|[1-9][0-9]{0,6}")) {
                int number = Integer.parseInt(value);
                if (number >= min && number <= max) return number;
            }
            throw error(field + " 需要 " + min + " 到 " + max + " 之间的整数");
        }

        void only(String... keys) {
            var allowed = Set.of(keys);
            for (var key : data.keySet())
                if (!allowed.contains(key)) throw error("未知或不适用的字段 " + key);
        }

        void branches(Map<String, String> on, Set<String> required, String... optional) {
            for (String event : required) if (!on.containsKey(event)) throw error("缺少分支 " + event);
            for (String event : on.keySet())
                if (!required.contains(event) && !List.of(optional).contains(event)) throw error("未知分支 " + event);
        }
    }
}
