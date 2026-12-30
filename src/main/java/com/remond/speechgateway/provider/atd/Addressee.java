package com.remond.speechgateway.provider.atd;

import java.util.regex.Pattern;

/** 仅做当前播放轮的受话人判别。称呼本身、声纹和相同话题均不能单独判定旁话。 */
final class Addressee {
    enum Target { ASSISTANT, BYSTANDER, UNKNOWN }
    private static final Pattern VOCATIVE=Pattern.compile(
        "^(?:小|老)[一-龥](?=你|您|麻烦|帮|先|去|请|快|把|别|等|过来|拿|看|给|关|开|接|递|放|收|倒|带|记|让)");
    private static final Pattern ROOM=Pattern.compile(
        "^(?:你|您)?(?:能不能|能|麻烦|请|快|先|顺便|过来|帮我|帮忙|替我|给我|去|把|将|一下|再){0,5}"
        +"(?:拿|取|递|放|关|搬|送|端|倒|收|挪|开门|开窗|过来|接电话|小声|别吵|别说话|等我|看着|照顾|让开)"
        +"|^(?:你|您|请|麻烦|帮我|替我|给我|先|把|将){0,5}(?:把|将).{1,12}(?:拿|递|放|关|搬|送|收|挪|带)");
    private static final Pattern DIRECT=Pattern.compile(
        "^(?:请问|我想问|我问的是|我的意思是|刚才你说|你刚说|你刚才|帮我查|请继续|客服|助手)"
        +"|(?:你|您)(?:先|请|帮我){0,2}(?:把|将)(?:语速|播报速度|播放速度)"
        +"|(?:怎么|如何|应该|合适|是否|可以吗|能不能解释|还是说|有什么建议|什么时候|告诉我|多少钱|为什么)");
    private static final String NAME="^(?:小|老)[一-龥]";
    private static final String POLITE="(?:请|麻烦)(?:你|您)?(?:先|快)?";
    private static final String NAMED_REQUEST=NAME+"(?:"+POLITE+"|(?:你|您)?(?:先|快|请|麻烦)?)";
    private static final Pattern POLITE_OPENING=Pattern.compile(NAME+POLITE+"(?:把|将)?$");
    private static final Pattern PENDING=Pattern.compile(NAMED_REQUEST+"(?:帮|替|给)我?(?:把|将)?$");
    enum Fragment { NONE, OPENING, OBJECT }
    private static final Pattern NAMED_PRONOUN=Pattern.compile(NAME+"(?:你|您)[一-龥]{0,2}$");
    private static final Pattern NAMED_OBJECT=Pattern.compile(
        NAMED_REQUEST+"(?:(?:帮|替|给)我)?(?:把|将)([一-龥]{1,12})$");
    private static final Pattern CLEAR_ACTION=Pattern.compile(
        "改成|取消|接着说|重说|讲一遍|解释|翻译|总结|查一下|算一下|再说|停下|暂停|继续|一下吗|[吗呢]$");

    // “称呼 + 你”之后的短稿可能有同音字。“把”字句还需等后面的动词。两种片段都不能直接判为旁话。
    static Fragment fragment(String text) {
        if (text.length()>20) return Fragment.NONE;
        String words=TurnIntent.words(text);
        if (CLEAR_ACTION.matcher(words).find() || DIRECT.matcher(words).find()) return Fragment.NONE;
        if (NAMED_OBJECT.matcher(words).matches()) return Fragment.OBJECT;
        return PENDING.matcher(words).matches() || NAMED_PRONOUN.matcher(words).matches()
                || POLITE_OPENING.matcher(words).matches()
                ? Fragment.OPENING : Fragment.NONE;
    }

    static boolean extendsObject(String earlier,String text) {
        if (fragment(earlier)!=Fragment.OBJECT) return false;
        String previous=TurnIntent.words(earlier),next=TurnIntent.words(text);
        if (next.length()<=previous.length()) return false;
        if (next.startsWith(previous)) return true;
        // 受词刚有一个字时，主识别可能按后续音节修正同音字。称呼和“把/将”之前的内容必须完全一致。
        var object=NAMED_OBJECT.matcher(previous);
        return object.matches() && object.group(1).length()==1
                && next.regionMatches(0,previous,0,object.start(1));
    }

    private static final Pattern FOLLOW_UP=Pattern.compile(
        "(?:多大|多少|多久|多远|多高|多宽|哪种|哪个|几人|几位|什么尺寸|怎么选)(?:比较|才|更)?(?:好|合适|够用|够|好些|好点|可以|呢|啊|呀|点)?$");
    private static final Pattern SHIFT=Pattern.compile(
        "换(?:成)?(?:我|他|她|个人|人)(?:来(?:说|听|讲)|来?接(?:听|(?:一下)?电话))"
        +"|把电话给|我让.{1,5}接电话");
    private static final Pattern NO_SHIFT=Pattern.compile(
        "(?:不(?:要|用|必|想|能|需要)?|别|无需|没有|没)(?:再|急着|去)?$");
    private static final Pattern CORRECT=Pattern.compile("^(?:不对|不是这个|我说错了|说错了|改成|换成|更正一下|先别说|别说了)");
    private Addressee() {}
    static boolean handoff(String text) { return handoffWords(TurnIntent.words(text)); }

    // 逐个核对，避免“不要换人接听”误清参考，也保留随后明确改口的机会。
    private static boolean handoffWords(String words) {
        var candidate=SHIFT.matcher(words);
        while (candidate.find()) {
            int start=candidate.start();
            if (!NO_SHIFT.matcher(words).region(Math.max(0,start-6),start).find()) return true;
        }
        return false;
    }

    static boolean urgent(String text) {
        return TurnIntent.of(text,true)==TurnIntent.PAUSE || CORRECT.matcher(TurnIntent.words(text)).find();
    }

    static Target infer(String text,String question,String heard,boolean other) {
        if (text.isBlank() || text.length()>100) return Target.UNKNOWN;
        String words=TurnIntent.words(text);
        if (handoffWords(words) || urgent(words) || DIRECT.matcher(words).find()) return Target.ASSISTANT;
        var title=VOCATIVE.matcher(words);
        boolean named=title.find();
        String command=named ? words.substring(title.end()) : words;
        if (ROOM.matcher(command).find()) {
            if (named) return Target.BYSTANDER;
            if (other && !connected(words,question,heard)) return Target.BYSTANDER;
        }
        if (!named && !question.isBlank() && FOLLOW_UP.matcher(words).find()) return Target.ASSISTANT;
        if (connected(words,question,heard) && (words.endsWith("呢") || words.endsWith("吗")
                || words.startsWith("那") || words.startsWith("还有"))) return Target.ASSISTANT;
        return Target.UNKNOWN;
    }

    private static boolean connected(String words,String question,String heard) {
        for (int i=0;i+3<=words.length();i++) {
            String phrase=words.substring(i,i+3);
            if (question.contains(phrase) || heard.contains(phrase)) return true;
        }
        return false;
    }
}
