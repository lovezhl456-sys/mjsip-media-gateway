package com.remond.speechgateway.sip;

import com.remond.speechgateway.domain.CodecProfile;
import com.remond.speechgateway.media.rtp.RtpEndpoint;
import com.remond.speechgateway.media.rtp.RtpEndpoint.Direction;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** 单通 SIP 对话的媒体协商状态。先完整校验，再由媒体腿切换。拒绝时保留上一份成功应答。 */
final class SipMediaRefresh {
    private final String signalling;
    private final int port;
    private final String original;
    private final Set<String> permitted;
    private final CodecProfile format;
    private final boolean extended;
    private final Integer event;
    private final int eventRate;
    private long sequence;
    private RtpEndpoint active;
    private long holdStarted;
    private long version=1;

    SipMediaRefresh(SdpOffer first, CodecProfile chosen, String signalling, int port, long sequence, boolean directory) {
        this.signalling=signalling;
        this.port=port;
        this.sequence=sequence;
        original=first.connectionAddress();
        // 已选 G.711 的对端仍可重发 Opus 和双时钟声明。按初次能力解析，再核对本腿保留的格式。
        extended=first.extended();
        format=chosen;
        event=first.event(format);
        eventRate=first.eventRate(format);
        active=new RtpEndpoint(original,first.audioPort(),first.ptimeMs(),Direction.DUPLEX);
        permitted=directory?Set.of():Arrays.stream(System.getProperty("mjsip.media.refreshPeers","").split(","))
                .map(String::trim).filter(v -> !v.isEmpty()).collect(Collectors.toUnmodifiableSet());
    }

    boolean acceptRequest(String host,int sourcePort,long cseq) {
        if(!Objects.equals(signalling,host) || port!=sourcePort || cseq<=sequence) return false;
        sequence=cseq;
        return true;
    }

    RtpEndpoint select(byte[] body) throws SdpParseException {
        var next=SdpOffer.refresh(body,extended);
        if(!format.equals(next.retained(format.codec())) || !Objects.equals(event,next.event(format))
                || eventRate!=next.eventRate(format))
            throw new SdpParseException("重协商不能更换编码、参数或按键时钟");
        String address=next.connectionAddress();
        if(address.equals("0.0.0.0"))
            return new RtpEndpoint(active.address(),active.port(),active.packetMs(),Direction.HELD);
        if(!address.equals(original) && !permitted.contains(address))
            throw new SdpParseException("不接受未登记的媒体地址");
        var mode=switch(next.direction()) {
            case "sendonly" -> Direction.RECEIVE;
            case "recvonly" -> Direction.SEND;
            case "inactive" -> Direction.HELD;
            default -> Direction.DUPLEX;
        };
        return new RtpEndpoint(address,next.audioPort(),next.ptimeMs(),mode);
    }

    void applied(RtpEndpoint endpoint,long now) {
        if(active.direction()!=endpoint.direction()) version++;
        active=endpoint;
        if(endpoint.direction()==Direction.DUPLEX) holdStarted=0;
        else if(holdStarted==0) holdStarted=now;
    }

    boolean timedOut(long now,long last,long silenceLimit,long holdLimit) {
        return holdStarted==0 ? now-last>=silenceLimit : now-holdStarted>=holdLimit;
    }

    String answer(String base) {
        if(version==1) return base;
        // 初始应答由 SdpFactory 生成，初始 o= 版本为 1。只在本地方向改变时递增。
        String updated=base.replaceFirst("(?m)^(o=\\S+ \\S+ )\\d+ ","$1"+version+" ");
        String direction="a="+active.direction().attribute;
        if(updated.lines().anyMatch("a=sendrecv"::equals))
            return updated.replace("a=sendrecv\r\n",direction+"\r\n");
        return updated.stripTrailing()+"\r\n"+direction+"\r\n";
    }
}
