package com.remond.speechgateway.direct;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** 坐席在原端鉴权后才签发备用接听票。本批私有目录不在网站下，文件不包含坐席凭据。 */
final class SeatPass {
    static final long LIFETIME_MS = 12_000;
    private static final String ID = "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}";
    private final Path root;
    private final String group;
    private final String instance;

    SeatPass(Path root, String group, String instance) {
        this.root = root;
        this.group = group;
        this.instance = instance;
    }

    static boolean validId(String id) {
        return id != null && id.length() == 36 && id.matches(ID);
    }

    static boolean validPair(String value) {
        return value != null && value.matches("[a-f0-9]{32}");
    }

    record Reservation(String id, String caller, String pair, String seat) {
        Reservation {
            if (!validId(id) || !caller.matches("probe-[a-f0-9]{32}") || !validPair(pair)
                    || !seat.matches("[0-9]{1,20}")) throw new IllegalArgumentException("Invalid seat reservation");
        }
        String token() { return String.join(" ",id,caller,pair,seat); }
    }

    private Path file(String ticket) throws IOException {
        if (ticket == null || !ticket.startsWith("seat-") || !validId(ticket.substring(5))
                || !Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid pass");
        return root.resolve(ticket);
    }

    String issue(String partner, Reservation reservation, long now) throws IOException {
        if (!validPair(group) || !validPair(instance) || !validPair(partner) || partner.equals(instance))
            throw new IOException("No paired instance");
        String ticket = "seat-" + UUID.randomUUID();
        Files.writeString(file(ticket),String.join(" ",group,partner,instance,Long.toString(now),reservation.token()),
                StandardCharsets.US_ASCII,StandardOpenOption.CREATE_NEW);
        return ticket;
    }

    Reservation redeem(String ticket, String partner, String seat, long now) {
        try {
            Path f = file(ticket);
            if (!Files.isRegularFile(f,LinkOption.NOFOLLOW_LINKS) || Files.size(f)>256) return null;
            String[] line = Files.readString(f,StandardCharsets.US_ASCII).split(" ",-1);
            if (line.length != 8 || !group.equals(line[0]) || !instance.equals(line[1])
                    || !line[2].equals(partner) || instance.equals(partner) || !seat.equals(line[7])) return null;
            long created = Long.parseLong(line[3]);
            if (created > now || created < now-LIFETIME_MS) return null;
            Reservation result = new Reservation(line[4],line[5],line[6],line[7]);
            // 用排他创建决定唯一领取者。二次核对防止落后的读取者在清理完成后重新领取。
            Path claiming=root.resolve("claim-"+ticket);
            Files.createFile(claiming);
            try {
                if (!Files.isRegularFile(f,LinkOption.NOFOLLOW_LINKS)) return null;
                Files.delete(f);
                return result;
            } finally {
                Files.deleteIfExists(claiming);
            }
        } catch (IOException | IllegalArgumentException failed) {
            return null;
        }
    }

    // 签发进程可能在坐席送达 INVITE 前退出。只清理本批、本机、本次保留对应的票。
    void releaseReservation(String id) {
        if (!validId(id) || !Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS)) return;
        try (var candidates = Files.newDirectoryStream(root,"seat-*")) {
            for (var entry : candidates) {
                try {
                    String ticket = entry.getFileName().toString();
                    Path f = file(ticket);
                    if (!Files.isRegularFile(f,LinkOption.NOFOLLOW_LINKS) || Files.size(f)>256) continue;
                    String[] line = Files.readString(f,StandardCharsets.US_ASCII).split(" ",-1);
                    if (line.length == 8 && group.equals(line[0]) && instance.equals(line[1])
                            && id.equals(line[4])) revoke(ticket);
                } catch (IOException ignored) {
                    // 已被并发领取或目录项无效，继续查找其余票据。
                }
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException ignored) {
            // 批次目录已回收时仍应完成业务恢复。
        }
    }

    void revoke(String ticket) {
        if (ticket == null) return;
        try {
            Path f = file(ticket);
            if (Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(f);
        } catch (IOException ignored) {
            // 已经领取或本批退出。接听还需有效的本机保留记录及期限。
        }
    }
}
