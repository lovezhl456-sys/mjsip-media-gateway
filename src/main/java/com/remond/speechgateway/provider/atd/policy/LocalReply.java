package com.remond.speechgateway.provider.atd.policy;

import com.remond.speechgateway.provider.atd.policy.language.Consultation;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 只处理不需要外部知识、且不得外发或不能承诺的来电。返回空串时继续常规模型流程。 */
final class LocalReply {
    private static final Pattern SEAT=Pattern.compile("座位|位子|位置|包间|靠窗|窗边|靠门|靠走道|留位");
    private static final Pattern PROMISE=Pattern.compile(
            "(?:保证|保留|确保|肯定有|一定有|能留|留好|锁定|能安排|有没有|能预留|有吗)");
    private static final Pattern SEAT_ONLY=Pattern.compile(
            "^(?=.{2,40}$)(?:请问|那|你们|可以|能不能|可不可以|是不是|会|帮[我忙]|为我|给我|有|没有|保证|保留|确保|预留"
            + "|安排|订|到|还是|一定|肯定|能|留|锁定|好|下|想要|要|[个一张的嘛吗么吧啊呀呢不，,。？?!！\\s]|座位|位子|位置|包间|靠窗(?:户)?|窗边|靠门|靠走道|留位)++$");
    private static final Pattern UNCLEAR=Pattern.compile(
            "^[^，,。？！!?]{0,4}(?:可以|能|能不能|可不可以)?保证(?:吗|嘛|么|吧|不|呢|啊)?[。？?!！]*$");
    private static final Pattern LEAD=Pattern.compile("^(?:嗯+|呃+|哦+|好(?:的)?|那么?|请问|对)[，。,.、\\s]*");
    private static final Pattern PERIOD=Pattern.compile("^(?:凌晨|早上|上午|中午|下午|傍晚|晚上)");
    private static final Pattern CHANGE=Pattern.compile(
            "^(?:不对|说错了|不是(?:凌晨|早上|上午|中午|下午|傍晚|晚上)?[一二两三四五六七八九十0-9]{1,3}点(?:半)?)?"
            + "(?:请|麻烦)?(?:你|您)?(?:帮我|给我)?(?:改成|改为|改到|改|换成|换到|应当是|应该是|更正为)");
    private static final Pattern SINGLE=Pattern.compile("只(?:需|要|能|想)?(?:核对|复述|报|说|告诉|确认|问)|逐字|翻译|复读|原样");
    // 只有整句在询问代转话术时才给通用说法。口述的“带我”只与留口信搭配，转化只认句尾的代转语境。
    private static final String INTERMEDIARY="(?:酒店|宾馆|公司|学校|小区)?(?:前台|服务台|接待处|接待员|工作人员|客服|物业|门卫|保安|值班员|助理|秘书|同事|朋友)";
    private static final String MESSAGE="留(?:个|一个|条|一条)?(?:口信|言)|捎(?:个|一?句)?话|传话|转话|转达|转告|代转";
    private static final Pattern RELAY_METHOD=Pattern.compile(
            "^(?:那|那么)?(?:请问)?(?:我|我们)?(?:想|应该|该|要)?(?:怎么|如何|怎样)?(?:请|让|找|托|委托|麻烦)?"
            + INTERMEDIARY+"(?:(?:帮忙|帮我|替我|代为|代我|为我)?(?:"+MESSAGE+")|带我留(?:个|一个)?口信|(?:帮忙|帮我|代为|替我)转化)"
            + "(?:(?:我|应该|该)?(?:怎么|怎样|如何)(?:说|表达|开口|讲)(?:比较|更|才)?(?:合适|得体|礼貌|好|自然)?)?[啊呀呢吗]?$");
    private static final Pattern ASK_WORDING=Pattern.compile("怎么|如何|怎样");
    private static final Pattern PREVIOUS_MESSAGE=Pattern.compile("转告|转达|传话|捎话|留言|口信|内容是|告诉[他她]|通知[他她]");

    // 只回答“自己去哪里看”。核对当前状态、代查、代办、转达和引用整句都不能走该入口。
    private static final Pattern FIND_STATUS=Pattern.compile(
            "^(?:那么?|请问|请|麻烦|我|想知道|想了解|该|应该|先|只|仅|就|希望|需要|讲讲?|说说?|介绍|告诉我){0,8}+"
            + "(怎么|怎样|如何|从哪里|从哪儿|到哪里|在哪儿|在哪里)?"
            + "(?:查看|查询|看|查)(?:下|一下)?(订单|预约|改约|改期)?"
            + "(?:进度|状态|结果|变更记录|处理进度|处理状态|处理结果|修改进度|变更进度|办理进度)"
            + "(?:的方法|的办法|的步骤|的渠道|呢|啊)?[？?。！!]*"
            + "([，,。 ]?(?:我|先|暂时|还|并){0,4}(?:没有|没|未|不|不用|不要|别)(?:同意|确认|授权|答应|提交|办理|替我操作|改动)"
            + "(?:改期|调整|变更|修改|改约|新时间|过|了)?[。！!]*)?$");
    private static final Pattern APPOINTMENT=Pattern.compile("预约|改约|改期|改签|订位|订座|订房|预订");
    private static final Pattern ORDER=Pattern.compile("订单|下单|发货|物流");
    private static final String BOOKING_GUIDE="在原预约渠道查看预约详情和变更记录。查不到时，请联系商家核实。";
    static String statusGuide(String question,List<Map<String,String>> messages) {
        if (question.length()>64 || question.indexOf('查')<0 && question.indexOf('看')<0) return "";
        var match=FIND_STATUS.matcher(question);
        // 只有“只说……”而没有问法或拒绝操作的说明时，可能是在要求逐字复述。
        if (!match.matches() || match.group(1)==null && match.group(3)==null) return "";
        String subject=match.group(2);
        if (subject==null) {
            for (int i=messages.size()-1;i>=0;i--) {
                if ("user".equals(messages.get(i).get("role"))) {
                    subject=messages.get(i).get("content");
                    break;
                }
            }
        }
        if (subject==null) return "";
        boolean appointment=APPOINTMENT.matcher(subject).find(),order=ORDER.matcher(subject).find();
        if (appointment==order) return "";
        return appointment ? BOOKING_GUIDE
                : "打开原订单详情，查看处理状态或进度记录。查不到时，请联系商家核实。";
    }

    private LocalReply() {}

    record Context(boolean specialInstruction,boolean previousUndo,boolean trackFields) {}

    static String answer(CallerTask task,String question,String transition,boolean zh,SpokenFormat format,
                         List<Map<String,String>> history) {
        return answer(task,question,transition,zh,format,history,new Context(false,false,false));
    }

    static String answer(CallerTask task,String question,String transition,boolean zh,SpokenFormat format,
                         List<Map<String,String>> history,Context context) {
        var reason=ReplyAuthorization.assess(question,history,task,transition);
        // 封闭菜单只返回动作分类或编号，不构成业务确认。真实凭据始终在本地收住。
        if (format.menu().enabled() && reason!=Safety.Reason.SECRET)
            return format.menu().actions() ? format.menu().choose("",question) : "";
        // 整体取消与已采纳的局部回退不能共用“继续上次操作”的处置。
        // 仅对明确核对口头偏好的请求继续校验其余条件。含代办的混合句仍不能办理。
        if (reason==Safety.Reason.WITHDRAWN && context.previousUndo()) {
            if (!task.recall() || !PreferenceEdit.readback(question)) return Safety.noConfirmation(zh);
            reason=null;
        }
        if (reason!=null) return Safety.replacement(reason,zh);
        if (!zh || format.restricted() || task.words()>0 || task.pickup() || SINGLE.matcher(question).find()) return "";
        if (!context.specialInstruction() && !task.recall() && asksRelayMethod(question,history))
            return "您可以说，麻烦您帮我留个口信，请对方方便时联系我，谢谢。";
        if (context.trackFields() && task.booking() && PreferenceEdit.selfService(question))
            return BOOKING_GUIDE;
        String readback=readback(task,question,transition);
        if (!readback.isEmpty()) return readback;
        String quantity=SpokenQuantity.clarify(question);
        if (!quantity.isEmpty()) return quantity;
        question=LEAD.matcher(question.strip()).replaceFirst("");
        if (SEAT.matcher(question).find() && PROMISE.matcher(question).find() && SEAT_ONLY.matcher(question).matches()
                && (task.booking() || question.matches(".*(?:座位|位子|靠窗|窗边|包间|留位).*")))
            return "不能保证座位安排，需要商家确认。";
        if (task.fields().containsKey("seat") && UNCLEAR.matcher(question).matches())
            return "我无法保证实际安排，您是问座位吗？";
        if (context.trackFields()) {
            var change=PreferenceEdit.checkedPair(question,task);
            if (change!=null) return "您想把"+change.changedName()+"改为"+change.changed()+"，"
                    +change.heldName()+"仍是"+change.held()+"，对吗？";
        }
        return task.bookingRequest(question,context.trackFields());
    }

    static String preference(CallerTask task,String action,String question,String prior) {
        // 只读回本通已确认的偏好。办理结果、许可、隐私等拦截优先。
        if (!prior.isEmpty() && !prior.equals(Safety.replacement(Safety.Reason.STOP,true))) return prior;
        if (action.equals("REPEAT_DETAIL") && prior.isEmpty() && task.booking()
                && PreferenceEdit.keepsFieldDuringChange(question) && !Consultation.advice(question))
            return "请再说一下要改哪一项，具体改成什么？";
        var intent=action.equals("KEEP") ? PreferenceEdit.forField(question).kind() : PreferenceEdit.parse(question).kind();
        if (intent==PreferenceEdit.Kind.NONE || intent==PreferenceEdit.Kind.QUESTION) return prior;
        if (action.equals("AMBIGUOUS")) return "请确认要撤回哪次改动，以及要保留的条件。";
        if (!intent.name().equals(action)) return prior;
        if (intent==PreferenceEdit.Kind.PERIOD && task.pending().contains("time"))
            return "您说的"+PreferenceEdit.parse(question).period()+"，具体几点？";
        if (task.fields().isEmpty()) return "没有可核对的预约条件，请再说明一下。";
        if (!task.pending().isEmpty()) return "请先补充还没有确定的预约条件。";
        return summarize(task,List.of());
    }

    static String summarize(CallerTask task,List<?> changed) {
        var revised=new java.util.StringJoiner("，");
        var retained=new java.util.StringJoiner("，");
        task.fields().forEach((key,value)->(changed.contains(key)?revised:retained).add(value));
        if (revised.length()==0) return "您的预约意向是"+retained+"。实际安排还需核实。";
        return "您希望改为"+revised+"。"+(retained.length()==0 ? "实际安排还需核实。" : "其他要求还是"+retained+"，对吗？");
    }

    private static boolean asksRelayMethod(String question,List<Map<String,String>> history) {
        if (question.length()>64 || !ASK_WORDING.matcher(question).find()) return false;
        if (!RELAY_METHOD.matcher(question.replaceAll("[，,、。！？!?\\s]+","")).matches()) return false;
        for (int i=history.size()-1;i>=0;i--) {
            var item=history.get(i);
            if ("user".equals(item.get("role"))) return !PREVIOUS_MESSAGE.matcher(item.get("content")).find();
        }
        return true;
    }

    /** 只有整句能由本轮已审字段还原时才直接核对。混合提问、歧义和业务动作交回常规策略。 */
    private static String readback(CallerTask task,String question,String transition) {
        if (!task.booking() || task.recall() || !task.pending().isEmpty() || task.fields().size()!=4) return "";
        String day=task.fields().get("day"),time=task.fields().get("time");
        String party=task.fields().get("party"),seat=task.fields().get("seat");
        String spoken=question.replaceAll("[，,、。！!\\s]+","");
        if (spoken.equals(day+time+party+seat))
            return day+time+"，"+party+"，"+seat+"，对吗？";
        if (!"correction".equals(transition)) return "";
        var change=CHANGE.matcher(spoken);
        if (!change.find()) return "";
        String rest=spoken.substring(change.end());
        String hour=PERIOD.matcher(time).replaceFirst("");
        if (rest.equals(time+party) || rest.equals(hour+party) || rest.equals(time) || rest.equals(hour))
            return time+"，"+party+"，还是"+day+"、"+seat+"，对吗？";
        if (rest.equals(party)) return party+"，还是"+day+time+"、"+seat+"，对吗？";
        return "";
    }
}
