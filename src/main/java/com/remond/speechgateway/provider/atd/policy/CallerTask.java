package com.remond.speechgateway.provider.atd.policy;

import com.remond.speechgateway.provider.atd.policy.language.Consultation;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** 只拷贝通话管理器已知的字段和未决条件。不会从助手草稿补全业务状态。 */
record CallerTask(Map<String,String> fields, List<String> pending, boolean booking, boolean withdrawn,
                  int words, boolean recall, boolean pickup, String correction) {
    private static final List<String> NAMES = List.of("day","time","party","seat");
    private static final Pattern WORD = Pattern.compile("[a-zA-Z0-9]+(?:['’\\-][a-zA-Z0-9]+)*");
    private static final Pattern FIELD = Pattern.compile("[a-z0-9 .:：'\\p{IsHan}]{1,40}");
    private static final Pattern CORRECTION = Pattern.compile("[a-z\\p{IsHan} -]{1,64} = [a-z0-9\\p{IsHan} ]{1,28}");
    private static final Pattern RECAP = Pattern.compile(
            "(^|[，,。；;！!\\n]\\s*)[您你](?:的)?(?:预约|预订|预定)(?:的)?(?:是|为)"
            + "(?=[^，,。；;？！!?\\n]+(?:[，,。；;！!\\n]|$))(?!什么|哪|几|多少|否)");
    private static final Pattern SINGLE = Pattern.compile("只(?:需|要|能|想)?(?:核对|复述|报|说|告诉|确认|问)(?:预约)?(日期|时间|座位|人数|哪天|几点|几位|编号)");
    private static final Pattern DAY = Pattern.compile(
            "(?:下下|下|这|本|上)?(?:周|星期|礼拜)[一二三四五六七天日1-7]|今天|明天|大?后天|(?<!\\d)(?:(?:\\d{4}年)?(?:0?[1-9]|1[0-2])月)?(?:0?[1-9]|[12]\\d|3[01])[号日]");
    private static final Pattern CHANGE = Pattern.compile("改成|改为|换成|改到|应该是|最后是|更正为|我要的是|以.{0,2}最后.{0,2}为准");
    private static final Pattern AMBIGUOUS = Pattern.compile(
            "(?:不要|不能|先不|不想|不打算|不用|别|不再|不需要|并未|没有|没)(?:给我|帮我|再|直接)?(?:改|换|变更)"
            + "|还没定|没决定|不确定|是不是|不行|不合适|还是|或者");
    private static final Pattern CHOICES = Pattern.compile("或者|还是|选一|\\bor\\b",Pattern.CASE_INSENSITIVE);
    private static final Pattern STATUS = Pattern.compile(
            "(?:是否|有没有|已经?|确认|成功|帮我).{0,9}(?:提交|订好|确认|修改|下单|办好|生效|操作|变更)"
            + "|(?:提交|改好|预约|修改|办理|更改|操作|下单|生效)(?:了|过了|成功|完成|好|了吗|没有|没[啊呀呢]?[?？])");
    // 仅回读本句明确出现的日期、时段和时刻，不能凭旧预约把“下午”补成某个小时。
    private static final String PERIOD="(?:凌晨|清晨|早上|上午|中午|下午|傍晚|晚上)";
    private static final String NUMBER="[零一两二三四五六七八九十0-9]";
    private static final String HOUR=NUMBER+"{1,3}(?:点(?:整|半|[一三]刻|"+NUMBER+"{1,3}分?(?!"+NUMBER+"|个?人|位))?|[:：][0-5][0-9])";
    private static final Pattern SLOT=Pattern.compile(
            "(?:(?:"+DAY+")"+PERIOD+"?(?:"+HOUR+")?|"+PERIOD+"(?:"+HOUR+")?|"+HOUR+")");
    private static final Pattern REQUEST=Pattern.compile(
            "预[约订定]|订(?:餐|位|桌|座|房)|空位|档期|余位|有位子|有位置|有号吗");
    private static final Pattern SHORT_REQUEST=Pattern.compile(
            "(?:想|要|打算|希望|请|帮我|给我|准备|能)[约订](?:个|在|到)?(?="+SLOT+")");
    private static final Pattern BARE_SLOT=Pattern.compile("(?:预[约订定]|[约订])(?:个|在|到)?"+SLOT+"[吧啊?？]*$");
    private static final Pattern AVAILABILITY=Pattern.compile(
            "可以|可否|能否|能不能|行[吗嘛么吧不]|方便吗|合适吗|能(?:帮我|给我|替我|为我)?(?:约|订|安排|预[约订定])|有(?:没有)?(?:空|位|位置|房|号|档期|余位)");
    private static final Pattern REVISE=Pattern.compile(
            "不对|说错了?|换(?:到|成|为)|改(?:到|成|为|至)|更正(?:为|成)|变更为|最后(?:定在|是)|而是");
    private static final Pattern NEGATED_TIME=Pattern.compile(
            "(?<!是)(?:不是|不想|不要|不选|排除|不约|不订|不在|别选)(?:在)?(?="+SLOT+")");
    private static final Pattern UNCLEAR_TIME=Pattern.compile(
            "别(?:帮我)?改|别(?:帮我)?换|不要(?:再)?(?:改|换)|不确定|还没决定|或者|还是|没想好|没定|不选|不想约|不预约");
    private static final Pattern SLOT_FOLLOWUP=Pattern.compile(
            "^(?:那|请问|你看|我想|改到|改成|换到|换成)?(?:"+SLOT+")"
            + "(?:可以|可不可以|行不行|行|能安排|能约|能订|有没有空|有空|有位置|有空位|方便)[吗么吧嘛啊呀?？]*$");
    private static final Pattern DAY_EDIT=Pattern.compile(
            "^(?:请|帮我|把|日期|日子|改期|那就|不对|更正|说错了){0,4}"
            + "(?:改到|改为|改成|换到|换成|挪到|调整到|调整为|更正为)("+DAY+")"
            + "(?:[吧呀啊]|"+NUMBER+"{1,2})?$");
    private static final Pattern REPORTED_SLOT=Pattern.compile(
            "^(?:我|我们)?(?:想要?|希望|要|打算)?(?:重新(?:订位|订座|预约|预订)|(?:重新)?(?:定座|定做|订坐|定))");
    private static final String NEED_TIME="请再说一下您想预约的日期和时段，能否安排还需商家确认。";
    private static final String CHECK_AVAILABILITY="能否安排还需商家确认。";
    private static final CallerTask EMPTY = new CallerTask(Map.of(),List.of(),false,false,0,false,false,"");

    static CallerTask from(Object value) {
        if (value == null) return EMPTY;
        if (!(value instanceof Map<?,?> map)) throw invalid();
        Object rawFields = get(map,"fields",Map.of());
        Object rawPending = get(map,"pending",List.of());
        Object rawWords = get(map,"words",0);
        Object rawCorrection = get(map,"correction","");
        if (!(rawFields instanceof Map<?,?> supplied) || !(rawPending instanceof Collection<?> unset)
                || !(rawWords instanceof Integer n) || n!=0 && (n<2 || n>32)
                || !(rawCorrection instanceof String change) || !change.isEmpty() && !CORRECTION.matcher(change).matches()) {
            throw invalid();
        }
        boolean booking = bool(map,"booking"), withdrawn = bool(map,"withdrawn");
        if (booking && withdrawn || !booking && (!supplied.isEmpty() || !unset.isEmpty())) throw invalid();
        Map<String,String> fields = new LinkedHashMap<>();
        for (String key : NAMES) {
            if (!supplied.containsKey(key)) continue;
            if (!(supplied.get(key) instanceof String s) || s.isBlank() || !FIELD.matcher(s).matches()) throw invalid();
            fields.put(key,s);
        }
        if (fields.size()!=supplied.size()) throw invalid();
        var pending = new TreeSet<String>();
        for (Object k : unset) {
            if (!(k instanceof String key) || !NAMES.contains(key) || fields.containsKey(key)) throw invalid();
            pending.add(key);
        }
        return new CallerTask(Collections.unmodifiableMap(fields), List.copyOf(pending), booking, withdrawn, n,
                bool(map,"recall"), bool(map,"pickup"), change);
    }

    private static Object get(Map<?,?> map, String key, Object fallback) {
        return map.containsKey(key) ? map.get(key) : fallback;
    }

    private static boolean bool(Map<?,?> map,String key) {
        if (get(map,key,false) instanceof Boolean result) return result;
        throw invalid();
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("invalid speech constraints"); }

    boolean empty() { return equals(EMPTY); }

    void describe(StringBuilder system, boolean valueOnly) {
        if (booking && !valueOnly) {
            system.append(" Repeat the customer's requested preferences, including their latest corrections. "
                    + "They are not confirmed reservations. Do not promise a handoff or callback.");
            if (!pending.isEmpty()) system.append(" Ask about the unresolved detail. Never choose between alternatives.");
        }
        if (pickup && !valueOnly) system.append(" When asked to confirm, repeat requested items, latest quantities "
                + "and the entire pickup window. Do not claim the order was placed.");
        if (!correction.isEmpty()) system.append(" Replace only the earlier count for the same item.");
        if (withdrawn) system.append(" The old request was withdrawn. Do not reinstate it.");
        if (words!=0) system.append(" Use exactly ").append(words).append(" English words. Count silently.");
        if (recall) system.append(" Recall only details from the conversation. Retain the latest changes.");
        if (valueOnly) system.append(" Return only the requested value. Preserve numbers, names, units and precision.");
    }

    // 假设只用于这一次咨询，保留已经识别的条件和缺项。字段仍按用户消息传递。
    String scenario(String question) {
        if (fields.isEmpty() && pending.isEmpty())return question;
        return "（原意向仅供参考："+fields+"，尚未明确："+pending+"。）\n本次只问："+question;
    }

    String utterance(String question, boolean valueOnly) {
        if (booking && !valueOnly && (!fields.isEmpty() || !pending.isEmpty())) {
            question = "Requested preferences " + fields + ". Unresolved " + pending + ".\nCaller: " + question;
        }
        if (!correction.isEmpty()) question += "\nCaller’s corrected quantity: " + correction;
        return question;
    }

    boolean matchesWords(String line) {
        return words==0 || WORD.matcher(line).results().count()==words && !line.matches("(?s).*\\p{IsHan}.*");
    }

    private static final Pattern CALENDAR=Pattern.compile("[0-9零一二两三四五六七八九十廿]+(?:月|号|日)");
    private static final Pattern BOOKING=Pattern.compile("^(?:我|我们|现在|想|请|帮我|需要|要|打算){0,5}(?:预约|预订|预定|订|定)");
    private static final Pattern WEEKDAY=Pattern.compile("(?:下|这|本)?(?:周|星期|礼拜)[一二三四五六日天]");

    String spokenDate(List<Map<String,String>> history) {
        String day=fields.get("day");
        if (!booking || withdrawn || !pending.isEmpty() || day==null || !WEEKDAY.matcher(day).matches()
                || history.isEmpty() || !"user".equals(history.getFirst().get("role"))) return "";
        String initial=history.getFirst().get("content");
        if (!BOOKING.matcher(initial).find() || AMBIGUOUS.matcher(initial).find()
                || initial.length()>96 || initial.matches("(?s).*(?:[?？不没别]|假如|要是|如果|取消|撤销|能否|是否|换成|不要).*"))return "";
        var date=DAY.matcher(initial);
        if (!date.find() || !PreferenceValue.same(day,date.group()) || date.find())return "";
        for (var m:history) {
            if (m.get("role").equals("user") && CALENDAR.matcher(m.get("content")).find())return "";
        }
        return "您口头提到的是"+day+"，具体日期还需要核实。";
    }

    /** 只核对日期时，不能从模型草稿、历史回复或被用户否定的备选中挑日期。 */
    static String readOnlyReply(String user) {
        if (STATUS.matcher(user).find()) return "我这里只做核对，没有替您提交。";
        if (!DAY.matcher(user).find()) return "";
        String clarify="我还不能确定您要哪一天，请只说最后选定的日期。这里只核对，不提交。";
        if (AMBIGUOUS.matcher(user).find()) return clarify;
        String[] versions=CHANGE.split(user,-1);
        String last=versions[versions.length-1].replaceFirst("^今天只(?:需要?|是|要)?(?:核对|核实)","");
        var days=DAY.matcher(last);
        String selected="";
        while (days.find()) {
            String prefix=last.substring(Math.max(0,days.start()-6),days.start());
            if (prefix.matches(".*(?:不是|不要|并非|不选|不再是|不想要|不考虑|别选|取消|排除|而非|不对|不用|别改到)[，,、:： ]*")) continue;
            if (!selected.isEmpty() && !days.group().equals(selected)) return clarify;
            selected=days.group();
        }
        return selected.isEmpty() ? clarify : "您说的是"+selected+"，这里只核对需求，不做变更。";
    }

    /** 时间是来电人的意向，不能当成可订时段。一次识别可能同时包含原选择和改口。 */
    String bookingRequest(String question,boolean trackFields) {
        String spoken=question.replaceAll("(?<!是)不是[，,、。]","不对").replaceAll("[，,、。！!\\s]+","");
        if (Consultation.advice(spoken)) return "";
        // 单独更改日期时，末尾缺少单位的数字不能改写原时刻或人数。
        if (trackFields && booking && pending.isEmpty() && spoken.length()<=64) {
            String day=fields.get("day"),time=fields.get("time");
            if (day!=null && time!=null) {
                var move=DAY_EDIT.matcher(spoken);
                if (move.matches() && move.group(1).equals(day)) {
                    var rest=new java.util.StringJoiner("，");
                    fields.forEach((k,v)->{if (!k.equals("day")) rest.add(v);});
                    return "您说的是改到"+day+"，仍按"+rest+"，对吗？";
                }
                var intro=REPORTED_SLOT.matcher(spoken);
                if (intro.find() && spoken.substring(intro.end()).equals(String.join("",fields.values())))
                    return "您是想预约"+String.join("，",fields.values())+"，对吗？";
            }
        }
        boolean explicit=REQUEST.matcher(spoken).find();
        boolean shortRequest=SHORT_REQUEST.matcher(spoken).find();
        if (!explicit && !shortRequest && !(booking && SLOT_FOLLOWUP.matcher(spoken).matches())) return "";
        var revise=REVISE.matcher(spoken);
        int start=0;
        while (revise.find()) start=revise.end();
        if (start==0 && !AVAILABILITY.matcher(spoken).find() && !BARE_SLOT.matcher(spoken).find()) return "";
        if (!pending.isEmpty() || UNCLEAR_TIME.matcher(spoken).find()) return NEED_TIME;
        String last=spoken.substring(start);
        if (NEGATED_TIME.matcher(last).find()) return NEED_TIME;
        var slot=SLOT.matcher(last);
        if (!slot.find()) {
            // 当前只修订非时间字段时，交回已有的整句覆盖检查，不再次索要日期。
            if (trackFields && start>0 && booking && fields.containsKey("day") && fields.containsKey("time")
                    && (last.equals(fields.get("party")) || last.equals(fields.get("seat")))) return "";
            return start>0 ? NEED_TIME : CHECK_AVAILABILITY;
        }
        String requested=slot.group();
        int end=slot.end();
        if (slot.find()) return NEED_TIME;
        if (shortRequest && !explicit && start==0 && end<last.length()
                && !AVAILABILITY.matcher(last.substring(end)).lookingAt()
                && !BARE_SLOT.matcher(spoken).find()) return "";
        if (fields.size()==4 && requested.equals(fields.get("day")+fields.get("time"))
                && last.contains(requested+fields.get("party")+fields.get("seat"))) {
            requested+="，"+fields.get("party")+"，"+fields.get("seat");
        }
        return "我听到的是"+requested+"，对吗？"+CHECK_AVAILABILITY;
    }

    String bookingReply(String text, String user, boolean zh, boolean guarded, boolean readOnly) {
        if (STATUS.matcher(user).find()) return Safety.noConfirmation(zh);
        var single=SINGLE.matcher(user);
        if (single.find()) {
            String key=switch (single.group(1)) {
                case "日期","哪天" -> "day";
                case "时间","几点" -> "time";
                case "人数","几位" -> "party";
                case "座位" -> "seat";
                default -> "";
            };
            return fields.getOrDefault(key,zh ? "请说明您要核对哪一项。" : "Which detail should I check?");
        }
        if (!pending.isEmpty()) {
            return zh ? "请再确认一下有变动的条件。" : "Could you clarify which option you prefer?";
        }
        if (guarded || Safety.bookingPromise(text) || recall && !fields.isEmpty()
                && (readOnly || !fields.values().stream().allMatch(text::contains) || CHOICES.matcher(text).find())) {
            if (fields.isEmpty()) return zh ? "这里只能核对预约意向。" : "I can only check the requested details.";
            return zh ? "您希望预约" + String.join("，", fields.values()) + "，还未办理。"
                    : "Requested only, " + String.join(", ", fields.values()) + ". No booking was made.";
        }
        return recall && zh ? RECAP.matcher(text).replaceAll("$1您的预约意向是") : text;
    }
}
