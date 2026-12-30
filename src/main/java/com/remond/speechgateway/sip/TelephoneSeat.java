package com.remond.speechgateway.sip;

import java.io.IOException;
import java.net.InetSocketAddress;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;

/** 可选的单路回环席位。日常 9989 与显式启用的剧本入口共用，既有对话及普通分机不变。 */
@Component
public final class TelephoneSeat {
    public record Admission(int refusal, boolean check) {}
    private enum Permit { CLOSED, DAILY, CHECK }
    private final Path readiness;
    private final String probe;
    private final boolean shared;

    @Autowired
    TelephoneSeat(@Value("${gateway.voice-test.enabled:false}") boolean shared) {
        this(System.getenv("MJSIP_ATD_ADMISSION_FILE"), System.getenv().getOrDefault("MJSIP_ATD_PROBE_CHANNEL",""), shared);
    }
    private final AtomicReference<Object> owner=new AtomicReference<>();

    TelephoneSeat(String file) { this(file,""); }

    TelephoneSeat(String file,String probe) { this(file,probe,false); }

    TelephoneSeat(String file,String probe,boolean shared) {
        this.shared=shared;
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
        if (readiness==null) return reserveUnmanaged(call);
        if (!address.startsWith("127.0.0.1:")) return new Admission(403,false);
        if (permission(channel)==Permit.CLOSED) return new Admission(503,false);
        if (!owner.compareAndSet(null,call)) return new Admission(486,false);
        Permit granted=permission(channel);
        if (granted!=Permit.CLOSED) return new Admission(0,granted==Permit.CHECK || !probe.isEmpty());
        release(call);
        return new Admission(503,false);
    }

    // WS 仅使用服务器实际收到的回环连接。禁止通过 SIP 头冒充受管自检或隔离探针。
    public int admitBrowser(Object call, InetSocketAddress peer) {
        if (!shared || !probe.isEmpty() || peer==null || peer.isUnresolved()
                || !peer.getAddress().isLoopbackAddress()) return 403;
        if (readiness==null) return reserveUnmanaged(call).refusal();
        if (permission("")!=Permit.DAILY) return 503;
        if (!owner.compareAndSet(null,call)) return 486;
        if (permission("")==Permit.DAILY) return 0;
        release(call);
        return 503;
    }

    private Admission reserveUnmanaged(Object call) {
        // 未启用拨测时保留原有非受管并发策略，开启后两个入口只能共用一席。
        if (shared && !owner.compareAndSet(null,call)) return new Admission(486,false);
        return new Admission(0,!probe.isEmpty());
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
    public void releaseAfter(Object call, CompletionStage<Void> released) {
        if (owner.get() == call) released.thenRun(() -> release(call));
    }

    public void release(Object call) { owner.compareAndSet(call,null); }
}
