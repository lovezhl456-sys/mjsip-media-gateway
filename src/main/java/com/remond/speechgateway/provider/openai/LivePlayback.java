package com.remond.speechgateway.provider.openai;

import com.remond.speechgateway.provider.SpeechBackend;
import com.remond.speechgateway.provider.streaming.AlibabaPcmSpeech;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Owns the single downlink of one Live client call. RTP receipts never take this lock. */
final class LivePlayback {
    interface Notify {
        void append(String type, String eventId, String delegationId, String content);
    }

    private enum Owner { LIVE, AGENT, HANDOFF, CLOSED }

    private static final Logger LOG = LoggerFactory.getLogger(LivePlayback.class);
    private final String callId;
    private final SpeechBackend.Output output;
    private final LongSupplier generation;
    private final ScheduledExecutorService clock;
    private final Notify notify;
    private final LiveProbeTrace probe;
    private final AtomicLong lastCutCueSent = new AtomicLong(-1);
    private long cutSequence = -1;
    private long cueGeneration = -1;
    private Owner owner = Owner.LIVE;
    private String agentId;
    private long agentGeneration;
    private int eventSequence;
    private String startEvent;
    private String handoffEvent;
    private ScheduledFuture<?> handoffTimeout;
    private CompletableFuture<Void> available = CompletableFuture.completedFuture(null);

    LivePlayback(String callId, SpeechBackend.Output output, LongSupplier generation,
            ScheduledExecutorService clock, Notify notify) {
        this(callId, output, generation, clock, notify, null);
    }

    LivePlayback(String callId, SpeechBackend.Output output, LongSupplier generation,
            ScheduledExecutorService clock, Notify notify, LiveProbeTrace probe) {
        this.callId = callId;
        this.output = output;
        this.generation = generation;
        this.clock = clock;
        this.notify = notify;
        this.probe = probe;
    }

    synchronized boolean liveAvailable() {
        return owner == Owner.LIVE;
    }

    synchronized void liveFrame(long current, byte[] pcm, int rate) {
        if (owner == Owner.LIVE && enqueueCue(current)) {
            output.play(current, pcm, rate);
        }
    }

    synchronized CompletableFuture<Void> awaitAvailable() {
        return available;
    }

    synchronized boolean agentFrame(String id, byte[] pcm, Runnable transmitted) {
        if (owner == Owner.LIVE) {
            long next = advance("live client agent playback");
            if (next == 0) {
                return false;
            }
            agentGeneration = next;
            agentId = id;
            owner = Owner.AGENT;
            startEvent = send("session.instructions.append", id,
                    "外部坐席现在直接向来电人播报本次业务结果。继续听用户。不要同时答话或复述结果。"
                    + "如果用户明确改口或有新的业务要求，立即发起新的委派。用户说嗯、好的等附和时继续听。");
            if (probe != null) {
                if (!enqueueCue(next)) {
                    return false;
                }
                long marker = probe.add("agent_marker", id);
                int code = BrowserPlaybackCue.BANK_SIZE + (int) (marker % BrowserPlaybackCue.BANK_SIZE);
                if (!queueCue(next, code, null)) {
                    return false;
                }
            }
            LOG.info("Live client call {} agent playback started {}", callId, id);
        }
        return owner == Owner.AGENT && id.equals(agentId) && enqueueCue(agentGeneration)
                && output.offerModelAudio(agentGeneration, pcm, AlibabaPcmSpeech.RATE, transmitted);
    }

    synchronized void markExternalInterrupt(String delegationId) {
        if (probe != null && owner != Owner.CLOSED) {
            cutSequence = probe.add("interrupted", delegationId);
        }
    }

    synchronized void endAgent(String id, String status, String sentText) {
        if (owner != Owner.AGENT || !id.equals(agentId)) {
            return;
        }
        if (!"completed".equals(status) && !"externally_interrupted".equals(status)) {
            advance("live client agent " + status);
        }
        if (probe != null && "interrupted".equals(status)) {
            cutSequence = probe.add("interrupted", id);
        }
        owner = Owner.HANDOFF;
        agentId = null;
        available = new CompletableFuture<>();
        String summary = switch (status) {
            case "completed" -> "外部坐席已完成本次播报。";
            case "interrupted" -> "因新委派，旧的外部播报已经打断。旧请求已结束。";
            case "externally_interrupted" -> "外部坐席播报已经打断。旧请求已结束。";
            default -> "外部坐席播报失败，已结束。";
        };
        handoffEvent = send("session.instructions.append", id, summary
                + (sentText.isBlank() ? "" : "已完整送出的话：" + sentText)
                + "请继续听用户，承接最新请求。除非用户主动要求，请勿复述这些内容或继续旧播报。");
        String event = handoffEvent;
        handoffTimeout = clock.schedule(() -> release(event, false), 2, TimeUnit.SECONDS);
        LOG.info("Live client call {} agent playback {} {}", callId, status, id);
    }

    synchronized void acknowledged(String eventId) {
        if (eventId.equals(startEvent)) {
            LOG.info("Live client call {} playback start acknowledged {}", callId, eventId);
            startEvent = null;
        }
        release(eventId, true);
    }

    synchronized void say(String id, String text) {
        if (owner != Owner.CLOSED) {
            send("session.commentary.append", id, text);
        }
    }

    private synchronized void release(String event, boolean acknowledged) {
        if (owner != Owner.HANDOFF || !event.equals(handoffEvent)) {
            return;
        }
        handoffTimeout.cancel(false);
        handoffEvent = null;
        handoffTimeout = null;
        advance("live client playback handoff");
        owner = Owner.LIVE;
        LOG.info("Live client call {} handoff {} {}", callId, acknowledged ? "acknowledged" : "timeout", event);
        available.complete(null);
    }

    private boolean enqueueCue(long version) {
        long sequence = cutSequence;
        if (sequence <= lastCutCueSent.get() || cueGeneration == version) {
            return true;
        }
        int code = (int) (sequence % BrowserPlaybackCue.BANK_SIZE);
        if (!queueCue(version, code, () -> lastCutCueSent.accumulateAndGet(sequence, Math::max))) {
            return false;
        }
        cueGeneration = version;
        return true;
    }

    private boolean queueCue(long version, int code, Runnable sent) {
        var timing = SpeechBackend.trace(output);
        Runnable completed = sent;
        if (timing.enabled()) {
            long began = System.nanoTime();
            completed = () -> {
                timing.elapsed("rtp.tx.playback_cue", version, began, true);
                if (sent != null) {
                    sent.run();
                }
            };
        }
        for (int frame = 0; frame < BrowserPlaybackCue.FRAMES; frame++) {
            Runnable receipt = frame == BrowserPlaybackCue.FRAMES - 1 ? completed : null;
            if (!output.offerPlaybackCue(version, BrowserPlaybackCue.frame(code, frame),
                    AlibabaPcmSpeech.RATE, receipt)) {
                return false;
            }
        }
        return true;
    }

    private long advance(String reason) {
        return output.interruptIfCurrent(generation.getAsLong(), reason);
    }

    private String send(String type, String id, String content) {
        String eventId = "client-update-" + ++eventSequence;
        notify.append(type, eventId, id, content);
        return eventId;
    }

    synchronized void resetUpstream() {
        if (owner == Owner.CLOSED) {
            return;
        }
        if (handoffTimeout != null) {
            handoffTimeout.cancel(false);
            handoffTimeout = null;
        }
        handoffEvent = null;
        startEvent = null;
        agentId = null;
        owner = Owner.LIVE;
        available.complete(null);
    }

    synchronized void close() {
        owner = Owner.CLOSED;
        agentId = null;
        if (handoffTimeout != null) {
            handoffTimeout.cancel(false);
        }
        available.cancel(false);
    }
}
