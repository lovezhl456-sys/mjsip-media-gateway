package com.remond.speechgateway.diagnostics;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** 一通已准入的 9989 电话。媒体回调只向有界内存写入，不访问数据库、文件或网络。 */
public final class CallJournal {
    private static final CallJournal OFF = new CallJournal();
    private static final int LIMIT = 2048;
    private static final int BUDGET = 740_000;
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{0,55}");
    private static final Pattern ATTRIBUTE = Pattern.compile("[a-zA-Z][a-zA-Z_0-9]{0,47}");
    private static final Pattern LABEL = Pattern.compile("[a-zA-Z][a-zA-Z_0-9.:-]{0,55}");
    private static final Pattern UUID_FORMAT = Pattern.compile("[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}");
    private final String id, source, release, codec;
    private final long started, origin;
    private final List<Map<String,Object>> events;
    private String ledgerId, model="";
    private int dropped, bytes;
    private boolean failed;
    private String status="live";
    private long duration=-1;
    private TurnProfile profile;

    private CallJournal() {
        id=source=release=codec="";
        started=origin=0;
        events=null;
    }

    private CallJournal(boolean check,String codec,long inviteNs,String release) {
        id=UUID.randomUUID().toString();
        source=check ? "check" : "daily";
        this.codec=codec != null && java.util.Set.of("PCMA","PCMU","G722","G729","OPUS").contains(codec) ? codec : "";
        this.release=release;
        long now=System.nanoTime();
        origin=now-inviteNs>=0 && now-inviteNs<60_000_000_000L ? inviteNs : now;
        started=System.currentTimeMillis()-(now-origin)/1_000_000;
        events=new ArrayList<>(128);
    }

    public static CallJournal disabled(){ return OFF; }
    /** 不注册、不落库，供组件级测试使用。 */
    public static CallJournal inMemory(){ return new CallJournal(false,"PCMU",System.nanoTime(),""); }

    static boolean permitted(Map<String,String> env) {
        return "on".equals(env.get("MJSIP_ATD_DIAGNOSTICS"))
                && "java".equals(env.get("MJSIP_ATD_CONTROL"))
                && "mjsip_daily_gpt".equals(env.get("MJSIP_ATD_DB_PROFILE"))
                && "127.0.0.1".equals(env.get("HTTP_BIND_IP"))
                && "127.0.0.1".equals(env.get("SIP_BIND_IP"))
                && "127.0.0.1".equals(env.get("RTP_BIND_IP"))
                && env.getOrDefault("MJSIP_ATD_TEST_PIN","").isBlank();
    }

    public static CallJournal begin(boolean check,String codec,long inviteNs) {
        if (!Registry.allowed()) return OFF;
        CallJournal call=new CallJournal(check,codec,inviteNs,Registry.release());
        return Registry.register(call) ? call : OFF;
    }

    public boolean enabled(){ return events!=null; }
    public String id(){ return id; }
    long startedAt(){return started;}
    public synchronized void policy(TurnProfile value){
        if (!enabled() || complete() || profile!=null || value==null) return;
        profile=value;
        if (!release.isEmpty()) Registry.instance().profile(value);
    }
    public synchronized void ledger(String value){
        if (enabled() && value!=null && ledgerId==null && UUID_FORMAT.matcher(value).matches()) ledgerId=value;
    }
    public synchronized void model(String value){
        if (enabled() && value!=null && LABEL.matcher(value).matches()) model=value;
    }

    private long elapsed(){ return Math.max(0,(System.nanoTime()-origin)/1_000_000); }

    public void event(String kind,long turn,long position,String text,Map<String,?> data) {
        if (!enabled() || kind==null || !NAME.matcher(kind).matches()) return;
        synchronized(this) {
            if (duration>=0) return;
            if ("failed".equals(kind)) failed=true;
            boolean vital=switch(kind){
                case "failed","empty","silent","commit","sentence_sent","first_content","first_sent","close",
                     "queue_cleared","floor_taken","sip_end","media_summary","audio_quality","acoustic_quality" -> true;
                default -> false;
            };
            // 临近上限保留终态和正文；明确提示证据截断，不在关键路径做 JSON 序列化。
            if (events.size()>=(vital?LIMIT-1:LIMIT-128) || bytes>=(vital?BUDGET:BUDGET-64_000)) { dropped++;return; }
            Map<String,Object> point=new LinkedHashMap<>();
            long now=elapsed();
            point.put("at",now);
            point.put("kind",kind);
            point.put("turn",Math.max(0,turn));
            if (position>=0) point.put("position",position);
            if (text!=null && !text.isBlank() && ("commit".equals(kind) || "sentence_sent".equals(kind))) {
                String excerpt=DiagnosticText.excerpt(text);
                point.put("text",excerpt);
                bytes+=excerpt.length()*6;
            }
            if (data!=null && !data.isEmpty()) {
                Map<String,Object> safe=new LinkedHashMap<>();
                // 媒体终态包含接收、编解码、对端报告和样本计数。其余事件保留既有上限。
                int maxFields = switch(kind) {
                    case "audio_quality" -> 112;
                    case "acoustic_quality" -> 80;
                    default -> 32;
                };
                for (var field:data.entrySet()) {
                    String k=field.getKey();
                    if (k==null || !ATTRIBUTE.matcher(k).matches() || safe.size()>=maxFields) continue;
                    Object value=field.getValue();
                    if (value instanceof Number n && Double.isFinite(n.doubleValue()) || value instanceof Boolean
                            || value instanceof String s && LABEL.matcher(s).matches() && DiagnosticText.label(k)) {
                        safe.put(k,value);
                        bytes+=k.length()+72;
                    }
                }
                if ("last_voice".equals(kind) && safe.get("lagMs") instanceof Number lag && lag.longValue()>=0) {
                    safe.put("speechEndAt",Math.max(0,now-lag.longValue()));
                }
                if (!safe.isEmpty()) point.put("data",Map.copyOf(safe));
            }
            bytes+=152;
            events.add(Map.copyOf(point));
        }
    }

    public synchronized void finish(String result){
        if (!enabled() || duration>=0) return;
        status=failed || "failed".equals(result) ? "failed" : "closed";
        duration=elapsed();
        events.add(Map.of("at",duration,"kind","close","turn",0L));
    }
    synchronized boolean complete(){ return duration>=0; }

    public synchronized Map<String,Object> snapshot(){
        if (!enabled()) return Map.of();
        return Map.ofEntries(Map.entry("id",id),Map.entry("ledgerId",ledgerId==null?id:ledgerId),
                Map.entry("source",source),Map.entry("startedAt",started),Map.entry("status",status),
                Map.entry("durationMs",duration<0?elapsed():duration),Map.entry("codec",codec),
                Map.entry("model",model),Map.entry("release",release),Map.entry("dropped",dropped),
                Map.entry("events",List.copyOf(events)),Map.entry("features",profile==null?List.of():profile.features()),
                Map.entry("policy",profile==null?"":profile.policy()));
    }
}
