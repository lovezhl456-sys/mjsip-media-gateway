package com.remond.speechgateway.provider.atd.store;

import java.math.BigDecimal;
import java.util.regex.Pattern;

/** 计量标识只使用内部编号，不接受电话号码、用户文本或原始 SIP 头。 */
public record Reservation(String profile, String callId, String requestId, BigDecimal reservedUsd) {
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.:-]{0,127}");

    public Reservation {
        if (!validId(profile) || !validId(callId) || !validId(requestId)
                || reservedUsd == null || reservedUsd.signum() < 0)
            throw new IllegalArgumentException("Invalid ATD reservation");
    }

    static boolean validId(String value) { return value != null && ID.matcher(value).matches(); }
}
