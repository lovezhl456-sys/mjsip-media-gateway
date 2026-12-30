package com.remond.speechgateway.diagnostics;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** 不向业务线程施加背压。写库失败时只保留有限的待写通话，并在管理界面标明不可用。 */
final class Registry {
    private static final Registry INSTANCE=new Registry(32);
    private static final boolean ENABLED=CallJournal.permitted(System.getenv());
    private static final String VERSION=System.getenv().getOrDefault("MJSIP_DIAGNOSTIC_RELEASE","");
    private final ConcurrentHashMap<String,CallJournal> calls=new ConcurrentHashMap<>();
    private final AtomicLong missed=new AtomicLong();
    private final AtomicLong saved=new AtomicLong();
    private final int limit;
    private volatile boolean unavailable;
    private volatile TurnProfile profile;

    void profile(TurnProfile value){profile=value;}
    TurnProfile profile(){return profile;}

    Registry(int limit){this.limit=limit;}
    static boolean allowed(){return ENABLED;}
    static String release(){return VERSION.matches("[a-f0-9]{20}")?VERSION:"";}
    static Registry instance(){return INSTANCE;}
    static boolean register(CallJournal call){return INSTANCE.offer(call);}

    synchronized boolean offer(CallJournal call) {
        if (calls.size()>=limit) {
            // 先回收最老的已完结通话，避免缓存满后所有新通话都失去追踪。
            var previous=calls.values().stream().filter(CallJournal::complete)
                    .min(Comparator.comparingLong(CallJournal::startedAt));
            missed.incrementAndGet();
            if (previous.isEmpty()) return false;
            calls.remove(previous.get().id(),previous.get());
        }
        calls.put(call.id(),call);
        return true;
    }

    void flush(Consumer<Map<String,Object>> writer) {
        for (CallJournal call : calls.values()) {
            if (!call.complete()) continue;
            try {
                writer.accept(call.snapshot());
                calls.remove(call.id(),call);
                saved.incrementAndGet();
                unavailable=false;
            } catch (RuntimeException unavailableStore) {
                unavailable=true;
                return;
            }
        }
    }

    Optional<Map<String,Object>> find(String id) {return Optional.ofNullable(calls.get(id)).map(CallJournal::snapshot);}
    List<Map<String,Object>> pending() {
        return calls.values().stream().sorted(Comparator.comparingLong(CallJournal::startedAt).reversed())
                .map(CallJournal::snapshot).toList();
    }
    long saved(){return saved.get();}
    long missed(){return missed.get();}
    boolean unavailable(){return unavailable;}
}
