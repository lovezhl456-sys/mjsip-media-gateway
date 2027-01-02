package com.remond.speechgateway.provider.atd.policy;

import com.remond.speechgateway.provider.atd.policy.language.Consultation;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 已撤回或被替换的预约条件只供本机核对，既不投递给模型，也不能借由普通追问恢复。
 * 原话仍用于权限检查。只有已正式采纳的条件或本轮明确重新提出的值能解除保护。
 */
record RetiredPreferences(List<String> values) {
    static final RetiredPreferences EMPTY=new RetiredPreferences(List.of());
    private static final Pattern DEPENDENT=Pattern.compile("^(?:这个|那个|该|此|上述|到时|届时|按此|就按|这样就|然后就可以直接)");
    private static final Pattern CONDITIONAL=Pattern.compile("^(?:假如|假设|如果|要是|若是|倘若)");

    static RetiredPreferences from(Map<String,Object> request,CallerTask task,String question) {
        var candidates=new ArrayList<String>();
        if (task.booking() && request.get("retired") instanceof List<?> items) {
            for (var item:items) if (item instanceof String s && !s.isBlank() && s.length()<=40)
                candidates.add(PreferenceValue.normalize(s));
        }
        String target=Consultation.cancelledTarget(question);
        if (!target.isBlank()) candidates.add(PreferenceValue.normalize(target));
        if (candidates.isEmpty()) return EMPTY;
        var active=task.fields().values().stream().map(PreferenceValue::normalize).toList();
        return new RetiredPreferences(candidates.stream().filter(s->!active.contains(s)).distinct().toList());
    }

    boolean contains(String line) {
        if (values.isEmpty()) return false;
        String normalized=PreferenceValue.normalize(line);
        return values.stream().anyMatch(v->PreferenceValue.contains(normalized,v));
    }

    private static final Pattern GENERAL_LIST=Pattern.compile(
            "^(?:一般|通常)(?:要|需要|需|须)(?:告知|提供|准备|提交|带上|填写)[^；;。！？!?]{3,70}$");
    private static final Pattern UNDECIDED=Pattern.compile(
            "^[^，,；;。!?！？]{1,15}?(?:还|尚)?(?:未|没|没有)(?:确定|定下?|决定)(?:的话|时)?[，,][^；;。!?！？]{1,48}[。!]?$");

    // 只接受独立的通用材料清单，分号后又揣测了已撤回且尚未决定的日期。附加限制一律不能断开。
    private String independentList(String line,String question) {
        if (!Consultation.asksRequirements(question) || Consultation.cancelledTarget(question).isBlank()) return "";
        String[] parts=line.split("[;；]",2);
        if (parts.length!=2 || contains(parts[0]) || !GENERAL_LIST.matcher(parts[0]).matches()
                || !UNDECIDED.matcher(parts[1]).matches() || !contains(parts[1].split("[，,]",2)[0])) return "";
        if (parts[0].matches(".*(?:如果|但是|另外|除非|前提|或是|只有|还要|[，、,与和或及的])$") ||
                parts[1].matches(".*(?:必须|还要|需要|另行|额外|例外|变更|但是|否则|禁止|风险|不能).*")) return "";
        return parts[0]+"。";
    }

    String check(String approved,CallerTask task,String question) {
        if (!contains(approved)) return approved;
        // 原子审批，不把被拒分句的半截拼进正文。保留与该旧条件无关的独立步骤。
        var useful=new StringBuilder();
        var edit=PreferenceEdit.parse(question);
        boolean hypothetic=edit.kind()==PreferenceEdit.Kind.QUESTION && edit.withdrawn().isBlank();
        String normalized=PreferenceValue.normalize(question);
        for (String line:approved.split("(?<=[。！？!?])")) {
            String s=line.strip();
            if (s.isEmpty()) continue;
            if (contains(s)) {
                String list=independentList(s,question);
                if (!list.isEmpty()) { useful.append(list); continue; }
                if (hypothetic && CONDITIONAL.matcher(s).find()) {
                    String comparison=PreferenceValue.normalize(s);
                    if (values.stream().filter(v->PreferenceValue.contains(comparison,v))
                            .allMatch(v->PreferenceValue.contains(normalized,v))) useful.append(s);
                }
            } else if (!DEPENDENT.matcher(s).find() && !SpeechSegments.filler(s)) useful.append(s);
        }
        if (!useful.isEmpty()) return useful.toString();
        if (!task.booking()) return "您想了解操作流程中的哪一步？";
        if (Consultation.advice(question) || !edit.withdrawn().isBlank())
            return "请先从原预约入口查看变更规则，核对条件后再决定是否提交。";
        return task.bookingReply("",question,true,true,false);
    }
}
