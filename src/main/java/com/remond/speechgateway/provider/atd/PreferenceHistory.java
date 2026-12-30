package com.remond.speechgateway.provider.atd;

import java.util.*;
import com.remond.speechgateway.provider.atd.TaskState.Slot;

/** 只在 accept 时替换的不可变编辑记录，一次修订可以同时改多个字段。回退不进入撤回栈。 */
record PreferenceHistory(List<Edit> edits, List<String> retired, String waitingPeriod) {
    private static final int LIMIT=10;
    private record Edit(long version,String field,Slot before,boolean pending,String period) {}
    static final PreferenceHistory EMPTY=new PreferenceHistory(List.of(),List.of(),"");
    PreferenceHistory { edits=List.copyOf(edits); retired=List.copyOf(retired); }
    private static final List<String> KEYS=List.of("day","time","party","seat");

    PreferenceHistory update(Map<String,Slot> before,Set<String> ambiguous, Map<String,Slot> now,Set<String> pending,
                             long version,String nextPeriod){
        var next=new ArrayList<>(edits);
        var omitted=new ArrayList<>(retired);
        for (String key:KEYS) {
            boolean time=key.equals("time");
            if (Objects.equals(before.get(key),now.get(key)) && ambiguous.contains(key)==pending.contains(key)
                    && (!time || nextPeriod.equals(waitingPeriod))) continue;
            next.add(new Edit(version,key,before.get(key),ambiguous.contains(key),time ? waitingPeriod : ""));
            if (before.containsKey(key)) omitted.add(before.get(key).value());
        }
        // 按整次提交淘汰，禁止仅留下同一轮的部分字段。
        while (!next.isEmpty() && version-next.getFirst().version()>2L*LIMIT) next.removeFirst();
        return new PreferenceHistory(next,activeOnly(omitted,now),nextPeriod);
    }

    // 新预约没有可撤回的上一笔操作，旧值仅用于防止本通再次答成旧需求。
    PreferenceHistory restart(Map<String,Slot> before,Map<String,Slot> now) {
        var omitted=new ArrayList<>(retired);
        before.values().forEach(s->omitted.add(s.value()));
        return new PreferenceHistory(List.of(),activeOnly(omitted,now),"");
    }

    PreferenceHistory discard(String target,Map<String,Slot> now) {
        var omitted=new ArrayList<>(retired);
        omitted.add(target);
        return new PreferenceHistory(edits,activeOnly(omitted,now),waitingPeriod);
    }

    PreferenceHistory undo(String target,Map<String,Slot> now,Set<String> pending) {
        var next=new ArrayList<>(edits);
        var omitted=new ArrayList<>(retired);
        String restored=waitingPeriod;
        long step=-1;
        for (int i=next.size()-1;i>=0;i--) {
            var edit=next.get(i);
            if (step>=0 && step!=edit.version()) break;
            if (!target.equals("*") && !target.equals(edit.field())) continue;
            step=edit.version();
            if (edit.field().equals("time")) restored=edit.period();
            next.remove(i);
            Slot discarded=now.remove(edit.field());
            if (discarded!=null) omitted.add(discarded.value());
            if (edit.before()!=null) now.put(edit.field(),edit.before());
            if (edit.pending()) pending.add(edit.field()); else pending.remove(edit.field());
        }
        if (step<0) return this;
        return new PreferenceHistory(next,activeOnly(omitted,now),restored);
    }

    private static List<String> activeOnly(List<String> candidates,Map<String,Slot> now){
        return candidates.stream().skip(Math.max(0,candidates.size()-4L*LIMIT)).distinct()
                .filter(s->now.values().stream().noneMatch(v->v.value().equals(s))).toList();
    }
}
