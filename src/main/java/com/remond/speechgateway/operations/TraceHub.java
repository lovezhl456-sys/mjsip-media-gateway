package com.remond.speechgateway.operations;

import com.remond.speechgateway.diagnostics.signal.CallTrace;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.support.JsonFiles;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.mjsip.sip.message.SipMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 按来电关联多条腿。原始标识只在有时限的进程内索引中存在，快照永不持有 SIP 对象。 */
@Component
public final class TraceHub implements CallTrace {
    public static final TraceHub OFF = new TraceHub();
    private static final int HISTORY = 80, LIMIT = 256;
    private static final Set<String> METHODS = Set.of("INVITE","CANCEL","ACK","BYE","INFO","REFER","NOTIFY","UPDATE","PRACK");
    private final String instance = UUID.randomUUID().toString();
    private final Map<String,Leg> index = new HashMap<>();
    private final Map<String,Root> roots = new LinkedHashMap<>();
    private final Map<String,Trace> history = new LinkedHashMap<>();
    private final AtomicLong missed = new AtomicLong();
    private final JsonFiles files;
    private final Path archive;
    private final java.util.concurrent.ScheduledExecutorService writer;
    private volatile boolean writeError;
    private boolean damaged;
    private boolean dirty;

    public record Event(long seq, long ms, String leg, String kind, String state, String ref,
                        Map<String,Object> fields, int repeat, long lastMs) {}
    public record Branch(String leg, String attempt, String transport, boolean live, String journal) {}
    public record Head(String id, String instance, long started, List<Branch> legs, long count, long lost, String state) {}
    public record Trace(Head head, List<Event> events) {}
    public record Archive(List<Trace> calls) {}

    private TraceHub() { files = null; archive = null; writer = null; }

    @org.springframework.beans.factory.annotation.Autowired
    public TraceHub(@Value("${gateway.operations.directory:}") String directory, ObjectMapper mapper) throws IOException {
        files = new JsonFiles(mapper);
        if (directory.isBlank()) { archive = null; writer = null; return; }
        archive = JsonFiles.directory(Path.of(directory)).resolve("signals.json");
        if (Files.exists(archive)) {
            try {
                for (var t:files.read(archive,Archive.class).calls()) history.put(t.head.id,t);
            } catch (IOException | RuntimeException invalid) {
                // 不覆盖损坏的原件。仍可查本次进程内信令，不影响来电接通。
                damaged=writeError=true;
                history.clear();
            }
        }
        writer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("call-archive").factory());
        writer.scheduleWithFixedDelay(this::flush,1,1,TimeUnit.SECONDS);
    }

    public boolean enabled() { return archive != null; }
    public Map<String,Object> health() { return Map.of("missed",missed.get(),"writeError",writeError,"instance",instance); }

    private final class Root {
        final long start = System.nanoTime(), started = System.currentTimeMillis();
        final String id = UUID.randomUUID().toString();
        final List<Leg> legs = new ArrayList<>();
        final ArrayDeque<Event> events = new ArrayDeque<>();
        long seq, lost, last = start;
        String state = "invite";

        synchronized void add(Leg leg,String kind,String action,String ref,Map<String,Object> data) {
            last = System.nanoTime();
            long ms = (last-start)/1_000_000;
            Event prev = events.peekLast();
            if ("sip".equals(kind) && prev != null && prev.kind.equals(kind) && prev.leg.equals(leg.name)
                    && prev.state.equals(action) && prev.fields.equals(data)) {
                events.removeLast();
                events.add(new Event(prev.seq,prev.ms,leg.name,kind,action,ref,data,prev.repeat+1,ms));
                return;
            }
            if (!"sip".equals(kind) && !"buffer".equals(kind)) state = action;
            if ("sip".equals(kind) && "INVITE".equals(action) && (int)data.get("code")>=300 && !leg.attached)
                state="sip_"+data.get("code");
            if (events.size() >= LIMIT) { events.removeFirst(); lost++; }
            events.add(new Event(++seq,ms,leg.name,kind,action,ref,data,1,ms));
        }
        synchronized Head head() {
            return new Head(id,instance,started,legs.stream().map(l ->
                    new Branch(l.name,l.attempt,l.transport,l.live,l.journal)).toList(),seq,lost,state);
        }
        synchronized Trace snapshot() { return new Trace(head(),List.copyOf(events)); }
        synchronized boolean expired(boolean force) {
            return force || (legs.stream().noneMatch(l -> l.live) &&
                    System.nanoTime()-last > TimeUnit.SECONDS.toNanos(legs.getFirst().attached ? 3 : 35));
        }
    }

    public static final class Leg implements CallTrace.Leg {
        @Override public boolean enabled() { return root != null; }
        public static final Leg OFF = new Leg(null,null,"","","");
        private final TraceHub hub;
        private final Root root;
        private final String name, attempt;
        private final Map<String,Integer> aliases = new HashMap<>();
        private volatile String journal = "", transport, session = "";
        private volatile boolean attached, live, protectedCall;
        public void protect() { if (hub!=null) protectedCall=true; }
        public boolean protectedCall() { return protectedCall; }
        private Leg(TraceHub hub,Root root,String name,String attempt,String transport) {
            this.hub=hub; this.root=root; this.name=name; this.attempt=attempt; this.transport=transport;
        }
        public String rootId() { return root == null ? "" : root.id; }
        public String name() { return name; }
        String session() { return session; }
        public Leg attempt(String id) {
            if (hub==null) return OFF;
            synchronized (root) {
                if (root.legs.size() >= 64) { root.lost++; return OFF; }
                var leg = new Leg(hub,root,"B"+root.legs.size(),id,"pending");
                root.legs.add(leg);
                leg.event("transfer","queued",id,Map.of());
                return leg;
            }
        }
        public void bind(String call,String channel) {
            if (hub==null) return;
            synchronized (hub) {
                transport = channel;
                hub.index.putIfAbsent(call,this);
            }
        }
        public void event(String kind,String state,String ref,Map<String,Object> fields) {
            if (root!=null) root.add(this,kind,state,ref,Map.copyOf(fields));
        }
        public void release(boolean ok) {
            if (root==null) return;
            event("session",ok?"released":"release_failed",attempt,Map.of());
            live=false; session="";
        }
        private int alias(String value) {
            if (value==null || value.isBlank()) return 0;
            if (aliases.size()>=128 && !aliases.containsKey(value)) return -1;
            return aliases.computeIfAbsent(value,x -> aliases.size()+1);
        }
        public void text(String direction,String raw) {
            if (hub==null) return;
            try { signal(direction,new SipMessage(raw)); } catch (RuntimeException invalid) { hub.missed.incrementAndGet(); }
        }
        public synchronized void signal(String direction,SipMessage msg) {
            if (root==null) return;
            try {
                var cseq=msg.getCSeqHeader();
                String method=cseq.getMethod();
                if (!METHODS.contains(method)) return;
                event("sip",method,attempt,Map.of("direction",direction,"cseq",cseq.getSequenceNumber(),
                        "code",msg.isResponse()?msg.getStatusLine().getCode():0,
                        "branch",alias(msg.getViaHeader().getBranch()),"from",alias(msg.getFromHeader().getTag()),
                        "to",alias(msg.getToHeader().getTag())));
            } catch (RuntimeException invalid) { hub.missed.incrementAndGet(); }
        }
    }

    private synchronized Leg ensure(String key,String transport) {
        Leg found=index.get(key);
        if (found!=null && (!found.attached || found.live)) return found;
        if (roots.size() >= 192) { missed.incrementAndGet(); return Leg.OFF; }
        var root=new Root();
        var leg=new Leg(this,root,"A","",transport);
        root.legs.add(leg);
        roots.put(root.id,root);
        index.put(key,leg);
        return leg;
    }
    public synchronized Leg incoming(String key) { return index.getOrDefault(key,Leg.OFF); }

    public synchronized Leg attach(String key,String journal,String transport,String session) {
        if (!enabled() || key==null) return Leg.OFF;
        var leg=ensure(key,transport);
        if (leg==Leg.OFF) return leg;
        leg.attached=leg.live=true;
        leg.session=session;
        if (journal!=null) leg.journal=journal;
        leg.event("session","opening",leg.attempt,Map.of());
        return leg;
    }
    public void text(String transport,String direction,String raw) {
        if (!enabled() || raw.startsWith("{")) return;
        try { signal(transport,direction,new SipMessage(raw)); } catch (RuntimeException invalid) { missed.incrementAndGet(); }
    }
    public void signal(String transport,String direction,SipMessage msg) {
        if (!enabled()) return;
        try {
            String key=msg.getCallIdHeader().getCallId();
            Leg leg;
            synchronized (this) {
                leg = "INVITE".equals(msg.getCSeqHeader().getMethod()) && !msg.isResponse()
                        ? ensure(key,transport) : index.get(key);
            }
            if (leg!=null) leg.signal(direction,msg);
        } catch (RuntimeException invalid) { missed.incrementAndGet(); }
    }
    public synchronized List<Head> heads() {
        var result=new ArrayList<Head>();
        history.values().forEach(t -> result.add(t.head));
        roots.values().forEach(r -> result.add(r.head()));
        return result.reversed();
    }
    public synchronized Trace trace(String id) {
        return roots.containsKey(id)?roots.get(id).snapshot():history.get(id);
    }
    synchronized List<Leg> active() {
        return index.values().stream().filter(l -> l.live && !l.session.isEmpty()).distinct().toList();
    }

    private void flush() { flush(false); }
    private void flush(boolean force) {
        Archive snapshot;
        synchronized (this) {
            var iter=roots.values().iterator();
            while (iter.hasNext()) {
                Root r=iter.next();
                if (!r.expired(force)) continue;
                index.values().removeIf(l -> l.root==r);
                history.put(r.id,r.snapshot());
                iter.remove(); dirty=true;
            }
            while (history.size()>HISTORY) history.remove(history.keySet().iterator().next());
            if (!dirty || damaged) return;
            snapshot=new Archive(List.copyOf(history.values()));
        }
        try { files.write(archive,snapshot); dirty=false; writeError=false; }
        catch (IOException | RuntimeException failure) { writeError=true; }
    }
    @PreDestroy public void close() {
        if (writer==null) return;
        writer.shutdown();
        try { writer.awaitTermination(3,TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        flush(true);
    }
}
