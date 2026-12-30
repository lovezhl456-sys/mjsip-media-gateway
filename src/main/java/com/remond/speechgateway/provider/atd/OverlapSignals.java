package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import com.remond.speechgateway.provider.atd.policy.ListeningReport;
import java.util.regex.Pattern;

/** 只给当前播报和当前近端语音投票。ATD 单个 taken 不能清队，旁话提示也不能否决明确要求。 */
final class OverlapSignals {
    private static final long FRESH_MS = 640;
    private static final Pattern ACK = Pattern.compile(
            "(?:嗯|唔|哦|噢|好|对|是|行|啊|的|呢|没错|明白了?|听清了|知道了|我在听|我听着|"
            + "收到|了解了?|可以的|您说|你说|(?:你|您|请)?(?:接着|继续|往下)(?:说|讲)?吧?)+"
            + "|(?:ok|okay|yes|yeah|right|got it|go on|uh huh|mhm|i see)");
    // 短窗可能把起首的鼻音听成代词。只暂缓完整的应声短语，不匹配后面继续提问或否定的内容。
    private static final Pattern UNCERTAIN_ACK=Pattern.compile(
            "[你您嗯恩唔哦噢](?:是的|对的|好的|对啊|是啊|没错|明白了)[啊呀啦吧]?");
    private static final Pattern ASIDE = Pattern.compile(
            "^(?:爸[爸你把给]|妈[妈你把给]|哥哥|姐姐|妹妹|弟弟|宝贝|奶奶|爷爷|你们俩|小朋友|"
            + "(?:mom|dad|honey|sweetheart)\\b)|(?:我还在|我正在|我在)(?:接|打|听)电话");
    private static final Pattern QUESTION = Pattern.compile(
            "[?？]|(?:吗|么|呢|几[点时个]|怎么|哪[里儿个]|什么|可不可以|能不能|有没有|多少)");
    private static final Pattern QUERY_START = Pattern.compile(
            "^(?:那|请问|一般|还|现在)?(?:是否|要不要|需不需要|是不是|应不应该|该不该|能否|可否|如何|需要|必须|应该)");
    private static final Pattern DIRECTED_ASIDE = Pattern.compile(
            "[你您我他她爸妈哥姐弟妹]|帮忙|拿来|过来|这边|那边|电话");
    // 只放宽可逆暂停。“可以”单说、请对方继续和对旁人交代事情仍受保护。
    private static final Pattern CAN_ACTION = Pattern.compile(
            "^可以(?:直接|先|再)?(?:用|带|把|换成|改成|改到|改为|更换|查询|申请|办理|选|预订|预约|提前|延期|修改|取消)");
    private static final Pattern CAN_SOCIAL = Pattern.compile(
            "继续|接着|往下|说|讲|我在听|听着|老师|同学|小朋友|宝贝|阿姨|递给|拿给|开门|关门");
    private static final Pattern ADDRESS = Pattern.compile(
            "^(?:妈妈?|爸爸?|哥哥?|姐姐?|弟弟?|妹妹?|爷爷|奶奶|叔叔|阿姨|外公|外婆|老公|老婆|宝贝|宝宝|小朋友|师傅|师父|老师|司机)");
    // 语气词有多种常见写法。只接受整句应声，后面接新问题时允许改判。
    private static final Pattern CONTINUER = Pattern.compile(
            "[嗯恩唔哦喔噢奥嗷啊额呃诶哎]{1,5}|[嗯恩唔哦喔噢奥嗷啊额呃诶哎好行]{0,5}"
            + "(?:原来如此|(?:原来|就)?是?[这那]样子?|有道理|我?明白了?|我?知道了?|可以的?|"
            + "我?(?:有?在听着?|听着|听见了|听到了|听得见)(?:[你您](?:说|讲)(?:话)?)?|"
            + "(?:等|让)?我(?:再|继续|接着)听(?:下去|[你您](?:说|讲))?|"
            + "(?:你|您|请)?(?:先|接着|继续|往下)(?:说|讲)?)[啊呀呢吧哦喔噢啦哈哇呐哪昂]{0,3}");
    private static final Pattern EARLY_FOREIGN=Pattern.compile("[\\p{IsLatin}\\p{M} '’]{2,15}[.!]?");
    private static final Pattern REVISED=Pattern.compile("[错漏没不未忘改停等但谁何请要想问换帮替让给教把应得该你您]");

    private static final Pattern SELF_REPORT=Pattern.compile(
            "\\p{IsHan}{1,3}我(?:已经)?(?:听|记|抄|写)\\p{IsHan}");

    // 两次短稿都有自述听记的开头，主稿还停在外语音节。两次短稿的语气词或动词可能变化。
    // 只延后一次清队，不据此把短稿写入上下文或确认来电人已听清。
    boolean waitingForResponse(String main,long at,long now,long since) {
        if (!earlierListening || shortAt<=at || at<=since || now<shortAt || now-shortAt>300
                || shortAt-at>360 || now-since>1160 || !EARLY_FOREIGN.matcher(main).matches()
                || shortWords.length()>16 || QUESTION.matcher(shortWords).find()) return false;
        String words=TurnIntent.words(shortWords);
        if (words.length()<4 || REVISED.matcher(words).find() || TurnIntent.requestsFloor(shortWords)) return false;
        return SELF_REPORT.matcher(words).matches() || growing
                && ListeningReport.forming(words.substring(0,words.length()-1));
    }

    // 只推迟可逆停声。首字还在改变，但两路都只报出同一第一人称动作时，不要切开正在播的字。
    // 新动词、否定、疑问或请求立即退出。这里不改变判轮、提交、清队和已暂停的恢复条件。
    private char selfVerb;

    private static char verb(String text) {
        if (text.length()>14 || QUESTION.matcher(text).find()) return 0;
        return ListeningReport.verb(TurnIntent.words(text));
    }

    boolean sameActivity(String main,long at,long now,long since) {
        if (now-since>1100 || !fresh(shortAt,now,since)) return false;
        char brief=verb(shortWords);
        if (brief==0) return false;
        boolean clear=awaitingResponse(shortWords);
        if (at<=since || main.isBlank()) return clear && now-shortAt<=100;
        if (at>now || now-at>440 || verb(main)!=brief) return false;
        if (clear || awaitingResponse(main)) selfVerb=brief;
        return brief==selfVerb;
    }

    static boolean awaitingResponse(String text) {
        return text.length()<=16 && !QUESTION.matcher(text).find()
                && ListeningReport.forming(TurnIntent.words(text));
    }

    private static final Pattern REACTION = Pattern.compile("[我那哦喔噢奥嗯啊]?([这那]样)子?([啊呀哇哈哦噢]?)");
    private static final Pattern LISTENING = Pattern.compile("[那能有嗯恩哦]?我[再在](听着?[啊呀呢]?)?");
    // 已有应声也不能盖住后续的反对意见、缺失条件、听不清或要求重播。
    private static final Pattern FEEDBACK = Pattern.compile(
            "不这样|不那样|不行|不对|不是|不合适|不满意|不同意|不接受|不认可|不需要|不好|错了|"
            + "没(?:有|用|在听|听)|听不|没法|太(?:快|慢|贵)|再听(?:一|两|[0-9])|重(?:播|说|复)");
    private static final Pattern DIRECT_QUERY = Pattern.compile(
            "请问|我是?想问|我问的是|我的意思是|刚才(?:你|您)?(?:讲|说|提到)|请(?:你|您)?告诉我|帮我(?:查|改|订|取消|预约)|"
            + "再说一遍|说慢一点|能不能再讲|接着刚才");
    // 称谓充当主语时，常先转述对方的说法或安排，后面再向电话另一端求证。
    private static final Pattern PERSON_REMARK=Pattern.compile(
            "^(?:说|认为|觉得|听说|告诉我|打算|计划|准备|想|要|需要|的|已经|今年|最近|平时)");
    private static final Pattern EXPLAIN=Pattern.compile(
            "^(?:请|麻烦|您|你|先|再|去|能否|可否){0,5}(?:讲|说|说明|解释|介绍)(?:一?下|一遍|说|讲)?"
            + "(?:这个|具体|操作|整个)?(?:步骤|方法|流程|要求|做法|手续|原因)");
    private static final Pattern ADVICE = Pattern.compile(
            "怎么|如何|适合|应不应该|要不要|推荐|选哪|买什么|送什么|怎么办|需不需要|用什么");
    // 无称呼时，须有明确的现场动作、受话人或针对旁人的询问。
    private static final Pattern IN_ROOM = Pattern.compile(
            "^(?:你们?|麻烦你|请你|快点?|赶紧|过来|帮我|替我)(?:先|去|快点?|过来|顺手|帮我|替我){0,3}"
            + "(?:把.{1,12}(?:拿来|递给|拿给|放到|放回|关上|关一?下|打开|收好|带走)|(?:拿|递|端|送)(?:给我|过来)|去开门)"
            + "|^你们?(?:刚才|刚)?把.{1,10}(?:放|拿|藏|搁)(?:到|在)?哪[里儿]?了?$"
            + "|^(?:你们?|咱们)(?:吃过饭|吃饭|到家|回家|洗完|收拾好|拿到|带齐).{0,12}(?:了吗|没|没有|了没|了吗呀)$"
            + "|(?:有人|人家|外面).{0,5}(?:找你|叫你|等你)$|(?:我正?在|我还在)(?:打|接|听)电话");
    // 仅暂缓称呼开头的现场指令片段。昵称本身不是旁话证据，完整问题仍可立即接管。
    private static final Pattern ADDRESSEE=Pattern.compile("^(?:小|阿|老)\\p{IsHan}(?=你|请你|帮|替|麻烦|过来|把|快|$)");
    private static final Pattern HANDOFF_FRAGMENT=Pattern.compile(
            "^(?:你|请你|麻烦你|过来|快点?|先){0,2}(?:帮|替)?我?(?:吧|[把摆].{0,12})?$");
    // 称呼首字可能在下一份转写中发生变化。只暂缓叫人靠近的未完片段，不凭此把整句判为旁话。
    private static final Pattern CALLING_NEARBY=Pattern.compile(
            "^\\p{IsHan}{2}[，,、：:！! ]+(?:快点?|赶紧)(?:过来)?吧?[!！。.]?$");
    // 称呼与第二人称同时存在，还需有明确的线下行动。不能只看到昵称就忽略后面的真问题。
    private static final String DIRECTION="你们?(?:先|快点?|赶紧)?去";
    private static final Pattern GOING=Pattern.compile(DIRECTION
            +"(?:吃(?:早|午|晚)?饭|休息|睡觉|上课|上班|洗漱|洗手|换衣服|洗澡|开门|接人)[吧啊呀啦]?");
    private static final Pattern HEADING=Pattern.compile(
            "你们?(?:先|快点?|赶紧)?|"+DIRECTION+"(?:吃[早午晚]?|休|睡|上|洗|换衣?|开|接)?");

    private static final Pattern HEARING_FRAGMENT=Pattern.compile("[请行听好]我(?:在听着?|听着)[呀啊]?");
    private static final Pattern MIXED_SYLLABLE=Pattern.compile("[\\p{IsLatin}\\p{M}]{1,5}[是对好嗯]");

    // 称呼后可能只听见“帮我把…”。有明确现场动作且必要的地点、对象已说完，才允许恢复待播正文。
    private static String roomInstruction(String text,String words) {
        var named=ADDRESSEE.matcher(words);
        if (!named.find()) return words;
        String instruction=words.substring(named.end());
        String raw=text.strip();
        // 明确以称呼和停顿开头的祈使句可以省略“你”。“小孩把…”等普通主语不据此判为现场指令。
        if (instruction.startsWith("把") && !QUESTION.matcher(text).find() && raw.length()>named.end()
                && "，,、：:！! ".indexOf(raw.charAt(named.end()))>=0) return "你"+instruction;
        return instruction;
    }

    boolean completeAside(String text) {
        if (text.length()>100 || text.contains("?") || text.contains("？")
                || TurnIntent.unfinished(text) || TurnIntent.requestsFloor(text)
                || !"aside".equals(listener(text))) return false;
        String words=TurnIntent.words(text);
        if (words.length()<5 || words.endsWith("放到") || words.endsWith("递给") || words.endsWith("拿给"))
            return false;
        if (!waitingForRecipient(text)) return true;
        return IN_ROOM.matcher(roomInstruction(text,words)).find();
    }

    static boolean extendsRecipient(String earlier,String text) {
        if (!waitingForRecipient(earlier)) return false;
        String previous=TurnIntent.words(earlier),next=TurnIntent.words(text);
        return next.length()>previous.length() && next.startsWith(previous);
    }

    static boolean waitingForRecipient(String text) {
        if (text.length()>30 || TurnIntent.requestsFloor(text) || QUESTION.matcher(text).find()) return false;
        String words=TurnIntent.words(text);
        if (CALLING_NEARBY.matcher(text.strip()).matches()
                && !DIRECT_QUERY.matcher(words).find() && !FEEDBACK.matcher(words).find()) return true;
        var address=ADDRESSEE.matcher(words);
        return address.find() && (HANDOFF_FRAGMENT.matcher(words.substring(address.end())).matches()
                || HEADING.matcher(words.substring(address.end())).matches())
                && !DIRECT_QUERY.matcher(words).find() && !FEEDBACK.matcher(words).find()
                && !ADVICE.matcher(words).find();
    }

    // 姓名可能被听成同音地名。两路都只说到“称呼 + 帮/替”，先等下一份主稿；
    // 这条证据没有判定旁话的权限，已说出要查什么或请求操作时仍按新请求处理。
    private static final Pattern INCOMPLETE_ADDRESS=Pattern.compile(
            "^(?!麻烦|请你|请您|可否|能否|能不|可以|不能|不要|能帮|我想|我请|需要|你能|您能|现在|直接|能请|能让)"
            + "\\p{IsHan}{2}[帮替]我?(?:(?:拿|递|端|送|带)(?:给|过)?|把)?$");

    private static final Pattern MOVEMENT=Pattern.compile(
            "^\\p{IsHan}{2,3}([帮替])我?(?:拿|递|端|送|带)(?:给我?|过来?)?$");
    private long earlierCall=-1;
    private char earlierVerb;

    // 称呼刚被同音地名覆盖时，允许短稿支持下一次主稿复核。显式问题和改口总能立即接管。
    boolean recentRecipient(String text,long now,long onset) {
        if (!fresh(shortAt,now,onset) || text.length()>20 || TurnIntent.requestsFloor(text)
                || QUESTION.matcher(text).find() || "caller".equals(listener(text))
                || QUESTION.matcher(shortWords).find() || TurnIntent.requestsFloor(shortWords)) return false;
        String main=TurnIntent.words(text), brief=TurnIntent.words(shortWords);
        if (main.length()<3 || main.length()>6 || brief.length()<3) return false;
        // 短稿通常比主稿先补出动作。只跨这一次短稿，保留前一份称呼，等主稿确认受话人。
        if (earlierCall>=onset && now-earlierCall<=640 && now-onset<=1360
                && main.charAt(2)==earlierVerb && !"caller".equals(listener(shortWords))) {
            var movement=MOVEMENT.matcher(brief);
            if (movement.matches() && movement.group(1).charAt(0)==earlierVerb) return true;
        }
        if (main.charAt(2)!=brief.charAt(2)) return false;
        if (waitingForRecipient(shortWords) && "帮替把".indexOf(brief.charAt(2))>=0) return true;
        return now-onset<=1360 && INCOMPLETE_ADDRESS.matcher(brief).matches()
                && INCOMPLETE_ADDRESS.matcher(main).matches();
    }

    // “我听着”可能尚未听全。短暂等下一份主稿，单凭此片段不确认附和。
    boolean hearingFragment(String main,long mainAt,long now,long onset) {
        return recent(now) && "taken".equals(token) && main.length()<=12 && mainAt>onset
                && now>=mainAt && now-mainAt<=360 && !QUESTION.matcher(main).find()
                && HEARING_FRAGMENT.matcher(TurnIntent.words(main)).matches();
    }

    // 给可恢复的短暂停播使用。称呼、语气词、引导对方继续的话都要等更多证据。
    private static final Pattern SOCIAL = Pattern.compile(
            "^(?:[爸妈哥姐弟妹爷奶叔姨喂嗯唔哦噢好对唉哈啊诶哎欸]|[小老阿宝亲]|孩子|同学|老师|师傅|(?:请)?(?:你|您)?(?:先说|说吧|说呀|继续|接着|往下)|"
            + "明白|是的|没错|确实|知道|了解|可以|没事|听着|原来|行行|这样啊|好的|我在听|我听着|收到|挺好|然后呢|是吗|是嘛)");
    private static final Pattern HAN = Pattern.compile("^\\p{IsHan}{2,}");
    private final boolean enabled;
    private long speechAt = -1, extendedAt = -1;
    private long possibleStart = -1, priorSpeech = -1;
    // 仅补查首答刚提交时紧接着的条件追问。称呼、附和、命令及只有条件而无问句的情况排除。
    private static final Pattern CONDITION=Pattern.compile(
            "^(?:那|家里|手边|现在|我|这里){0,2}(?:没有|没带|没找到|买不到|用不了|找不到)[\\p{IsHan}]{1,10}(?:呢|怎么办)$");
    private int protections;
    private String token = "";
    private long through = -1, shortAt = -1;
    private String shortWords = "";
    private boolean growing, earlierListening;
    private long repeatedAt=-1;
    private static final Pattern FOLLOW_UP = Pattern.compile(
            "(?:怎么|为什么|什么|哪[里儿个]|多少|能不能|可不可以|请问|我想|我有|我听|我还|我说|我要)");

    OverlapSignals(boolean enabled) { this.enabled = enabled; }

    void clear() {
        token = shortWords = "";
        through = shortAt = speechAt = extendedAt = possibleStart = priorSpeech = -1;
        earlierCall=-1;
        protections = 0;
        selfVerb=0;
        earlierListening = growing = false;
        repeatedAt=-1;
    }

    boolean shortAsr(String text, long at, long now, long onset) {
        if (!enabled || onset < 0 || at <= onset || at < shortAt || at > now || now-at >= FRESH_MS
                || text.isBlank() || text.length()>100) return false;
        String earlier=TurnIntent.words(wordsAt(now)), current=TurnIntent.words(text);
        // 只有当前说话段内两份不同长度的短稿可以合用，同一时间戳不能累积两票。
        repeatedAt=shortAt>=onset+200 && shortAt-onset<=340 && at-shortAt>=80 && at-shortAt<=200
                && current.equals(earlier) && ReplyPolicy.reviewOpening(shortWords) && ReplyPolicy.reviewOpening(text)
                ? shortAt : -1;
        growing = at>shortAt && earlier.length()>=3 && current.length()>earlier.length()
                && current.startsWith(earlier);
        if (at>shortAt && earlier.length()>=2 && current.length()>=4 && current.length()>earlier.length()
                && current.startsWith(earlier) && !social(current) && informative(current)) extendedAt=at;
        else if (!current.startsWith(earlier) || social(current)) extendedAt=-1;
        earlierCall=-1;
        if (at>shortAt && shortAt>onset && earlier.length()>=3 && "帮替".indexOf(earlier.charAt(2))>=0
                && (waitingForRecipient(shortWords) || INCOMPLETE_ADDRESS.matcher(earlier).matches()
                    && !QUESTION.matcher(shortWords).find() && !TurnIntent.requestsFloor(shortWords))) {
            earlierCall=shortAt;
            earlierVerb=earlier.charAt(2);
        }
        earlierListening=at>shortAt && shortAt>onset && at-shortAt<=300
                && awaitingResponse(shortWords);
        shortWords = text;
        shortAt = at;
        return true;
    }

    String wordsAt(long now) {
        return shortAt >= 0 && now >= shortAt && now-shortAt < FRESH_MS ? shortWords : "";
    }

    /** 只允许一次可撤回的短暂停播。禁止凭这条路径撤销回答或提交文字。 */
    boolean likelyFollowUp(String partial,long now) {
        if (!enabled || shortAt<0 || now<shortAt || now-shortAt>260 || partial.isBlank()
                || partial.length()>100 || defer(now)) return false;
        String a=TurnIntent.words(partial), b=TurnIntent.words(shortWords);
        if (a.length()<3 || b.length()<3 || !FOLLOW_UP.matcher(b).find()
                || ASIDE.matcher(a).find() || ASIDE.matcher(b).find()
                || ACK.matcher(a).matches() || ACK.matcher(b).matches()
                || TurnIntent.unfinished(a) || TurnIntent.unfinished(b)) return false;
        // 两路同一开头。短识别有两次递增覆盖时，允许主识别第三个字尚未稳定。
        int common=growing && b.length()>=4 ? 2 : 3;
        return a.regionMatches(0,b,0,common);
    }

    // 只有已经暂停且判轮确实落后时才读此证据。新短稿必须延续同一说话人的内容。
    long extendedThrough(long after,long now,String main) {
        if (extendedAt<=after || now<extendedAt || now-extendedAt>360 || defer(now)
                || speechAt<0 || main.length()>100 || social(TurnIntent.words(main))) return -1;
        return extendedAt;
    }

    boolean advanced(long after,long transcriptAt) {
        return speechAt>after && Math.max(transcriptAt,shortAt)>after;
    }

    // 仅供暂停投递使用。覆盖时间取自本轮音频，不能把回调到达时间当作新证据。
    record PauseEvidence(String trace,long through,boolean speechOnly) {
        PauseEvidence(String trace,long through) { this(trace,through,false); }
        static final PauseEvidence NONE=new PauseEvidence("",-1);
        static final PauseEvidence SOCIAL=new PauseEvidence("",-2);
    }

    PauseEvidence pauseEvidence(String partial,long mainAt,long now,long since,boolean weak,boolean guard,
                                boolean holding) {
        if (!enabled || since<0) return PauseEvidence.NONE;
        boolean reviewing=defer(now);
        if (reviewing && (weak || protections!=1 || !"third_party".equals(token)
                || now-through<=320)) return PauseEvidence.SOCIAL;
        String main=fresh(mainAt,now,since) && partial.length()<=100 ? TurnIntent.words(partial) : "";
        String brief=fresh(shortAt,now,since) ? TurnIntent.words(shortWords) : "";
        // 主稿与两次递增的短稿都指向一次应声，只有末音有歧义。等一份新证据再决定是否暂停。
        // 已经暂停时不据此恢复，判轮明确接管或出现新词时也不再等待。
        if (guard && !weak && !reviewing && now-since<=960 && now-shortAt<=240
                && !("taken".equals(token) && recent(now))
                && uncertainReaction(partial,mainAt,now,since))
            return PauseEvidence.NONE;
        if (guard && (mainAt>=shortAt && UNCERTAIN_ACK.matcher(main).matches()
                || shortAt>=mainAt && UNCERTAIN_ACK.matcher(brief).matches())) return PauseEvidence.SOCIAL;
        // 同一轮持续发声，主稿和判轮均已印证前面两次短稿。短稿刚过期时不要恢复几帧旧声。
        // NONE 只能维持原有暂停，不能发起暂停、延长上限、接管、清队或影响下一轮。
        if (holding && guard && !weak && !reviewing && repeatedAt>since && now-since<=820
                && mainAt>shortAt && now-shortAt>340 && now-shortAt<=460
                && !main.isEmpty() && main.equals(TurnIntent.words(shortWords))
                && fresh(speechAt,now,since) && speechAt>=since+280)
            return PauseEvidence.NONE;
        if (guard && now-since<=820 && (mainAt>=shortAt ? possibleReaction(partial,main)
                : possibleReaction(shortWords,brief)) && (weak || reviewing
                || !confirmedOpening(main,mainAt,brief,now,since))) return PauseEvidence.SOCIAL;
        if (reviewing) {
            if (social(main) || social(brief)) return PauseEvidence.SOCIAL;
            return reviewAside(main,mainAt,brief,now,since);
        }
        if (pauseSocial(main,mainAt,brief,shortAt) || pauseSocial(brief,shortAt,main,mainAt))
            return PauseEvidence.SOCIAL;
        long words=Math.max(informative(main) ? mainAt : -1, informative(brief) ? shortAt : -1);
        if (words>=0) return new PauseEvidence("responsive_asr",words);
        // 弱音窗口容易混入背景声，必须另有文字。正常语音可以先等一拍主识别。
        if (!weak && fresh(speechAt,now,since)) return new PauseEvidence("responsive_atd",speechAt,
                !recent(now) || !"taken".equals(token) || speechAt!=through);
        return PauseEvidence.NONE;
    }

    // 暂停投递可撤回，不能据此清队。短稿能连续听到相同的代词加实词，且主稿没有分歧，
    // 可以先暂停；不满足时仍需主稿、短稿和发言票共同支持。
    private boolean confirmedOpening(String main,long mainAt,String brief,long now,long since) {
        if (repeatedAt>since && now-since>=360 && now-since<=640 && fresh(shortAt,now,since)
                && (main.isEmpty() || main.equals(brief))) return true;
        if (main.length()!=2 || !main.equals(brief) || mainAt==shortAt || now-since<440
                || speechAt<since+280 || !fresh(speechAt,now,since) || "你您我".indexOf(main.charAt(0))<0)
            return false;
        String tail=main.substring(1);
        return "这那在再听说对好是嗯恩哦啊哎哇哈唔哟呃欸呀嘛呢吧去".indexOf(main.charAt(1))<0
                && !ACK.matcher(tail).matches() && !CONTINUER.matcher(tail).matches();
    }

    // 短窗里鼻音容易变成代词。代词开头且只剩一个字、或还在组成应声时，
    // 先保留原播放。这里只筛选可逆暂停，不能授权清队，也不把残句写成确认过的附和。
    private static boolean possibleReaction(String raw,String words) {
        if (words.isEmpty() || words.length()>8 || raw.indexOf('?')>=0 || raw.indexOf('？')>=0
                || FEEDBACK.matcher(words).find() || TurnIntent.requestsFloor(words)) return false;
        if (REACTION.matcher(words).matches() || LISTENING.matcher(words).matches()) return true;
        if (words.length()<2 || "你您我".indexOf(words.charAt(0))<0) return false;
        String tail=words.substring(1);
        if (ACK.matcher(tail).matches() || CONTINUER.matcher(tail).matches()) return true;
        return words.length()==2 && "问想要能请需先得没不别停错说改".indexOf(words.charAt(1))<0;
    }

    private static boolean pauseSocial(String words,long at,String other,long otherAt) {
        if (!social(words)) return false;
        if (!words.startsWith("可以")) return true;
        // 较早一路还只有“可以”，另一路已覆盖更多音频且延续原文时，用完整片段判别。
        String text=otherAt>at && other.startsWith(words) ? other : words;
        return !CAN_ACTION.matcher(text).find() || CAN_SOCIAL.matcher(text).find()
                || DIRECTED_ASIDE.matcher(text).find();
    }

    // 两路识别也可能听见同一句旁话。还须有问句线索，且没有称呼、转述或对他人的指令。
    // 原来的 third_party 投票不清除。后到的保护信号仍立即恢复，证据过期不续时。
    private PauseEvidence reviewAside(String main,long mainAt,String brief,long now,long since) {
        if (DIRECTED_ASIDE.matcher(main).find() || DIRECTED_ASIDE.matcher(brief).find()) return PauseEvidence.SOCIAL;
        if (mainAt<=through || !informative(main)) return PauseEvidence.NONE;
        boolean newer=shortAt>mainAt && informative(brief);
        if (newer && !brief.startsWith(main)) return PauseEvidence.NONE;
        String words=newer ? brief : main;
        if (!QUESTION.matcher(words).find() && !QUERY_START.matcher(words).find()) return PauseEvidence.NONE;
        if (speechAt>through && fresh(speechAt,now,since)) return new PauseEvidence("responsive_atd",speechAt);
        if (newer && brief.length()>main.length()) return new PauseEvidence("responsive_asr",shortAt);
        return PauseEvidence.NONE;
    }

    private static boolean fresh(long at,long now,long since) {
        return at>=since+140 && now>=at && now-at<=340;
    }

    // 只让完整的短问句缩短等待。必须另有新近的发声投票或两路同文，不能凭一条短稿清队。
    boolean compactQuestion(String partial,long mainAt,long now,long since) {
        if (defer(now)) return false;
        String main=fresh(mainAt,now,since) && partial.length()<=24 ? TurnIntent.words(partial) : "";
        String brief=fresh(shortAt,now,since) && shortWords.length()<=24 ? TurnIntent.words(shortWords) : "";
        if (!main.isEmpty() && !brief.isEmpty() && !main.equals(brief)) return false;
        return directQuestion(main.isEmpty() ? brief : main)
                && (fresh(speechAt,now,since) || !main.isEmpty() && main.equals(brief));
    }

    static boolean directQuestion(String words) {
        if (words.length()>12 || !informative(words) || social(words)) return false;
        // “那么、这么”中的单字不构成问句证据，语气词需要位于末尾。
        var clue=QUESTION.matcher(words);
        while (clue.find()) {
            if (clue.group().length()>1 || clue.end()==words.length() && !"么".equals(clue.group())) return true;
        }
        return false;
    }

    // speak 只说明近端有语音。它不能解除旁话保护，也不参与正式让话。
    boolean provisional(String partial,long mainAt,long now,long onset) {
        if (!enabled || speechAt<=onset || now<speechAt || now-speechAt>400 || defer(now)) return false;
        String main=mainAt>onset && now>=mainAt && now-mainAt<=340 && partial.length()<=100
                ? TurnIntent.words(partial) : "";
        String brief=shortAt>onset && now>=shortAt && now-shortAt<=300 ? TurnIntent.words(shortWords) : "";
        if (social(main) || social(brief)) return false;
        return informative(main) || informative(brief);
    }

    private static boolean informative(String text) {
        return HAN.matcher(text).find() && !TurnIntent.unfinished(text);
    }

    // 起声后的短稿还缺末字，且检测器已给出让话票。只申请一次短复核，不给附和结论。
    boolean pendingAcknowledgement(String main,long mainAt,long now,long onset) {
        if (!recent(now) || !"taken".equals(token) || mainAt<=onset || now<mainAt || now-mainAt>=FRESH_MS
                || main.length()>16 || main.indexOf('？')>=0 || main.indexOf('?')>=0) return false;
        String words=TurnIntent.words(main);
        // 极短鼻音可能先输出混合文字。仅当同段更新的短识别已经给出完整应声时，给主识别一次追平机会。
        if (shortAt>mainAt && fresh(shortAt,now,onset) && now-shortAt<=240
                && possibleAcknowledgement(shortWords) && MIXED_SYLLABLE.matcher(words).matches()) return true;
        if (words.isEmpty() || words.length()>4) return false;
        var part=UNCERTAIN_ACK.matcher(words);
        if (part.matches() || !part.hitEnd()) return false;
        if (shortAt>mainAt && fresh(shortAt,now,onset)
                && ("caller".equals(listener(shortWords)) || TurnIntent.requestsFloor(shortWords))) return false;
        return true;
    }

    static boolean sameResponse(String main,String shortText) {
        if (main.length()>18 || shortText.length()>18 || shortText.indexOf('？')>=0
                || shortText.indexOf('?')>=0 || TurnIntent.requestsFloor(shortText)) return false;
        String full=TurnIntent.words(main), quick=TurnIntent.words(shortText);
        return full.length()>=4 && quick.length()==full.length() && full.regionMatches(1,quick,1,full.length()-1)
                && (ACK.matcher(full).matches() || CONTINUER.matcher(full).matches())
                && "没不别否无未勿".indexOf(quick.charAt(0))<0 && !FEEDBACK.matcher(quick).find()
                && !DIRECT_QUERY.matcher(quick).find();
    }

    static boolean incompleteStatement(String text) {
        if (text.length()>8 || QUESTION.matcher(text).find() || TurnIntent.requestsFloor(text)) return false;
        String words=TurnIntent.words(text);
        return words.length()==2 && (words.charAt(0)=='我' || words.charAt(0)=='咱')
                && Character.UnicodeScript.of(words.charAt(1))==Character.UnicodeScript.HAN;
    }

    // 来电人报告自己已经听懂或记下，只认第一人称完成句，不从片段、疑问或否定推断。
    static boolean listeningReport(String text) {
        return text.length()<=24 && !QUESTION.matcher(text).find() && ListeningReport.complete(TurnIntent.words(text));
    }

    static boolean waitingReport(String text) {
        if (text.length()>24 || QUESTION.matcher(text).find()) return false;
        String words=TurnIntent.words(text);
        return ListeningReport.complete(words) || ListeningReport.completedFeedback(words,CONTINUER);
    }

    static boolean completeReaction(String text) {
        if (text.length()>14 || text.contains("？") || text.contains("?")) return false;
        String words=TurnIntent.words(text);
        if (words.contains("听") && LISTENING.matcher(words).matches()) return true;
        if (QUESTION.matcher(text).find())return false;
        var response=REACTION.matcher(words);
        return response.matches() && !response.group(2).isEmpty();
    }

    static boolean possibleAcknowledgement(String text) {
        return text.length()<=16 && !text.contains("？") && !text.contains("?")
                && UNCERTAIN_ACK.matcher(TurnIntent.words(text)).matches();
    }

    private static boolean social(String text) {
        return !text.isEmpty() && (ACK.matcher(text).matches() || ASIDE.matcher(text).find()
                || SOCIAL.matcher(text).find());
    }

    boolean condition(String text,long mainAt,long now,long onset,boolean complete) {
        if (protections!=0 || possibleStart<=onset || possibleStart-onset>640
                || mainAt<onset+540 || shortAt<onset+540 || Math.abs(mainAt-shortAt)>320
                || now<mainAt || now-mainAt>(complete ? 340 : 560) || now<shortAt || now-shortAt>400
                || text.length()>24 || shortWords.length()>24) return false;
        String main=TurnIntent.words(text), brief=TurnIntent.words(shortWords);
        if (!CONDITION.matcher(brief).matches() || social(main) || social(brief)) return false;
        if (main.equals(brief)) return true;
        return !complete && main.length()>=4 && brief.startsWith(main) && shortAt>mainAt;
    }

    // 弱读的语气词可能成为代词，“在/再”也常混淆。仅认可本段近期两路转写共同支持的完整短应声。
    boolean agreedReaction(String main,long mainAt,long now,long onset) {
        if (mainAt<=onset || shortAt<=onset || Math.abs(mainAt-shortAt)>320
                || now<mainAt || now-mainAt>=FRESH_MS || now<shortAt || now-shortAt>=FRESH_MS
                || main.length()>16 || shortWords.length()>16 || main.matches(".*[?？].*")
                || shortWords.matches(".*[?？].*")) return false;
        String a=reactionForm(main,mainAt<shortAt);
        if (a.isEmpty()) return false;
        if (a.equals(reactionForm(shortWords,shortAt<mainAt))) return true;
        // 两次短稿同前缀递增，末字偶尔把语气词写成同音实词。只接受更新、完整的主稿，
        // 不改写原文，不用短稿推翻否定、疑问、重播或叫停。
        if (!growing || mainAt<=shortAt || "听".equals(a)) return false;
        String full=TurnIntent.words(main);
        return uncertainEnding(full.substring(0,full.length()-1),TurnIntent.words(shortWords));
    }

    // 判轮可能比下一次主稿早几帧。仅在两次短稿递增、主稿仍是同一个应声前缀时等一次。
    // 此处只识别待补的末字，不能据此把问句或否定当成附和。
    boolean pendingReaction(String main,long mainAt,long now,long onset) {
        return "taken".equals(token) && recent(now) && shortAt<=through
                && uncertainReaction(main,mainAt,now,onset);
    }

    private boolean uncertainReaction(String main,long mainAt,long now,long onset) {
        if (!growing || mainAt<=onset || shortAt<=mainAt || shortAt-mainAt>320
                || now<shortAt || now-shortAt>320 || now-mainAt>=FRESH_MS || main.length()>16
                || shortWords.length()>16 || main.matches(".*[?？].*") || shortWords.matches(".*[?？].*")) return false;
        String words=TurnIntent.words(main);
        var prefix=REACTION.matcher(words);
        return prefix.matches() && prefix.group(2).isEmpty() && uncertainEnding(words,TurnIntent.words(shortWords));
    }

    private static boolean uncertainEnding(String stem,String brief) {
        return brief.length()==stem.length()+1 && brief.startsWith(stem)
                && "哎唉诶嗳欸爱".indexOf(brief.charAt(stem.length()))>=0;
    }

    // 仅允许覆盖较短的一路缺少句尾。较新一路必须已经听全。
    private static String reactionForm(String text,boolean earlier) {
        String words=TurnIntent.words(text);
        var response=REACTION.matcher(words);
        if (response.matches() && (earlier || !response.group(2).isEmpty())) return response.group(1);
        var listening=LISTENING.matcher(words);
        return listening.matches() && (earlier || listening.group(1)!=null) ? "听" : "";
    }

    // 正文还没开口时，只有明确交回发言权的整句才能沿用“继续”。不能把同意办理、追问混成附和。
    boolean cedesTurn(String text) {
        if (text.isBlank() || text.length()>24 || QUESTION.matcher(text).find()) return false;
        if (TurnIntent.of(text,true)==TurnIntent.RESUME) return true;
        if (speechHandoff(text)) return true;
        // 起首音节有时被重复识别。去掉一次完全重复的前缀后，仍须整句交回发言权。
        // 只用于判轮，不改动转写，不把否定、数字或后续提问从上下文里删掉。
        String words=TurnIntent.words(text);
        for (int n=1;n<=3 && n*2<words.length();n++) {
            if (words.regionMatches(0,words,n,n) && speechHandoff(words.substring(n))) return true;
        }
        return false;
    }

    private boolean speechHandoff(String text) {
        return (text.contains("说") || text.contains("讲")) && "ack".equals(listener(text));
    }

    static boolean askingAboutSomeone(String text) {
        if (text.isBlank() || text.length()>100) return false;
        String raw=text.strip();
        var title=ADDRESS.matcher(raw);
        if (!title.find() || title.end()>=raw.length()) return false;
        // 带招呼停顿或第二人称的现场问句仍可能是在问身边人。
        String tail=raw.substring(title.end());
        if ("，,、：:！! ".indexOf(tail.charAt(0))>=0 || tail.startsWith("你") || tail.startsWith("您")) return false;
        String words=TurnIntent.words(tail);
        return ADVICE.matcher(words).find()
                || PERSON_REMARK.matcher(words).find()
                    && (QUESTION.matcher(tail).find() || DIRECT_QUERY.matcher(words).find());
    }

    // 播报中的文字证据可以覆盖单个 taken。识别常删掉称呼后的逗号，仍须区分“妈妈”和“妈妈的生日”。
    String listener(String text) {
        if (text.isBlank() || text.length()>100) return "";
        String words=TurnIntent.words(text);
        if (ACK.matcher(words).matches() || CONTINUER.matcher(words).matches()
                || listeningReport(text)) return "ack";
        if (DIRECT_QUERY.matcher(words).find()) return "caller";
        String instruction=roomInstruction(text,words);
        if (!instruction.equals(words) && GOING.matcher(instruction).matches()
                && !QUESTION.matcher(text).find()) return "aside";
        if (IN_ROOM.matcher(instruction).find() && !ADVICE.matcher(instruction).find()
                && !FEEDBACK.matcher(instruction).find() && !TurnIntent.requestsFloor(instruction)) return "aside";
        var title=ADDRESS.matcher(words);
        if (title.find()) {
            String tail=words.substring(title.end());
            String raw=text.strip();
            boolean vocative=raw.length()>title.end() && "，,、：:！! ".indexOf(raw.charAt(title.end()))>=0;
            if (TurnIntent.requestsFloor(text) && !DIRECTED_ASIDE.matcher(tail).find()
                    && !tail.startsWith("不是")) return "caller";
            if ((!vocative && ADVICE.matcher(tail).find())
                    || askingAboutSomeone(text)
                    || (title.group().startsWith("师") || title.group().equals("老师"))
                        && (TurnIntent.requestsFloor(text) || QUESTION.matcher(tail).find()
                            || ADVICE.matcher(tail).find() || EXPLAIN.matcher(tail).find())) return "caller";
            return "aside";
        }
        if (TurnIntent.requestsFloor(text) || QUESTION.matcher(words).find() || FEEDBACK.matcher(words).find()
                || ADVICE.matcher(words).find() || CAN_ACTION.matcher(words).find())
            return "caller";
        return "";
    }

    boolean observe(String next, long end, long now, long onset) {
        if (!enabled || onset < 0 || end <= onset || end > now || now-end >= FRESH_MS) return false;
        if ("speak".equals(next)) {
            priorSpeech=possibleStart;
            possibleStart=end;
        }
        if ("speak".equals(next) || "taken".equals(next)) speechAt=end;
        if ("backchannel".equals(next) || "third_party".equals(next)) protections++;
        if ("silent".equals(next) || "backchannel".equals(next) || "third_party".equals(next)) speechAt=-1;
        switch (next) {
            case "taken", "backchannel", "third_party" -> {
                through = end;
                token = next;
                return true;
            }
            case "resumed" -> clear();
            default -> { }
        }
        return false;
    }

    private boolean recent(long now) { return through >= 0 && now >= through && now-through < FRESH_MS; }

    // 只有覆盖了末声的短转写才可与主稿互证。旧片段不能替后续话语作决定。
    boolean confirmsStatement(String text,long voicedThrough) {
        if (!enabled || shortAt<voicedThrough || shortWords.isBlank() || text.length()>100) return false;
        String main=TurnIntent.words(text);
        return main.length()>=3 && !social(main) && main.equals(TurnIntent.words(shortWords));
    }

    boolean urgent(long now,long since) {
        return enabled && since>=0 && fresh(speechAt,now,since) && fresh(shortAt,now,since)
                && !defer(now);
    }

    // 仅 speak 时，两个紧邻的 320 ms 判轮窗口都须覆盖这一段近端发声。
    boolean repeatedSpeech(long since) {
        return priorSpeech>=since+140 && speechAt==possibleStart && speechAt-priorSpeech==320;
    }

    boolean defer(long now) {
        return recent(now) && ("backchannel".equals(token) || "third_party".equals(token));
    }

    // 只有转写也支持才将临时保护变为附和或旁话。未知长发言仍沿用原来的兜底。
    String classify(String text, long now) {
        if (!defer(now) || text.isBlank() || text.length()>100) return "";
        String words=TurnIntent.words(text);
        if ("backchannel".equals(token) && ACK.matcher(words).matches()) return "ack";
        if ("third_party".equals(token) && ASIDE.matcher(words).find()) return "aside";
        return "";
    }

    boolean question(String text,long now) {
        return supportsTake(text,now) && QUESTION.matcher(text).find();
    }

    boolean supportsTake(String text, long now) {
        if (!recent(now) || !"taken".equals(token) || text.isBlank() || text.length()>100) return false;
        String words=TurnIntent.words(text);
        return words.length()>=3 && !TurnIntent.unfinished(words) && !ACK.matcher(words).matches()
                && !ASIDE.matcher(words).find();
    }
}
