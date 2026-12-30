package com.remond.speechgateway.sip;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;

/** 可选的单路回环席位。只约束 9989 的首次 INVITE，不影响已有通话、重传和其他分机。 */
final class TelephoneSeat {
    record Admission(int refusal, boolean check) {}
    private enum Permit { CLOSED, DAILY, CHECK }
    private final Path readiness;
    private final String probe;
    private final AtomicReference<Object> owner=new AtomicReference<>();

    TelephoneSeat(String file) { this(file,""); }

    TelephoneSeat(String file,String probe) {
        if (!probe.isEmpty() && !probe.matches("[0-9a-f]{32}")) throw new IllegalArgumentException("回环探针标识无效");
        this.probe=probe;
        readiness=file==null || file.isBlank() ? null : Path.of(file);
        if (readiness!=null && !readiness.isAbsolute()) throw new IllegalArgumentException("接听许可需为绝对路径");
    }

    boolean permits(String supplied,String address) {
        return probe.isEmpty() || (probe.equals(supplied) && address.startsWith("127.0.0.1:"));
    }

    int claim(Object call,String address,String channel) {
        return admit(call,address,channel).refusal();
    }

    // 自检来源只取自最终准入时已核验的通道。日常 open 时透传的请求头不能改变身份。
    Admission admit(Object call,String address,String channel) {
        if (!permits(channel,address)) return new Admission(403,false);
        if (readiness==null) return new Admission(0,!probe.isEmpty());
        if (!address.startsWith("127.0.0.1:")) return new Admission(403,false);
        if (permission(channel)==Permit.CLOSED) return new Admission(503,false);
        if (!owner.compareAndSet(null,call)) return new Admission(486,false);
        Permit granted=permission(channel);
        if (granted!=Permit.CLOSED) return new Admission(0,granted==Permit.CHECK || !probe.isEmpty());
        release(call);
        return new Admission(503,false);
    }

    private Permit permission(String channel) {
        try {
            if (!Files.isRegularFile(readiness,LinkOption.NOFOLLOW_LINKS)) return Permit.CLOSED;
            long age=System.currentTimeMillis()-Files.getLastModifiedTime(readiness,LinkOption.NOFOLLOW_LINKS).toMillis();
            if (age<0 || age>=8000 || Files.size(readiness)>32) return Permit.CLOSED;
            String required=Files.readString(readiness);
            if ("open".equals(required)) return Permit.DAILY;
            if (required.matches("[0-9a-f]{32}") && required.equals(channel)) return Permit.CHECK;
            return Permit.CLOSED;
        } catch (IOException unavailable) {
            return Permit.CLOSED;
        }
    }

    // 只有媒体和回调资源都已回收时才可复用。业务清理错误由 SessionManager 单独报告。
    void releaseAfter(Object call, CompletionStage<Void> released) {
        if (owner.get() == call) released.thenRun(() -> release(call));
    }

    void release(Object call) { owner.compareAndSet(call,null); }
}
