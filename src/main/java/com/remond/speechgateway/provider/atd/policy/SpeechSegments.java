package com.remond.speechgateway.provider.atd.policy;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** 只从已出现的边界分段，句末和换气点分别判定，不采用未来的文字修订已有分句。 */
final class SpeechSegments {
    enum Rate { NORMAL, SLOW, ADDRESS }
    private static final Pattern SLOW = Pattern.compile(
            "(?:慢慢地?|慢(?:一些|一点儿?|点儿?|些)|放慢(?:一下)?(?:语速|速度)?)(?:地)?(?:播报|说|念|读|报|讲)"
            + "|(?:播报|说|读|讲|报|念)(?:得|的)?慢(?:一?点儿?|一?些)"
            + "|放慢(?:一下)?语速|语速(?:请|再)?慢(?:一?点儿?|一?些)"
            + "|(?:^|请|麻烦你|能不能)慢(?:一?点儿?|一?些)(?:吧|好吗|可以吗)?$");
    private static final Pattern NORMAL = Pattern.compile(
            "(?:恢复|按|用)(?:正常|原来)(?:的)?(?:速度|语速)|正常(?:说|读|播|讲)|(?:讲|说|念|读)(?:得)?快一?点");
    private static final Pattern DENY = Pattern.compile(
            "(?:不要|不用|别|不必|不需要|无需|没有让|没让|等我|我来|我会|我要|我想|我先|让我|他在|她在|他说|她说)(?:你|您|再|给我|刻意|那么|这样|这么){0,4}$");
    private static final Pattern ADDRESS = Pattern.compile("地址|门牌|街道|住址");
    private static final Pattern LOCATION = Pattern.compile(
            "(?:地址|住址|门牌)(?!不|没|待)|(?:大道|街道|大街|街|路|巷|弄)(?=[零〇一二三四五六七八九十百千两幺0-9]+号)");
    private static final Pattern HOUSE = Pattern.compile("[零〇一二三四五六七八九十百千两幺0-9]+号");
    private static final Pattern END = Pattern.compile("[。？！?!，；\\n]");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]");
    private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
    private static final Pattern FILLER = Pattern.compile(
            "(?i)[\\s,，。.!！?？]*(?:好的?|嗯+|啊+|哦+|没问题|稍等(?:一下)?|请稍等|我看一下|让我想想|收到|明白了?"
            + "|ok(?:ay)?|sure|well|um+|uh+|all right|of course|just a moment|one moment|hold on"
            + "|let me (?:check|think|see|look)|i see|got it|no problem|thanks?)[\\s,，。.!！?？]*");
    private static final Pattern LEAD_BREAK = Pattern.compile("[、：]|(?=但是|不过|因为|所以|而且|否则|这样就|并且|同时还|也可以|然后再)");
    private static final Pattern OPEN = Pattern.compile(
            "如果|只要|假如|要是|虽然|不但|之所以|万一|只有|不管|即使|由于|除非|无论|(?:并不|不是|不|也|和|或|但|就|才|为|的|是|把|能|会|还|说|让|向|用|给|在|到|从|要|想|去|等)$");
    private static final Pattern LIST_INTRO = Pattern.compile("如下|以下|包括|比如|例如|有几|准备|第一|主要有|建议|可以这样|这么做|几件事|几个方面|几种|分几|注意事项");
    private static final Pattern PROTECTED = Pattern.compile(
            "[0-9零〇一二三四五六七八九十百千万亿幺两]+[、.．]|[0-9<>@/＝=“”「」『』【】()（）《》〈〉\"]|"
            + "订单|密码|验证码|银行卡|身份证|地址|电话|账号|预约|联系方式|网址|(?i:https?)");
    private static final Pattern ROLE = Pattern.compile("(?i)^\\s*(?:assistant|system|user|助手|系统|用户)\\s*[:：]\\s*");
    private static final Pattern ABBREVIATION = Pattern.compile("(?i).*(?:\\b(?:mr|mrs|ms|dr|e\\.g|i\\.e|etc)|\\b[a-z])\\.$");
    private static final String OPENERS = "“‘「『【《〈（([\"";
    private static final String CLOSERS = "”’」』】》〉）)]\"";

    static Rate rate(String request) {
        Rate answer = Rate.NORMAL;
        for (String part : request.replaceAll("\\s+","").split("[,，。！？!?\\n；;]")) {
            int last = -1;
            var fast = NORMAL.matcher(part);
            while (fast.find()) {
                answer = Rate.NORMAL;
                last = fast.end();
            }
            var slow = SLOW.matcher(part);
            while (slow.find()) {
                if (slow.start()<last) continue;
                if (DENY.matcher(part.substring(0,slow.start())).find()) answer = Rate.NORMAL;
                else answer = ADDRESS.matcher(part).find() ? Rate.ADDRESS : Rate.SLOW;
            }
        }
        return answer;
    }

    static boolean location(String part) { return LOCATION.matcher(part).find(); }

    static boolean hasWords(String text) { return WORD.matcher(text).find(); }

    static List<String> single(String text) {
        return text.length()<=1500 && hasWords(text) ? List.of(text) : List.of();
    }

    // 复述也必须等整段授权。只在普通建议中，沿第一处独立语义停顿拆给合成器。
    static List<String> approvedRestatement(String body) {
        if (body.length()<29 || body.length()>1500 || location(body) || Safety.violation(body)!=null
                || PROTECTED.matcher(body).find() || !body.matches("[\\p{IsHan}，。！；、]+"))
            return single(body);
        var cuts=boundaries(body,false,true);
        for (int at:cuts) {
            if (at<10) continue;
            if (at>36 || body.length()-at<9) break;
            String first=body.substring(0,at),rest=body.substring(at);
            if (OPEN.matcher(first.substring(0,at-1)).find()
                    || first.matches(".*[数十百千万亿零〇幺两一二三四五六七八九不没否别勿禁未].*")
                    || first.endsWith("、") || !hasWords(rest) || filler(rest)
                    || rest.matches("^(?:但|不过|而|才|就|或者|否则|如果|除非|再说|也就是).*"))
                break;
            return List.of(first,rest);
        }
        return single(body);
    }

    /** 仅在整段通过授权以后拆分长流程说明。只交给合成器，禁止用于流式放行或草稿预览。 */
    static List<String> approvedExplanation(String text) {
        if (text.length()<26 || text.length()>1500 || location(text) || Safety.violation(text)!=null)
            return single(text);
        var ends=boundaries(text,false,true);
        if (ends.isEmpty()) return single(text);
        int end=ends.getFirst();
        if (end<9 || end>32 || text.length()-end<8) return single(text);
        String first=text.substring(0,end),rest=text.substring(end);
        // 必须是完整的自然停顿。保留数字、否定、条件、引语和显式格式原有的整体核对方式。
        if (!first.matches("[\\p{IsHan}]+[，；。]") || OPEN.matcher(first.substring(0,end-1)).find()
                // 高频副词里的“一”不表示数量。其余数字、量词和否定仍保持整段。
                || first.replaceAll("一般|一并|一起","").matches(".*[数十百千万亿零〇幺两一二三四五六七八九不没否别勿禁未].*")
                || rest.matches("^(?:但|不过|除非|而非|还是|才|否则|如果|或|才能).*")
                || !hasWords(rest) || filler(rest)) return single(text);
        return List.of(first,rest);
    }

    /** 不把思考、工具载荷或未闭合标签当作用户可听内容。 */
    static String body(String raw) {
        StringBuilder visible = new StringBuilder();
        var hidden = new ArrayDeque<String>();
        for (int i=0;i<raw.length();) {
            if (raw.charAt(i)!='<') {
                if (hidden.isEmpty()) visible.append(raw.charAt(i));
                i++;
                continue;
            }
            int end = raw.indexOf('>',i+1);
            if (end<0) break;
            String tag = raw.substring(i+1,end).strip().toLowerCase(Locale.ROOT);
            // 关闭标签必须与最近的开始标签相符，不能由工具输出提前结束思考区。
            if (tag.startsWith("/")) {
                if (!hidden.isEmpty() && tag.substring(1).equals(hidden.peek())) hidden.pop();
            } else if (!tag.endsWith("/")) {
                hidden.push(tag.split("\\s+",2)[0]);
            }
            i = end+1;
        }
        return ROLE.matcher(visible).replaceFirst("").strip();
    }

    static boolean filler(String value) {
        return !hasWords(value) || FILLER.matcher(value).matches() || Safety.assent(value);
    }

    /** 最多看第一个自然停顿后十二个字符；缺少后文时不猜测首句能否独立成段。 */
    private static int naturalHead(String text) {
        // 下一句不能给前一句凑出足够长的尾部，已经提交的首段因此保持稳定。
        var stop=END.matcher(text);
        if (stop.find()) text=text.substring(0,stop.start());
        var it = LEAD_BREAK.matcher(text).region(0, Math.min(36,text.length()));
        while (it.find()) {
            int end = it.end();
            if (end<9 || end>32 || text.length()<end+5) continue;
            String left = text.substring(0,end);
            if (PROTECTED.matcher(text.substring(0,end+4)).find() || location(left)) return 0;
            if (HAN.matcher(left).results().count()<8 || filler(left)) continue;
            if (!text.substring(end,end+2).matches("\\p{IsHan}{2}")
                    || HAN.matcher(text.substring(end,Math.min(text.length(),end+12))).results().count()<5) continue;
            if (left.endsWith("：")) {
                if (LIST_INTRO.matcher(left).find()) continue;
            } else if (left.endsWith("、")) {
                if (!left.substring(0,end-1).matches(".*[、：].*")) continue;
            } else if (!left.matches("\\p{IsHan}+") || OPEN.matcher(left).find()) continue;
            return end;
        }
        return 0;
    }

    static String preview(String raw, boolean lead) {
        if (raw.isBlank()) return "";
        String text = raw.stripLeading();
        if (ROLE.matcher(text).find()) return "";
        int end = lead ? naturalHead(text) : 0;
        if (end==0) {
            List<Integer> ends = boundaries(text,false,true);
            if (ends.isEmpty()) return "";
            end = ends.get(0);
        }
        if (end>80) return "";
        String first = text.substring(0,end);
        return filler(first) || PROTECTED.matcher(first).find() || location(first) ? "" : first;
    }

    /** 统一用音频授权前的分句边界，不截取门牌、时间、小数或括号/引语内部。 */
    private static List<Integer> boundaries(String text, boolean onlyComplete, boolean finished) {
        List<Integer> ends = new ArrayList<>();
        var quotes = new ArrayDeque<Character>();
        int from = 0;
        for (int i=0;i<text.length();i++) {
            char c = text.charAt(i);
            if (!quotes.isEmpty() && c==quotes.peek()) {
                quotes.pop();
                continue;
            }
            int opening = OPENERS.indexOf(c);
            if (opening>=0) {
                quotes.push(CLOSERS.charAt(opening));
                continue;
            }
            if (!quotes.isEmpty()) continue;
            boolean hard = "。！？!?".indexOf(c)>=0;
            boolean soft = "，；\n".indexOf(c)>=0;
            if (c=='.' || c==',' || c==';' || c==':') {
                if (!finished && i+1==text.length()) continue;
                if (i+1<text.length() && !Character.isWhitespace(text.charAt(i+1))) continue;
                if (i>0 && Character.isDigit(text.charAt(i-1))) continue;
                if (c=='.' && ABBREVIATION.matcher(text.substring(Math.max(0,i-9),i+1)).matches()) continue;
                hard = c=='.';
                soft = !hard;
            }
            if (!hard && (!soft || onlyComplete)) continue;
            String line = text.substring(from,i+1);
            if (filler(line) || soft && location(line) && !HOUSE.matcher(line).find()) continue;
            ends.add(i+1);
            from=i+1;
        }
        return ends;
    }

    static List<String> split(String body, boolean finished, boolean limited, boolean lead, String language) {
        return split(body,finished,limited,lead,language,"");
    }

    static List<String> split(String body, boolean finished, boolean limited, boolean lead, String language,
                              String published) {
        return split(body,finished,limited,lead,language,published,false);
    }

    static List<String> split(String body,boolean finished,boolean limited,boolean lead,String language,
                              String published,boolean organizingAdvice) {
        boolean zh = language.equals("zh");
        List<Integer> ends = boundaries(body,false,finished);
        int usable = ends.isEmpty() ? 0 : ends.get(ends.size()-1);
        if (limited && finished) {
            List<Integer> complete = boundaries(body,true,true);
            usable = complete.isEmpty() ? 0 : complete.get(complete.size()-1);
            // 流式中已获准的短句不能被 LENGTH 截掉。继续检查原文和安全规则。
            if (body.startsWith(published)) usable=Math.max(usable,published.length());
        } else if (finished) {
            usable = body.length();
        }
        if (usable==0 && !limited) return List.of();
        String complete=body.substring(0,usable);
        var safety=Safety.violation(complete);
        int limit=safety==null ? usable : safety.offset();
        // 普通咨询也可能在下一段才给出访问对象。已独立批准的分句可继续，待定动作不提前交付。
        if (!finished && limit>published.length()) limit=Math.min(limit,Safety.pendingPrivacy(body,usable));
        if (limit<usable) {
            usable=0;
            for (int end:ends) {
                if (end>limit) break;
                usable=end;
            }
        }
        var out = new ArrayList<String>();
        int from=0;
        int head = lead ? naturalHead(body.substring(0,usable)) : 0;
        if (head>0 && !ends.isEmpty() && head < ends.get(0)) {
            out.add(body.substring(0,head));
            from=head;
        }
        for (int end : ends) {
            if (end>usable) break;
            String clause = body.substring(from,end);
            if (repeats(out,clause)) return List.copyOf(out);
            if (clause.length()>1500) return List.of();
            out.add(clause);
            from=end;
        }
        String tail = body.substring(from,usable);
        if (tail.length()>1500) return List.of();
        if (hasWords(tail) && !repeats(out,tail)) out.add(tail);
        if (safety!=null && finished) {
            // 同样截断越权内容。已给出可用的分类建议时，提醒权限和保留原件，不指称来电人在索要他人数据。
            boolean care=zh && organizingAdvice && safety.reason()==Safety.Reason.PRIVACY
                    && out.stream().anyMatch(s->!filler(s) && HAN.matcher(s).results().count()>=5);
            out.add(care ? "请先确认有权处理，保留原件，在副本上整理。" : Safety.replacement(safety.reason(),zh));
        }
        else if (limited && finished) out.add(zh ? "需要我接着说吗？" : " Would you like me to continue?");
        return List.copyOf(out);
    }

    private static boolean repeats(List<String> out, String clause) {
        int n=out.size();
        String value = clause.strip();
        return n>=2 && value.length()>=12 && value.chars().filter(Character::isLetter).count()>=8
                && value.equalsIgnoreCase(out.get(n-1).strip()) && value.equalsIgnoreCase(out.get(n-2).strip());
    }

    private SpeechSegments() {}
}
