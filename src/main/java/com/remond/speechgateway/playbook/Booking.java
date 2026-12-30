package com.remond.speechgateway.playbook;

import java.util.List;
import java.util.Map;

/** 预约事实的唯一所有者是原有对话任务状态。流程只持有递交时的快照和已送达确认问题的版本。 */
public interface Booking {
    record Facts(long revision, Map<String, String> values, List<String> missing, boolean changed, boolean cancelled) {
        public Facts {
            values = Map.copyOf(values);
            missing = List.copyOf(missing);
        }

        boolean complete() { return !cancelled && missing.isEmpty(); }

        String question() {
            if (!complete()) return "还需要" + String.join("、", missing) + "，请您补充。";
            String summary = values.get("day") + values.get("time") + "，" + values.get("party");
            if (values.containsKey("seat")) summary += "，" + values.get("seat");
            return "请核对模拟预约，" + summary + "。请说确认提交，或告诉我要改哪里。";
        }
    }

    void clear();
    Facts apply(String utterance);
    Facts facts();
}
