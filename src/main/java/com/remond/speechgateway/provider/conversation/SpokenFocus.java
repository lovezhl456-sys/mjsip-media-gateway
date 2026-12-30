package com.remond.speechgateway.provider.conversation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 对当前请求的只读核对。仅用来电人的原话取值，普通叙述不继承交易状态。
 * 订单处置、身份核实和精确输出走原有专用规则。摘录只放在用户消息中。
 */
public final class SpokenFocus {
    private static final String DAYS="(?:今天|明天|后天|(?:下下|上上|下|上|本|这)?(?:周|星期|礼拜)[一二三四五六日天])";
    private static final String HOURS="(?:凌晨|早上|上午|中午|下午|傍晚|晚上)";
    private static final String QTY="(?:[一二三四五六七八九十两0-9]{1,4})(?:个|份|件|位|张|包|盒|人|本|套|瓶|杯|台|条)";
    private static final Pattern POINTER=Pattern.compile(
            "(?:第[一二三四五六七八九十0-9]{1,2}(?:个|份|件|位|张|单|家|部|款|本|套|种|条|台|项|组|场|辆|座|架|班|次|段|门|类|只|间)|[前后]者|最后一个)");
    private static final Pattern CHANGE=Pattern.compile("说错|不对|更正|改[到成为]|换[成为]|其实是|而是|我是说|我说的是");
    private static final Pattern RESELECT=Pattern.compile("(?:说错|不对|改[到成为]|换[成为]|而是|我是说|我说的是|更正为)[，,。 ]*$");
    private static final Pattern REVOKE=Pattern.compile("不再(?:需要|要求|限制|必须|考虑)|取消.{0,8}限制|无需|不必|不用再|不用(?:非得|一定|必须|非要)|不要求|无所谓");
    private static final Pattern RELEASED=Pattern.compile("(?:不用|不需要)(?:再)?([\\p{IsHan}]{2,9}?)(?:了)?(?:[，,。！？、； !?]|$)");
    private static final Pattern RELATIVE=Pattern.compile("再加|加上|追加|减去|减少|多一|减半|增加|翻倍|加倍|去掉|不再需要|多两|少一");
    private static final Pattern DROP=Pattern.compile("取消|撤[回销]|先别|先不|不[用了要]|去掉|算了");
    private static final Pattern RESET=Pattern.compile("换(?:个|一个|一?下)(?:话题|问题)|另一[个件]事|另一个问题|重新开始|不谈这个|说点别的|聊点别的");
    private static final Pattern EXTEND=Pattern.compile(
            "再加|也要|还要|另外|同时|加上|除了|别忘|还得|只要|还需要|保留|仍然|不变|不要|别用|排除|但[是要]|前提|不[含带能]|没有|如果");
    private static final Pattern REFERENCE=Pattern.compile(
            "[这那][个件家部条项款份种次套张位辆座架班段门类只间]|它|他们|她们|^[他她](?:是|讲|说|有|在|会|能|怎么|适合)|上一个|之前|前面|刚才|上面|原来|改[为到成]|那个|别的");
    private static final Pattern QUESTION=Pattern.compile("能不能|可不可以|如果|假[设如]|怎么|是否|要不要|有没有|哪些|什么|为什么|能否|[吗呢？?]");
    private static final Pattern ATTR=Pattern.compile("(?<day>"+DAYS+")|(?<time>"+HOURS+")|(?<amount>"+QTY+")");
    private static final Pattern NEGATE=Pattern.compile("(?:不[是要用选]|去掉|排除|别选|别用|取消|撤回|换掉|不要再用)$");
    private static final Pattern ADD=Pattern.compile("也|同时|还有|还要|外加|或者|或|再加|和|加上|以及");
    private static final Pattern MULTIPLE=Pattern.compile("两[个部条件家种项份张套款本位台]|几[个种部]|[一二]是|[前后]者|还是|分别|[、]|》.{0,48}《");
    private static final Pattern PROTECTED=Pattern.compile("密码|验证码|卡号|身份证|账户|转账|付款|支付|逐字|原文|编号|翻译|只(?:答|说|输出|返回)");
    private static final List<String> FIELDS=List.of("day","time","amount");

    record State(String target,Map<String,String> active,List<String> removed,boolean unclear,boolean addition,
                 boolean changed,boolean withdrawal) {}

    private static final class Details {
        final Map<String,String> fields=new LinkedHashMap<>();
        final List<String> removed=new ArrayList<>();
    }

    private SpokenFocus() {}

    public static boolean newTopic(String text) { return RESET.matcher(text).find(); }

    private static boolean relaxed(String prior,String text) {
        if (REVOKE.matcher(text).find()) return true;
        var removed=RELEASED.matcher(text);
        while (removed.find()) {
            String term=removed.group(1);
            if (term.matches("(?:给|把|帮|使用|选|通知|联系|买|预订|预约|改|取消|撤销|办理|解释|告诉|说|记|保留).*")) continue;
            if (prior.contains(term) && !prior.contains("不要"+term) && !prior.contains("不"+term)) return true;
        }
        return false;
    }

    /** 从最新一段关联的用户历史重建；助手提过多个选项仅用于判断是否需要澄清。 */
    static State inspect(List<String> previous,String current,boolean several) {
        var scopes=new LinkedHashMap<String,Details>();
        var details=new Details();
        scopes.put("",details);
        var chain=new ArrayList<String>();
        boolean changed=CHANGE.matcher(current).find();
        boolean addition=EXTEND.matcher(current).find();
        boolean withdrawal=DROP.matcher(current).find() && !QUESTION.matcher(current).find();
        boolean linked=changed || addition || withdrawal || REFERENCE.matcher(current).find() || POINTER.matcher(current).find();
        if (linked && !RESET.matcher(current).find()) {
            for (int i=previous.size()-1;i>=0 && chain.size()<4;i--) {
                String prior=previous.get(i);
                if (prior.length()>220 || PROTECTED.matcher(prior).find()) break;
                chain.add(0,prior);
                if (RESET.matcher(prior).find() || !(CHANGE.matcher(prior).find() || EXTEND.matcher(prior).find()
                        || REFERENCE.matcher(prior).find() || POINTER.matcher(prior).find())) break;
            }
        }
        chain.add(current);
        String subject="";
        boolean ambiguous=false;
        for (String text:chain) {
            var p=POINTER.matcher(text);
            var pointers=new ArrayList<String>();
            int pointerEnd=0;
            while (p.find()) {
                String before=text.substring(pointerEnd,p.start());
                pointerEnd=p.end();
                if (NEGATE.matcher(before).find()) {
                    if (subject.equals(p.group())) { subject=""; ambiguous=true; details=new Details(); }
                    continue;
                }
                if (RESELECT.matcher(before).find()) pointers.clear();
                if (!pointers.contains(p.group())) pointers.add(p.group());
            }
            if (pointers.size()>1) {
                subject="";
                ambiguous=true;
                details=new Details();
            }
            if (pointers.size()==1) {
                subject=pointers.get(0);
                details=scopes.computeIfAbsent(subject,k->new Details());
                ambiguous=false;
            }
            var fields=details.fields;
            var removed=details.removed;
            if (QUESTION.matcher(text).find() || ambiguous || text.contains("分别")) continue;
            var attr=ATTR.matcher(text);
            int last=0;
            while (attr.find()) {
                String gap=text.substring(last,attr.start());
                last=attr.end();
                if (gap.endsWith("第") || gap.endsWith("这") || gap.endsWith("那")) continue;
                for (String key:FIELDS) if (attr.group(key)!=null) {
                    String value=attr.group(key), old=fields.get(key);
                    if (NEGATE.matcher(gap).find()) {
                        fields.remove(key,value);
                        removed.add(value);
                    } else if (old==null || old.equals(value) || CHANGE.matcher(gap).find() ||
                               CHANGE.matcher(text).find() && !ADD.matcher(gap).find()) {
                        if (old!=null && !old.equals(value)) removed.add(old);
                        fields.put(key,value);
                        removed.remove(value);
                    } else {
                        // 多值并存或互相矛盾，不猜测新旧，交给模型依据原话核实。
                        fields.remove(key);
                    }
                }
            }
            if (DROP.matcher(text).find() && text.matches(".*(?:都不要了|全都取消|全部撤回|这个算了|都别改了|刚才的都取消).*")) {
                removed.addAll(fields.values());
                fields.clear();
                subject="";
            }
        }
        boolean unclear=(ambiguous || several && subject.isEmpty()) && REFERENCE.matcher(current).find();
        // 疑问句里的指代不能自动选为后续要求的唯一对象。
        if (several && REFERENCE.matcher(current).find() && !POINTER.matcher(current).find()
                && !earlierSelected(previous)) unclear=true;
        if (unclear) { subject=""; details=new Details(); }
        return new State(subject,Map.copyOf(details.fields),List.copyOf(details.removed),unclear,addition,changed,withdrawal);
    }

    private static boolean earlierSelected(List<String> history) {
        if (history.isEmpty()) return false;
        String last=history.get(history.size()-1);
        var item=POINTER.matcher(last);
        return !QUESTION.matcher(last).find() && item.find() && !item.find();
    }

    public static String clarification(String prior,String current) {
        if (prior.length()>180 || current.length()>40 || PROTECTED.matcher(prior+current).find()
                || !current.matches("^(?:那|这)[个件家部条项款份种次套张位辆座架班段门类只间][^，,。!?？]{0,25}[?？。]?$")
                || current.matches(".*(?:第|左|右|大点|小点|前面|后面|最|改|撤|取消|取|递|寄|换|还是|另|的[车人房票书件部款]|色|上次|之前|刚才).*"))return "";
        var p=POINTER.matcher(prior);
        String unit=current.substring(1,2);
        var choices=new java.util.LinkedHashSet<String>();
        while (p.find()) if (p.group().endsWith(unit))choices.add(p.group());
        if (choices.size()!=2 || !prior.contains("第一"+unit) || !prior.contains("第二"+unit) ||
                prior.matches(".*(?:我选|选了|我指|决定|选定|定下|不选|改成|不要|就要|更喜欢|只要|我要).*"))return "";
        return "您指的是第一"+unit+"还是第二"+unit+"？";
    }

    public static boolean needsMissingAnswer(String prior,String current) {
        if (prior.contains("《") || prior.contains("名叫") || current.length()>40) return false;
        return current.matches(".*(?:你刚才|刚才你|你之前)(?:说|推荐|讲|提到).{0,15}(?:哪个|什么|哪本|哪部|哪种).*")
                || prior.matches(".*(?:推荐|换一|再介绍|另外介绍).*")
                && current.matches("^(?:那|这)(?:本|部|种|款|个|件|家|张|条|套).{0,6}(?:讲什么|怎么样|在哪|是什么|叫什么|多少钱)[。？?]*$");
    }

    /** 已播出的列表可以提示需要澄清，但不能成为用户选定、已办理或预约条件的依据。 */
    public static String clarifyReference(String prior,String spoken,String current) {
        String named=clarification(prior,current);
        if (!named.isBlank()) return named;
        if (current.length()>40 || earlierSelected(List.of(prior)) || !MULTIPLE.matcher(spoken).find()
                || PROTECTED.matcher(prior+current).find() || !REFERENCE.matcher(current).find()) return "";
        if (current.matches("^(?:那|这)(?:个|件|家|部|种|款|本|套|间|条|辆|架|班|项|位)(?:呢|怎么样|合适吗|多少钱|讲什么|讲了什么|在哪|能用吗)[。？?]*$")
                || current.matches("^(?:它|他|她)(?:是|讲|说|有|在|会|能|怎么|适合)[^，,。！？!?]{0,12}[。？?]*$"))
            return "您指的是哪一个？";
        return "";
    }

    public static String hint(List<String> earlier,String spoken,String current) {
        if (current.length()>220 || PROTECTED.matcher(current).find() || RESET.matcher(current).find()
                || !current.matches("(?s).*\\p{IsHan}.*")) return "";
        var state=inspect(earlier,current,MULTIPLE.matcher(spoken).find());
        var notes=new ArrayList<String>();
        String last=earlier.isEmpty()?"":earlier.get(earlier.size()-1);
        String schedule=PlanChange.recall(last,current);
        if (!schedule.isBlank()) notes.add("根据用户原话核对的计划时间和人数为"+schedule+"，仅作意向核对");
        String position=PlanChange.position(earlier,current);
        if (!position.isEmpty()) notes.add(position);
        if (relaxed(last,current)) notes.add("已解除的要求不再强制，也不能自动解释为禁止");
        if (RELATIVE.matcher(current).find()) notes.add("原数量只作变更基数，须按增减后的要求核对");
        if (!state.target().isEmpty() && (!earlier.isEmpty() || state.changed()))
            notes.add("当前明确提及"+state.target()+"，不要串到别的对象");
        if (state.unclear()) notes.add("有多个可能对象。能从原话唯一确定就直答，否则问清所指，不能猜");
        if (state.addition()) notes.add("核对后补的条件、否定或排除项，保留未变部分");
        if (state.changed() || state.withdrawal()) notes.add("只改或撤回明确指定的部分，区分咨询和实际要求");
        // 对假设和改口疑问不预先提交值。恢复草案的核对结果不能同时出现在撤回清单里。
        boolean pending=QUESTION.matcher(current).find() && (CHANGE.matcher(current).find()
                || DROP.matcher(current).find() || ATTR.matcher(current).find());
        boolean values=schedule.isEmpty() && !pending && !RELATIVE.matcher(current).find();
        if (values && !state.removed().isEmpty()) notes.add("不沿用已否定的值"+String.join("、",state.removed()));
        if (values && !state.active().isEmpty() && !notes.isEmpty())
            notes.add("核对仍相关的"+String.join("、",FIELDS.stream().map(state.active()::get).filter(v->v!=null).toList()));
        return notes.isEmpty() ? "" : "（对话线索，仅供核对，以原话为准。"+String.join("。",notes)+"。）\n";
    }
}
