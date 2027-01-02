package com.remond.speechgateway.media.rtp;

import java.util.Objects;

/** 已通过 SIP 对端策略的端点。方向以网关为参照，和本地 SDP 应答一致。 */
public record RtpEndpoint(String address,int port,int packetMs,Direction direction) {
    public enum Direction {
        DUPLEX("sendrecv",true,true), SEND("sendonly",false,true),
        RECEIVE("recvonly",true,false), HELD("inactive",false,false);

        public final String attribute;
        public final boolean receive,send;
        Direction(String attribute,boolean receive,boolean send) {
            this.attribute=attribute;
            this.receive=receive;
            this.send=send;
        }
    }

    public RtpEndpoint {
        Objects.requireNonNull(address);
        Objects.requireNonNull(direction);
        if(port<1 || port>65534 || packetMs<10 || packetMs>40 || packetMs%10!=0)
            throw new IllegalArgumentException("RTP 端口或包长不支持");
    }

    public String peer() {return address+":"+port;}
    public boolean moves(RtpEndpoint other) {return port!=other.port || !address.equals(other.address);}
}
