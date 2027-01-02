package com.remond.speechgateway.provider.atd.policy;

import com.remond.speechgateway.provider.atd.policy.language.Consultation;
import java.util.regex.Pattern;

/**
 * 区分询问、核对偏好与撤回某次编辑。只提取用户明确说出的作用范围，
 * 不从答复反推真实订单，也不把一条含“取消”的长句自动当作字段撤回。
 */
public record PreferenceEdit(Kind kind,String field,String period,String withdrawn) {
    private PreferenceEdit(Kind kind,String field,String period) {this(kind,field,period,"");}
    public enum Kind { NONE, QUESTION, REVIEW, UNDO, AMBIGUOUS, PERIOD, KEEP, REPEAT_DETAIL }
    public static final PreferenceEdit NONE=new PreferenceEdit(Kind.NONE,"","");
    private static final String FIELD="日期|日子|哪天|时段|时间|几点|人数|数量|几位|座位|位置|桌位";
    private static final String ACTION="改动|修改|调整|更动|变更|更改|更正|改期";
    private static final String WHICH="(?:(?:刚才|刚刚|上一?次|前一次|上一步|前面|上一轮|最后(?:一次)?|上一个|之前|这次|那次|那个|的|对|关于){0,5})";
    private static final String UNDO="撤回|撤销|收回|作废|取消";
    private static final Pattern WITHDRAW=Pattern.compile(
            "(?:"+UNDO+")"+WHICH+"("+FIELD+")?(?:的)?(?:"+ACTION+")"
            +"|"+WHICH+"("+FIELD+")?(?:的)?(?:"+ACTION+")(?:先|要|请|就)?(?:"+UNDO+")"
            +"|(?:把)?("+FIELD+")(?:改回|恢复到?|回到)(?:原定|之前|原来)(?:的)?");
    private static final Pattern SCOPE=Pattern.compile(FIELD);
    private static final Pattern UNCLEAR=Pattern.compile("或者|还是要|可能|如果|假[如设]|能否|如何|怎么|是否|成功|生效|手续|怎么办|吗|[?？]");
    private static final Pattern NEGATE=Pattern.compile("(?:不要|不用|不能|不想|不|别|无需|禁止|不再|没有)(?:帮我|再|给我|替我|先){0,3}(?:撤|取消|收回|作废|恢复|改回)");
    private static final Pattern WHOLE=Pattern.compile(
            "全(?:部|都)|都撤|都取消|取消(?:我的|这个|原来的)?(?:订单|预约|订座|预订)|不(?:订|约|去)了|忘掉|忘记|删掉|别记|别再记|不要记录");
    private static final Pattern HYPOTHESIS=Pattern.compile("^(?:(?:请|我|那|请问|想问|再问|顺便问|只是问|只想问|试问|你说|问一下|先问问){0,4})(?:假如|如果|假设|要是|倘若|比如说|只是假设)");
    private static final Pattern DECISION=Pattern.compile("那就|就定|还是(?:改|换|选|要)|确定改|决定|实际改|最后改|就改|改完|请帮我改");
    // 只识别明确收回预约意向的整句。询问、只撤某项或者“先不改”不清除已有偏好。
    private static final Pattern DECLINE=Pattern.compile(
            "^(?:那|请|好|我|我们|你|您|先|这次|暂时|还是|算了){0,5}"
            +"(?:不用|不要|不必|无需|不想|不打算|别|不)(?:再|继续|给我|帮我|替我){0,3}"
            +"(?:预[约订定]|订[桌位座房]|订餐|约位)(?:了|啦)?(?:吧|啊|谢谢)?$");
    private static final String TARGET="(?:(?:我们?|这次|这笔|那个|这个|上次|之前|刚才|原来)的?){0,3}"
            +"(?:预[约定订]|订位|订座|订桌|订房|订餐)(?:要求|意向|请求|申请|安排)?";
    private static final String DROP="(?:取消|撤[销回消]|作废|退订)(?:掉)?";
    private static final Pattern CANCEL_TARGET=Pattern.compile(
            "^(?:那|就|好|现在|我|我要|我想|还是|请|麻烦|你|您|先|直接|帮我|替我|给我){0,6}"
            +"(?:"+DROP+TARGET+"|(?:把|将)?"+TARGET+"(?:先|帮我|替我|给我)?"+DROP+")(?:吧|了|啦|啊|谢谢)?$");
    public static boolean declinesBooking(String text) {
        if (text.length()>56) return false;
        String s=normalize(text);
        return DECLINE.matcher(s).matches() || CANCEL_TARGET.matcher(s).matches();
    }

    // 只允许复核口头偏好。带有交易、追加要求、原文复读或查询实际结果的混合句不在此列。
    private static final String SPOKEN="(?:我|我们)(?:刚才|刚刚|之前|最后|前面)?(?:说|提到|讲|提|提出)(?:过)?的";
    private static final String SUBJECT="(?:"+SPOKEN+"|(?:我们?的?)?(?:现在|目前|当前|刚才|最新|最后)的|我的|我们的)";
    private static final String TERMS="(?:预约|预订)?(?:要求|条件|偏好|安排|打算|计划|意向)";
    private static final Pattern READBACK=Pattern.compile(
            "^(?:最后|现在|那么?|请问|所以|再问一下)?(?:"
            +"(?:请|能否|能不能|帮我|麻烦|再|给我){0,4}(?:核对|复述|重复|再说|再讲|重说)(?:下|一下|一遍)?"
            +SUBJECT+TERMS+"(?:吧|吗|呢)?|"
            +SUBJECT+TERMS+"(?:是什么|有哪些|是哪些|是什么样的)(?:来着|呢|呀|啊)?)"
            +"[?？]?$");
    public static boolean readback(String text) {
        return text.length()<=72 && READBACK.matcher(normalize(text)).matches();
    }

    private static final Pattern REVIEW=Pattern.compile(
            "^(?:请|先|暂时|现在|我|还是|就){0,4}(?:不|别|不要|不用)(?:替我|帮我|给我)?(?:办理?|提交|操作|下单|改动?)(?:了)?"
            +"(?:先|只|帮我|就|请|想|要|我|能|再|麻烦|给我|一下|简单){0,5}(?:核对|复述|确认一下|说说)(?:下|一下|预约|我的|要求|条件|偏好|一遍|刚才|时间|日期|人数|座位|吧|啊|计划|安排|就好|就行){0,6}$");
    // 只问实际已约结果时，历史意向不能冒充可查的预约。排除愿望、举例及询问办理流程。
    private static final Pattern RESULT=Pattern.compile(
            "^(?:请问|那|所以|请|现在|目前|我|我们|你们|帮我|给我|查一下|告诉我|实际|到底|已经|刚才|最后|最终|的|这次|这个){0,8}"
            +"(?:预[约订定]|[订定约]|[订定]座|[订定]位)(?:好|上|成|到|在|了|成功|生效|确认|时间|日期|具体|的|是|为|到底|原来|安排在){0,8}"
            +"(?:哪天|哪一天|几号|几月几号|几点|什么时间|什么时候|哪一[天日]|星期几|周几|多少号)(?:钟|呢|啊|来着|[?？]){0,3}$");
    static boolean needsReceipt(String text) {return text.length()<=80 && RESULT.matcher(normalize(text)).matches();}

    // 问的是已说过的日期精度，不能借此确认办理结果或换算日历。
    private static final Pattern SPOKEN_DATE=Pattern.compile(
            "^(?:那|请问|请|我|想问|能否|再|帮我|核对|一下|记得){0,5}"
            +"(?:原来|原先|先前|之前|刚才|最早|一开始)(?:提到|说过|说|讲过|提过)?的?(?:日期|日子|那天)?"
            +"(?:具体)?(?:是|到底是|算)?(?:几号|多少号|几月几号|几月几日|哪月哪日)(?:来着|呢|啊)?[?？]?$");
    static boolean asksSpokenDate(String text) {
        return text.length()<=48 && SPOKEN_DATE.matcher(normalize(text)).matches();
    }

    // 只认可方法、要求和费用问题。指定实际办理、汇报结果、先选定再咨询等沿用原判定。
    private static final Pattern ASK_FIRST=Pattern.compile(
            "(?:怎么|怎样|如何)[\\p{IsHan}0-9:：]{0,32}$");
    private static final Pattern ASK_AFTER=Pattern.compile(
            "^(.{1,24}?)(?:请问|想问)?(?:要|该|可以|应该|需要)?(?:"
            +"(?:怎么|怎样|如何)(?:去|来)?(?:办|改|办理|操作|调整|申请|修改|更改|改期)"
            +"|(?:走|办|提供|准备)?(?:什么|哪些|多少)(?:手续|流程|材料|步骤|费用|钱)"
            +"|(?:会不会|会|要不要|是不是|是否)(?:另|另外|额外)?(?:收费|收钱|加钱|付费)吗?)(?:呢|啊|呀)?[?？]?$");
    private static final Pattern CERTAIN=Pattern.compile(
            "已经|已[把将改换调挪]|确认|帮我|替我|直接|不要|不能|别|先不|或者|还是|能否|成功|生效|改好|提交|办理了");
    public static String queriedChoice(String text,String original,String tail) {
        if (text.length()>96 || CERTAIN.matcher(text).find() || DECISION.matcher(text).find()) return "";
        String target=normalize(tail);
        var method=ASK_AFTER.matcher(target);
        if (method.matches()) return method.group(1);
        return ASK_FIRST.matcher(original).find() ? target.replaceFirst("[?？]$","") : "";
    }

    private static final String PASS="(?:那|我|还是|这次|暂时|暂|先|现在){0,4}(?:不|不用|不要|不想|别)"
            +"(?:改|换|动|调整|变更|修改|改期|改动)(?:了|啦|吧)?";
    private static final Pattern PASS_ONLY=Pattern.compile(PASS);
    private static final Pattern SELF_SERVICE=Pattern.compile(
            "(?:"+PASS+")?(?:那|我|我们|请问|想问|想知道|可以|能|能否|自己|自行){0,6}"
            +"(?:怎么|怎样|如何|在哪儿?|在哪里|从哪里)?(?:自己|自行)?(?:查|查看|看|查询)(?:到|一下)?"
            +"原(?:来|先|有|定)?的?(?:预[约定订]的?)?(?:日期|时间|时段|座位|人数|记录|详情)(?:吗|呢|啊)?[?？]?");
    private static final Pattern SELF=Pattern.compile("自己|自行|怎么|怎样|如何|在哪|从哪里");
    static boolean selfService(String text) {
        if (text.length()>72 || !SELF.matcher(text).find()) return false;
        return SELF_SERVICE.matcher(normalize(text)).matches();
    }
    public static boolean passesOnChange(String text) {
        if (text.length()>72) return false;
        var pass=PASS_ONLY.matcher(normalize(text));
        return pass.matches() || pass.lookingAt() && selfService(text);
    }

    private static final Pattern PART=Pattern.compile(
            "^(?:请|那|我|想|先|就|把|时间|时段|改一下){0,5}(?:改到|改为|改成|换到|换成|挪到|更正为|调整到)"
            +"(凌晨|早上|上午|中午|下午|傍晚|晚上)(?:吧|了|啊|呀|其他|别的|其余|都|保持|不变|照旧|核对一下|计划){0,8}$");
    private static final Pattern NEW_TOPIC=Pattern.compile("^(?:好了?|嗯+|行)?(?:算了|先不说这个了|不说了|不聊这个了)(?:还是|再|咱们|那|来)?(?:换个|换一个|换下|换一下)(?:话题|问题)(?:吧)?(.{3,100})$");

    private static final Pattern SIDE_TOPIC=Pattern.compile(
            "^(?:那|好|我们|咱们|还是|先|暂时|现在|再|想){0,4}(?:聊|说|谈|问)(?:点|一下|一?个)?"
            +"(?:别的|其他的|别的事|其他事|另外一件事)(?:吧|了)?[，,。；;：:！! ]+(.{3,100})$");

    private static String normalize(String text) {return text.replaceAll("[，,、；;。！!\\s]+","");}
    public static String replacementTopic(String text) {
        if (text.length()>144) return "";
        var side=SIDE_TOPIC.matcher(text.strip());
        if (side.matches()) return side.group(1);
        var topic=NEW_TOPIC.matcher(normalize(text));
        return topic.matches()?topic.group(1):"";
    }
    static boolean hypothetical(String text) {
        if (text.length()>144)return false;
        String words=normalize(text);
        return HYPOTHESIS.matcher(words).find() && !DECISION.matcher(words).find();
    }

    public static PreferenceEdit parse(String text) {
        if (text.length()>144) return NONE;
        String target=Consultation.cancelledTarget(text);
        if (!target.isBlank()) return new PreferenceEdit(Kind.QUESTION,"","",target);
        if (hypothetical(text)) return new PreferenceEdit(Kind.QUESTION,"","");
        String s=normalize(text);
        if (WHOLE.matcher(s).find() || NEGATE.matcher(s).find()) return NONE;
        if (REVIEW.matcher(s).matches()) return new PreferenceEdit(Kind.REVIEW,"","");
        var times=PART.matcher(s);
        if (times.matches()) return new PreferenceEdit(Kind.PERIOD,"time",times.group(1));
        var match=WITHDRAW.matcher(s);
        if (!match.find()) return NONE;
        if (UNCLEAR.matcher(s).find()) return new PreferenceEdit(Kind.QUESTION,"","");
        String selected=match.group(1)!=null?match.group(1):match.group(2)!=null?match.group(2):match.group(3);
        String key=selected==null?"*":fieldKey(selected);
        if (match.find() || SCOPE.matcher(s).results().count()>1 || DECISION.matcher(s).find())
            return new PreferenceEdit(Kind.AMBIGUOUS,"","");
        return new PreferenceEdit(Kind.UNDO,key,"");
    }
    private static final Pattern NEGATED_CHANGE=Pattern.compile(
            "^(?:那|请|先|暂时|我|这次|现在|但|但是|可是|"+FIELD+"){0,4}(?:别|不要|不用|不想|无需|不)(?:再|帮我|替我|给我|把){0,3}"
            +"(?:"+FIELD+")?(?:改到|改成|改为|换到|换成|调整到|挪到|变更为|设为)(.{1,16}?)(?:了|吧)?$");
    private static final Pattern ASK=Pattern.compile(
            "^(?:我|想|那|请|先|只|再|就|还|要|能不能|麻烦|打算){0,5}(?:知道|问一下|问问|请问|了解|咨询|打听|问清楚|看看)");
    private static final Pattern QUERY=Pattern.compile(
            "(?:吗|么|呢|[?？])[?？]*$|会不会|需不需要|要不要|是否|怎么|为什么|多少钱|如何|什么条件");
    private static final Pattern CHOSEN=Pattern.compile(
            "^(?:那|我|请|还是|先|就|现在|最后|我们){0,4}(?:要|决定|选|给我|帮我|想改|想换|希望|确定|记下|把|按)");
    private static final Pattern SEPARATE=Pattern.compile("[^，,。；;]+[，,。；;]+.+");

    /** 仅供已经识别出预约字段的后续发言使用。单独询问备选条件不能改写已选条件。 */
    public static PreferenceEdit forField(String text) {
        if (text.length()>144) return NONE;
        String s=normalize(text);
        var reject=NEGATED_CHANGE.matcher(s);
        if (reject.matches()) return new PreferenceEdit(Kind.KEEP,"","",reject.group(1));
        if (DECISION.matcher(s).find() || WHOLE.matcher(s).find() || CHOSEN.matcher(s).find()) return NONE;
        boolean ask=ASK.matcher(s).find();
        if (!ask && SEPARATE.matcher(text.strip()).matches()) return NONE;
        if (QUERY.matcher(s).find() || ask && (s.contains("费用") || s.contains("价格") || s.contains("收费")))
            return new PreferenceEdit(Kind.QUESTION,"","");
        return NONE;
    }

    private static final Pattern PRESERVED=Pattern.compile(
            "(?:(?:不|别|不用|无需|不必)(?:再)?(?:改|动|变|调整|更换|修改)|保留)(?:原先|原来|原定)?(?:的)?(?:"+FIELD+")"
            +"|(?:"+FIELD+")(?:先|还|都|暂时)?(?:不动|不变|不改|照旧|保持原样|维持原样)");
    public static boolean keepsFieldDuringChange(String text) {
        return text.length()<=80 && !UNCLEAR.matcher(text).find() && !HYPOTHESIS.matcher(text).find()
                && !WHOLE.matcher(text).find() && !WITHDRAW.matcher(text).find() && PRESERVED.matcher(text).find();
    }

    private static String fieldKey(String label) {
        return switch (label) {
            case "日期","日子","哪天" -> "day";
            case "时段","时间","几点" -> "time";
            case "座位","位置","桌位" -> "seat";
            default -> "party";
        };
    }

    // 恰好一个保留项和一个改动项，两者都能用现有字段解释。混合咨询或额外约束不走此处。
    private static final Pattern PAIR=Pattern.compile(
            "^(?:请|先|暂时|这次){0,2}("+PRESERVED+")(?:再|把|将|请|只){0,2}("+FIELD+")"
            +"(?:改成|改为|换到|改到|调整到|换成)(.{1,18}?)吧?$");
    record CheckedPair(String heldName,String held,String changedName,String changed) {}
    static CheckedPair checkedPair(String text,CallerTask task) {
        if (!task.booking() || task.recall() || !task.pending().isEmpty() || !keepsFieldDuringChange(text)) return null;
        var m=PAIR.matcher(normalize(text));
        if (!m.matches()) return null;
        var label=SCOPE.matcher(m.group(1));
        if (!label.find()) return null;
        String a=fieldKey(label.group()),b=fieldKey(m.group(2));
        String keep=task.fields().get(a),change=task.fields().get(b);
        if (a.equals(b) || keep==null || change==null || !PreferenceValue.same(change,m.group(3))) return null;
        return new CheckedPair(label.group(),keep,m.group(2),change);
    }

    public boolean preserve(){return kind!=Kind.NONE;}
}
