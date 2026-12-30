package com.remond.speechgateway.diagnostics;

import java.util.List;
import java.util.Set;

/** 每通装配时的固定策略。仅允许公开的协议枚举，不保存环境变量、目录和提示词。 */
public record TurnProfile(String policy, List<Feature> features, AckTiming ackTiming) {
    public TurnProfile(String policy,List<Feature> features) {this(policy,features,null);}

    /** afterMs 为零表示这一通未装配承接语。管理端只读取数值，不接收本机配置路径。 */
    public record AckTiming(int afterMs,int defaultAfterMs,boolean managed) {}

    private static final Set<String> POLICIES=Set.of("standard","p0","followup","compact","experience");
    public TurnProfile {
        policy=policy!=null && POLICIES.contains(policy) ? policy : "custom";
        features=List.copyOf(features);
    }

    public record Feature(String name,boolean requested,String reason) {
        public Feature {
            if (!name.matches("[a-z][a-zA-Z]{1,31}") || !reason.matches("[a-z_]{0,32}"))
                throw new IllegalArgumentException("未知策略项");
        }
        public boolean active(){return requested && reason.isEmpty();}
    }

    public List<String> enabled(){
        return features.stream().filter(Feature::active).map(Feature::name).toList();
    }
}
