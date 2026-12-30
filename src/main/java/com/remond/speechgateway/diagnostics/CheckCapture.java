package com.remond.speechgateway.diagnostics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** 只关联受管自检发布的双轨证据。文件缺失、无正文归属或校验失败都不能改变电话状态。 */
final class CheckCapture {
    private static final Pattern ID=Pattern.compile("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    private static final int MAX_MS=35_000;
    private final ObjectMapper json;
    private final Path folder;

    static CheckCapture managed(ObjectMapper json) {
        return new CheckCapture(json,Path.of(System.getProperty("user.home"),"Library","Application Support",
                "ModelGateway","telephone","diagnostic-checks"));
    }

    CheckCapture(ObjectMapper json,Path folder){this.json=json;this.folder=folder;}

    private static boolean valid(Path path,long max) throws IOException {
        return Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) && Files.size(path)<=max;
    }
    private Optional<JsonNode> metadata(String id) throws IOException {
        if (!ID.matcher(id).matches() || !Files.isDirectory(folder,LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
        Path path=folder.resolve(id+".json");
        if (!valid(path,18_000)) return Optional.empty();
        JsonNode node=json.readTree(Files.readAllBytes(path));
        if (node==null || !id.equals(node.path("id").asText()) ||
                !node.path("audioSha256").asText().matches("[0-9a-f]{64}"))return Optional.empty();
        for (String key:List.of("startAt","endAt","receivedAt","receivedEndAt","durationMs","rtpPackets","rtpGap")){
            JsonNode value=node.path(key);
            if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue()<0 || value.intValue()>MAX_MS)
                return Optional.empty();
        }
        int duration=node.path("durationMs").intValue();
        if (node.path("startAt").intValue()>=node.path("endAt").intValue() || node.path("endAt").intValue()>duration
                || node.path("receivedAt").intValue()>=node.path("receivedEndAt").intValue()
                || node.path("receivedEndAt").intValue()>duration || node.path("rtpPackets").intValue()==0)
            return Optional.empty();
        Path wav=folder.resolve(id+".wav");
        return valid(wav,MAX_MS*32+44) && Files.size(wav)==duration*32L+44 ? Optional.of(node):Optional.empty();
    }

    Map<String,Object> attach(Map<String,Object> row) {
        if (!"check".equals(row.get("source")) || !"closed".equals(row.get("status"))
                || !(row.get("id") instanceof String id))return row;
        try {
            JsonNode meta=metadata(id).orElse(null);
            if (meta==null)return row;
            var capture=new LinkedHashMap<String,Object>();
            for(String key:List.of("startAt","endAt","receivedAt","receivedEndAt","durationMs","rtpPackets","rtpGap"))
                capture.put(key,meta.path(key).intValue());
            capture.put("heardText",DiagnosticText.excerpt(meta.path("heardText").asText("")));
            int voice=meta.path("receivedAt").intValue();
            // 收端首个有声包可能属于承接语或故障提示。只有第一段发送类型唯一时才归属。
            if (row.get("events") instanceof List<?> events) {
                for (var item:events) {
                    if (!(item instanceof Map<?,?> e) || !(e.get("at") instanceof Number at)
                            || !(e.get("kind") instanceof String kind))continue;
                    if ("notice".equals(kind)||kind.startsWith("notice_")||"failed".equals(kind))break;
                    if (!"ack_sent".equals(kind) && !"first_sent".equals(kind))continue;
                    if (voice>=at.longValue()-20 && voice<=at.longValue()+1500)
                        capture.put("first_sent".equals(kind)?"replyAt":"ackAt",voice);
                    break;
                }
            }
            var result=new LinkedHashMap<>(row);
            result.put("capture",capture);
            result.put("audio","api/recording/"+id+".wav");
            result.put("audioSha256",meta.path("audioSha256").asText());
            return result;
        } catch(IOException|RuntimeException missing){return row;}
    }

    Optional<byte[]> recording(String id) {
        try {
            JsonNode meta=metadata(id).orElse(null);
            if (meta==null)return Optional.empty();
            byte[] bytes=Files.readAllBytes(folder.resolve(id+".wav"));
            String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            return digest.equals(meta.path("audioSha256").asText()) ? Optional.of(bytes):Optional.empty();
        } catch(IOException|RuntimeException|NoSuchAlgorithmException ignored){return Optional.empty();}
    }
}
