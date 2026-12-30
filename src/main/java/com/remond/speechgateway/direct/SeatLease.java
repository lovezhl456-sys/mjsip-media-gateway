package com.remond.speechgateway.direct;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** 同机双入口每个坐席有两个位置。首领者要证明两个位置都空，认证后的镜像只占自己的位置。 */
final class SeatLease implements AutoCloseable {
    private final FileChannel channel;

    private SeatLease(FileChannel channel) { this.channel=channel; }

    static SeatLease acquire(Path root,int partner,String seat,boolean mirror) {
        if (partner!=18278 && partner!=18279 || !seat.matches("[0-9]{1,20}")) return null;
        boolean primary=partner==18279;
        Path a=root.resolve("desk-a-"+seat);
        Path b=root.resolve("desk-b-"+seat);
        // 顺序一致。崩溃时内核自动放锁，镜像存活期间后来者仍无法领取该号码。
        try {
            if (mirror) return take(primary ? a : b);
            var first=take(a);
            if (first==null) return null;
            SeatLease second=null;
            try {
                second=take(b);
                return second==null ? null : primary ? first : second;
            } finally {
                if (second==null || !primary) first.close();
                if (second!=null && primary) second.close();
            }
        } catch (IOException | OverlappingFileLockException failure) {
            return null;
        }
    }

    private static SeatLease take(Path file) throws IOException {
        var channel=FileChannel.open(file,StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
        try {
            if (channel.tryLock()!=null) return new SeatLease(channel);
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
        channel.close();
        return null;
    }

    @Override public void close() {
        try { channel.close(); } catch (IOException ignored) { /* 退出时由内核释放。 */ }
    }
}
