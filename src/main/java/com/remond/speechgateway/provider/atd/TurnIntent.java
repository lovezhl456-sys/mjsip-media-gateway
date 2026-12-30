package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import java.util.Locale;
import java.util.regex.Pattern;

/** 只根据当时已有的转写判断当前要求。等一等、取消和改口有不同的后果。 */
enum TurnIntent {
    NORMAL, PAUSE, RESUME, CANCEL, CORRECTION, SWITCH, FOLLOW_UP;

    // 必须整句都是叫停命令。允许两次连说，不能把“等一下再查订单”吞掉。
    private static final String WAIT_ZH =
            "(?:请)?(?:先|你先)?(?:等等|等一等|等一?下|等会儿?|暂?停(?:一?下|一停|会儿?)?|"
            + "先别说了?|别说了|别讲了?|打住|听我说|稍等一?下?|慢着)[啊吧嘛]?";
    // 环境干扰和接听来电可构成暂停的理由。只认可整句以明确叫停指令结束的情况。
    private static final String PAUSE_REASON =
            "(?:(?:我?这边|外面|旁边|周围|门口|那边)?(?:有(?:点|人|个|些)?(?:声音|噪音|噪声|杂音|事|电话|人|敲门)|太吵了?|有点吵|听不清)"
            + "|(?:我的?)?(?:手?机|电话|门铃|闹钟)响了?|我(?:得|要|先)?接(?:个|一下)?电话)";
    private static final Pattern STOP = Pattern.compile(
            "(?:please )?(?:(?:wait|hold on|hang on|pause)(?:(?: for)? (?:a|one) (?:moment|second|minute))?"
            + "|(?:just )?(?:a|one) (?:moment|second)|stop(?: talking| speaking)?)(?: please)?"
            + "|(?:" + PAUSE_REASON + ")?(?:" + WAIT_ZH + "){1,2}");
    private static final Pattern AGAIN = Pattern.compile(
            "(?:please )?(?:resume|go on|continue|keep going)|(?:好[的了]?|请|你)?(?:接着说|继续说?|接着讲|继续讲)[吧啊]?");
    private static final Pattern CANCELLED = Pattern.compile(
            "^(?:(?:no|please|actually|okay|ok|well|just|oh) )*(?:never mind|nevermind|forget (?:it|that)|call it off|cancel(?: (?:it|that|the|my|this))?|do not proceed)\\b"
            + "|算了|不(?:约|办|订|用|要)了|撤销|取消(?:吧|了|这|刚|预约|订单|$)|先别办");
    private static final Pattern CHANGE = Pattern.compile(
            "\\b(?:i meant|i mean|make (?:that|it)|change (?:it|that|the|my)|correction|rather than|not .{1,48} but)\\b"
            + "|改(?:到|为|成|一?下|在|周|星期|下周|今天|明天|[一二三四五六七八九十0-9])|更正|不对|说错|写错|换成|其余不变|时间不变");
    private static final Pattern NEGATED_CHANGE = Pattern.compile("(?<![是而])不是");
    private static final Pattern COMPARISON = Pattern.compile("(?:为什么|为何|怎么会|为啥).{0,48}不是");
    // “原先说过”“最先问过”是回指。话题切换与预约暂存使用同一套起句判断。
    static final String TEMPORARY_TOPIC="(?<![原最事优预率提])先(?:问|说|告诉我)";
    private static final Pattern TOPIC = Pattern.compile(
            "\\b(?:before i forget|by the way|different (?:topic|question)|something else|talk about|discuss|instead|hold that thought|new question)\\b"
            + "|换(?:个|一?下)?(?:话题|问题)|问(?:一?下|个|你)|另(?:外|一件)|对了|顺便|"+TEMPORARY_TOPIC);
    private static final Pattern REFERENCE = Pattern.compile(
            "\\b(?:them|those|these|it|they|its|their|that one|the same)\\b|它们?|他们|她们|这个|那个|刚才|上面|原来|上一个");
    private static final Pattern NOT_DONE = Pattern.compile(
            "(?:(?:no )?(?:(?:that|it)(?:'s| s| is) )?(?:wrong|incorrect|not right)|(?:no )?(?:let me|i mean|i meant|actually|sorry but)"
            + "|(?:不|不是|不对|说错了|稍等|等一下|我要改|那个|呃+|嗯+))");
    private static final Pattern JOINS = Pattern.compile(
            "(?:\\b(?:and|or|but|because|actually|instead of|which is|such as|let me|i meant|i mean|as well as|hang on|wait|um|uh)"
            + "|然后|还有|其实|所以|因为|不是|等一下|改成|更正为|我想|我的号码是|是这样的|另外|但是|那个)$");

    static String words(String text) {
        return text.toLowerCase(Locale.ROOT).replace('’','\'')
                .replaceAll("[\\p{P}&&[^']]+", " ").strip().replaceAll("\\s+"," ")
                .replaceAll("(?<=\\p{IsHan}) (?=\\p{IsHan})","");
    }

    static TurnIntent of(String text, boolean interrupted) {
        String s = words(text);
        if (STOP.matcher(s).matches()) return PAUSE;
        if (AGAIN.matcher(s).matches()) return RESUME;
        // 询问办理状态或否定取消指令时，先保留待核对的任务。状态分流与回答授权共用同一份意图。
        if (CANCELLED.matcher(s).find() && !ReplyPolicy.preservesTask(text)) return CANCEL;
        if (interrupted && TOPIC.matcher(s).find() && !REFERENCE.matcher(s).find() &&
                !s.matches(".*(?:change (?:it|that) to|make (?:it|that)|i meant|改成|改到|改为|换成).*")) return SWITCH;
        // 比较问句中的“是不是、为什么不是”无需等待整段改口审核。明确说错或改值仍有优先权。
        if (CHANGE.matcher(s).find() || NEGATED_CHANGE.matcher(s).find()
                && !COMPARISON.matcher(s).find()) return CORRECTION;
        return interrupted ? FOLLOW_UP : NORMAL;
    }

    static boolean unfinished(String text) {
        String s = words(text);
        return NOT_DONE.matcher(s).matches() || JOINS.matcher(s).find();
    }

    /** 仅用于弱音且已请求让话的独立短句。丢失音节有时成为孤立辅音，不能把 "bus stop" 当作叫停。 */
    static boolean shortPause(String text) {
        String words=words(text);
        return words.matches("[b-df-hj-np-tv-z] (?:stop|wait|pause|hold on)(?: please)?");
    }

    // 仅在原答已实际让话后使用。短音同音词不能用来清队，也不修写用户原话。
    private static final Pattern WAIT_AFTER_YIELD = Pattern.compile(
            "(?:请听|清停|轻停|蜻蜓)(?:一下|一会儿?)"
            + "|(?:(?:\\p{IsHan}{1,4})[，,、：:] *)?(?:请|先)?等我(?:一下|一会儿?|片刻)[啊吧]?");
    static boolean waitAfterYield(String text) {
        return text.length()<=22 && WAIT_AFTER_YIELD.matcher(text.strip().replaceFirst("[。！!.]+$","")).matches();
    }

    static boolean requestsFloor(String text) {
        TurnIntent action = of(text, true);
        return action==CORRECTION || action==CANCEL || action==PAUSE || action==SWITCH;
    }
}
