package com.remond.speechgateway.sip;

import java.util.UUID;

/** 可交接内线的不可变定位和端口规则。不持有协议事务或文件句柄。 */
record PeerBinding(long owner, long revision, int sip, int rtp, int remote,
               boolean events, String call, String branch, String tag, int ssrc, long next) {
    static final int FIRST = 47700;
    static final int SLOTS = 128;
    static final int BIDIRECTIONAL_CLOCK = Long.BYTES + Integer.BYTES;

    boolean validGroup() {
        return rtp >= FIRST && rtp < FIRST + SLOTS * 4 && (rtp - FIRST) % 4 == 0 && sip == rtp + 2;
    }

    PeerBinding {
        if (owner <= 0 || revision <= 0 || !validPort(sip) || !validPort(rtp) || !validPort(remote)
                || (rtp & 1) != 0 || !UUID.fromString(call).toString().equals(call)
                || !branch.matches("z9hG4bK[0-9a-f-]{36}") || !tag.matches("[A-Za-z0-9_.+-]{1,128}")) {
            throw new IllegalArgumentException("Invalid dialog state");
        }
    }
    private static boolean validPort(int port) { return port >= 1024 && port <= 65534; }
}
