package com.remond.speechgateway.provider.atd;

import com.remond.speechgateway.playbook.Booking;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 语音入口和文字演练共用正式采纳、偏好更改和逐项撤回的实现，不从话术反推条件。 */
public final class PlaybookBooking implements Booking {
    private static final Map<String, String> LABELS =
            Map.of("day", "日期", "time", "时间", "party", "人数", "seat", "座位");
    private AtdDialogue dialogue;
    private long revision;
    private TaskState facts;

    public PlaybookBooking() { clear(); }

    @Override public void clear() {
        dialogue = new AtdDialogue(true);
        var begin = dialogue.request("我要预约");
        dialogue.accept(begin);
        facts = begin.update().next();
        revision++;
    }

    @Override public Facts apply(String utterance) {
        var proposal = dialogue.request(utterance);
        var next = proposal.update().next();
        if (next.suspended() || !next.booking() && !next.withdrawn()) return facts();
        boolean changed = !facts.fields().equals(next.fields()) || !facts.pending().equals(next.pending());
        dialogue.accept(proposal);
        facts = next;
        revision++;
        return snapshot(changed);
    }

    @Override public Facts facts() { return snapshot(false); }

    private Facts snapshot(boolean changed) {
        var values = new LinkedHashMap<String, String>();
        var missing = new ArrayList<String>();
        for (String key : List.of("day", "time", "party", "seat")) {
            var slot = facts.fields().get(key);
            if (facts.pending().contains(key) || slot == null && !key.equals("seat")) {
                missing.add(LABELS.get(key));
            } else if (slot != null) {
                values.put(key, slot.value());
            }
        }
        return new Facts(revision, values, missing, changed, facts.withdrawn());
    }
}
