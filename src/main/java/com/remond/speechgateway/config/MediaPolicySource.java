package com.remond.speechgateway.config;

/** 一次协商使用同一份策略。运行中的通话不随控制台配置变化。 */
@FunctionalInterface
public interface MediaPolicySource {
    Selection select(String route, String transport);

    interface Selection {
        int requested();
        int frames();
        MediaPolicy effective();
    }
}
