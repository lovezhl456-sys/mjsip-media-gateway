package com.remond.speechgateway.operations;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.config.BufferPolicy;
import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.config.MediaPolicy;
import com.remond.speechgateway.config.MediaPolicySource;
import com.remond.speechgateway.media.dsp.NativeMedia;
import com.remond.speechgateway.routing.SipRoutingProperties;
import com.remond.speechgateway.support.JsonFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 启动配置与受管覆盖分开保存。单次开腿读一次不可变版本，已建立的桥接两侧互不改写。 */
@Component
public final class BufferPolicies implements MediaPolicySource {
    public record Choice(String route,String transport,String profile,Integer value,MediaPolicy settings) {
        public Choice(String route,String transport,String profile,Integer value) {
            this(route,transport,profile,value,MediaPolicy.INHERIT);
        }
        public Choice {if (settings==null) settings=MediaPolicy.INHERIT;}
    }
    public record Change(long revision,Choice choice) {}
    public record State(long revision,Map<String,Choice> overrides) {
        public State { overrides=Map.copyOf(overrides); }
    }
    public record Effective(String route,String transport,String profile,String source,int requested,int spanMs,
                            int frames,int capacity,int packetMs,int global,long revision,
                            MediaPolicy settings,MediaPolicy effective) implements MediaPolicySource.Selection {}
    private final SipRoutingProperties routes;
    private final int global;
    private final JsonFiles files;
    private final Path file;
    private final boolean webRtc,ws;
    private volatile State state=new State(0,Map.of());

    public BufferPolicies(GatewayProperties properties,SipRoutingProperties routes,ObjectMapper mapper,
            @Value("${gateway.operations.directory:}") String dir,
            @Value("${gateway.direct.enabled:false}") boolean webRtc,
            @Value("${gateway.voice-test.enabled:false}") boolean ws) throws IOException {
        this.routes=routes; this.global=properties.media().jitterBufferMs(); this.webRtc=webRtc; this.ws=ws;
        files=new JsonFiles(mapper);
        file=dir.isBlank()?null:JsonFiles.directory(Path.of(dir)).resolve("buffers.json");
        if (file!=null && Files.exists(file)) {
            var stored=files.read(file,State.class);
            for (var c:stored.overrides().values()) validate(c);
            state=stored;
        }
    }
    private static void validate(Choice c) {
        if (c==null || c.route==null || !c.route.matches("[0-9]{1,20}")
                || c.transport == null || c.profile == null || !Set.of("udp","webrtc","ws").contains(c.transport)
                || !Set.of("inherit","local","lan","wan","custom").contains(c.profile)
                || c.profile.equals("custom")!=(c.value!=null)) throw new IllegalArgumentException("线路或档位无效");
        if ("ws".equals(c.transport)) {
            if (!"inherit".equals(c.settings.pacing()) || !"inherit".equals(c.settings.codecs()))
                throw new IllegalArgumentException("网页拨测沿用固定 G.711 有序传输");
            if (c.value!=null && (c.value<2 || c.value>5)) throw new IllegalArgumentException("起播包数须为 2 至 5");
        } else BufferPolicy.resolve(c.profile,c.value,20,"override");
    }
    public synchronized void save(Change change) throws IOException {
        if (state.revision!=change.revision) throw new IllegalStateException("策略已更新，请刷新后再修改");
        Choice c=change.choice;
        validate(c);
        if (file==null || !routes.routes().containsKey(c.route) || !channels(c.route).contains(c.transport))
            throw new IllegalArgumentException("线路未开放");
        String key=c.transport+"/"+c.route;
        var next=new LinkedHashMap<>(state.overrides);
        if (("wide".equals(c.settings.codecs()) || "auto".equals(c.settings.codecs())) && !NativeMedia.extended())
            throw new IllegalArgumentException("当前制品没有启用扩展编码");
        if (("balanced".equals(c.settings.frontend()) || "monitor".equals(c.settings.frontend()))
                && !NativeMedia.available()) throw new IllegalArgumentException("当前制品没有安装声学扩展");
        if ("inherit".equals(c.profile) && MediaPolicy.INHERIT.equals(c.settings)) next.remove(key);
        else next.put(key,c);
        State snapshot=new State(state.revision+1,next);
        files.write(file,snapshot);
        state=snapshot;
    }
    private List<String> channels(String route) {
        var list=new ArrayList<>(List.of("udp"));
        if (webRtc) list.add("webrtc");
        if (ws && ("9989".equals(route) || "9988".equals(route) && routes.routes().get(route).playbook())) list.add("ws");
        return list;
    }
    public List<Effective> view() {
        var current=state;
        return routes.routes().keySet().stream().sorted().flatMap(r->channels(r).stream()
                .map(c->resolve(current,r,c))).toList();
    }
    public Effective select(String route,String channel) { return resolve(state,route,channel); }
    private Effective resolve(State current,String route,String channel) {
        var base=route==null?null:routes.routes().get(route);
        var selected=current.overrides.get(channel+"/"+route);
        String line=base==null?"":route;
        var settings=selected==null?MediaPolicy.INHERIT:selected.settings;
        var effective=settings.resolve(channel,NativeMedia.available(),NativeMedia.extended());
        if (selected!=null && "inherit".equals(selected.profile)) selected=null;
        if ("ws".equals(channel)) {
            String profile=selected==null?"inherit":selected.profile;
            int n=switch(profile) {
                case "local" -> 2;
                case "wan" -> 4;
                case "custom" -> selected.value;
                default -> 3;
            };
            return new Effective(line,channel,profile,selected==null?"browser":"override",n,(n-1)*20,n,5,20,3,current.revision,settings,effective);
        }
        var policy=selected!=null?BufferPolicy.resolve(selected.profile,selected.value,global,"override"):
                BufferPolicy.resolve(base==null?null:base.bufferProfile(),base==null?null:base.jitterBufferMs(),global,"route");
        return new Effective(line,channel,policy.profile(),policy.source(),policy.requestedMs(),policy.spanMs(),
                policy.frames(),BufferPolicy.CAPACITY,BufferPolicy.PACKET_MS,global,current.revision,settings,effective);
    }
}
