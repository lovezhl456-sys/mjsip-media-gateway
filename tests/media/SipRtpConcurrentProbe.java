package com.remond.speechgateway.media;

import com.remond.speechgateway.config.GatewayProperties;
import com.remond.speechgateway.service.SessionManager;
import com.remond.speechgateway.service.SpeechPipeline;
import com.remond.speechgateway.sip.SipUdpServer;
import com.remond.speechgateway.support.CleanupAccumulator;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Pattern;
import org.restcomm.media.core.scheduler.PriorityQueueScheduler;
import org.restcomm.media.core.scheduler.Task;

/** Real SIP dialogs and full duplex G.711 on the same gateway, with independent fault injections. */
public final class SipRtpConcurrentProbe {
    private static final long MS = 1_000_000;
    private static final long FRAME = 20 * MS;
    private static final String SLOW = probeId(1_000_000);
    private static final Pattern AUDIO_PORT = Pattern.compile("(?m)^m=audio (\\d+) ");
    private static final Pattern CSEQ = Pattern.compile("(?im)^CSeq: \\d+ ([A-Z]+)");
    private static final Pattern TO_TAG = Pattern.compile("(?im)^To: .*?(;tag=[^;\\s]+)");
    private static final byte[] PCM = new byte[320];

    static {
        ByteBuffer samples = ByteBuffer.wrap(PCM).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 160; i++) {
            samples.putShort((short) (8500 * Math.sin(2 * Math.PI * 800 * i / 8000)));
        }
    }

    private record Response(int code, String method, String tag, String raw) {}

    private static final class SipPeer implements AutoCloseable {
        private final DatagramSocket socket = new DatagramSocket(loop(0));
        private final InetSocketAddress gateway;
        private final String id;
        private String tag = "";

        SipPeer(int gatewayPort, String id) throws Exception {
            gateway = loop(gatewayPort);
            this.id = id;
            socket.setSoTimeout(2000);
        }

        void send(String method, boolean inviteBranch, String sdp) throws Exception {
            String address = "127.0.0.1:" + socket.getLocalPort();
            String target = "127.0.0.1:" + gateway.getPort();
            String branch = inviteBranch ? "invite" : method.toLowerCase(Locale.ROOT);
            int sequence = method.equals("BYE") ? 2 : 1;
            String payload = ("""
                    %s sip:bench@%s SIP/2.0
                    Via: SIP/2.0/UDP %s;branch=z9hG4bK-%s-%s;rport
                    To: <sip:bench@%s>%s
                    From: <sip:peer@%s>;tag=%s
                    Call-ID: %s
                    CSeq: %d %s
                    Max-Forwards: 70
                    Contact: <sip:peer@%s>
                    X-Mjsip-Probe: %s
                    """).formatted(method, target, address, id, branch, target, tag, address, id, id, sequence,
                    method, address, id).replace("\n", "\r\n");
            if (!sdp.isEmpty()) {
                payload += "Content-Type: application/sdp\r\n";
            }
            byte[] bytes = (payload + "Content-Length: " + sdp.length() + "\r\n\r\n" + sdp)
                    .getBytes(StandardCharsets.US_ASCII);
            socket.send(new DatagramPacket(bytes, bytes.length, gateway));
        }

        Response receive(String method, boolean provisional) throws Exception {
            byte[] data = new byte[8192];
            for (int i = 0; i < 10; i++) {
                var packet = new DatagramPacket(data, data.length);
                socket.receive(packet);
                String message = new String(data, 0, packet.getLength(), StandardCharsets.US_ASCII);
                if (!message.startsWith("SIP/2.0 ")) {
                    throw new IllegalStateException("Unexpected SIP request: " + message.lines().findFirst().orElse(""));
                }
                int code = Integer.parseInt(message.substring(8, 11));
                var sequence = CSEQ.matcher(message);
                if (!sequence.find() || !sequence.group(1).equals(method) || (!provisional && code < 200)) {
                    continue;
                }
                var to = TO_TAG.matcher(message);
                return new Response(code, method, to.find() ? to.group(1) : "", message);
            }
            throw new IllegalStateException("Missing " + method + " response for " + id);
        }

        Response invite(int rtp, boolean cancel) throws Exception {
            int codec = rtp % 4 == 0 ? 0 : 8;
            String sdp = ("""
                    v=0
                    o=- 1 1 IN IP4 127.0.0.1
                    s=Mixed SIP/RTP
                    c=IN IP4 127.0.0.1
                    t=0 0
                    m=audio %d RTP/AVP %d
                    a=rtpmap:%d %s/8000
                    a=ptime:20
                    a=sendrecv
                    """).formatted(rtp, codec, codec, codec == 0 ? "PCMU" : "PCMA").replace("\n", "\r\n");
            send("INVITE", true, sdp);
            Response response = receive("INVITE", cancel);
            if (cancel && response.code < 200) {
                send("CANCEL", true, "");
                response = receive("INVITE", false);
            }
            tag = response.tag;
            send("ACK", response.code != 200, "");
            return response;
        }

        long options() throws Exception {
            long start = System.nanoTime();
            socket.setSoTimeout(1000);
            send("OPTIONS", false, "");
            require(receive("OPTIONS", false).code == 200, "OPTIONS did not return 200");
            return System.nanoTime() - start;
        }

        void bye() throws Exception {
            send("BYE", false, "");
            require(receive("BYE", false).code == 200, "BYE did not return 200");
        }

        @Override
        public void close() {
            socket.close();
        }
    }

    private static final class LongCall implements AutoCloseable {
        private final SipPeer sip;
        private final DatagramChannel rtp = DatagramChannel.open();
        private final DatagramChannel rtcp = DatagramChannel.open();
        private final MediaSessionPort media;
        private final PriorityQueueScheduler scheduler;
        private final ByteBuffer frame = ByteBuffer.allocate(172);
        private final int codec;
        private long lastArrival;
        private int lastSequence;
        private long gap;
        private long injectedGap;
        private long sequenceGaps;
        private long injectedSequenceGaps;
        private long received;
        private long sent;
        private long ingressBefore;

        LongCall(int gateway, int index, Selector selector, Map<String, MediaSessionPort> mediaById) throws Exception {
            int port = 38200 + index * 2;
            String id = probeId(index);
            codec = port % 4 == 0 ? 0 : 8;
            sip = new SipPeer(gateway, id);
            try {
                rtp.bind(loop(port));
                rtcp.bind(loop(port + 1));
                Response answer = sip.invite(port, false);
                require(answer.code == 200, "Long call failed: " + answer.code);
                var remote = AUDIO_PORT.matcher(answer.raw);
                require(remote.find(), "Missing SDP media port");
                media = mediaById.remove(id);
                require(media != null, "Missing media session");
                scheduler = (PriorityQueueScheduler) field(field(media, "pcmSource"), "scheduler");
                rtp.connect(loop(Integer.parseInt(remote.group(1))));
                rtp.configureBlocking(false);
                rtp.register(selector, SelectionKey.OP_READ, this);
                frame.put(0, (byte) 0x80);
                frame.put(1, (byte) codec);
                frame.putInt(8, index + 0x524000);
                Arrays.fill(frame.array(), 12, frame.capacity(), (byte) (codec == 0 ? 0xa2 : 0xab));
                for (int i = 0; i < 20; i++) {
                    media.offerPcm(1, PCM);
                }
            } catch (Exception | Error failure) {
                sip.close();
                rtp.close();
                rtcp.close();
                throw failure;
            }
        }

        void send(int number, boolean measuring) throws Exception {
            media.offerPcm(1, PCM);
            frame.clear();
            frame.putShort(2, (short) number);
            frame.putInt(4, number * 160);
            if (rtp.write(frame) == frame.capacity() && measuring) {
                sent++;
            }
        }

        void read(ByteBuffer buffer, boolean measuring, Stall stall) throws Exception {
            while (rtp.receive(buffer.clear()) != null) {
                if (buffer.position() != 172 || (buffer.get(1) & 0x7f) != codec) {
                    continue;
                }
                long now = System.nanoTime();
                int sequence = buffer.getShort(2) & 0xffff;
                if (measuring) {
                    received++;
                    if (lastArrival > 0) {
                        long interval = now - lastArrival;
                        gap = Math.max(gap, interval);
                        int missing = (sequence - lastSequence - 1) & 0xffff;
                        if (missing < 32768) {
                            sequenceGaps += missing;
                        }
                        if (stall.start != 0 && lastArrival < stall.end && now >= stall.start) {
                            injectedGap = Math.max(injectedGap, interval);
                            if (missing < 32768) {
                                injectedSequenceGaps += missing;
                            }
                        }
                    }
                }
                lastArrival = now;
                lastSequence = sequence;
            }
        }

        @Override
        public void close() throws Exception {
            try {
                sip.bye();
            } finally {
                sip.close();
                rtp.close();
                rtcp.close();
            }
        }
    }

    private static final class Stall {
        volatile long start;
        volatile long end = Long.MAX_VALUE;
    }

    private static Object field(Object owner, String name) throws Exception {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    private static InetSocketAddress loop(int port) throws Exception {
        return new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port);
    }

    private static String probeId(int index) {
        return "probe-%032x".formatted(index);
    }

    private static void require(boolean condition, String description) {
        if (!condition) {
            throw new IllegalStateException(description);
        }
    }

    private static long percentile(List<Long> samples, double percentile) {
        samples.sort(Comparator.naturalOrder());
        return samples.isEmpty() ? 0 : samples.get((int) Math.ceil(samples.size() * percentile) - 1);
    }

    private static void shortCall(int port, int id, AtomicInteger completed, AtomicInteger cancelled,
            Queue<Long> answerTimes, Queue<String> failures) {
        try (var sip = new SipPeer(port, probeId(id))) {
            long start = System.nanoTime();
            Response answer = sip.invite(38800 + (id % 2) * 2, id % 5 == 0);
            if (answer.code == 200) {
                answerTimes.add(System.nanoTime() - start);
                Thread.sleep(1000);
                sip.bye();
                completed.incrementAndGet();
            } else if (answer.code == 487 && id % 5 == 0) {
                cancelled.incrementAndGet();
            } else {
                failures.add("call=" + id + " response=" + answer.code);
            }
        } catch (Exception error) {
            failures.add("call=" + id + " error=" + error);
        }
    }

    private static void injectMixer(PriorityQueueScheduler scheduler, Stall stall) {
        scheduler.submit(new Task() {
            @Override
            public int getQueueNumber() {
                return PriorityQueueScheduler.MIXER_MIX_QUEUE;
            }

            @Override
            public long perform() {
                stall.start = System.nanoTime();
                long finish = stall.start + 120 * MS;
                while (System.nanoTime() < finish) {
                    LockSupport.parkNanos(finish - System.nanoTime());
                }
                stall.end = System.nanoTime();
                return 0;
            }
        }, PriorityQueueScheduler.MIXER_MIX_QUEUE);
    }

    private static void measure(int gateway, List<LongCall> calls, Selector selector, int seconds,
            PriorityQueueScheduler target, CountDownLatch slowEntered) throws Exception {
        var stall = new Stall();
        var rejected = new ConcurrentLinkedQueue<String>();
        var answerTimes = new ConcurrentLinkedQueue<Long>();
        var completed = new AtomicInteger();
        var cancelled = new AtomicInteger();
        var started = new AtomicInteger();
        var clock = Executors.newSingleThreadScheduledExecutor();
        var churn = Executors.newFixedThreadPool(32);
        boolean warmed = false;
        boolean injected = false;
        long origin = System.nanoTime();
        long start = origin + 1600 * MS;
        long finish = start + TimeUnit.SECONDS.toNanos(seconds);
        long due = origin;
        long maxSendLate = 0;
        int frame = 0;
        ByteBuffer buffer = ByteBuffer.allocate(2048);
        try {
            clock.scheduleAtFixedRate(() -> {
                int id = 10000 + started.getAndIncrement();
                churn.execute(() -> shortCall(gateway, id, completed, cancelled, answerTimes, rejected));
            }, 1600, 50, TimeUnit.MILLISECONDS);
            var options = clock.schedule(() -> {
                var stalled = churn.submit(() -> {
                    try (var sip = new SipPeer(gateway, SLOW)) {
                        require(sip.invite(38804, false).code == 200, "Slow setup failed");
                        sip.bye();
                    } catch (Exception failure) {
                        rejected.add("slow probe " + failure);
                    }
                });
                require(slowEntered.await(1, TimeUnit.SECONDS), "Slow open fixture did not start");
                try (var sip = new SipPeer(gateway, probeId(1_000_001))) {
                    long took = sip.options();
                    System.out.printf("SLOW_SETUP options_ms=%.2f%n", took / (double) MS);
                    require(took <= 100 * MS, "Independent OPTIONS delayed by media startup");
                }
                return stalled;
            }, 3, TimeUnit.SECONDS);

            long nextProgress = start + TimeUnit.MINUTES.toNanos(1);
            while (System.nanoTime() < finish) {
                long now = System.nanoTime();
                if (!warmed && now >= start) {
                    warmed = true;
                    for (LongCall call : calls) {
                        call.ingressBefore = call.media.receivedRtpPackets();
                        call.lastArrival = 0;
                    }
                }
                if (!injected && now >= start + 5000 * MS) {
                    injected = true;
                    injectMixer(target, stall);
                }
                if (now >= nextProgress) {
                    System.out.printf("PROGRESS seconds=%d started=%d accepted=%d cancelled=%d failed=%d%n",
                            (now - start) / 1000 / MS, started.get(), completed.get(), cancelled.get(), rejected.size());
                    nextProgress += TimeUnit.MINUTES.toNanos(1);
                }
                if (now >= due) {
                    if (warmed) {
                        maxSendLate = Math.max(maxSendLate, now - due);
                    }
                    for (LongCall call : calls) {
                        call.send(frame, warmed);
                    }
                    frame++;
                    due += FRAME;
                }
                selector.select(1);
                for (SelectionKey key : selector.selectedKeys()) {
                    ((LongCall) key.attachment()).read(buffer, warmed, stall);
                }
                selector.selectedKeys().clear();
            }
            options.get(2, TimeUnit.SECONDS).get(2, TimeUnit.SECONDS);
        } finally {
            clock.shutdownNow();
            clock.awaitTermination(2, TimeUnit.SECONDS);
            churn.shutdown();
            churn.awaitTermination(10, TimeUnit.SECONDS);
        }
        var protectedCalls = calls.stream().filter(call -> call.scheduler != target).toList();
        long outsideGap = protectedCalls.stream().mapToLong(call -> call.injectedGap).max().orElse(0);
        long insideGap = calls.stream().filter(call -> call.scheduler == target)
                .mapToLong(call -> call.injectedGap).max().orElse(0);
        long outsideMissing = protectedCalls.stream().mapToLong(call -> call.injectedSequenceGaps).sum();
        long outsideTotalMissing = protectedCalls.stream().mapToLong(call -> call.sequenceGaps).sum();
        long ingress = calls.stream().mapToLong(call -> call.media.receivedRtpPackets() - call.ingressBefore).sum();
        long sent = calls.stream().mapToLong(call -> call.sent).sum();
        long outbound = calls.stream().mapToLong(call -> call.received).sum();
        long seqGaps = calls.stream().mapToLong(call -> call.sequenceGaps).sum();
        long largestGap = calls.stream().mapToLong(call -> call.gap).max().orElse(0);
        var times = new ArrayList<>(answerTimes);
        long p95 = percentile(times, 0.95);
        long p99 = percentile(times, 0.99);
        System.out.printf("RESULT seconds=%d long_calls=%d started=%d completed=%d cancelled=%d failed=%d "
                        + "sip_p95_ms=%.2f sip_p99_ms=%.2f ingress=%d sent=%d received=%d "
                        + "rtp_seq_gap=%d rtp_max_gap_ms=%.2f sender_late_ms=%.2f%n", seconds, calls.size(),
                started.get(), completed.get(), cancelled.get(), rejected.size(), p95 / (double) MS,
                p99 / (double) MS, ingress, sent, outbound, seqGaps, largestGap / (double) MS,
                maxSendLate / (double) MS);
        System.out.printf("ISOLATION protected=%d outside_gap_ms=%.2f outside_seq_gap=%d outside_total_gap=%d "
                        + "inside_gap_ms=%.2f stall_ms=%.2f%n", protectedCalls.size(), outsideGap / (double) MS,
                outsideMissing, outsideTotalMissing, insideGap / (double) MS, (stall.end - stall.start) / (double) MS);
        rejected.stream().limit(12).forEach(System.out::println);
        require(rejected.isEmpty() && completed.get() + cancelled.get() == started.get(), "Short call failed");
        require(cancelled.get() > 0 && p95 <= 150 * MS && p99 <= 250 * MS, "SIP mix threshold violated");
        require(stall.start != 0 && insideGap >= 80 * MS && outbound > 0, "Mixer fault did not reach target shard");
        require(outsideGap <= 80 * MS && outsideMissing == 0 && outsideTotalMissing == 0,
                "Mixer fault or packet loss reached another shard");
    }

    public static void main(String[] args) throws Exception {
        int seconds = Integer.parseInt(args[0]);
        int shards = Integer.parseInt(args[1]);
        try {
            run(seconds, shards);
        } catch (Exception | Error failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run(int seconds, int shards) throws Exception {
        var config = new GatewayProperties(new GatewayProperties.Sip("127.0.0.1", 0, "127.0.0.1"),
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", 43800, 43999, 50, 30, false, shards), null);
        var registry = new SimpleMeterRegistry();
        var runtime = new MediaCoreRuntime(config, registry);
        var mediaById = new ConcurrentHashMap<String, MediaSessionPort>();
        var slowEntered = new CountDownLatch(1);
        var sessions = new SessionManager(spec -> {
            if (spec.sessionId().equals(SLOW)) {
                slowEntered.countDown();
                LockSupport.parkNanos(500 * MS);
            }
            var media = runtime.open(spec);
            if (Integer.parseInt(spec.sessionId().substring(31), 16) < 50) {
                mediaById.put(spec.sessionId(), media);
            }
            return media;
        }, new SpeechPipeline(List.of(), List.of(), List.of()), config, registry);
        var sip = new SipUdpServer(sessions, config);
        var calls = new ArrayList<LongCall>();
        runtime.start();
        try (Selector selector = Selector.open()) {
            sip.start();
            int gateway = (Integer) field(sip, "port");
            for (int i = 0; i < 50; i++) {
                calls.add(new LongCall(gateway, i, selector, mediaById));
            }
            System.out.printf("START calls=%d shards=%s seconds=%d%n", calls.size(),
                    runtime.shards().stream().map(shard -> shard.occupied().get()).toList(), seconds);
            measure(gateway, calls, selector, seconds, runtime.shards().get(0).scheduler(), slowEntered);
        } finally {
            var cleanup = new CleanupAccumulator();
            for (LongCall call : calls) {
                cleanup.attempt(() -> {
                    try {
                        call.close();
                    } catch (Exception failure) {
                        throw new IllegalStateException("Unable to close probe call", failure);
                    }
                });
            }
            cleanup.attempt(sip::stop);
            cleanup.attempt(sessions::stop);
            cleanup.attempt(runtime::stop);
            cleanup.rethrowIfFailed();
        }
        require(registry.get("speech.gateway.media.slots.used").gauge().value() == 0, "Media reservations leaked");
        System.out.println("DRAIN active=0 reserved=0");
    }
}
