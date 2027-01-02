package com.remond.speechgateway.direct;

import com.remond.speechgateway.diagnostics.signal.CallTrace;

import com.remond.speechgateway.routing.DirectPolicy;
import com.remond.speechgateway.routing.SipRoutingProperties;
import com.remond.speechgateway.playbook.runtime.SeatAccess;
import com.remond.speechgateway.service.ControlFailure;
import com.remond.speechgateway.service.GatewaySession;
import com.remond.speechgateway.service.SessionManager;
import com.remond.speechgateway.sip.DirectDirectory;
import com.remond.speechgateway.sip.LocalOutbound;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** 按目标分机排队，连接建立前保留主叫。所有网络等待均在有界的外呼工作线程中。 */
@RestController
@RequestMapping("/v1/direct")
@ConditionalOnProperty(prefix = "gateway.direct", name = {"enabled", "control-enabled"}, havingValue = "true")
public final class CallControl implements SeatAccess {
    private static final int WORKERS = 8;
    private static final int LIMIT = 32;
    private final SessionManager sessions;
    private final DirectDirectory directory;
    private final DirectPolicy policy;
    private final LocalOutbound outbound;
    private final SeatPass passes;
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private final Map<String, GatewaySession> held = new LinkedHashMap<>();
    private final Set<String> occupied = new HashSet<>();
    private final Map<String, View> finished = new LinkedHashMap<>();
    private final java.util.concurrent.ExecutorService workers = Executors.newFixedThreadPool(WORKERS);
    private final java.util.concurrent.ScheduledExecutorService queue = Executors.newSingleThreadScheduledExecutor();
    private final StateWaiters<Waiting> incoming = new StateWaiters<>();
    private final StateWaiters<Map<String,String>> transfers = new StateWaiters<>();
    private final StateWaiters<Map<String,String>> renewals = new StateWaiters<>();
    private boolean stopped;

    public CallControl(SessionManager sessions, DirectDirectory directory, DirectPolicy policy, LocalOutbound outbound) {
        this.sessions = sessions;
        this.directory = directory;
        this.policy = policy;
        passes = new SeatPass(java.nio.file.Path.of("direct-pairs"),policy.group(),policy.instance());
        this.outbound = outbound;
        queue.scheduleWithFixedDelay(this::dispatch, 50, 50, TimeUnit.MILLISECONDS);
    }

    public record Dial(String target, String route) {}
    public record View(String id, String target, String origin, String leg, String state, String reason) {}

    private static final class Job {
        final String id = UUID.randomUUID().toString();
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        final GatewaySession origin;
        final CallTrace.Leg trace;
        String target;
        Set<String> candidates;
        SeatLease lease;

        boolean eligible(String seat) {
            return candidates == null ? target.equals(seat) : candidates.contains(seat);
        }
        final String route;
        volatile boolean cancelled;
        java.util.function.BiConsumer<String, String> observer;

        void notifyFlow(String state, String reason) {
            trace.event("transfer",state,id,Map.of("reason",reason));
            if (observer != null) observer.accept(state, reason);
        }
        GatewaySession leg;
        SessionManager.Setup browserSetup;
        volatile GatewaySession ready;
        String ticket;
        String pair;
        String reservation;
        String mirrorPass;
        SeatRearm rearm;
        boolean reserved;
        boolean awaitingDesk;
        long claimDeadline;
        String state = "queued";

        Job(GatewaySession origin, String target, String route) {
            this.origin = origin;
            trace = origin==null ? CallTrace.Leg.OFF : origin.trace().attempt(id);
            this.target = target;
            this.route = route;
        }

        boolean stopping() { return cancelled || (origin != null && !origin.isActive()); }

        View view(String reason) {
            return new View(id, target, origin == null ? null : origin.id(), leg == null ? null : leg.id(), state, reason);
        }
    }

    private void authorize(String key) {
        if (!directory.authorized(key)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    private GatewaySession source(String id) {
        var s = sessions.require(id);
        if (!s.answered() || s.snapshot().calledNumber() == null
                || directory.bridgeRoute().equals(s.snapshot().calledNumber()) || jobs.values().stream()
                .anyMatch(job -> job.origin == s || (job.origin != null && job.leg == s))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Session already being transferred");
        }
        return s;
    }

    /** 使用管理授权保持指定会话。返回 held 和当前音频代次。 */
    @PostMapping("/sessions/{id}/hold")
    public synchronized Map<String, Object> hold(@RequestHeader("Authorization") String key, @PathVariable String id) {
        authorize(key);
        var s = source(id);
        park(s);
        return Map.of("state", "held", "generation", s.generation());
    }

    private void park(GatewaySession s) {
        if (held.get(s.id()) != s) {
            s.hold();
            held.put(s.id(), s);
        }
    }

    /** 恢复由当前控制器保持的会话。成功返回 active 和当前音频代次，状态不匹配返回 409。 */
    @PostMapping("/sessions/{id}/resume")
    public synchronized Map<String, Object> resume(@RequestHeader("Authorization") String key, @PathVariable String id) {
        authorize(key);
        var s = source(id);
        if (held.get(id) != s) throw new ResponseStatusException(HttpStatus.CONFLICT);
        try { s.resume(); }
        catch (ControlFailure failure) {
            if (failure.restored() || failure.ending()) held.remove(id, s);
            throw failure;
        }
        held.remove(id, s);
        return Map.of("state", "active", "generation", s.generation());
    }

    /** 从登记路由发起直连呼叫。返回任务状态，线路或目标未登记返回 404。 */
    @PostMapping("/calls")
    public synchronized View dial(@RequestHeader("Authorization") String key, @RequestBody Dial request) {
        authorize(key);
        if (policy.route(request.route()) == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return submit(null, request.target(), request.route());
    }

    /** 从已有会话转给指定目标。网关选择已配置的桥接线路，返回可持续查询的任务。 */
    @PostMapping("/sessions/{id}/transfer")
    public synchronized View transfer(@RequestHeader("Authorization") String key, @PathVariable String id,
            @RequestBody Dial request) {
        authorize(key);
        return submit(source(id), request.target(), directory.bridgeRoute());
    }

    public synchronized String operatorTransfer(GatewaySession origin) {
        if (!available()) throw new IllegalStateException("未配置人工坐席");
        var seat=directory.playbookSeat();
        return submit(source(origin.id()),seat,directory.bridgeRoute(),seat.equals(assistanceSeat())).id();
    }

    public synchronized void releaseFor(GatewaySession s,boolean all) {
        for (var job:jobs.values()) if (job.origin==s || job.leg==s) {
            job.cancelled=true;
            if (all && job.origin!=null && job.origin!=s) job.origin.endCall();
        }
    }

    public synchronized String attempt(GatewaySession origin) {
        return jobs.values().stream().filter(job -> job.origin==origin).map(job -> job.id).findFirst().orElse("");
    }

    public synchronized void cancelAttempt(GatewaySession origin,String id,boolean release) {
        var job=jobs.get(id);
        if (job==null || job.origin!=origin || (!release && "bridged".equals(job.state)))
            throw new IllegalStateException("转接尝试已变化");
        job.cancelled=true;
        job.trace.event("transfer","cancelling",job.id,Map.of());
    }

    @Override public boolean available() {
        return directory.playbookSeat() != null && !directory.playbookSeat().isEmpty();
    }

    /** 内部只允许已登记的本地坐席。控制接口原有的鉴权、队列与桥接条件不变。 */
    @Override public synchronized Runnable request(String id, java.util.function.BiConsumer<String, String> observer) {
        if (!available()) throw new IllegalStateException("未启用坐席");
        String seat = directory.playbookSeat();
        var view = submit(source(id), seat, directory.bridgeRoute(), seat.equals(assistanceSeat()));
        Job job = jobs.get(view.id());
        job.observer = observer;
        job.notifyFlow("queued", "requested");
        return () -> {
            synchronized (CallControl.this) {
                if (jobs.get(job.id) == job && !"bridged".equals(job.state)) job.cancelled = true;
            }
        };
    }

    private View submit(GatewaySession origin, String target, String route) {
        return submit(origin,target,route,false);
    }

    private View submit(GatewaySession origin, String target, String route, boolean assistance) {
        if (!directory.known(target)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (stopped || jobs.size() >= LIMIT) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
        if (origin != null) park(origin);
        var job = new Job(origin, target, route);
        if (assistance) job.candidates=new HashSet<>(directory.assistancePool());
        jobs.put(job.id, job);
        if (directory.browser(target)) announce(job);
        return job.view(null);
    }

    /** 获取任务的目标、发起会话、通话腿、当前状态和原因。未知任务返回 404。 */
    @GetMapping("/calls/{id}")
    public synchronized View get(@RequestHeader("Authorization") String key, @PathVariable String id) {
        authorize(key);
        var j = jobs.get(id);
        if (j != null) return j.view(null);
        if (finished.containsKey(id)) return finished.get(id);
        throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    /** 请求取消直连呼叫任务。返回任务视图，最终状态可按同一 ID 查询。 */
    @DeleteMapping("/calls/{id}")
    public synchronized View cancel(@RequestHeader("Authorization") String key, @PathVariable String id) {
        authorize(key);
        var j = jobs.get(id);
        if (j == null) return get(key, id);
        j.cancelled = true;
        return j.view("cancelling");
    }

    // 浏览器坐席只看本席队首。接听票据一次有效，不把常驻坐席凭据带入 SIP。
    public record Waiting(String next, int count, boolean busy) {}
    public record Claim(String ticket) {}
    public record PairedClaim(String ticket, String backupTicket, int partnerPort, String partnerInstance) {}
    record Pickup(String number, SipRoutingProperties.Route config) {}

    String assistanceSeat() { return directory.assistanceSeat(); }
    int assistanceSeats() { return directory.assistancePool().size(); }

    synchronized boolean assisting(GatewaySession caller) {
        return jobs.values().stream().anyMatch(job -> job.origin==caller);
    }

    synchronized View assist(GatewaySession caller, String action, String pair, String reservation) {
        if (assistanceSeat().isEmpty() || !caller.isActive()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var existing = jobs.values().stream().filter(j -> j.origin == caller).findFirst();
        boolean backup = "reserve".equals(action) || "reserve-next".equals(action);
        if (backup || (reservation != null && "join".equals(action))) {
            if (!policy.protectedSeat() || !SeatPass.validPair(pair) || !caller.id().matches("probe-[a-f0-9]{32}")
                    || existing.isPresent() || source(caller.id()) != caller || stopped || jobs.size() >= LIMIT)
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            if (backup ? reservation != null : !SeatPass.validId(reservation))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            park(caller);
            Job job = new Job(caller,assistanceSeat(),directory.bridgeRoute());
            job.candidates = new HashSet<>(directory.assistancePool());
            job.pair = pair;
            job.reservation = reservation;
            job.reserved = backup;
            job.awaitingDesk = "reserve-next".equals(action);
            if (backup) {
                // 备用不排入来电队列，也不能通过普通坐席接听或拒接。
                job.state = "reserved";
                job.claimDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            }
            jobs.put(job.id,job);
            if (!backup) announce(job);
            return job.view(null);
        }
        if ("join".equals(action) && existing.isEmpty()) {
            if (source(caller.id()) != caller) throw new ResponseStatusException(HttpStatus.CONFLICT);
            return submit(caller, assistanceSeat(), directory.bridgeRoute(),true);
        }
        if (existing.isEmpty()) return new View("", assistanceSeat(), caller.id(), null, "active", null);
        Job job = existing.get();
        if (reservation != null && !(job.reserved && reservation.equals(job.id)))
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        // 媒体已到、坐席浏览器尚未确认新连接时，主叫仍不能报告保护恢复。
        if ("status".equals(action) && job.awaitingDesk && reservation != null && "bridged".equals(job.state))
            return new View(job.id,job.target,caller.id(),null,"answering",null);
        if ("leave".equals(action) && (job.candidates!=null || job.target.equals(assistanceSeat()))) {
            if (job.reserved && "reserved".equals(job.state)) {
                finish(job,"reservation_released");
                return new View("",assistanceSeat(),caller.id(),null,"active",null);
            }
            job.cancelled = true;
        }
        return job.view(null);
    }

    /** 使用坐席授权查询下一次来电、排队数量与忙闲状态，授权不符返回 403。 */
    @GetMapping("/seats/{seat}")
    public synchronized Waiting waiting(@RequestHeader("Authorization") String key, @PathVariable String seat) {
        if (!directory.seatAccess(seat, key)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return snapshot(seat);
    }

    // 在与提交、接听和结束相同的锁内先检查再订阅，防止错过到达的来电。
    /** 查询下一次来电。队列空且坐席空闲时等待变更，已有来电或忙线时直接返回当前视图。 */
    @GetMapping("/seats/{seat}/next")
    public synchronized Object incoming(@RequestHeader("Authorization") String key, @PathVariable String seat) {
        Waiting current = waiting(key, seat);
        if (stopped || current.busy() || !current.next().isEmpty()) return current;
        return incoming.next(seat, current);
    }

    synchronized Object observe(GatewaySession caller, String after) {
        var view = assist(caller, "status", null, null);
        var current = Map.of("state",view.state());
        if (stopped || !view.state().equals(after) || "active".equals(after)) return current;
        return transfers.next(view.id(), current);
    }

    private void announce(Job job) {
        if (job.candidates == null) incoming.publish(job.target,snapshot(job.target));
        else for (String seat:job.candidates) incoming.publish(seat,snapshot(seat));
    }

    // 只允许队首在同一把锁内从共享来电变成一个坐席的私有任务。备用还需校验票据。
    private boolean occupy(Job job,String seat,boolean backup) {
        if (job==null || !job.eligible(seat) || occupied.contains(seat)) return false;
        if (policy.partner()>0 && directory.assistancePool().size()>1) {
            job.lease=SeatLease.acquire(java.nio.file.Path.of("direct-pairs"),policy.partner(),seat,backup);
            if (job.lease==null) return false;
        }
        occupied.add(seat);
        job.target=seat;
        if (job.candidates!=null) job.candidates=Set.of(seat);
        return true;
    }

    private Waiting snapshot(String seat) {
        var pending = jobs.values().stream().filter(job -> job.eligible(seat)
                && "queued".equals(job.state) && !job.stopping() && job.deadline > System.nanoTime()).toList();
        boolean busy = occupied.contains(seat);
        return new Waiting(busy || pending.isEmpty() ? "" : pending.get(0).id, pending.size(), busy);
    }

    /** 领取当前排队任务，返回本次接听凭据或配对接听信息。已被其他坐席领取时返回 409。 */
    @PostMapping("/seats/{seat}/{id}/accept")
    public synchronized Object accept(@RequestHeader("Authorization") String key,
            @PathVariable String seat, @PathVariable String id) {
        var job = jobs.get(id);
        if (!waiting(key, seat).next().equals(id) || !occupy(job,seat,false)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        job.state = "answering";
        job.notifyFlow("answering", "claimed");
        transfers.publish(job.id, Map.of("state",job.state));
        job.ticket = UUID.randomUUID().toString();
        job.claimDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        if (job.reservation == null) return new Claim(job.ticket);
        String partner = policy.partnerInstance();
        try {
            job.mirrorPass = passes.issue(partner,new SeatPass.Reservation(job.reservation,job.origin.id(),
                    job.pair,seat),System.currentTimeMillis());
            job.rearm = new SeatRearm(passes,partner);
            return new PairedClaim(job.ticket,job.mirrorPass,policy.partner(),partner);
        } catch (java.io.IOException unavailable) {
            finish(job,"standby_unavailable");
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
    }

    // 坐席已领取，但备用连接未建立。只能撤销本次尚未绑定的主票据。
    /** 放弃未完成的接听预约。需同时提供坐席授权和本次接听票。 */
    @PostMapping("/seats/{seat}/{id}/abandon")
    public synchronized void abandon(@RequestHeader("Authorization") String key,
            @RequestHeader("X-Direct-Pickup") String ticket, @PathVariable String seat, @PathVariable String id) {
        if (!directory.seatAccess(seat,key)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        Job job = jobs.get(id);
        if (job != null && !job.reserved && job.reservation != null && job.target.equals(seat)
                && "answering".equals(job.state) && ticket.equals(job.ticket)) finish(job,"seat_setup_aborted");
    }

    /** 拒绝队首的指定来电。队列已变化返回 409，其他可用坐席仍可继续接听。 */
    @PostMapping("/seats/{seat}/{id}/reject")
    public synchronized void reject(@RequestHeader("Authorization") String key,
            @PathVariable String seat, @PathVariable String id) {
        if (!waiting(key, seat).next().equals(id)) throw new ResponseStatusException(HttpStatus.CONFLICT);
        var job=jobs.get(id);
        if (job==null) throw new ResponseStatusException(HttpStatus.CONFLICT);
        if (job.candidates!=null && job.candidates.size()>1) {
            // 一人拒接只从本人的队列移除，其他坐席仍可在原期限内接听。
            job.candidates.remove(seat);
            return;
        }
        finish(job, "declined");
    }

    private Job claim(String seat, String ticket) {
        return jobs.values().stream().filter(j -> j.target.equals(seat) && ticket.equals(j.ticket)
                && !j.stopping() && System.nanoTime() < j.claimDeadline).findFirst().orElse(null);
    }

    synchronized Pickup pickup(String seat, String ticket) {
        if (policy.protectedSeat() && ticket.startsWith("seat-")) {
            String partner = policy.partnerInstance();
            var offer = passes.redeem(ticket,partner,seat,System.currentTimeMillis());
            if (offer == null) return null;
            Job backup = jobs.get(offer.id());
            if (backup == null || !backup.reserved || !"reserved".equals(backup.state) || backup.stopping()
                    || !offer.caller().equals(backup.origin.id()) || !offer.pair().equals(backup.pair)
                    || System.nanoTime() >= backup.claimDeadline || !occupy(backup,seat,true)) return null;
            backup.state = "answering";
            backup.rearm = new SeatRearm(passes,partner);
            backup.ticket = ticket;
            backup.claimDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            transfers.publish(backup.id,Map.of("state",backup.state));
        }
        Job job = claim(seat, ticket);
        return job == null ? null : new Pickup(job.route, directory.route(job.route));
    }

    synchronized boolean bind(String seat, String ticket, SessionManager.Setup setup) {
        Job job = claim(seat, ticket);
        if (job == null) return false;
        job.ticket = null;
        job.browserSetup = setup;
        setup.completion().whenComplete((leg, failure) -> {
            // 回调不持有登记锁进入控制器，避免登记和回收之间的锁顺序反转。
            if (failure != null) job.cancelled = true;
            else job.ready = leg;
        });
        return true;
    }

    // 只允许当前主叫给自己的已接通坐席补位。返回值不含接听票据。
    synchronized Map<String,String> restore(GatewaySession caller, String reservation, String instance) {
        if (!stopped && policy.protectedSeat() && SeatPass.validId(reservation)) {
            for (var job : jobs.values()) {
                if (job.origin != caller || job.rearm == null || !"bridged".equals(job.state)
                        || job.stopping() || job.leg == null || !job.leg.isActive()) continue;
                var next = new SeatPass.Reservation(reservation,caller.id(),job.pair,job.target);
                if (job.rearm.offer(instance,policy.partnerInstance(),next,System.currentTimeMillis())) {
                    // 等待者只收到状态变化。并发等待也必须重新鉴权，领取时才交出一次性票据。
                    renewals.publish(job.id,Map.of("state","offered"));
                    return Map.of("state","bridged");
                }
            }
        }
        throw new ResponseStatusException(HttpStatus.CONFLICT);
    }

    // 调用方必须持有存活坐席自己的临时凭据，不能使用主叫的控制令牌或原队列编号。
    synchronized String failedReplacement(GatewaySession origin) {
        for (var job : jobs.values()) {
            if (origin == job.origin && job.rearm != null) return job.rearm.failedInstance();
        }
        return null;
    }

    synchronized Object replacement(GatewaySession agent, String action, String instance) {
        if (!stopped && policy.protectedSeat()) {
            for (var job : jobs.values()) {
                if (job.rearm == null || job.ready != agent || job.stopping() || !agent.isActive()) continue;
                if (job.leg == agent && "bridged".equals(job.state)) {
                    if ("seat-failed".equals(action)) {
                        job.rearm.reject(instance);
                        return Map.of("state",job.state);
                    }
                    if ("seat-next".equals(action)) {
                        var grant = job.rearm.take(policy.partnerInstance(),policy.partner(),System.currentTimeMillis());
                        return grant != null ? grant : renewals.next(job.id,Map.of("state","bridged"));
                    }
                    job.awaitingDesk = false;
                }
                return Map.of("state",job.state);
            }
        }
        return Map.of("state","ended");
    }

    private void serviceSeat(Job job) {
        if (job.rearm != null) job.rearm.expire(System.currentTimeMillis());
        if (job.stopping()) {
            finish(job, "cancelled");
            return;
        }
        if ("reserved".equals(job.state)) {
            if (System.nanoTime() >= job.claimDeadline) finish(job,"reservation_timeout");
            return;
        }
        GatewaySession leg = job.ready;
        if (leg != null && !leg.isActive()) {
            finish(job, "peer_hangup");
        } else if ("answering".equals(job.state)) {
            if (System.nanoTime() >= job.claimDeadline) {
                finish(job, "answer_timeout");
            } else if (leg != null && leg.answered() && leg.receivedRtpPackets() > 0) {
                // ACK 不代表媒体已通。确认收到了该坐席的首包才交接。
                try {
                    connected(job, leg);
                } catch (RuntimeException failure) {
                    finish(job, "bridge_failed");
                }
            }
        }
    }

    private synchronized void dispatch() {
        if (stopped) return;
        held.values().removeIf(s -> !s.isActive());
        for (var job : new ArrayList<>(jobs.values())) {
            if (!job.state.equals("queued")) {
                if (directory.browser(job.target)) serviceSeat(job);
                continue;
            }
            if (job.stopping() || System.nanoTime() >= job.deadline) {
                finish(job, job.stopping() ? "cancelled" : "queue_timeout");
            } else if (directory.browser(job.target)) {
                continue;
            } else if (occupied.stream().filter(id -> !directory.browser(id)).count() < WORKERS && sessions.hasAdmissionCapacity()
                    && directory.port(job.target) > 0 && occupied.add(job.target)) {
                job.state = "dialing";
                job.notifyFlow("answering", "dialing");
                workers.execute(() -> run(job));
            }
        }
    }

    private void run(Job job) {
        String reason = "setup_failed";
        try {
            reason = outbound.run(job.target, job.route, job::stopping, leg -> connected(job, leg),job.trace);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            reason = "shutdown";
        } catch (Exception failed) {
            reason = "failed_" + failed.getClass().getSimpleName();
        } finally {
            finish(job, reason);
        }
    }

    private synchronized void connected(Job job, GatewaySession leg) {
        job.leg = leg;
        if (job.stopping()) return;
        if (job.trace != leg.trace()) job.trace.event("transfer","pickup",job.id,Map.of("peer",leg.trace().rootId()));
        if (job.origin != null) {
            leg.hold();
            leg.bridgeTo(job.origin,job.id);
            job.origin.bridgeTo(leg,job.id);
        }
        job.state = job.origin == null ? "connected" : "bridged";
        job.notifyFlow("bridged", "media_connected");
        transfers.publish(job.id, Map.of("state",job.state));
    }

    private void releasePass(Job job) {
        passes.revoke(job.mirrorPass);
        if (job.rearm != null) {
            job.rearm.cancel();
            renewals.publish(job.id,Map.of("state","ended"));
        }
        if (job.reserved && "reserved".equals(job.state)) passes.releaseReservation(job.id);
    }

    private synchronized void finish(Job job, String reason) {
        if (!jobs.remove(job.id, job)) return;
        if (job.browserSetup != null) job.browserSetup.cancel();
        releasePass(job);
        if (job.lease!=null) job.lease.close();
        if (!"queued".equals(job.state) && !"reserved".equals(job.state)) occupied.remove(job.target);
        boolean restored=false;
        if (job.origin != null && held.remove(job.origin.id(), job.origin) && job.origin.isActive() && !job.origin.hangupRequested()) {
            job.trace.event("transfer","resuming",job.id,Map.of());
            try {
                job.origin.resume();
                restored=job.origin.isActive();
            } catch (RuntimeException failed) {
                if (failed instanceof ControlFailure change && change.restored()) {
                    restored = job.origin.isActive();
                } else {
                    // 不遗留无人应答的静音线路，也不能关闭已经恢复的新代次。
                    if (!job.origin.hangupRequested() && sessions.find(job.origin.id()).orElse(null) == job.origin)
                        sessions.close(job.origin.id());
                    reason = "resume_failed";
                }
            }
        }
        String outcome = "resume_failed".equals(reason) ? "resume_failed" :
                job.origin!=null && !restored ? "origin_gone" : "bridged".equals(job.state) ? "returned_to_ai" : job.cancelled ? "cancelled" : switch (reason) {
            case "declined", "sip_603", "sip_403" -> "rejected";
            case "sip_486", "sip_600" -> "busy";
            case "queue_timeout", "no_response", "answer_timeout", "sip_408" -> "timeout";
            case "cancelled" -> "cancelled";
            default -> "unavailable";
        };
        job.state = "ended";
        job.notifyFlow(outcome, reason);
        transfers.publish(job.id, Map.of("state",restored?"active":"ended"));
        finished.put(job.id, job.view(reason));
        if (finished.size() > 128) finished.remove(finished.keySet().iterator().next());
    }

    // 在 Tomcat 开始等待活跃请求之前释放订阅，停机时不必等到轮询超时。
    @EventListener(ContextClosedEvent.class)
    public void stopWaiting() {
        renewals.close();
        incoming.close();
        transfers.close();
    }

    @PreDestroy public void shutdown() {
        synchronized (this) {
            stopped = true;
            jobs.values().forEach(j -> {
                j.cancelled = true;
                releasePass(j);
                if (j.lease!=null) j.lease.close();
            });
        }
        stopWaiting();
        queue.shutdownNow();
        workers.shutdown();
        try {
            if (!workers.awaitTermination(4, TimeUnit.SECONDS)) workers.shutdownNow();
        } catch (InterruptedException error) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
