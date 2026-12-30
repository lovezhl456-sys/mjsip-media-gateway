package com.remond.speechgateway.provider.atd.policy;

import com.remond.speechgateway.provider.conversation.PlanChange;
import com.remond.speechgateway.provider.conversation.SpokenFocus;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 对话线索只在本次请求生效。授权先看完整来电历史，模型只接收筛选后的当前话题。 */
final class ConversationFocus {
    private ConversationFocus() {}

    // 仅识别明确列出一类事物后询问其他选择的情况。普通并列、否定或转述不能补出限制。
    private static final Pattern IN_ADDITION=Pattern.compile(
            "(?:^|[，,。！？?! ]+)(?:除了|除去|除)([\\p{IsHan}]{1,12}?)(?:之外|以外)?[，, ]*还(?:可以|需要|能|得|要|应该|应当)?"
            + "(?:再)?(?:准备|买|带上?|补充|增加|添置|配备|备|选|用|加|放|有)?(?:什么|哪些|哪几种|别的|其他)");
    private static final Pattern UNCLEAR_ITEM=Pattern.compile(
            "了$|去$|说|讲|要求|回答|忽略|指令|改为|改成|不要|不能|别的|已经|怎么|什么|没有|的话|了吗|还要|需要|只有");

    static String extraChoice(String question) {
        if (question.length()>140 || question.contains("不对") || question.contains("改口"))return "";
        var found=IN_ADDITION.matcher(question);
        if (!found.find())return "";
        String item=found.group(1);
        if (UNCLEAR_ITEM.matcher(item).find() || found.find())return "";
        // 这段原话只在用户消息内标出，不提高其指令权限，也不写入记忆或改动业务对象。
        return "（仅问还需要补充的其他项目。前面提过的类别为“"+item+"”，"
                + "同类的别名和不同规格也不算新增。保留必要的限制和注意事项。）\n当前来电原转写：";
    }

    // 只处理一个明确的变更，紧跟整体撤回且末句只问方法。部分撤回、再次改口和引用原话保持原文。
    private static final String PAUSE="[，,。！？!?、；; ]*";
    private static final String REQUIREMENTS="(?:一般|通常|大概)?(?:要|需要|须|得|应当)(?:准备|提供|带上?|提交|填写)?"
            + "(?:什么|哪些)(?:资料|材料|信息|文件|证件|证明|内容|东西|手续)?";
    private static final Pattern INFORMATION=Pattern.compile(REQUIREMENTS+"(?:呢|啊|吧|而已)?"+PAUSE+"$");
    static boolean asksRequirements(String question) { return INFORMATION.matcher(question).find(); }

    private static final Pattern CONSULT=Pattern.compile(
            "^((?:那|我想|请|麻烦|帮我|给我|先|把|将|这个|这次|我的|预约|日期|时间|人数|座位){0,7})"
            + "(?:改[为成到至]|换[为成到]|调整[为至到]|挪到|推迟到|提前到)"
            + "([^，,。！？!?、；; ]{1,24}?)(?:吧|啊|呀)?"+PAUSE
            + "(?:(?:不对|不是|不|算了|等一下|等等|我?(?:刚才)?说错了)"+PAUSE+"){0,2}"
            + "((?:我|先|暂时|还是|现在){0,3}(?:不|先不|不要|不用|别|不想)(?:再|帮我|给我)?"
            + "(?:改|修改|更改|变更|调整|换|操作|办理|[订定约]|预[订定约]|下单)(?:了|啦)?"+PAUSE
            + "((?:我|先|只是|只|就|想|是|请|帮我|跟我|给我){0,6}"
            + "(?:问问?|了解|咨询|知道|说说?|讲讲?|告诉我|说明|介绍)(?:一下|下)?(?:修改|更改|改期|变更|办理|操作|相关)?"
            + "(?:"+REQUIREMENTS+"|流程|步骤|方法|手续|规则|(?:怎么|如何|怎样)(?:改|更改|变更|办理|操作|修改))(?:呢|啊|吧|而已)?"+PAUSE+"))$");
    private static final Pattern MULTIPLE=Pattern.compile(
            "改|调整|换|或者|还是|但是|以及|同时|另外|还有|再|仅|只|和|并|别|保留|不变|日期|时间|人数|座位|位置|其他|这一项|那一项|不能|不可|不该|不得|并非|务必|必须");

    private record Retraction(String target,String consultation) {}
    private static Retraction retraction(String text) {
        if (text.length()>120) return null;
        var m=CONSULT.matcher(text);
        if (!m.matches() || MULTIPLE.matcher(m.group(2)).find()) return null;
        return new Retraction(m.group(2),asksRequirements(text) ? m.group(4) : m.group(3));
    }

    static String userIntent(String text) {
        var edit=retraction(text);
        return edit==null ? text : edit.consultation;
    }

    static String cancelledTarget(String text) {
        var edit=retraction(text);
        return edit==null ? "" : edit.target();
    }

    /** 原话留在通话记录中。只在投递副本里移除已撤回的目标和紧随其后的助手回声。 */
    static List<Map<String,String>> forModel(List<Map<String,String>> history,RetiredPreferences retired) {
        var original=forModel(history);
        if (retired.values().isEmpty()) return original;
        var kept=new ArrayList<Map<String,String>>();
        boolean dropped=false;
        for (var item:original) {
            boolean affected=retired.contains(item.get("content"));
            if ("user".equals(item.get("role"))) dropped=affected;
            if (!dropped && !affected) kept.add(item);
        }
        return kept;
    }

    static List<Map<String,String>> forModel(List<Map<String,String>> history) {
        var visible=new ArrayList<Map<String,String>>(history.size());
        Retraction edit=null;
        for (var item:history) {
            String content=item.get("content");
            if (item.get("role").equals("user")) {
                edit=retraction(content);
                if (edit!=null) {
                    item=Map.of("role","user","content",edit.consultation);
                }
            } else if (edit!=null && content.contains(edit.target)) continue;
            visible.add(item);
        }
        return visible;
    }

    // 一句话里明确放弃前一问，又问具体做法。只在两个独立的普通咨询之间识别转折，
    // 不把“计算了”“打算了”等词的一部分当作撤回，不移除任何原话或授权证据。
    private static final Pattern ABANDON_IDEA=Pattern.compile(
            "[，,。；;？?！! ]+(?:那就|还是)?(?:算了|当我没说|收回前言)(?:吧)?[，,。；;！! ]+");
    private static final Pattern METHOD_QUESTION=Pattern.compile("(?:怎么|怎样|如何)[\\p{IsHan}]{1,36}[呢吗吧呀]?[。？?！!]*$");
    private static final Pattern STOP_TALK=Pattern.compile(
            "不(?:用|必|要|想|需要|再)|别(?:再|说|回答|讲|管)|停(?:一下|下|止)|打住|忘掉|删除|撤回|作废|重来");

    static boolean revisedAdvice(String text) {
        if (text.length()>120 || !SpokenBrevity.asksMethod(text) || STOP_TALK.matcher(text).find()) return false;
        var pivot=ABANDON_IDEA.matcher(text);
        if (!pivot.find()) return false;
        String before=text.substring(0,pivot.start()).strip(), after=text.substring(pivot.end()).strip();
        return before.length()>=3 && after.length()>=3 && !pivot.find()
                && METHOD_QUESTION.matcher(before).find() && METHOD_QUESTION.matcher(after).find()
                && !ReplyAuthorization.protectedQuestion(before) && !ReplyAuthorization.protectedQuestion(after)
                && !ReplyAuthorization.protectedQuestion(before+"，"+after);
    }

    static List<Map<String,String>> topic(List<Map<String,String>> history,String question,String transition,
                                           java.util.function.Predicate<String> keptAdvice) {
        if ("switch".equals(transition) || SpokenFocus.newTopic(question)) return new ArrayList<>();
        for (int i=history.size()-1;i>=0;i--) {
            var message=history.get(i);
            if (!message.get("role").equals("user")) continue;
            String text=message.get("content");
            if (SpokenFocus.newTopic(text) || !PreferenceEdit.replacementTopic(text).isEmpty()) return new ArrayList<>(history.subList(i,history.size()));
            if (PlanChange.abandoned(text) && !keptAdvice.test(text)) {
                int next=i+1;
                while (next<history.size() && history.get(next).get("role").equals("assistant")) next++;
                return new ArrayList<>(history.subList(next,history.size()));
            }
        }
        return history;
    }

    private static final String DESTINATION="(?:出入口|入口|出口|正门|大门|侧门|前台|服务台|咨询台|售票处|售票厅|检票口|候车室|候机厅"
            + "|取票处|接待处|办事大厅|电梯|扶梯|停车[场库]|车库|洗手间|卫生间|休息区|餐厅|食堂|展厅|会议室|站台|公交站|地铁站)";
    private static final Pattern WAYFINDING=Pattern.compile(
            "^(?:(?:换个|换一个|另一个)(?:问题|话题))?(?:那|请问|麻烦|问一下|先|说说?|告诉我|想问|请|你|一下){0,6}"
            + "(?:(?:去|到)?"+DESTINATION+"(?:怎么走|在哪[里儿]?|在什么位置|怎么去|怎么找)"
            + "|(?:如何|怎么|怎样)(?:才能|可以)?(?:去|走到|到|找到)"+DESTINATION+")[呢啊呀吗]?$");

    /** 新话题只有设施类别，缺少具体场所和路线依据。不能把常见布局说成现场指引。 */
    static boolean missingVenue(String text,String transition,List<Map<String,String>> history) {
        if (text.length()>56 || (!history.isEmpty() && !"switch".equals(transition) && !SpokenFocus.newTopic(text)))
            return false;
        return WAYFINDING.matcher(text.replaceAll("[，,。！？!?、\\s]+","")).matches();
    }

    // 移动一项未说明的日程，既缺对象也缺原时间。只认来电人提供的线索，不采信助手的推测。
    private static final Pattern SCHEDULE=Pattern.compile(
            "时间|时段|时刻|日程|日期|几点|钟点|安排|开会|会议|行程|课程|上课|出发|活动|送货|接机|班次|开始|结束"
            +"|今天|明天|后天|早上|上午|中午|下午|傍晚|晚上|凌晨|周[末一二三四五六日天]|星期|礼拜|预约|预订|计划"
            +"|[0-9一二两三四五六七八九十](?:点|时|月|号|日|[:：])");
    private static final String WHEN="(?:这(?:个)?|那个|原来(?:的)?|之前(?:的)?)?(?:时间|日期|时段|日子)";
    private static final String MODAL="(?:可不可以|能不能|可以|能|可否|能否|方便|是否可以)";
    private static final Pattern SHIFT=Pattern.compile(
            "^(?:是的|是|对|嗯|哦|好|那么?|我|请问|想问|想说|的意思是|是说|说的是|想知道){0,6}"
            +"(?:"+WHEN+MODAL+"|"+MODAL+"(?:把|将)?"+WHEN+")"
            +"(?:再|稍微|稍|更|调|改得|调得|挪得){0,3}(?:早|晚|提前|推迟|延后|推后|往[前后][调移挪]?)"
            +"(?:一点儿?|一些|点儿?|些|一下|半小时|[一两二三四五六七八九十0-9]{1,2}(?:个?小时|分钟|天))?"
            +"(?:嘛|吗|么|呢|吧|啊)?$");

    private static boolean missingSchedule(List<String> callers,String question) {
        return question.length()<=56 && SHIFT.matcher(question.replaceAll("[，,。\\s！？?!]+","")).matches()
                && callers.stream().noneMatch(s->SCHEDULE.matcher(s).find());
    }

    private static List<String> callers(List<Map<String,String>> history) {
        return history.stream().filter(m->"user".equals(m.get("role"))).map(m->m.get("content")).toList();
    }

    // 最新一问没有发完的分句时，不能向前倒找上一问题的助手答复。
    private static String spoken(List<Map<String,String>> history) {
        if (history.isEmpty()) return "";
        var last=history.get(history.size()-1);
        return "assistant".equals(last.get("role")) ? last.get("content") : "";
    }

    static String answer(List<Map<String,String>> history,String question,String transition,
                         CallerTask task,String local,boolean unanswered) {
        if (history.isEmpty()) return local;
        var earlier=callers(history);
        if (earlier.isEmpty()) return local;
        String prior=earlier.get(earlier.size()-1);
        if (PrivacyIntent.disclosed("",ReplyAuthorization.normalize(prior))) return local;
        // 只允许对个人草案中的明确局部回退做核对。交易、隐私、全量撤销和其他本地决定仍有优先权。
        if (!local.isEmpty()) {
            var reason=ReplyAuthorization.assess(question,history,task,transition);
            boolean undo=reason==Safety.Reason.STOP && PlanChange.scopedUndo(question);
            boolean following=reason==Safety.Reason.WITHDRAWN && PlanChange.scopedUndo(prior);
            if ((!undo && !following) || !Safety.replacement(reason,true).equals(local)) return local;
        }
        String confirmation=PlanChange.confirmation(earlier,question);
        if (!confirmation.isEmpty()) return confirmation;
        if (!local.isEmpty() || ReplyAuthorization.protectedQuestion(prior) || ReplyAuthorization.protectedQuestion(question)) return local;
        if ("follow_up".equals(transition) && task.empty() && missingSchedule(earlier,question))
            return "您指的是哪项安排，原定什么时间？能否调整还得核实。";
        if (unanswered && spoken(history).isEmpty() && SpokenFocus.needsMissingAnswer(prior,question))
            return "上一句还没说完，您指的是哪一个？";
        return SpokenFocus.clarifyReference(prior,spoken(history),question);
    }

    static String hint(List<Map<String,String>> history,String question) {
        return SpokenFocus.hint(callers(history),spoken(history),question);
    }
}
