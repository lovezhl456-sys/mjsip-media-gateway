package com.remond.speechgateway.sip;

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
 * 仅接受 sendrecv、20ms、PCMU/PT0 或 PCMA/PT8，以及可选的单个动态 telephone-event。
 */
public final class SdpOffer {

    public static final int REQUIRED_PTIME_MILLIS = 20;

    private final String connectionAddress;
    private final int audioPort;
    private final List<Integer> payloadTypes;
    private final List<SdpCodec> codecs;
    private final Integer telephoneEventPayloadType;

    private SdpOffer(
            String connectionAddress,
            int audioPort,
            List<Integer> payloadTypes,
            List<SdpCodec> codecs,
            Integer telephoneEventPayloadType) {
        this.connectionAddress = connectionAddress;
        this.audioPort = audioPort;
        this.payloadTypes = List.copyOf(payloadTypes);
        this.codecs = List.copyOf(codecs);
        this.telephoneEventPayloadType = telephoneEventPayloadType;
    }

    public static SdpOffer parse(byte[] body) throws SdpParseException {
        Objects.requireNonNull(body, "body");
        return parse(new String(body, StandardCharsets.UTF_8));
    }

    public static SdpOffer parse(String sdp) throws SdpParseException {
        return parse(sdp, false);
    }

    // 仅供固定本机 AI 对端的应答。允许显式声明约定的 RTP+1，其他入呼保持原契约。
    static SdpOffer parseLocalAnswer(String sdp) throws SdpParseException {
        return parse(sdp, true);
    }

    private static SdpOffer parse(String sdp, boolean adjacentRtcp) throws SdpParseException {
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

        boolean versionSeen = false;
        boolean haveSeenMedia = false;
        boolean foundAudio = false;
        boolean inSelectedAudio = false;
        String sessionConnection = null;
        String audioConnection = null;
        String sessionDirection = "sendrecv";
        boolean sessionDirectionSet = false;
        String audioDirection = null;
        boolean audioDirectionSet = false;
        boolean ptimeSet = false, rtcpSet = false;
        int audioPort = 0;
        List<Integer> payloadTypes = List.of();
        Set<Integer> audioPayloadSet = new HashSet<>();
        Map<Integer, RtpMap> rtpMaps = new HashMap<>();

        String[] lines = normalized.split("\n", -1);
        for (int lineIndex = 0; lineIndex < lines.length; lineIndex++) {
            String line = lines[lineIndex].trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.length() < 2 || line.charAt(1) != '=') {
                throw new SdpParseException("sdp: malformed line " + (lineIndex + 1));
            }
            char kind = line.charAt(0);
            String value = line.substring(2).trim();
            switch (kind) {
                case 'v' -> {
                    if (haveSeenMedia || versionSeen || !"0".equals(value)) {
                        throw new SdpParseException("sdp: invalid version line");
                    }
                    versionSeen = true;
                }
                case 'm' -> {
                    haveSeenMedia = true;
                    inSelectedAudio = false;
                    String[] fields = splitFields(value);
                    if (fields.length < 4) {
                        throw new SdpParseException("sdp: malformed media line at " + (lineIndex + 1));
                    }
                    if (!fields[0].equalsIgnoreCase("audio")) {
                        continue;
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
                case 'c' -> {
                    if (!haveSeenMedia) {
                        if (sessionConnection != null) {
                            throw new SdpParseException("sdp: duplicate session connection");
                        }
                        sessionConnection = parseIpv4Connection(value);
                    } else if (inSelectedAudio) {
                        if (audioConnection != null) {
                            throw new SdpParseException("sdp: duplicate audio connection");
                        }
                        audioConnection = parseIpv4Connection(value);
                    }
                }
                case 'a' -> {
                    String direction = parseDirection(value);
                    if (!haveSeenMedia && direction != null) {
                        if (sessionDirectionSet) {
                            throw new SdpParseException("sdp: duplicate session direction");
                        }
                        sessionDirection = direction;
                        sessionDirectionSet = true;
                        continue;
                    }
                    if (!inSelectedAudio) {
                        continue;
                    }
                    if (direction != null) {
                        if (audioDirectionSet) {
                            throw new SdpParseException("sdp: duplicate audio direction");
                        }
                        audioDirection = direction;
                        audioDirectionSet = true;
                        continue;
                    }
                    String lower = value.toLowerCase(Locale.ROOT);
                    // 本机 Java 业务进程的 Media Core 还会显式带上地址。只接受同机且相邻的端口。
                    if (adjacentRtcp && !rtcpSet && (lower.equals("rtcp:" + (audioPort + 1))
                            || lower.equals("rtcp:" + (audioPort + 1) + " in ip4 127.0.0.1"))) {
                        rtcpSet = true;
                        continue;
                    }
                    if (lower.equals("rtcp-mux") || lower.startsWith("rtcp:")) {
                        throw new SdpParseException(
                                "sdp: explicit RTCP ports and rtcp-mux are not supported; use RTP+1");
                    } else if (lower.startsWith("ptime:")) {
                        if (ptimeSet) {
                            throw new SdpParseException("sdp: duplicate ptime");
                        }
                        int ptime = parsePositiveInteger(value.substring("ptime:".length()).trim(), "ptime");
                        if (ptime != REQUIRED_PTIME_MILLIS) {
                            throw new SdpParseException("sdp: only ptime=20 is supported");
                        }
                        ptimeSet = true;
                    } else if (lower.startsWith("rtpmap:")) {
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
                }
                default -> {
                    // o=/s=/t= 等会话元数据对首版媒体协商没有影响。
                }
            }
        }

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
        if (!"sendrecv".equals(effectiveDirection)) {
            throw new SdpParseException("sdp: unsupported audio direction " + effectiveDirection);
        }

        List<SdpCodec> codecs = new ArrayList<>(2);
        Integer telephoneEvent = null;
        for (int payload : payloadTypes) {
            RtpMap mapping = rtpMaps.get(payload);
            if (payload == 0) {
                if (mapping != null && !mapping.matches("PCMU", 8_000, 1)) {
                    throw new SdpParseException("sdp: payload type 0 is not PCMU/8000");
                }
                codecs.add(SdpCodec.PCMU);
            } else if (payload == 8) {
                if (mapping != null && !mapping.matches("PCMA", 8_000, 1)) {
                    throw new SdpParseException("sdp: payload type 8 is not PCMA/8000");
                }
                codecs.add(SdpCodec.PCMA);
            } else if (mapping != null && mapping.encoding().equalsIgnoreCase("telephone-event")) {
                if (payload < 96 || !mapping.matches("telephone-event", 8_000, 1)) {
                    throw new SdpParseException("sdp: telephone-event must use a dynamic 8kHz payload type");
                }
                if (telephoneEvent != null) {
                    throw new SdpParseException("sdp: multiple telephone-event payloads are ambiguous");
                }
                telephoneEvent = payload;
            }
        }
        if (codecs.isEmpty()) {
            throw new SdpParseException("sdp: offer has neither PCMU/PT0 nor PCMA/PT8");
        }
        return new SdpOffer(connection, audioPort, payloadTypes, codecs, telephoneEvent);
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
        return REQUIRED_PTIME_MILLIS;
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
