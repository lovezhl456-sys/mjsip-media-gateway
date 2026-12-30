package com.remond.speechgateway.service;

import com.remond.speechgateway.domain.Codec;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;

public final class SdpMediaOfferBuilder {

    private SdpMediaOfferBuilder() {
    }

    public static RemoteRtp parseRemoteRtp(String address) {
        if (address == null || address.isBlank()) {
            throw new IllegalArgumentException("remote_rtp_address 不能为空");
        }
        int separator = address.lastIndexOf(':');
        if (separator < 1 || separator == address.length() - 1) {
            throw new IllegalArgumentException("remote_rtp_address 必须是 IPv4:port");
        }
        String host = address.substring(0, separator);
        int port;
        try {
            port = Integer.parseInt(address.substring(separator + 1));
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("RTP port 非法", error);
        }
        RemoteRtp remote = new RemoteRtp(host, port);
        try {
            InetAddress parsed = InetAddress.getByName(host);
            if (!(parsed instanceof Inet4Address) || !parsed.getHostAddress().equals(host)) {
                throw new IllegalArgumentException("首版只接受规范 IPv4 字面量");
            }
        } catch (UnknownHostException error) {
            throw new IllegalArgumentException("RTP IPv4 地址非法", error);
        }
        return remote;
    }

    public static String build(RemoteRtp remote, Codec codec, Integer telephoneEventPayloadType) {
        return buildNegotiated(remote, codec, telephoneEventPayloadType == null ? 101 : telephoneEventPayloadType);
    }

    public static String buildNegotiated(RemoteRtp remote, Codec codec, Integer telephonePt) {
        if (telephonePt != null && (telephonePt < 96 || telephonePt > 127)) {
            throw new IllegalArgumentException("telephone-event payload type 必须在 96..127");
        }
        String payloads = String.valueOf(codec.payloadType());
        String events = "";
        if (telephonePt != null) {
            payloads += " " + telephonePt;
            events = "a=rtpmap:" + telephonePt + " telephone-event/8000\r\n"
                    + "a=fmtp:" + telephonePt + " 0-15\r\n";
        }
        return "v=0\r\n"
                + "o=- 1 1 IN IP4 " + remote.host() + "\r\n"
                + "s=Speech Gateway Peer\r\n"
                + "c=IN IP4 " + remote.host() + "\r\n"
                + "t=0 0\r\n"
                + "m=audio " + remote.port() + " RTP/AVP " + payloads + "\r\n"
                + "a=rtpmap:" + codec.payloadType() + ' ' + codec.name() + "/8000\r\n"
                + events + "a=ptime:20\r\n"
                + "a=sendrecv\r\n";
    }

    public record RemoteRtp(String host, int port) {
        public RemoteRtp {
            if (port < 1 || port >= 65_535) {
                throw new IllegalArgumentException("RTP port 必须在 1..65534，以保留相邻的 RTCP port");
            }
        }

        @Override
        public String toString() {
            return host + ":" + port;
        }
    }
}
