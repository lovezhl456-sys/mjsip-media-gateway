package com.remond.speechgateway.sip;

import com.remond.speechgateway.domain.Codec;
import com.remond.speechgateway.domain.CodecProfile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;

/**
 * 从 FreeSWITCH SDP 中提取的单路 IPv4 RTP/AVP 协商结果。
 * 基础解析只允许 G.711。启用扩展的入站呼叫额外选择 Opus、G.722、G.729。
 */
public final class SdpOffer {

    public static final int REQUIRED_PTIME_MILLIS = 20;

    private enum Purpose { BASIC, LOCAL_ANSWER, INITIAL, REFRESH }

    private final int packetMs;
    private final String direction;
    private final String connectionAddress;
    private final int audioPort;
    private final List<Integer> payloadTypes;
    private final List<SdpCodec> codecs;
    private final Integer telephoneEventPayloadType;
    private final Integer event48;
    private final Map<SdpCodec,CodecProfile> formats;
    private final boolean extended;

    private SdpOffer(String address, int port, List<Integer> payloadTypes, Negotiation negotiation, String direction) {
        this.packetMs = negotiation.ptime;
        this.direction = direction;
        this.connectionAddress = address;
        this.audioPort = port;
        this.payloadTypes = List.copyOf(payloadTypes);
        this.codecs = List.copyOf(negotiation.formats.keySet());
        this.telephoneEventPayloadType = negotiation.telephoneEvent;
        this.event48 = negotiation.event48;
        this.formats = Map.copyOf(negotiation.formats);
        this.extended = negotiation.extended;
    }

    boolean extended() { return extended; }

    public static SdpOffer parse(byte[] body) throws SdpParseException {
        Objects.requireNonNull(body, "body");
        return parse(new String(body, StandardCharsets.UTF_8));
    }

    public static SdpOffer parse(String sdp) throws SdpParseException {
        return parse(sdp, Purpose.BASIC,false);
    }

    // 仅供固定本机 AI 对端的应答。允许显式声明约定的 RTP+1，其他入呼保持原契约。
    static SdpOffer parseLocalAnswer(String sdp) throws SdpParseException {
        return parse(sdp, Purpose.LOCAL_ANSWER,false);
    }

    static SdpOffer media(byte[] sdp, boolean extended) throws SdpParseException {
        return parse(new String(Objects.requireNonNull(sdp),StandardCharsets.UTF_8),Purpose.INITIAL,extended);
    }

    static SdpOffer refresh(byte[] sdp, boolean extended) throws SdpParseException {
        return parse(new String(Objects.requireNonNull(sdp),StandardCharsets.UTF_8),Purpose.REFRESH,extended);
    }

    String direction() {return direction;}
    CodecProfile retained(Codec codec) {
        return formats.get(SdpCodec.valueOf(codec.name()));
    }

    CodecProfile select(boolean preferWide) {
        var order=preferWide ? List.of(SdpCodec.OPUS,SdpCodec.G722,SdpCodec.PCMU,SdpCodec.PCMA,SdpCodec.G729)
                : List.of(SdpCodec.PCMU,SdpCodec.PCMA,SdpCodec.OPUS,SdpCodec.G722,SdpCodec.G729);
        for (var codec:order) if (formats.containsKey(codec)) return formats.get(codec);
        throw new IllegalArgumentException("没有可用音频编码");
    }

    Integer event(CodecProfile format) {
        return format.codec()==Codec.OPUS && event48!=null ? event48:telephoneEventPayloadType;
    }
    int eventRate(CodecProfile format) {
        return format.codec()==Codec.OPUS && event48!=null ? 48000:8000;
    }
    private static SdpOffer parse(String sdp, Purpose purpose, boolean extended) throws SdpParseException {
        Objects.requireNonNull(sdp, "sdp");
        if (sdp.isBlank()) {
            throw new SdpParseException("sdp: empty offer");
        }
        if (sdp.indexOf(0) >= 0) {
            throw new SdpParseException("sdp: NUL byte in offer");
        }
        String normalized = sdp.replace("\r\n", "\n");
        if (normalized.indexOf('\r') >= 0) {
            throw new SdpParseException("sdp: bare CR in offer");
        }
        return new OfferReader(purpose, extended).read(normalized);
    }

    /** 一个解析器只处理一份 SDP。会话属性与音频段分开保存，视频或其他段不继承音频属性。 */
    private static final class OfferReader {
        private final Purpose purpose;
        private final boolean adjacentRtcp, inbound, extended;
        private boolean versionSeen = false;
        private boolean haveSeenMedia = false;
        private boolean foundAudio = false;
        private boolean inSelectedAudio = false;
        private String sessionConnection = null;
        private String audioConnection = null;
        private String sessionDirection = "sendrecv";
        private boolean sessionDirectionSet = false;
        private String audioDirection = null;
        private boolean audioDirectionSet = false;
        private int ptime=REQUIRED_PTIME_MILLIS;
        private boolean ptimeSet = false, rtcpSet = false, maxptimeSet = false;
        private int audioPort = 0;
        private List<Integer> payloadTypes = List.of();
        private final Set<Integer> audioPayloadSet = new HashSet<>();
        private final Map<Integer, RtpMap> rtpMaps = new HashMap<>();
        private final Map<Integer,String> params=new HashMap<>();

        OfferReader(Purpose purpose, boolean extended) {
            this.purpose = purpose;
            this.extended = extended;
            adjacentRtcp = purpose == Purpose.LOCAL_ANSWER;
            inbound = purpose == Purpose.INITIAL || purpose == Purpose.REFRESH;
        }

        SdpOffer read(String sdp) throws SdpParseException {
            int number = 0;
            for (String line : sdp.split("\n", -1)) readLine(line.trim(), ++number);
            return finish();
        }

        private void readLine(String line, int lineNumber) throws SdpParseException {
            if (line.isEmpty()) return;
            if (line.length() < 2 || line.charAt(1) != '=') {
                throw new SdpParseException("sdp: malformed line " + lineNumber);
            }
            String value = line.substring(2).trim();
            switch (line.charAt(0)) {
                case 'v' -> {
                    if (haveSeenMedia || versionSeen || !"0".equals(value)) {
                        throw new SdpParseException("sdp: invalid version line");
                    }
                    versionSeen = true;
                }
                case 'm' -> media(value, lineNumber);
                case 'c' -> address(value);
                case 'a' -> attribute(value);
                default -> {
                    // o=/s=/t= 属于会话元数据，不改变音频协商。
                }
            }
        }

        private void media(String value, int lineNumber) throws SdpParseException {
            haveSeenMedia = true;
            inSelectedAudio = false;
            String[] fields = splitFields(value);
            if (fields.length < 4) {
                throw new SdpParseException("sdp: malformed media line at " + lineNumber);
            }
            if (!fields[0].equalsIgnoreCase("audio")) {
                return;
            }
            if (foundAudio) {
                throw new SdpParseException("sdp: multiple audio media sections are not supported");
            }
            if (fields[1].contains("/")) {
                throw new SdpParseException("sdp: multiple audio ports are not supported");
            }
            audioPort = parsePort(fields[1]);
            if (!fields[2].equalsIgnoreCase("RTP/AVP")) {
                throw new SdpParseException("sdp: unsupported audio transport " + fields[2]);
            }
            List<Integer> parsedPayloads = new ArrayList<>(fields.length - 3);
            for (int index = 3; index < fields.length; index++) {
                int payload = parsePayloadType(fields[index]);
                if (!audioPayloadSet.add(payload)) {
                    throw new SdpParseException("sdp: duplicate payload type " + payload);
                }
                parsedPayloads.add(payload);
            }
            foundAudio = true;
            inSelectedAudio = true;
            payloadTypes = parsedPayloads;
        }

        private void address(String value) throws SdpParseException {
            if (!haveSeenMedia) {
                if (sessionConnection != null) {
                    throw new SdpParseException("sdp: duplicate session connection");
                }
                sessionConnection = connection(value,purpose);
            } else if (inSelectedAudio) {
                if (audioConnection != null) {
                    throw new SdpParseException("sdp: duplicate audio connection");
                }
                audioConnection = connection(value,purpose);
            }
        }

        private void attribute(String value) throws SdpParseException {
            String direction = parseDirection(value);
            if (!haveSeenMedia && direction != null) {
                if (sessionDirectionSet) {
                    throw new SdpParseException("sdp: duplicate session direction");
                }
                sessionDirection = direction;
                sessionDirectionSet = true;
                return;
            }
            if (!inSelectedAudio) {
                return;
            }
            if (direction != null) {
                if (audioDirectionSet) {
                    throw new SdpParseException("sdp: duplicate audio direction");
                }
                audioDirection = direction;
                audioDirectionSet = true;
                return;
            }
            String lower = value.toLowerCase(Locale.ROOT);
            // 本机 Java 业务进程的 Media Core 还会显式带上地址。只接受同机且相邻的端口。
            if (adjacentRtcp && !rtcpSet && (lower.equals("rtcp:" + (audioPort + 1))
                    || lower.equals("rtcp:" + (audioPort + 1) + " in ip4 127.0.0.1"))) {
                rtcpSet = true;
                return;
            }
            if (lower.equals("rtcp-mux") || lower.startsWith("rtcp:")) {
                throw new SdpParseException(
                        "sdp: explicit RTCP ports and rtcp-mux are not supported; use RTP+1");
            }
            if (lower.startsWith("ptime:")) packetDuration(value);
            else if (inbound && lower.startsWith("maxptime:")) {
                if (maxptimeSet || parsePositiveInteger(value.substring(9).trim(), "maxptime") < 20)
                    throw new SdpParseException("sdp: peer cannot receive 20 ms audio");
                maxptimeSet = true;
            } else if (extended && lower.startsWith("fmtp:")) parameters(value);
            else if (lower.startsWith("rtpmap:")) mapping(value);
        }

        private void packetDuration(String value) throws SdpParseException {
            if (ptimeSet) {
                throw new SdpParseException("sdp: duplicate ptime");
            }
            ptime = parsePositiveInteger(value.substring("ptime:".length()).trim(), "ptime");
            if (ptime != REQUIRED_PTIME_MILLIS && (!inbound || ptime>40 || ptime%10!=0)) {
                throw new SdpParseException("sdp: unsupported audio packet duration");
            }
            ptimeSet = true;
        }

        private void parameters(String value) throws SdpParseException {
            String[] parts=splitFields(value.substring(5).trim());
            if (parts.length>=2) {
                int pt=parsePayloadType(parts[0]);
                String raw=value.substring(5).trim().substring(parts[0].length()).trim();
                if(params.putIfAbsent(pt,raw)!=null)
                    throw new SdpParseException("sdp: duplicate fmtp");
            }
        }

        private void mapping(String value) throws SdpParseException {
            ParsedRtpMap parsed = parseRtpMap(value);
            if (!audioPayloadSet.contains(parsed.payloadType())) {
                throw new SdpParseException(
                        "sdp: rtpmap payload " + parsed.payloadType() + " is absent from audio media");
            }
            if (rtpMaps.putIfAbsent(parsed.payloadType(), parsed.mapping()) != null) {
                throw new SdpParseException(
                        "sdp: duplicate rtpmap for payload type " + parsed.payloadType());
            }
        }

        private SdpOffer finish() throws SdpParseException {
            if (!versionSeen) {
                throw new SdpParseException("sdp: missing v=0");
            }
            if (!foundAudio) {
                throw new SdpParseException("sdp: missing audio media");
            }
            String connection = audioConnection != null ? audioConnection : sessionConnection;
            if (connection == null) {
                throw new SdpParseException("sdp: missing IPv4 connection for audio");
            }
            String effectiveDirection = audioDirectionSet ? audioDirection : sessionDirection;
            if (purpose!=Purpose.REFRESH && !"sendrecv".equals(effectiveDirection)) {
                throw new SdpParseException("sdp: unsupported audio direction " + effectiveDirection);
            }
            var negotiation = new Negotiation(extended, ptime);
            for (int pt : payloadTypes) negotiation.include(pt, rtpMaps.get(pt), params.get(pt));
            if (negotiation.formats.isEmpty()) {
                throw new SdpParseException(extended ? "sdp: no compatible 20 ms audio codec" :
                        "sdp: offer has neither PCMU/PT0 nor PCMA/PT8");
            }
            return new SdpOffer(connection, audioPort, payloadTypes, negotiation, effectiveDirection);
        }
    }

    /** 首选顺序、保留的编码和刷新判断共用这张表，不能保留包长不兼容的格式。 */
    private static final class Negotiation {
        private final boolean extended;
        private final int ptime;
        private final Map<SdpCodec, CodecProfile> formats = new java.util.LinkedHashMap<>();
        private Integer telephoneEvent, event48;

        Negotiation(boolean extended, int ptime) {
            this.extended = extended;
            this.ptime = ptime;
        }

        void include(int payload, RtpMap mapping, String parameters) throws SdpParseException {
            if (payload == 0 || payload == 8) {
                var codec = payload == 0 ? SdpCodec.PCMU : SdpCodec.PCMA;
                if (mapping != null && !mapping.matches(codec.encodingName(), 8000, 1))
                    throw new SdpParseException("sdp: payload type " + payload + " is not " + codec.name() + "/8000");
                addStatic(codec);
                return;
            }
            if (extended && (payload == 9 || payload == 18)) {
                var codec = payload == 9 ? SdpCodec.G722 : SdpCodec.G729;
                if (mapping != null && !mapping.matches(codec.encodingName(), 8000, 1))
                    throw new SdpParseException("sdp: invalid static clock or codec");
                if (ptime == REQUIRED_PTIME_MILLIS) addStatic(codec);
                return;
            }
            if (mapping == null) return;
            if (extended && payload >= 96 && mapping.matches("opus", 48000, 2)) {
                if (ptime == REQUIRED_PTIME_MILLIS) addOpus(payload, parameters);
            } else if (mapping.encoding().equalsIgnoreCase("telephone-event")) {
                telephone(payload, mapping);
            }
        }

        private void addStatic(SdpCodec codec) {
            formats.put(codec, CodecProfile.of(Codec.valueOf(codec.name()), codec.payloadType(), null));
        }

        private void addOpus(int payload, String parameters) {
            try {
                formats.putIfAbsent(SdpCodec.OPUS, CodecProfile.of(Codec.OPUS, payload, parameters));
            } catch (IllegalArgumentException incompatible) {
                // 此条 fmtp 不兼容时继续尝试对端声明的其他格式。
            }
        }

        private void telephone(int payload, RtpMap mapping) throws SdpParseException {
            if (extended && payload >= 96 && mapping.matches("telephone-event", 48000, 1)) {
                if (event48 != null) throw new SdpParseException("sdp: duplicate 48k telephone event");
                event48 = payload;
                return;
            }
            if (payload < 96 || !mapping.matches("telephone-event", 8000, 1))
                throw new SdpParseException("sdp: telephone-event must use a dynamic 8kHz payload type");
            if (telephoneEvent != null)
                throw new SdpParseException("sdp: multiple telephone-event payloads are ambiguous");
            telephoneEvent = payload;
        }
    }

    private static int parsePort(String value) throws SdpParseException {
        int port = parsePositiveInteger(value, "audio port");
        if (port > 65_535) {
            throw new SdpParseException("sdp: invalid audio port " + value);
        }
        return port;
    }

    private static int parsePayloadType(String value) throws SdpParseException {
        int payload = parseNonNegativeInteger(value, "payload type");
        if (payload > 127) {
            throw new SdpParseException("sdp: invalid payload type " + value);
        }
        return payload;
    }

    private static int parsePositiveInteger(String value, String field) throws SdpParseException {
        int number = parseNonNegativeInteger(value, field);
        if (number == 0) {
            throw new SdpParseException("sdp: invalid " + field + " " + value);
        }
        return number;
    }

    private static int parseNonNegativeInteger(String value, String field) throws SdpParseException {
        if (value.isEmpty()) {
            throw new SdpParseException("sdp: empty " + field);
        }
        long number = 0;
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character < '0' || character > '9') {
                throw new SdpParseException("sdp: invalid " + field + " " + value);
            }
            number = number * 10 + character - '0';
            if (number > Integer.MAX_VALUE) {
                throw new SdpParseException("sdp: invalid " + field + " " + value);
            }
        }
        return (int) number;
    }

    private static ParsedRtpMap parseRtpMap(String attribute) throws SdpParseException {
        int colon = attribute.indexOf(':');
        if (colon < 0) {
            throw new SdpParseException("sdp: malformed rtpmap");
        }
        String[] fields = splitFields(attribute.substring(colon + 1).trim());
        if (fields.length != 2) {
            throw new SdpParseException("sdp: malformed rtpmap " + attribute);
        }
        int payload = parsePayloadType(fields[0]);
        String[] encodingParts = fields[1].split("/", -1);
        if (encodingParts.length < 2 || encodingParts.length > 3 || encodingParts[0].isEmpty()) {
            throw new SdpParseException("sdp: malformed rtpmap encoding " + fields[1]);
        }
        int clockRate = parsePositiveInteger(encodingParts[1], "rtpmap clock rate");
        int channels = encodingParts.length == 3
                ? parsePositiveInteger(encodingParts[2], "rtpmap channel count") : 1;
        return new ParsedRtpMap(payload, new RtpMap(encodingParts[0], clockRate, channels));
    }

    // 旧终端用全零地址表示保持。只在已有会话内识别，不交给 UDP 连接。
    private static String connection(String value,Purpose purpose) throws SdpParseException {
        if(purpose==Purpose.REFRESH && "IN IP4 0.0.0.0".equalsIgnoreCase(String.join(" ",splitFields(value))))
            return "0.0.0.0";
        return parseIpv4Connection(value);
    }

    static String parseIpv4Connection(String value) throws SdpParseException {
        String[] fields = splitFields(value);
        if (fields.length != 3 || !fields[0].equalsIgnoreCase("IN") || !fields[1].equalsIgnoreCase("IP4")) {
            throw new SdpParseException("sdp: only IN IP4 connections are supported");
        }
        return canonicalUsableIpv4(fields[2]);
    }

    static String canonicalUsableIpv4(String value) throws SdpParseException {
        if (value.contains("/")) {
            throw new SdpParseException("sdp: multicast/count IPv4 connections are not supported");
        }
        String[] octets = value.split("\\.", -1);
        if (octets.length != 4) {
            throw new SdpParseException("sdp: invalid IPv4 connection " + value);
        }
        int[] parsed = new int[4];
        for (int index = 0; index < octets.length; index++) {
            parsed[index] = parseNonNegativeInteger(octets[index], "IPv4 connection");
            if (parsed[index] > 255) {
                throw new SdpParseException("sdp: invalid IPv4 connection " + value);
            }
        }
        if ((parsed[0] == 0 && parsed[1] == 0 && parsed[2] == 0 && parsed[3] == 0)
                || (parsed[0] >= 224 && parsed[0] <= 239)
                || (parsed[0] == 255 && parsed[1] == 255 && parsed[2] == 255 && parsed[3] == 255)) {
            throw new SdpParseException("sdp: unusable IPv4 connection " + value);
        }
        return parsed[0] + "." + parsed[1] + "." + parsed[2] + "." + parsed[3];
    }

    private static String parseDirection(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "sendrecv", "sendonly", "recvonly", "inactive" -> value.toLowerCase(Locale.ROOT);
            default -> null;
        };
    }

    private static String[] splitFields(String value) {
        String trimmed = value.trim();
        return trimmed.isEmpty() ? new String[0] : trimmed.split("[ \\t]+");
    }

    public String connectionAddress() {
        return connectionAddress;
    }

    /** 与 {@link #connectionAddress()} 等价。 */
    public String connectionIp() {
        return connectionAddress;
    }

    public int audioPort() {
        return audioPort;
    }

    public List<Integer> payloadTypes() {
        return payloadTypes;
    }

    /** 按 offer 中的 payload 顺序返回可用 G.711 编解码。 */
    public List<SdpCodec> codecs() {
        return codecs;
    }

    public SdpCodec preferredCodec() {
        return codecs.get(0);
    }

    public boolean supports(SdpCodec codec) {
        return codecs.contains(Objects.requireNonNull(codec, "codec"));
    }

    public OptionalInt telephoneEventPayloadType() {
        return telephoneEventPayloadType == null
                ? OptionalInt.empty() : OptionalInt.of(telephoneEventPayloadType);
    }

    public int ptimeMillis() {
        return packetMs;
    }

    /** 与 {@link #ptimeMillis()} 等价。 */
    public int ptimeMs() {
        return ptimeMillis();
    }

    private record RtpMap(String encoding, int clockRate, int channels) {
        boolean matches(String wantedEncoding, int wantedClockRate, int wantedChannels) {
            return encoding.equalsIgnoreCase(wantedEncoding)
                    && clockRate == wantedClockRate && channels == wantedChannels;
        }
    }

    private record ParsedRtpMap(int payloadType, RtpMap mapping) {
    }
}
