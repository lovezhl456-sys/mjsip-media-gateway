package com.remond.speechgateway.operations;

import com.remond.speechgateway.direct.CallControl;
import com.remond.speechgateway.operations.ControlAction.*;
import com.remond.speechgateway.service.GatewaySession.Direction;
import com.remond.speechgateway.service.GatewaySession.PlayChange;
import com.remond.speechgateway.service.GatewaySession.PlayMode;
import com.remond.speechgateway.service.ControlFailure;
import com.remond.speechgateway.service.GatewaySession;
import com.remond.speechgateway.service.SessionManager;
import jakarta.annotation.PreDestroy;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** 只控制本进程已应答的腿。跨腿变更与直连坐席分配共用互斥区，不在媒体回调中拨号或等待。 */
@Component
public final class CallDesk {
    public record Target(String callId,String leg,@com.fasterxml.jackson.annotation.JsonProperty(required=true) long expectedRevision,long generation) {}
    public record Command(String commandId,String action,Target target,Long expiresAt,String clip,String mode,
                          String playId,String direction,Boolean muted,String attemptId,Target peer,
                          String bridgeId,String scope) {
        private static String required(String value) {
            if (value == null || value.isBlank()) throw new IllegalArgumentException("缺少控制参数");
            return value;
        }

        ControlAction decode() {
            return switch (required(action)) {
                case "hold" -> Simple.HOLD;
                case "resumeCall" -> Simple.RESUME;
                case "requestTransfer" -> Simple.TRANSFER;
                case "cancelTransfer" -> new CancelTransfer(required(attemptId));
                case "play" -> {
                    if (!"output".equals(direction)) throw new IllegalArgumentException("请选择播放方向");
                    yield new Play(required(clip), switch (required(mode)) {
                        case "replace" -> PlayMode.REPLACE;
                        case "ifIdle" -> PlayMode.IF_IDLE;
                        case "enqueue" -> PlayMode.ENQUEUE;
                        default -> throw new IllegalArgumentException("请选择播放替换方式");
                    });
                }
                case "stop" -> new ChangePlay(required(playId), PlayChange.STOP);
                case "pausePlayback" -> new ChangePlay(required(playId), PlayChange.PAUSE);
                case "resumePlayback" -> new ChangePlay(required(playId), PlayChange.RESUME);
                case "setMute" -> {
                    if (muted == null) throw new IllegalArgumentException("必须指定静音开关");
                    yield new Mute(switch (required(direction)) {
                        case "input" -> Direction.INPUT;
                        case "output" -> Direction.OUTPUT;
                        default -> throw new IllegalArgumentException("必须指定静音方向");
                    }, muted);
                }
                case "bridge" -> {
                    if (!"resumeBoth".equals(scope) || peer == null)
                        throw new IllegalArgumentException("必须约定对端和解桥去向");
                    yield Simple.BRIDGE;
                }
                case "unbridge" -> {
                    if ("releaseSeat".equals(scope)) yield new ReleaseSeat(required(bridgeId));
                    if (!"resumeBoth".equals(scope) || peer == null)
                        throw new IllegalArgumentException("必须约定对端和解桥去向");
                    yield new ResumeBoth(required(bridgeId));
                }
                case "hangup" -> new Hangup(switch (required(scope)) {
                    case "leg" -> Scope.LEG;
                    case "all" -> Scope.ALL;
                    default -> throw new IllegalArgumentException("必须指定挂机范围");
                });
                default -> throw new IllegalArgumentException("未知控制命令");
            };
        }
    }
    public record Result(String commandId,String state,String ref,String error) {}
    public record Line(String callId,String leg,String attemptId,GatewaySession.Controls controls,Map<String,Long> audio,
                       Map<String,Long> acoustic,long audioAt,long acousticAt,String audioStatus,String acousticStatus) {}
    private record Entry(Command command,Result result) {}
    private record Pair(String link, GatewaySession a, GatewaySession b) {
        boolean has(GatewaySession s) { return a==s || b==s; }
    }

    private final SessionManager sessions;
    private final CallControl seats;
    private final TraceHub trace;
    private final PromptLibrary prompts;
    private final Object mutex;
    private final LineSampling sampling = new LineSampling();
    private final Map<String,Entry> results=new LinkedHashMap<>();
    private final Map<String,Pair> pairs=new HashMap<>();
    private final Set<GatewaySession> playing=new HashSet<>();
    private final java.util.concurrent.ScheduledExecutorService driver=
            Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("control-audio").factory());
    private boolean scheduled;

    public CallDesk(SessionManager sessions,Optional<CallControl> seats,TraceHub trace,PromptLibrary prompts) {
        this.sessions=sessions; this.seats=seats.orElse(null); this.trace=trace; this.prompts=prompts;
        this.mutex=seats.isPresent()?this.seats:this;
    }
    public boolean available() { return seats!=null && seats.available(); }
    public List<Line> lines() {
        var live = trace.active().stream().flatMap(leg -> current(leg).stream()).toList();
        return sampling.read(live).stream()
                .filter(row -> row.session().operable() && sessions.find(row.session().id()).orElse(null) == row.session())
                .map(this::line).toList();
    }

    private Optional<GatewaySession> current(TraceHub.Leg leg) {
        return sessions.find(leg.session()).filter(s -> s.trace() == leg && s.operable());
    }

    private Line line(LineSampling.Sample row) {
        var s = row.session();
        var audio = row.audio().read();
        var acoustic = row.acoustic().read();
        return new Line(s.trace().rootId(), s.trace().name(), seats == null ? "" : seats.attempt(s),
                s.controls(audio.received()), audio.values(), acoustic.values(), audio.at(), acoustic.at(),
                audio.status(), acoustic.status());
    }

    private GatewaySession require(Target t) {
        if (t == null || t.callId == null || t.callId.isBlank() || t.leg == null || t.leg.isBlank()
                || t.expectedRevision < 0 || t.generation <= 0) throw new IllegalArgumentException("请核对通话腿");
        var session=trace.active().stream().filter(l -> l.rootId().equals(t.callId) && l.name().equals(t.leg))
                .flatMap(leg -> current(leg).stream())
                .findFirst().orElseThrow(()->new IllegalStateException("通话已结束或不允许控制"));
        session.check(t.expectedRevision,t.generation);
        return session;
    }

    public Result execute(Command cmd) {
        if (cmd==null || cmd.commandId==null || !cmd.commandId.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                || cmd.target==null || cmd.action==null || cmd.expiresAt==null)
            throw new IllegalArgumentException("控制参数不完整");
        synchronized (mutex) {
            var old=results.get(cmd.commandId);
            if (old!=null) {
                if (!cmd.equals(old.command)) throw new IllegalStateException("命令编号已使用");
                return old.result;
            }
            Result result;
            GatewaySession session=null;
            ControlFailure controlError = null;
            try {
                long left=cmd.expiresAt-System.currentTimeMillis();
                if (left<=0 || left>30000) throw new IllegalStateException("命令已超时或时限不合法");
                var action = cmd.decode();
                session=require(cmd.target);
                result=apply(session,cmd,action);
            } catch (ControlFailure failure) {
                controlError = failure;
                String message = failure.restored() ? "控制失败，已恢复通话，请刷新状态"
                        : failure.ending() ? "控制失败，通话正在结束" : "控制失败，请刷新通话状态";
                result = new Result(cmd.commandId, "failed", "", message);
            } catch (IllegalArgumentException invalid) {
                result = new Result(cmd.commandId, "invalid", "", "请核对动作、目标和参数");
            } catch (IllegalStateException failure) {
                String message=failure.getMessage();
                result=new Result(cmd.commandId,"rejected","",
                        message!=null && message.matches("[\\p{IsHan}，。]{1,50}")?message:"当前状态不允许执行，请刷新通话");
            } catch (RuntimeException failure) {
                // 未知错误可能发生在首个副作用之后。同一个命令编号不得再次执行。
                org.slf4j.LoggerFactory.getLogger(CallDesk.class).error(
                        "command={} stage=execute failure={}", cmd.commandId, failure.getClass().getSimpleName());
                result = new Result(cmd.commandId, "failed", "", "呼控内部异常，请先核对通话状态");
            }
            if (session != null && cmd.action.matches("[A-Za-z]{1,24}")) {
                var fields = new LinkedHashMap<String, Object>();
                fields.put("action", cmd.action);
                fields.put("result", result.ref);
                fields.put("before", cmd.target.generation);
                fields.put("generation", session.generation());
                if (controlError != null) {
                    fields.put("step", controlError.step());
                    fields.put("recovery", controlError.recovery());
                }
                session.trace().event("command", result.state, cmd.commandId, fields);
            }
            results.put(cmd.commandId,new Entry(cmd,result));
            if (results.size()>1024) results.remove(results.keySet().iterator().next());
            return result;
        }
    }

    private Result apply(GatewaySession s,Command c,ControlAction action) {
        long v=c.target.expectedRevision, gen=c.target.generation;
        String ref="",state="done";
        switch (action) {
            case Simple.HOLD -> s.holdOperator(v, gen);
            case Simple.RESUME -> s.resumeOperator(v, gen);
            case Play play -> {
                ref = UUID.randomUUID().toString();
                s.play(v, gen, ref, play.clip(), prompts.require(play.clip()), play.mode());
                playing.add(s);
                schedule();
                state = "queued";
            }
            case ChangePlay change -> {
                ref = change.id();
                s.changePlay(v, gen, ref, change.operation());
                if (change.operation() == PlayChange.STOP) playing.remove(s);
            }
            case Mute mute -> s.mute(v, gen, mute.direction(), mute.muted());
            case Simple.TRANSFER -> {
                if (!available()) throw new IllegalStateException("未配置人工坐席");
                ref=seats.operatorTransfer(s); state="queued";
            }
            case CancelTransfer cancel -> {
                if (seats==null) throw new IllegalStateException("未配置人工坐席");
                ref = cancel.attempt();
                seats.cancelAttempt(s, ref, false);
                state = "cancelling";
            }
            case Simple.BRIDGE -> {
                var peer = require(c.peer);
                if (s == peer) throw new IllegalArgumentException("不能桥接自身");
                ref = connect(s, c.target, peer, c.peer);
            }
            case ReleaseSeat release -> {
                if (seats == null || !s.bridgeId().equals(release.bridge()))
                    throw new IllegalStateException("桥接关系已变化");
                ref = release.bridge();
                seats.cancelAttempt(s, ref, true);
                state = "cancelling";
            }
            case ResumeBoth resume -> {
                ref = resume.bridge();
                var pair = pairs.get(ref);
                if (pair == null || !pair.has(s)) throw new IllegalStateException("桥接关系已变化");
                var other = require(c.peer);
                if (s == other || !pair.has(other)) throw new IllegalStateException("桥接对端已变化");
                pairs.remove(ref);
                if (!release(pair)) throw new IllegalStateException("恢复失败，已释放异常腿");
            }
            case Hangup hangup -> {
                var pair=pairs.remove(s.bridgeId());
                boolean all = hangup.scope() == Scope.ALL;
                if (pair!=null) {
                    var other=pair.a==s?pair.b:pair.a;
                    if (all) other.endCall(); else restore(other, pair.link);
                }
                if (seats!=null) seats.releaseFor(s,all);
                s.endCall(); state="ending";
            }
        }
        return new Result(c.commandId,state,ref,"");
    }

    private String connect(GatewaySession first, Target a, GatewaySession second, Target b) {
        var pair = new Pair(UUID.randomUUID().toString(), first, second);
        String step = "hold_first";
        try {
            first.reserveBridge(a.expectedRevision, a.generation, pair.link);
            step = "hold_second";
            second.reserveBridge(b.expectedRevision, b.generation, pair.link);
            step = "bind_first";
            first.bridgeTo(second, pair.link);
            step = "bind_second";
            second.bridgeTo(first, pair.link);
            step = "register";
            if (!first.isActive() || !second.isActive() || first.hangupRequested() || second.hangupRequested())
                throw new IllegalStateException("对端已离开");
            pairs.put(pair.link, pair);
            schedule();
            return pair.link;
        } catch (RuntimeException | Error failure) {
            pairs.remove(pair.link);
            boolean restored = release(pair);
            var gone = !first.isActive() || first.hangupRequested() ? first :
                    !second.isActive() || second.hangupRequested() ? second : null;
            var failed = gone != null ? gone : step.endsWith("second") ? second : first;
            String reason = gone != null ? "leg_gone" : failure instanceof IllegalStateException
                    ? "state_changed" : failure instanceof IllegalArgumentException ? "invalid" : "internal";
            for (var leg : List.of(first, second)) {
                var peer = leg == first ? second : first;
                leg.trace().event("bridge", "rollback", pair.link, Map.of(
                        "step", step, "reason", reason, "restored", restored && gone == null, "peer", peer.trace().rootId(),
                        "failedRoot", failed.trace().rootId(), "failedLeg", failed.trace().name(),
                        "generation", leg.generation()));
            }
            throw failure;
        }
    }

    private boolean release(Pair pair) {
        // 先恢复仍能接收的通话。两端分别核对操作编号，任何一端失败都要继续清理另一端。
        boolean a = restore(pair.a, pair.link);
        boolean b = restore(pair.b, pair.link);
        return a && b;
    }

    private boolean restore(GatewaySession s, String link) {
        if (link != null && !s.ownsBridge(link)) return true;
        if (!s.isActive() || s.hangupRequested()) return false;
        try {
            if (link == null) s.resume(); else s.resumeBridge(link);
            return true;
        }
        catch (RuntimeException failure) {
            if (failure instanceof ControlFailure change && change.restored()) return true;
            s.trace().event("bridge","resume_failed",s.bridgeId(),Map.of());
            if (s.hangupRequested()) return false;
            try {
                sessions.close(s.id());
            } catch (RuntimeException cleanup) {
                if (failure != cleanup) failure.addSuppressed(cleanup);
                org.slf4j.LoggerFactory.getLogger(CallDesk.class).warn(
                        "桥接回切异常，关闭失败 root={} leg={} cause={}", s.trace().rootId(), s.trace().name(), cleanup.getClass().getSimpleName());
            }
            return false;
        }
    }
    private void schedule() {
        if (!scheduled) {
            driver.execute(this::tick);
            scheduled = true;
        }
    }
    private void tick() {
        synchronized (mutex) {
            try {
                playing.removeIf(s -> {
                    try { return !s.pumpPrompt(); }
                    catch (RuntimeException failure) {
                        s.trace().event("play","tx_failed","",Map.of());
                        if (failure instanceof ControlFailure change && change.restored()) return true;
                        if (s.isActive() && !s.hangupRequested()) restore(s, null);
                        return true;
                    }
                });
                pairs.values().removeIf(p -> {
                    if (p.a.isActive() && p.b.isActive() && !p.a.hangupRequested() && !p.b.hangupRequested()) return false;
                    release(p); return true;
                });
            } finally {
                scheduled= !playing.isEmpty() || !pairs.isEmpty();
                if (scheduled && !driver.isShutdown()) driver.schedule(this::tick,playing.isEmpty()?50:8,TimeUnit.MILLISECONDS);
            }
        }
    }
    @PreDestroy public void close() { driver.shutdownNow(); sampling.close(); }
}
