package com.remond.speechgateway.playbook.runtime;

import java.util.function.BiConsumer;

/** 只向呼控请求登记过的售后坐席。呼叫者和剧本均不能指定 SIP 目的地。 */
public interface SeatAccess {
    boolean available();
    Runnable request(String sessionId, BiConsumer<String, String> feedback);
}
