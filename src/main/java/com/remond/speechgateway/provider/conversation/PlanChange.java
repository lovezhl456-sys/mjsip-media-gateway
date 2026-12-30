package com.remond.speechgateway.provider.conversation;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.regex.Pattern;

/** 只从相邻两段原话提取明确的变更。没有验证过的日期、位置、人数不会出现在核对结果里。 */
public final class PlanChange {
    private PlanChange() {}
    private static final String DAY="(?:今天|明天|后天|(?:下下|上上|下|上|本|这)?(?:周|星期|礼拜)[一二三四五六日天])";
    private static final String PERIOD="(?:凌晨|早上|上午|中午|下午|傍晚|晚上)";
    private static final String NUM="(?:[一二三四五六七八九十两]{1,3}|[0-9]{1,2})";
    private static final String HOUR="(?:"+NUM+"点(?:半|一刻|三刻|"+NUM+"分)?)";
    private static final Pattern WEEKDAY=Pattern.compile(DAY);
    private static final Pattern SLOT=Pattern.compile(PERIOD);
    private static final Pattern CLOCK=Pattern.compile(HOUR+"|(?<![0-9])(?:[01]?[0-9]|2[0-3])[:：][0-5][0-9](?![0-9])");
    private static final Pattern PEOPLE=Pattern.compile("(?<![0-9一二三四五六七八九十两])"+NUM+"(?:个?人|位(?!置))");
    private static final Pattern CHANGE=Pattern.compile("(?:改[为成到至]|换[到成为]|更正[为成]|变为|挪到|调整[为至到]|推迟到|提前到)");
    private static final Pattern UNDO=Pattern.compile("(?:撤回|撤销|取消|作废|收回).{0,9}(?:改动|更动|调整|修改|变更)|(?:改回|恢复|回到).{0,5}(?:原来|原定|之前)");
    private static final Pattern PROTECTED=Pattern.compile("订单|预约|预定|预订|订[餐桌位座票房]|办理成功|代办|下单|转告|转达|留言|付款|银行卡|取件码|住址|联系方式|隐私|改签|航班|车票|机票|申请|支付|退款|转账|账户|账号|金额|验证码|口令|密码|手机|电话|身份|取件|编号|凭证|地址|提交|成交|扣款|确认码|忘掉|删除|别记|不要再记录|不要记录|不再记录|别再记录|保密|不许说|不要说|不能说");
    private static final Pattern NEW_TASK=Pattern.compile("另一个|换个话题|新的问题|新建|重新开始|还是.+(?:呢|吗|？|\\?)$");
    private static final Pattern RECALL=Pattern.compile("安排|计划|时间|几[号点时人位]|哪[天日]|何时|什么时候|日期|人数|复述|核对");
    private static final Pattern KEEP=Pattern.compile("只(?:是|先)?(?:记录|讨论|考虑|记下|草拟|做计划|记一下)|草案|草稿|暂定|仅(?:做记录|记录|讨论)");
    private static final Pattern IF=Pattern.compile("如果|假如|假设|要是|只是问|仅咨询|先问问|只是了解");
    private static final Pattern MULTIPLE=Pattern.compile("或者|分别|各自|也行|都行|不确定|可能|大概|好像|每周|[一二三四五六七八九十0-9]点?[至到][一二三四五六七八九十0-9]");

    // 只判断沿用旧钟点时的明显冲突，不把“下午”擅自换算成“晚上”，也不改写明确报出的时刻。
    private static final Pattern TOO_LATE_FOR_MORNING=Pattern.compile(
            "^(?:1[3-9]|2[0-3]|十[三四五六七八九]|二十[一二三]?)(?:点|[:：])");
    private static final Pattern TOO_LATE_FOR_AFTERNOON=Pattern.compile(
            "^(?:0?[89]|1[01]|2[0-3]|八|九|十[一]?|二十[一二三]?)(?:点|[:：])");

    private record Schedule(String day,String part,String clock,String people,boolean missingClock) {
        private static String only(Pattern pattern,String text) {
            var m=pattern.matcher(text);
            if (!m.find()) return "";
            String first=m.group();
            return m.find() ? null : first;
        }
        static Schedule parse(String text) {
            String date=only(WEEKDAY,text);
            if (date==null) return null;
            // “周五三点”中的“五”已属于日期，不得再次并入时刻或相邻的人数。
            String rest=WEEKDAY.matcher(text).replaceAll(" ");
            String part=only(SLOT,rest),clock=only(CLOCK,rest),people=only(PEOPLE,rest);
            if (part==null||clock==null||people==null) return null;
            return new Schedule(date,part,clock,people,false);
        }
        Schedule replace(Schedule value) {
            boolean changed=!value.part.isBlank() && !value.part.equals(part);
            boolean conflict=changed && switch (value.part) {
                case "上午","早上" -> TOO_LATE_FOR_MORNING.matcher(clock).find();
                case "下午" -> TOO_LATE_FOR_AFTERNOON.matcher(clock).find();
                default -> false;
            };
            boolean pending=value.clock.isBlank() && (missingClock || conflict);
            String time=pending ? "" : value.clock.isBlank()?clock:value.clock;
            return new Schedule(value.day.isBlank()?day:value.day,value.part.isBlank()?part:value.part,
                    time,value.people.isBlank()?people:value.people,pending);
        }
        String describe() {
            return day+part+clock+(people.isEmpty()?"":"，"+people);
        }
        boolean concrete() {
            return !day.isEmpty() && (!part.isEmpty()||!clock.isEmpty());
        }
    }

    /** 仅为个人草案复述。撤销上一处变更时保留变更前的快照，不推断办理结果。 */
    public static String recall(String prior,String current) {
        if (prior.length()>180 || current.length()>120 || !RECALL.matcher(current).find()
                || PROTECTED.matcher(prior+current).find() || NEW_TASK.matcher(current).find()
                || MULTIPLE.matcher(prior+current).find() || IF.matcher(prior).find()
                || current.matches(".*(?:已经|成功|办妥|办好|生效|执行|通知|帮我订|不要取消|别撤|不用撤|别取消|是否撤|怎么撤).*")) return "";
        var parts=CHANGE.split(prior,-1);
        if (parts.length>2) return "";
        var initial=Schedule.parse(parts[0]);
        if (initial==null || !initial.concrete()) return "";
        if (parts.length==2 && UNDO.matcher(current).find()) {
            var amended=Schedule.parse(parts[1]);
            if (amended==null || amended.describe().isEmpty() || CHANGE.matcher(current).find() ||
                    !prior.matches(".*(?:原定|原来|暂定|原计划|最初|起初|本来).*"))return "";
            return initial.describe();
        }
        if (parts.length!=1 || !KEEP.matcher(prior).find() || UNDO.matcher(current).find())return "";
        if (IF.matcher(current).find())return current.matches(".*(?:原来|原定|原计划|原先|不变|之前).*") ? initial.describe() : "";
        var m=CHANGE.matcher(current);
        if (!m.find() || !current.matches(".*(?:其他|其余|别的|剩下).{0,6}(?:不变|照旧|保留|一样).*"))return "";
        String next=current.substring(m.end());
        if (m.find() || next.matches(".*(?:另外|还要|再加|多|少|减|不去|别去|不要|地点|换人).*"))return "";
        var change=Schedule.parse(next);
        return change==null||change.describe().isBlank() ? "" : initial.replace(change).describe();
    }

    private static final Pattern ORIGIN=Pattern.compile("原定|原来|原计划|最初|起初|本来|个人计划|自己的计划|我的计划");
    private static final Pattern SCOPED_UNDO=Pattern.compile(
            "(?:撤回|撤销|收回|取消|作废)(?:刚才|上次|最后|前面|上一[次步]|这次|之前|的|那次|对|关于){0,4}"
            + "(日期|日子|哪天|时间|时段|几点|人数|人[员数])?(?:的)?(?:改动|更动|调整|修改|变更|更改|更正|改期)"
            + "|(?:改回|恢复|回到)(?:成|到)?(?:原来|原定|之前)(?:的)?(日期|时间|时段|人数)?");
    private static final Pattern ABANDON=Pattern.compile(
            "全(?:部|都)?(?:取消|作废|撤回)|算了|都不要了|不再继续|不去[了啦]|计划(?:取消|作废|不要了)|不记了|(?:别|不用|不要)(?:再)?记(?:录|住)?(?:原来|之前|刚才|这个|那个|前面|了)|忘[了记]|重新开始");
    private static final Pattern UNCERTAIN=Pattern.compile(
            "或者|还是|不确定|没定|没决定|说不清|可能|大概|也许|不一定|待定|另(?:外|一)|多[一两]|少[一两]|增加|减少|再加|减去|并且还|负数|每周");
    private static final Pattern NEGATIVE=Pattern.compile(
            "(?:不要|不用|别|不想|不能|不再|无需)(?:再|给我|帮我)?(?:改|调|换|撤|取|收回)|不是|排除|不选|不要选");
    private static final Pattern CONFIRM=Pattern.compile(
            "核对|复述|确认|哪一?天|几[号点时人位]|几个人|什么时候|多少人|时间|人数|日期|计划是什么|怎么安排|安排是什么");
    private static final Pattern OTHER=Pattern.compile(
            "地点|位置|路线|地铁|公交|建议|推荐|天气|怎么[去做走]|带什么|需要什么|提醒|通知|发给|联系|办理结果|执行|生效|办好|已经|成功|只(?:问|要|说|报|回答)|第[一二三四五六七八九十]");
    private static final Pattern PLAN_REFERENCE=Pattern.compile(
            "原计划|原定|原来|刚才|之前|先前|安排|计划|核对|复述|变更|改动|调整|日期.{0,5}人数|时间.{0,5}人数|人数.{0,5}时间|最后选|改成|换成|更正");
    private static final String CLARIFY="请再确认一下计划的日期、时间和人数。";
    private enum Field { DAY, TIME, PEOPLE }
    private record Edit(Schedule before,EnumSet<Field> changed) {}

    /** 一次核对只回放本话题的个人草案，所有快照都来自来电人的原话，不跨请求保存。 */
    private static final class Draft {
        Schedule current;
        final List<Edit> edits=new ArrayList<>();
        Draft(Schedule value) { current=value; }
        boolean apply(String text) {
            var next=Schedule.parse(text);
            if (next==null || next.describe().isBlank()) return false;
            var old=current;
            current=old.replace(next);
            var fields=EnumSet.noneOf(Field.class);
            if (!old.day.equals(current.day)) fields.add(Field.DAY);
            if (!old.part.equals(current.part) || !old.clock.equals(current.clock)) fields.add(Field.TIME);
            if (!old.people.equals(current.people)) fields.add(Field.PEOPLE);
            if (!fields.isEmpty()) edits.add(new Edit(old,fields));
            return true;
        }
        boolean undo(String field) {
            Field wanted=field==null ? null : switch (field) {
                case "人数","人员" -> Field.PEOPLE;
                case "时间","时段","几点" -> Field.TIME;
                default -> Field.DAY;
            };
            for (int i=edits.size()-1;i>=0;i--) {
                Edit edit=edits.get(i);
                if (wanted!=null && !edit.changed.contains(wanted)) continue;
                var restored=wanted==null ? edit.changed.clone() : EnumSet.of(wanted);
                Schedule old=edit.before;
                current=new Schedule(restored.contains(Field.DAY)?old.day:current.day,
                        restored.contains(Field.TIME)?old.part:current.part,
                        restored.contains(Field.TIME)?old.clock:current.clock,
                        restored.contains(Field.PEOPLE)?old.people:current.people,
                        restored.contains(Field.TIME)?old.missingClock:current.missingClock);
                edit.changed.removeAll(restored);
                if (edit.changed.isEmpty()) edits.remove(i);
                return true;
            }
            return false;
        }
    }

    public static boolean abandoned(String text) {
        return ABANDON.matcher(text).find() && !NEGATIVE.matcher(text).find();
    }

    public static boolean scopedUndo(String text) {
        return SCOPED_UNDO.matcher(text).find() && !NEGATIVE.matcher(text).find() && !ABANDON.matcher(text).find();
    }

    /** 返回可直接说出的核对、必要的澄清，或空串交原策略。只有明确的个人草案可在本地还原。 */
    public static String confirmation(List<String> earlier,String question) {
        boolean confirm=CONFIRM.matcher(question).find();
        boolean periodChange=CHANGE.matcher(question).find() && SLOT.matcher(question).find() && !CLOCK.matcher(question).find();
        if (earlier.isEmpty() || question.length()>140 || (!confirm && !periodChange)
                || PROTECTED.matcher(question).find() || OTHER.matcher(question).find()
                || NEW_TASK.matcher(question).find() || ABANDON.matcher(question).find()
                || NEGATIVE.matcher(question).find() || MandarinBoundary.classify(question)==MandarinBoundary.State.OPEN)
            return "";
        if (!PLAN_REFERENCE.matcher(question).find() && !CHANGE.matcher(question).find()
                && !scopedUndo(question)) return "";
        int start=earlier.size()-1;
        for (;start>=0;start--) {
            String text=earlier.get(start);
            if (text.length()>180 || PROTECTED.matcher(text).find() || NEW_TASK.matcher(text).find()
                    || ABANDON.matcher(text).find() || OTHER.matcher(text).find()) return "";
            if ((KEEP.matcher(text).find() || ORIGIN.matcher(text).find()) && WEEKDAY.matcher(text).find()) break;
        }
        if (start<0) return "";
        var timeline=new ArrayList<>(earlier.subList(start,earlier.size()));
        timeline.add(question);
        Draft draft=null;
        for (int i=0;i<timeline.size();i++) {
            String step=timeline.get(i);
            if (IF.matcher(step).find()) {
                if (i==0 || i==timeline.size()-1 && !ORIGIN.matcher(step).find()) return "";
                continue;
            }
            if (NEGATIVE.matcher(step).find() || MULTIPLE.matcher(step).find() || UNCERTAIN.matcher(step).find())
                return CLARIFY;
            var undo=SCOPED_UNDO.matcher(step);
            if (undo.find()) {
                String field=undo.group(1)!=null ? undo.group(1):undo.group(2);
                if (draft==null || undo.find() || CHANGE.matcher(step).find() || !draft.undo(field)) return CLARIFY;
                continue;
            }
            String[] parts=CHANGE.split(step,-1);
            if (i==0) {
                var first=Schedule.parse(parts[0]);
                if (first==null || !first.concrete()) return CLARIFY;
                draft=new Draft(first);
            } else if (parts.length==1) {
                if (draft.current.missingClock && CLOCK.matcher(step.replaceAll("[，,。！! ]","")).matches()) {
                    if (!draft.apply(step)) return CLARIFY;
                    continue;
                }
                if (!CONFIRM.matcher(step).find()) return "";
                if (WEEKDAY.matcher(step).find() || SLOT.matcher(step).find() || CLOCK.matcher(step).find()
                        || PEOPLE.matcher(step).find()) return CLARIFY;
                continue;
            }
            if (parts.length>2) return CLARIFY;
            if (parts.length==2 && !draft.apply(parts[1])) return CLARIFY;
        }
        if (draft!=null && draft.current.missingClock) return draft.current.describe()+"。具体是几点？";
        if (!confirm) return "";
        if (draft==null || draft.current.people.isBlank() && question.matches(".*(?:人数|几个人|几人|几位|多少人).*")) return CLARIFY;
        return "按您说的计划，是"+draft.current.describe()+"。";
    }

    private static final Pattern EDGE=Pattern.compile("最(?:前|后)|首[项位个]|末[项位个]|开头|结尾|头一|第一");
    private static final Pattern REMOVE=Pattern.compile("移除|删掉|删除|删去|去除|去掉|拿掉|划掉|剔除|移走|排除|撤下|舍去");
    /** 删除后询问同一端的位置，按新顺序定位，不用旧位置答新问题。 */
    static String position(List<String> prior,String question) {
        if (prior.isEmpty() || question.length()>100 ||
                question.matches(".*(?:不要|别|不能|禁止|保留|无需|不必|如果|能否|不删|没有|原来|之前|本来|假如|除非|是否|两个|两项|最后两|全部|又|再加).*")) return "";
        var op=REMOVE.matcher(question);
        if (!op.find())return "";
        int action=op.start();
        if (op.find())return "";
        var match=EDGE.matcher(question);
        if (!match.find())return "";
        String first=match.group();
        if (Math.abs(action-match.start())>7) return "";
        if (!match.find())return "";
        String second=match.group();
        if (match.start()<action) return "";
        if (match.find())return "";
        boolean last=first.matches(".*(?:后|末|结尾).*");
        if (last!=second.matches(".*(?:后|末|结尾).*"))return "";
        return last?"删除了原末项，当前末项对应原顺序的倒数第二项":"删除了原首项，当前首项对应原顺序的第二项";
    }
}
