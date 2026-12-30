package com.remond.speechgateway.diagnostics;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;

/** 受管本机电话的只读入口。来自浏览器的跨站请求和非回环地址都不接受。 */
@RestController
@RequestMapping("/v1/diagnostics")
public final class DiagnosticController {
    private final DiagnosticStore service;
    private final Registry calls=Registry.instance();
    private final Semaphore readers=new Semaphore(3);
    private static final Set<String> LOCAL=Set.of("127.0.0.1","::1","0:0:0:0:0:0:0:1");
    private static final Set<String> CONSOLES=Set.of("http://127.0.0.1:8080","http://localhost:8080");

    private final CheckCapture capture;

    public DiagnosticController(DiagnosticStore service,com.fasterxml.jackson.databind.ObjectMapper json){
        this.service=service;
        this.capture=CheckCapture.managed(json);
    }

    static boolean local(HttpServletRequest req) {
        String origin=req.getHeader("Origin");
        String site=req.getHeader("Sec-Fetch-Site");
        return LOCAL.contains(req.getRemoteAddr()) && "127.0.0.1".equals(req.getServerName())
                && "1".equals(req.getHeader("X-Voice-Console"))
                && (origin==null || CONSOLES.contains(origin)) && (site==null || "same-origin".equals(site));
    }

    private boolean available(HttpServletRequest req){return Registry.allowed() && local(req);}
    private static ResponseEntity<Object> reply(int code,Object body){
        return ResponseEntity.status(code).cacheControl(CacheControl.noStore()).header("X-Content-Type-Options","nosniff").body(body);
    }
    private static ResponseEntity<Object> failure(int code,String reason){return reply(code,Map.of("error",reason));}

    private Map<String,Object> state() {
        var state=new LinkedHashMap<String,Object>();
        state.put("release",Registry.release());
        state.put("at",System.currentTimeMillis());
        state.put("pending",calls.pending());
        state.put("missed",calls.missed());
        state.put("saved",calls.saved());
        state.put("writePending",calls.unavailable());
        var profile=calls.profile();
        state.put("flags",profile==null ? java.util.List.of() : profile.enabled());
        if (profile!=null) state.put("profile",profile);
        return state;
    }

    /** 供管理页核对运行进程，不枚举在途来电、请求或转写。 */
    @GetMapping("/runtime")
    public ResponseEntity<Object> runtime(HttpServletRequest req) {
        if (!available(req)) return failure(404,"not_available");
        var profile=calls.profile();
        if (profile==null) return failure(503,"profile_pending");
        return reply(200,Map.of("release",Registry.release(),"pid",ProcessHandle.current().pid(),
                "profile",profile,"missed",calls.missed(),"writePending",calls.unavailable()));
    }

    @GetMapping("/live")
    public ResponseEntity<Object> live(HttpServletRequest req){
        if (!available(req))return failure(404,"not_available");
        return reply(200,state());
    }

    @GetMapping("/calls")
    public ResponseEntity<Object> history(HttpServletRequest req,
            @RequestParam(name="limit",defaultValue="32") int limit,
            @RequestParam(name="offset",defaultValue="0") int offset) {
        if (!available(req))return failure(404,"not_available");
        if (limit<1 || limit>50 || offset<0 || offset>1_000_000)return failure(400,"page_out_of_range");
        if (!readers.tryAcquire())return failure(429,"reader_busy");
        try {
            var result=state();
            var store=service.repository();
            result.put("total",store.count());
            result.put("offset",offset);
            result.put("calls",store.recent(limit,offset).stream().map(capture::attach).toList());
            return reply(200,result);
        } catch (RuntimeException unavailable) {
            return failure(503,"history_unavailable");
        } finally {readers.release();}
    }

    @GetMapping("/calls/{id}")
    public ResponseEntity<Object> detail(HttpServletRequest req,@PathVariable("id") String id){
        if (!available(req))return failure(404,"not_available");
        if (!readers.tryAcquire())return failure(429,"reader_busy");
        try {
            return calls.find(id).or(()->service.repository().find(id))
                    .map(capture::attach).map(row->reply(200,row)).orElseGet(()->failure(404,"call_not_found"));
        } catch (RuntimeException unavailable) {
            return failure(503,"history_unavailable");
        } finally {readers.release();}
    }
    @GetMapping(value="/recording/{id}.wav",produces="audio/wav")
    public ResponseEntity<byte[]> recording(HttpServletRequest req,@PathVariable("id") String id){
        if (!available(req))return ResponseEntity.notFound().build();
        if (!readers.tryAcquire())return ResponseEntity.status(429).build();
        try {
            var sound=service.repository().find(id).filter(row->"check".equals(row.get("source"))
                    && "closed".equals(row.get("status")) && id.equals(row.get("id")))
                    .flatMap(row->capture.recording(id));
            if (sound.isEmpty())return ResponseEntity.notFound().build();
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .header("X-Content-Type-Options","nosniff").body(sound.get());
        } catch(RuntimeException unavailable){return ResponseEntity.status(503).build();}
        finally {readers.release();}
    }
}
