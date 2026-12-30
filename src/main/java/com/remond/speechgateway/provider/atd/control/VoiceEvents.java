package com.remond.speechgateway.provider.atd.control;

import java.util.Map;

/** 在本通串行队列中投递事件，不跨线程共享可变的模型消息。 */
@FunctionalInterface
interface VoiceEvents {
    void send(Map<String,Object> fields);
    default void mark(String name, long owner) { send(Map.of("type",name,"id",owner)); }
}
