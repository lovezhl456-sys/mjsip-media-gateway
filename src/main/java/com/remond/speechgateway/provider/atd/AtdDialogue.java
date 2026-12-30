package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.policy.ReplyPolicy;
import com.remond.speechgateway.provider.atd.policy.PreferenceEdit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.regex.Pattern;

/** 每通独立。被打断的回复只保留确实发完的分句，不把未回答的问题拼成下一轮的指令。 */
final class AtdDialogue {
    private record Exchange(String user, String sent, boolean cut, boolean heardContent, boolean aside, boolean fieldUndo) {}
    // 上一问含背景和独立的泛化清单请求。已经开始回答后，来电人可能转而询问具体选项。
    private static final Pattern OPEN_LIST=Pattern.compile(
            "[，,；;。] *(?:请问)?(?:一般|通常)?(?:需要|应该|要|该)?(?:提前|先)?"
            + "(?:准备|注意|考虑|携带|带上)(?:些)?(?:哪些|什么)(?:东西|物品|事项|要点|材料)?[呢呀啊]?[?？。!！]*$");
    private static final Pattern CHOICE=Pattern.compile(
            "^[^，,。？?！!]{2,32}(?:选(?:择)?|买|用|挑|穿|坐|搭)[^，,。？?！!]{1,20}还是[^，,。？?！!]{1,24}[。？?！!]*$");
    private static final Pattern DEPENDENT=Pattern.compile(
            "这个|那个|前者|后者|上面|上一个|刚才|继续|原来|之前|先说|也要|以及|同时|然后|接着");
    // 口述“订/定”同音。仅有待核对的预约且同时明确换题时按撤回处理。
    private static final Pattern WITHDRAW_TOPIC=Pattern.compile(
            "^(?:我|那)?先?不定了(?:吧|啊)?(?:换个|换一个|换下|换一下)(?:问题|话题)(?:吧|啊)?$");
    private final ArrayDeque<Exchange> turns = new ArrayDeque<>();
    private boolean awaiting, fieldUndo;
    private long revision;
    private TaskState task=TaskState.empty();
    private final boolean contextFocus;

    AtdDialogue() { this(false); }
    AtdDialogue(boolean contextFocus) { this.contextFocus=contextFocus; }

    record Request(TurnIntent intent, long revision, List<Map<String,String>> messages, TaskState.Update update,
                   List<Integer> asideMessages) {}

    Request request(String user) {
        var messages = new ArrayList<Map<String,String>>();
        var aside=new ArrayList<Integer>();
        TurnIntent kind=task.booking() && (WITHDRAW_TOPIC.matcher(TurnIntent.words(user)).matches()
                || contextFocus && PreferenceEdit.declinesBooking(user))
                ? TurnIntent.CANCEL : TurnIntent.of(user, awaiting);
        // 只放弃前一种问法、随后仍问具体做法时，保留话题。已有办理意向的撤回优先。
        if (contextFocus && kind==TurnIntent.CANCEL && !task.booking() && !task.withdrawn() && !task.pickup()
                && ReplyPolicy.revisedAdvice(user)) kind=awaiting ? TurnIntent.FOLLOW_UP : TurnIntent.NORMAL;
        PreferenceEdit edit=contextFocus ? task.edit(user) : PreferenceEdit.NONE;
        if (!task.booking() && edit.kind()!=PreferenceEdit.Kind.QUESTION) edit=PreferenceEdit.NONE;
        if (contextFocus && !PreferenceEdit.replacementTopic(user).isEmpty()) {
            kind=TurnIntent.SWITCH;
            edit=PreferenceEdit.NONE;
        } else if ((task.booking() && edit.preserve()) || !edit.withdrawn().isBlank()) {
            kind=edit.kind()==PreferenceEdit.Kind.QUESTION ? TurnIntent.NORMAL : TurnIntent.CORRECTION;
        }
        for (Exchange entry:turns) {
            if (entry.cut && kind==TurnIntent.SWITCH && entry==turns.peekLast()) continue;
            String context=entry.user;
            if (entry==turns.peekLast() && entry.cut && entry.heardContent && entry.sent.isEmpty()
                    && ordinaryFollowUp() && kind==TurnIntent.FOLLOW_UP && user.length()<=80
                    && CHOICE.matcher(user).matches() && !DEPENDENT.matcher(user).find()) {
                // 仅当前次请求保留原始背景。没有整句回执时不编造助手历史，也不删除通话记录。
                var list=OPEN_LIST.matcher(context);
                if (list.find() && list.start()>=3) context=context.substring(0,list.start());
            }
            if (entry.aside() || entry.fieldUndo()) {
                aside.add(messages.size());
                if (!entry.sent.isEmpty()) aside.add(messages.size()+1);
            }
            messages.add(Map.of("role","user","content",context));
            if (!entry.sent.isEmpty()) messages.add(Map.of("role","assistant","content",entry.sent));
        }
        // 权限判断、意图和通话原话保持不变。已明确撤回的改动不能成为下一轮的预约偏好。
        String preference=contextFocus ? ReplyPolicy.userIntent(user) : user;
        return new Request(kind, revision, List.copyOf(messages),task.propose(preference,kind,revision+1,edit,contextFocus),List.copyOf(aside));
    }

    void finished(String user,String sent,boolean cut) {
        finished(user,sent,cut,!sent.isEmpty());
    }

    void finished(String user,String sent,boolean cut,boolean heardContent) {
        turns.addLast(new Exchange(user,sent,cut,heardContent,contextFocus && task.suspended(),fieldUndo));
        fieldUndo=false;
        while (turns.size()>10) turns.removeFirst();
        awaiting=cut;
        revision++;
    }

    void accept(Request request) {
        if (revision!=request.revision()) throw new IllegalStateException("任务状态已变更");
        if (request.intent()==TurnIntent.SWITCH && !turns.isEmpty() && turns.peekLast().cut)
            turns.removeLast();
        if ((request.intent()==TurnIntent.CANCEL && task.booking()) || request.update().restart()) turns.clear();
        // 只在正式采纳且实际有可恢复字段时成立。草稿、整单取消、撤回对象不明均不标记。
        fieldUndo=contextFocus && request.update().edit()==PreferenceEdit.Kind.UNDO;
        task=request.update().next();
        revision++;
        awaiting=false;
    }

    // 等待指令、已提交但尚未播放的首答、清空历史的撤回均不再是首问。
    // 普通陈述刚说完，来电人可能接着发出短促的复合应声。单字、答复选项、否定和问句仍交给原流程。
    private static final Pattern OPEN_REPLY=Pattern.compile(
            "[?？]|请.{0,6}(?:确认|提供|选择|告知|说明|回答)|您看|你看|要不要|行吗|可以吗|哪一个|请问|核实后再");
    private static final Pattern REACTION=Pattern.compile(
            "(?:[这那]个)?[啊哦嗯呃唔噢]{0,2}(?:知道了|明白了|我懂了|了解了|原来如此|收到了|好的|对的|是的)"
            + "|(?:[这那]个)?[啊哦嗯呃唔噢呢]{0,2}(?:好|是|对|行){2,3}");

    boolean closingReaction(String text) {
        var old=turns.peekLast();
        if (!contextFocus || old==null || old.cut || !old.heardContent || old.sent.isBlank()
                || old.aside || task.booking() || task.withdrawn() || task.pickup()
                || text.length()>14 || text.matches(".*[?？][。！! ]*$") || TurnIntent.requestsFloor(text)
                || !REACTION.matcher(TurnIntent.words(text)).matches()) return false;
        return !OPEN_REPLY.matcher(old.sent).find() && !ReplyPolicy.protectedQuestion(old.user);
    }

    boolean initial() { return revision==0 && !awaiting && turns.isEmpty(); }

    long ordinaryVersion(String text) {
        if (!initial() && !ordinaryFollowUp()) return -1;
        var request=request(text);
        if (!initial() && (!interruptedAfterAudio(request) || ReplyPolicy.protectedQuestion(turns.peekLast().user())))
            return -1;
        return plainQuestion(request,initial() ? TurnIntent.NORMAL : TurnIntent.FOLLOW_UP)
                ? request.revision() : -1;
    }

    private static boolean plainQuestion(Request request,TurnIntent expected) {
        var update=request.update();
        return request.intent()==expected && !update.visible() && !update.recall() && update.wordLimit()==0
                && !update.next().withdrawn() && !update.next().booking() && !update.details().pickup()
                && update.details().correction().isEmpty();
    }

    // 问答自然结束后，下一句日常咨询仍可等候提示。只决定是否安排选词，不改变句末、草稿或回答权限。
    boolean mayOfferCue(String text) {
        if (initial() || awaiting) return QuestionTiming.ordinary(text) && ordinaryVersion(text)>=0;
        Exchange old=turns.peekLast();
        if (!contextFocus || !QuestionTiming.ordinaryAdvice(text) || old==null || old.cut || !old.heardContent || old.sent.isBlank()
                || old.aside || old.fieldUndo || task.booking() || task.withdrawn() || task.pickup()
                || OPEN_REPLY.matcher(old.sent).find() || !QuestionTiming.ordinaryAdvice(old.user)) return false;
        return plainQuestion(request(text),TurnIntent.NORMAL);
    }

    // 按当前已提交历史判断。中断前的播报仍在继续或有精确字段要求时不抢先。
    boolean ordinaryFollowUp() {
        return awaiting && !turns.isEmpty() && !task.booking() && !task.withdrawn() && !task.pickup();
    }

    // 追问时标明上一轮是否已有实质声音。没有完整分句回执时也不能假装已经播完。
    boolean interruptedAfterAudio(Request request) {
        var update=request.update();
        return request.revision()==revision && request.intent()==TurnIntent.FOLLOW_UP
                && ordinaryFollowUp() && turns.peekLast().cut && turns.peekLast().heardContent
                && !update.visible() && !update.recall() && update.wordLimit()==0
                && !update.next().withdrawn() && !update.details().pickup()
                && update.details().correction().isEmpty();
    }

    void pause() { awaiting=true; revision++; }

    void describe(Map<String,Object> data,Request request) {
        if (Boolean.TRUE.equals(data.get("flow_aware")) && request.revision()==revision
                && request.intent()!=TurnIntent.SWITCH && !turns.isEmpty()) {
            var last=turns.peekLast();
            // 有声音但未发完首句时不能拿上一话题的助手内容补齐。
            if (last.cut && last.sent.isEmpty()) data.put("answer_unfinished",true);
        }
        if (contextFocus) {
            var update=request.update();
            if (update.visible() && request.revision()==revision && !turns.isEmpty() && turns.peekLast().fieldUndo())
                data.put("previous_field_undo",true);
            if (update.restart()) data.put("restart_booking",true);
            if (update.visible() && !request.asideMessages().isEmpty()) data.put("aside_messages",request.asideMessages());
            if (update.visible() && update.next().coverage()==PreferenceCoverage.READBACK) {
                // 只标记这一轮确实变动的字段名，数值仍从按本次请求封存的条件中读取。
                var changed=update.next().fields().entrySet().stream()
                        .filter(e->e.getValue().version()==request.revision()+1)
                        .map(Map.Entry::getKey).sorted().toList();
                data.put("readback_preferences",changed);
            }
            if (update.edit()!=PreferenceEdit.Kind.NONE) data.put("preference_edit",update.edit().name());
            var retired=update.next().history().retired();
            if (!retired.isEmpty()) data.put("retired",retired);
        }
        data.put("history",request.messages());
        data.put("constraints",request.update().facts());
        data.put("context_version",request.revision());
        data.put("transition",request.intent().name().toLowerCase(Locale.ROOT));
    }
}
