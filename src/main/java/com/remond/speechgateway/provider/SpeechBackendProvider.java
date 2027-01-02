package com.remond.speechgateway.provider;

import com.remond.speechgateway.domain.TranslationLanguages;
import java.util.Map;
import java.util.Objects;

/**
 * 一个提供方注册为一个 Spring Bean。声明的名字只用于匹配显式配置的路由。
 * 共享连接池由 Bean 管理，每次 open 必须创建独立的后端。返回后由会话关闭一次。
 */
public interface SpeechBackendProvider {
    /** 稳定的小写名称，不得与内建模式重名。 */
    String id();

    /** 启动时绑定一次，缺少必需参数或遇到未知配置时抛出 IllegalArgumentException。 */
    Binding bind(Route route);

    record Route(String number, Map<String,String> options) {
        public Route {
            Objects.requireNonNull(number);
            options = Map.copyOf(options);
        }

        @Override public String toString() { return "Route[" + number + ", optionKeys=" + options.keySet() + "]"; }
    }

    /** 输出归当前通话。音频必须沿用回调收到的代次，不能补交已撤销的帧。 */
    record Call(String sessionId, int sampleRate, TranslationLanguages languages, SpeechBackend.Output output) {
        public Call {
            Objects.requireNonNull(sessionId);
            Objects.requireNonNull(output);
            if (sampleRate != 8000 && sampleRate != 16000)
                throw new IllegalArgumentException("只支持 8 kHz 和 16 kHz");
        }
    }

    @FunctionalInterface
    interface Binding {
        SpeechBackend open(Call call);
    }
}
