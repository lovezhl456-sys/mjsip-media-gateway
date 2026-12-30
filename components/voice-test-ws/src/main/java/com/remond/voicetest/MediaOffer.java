package com.remond.voicetest;

import java.util.List;
import java.util.UUID;

/** 私有子协议只借 SDP 协商编码。音频通道在握手时确定，不解析或连接远端 IP。 */
public record MediaOffer(int payloadType, String description) {
    public static final String PROTOCOL = "voice-test.v1";
    private static final String MEDIA = "m=audio 9 X-VOICE-WS/RTP/AVP ";

    public MediaOffer {
        if (payloadType != 0 && payloadType != 8) throw new IllegalArgumentException("G.711 only");
    }

    public static MediaOffer parse(String sdp) {
        var lines = List.of(sdp.split("\r\n"));
        if (lines.size() < 7 || !lines.getFirst().equals("v=0")
                || !lines.get(1).matches("o=- [0-9]{1,19} [0-9]{1,19} IN IP4 127\\.0\\.0\\.1")
                || !lines.get(2).startsWith("s=") || !lines.get(3).equals("c=IN IP4 127.0.0.1")
                || !lines.get(4).equals("t=0 0") || !lines.get(5).startsWith(MEDIA)
                || !lines.contains("a=ptime:20") || !lines.contains("a=sendrecv")) {
            throw new IllegalArgumentException("WS SDP");
        }
        var types = List.of(lines.get(5).substring(MEDIA.length()).split(" "));
        if (types.isEmpty() || types.size() > 2 || types.stream().distinct().count() != types.size()
                || !List.of("0", "8").containsAll(types)) throw new IllegalArgumentException("payload type");
        for (var line : lines.subList(6, lines.size())) {
            if (line.equals("a=ptime:20") || line.equals("a=sendrecv")) continue;
            if (types.contains("0") && line.equalsIgnoreCase("a=rtpmap:0 PCMU/8000")) continue;
            if (types.contains("8") && line.equalsIgnoreCase("a=rtpmap:8 PCMA/8000")) continue;
            throw new IllegalArgumentException("unexpected SDP attribute");
        }
        return new MediaOffer(types.contains("0") ? 0 : 8, sdp);
    }

    public String answer() {
        long id = UUID.randomUUID().getMostSignificantBits() & Long.MAX_VALUE;
        return "v=0\r\no=- " + id + " 1 IN IP4 127.0.0.1\r\ns=Voice Test\r\nc=IN IP4 127.0.0.1\r\nt=0 0\r\n"
                + MEDIA + payloadType + "\r\na=rtpmap:" + payloadType + (payloadType == 0 ? " PCMU" : " PCMA")
                + "/8000\r\na=ptime:20\r\na=sendrecv\r\n";
    }
}
