package com.remond.speechgateway.diagnostics.signal;

import java.util.Map;
import org.mjsip.sip.message.SipMessage;

/** 只允许写入单次通话的事件。归档、查询、控制台和持久化不进入会话层。 */
public interface CallTrace {
    CallTrace OFF = new CallTrace() {};

    default Leg incoming(String key) { return Leg.OFF; }
    default Leg attach(String key, String journal, String transport, String session) { return Leg.OFF; }
    default void text(String transport, String direction, String raw) {}
    default void signal(String transport, String direction, SipMessage message) {}

    interface Leg {
        Leg OFF = new Leg() {};
        default boolean enabled() { return false; }
        default void protect() {}
        default boolean protectedCall() { return false; }
        default String rootId() { return ""; }
        default String name() { return ""; }
        default Leg attempt(String id) { return OFF; }
        default void bind(String call, String channel) {}
        default void event(String kind, String state, String ref, Map<String, Object> fields) {}
        default void release(boolean ok) {}
        default void text(String direction, String raw) {}
        default void signal(String direction, SipMessage message) {}
    }
}
