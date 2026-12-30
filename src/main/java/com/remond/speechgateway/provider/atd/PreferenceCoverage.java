package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.provider.atd.policy.PreferenceEdit;
import java.util.HashSet;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 只证明预约对话能否完全从字段还原，不再识别第二套日期或人数。
 * 有一句不能完整解释就停止直接复述，历史被截短也不能消除这个限制。
 */
enum PreferenceCoverage {
    UNKNOWN, FIELDS, READBACK;

    private static final Pattern REQUEST=Pattern.compile(
            "^(?:我|我们)?(?:想要?|打算|希望|要)?(?:预约|预订|预定|订位|订座|订桌|定座|定做|订坐|定)(?:在|个)?");
    private static final Pattern CHANGE=Pattern.compile(
            "(?:把)?(日期|日子|时间|人数|桌位|位置|座位)?(?:改成|换成|改到|换到|调整到|更正为|改为)");
    private static final Pattern RETURN=Pattern.compile(
            "^(?:回到|继续)(?:之前|刚才|原来|先前)(?:的)?(?:预约|预订|预定|订座|订位)");
    private static final Pattern TOTAL=Pattern.compile("(?:总共|一共|共计|共)");
    private static final Pattern UNDO=Pattern.compile(
            "^(?:那|请|把|只|就|先|算了){0,3}(?:撤回|撤销|收回)(?:上次|刚才|上一轮|最后|之前)?"
            +"(?:的)?(?:日期|时间|人数|座位|位置|桌位)?(?:的)?(?:修改|更改|改动|调整|变化)"
            +"(?:(?:别的|其余|其他)(?:都)?(?:不动|照旧|保留|不变))?$");

    PreferenceCoverage next(String text,long version,Map<String,TaskState.Slot> actual,PreferenceEdit.Kind operation) {
        if (text.length()>96 || !actual.containsKey("day") || !actual.containsKey("time") || actual.size()<3)
            return UNKNOWN;
        String s=text.replaceAll("[\\s，,、。；;！!]","");
        if (version==1 && operation==PreferenceEdit.Kind.NONE) {
            var intro=REQUEST.matcher(s);
            if (intro.find() && consumed(s,intro.end(),actual,true)) return FIELDS;
            return UNKNOWN;
        }
        if (this==UNKNOWN) return UNKNOWN;
        if (operation==PreferenceEdit.Kind.UNDO && UNDO.matcher(s).matches()) return FIELDS;
        if (operation!=PreferenceEdit.Kind.NONE) return UNKNOWN;
        var returning=RETURN.matcher(s);
        int cursor=returning.find() ? returning.end() : 0;
        return PreferenceEdit.readback(s) || consumed(s,cursor,actual,false) ? READBACK : UNKNOWN;
    }

    private static boolean consumed(String text,int cursor,Map<String,TaskState.Slot> fields,boolean first) {
        var seen=new HashSet<String>();
        while (cursor<text.length()) {
            String key="";
            var change=CHANGE.matcher(text).region(cursor,text.length());
            var total=TOTAL.matcher(text).region(cursor,text.length());
            if (first && total.lookingAt()) {
                key="party";
                cursor=total.end();
            } else if (!first && change.lookingAt()) {
                if (change.group(1)!=null) key=switch (change.group(1)) {
                    case "日期","日子" -> "day";
                    case "时间" -> "time";
                    case "人数" -> "party";
                    default -> "seat";
                };
                cursor=change.end();
            } else if (!first && seen.isEmpty()) return false;
            String match=null;
            for (var field:fields.entrySet()) {
                if (!key.isEmpty() && !key.equals(field.getKey())) continue;
                if (!text.startsWith(field.getValue().value(),cursor)) continue;
                if (match!=null) return false;
                match=field.getKey();
            }
            if (match==null || !seen.add(match)) return false;
            cursor+=fields.get(match).value().length();
        }
        return first ? seen.size()==fields.size() : !seen.isEmpty();
    }
}
