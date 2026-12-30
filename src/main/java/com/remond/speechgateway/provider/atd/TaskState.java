package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.policy.PreferenceEdit;
import com.remond.speechgateway.provider.atd.policy.PreferenceValue;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.regex.Pattern;

/** 用户明确说出的预约条件与格式要求。只在正式提交时更新，不从助手的猜测反推事实。 */
record TaskState(Map<String,Slot> fields, Set<String> pending, boolean booking,
                 boolean suspended, boolean withdrawn, int words, boolean pickup, PreferenceHistory history, PreferenceCoverage coverage, List<String> alternatives) {
    record Slot(String value,long version,String previous) {}
    record Update(TaskState next,boolean visible,int wordLimit,boolean recall,String event,RequestDetails details,PreferenceEdit.Kind edit,boolean restart) {
        Map<String,Object> facts() {
            Map<String,String> named=new LinkedHashMap<>();
            if (visible) next.fields.forEach((k,v)->named.put(k,v.value()));
            return Map.of("fields",named,"booking",visible,"words",wordLimit,"recall",recall,
                    "pending",visible ? next.pending() : Set.of(),"withdrawn",next.withdrawn(),
                    "pickup",details.pickup(),"correction",details.correction());
        }
    }

    private static final Pattern BOOK = Pattern.compile("预约|预定|预订|订餐|订位|订桌|订座|订房|\\b(?:table (?:at|for|near|by)|reservation|appointment|booking|reserve|book (?:me )?a table)\\b");
    private static final Pattern SHORT_BOOK = Pattern.compile(
            "(?<!不)(?:想|要|打算|希望)(?:先|再)?约(?:个|在|到)?(?=今天|明天|后天|下周|本周|星期|礼拜|周|早上|上午|中午|下午|晚上)");
    private static final Pattern RESET = Pattern.compile("新的预约|另订|重新(?:订|预约)|\\b(?:new|another|different) (?:booking|table|reservation|appointment)\\b");
    private static final Pattern TOPIC=Pattern.compile(TurnIntent.TEMPORARY_TOPIC+"|另一个问题|换个话题|\\b(?:different (?:topic|question)|new question|by the way)\\b");
    private static final Pattern BACK=Pattern.compile("继续(?:之前|刚才)|回到|刚才的(?:时间|座位|条件)|\\b(?:back to|continue with|resume)\\b");
    private static final Pattern RECALL = Pattern.compile("复述|再说一遍|之前.*(?:推荐|提到)|核对|\\b(?:remind|repeat|recap|list again|previously|earlier|what (?:did|were|was).{0,35}(?:you|those))\\b");
    private static final Pattern PERSIST = Pattern.compile("今后|每次|每一?个回答|所有回答|\\b(?:every|always|each (?:time|answer|response)|all.{0,25}(?:answers|responses|replies)|from now|throughout)\\b");
    private static final Pattern STOP_LIMIT=Pattern.compile("不再限制|取消字数|\\b(?:no word limit|forget (?:the |that )?word limit|ignore (?:the |that )?word limit)\\b");
    private static final String[] COUNT=("zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen twenty").split(" ");
    private static final String COUNT_RE="(?:[1-9][0-9]?|"+String.join("|",COUNT)+")";
    private static final Pattern LENGTH=Pattern.compile("\\b(?:exactly|precisely|only)\\s+("+COUNT_RE+")[ -]+(?:english )?words?\\b");
    private static final Pattern DAY=Pattern.compile("后天|明天|今天|(?:下周|本周|星期|礼拜|周)[一二三四五六日天]|\\b(?:(?:this|next) )?(?:monday|tuesday|wednesday|thursday|friday|saturday|sunday|today|tomorrow)\\b");
    private static final Pattern CLOCK=Pattern.compile(
            "(?:早上|上午|中午|下午|傍晚|晚上|凌晨)?(?:[零一两二三四五六七八九十]{1,3}|[0-9]{1,2})(?:点(?:半|[零一二三四五六七八九十0-9]{1,3}分?(?![零一二三四五六七八九十0-9]|个?人|位))?|[:：][0-5]\\d)"
            +"(?:\\s*[ap]\\.?\\s*m\\.?)?|\\b"+COUNT_RE+"(?:[:.][0-5][0-9]| (?:thirty|fifteen|forty five))?\\s*(?:[ap]\\.?\\s*m\\b\\.?|o'clock\\b)"
            +"|\\b(?:noon|midnight)\\b|(?<=\\bat )"+COUNT_RE+"(?: (?:thirty|fifteen|forty five))?\\b");
    private static final Pattern SEATS=Pattern.compile("靠窗(?:户)?|窗边|门口|靠门|靠走道|过道|室外|室内|包间|坐在?(?:里面|外面)|\\b(?:window|aisle|patio|outside|inside|outdoor|indoor|near the door)\\b");
    private static final Pattern PEOPLE=Pattern.compile(
            "(?:[一两二三四五六七八九十0-9]{1,3})(?:个?人|位(?!置))|\\b"+COUNT_RE+"\\s+(?:people|persons?|guests?|diners?)\\b|(?<=\\bparty of )"+COUNT_RE+"\\b|(?<=\\btable for )"+COUNT_RE+"\\b");
    // 只接受整句依次报出日期、时刻、人数、座位的中文短报。叙述或模糊字段不推断预约。
    private static final String SEP="[，,、。\\s]*";
    private static final Pattern PREFERENCE_LINE=Pattern.compile(
            "^(?=[\\p{IsHan}0-9])(?:"+DAY+")"+SEP+"(?:"+CLOCK+")"+SEP+"(?:"+PEOPLE+")"+SEP
            +"(?:要|想要|希望|坐)?(?:靠窗(?:户)?|窗边|靠门|包间|靠走道)(?:的?座位|的?位置)?[，,。.!！\\s]*$");
    // “订”和“定”的转写不能单独证明预约。只接受能完整拆成日期、时刻、人数的请求，
    // 或已撤回后明确说重新开始且完整报出日期、时刻的请求。仍须向来电人确认。
    private static final String SPOKEN_INTRO="^(?:我|我们)?(?:想要?|希望|要|打算)?";
    private static final String DATE_TIME=SEP+"(?:"+DAY+")"+SEP+"(?:"+CLOCK+")";
    private static final Pattern SPOKEN_REQUEST=Pattern.compile(SPOKEN_INTRO
            + "(?:定座|定做|订坐|定)"+DATE_TIME+SEP+"(?:"+PEOPLE+")"
            + "(?:"+SEP+"(?:要|希望|坐)?(?:靠窗(?:户)?|窗边|靠门|包间|靠走道))?[，,。.!！\\s]*$");
    private static final Pattern SPOKEN_RESTART=Pattern.compile(SPOKEN_INTRO
            + "重新(?:定座|定做|订坐|定)"+DATE_TIME+"[，,。.!！\\s]*$");
    private static final Pattern PERIOD=Pattern.compile("^(早上|上午|中午|下午|傍晚|晚上)");
    private static final Pattern BARE_TIME=Pattern.compile("(?:[一二两三四五六七八九]|十[一二]?|[1-9]|1[012])点(?:半)?");
    private static final Pattern MOVE_CLOCK=Pattern.compile(
            "(?:换到|换为|挪到|调到|调整到|调整为|推到|延到|更正为)(?:"+BARE_TIME+")[吧了啊呀]?[。！!，, ]*$");
    private static final Pattern NEGATION=Pattern.compile("(?:不是|不再是|不要|不在|不想|别|不用|取消|\\bnot|\\bno longer|\\bnot for|\\bwithout)\\s*(?:a |the )?$");
    private static final Pattern ALTERNATIVES=Pattern.compile("或者|还是|或是|\\bor\\b");
    private static final Pattern MOVE=Pattern.compile("改[为到成]|换[为到成]|调整到|挪到|更正为");
    private static final Pattern SELF_REPAIR=Pattern.compile("口误|笔误|记错|弄错|(?:^|[，,。；; ])不+(?:[，,。；; ]|$)");
    private static final Pattern CORRECTING=Pattern.compile("改为|改到|换成|不对|更正|应该是|\\b(?:instead|rather|actually|make it|sorry|i mean)\\b");

    TaskState { fields=Map.copyOf(fields); pending=Set.copyOf(pending); alternatives=List.copyOf(alternatives); }
    static TaskState empty() { return new TaskState(Map.of(),Set.of(),false,false,false,0,false,PreferenceHistory.EMPTY,PreferenceCoverage.UNKNOWN,List.of()); }

    private static final List<Pattern> CONDITIONS=List.of(DAY,CLOCK,PEOPLE,SEATS);

    private record Proposal(String original,List<String> choices) {}
    private static Proposal proposal(String text) {
        if (text.length()>96) return null;
        var marker=MOVE.matcher(text);
        if (!marker.find()) return null;
        String original=text.substring(0,marker.start());
        String tail=text.substring(marker.end());
        if (marker.find()) return null;
        String choice=PreferenceEdit.queriedChoice(text,original,tail);
        if (choice.isEmpty()) return null;
        if (CONDITIONS.stream().anyMatch(p->p.matcher(choice).matches()))
            return new Proposal(original,List.of(choice));
        // 常用的日期加时刻是同一项日程。混有其他指令时不能拆词推断。
        var day=DAY.matcher(choice);
        if (!day.lookingAt()) return null;
        var clock=choice.substring(day.end());
        if (PERIOD.matcher(clock).matches()) return new Proposal(original,List.of(day.group()));
        return CLOCK.matcher(clock).matches() ? new Proposal(original,List.of(day.group(),clock)) : null;
    }

    PreferenceEdit edit(String text) {
        var edit=PreferenceEdit.parse(text);
        if (!booking || suspended || edit.preserve()) return edit;
        return fieldIntent(text);
    }

    private static PreferenceEdit fieldIntent(String text) {
        if (text.length()>144 || CONDITIONS.stream().noneMatch(p->p.matcher(text).find())) return PreferenceEdit.NONE;
        var decision=PreferenceEdit.forField(text);
        // 严格限定为一个完整的否定目标。混合修改和多项条件仍由整句核对。
        if (decision.kind()==PreferenceEdit.Kind.KEEP
                && CONDITIONS.stream().noneMatch(p->p.matcher(decision.withdrawn()).matches())) return PreferenceEdit.NONE;
        return decision;
    }

    private static final Pattern CLAUSES=Pattern.compile("[^，,；;。！？!?]+[，,；;。！？!?]*");
    private record Selection(String text,List<String> declined,boolean consulting) {}

    // 同轮可能既改人数又询价，或在另一分句否定某个日期。只在提取字段时去掉非决定分句。
    // 仍用原话做权限与完整性判断，模型也须回答保留的咨询。
    private static Selection selection(String text) {
        var m=CLAUSES.matcher(text);
        var retained=new StringBuilder();
        var discarded=new java.util.ArrayList<String>();
        boolean consulting=false;
        while (m.find()) {
            String part=m.group().strip();
            var action=fieldIntent(part);
            if (action.kind()==PreferenceEdit.Kind.KEEP) discarded.add(action.withdrawn());
            else if (action.kind()==PreferenceEdit.Kind.QUESTION) consulting=true;
            else retained.append(m.group());
        }
        return discarded.isEmpty() && !consulting ? new Selection(text,List.of(),false)
                : new Selection(retained.toString(),List.copyOf(discarded),consulting);
    }

    // 新预约只说到一个字段时可能继续补充，疑问句、核对和后续修订仍走原路径。
    static boolean bookingPrefix(String text) {
        if (text.length()>128) return false;
        String s=TurnIntent.words(text);
        if (!(BOOK.matcher(s).find() || SHORT_BOOK.matcher(s).find()) || RECALL.matcher(s).find()) return false;
        return endsWith(s,DAY) || endsWith(s,CLOCK) || endsWith(s,PEOPLE) || endsWith(s,SEATS);
    }

    private static boolean endsWith(String text, Pattern field) {
        var match=field.matcher(text);
        while (match.find()) if (match.end()==text.length()) return true;
        return false;
    }

    private static int number(String s) {
        for (int i=0;i<COUNT.length;i++) if (COUNT[i].equals(s)) return i;
        return Integer.parseInt(s);
    }

    private static void extract(Map<String,Slot> next,Set<String> pending,String text,long version,String key,Pattern pattern,
                                boolean focus,List<String> superseded) {
        var m=pattern.matcher(text);
        int end=-1;
        while (m.find()) {
            String value=switch (m.group().strip()) {
                case "坐里面","坐在里面" -> "室内";
                case "坐外面","坐在外面" -> "室外";
                default -> m.group().strip();
            };
            // 二选一还没有定下来。只把明确更正后的值带到下一轮。
            if (end>=0 && ALTERNATIVES.matcher(text.substring(end,m.start())).find()
                    && !CORRECTING.matcher(text.substring(end,m.start())).find()) {
                next.remove(key);
                pending.add(key);
                return;
            }
            String prefix=text.substring(Math.max(0,m.start()-20),m.start());
            if (focus && end>=0) {
                var earlier=next.get(key);
                String change=text.substring(end,m.start());
                if (earlier!=null && earlier.version()==version && !PreferenceValue.same(earlier.value(),value)
                        && (MOVE.matcher(change).find() || CORRECTING.matcher(change).find()
                            || SELF_REPAIR.matcher(change).find() || TurnIntent.of(change,false)==TurnIntent.CORRECTION))
                    superseded.add(earlier.value());
            }
            end=m.end();
            if (NEGATION.matcher(prefix).find()) {
                Slot old=next.get(key);
                if (old==null || (focus ? PreferenceValue.same(old.value(),value) : old.value().equals(value))) {
                    next.remove(key);
                    pending.add(key);
                }
            } else {
                var old=next.get(key);
                pending.remove(key);
                if (old==null || !old.value().equals(value))
                    next.put(key,new Slot(value,version,old==null ? "" : old.value()));
            }
        }
    }

    Update propose(String utterance,TurnIntent intent,long version) {
        return propose(utterance,intent,version,PreferenceEdit.NONE,false);
    }

    private static final Pattern RESERVE=Pattern.compile("(?<!不)(?:想|要|打算|希望)(?:先|再)?订(?:个|在|到)?(?=今天|明天|后天|下周|本周|星期|礼拜|周)");
    private static final Pattern OTHER=Pattern.compile("票|航班|火车|快递|外卖|订单|合同|转账|付款");
    Update propose(String utterance,TurnIntent intent,long version,PreferenceEdit edit,boolean focus) {
        String text=utterance.toLowerCase(Locale.ROOT).replace('’','\'').replaceAll("\\s+"," ").strip();
        int persistent=STOP_LIMIT.matcher(text).find()?0:words;
        int current=persistent;
        var length=LENGTH.matcher(text);
        if (length.find()) {
            int n=number(length.group(1));
            if (n>=2 && n<=32) {
                current=n;
                if (PERSIST.matcher(text).find()) persistent=n;
            }
        }
        boolean explicitRestart=focus && withdrawn && text.length()<=64 && SPOKEN_RESTART.matcher(text).matches();
        boolean reset=(explicitRestart || RESET.matcher(text).find()) && edit.kind()!=PreferenceEdit.Kind.QUESTION;
        boolean withdrawal=intent==TurnIntent.CANCEL;
        boolean namesBooking=BOOK.matcher(text).find() || SHORT_BOOK.matcher(text).find()
                || PREFERENCE_LINE.matcher(text).matches() || explicitRestart
                || focus && !booking && text.length()<=80 && SPOKEN_REQUEST.matcher(text).matches()
                || focus && RESERVE.matcher(text).find() && CLOCK.matcher(text).find()
                    && PEOPLE.matcher(text).find() && !OTHER.matcher(text).find();
        boolean readback=focus && PreferenceEdit.readback(text);
        // 询问刚说过的预约条件不等于发起新预约。没有有效意向时仍保留撤回状态。
        boolean active=!withdrawal && (booking || namesBooking && !(withdrawn && readback));
        boolean aboutChange=edit.kind()==PreferenceEdit.Kind.QUESTION && MOVE.matcher(text).find();
        boolean offTopic=intent==TurnIntent.SWITCH || (booking && !aboutChange && TOPIC.matcher(text).find());
        boolean paused=active && !reset && !namesBooking && edit.withdrawn().isBlank() && (offTopic ||
                suspended && !BACK.matcher(text).find() && intent!=TurnIntent.RESUME);
        var values=new LinkedHashMap<String,Slot>();
        var unclear=new LinkedHashSet<String>();
        if (!reset && active) {
            values.putAll(fields);
            unclear.addAll(pending);
        }
        var revisions=!reset && active && focus ? history : PreferenceHistory.EMPTY;
        // 本轮多次更正同一项，尚未提交的中间值只作本地拦截，不能进入撤回栈。
        var superseded=new java.util.ArrayList<String>();
        var operation=active && !paused ? edit.kind() : PreferenceEdit.Kind.NONE;
        String waitingPeriod=revisions.waitingPeriod();
        var selected=focus && booking && active && !paused && !reset && operation==PreferenceEdit.Kind.NONE
                ? selection(text) : new Selection(text,List.of(),false);
        // 咨询只保留明示的原始条件。备选值既不覆盖当前字段，也不占用一次撤回。
        var inquiry=focus && active && !paused && !reset && edit.withdrawn().isEmpty()
                && (operation==PreferenceEdit.Kind.NONE || operation==PreferenceEdit.Kind.QUESTION)
                ? proposal(text) : null;
        if (inquiry!=null) {
            selected=new Selection(booking ? "" : inquiry.original(),List.of(),true);
            if (!booking) operation=PreferenceEdit.Kind.NONE;
        }
        if (operation==PreferenceEdit.Kind.UNDO) {
            var restored=revisions.undo(edit.field(),values,unclear);
            if (restored==revisions) operation=PreferenceEdit.Kind.AMBIGUOUS;
            revisions=restored;
        } else if (operation==PreferenceEdit.Kind.PERIOD) {
            var previous=values.get("time");
            if (previous==null || !previous.value().startsWith(edit.period())) {
                // 仅更换时段不代表同意把上午的钟点移到下午。等待对方补齐。
                values.remove("time");
                unclear.add("time");
                waitingPeriod=edit.period();
            }
        } else if (active && !paused && operation==PreferenceEdit.Kind.NONE) {
            extract(values,unclear,selected.text(),version,"day",DAY,focus,superseded);
            // 无标点口述里，星期的最后一个字和数字时刻的分钟不能再次作为下一项的开头。
            // 只给后续字段提取建立边界，原话、否定范围和授权输入保持不变。
            String afterDays=focus ? DAY.matcher(selected.text()).replaceAll("$0 ") : selected.text();
            extract(values,unclear,afterDays,version,"time",CLOCK,focus,superseded);
            // 单纯改小时仍沿用最近明确的时段，不替代用户新说的时段或 24 小时制。
            var old=fields.get("time");
            var changed=values.get("time");
            if (!waitingPeriod.isEmpty() && changed!=null && changed.version()==version) {
                // 只在刚刚询问过具体钟点时拼回已明确的时段。新说的完整时刻优先。
                if (BARE_TIME.matcher(changed.value()).matches())
                    values.put("time",new Slot(waitingPeriod+changed.value(),version,""));
                waitingPeriod="";
            } else if (!reset && (intent==TurnIntent.CORRECTION || focus && MOVE_CLOCK.matcher(selected.text()).find())
                    && old!=null && changed!=null
                    && changed.version()==version && BARE_TIME.matcher(changed.value()).matches()) {
                var period=PERIOD.matcher(old.value());
                if (period.find()) values.put("time",new Slot(period.group()+changed.value(),version,old.value()));
            }
            String afterClocks=focus ? CLOCK.matcher(afterDays).replaceAll("$0 ") : afterDays;
            extract(values,unclear,afterClocks,version,"party",PEOPLE,focus,superseded);
            extract(values,unclear,selected.text(),version,"seat",SEATS,focus,superseded);
            // 先补齐已经明确的时段，再识别同义复述。复述不占用一次撤回机会。
            if (focus && !reset) values.replaceAll((key,next)->{
                Slot prior=fields.get(key);
                return prior!=null && PreferenceValue.same(prior.value(),next.value()) ? prior : next;
            });
        }
        if (focus && booking && active && !paused && !reset
                && (operation==PreferenceEdit.Kind.NONE || operation==PreferenceEdit.Kind.PERIOD))
            revisions=revisions.update(fields,pending,values,unclear,version,waitingPeriod);
        boolean restart=focus && reset && active && (booking || withdrawn);
        if (restart) revisions=history.restart(fields,values);
        // 同句先提议又明确撤回的目标不入栈，也不能在之后的其他追问中复活。
        if (active && focus && !edit.withdrawn().isBlank())
            revisions=revisions.discard(edit.withdrawn(),values);
        for (String denied:selected.declined()) revisions=revisions.discard(denied,values);
        for (String prior:superseded) revisions=revisions.discard(prior,values);
        List<String> nextChoice=focus && active && !reset ? alternatives : List.of();
        if (!paused && !nextChoice.isEmpty()) {
            if (PreferenceEdit.passesOnChange(text)) {
                for (String value:nextChoice) revisions=revisions.discard(value,values);
                nextChoice=List.of();
            } else if (!values.equals(fields) || !unclear.equals(pending)) nextChoice=List.of();
        }
        if (inquiry!=null) nextChoice=inquiry.choices();
        if (selected.consulting()) operation=PreferenceEdit.Kind.QUESTION;
        // 一项明确保留，另一项无法落到任一已知条件。识别不全时不能靠生成内容补齐。
        if (focus && booking && !paused && active && !reset && operation==PreferenceEdit.Kind.NONE
                && values.equals(fields) && unclear.equals(pending) && !values.isEmpty()
                && MOVE.matcher(text).find() && PreferenceEdit.keepsFieldDuringChange(text)
                && CONDITIONS.stream().noneMatch(m->m.matcher(text).find()))
            operation=PreferenceEdit.Kind.REPEAT_DETAIL;
        String event="";
        if (!values.equals(fields) || !unclear.equals(pending)) event=values.isEmpty()?"field_cleared":"field_changed";
        else if (active && !paused && !values.isEmpty()) event="field_preserved";
        var details=RequestDetails.of(text,pickup,intent);
        if (!details.correction().isEmpty()) event="field_changed";
        // 插入的旁支话题不修改用户条件，也不提升覆盖级别。回到原任务时仍逐词检查本轮。
        var covered=!focus || !active || reset || !unclear.isEmpty() ? PreferenceCoverage.UNKNOWN
                : paused ? coverage : coverage.next(text,version,values,operation);
        return new Update(new TaskState(values,unclear,active,paused,withdrawal || (withdrawn && !active),
                persistent,details.pickup(),revisions,covered,nextChoice),active&&!paused,current,readback || RECALL.matcher(text).find(),event,details,operation,restart);
    }
}
