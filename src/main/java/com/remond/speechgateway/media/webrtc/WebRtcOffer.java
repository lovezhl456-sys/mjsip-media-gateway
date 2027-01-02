package com.remond.speechgateway.media.webrtc;

import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.domain.CodecProfile;
import com.remond.speechgateway.media.dsp.NativeMedia;
import java.util.List;
import java.util.regex.Pattern;
import org.restcomm.media.core.rtp.channels.AudioChannel;

/** 一个音频 m-line，使用 ICE Lite 的已登记候选。只接受本机可用格式，保留动态 PT。 */
public record WebRtcOffer(String mid, String fingerprint, CodecProfile format, Integer eventPt, int eventRate, String certificate, String privateKey,String candidate) {
    private static String field(String sdp, String pattern) {
        var m = Pattern.compile(pattern, Pattern.MULTILINE).matcher(sdp);
        if (!m.find()) throw new IllegalArgumentException("missing media attribute");
        var value = m.group(1);
        if (m.find()) throw new IllegalArgumentException("ambiguous media attribute");
        return value;
    }

    // 浏览器可能同时提供 48/32/16/8 kHz 按键事件。优先同音频时钟，兼容单独的 8 kHz 事件。
    private static Integer events(String sdp, List<String> payloads,int rate) {
        var matches = Pattern.compile("(?im)^a=rtpmap:(\\d{1,3}) telephone-event/"+rate+"$").matcher(sdp);
        while (matches.find()) {
            String id = matches.group(1);
            int pt = Integer.parseInt(id);
            if (pt < 96 || pt > 127 || !payloads.contains(id)) continue;
            field(sdp, "^a=rtpmap:" + id + " (.*)$");
            return pt;
        }
        return null;
    }

    private static CodecProfile select(String sdp,List<String> payloads,boolean extended) {
        if (extended) {
            var choices=Pattern.compile("(?im)^a=rtpmap:(\\d{1,3}) opus/48000/2$").matcher(sdp);
            while (choices.find()) {
                String id=choices.group(1);
                int pt=Integer.parseInt(id);
                if (pt<96 || pt>127 || !payloads.contains(id)) continue;
                field(sdp,"^a=rtpmap:"+id+" (.*)$");
                var parameters=Pattern.compile("(?im)^a=fmtp:"+id+" (.*)$").matcher(sdp);
                String selected=parameters.find()?parameters.group(1):null;
                if (selected!=null && parameters.find()) throw new IllegalArgumentException("重复的 Opus 参数");
                try { return CodecProfile.of(Codec.OPUS,pt,selected); }
                catch (IllegalArgumentException invalid) { /* 此格式不可协商，继续选择 */ }
            }
        }
        int pt=payloads.contains("0")?0:payloads.contains("8")?8:-1;
        if (pt<0) throw new IllegalArgumentException("不支持的 WebRTC 编码");
        Codec codec=pt==0?Codec.PCMU:Codec.PCMA;
        if (!field(sdp,"^a=rtpmap:"+pt+" (.*)$").equalsIgnoreCase(codec.name()+"/8000"))
            throw new IllegalArgumentException("无效的 G.711 参数");
        return CodecProfile.of(codec,pt,null);
    }

    public WebRtcOffer {
        candidate=IcePolicy.ipv4(candidate);
    }

    public WebRtcOffer withCandidate(String host) {
        return new WebRtcOffer(mid,fingerprint,format,eventPt,eventRate,certificate,privateKey,host);
    }

    public static WebRtcOffer parse(String sdp, String certificate, String privateKey) {
        return parse(sdp,certificate,privateKey,true);
    }

    public static WebRtcOffer parse(String sdp, String certificate, String privateKey,boolean allowExtended) {
        if (sdp == null || sdp.lines().filter(t -> t.startsWith("m=")).count() != 1) {
            throw new IllegalArgumentException("one audio stream required");
        }
        var payloads = List.of(field(sdp, "^m=audio [1-9][0-9]* UDP/TLS/RTP/SAVPF ([0-9 ]+)$").split(" +"));
        var format=select(sdp,payloads,allowExtended && NativeMedia.extended());
        if (sdp.lines().anyMatch(v -> v.startsWith("a=ptime:") && !v.equals("a=ptime:20"))
                || sdp.lines().noneMatch("a=rtcp-mux"::equals)
                || !field(sdp, "^a=(sendrecv|sendonly|recvonly|inactive)$").equals("sendrecv")
                || !field(sdp, "^a=setup:(.*)$").equals("actpass")) {
            throw new IllegalArgumentException("unsupported WebRTC offer");
        }
        Integer high=format.codec()==Codec.OPUS?events(sdp,payloads,48000):null;
        field(sdp, "^a=ice-ufrag:([a-zA-Z0-9+/]{4,256})$");
        field(sdp, "^a=ice-pwd:([a-zA-Z0-9+/]{22,256})$");
        return new WebRtcOffer(field(sdp, "^a=mid:([A-Za-z0-9_-]{1,24})$"),
                field(sdp, "^a=fingerprint:sha-256 ((?:[0-9a-fA-F]{2}:){31}[0-9a-fA-F]{2})$"),
                format, high==null?events(sdp,payloads,8000):high,high==null?8000:48000,certificate,privateKey,"127.0.0.1");
    }

    @Override public String toString() { return "WebRtcOffer[" + codec() + "]"; }
    public String codec() {return format.codec().name();}
    public int pt(){return format.pt();}

    private String codecs() {
        return pt() + (eventPt == null ? "" : " " + eventPt);
    }

    private String mappings(boolean answer) {
        String map = format.mapping();
        if (!format.parameters(answer).isEmpty()) map+="\r\n"+format.parameters(answer);
        return eventPt == null ? map : map + "\r\na=rtpmap:" + eventPt + " telephone-event/"+eventRate
                + "\r\na=fmtp:" + eventPt + " 0-15";
    }

    // 仅供内部编码协商，网络上只返回含 ICE 和 DTLS 的应答。
    public String codecView() {
        return String.join("\r\n", "v=0", "o=- 1 1 IN IP4 127.0.0.1", "s=-", "c=IN IP4 127.0.0.1",
                "t=0 0", "m=audio 9 RTP/AVP " + codecs(), mappings(false), "a=rtcp-mux", "a=sendrecv", "");
    }

    public String answer(AudioChannel ch) {
        int port = ch.getRtpPort();
        long ssrc = ch.getSsrc() & 0xffff_ffffL;
        String fp = ch.getDtlsFingerprint().replace("SHA-256 ", "sha-256 ");
        if (!fp.matches("sha-256 (?:[0-9a-fA-F]{2}:){31}[0-9a-fA-F]{2}")) {
            throw new IllegalStateException("certificate");
        }
        return String.join("\r\n", "v=0", "o=- " + ssrc + " 1 IN IP4 " + candidate, "s=-", "t=0 0",
                "a=ice-lite", "a=group:BUNDLE " + mid, "a=msid-semantic: WMS gateway",
                "m=audio " + port + " UDP/TLS/RTP/SAVPF " + codecs(), "c=IN IP4 " + candidate, "a=mid:" + mid,
                "a=ice-ufrag:" + ch.getIceUfrag(), "a=ice-pwd:" + ch.getIcePwd(), "a=setup:passive",
                "a=fingerprint:" + fp, "a=rtcp-mux", "a=sendrecv", mappings(true), "a=ptime:20",
                "a=msid:gateway voice", "a=ssrc:" + ssrc + " cname:speech-gateway.local",
                "a=candidate:1 1 UDP 2130706431 " + candidate + " " + port + " typ host", "a=end-of-candidates", "");
    }
}
