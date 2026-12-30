package com.remond.speechgateway.media.webrtc;

import java.util.List;
import java.util.regex.Pattern;
import org.restcomm.media.core.rtp.channels.AudioChannel;

/** 一个音频 m-line，使用 ICE lite 的回环候选。拒绝视频、明文和非 G.711 请求。 */
public record WebRtcOffer(String mid, String fingerprint, int pt, Integer eventPt, String certificate, String privateKey) {
    private static String field(String sdp, String pattern) {
        var m = Pattern.compile(pattern, Pattern.MULTILINE).matcher(sdp);
        if (!m.find()) throw new IllegalArgumentException("missing media attribute");
        var value = m.group(1);
        if (m.find()) throw new IllegalArgumentException("ambiguous media attribute");
        return value;
    }

    // 浏览器可能同时提供 48/32/16/8 kHz 按键事件。只选择与 G.711 同时钟的动态负载号。
    private static Integer events(String sdp, List<String> payloads) {
        var matches = Pattern.compile("(?im)^a=rtpmap:(\\d{1,3}) telephone-event/8000$").matcher(sdp);
        while (matches.find()) {
            String id = matches.group(1);
            int pt = Integer.parseInt(id);
            if (pt < 96 || pt > 127 || !payloads.contains(id)) continue;
            field(sdp, "^a=rtpmap:" + id + " (.*)$");
            return pt;
        }
        return null;
    }

    public static WebRtcOffer parse(String sdp, String certificate, String privateKey) {
        if (sdp == null || sdp.lines().filter(t -> t.startsWith("m=")).count() != 1) {
            throw new IllegalArgumentException("one audio stream required");
        }
        var payloads = List.of(field(sdp, "^m=audio [1-9][0-9]* UDP/TLS/RTP/SAVPF ([0-9 ]+)$").split(" +"));
        int pt = payloads.contains("0") ? 0 : payloads.contains("8") ? 8 : -1;
        String codec = pt == 0 ? "PCMU" : "PCMA";
        if (pt < 0 || sdp.lines().noneMatch("a=rtcp-mux"::equals)
                || !field(sdp, "^a=(sendrecv|sendonly|recvonly|inactive)$").equals("sendrecv")
                || !field(sdp, "^a=setup:(.*)$").equals("actpass")
                || !field(sdp, "^a=rtpmap:" + pt + " (.*)$").equalsIgnoreCase(codec + "/8000")) {
            throw new IllegalArgumentException("unsupported G.711 offer");
        }
        field(sdp, "^a=ice-ufrag:([a-zA-Z0-9+/]{4,256})$");
        field(sdp, "^a=ice-pwd:([a-zA-Z0-9+/]{22,256})$");
        return new WebRtcOffer(field(sdp, "^a=mid:([A-Za-z0-9_-]{1,24})$"),
                field(sdp, "^a=fingerprint:sha-256 ((?:[0-9a-fA-F]{2}:){31}[0-9a-fA-F]{2})$"),
                pt, events(sdp, payloads), certificate, privateKey);
    }

    @Override public String toString() { return "WebRtcOffer[" + codec() + "]"; }
    public String codec() { return pt == 0 ? "PCMU" : "PCMA"; }

    private String codecs() {
        return pt + (eventPt == null ? "" : " " + eventPt);
    }

    private String mappings() {
        String map = "a=rtpmap:" + pt + " " + codec() + "/8000";
        return eventPt == null ? map : map + "\r\na=rtpmap:" + eventPt + " telephone-event/8000"
                + "\r\na=fmtp:" + eventPt + " 0-15";
    }

    // 仅供内部编码协商，网络上只返回含 ICE 和 DTLS 的应答。
    public String codecView() {
        return String.join("\r\n", "v=0", "o=- 1 1 IN IP4 127.0.0.1", "s=-", "c=IN IP4 127.0.0.1",
                "t=0 0", "m=audio 9 RTP/AVP " + codecs(), mappings(), "a=rtcp-mux", "a=sendrecv", "");
    }

    public String answer(AudioChannel ch) {
        int port = ch.getRtpPort();
        long ssrc = ch.getSsrc() & 0xffff_ffffL;
        String fp = ch.getDtlsFingerprint().replace("SHA-256 ", "sha-256 ");
        if (!fp.matches("sha-256 (?:[0-9a-fA-F]{2}:){31}[0-9a-fA-F]{2}")) {
            throw new IllegalStateException("certificate");
        }
        return String.join("\r\n", "v=0", "o=- " + ssrc + " 1 IN IP4 127.0.0.1", "s=-", "t=0 0",
                "a=ice-lite", "a=group:BUNDLE " + mid, "a=msid-semantic: WMS gateway",
                "m=audio " + port + " UDP/TLS/RTP/SAVPF " + codecs(), "c=IN IP4 127.0.0.1", "a=mid:" + mid,
                "a=ice-ufrag:" + ch.getIceUfrag(), "a=ice-pwd:" + ch.getIcePwd(), "a=setup:passive",
                "a=fingerprint:" + fp, "a=rtcp-mux", "a=sendrecv", mappings(), "a=ptime:20",
                "a=msid:gateway voice", "a=ssrc:" + ssrc + " cname:speech-gateway.local",
                "a=candidate:1 1 UDP 2130706431 127.0.0.1 " + port + " typ host", "a=end-of-candidates", "");
    }
}
