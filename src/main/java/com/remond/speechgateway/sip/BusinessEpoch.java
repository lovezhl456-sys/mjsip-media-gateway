package com.remond.speechgateway.sip;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** 本机独立 9989 的代次只约束旧内线寿命。旧会话永远不能在新实例上重拨。 */
final class BusinessEpoch {
    private final Path marker;
    private final long initial;
    private boolean lost;
    private long checked;

    BusinessEpoch(Path marker) {
        this.marker=marker;
        initial=read();
    }

    long initial() { return initial; }

    // 仅由信令线程和会话巡检调用。已失效的内线不可因文件恢复而再次可用。
    synchronized boolean lost() {
        if (lost) return true;
        long now=System.nanoTime();
        if (checked==0 || now-checked>=50_000_000L) {
            checked=now;
            lost=initial==0 || initial!=read();
        }
        return lost;
    }

    private long read() {
        try {
            if (!Files.isRegularFile(marker,LinkOption.NOFOLLOW_LINKS) || Files.size(marker)>4) return 0;
            int epoch=Integer.parseInt(Files.readString(marker).strip());
            return epoch>0 && epoch<=4 ? epoch : 0;
        } catch (IOException | NumberFormatException | SecurityException unavailable) {
            return 0;
        }
    }
}
