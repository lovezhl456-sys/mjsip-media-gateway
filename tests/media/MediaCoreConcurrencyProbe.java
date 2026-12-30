package com.remond.speechgateway.media;

import com.remond.speechgateway.config.GatewayProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.management.ManagementFactory;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.restcomm.media.core.scheduler.PriorityQueueScheduler;
import org.restcomm.media.core.scheduler.Task;
import org.restcomm.media.core.scheduler.WallClock;

public class MediaCoreConcurrencyProbe {
    private static final long MS = 1_000_000L;
    private static final long TICK = 20 * MS;
    private static final int BUCKETS = 20_001;
    private static final long BUCKET_NANOS = MS / 10;
    private static int nextCallerPort = 45_000;

    private static final class Stall {
        volatile long start;
        volatile long end = Long.MAX_VALUE;
    }

    private record Sockets(DatagramChannel rtp, DatagramChannel rtcp) {}

    private static Sockets callerSockets() throws Exception {
        while (nextCallerPort < 46_800) {
            int port = nextCallerPort;
            nextCallerPort += 2;
            DatagramChannel rtp = DatagramChannel.open();
            DatagramChannel rtcp = DatagramChannel.open();
            try {
                rtp.bind(loopback(port));
                rtcp.bind(loopback(port + 1));
                return new Sockets(rtp, rtcp);
            } catch (Exception error) {
                rtp.close();
                rtcp.close();
                if (!(error instanceof BindException)) {
                    throw error;
                }
            }
        }
        throw new BindException("No loopback caller port pair is available");
    }

    private static class Peer implements AutoCloseable {
        final DatagramChannel rtp;
        final DatagramChannel rtcp;
        final AtomicInteger callbacks = new AtomicInteger();
        final long[] gaps = new long[BUCKETS];
        long maxGap;
        long gapCount;
        final long[] stallGaps = new long[30];
        final ByteBuffer packet = ByteBuffer.allocate(172);
        final int id;
        final int format;
        final int shard;
        final MediaSessionPort session;
        long lastArrival;
        int lastSequence = -1;
        int sequenceGaps;
        int received;
        int sent;


        byte[] recordedPcm;
        long recordStart;

        Peer(MediaCoreRuntime runtime, Selector selector, int id, int shardCount, int queueFrames) throws Exception {
            this.id = id;
            format = id % 2 == 0 ? 0 : 8;
            Sockets sockets = callerSockets();
            rtp = sockets.rtp();
            rtcp = sockets.rtcp();
            rtp.configureBlocking(false);
            int port = ((InetSocketAddress) rtp.getLocalAddress()).getPort();
            session = runtime.open(new MediaSessionSpec("bench-" + id, sdp(port, format), queueFrames));
            Object rtpChannel = field(field(session, "channel"), "rtpChannel");
            Object scheduler = field(rtpChannel, "scheduler");
            int expectedShard = id % shardCount;
            if (scheduler != runtime.shards().get(expectedShard).scheduler()) {
                throw new AssertionError("Unexpected call distribution for call " + id);
            }
            shard = expectedShard;
            session.setPcmListener(frame -> callbacks.incrementAndGet());
            String address = session.localRtpAddress();
            rtp.connect(loopback(Integer.parseInt(address.substring(address.lastIndexOf(':') + 1))));
            rtp.register(selector, SelectionKey.OP_READ, this);
            packet.put(0, (byte) 0x80);
            packet.put(1, (byte) format);
            packet.putInt(8, id + 123);
            Arrays.fill(packet.array(), 12, 172, (byte) (format == 0 ? 0x99 : 0xab));
        }

        void send(int frame) throws Exception {
            packet.clear();
            packet.putShort(2, (short) frame);
            packet.putInt(4, frame * 160);
            int count = rtp.write(packet);
            if (count == 172) {
                sent++;
            }
        }

        void read(ByteBuffer buffer, boolean measuring, Stall[] stalls) throws Exception {
            while (rtp.receive(buffer.clear()) != null) {
                if (buffer.position() != 172 || (buffer.get(1) & 0x7f) != format) {
                    continue;
                }
                int seq = buffer.getShort(2) & 0xffff;
                long now = System.nanoTime();
                if (recordedPcm != null && now >= recordStart) {
                    int offset = (int) ((now - recordStart) * 8_000L / 1_000_000_000L) * 2;
                    if (offset <= recordedPcm.length - 320) {
                        for (int i = 0; i < 160; i++) {
                            int sample = decodeG711(buffer.get(12 + i) & 255, format);
                            recordedPcm[offset + i * 2] = (byte) sample;
                            recordedPcm[offset + i * 2 + 1] = (byte) (sample >>> 8);
                        }
                    }
                }
                if (measuring) {
                    received++;
                    if (lastArrival != 0) {
                        long gap = now - lastArrival;
                        gaps[(int) Math.min(BUCKETS - 1, gap / BUCKET_NANOS)]++;
                        maxGap = Math.max(gap, maxGap);
                        gapCount++;
                        for (int i = 0; i < stalls.length; i++) {
                            Stall stall = stalls[i];
                            if (stall.start != 0 && stall.start <= now && lastArrival < stall.end) {
                                stallGaps[i] = Math.max(stallGaps[i], gap);
                            }
                        }
                        int skipped = (seq - lastSequence - 1) & 0xffff;
                        if (skipped < 32768) {
                            sequenceGaps += skipped;
                        }
                    }
                    lastArrival = now;
                    lastSequence = seq;
                }
            }
        }

        @Override public void close() throws Exception {
            try {
                session.close();
            } finally {
                try { rtp.close(); } finally { rtcp.close(); }
            }
        }
    }

    private static InetSocketAddress loopback(int port) {
        return new InetSocketAddress("127.0.0.1", port);
    }

    private static String sdp(int port, int format) {
        return ("v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=media-core-bench\r\n"
                + "c=IN IP4 127.0.0.1\r\nt=0 0\r\nm=audio %d RTP/AVP %d\r\n"
                + "a=rtpmap:%d %s/8000\r\na=ptime:20\r\na=sendrecv\r\n")
                .formatted(port, format, format, format == 0 ? "PCMU" : "PCMA");
    }

    private static Object field(Object target, String name) throws Exception {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                var field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException missing) {
                // Check the superclass.
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Task task(int queue, Runnable action) {
        return new Task() {
            @Override public int getQueueNumber() { return queue; }
            @Override public long perform() {
                action.run();
                return 0;
            }
        };
    }

    private static void criticalQueueProbe() throws Exception {
        var scheduler = new PriorityQueueScheduler(new WallClock());
        var ran = new CountDownLatch(1);

        scheduler.start();
        scheduler.submit(task(PriorityQueueScheduler.RECEIVER_QUEUE, ran::countDown),
                PriorityQueueScheduler.RECEIVER_QUEUE);
        boolean executed = ran.await(600, TimeUnit.MILLISECONDS);
        System.out.printf("CRITICAL cpu=%d marker_executed=%s%n",
                Runtime.getRuntime().availableProcessors(), executed);
        scheduler.stop();
        if (!executed) throw new AssertionError("Critical marker not executed");
    }

    public static void main(String[] args) throws Exception {
        try {
            run(args);
            // The benchmark records lingering Media Core threads before exiting its isolated JVM.
            System.exit(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void run(String[] args) throws Exception {
        if (args[0].equals("critical")) {
            criticalQueueProbe();
            return;
        }
        int count = Integer.parseInt(args[0]);
        int shardCount = Integer.parseInt(args[1]);
        int measureSeconds = Integer.parseInt(args[2]);
        int injections = args.length > 3 ? Integer.parseInt(args[3]) : 0;
        if (injections < 0 || injections > 30 || measureSeconds < 2 + injections) {
            throw new IllegalArgumentException("Injections must fit the measurement window");
        }
        Stall[] stalls = new Stall[injections];
        Arrays.setAll(stalls, index -> new Stall());
        var properties = new GatewayProperties(null,
                new GatewayProperties.Media("127.0.0.1", "127.0.0.1", 47000, 47399, 50, 30, false, shardCount), null);
        var metrics = new SimpleMeterRegistry();
        var runtime = new MediaCoreRuntime(properties, metrics);
        List<Peer> peers = new ArrayList<>();
        runtime.start();
        try (Selector io = Selector.open()) {
            PriorityQueueScheduler scheduler = runtime.shards().get(0).scheduler();
            List<?> selectors = (List<?>) field(field(runtime, "udpManager"), "selectors");
            Map<Integer, Integer> rtpLoad = new TreeMap<>();
            Map<Integer, Integer> rtcpLoad = new TreeMap<>();
            for (int i = 0; i < count; i++) {
                Peer peer = new Peer(runtime, io, i, shardCount, 200);
                peers.add(peer);
                Object audio = field(peer.session, "channel");
                for (var channel : Map.of("rtpChannel", rtpLoad, "rtcpChannel", rtcpLoad).entrySet()) {
                    SelectionKey key = (SelectionKey) field(field(audio, channel.getKey()), "selectionKey");
                    int index = selectors.indexOf(key.selector());
                    if (index < 0) throw new IllegalStateException("Expected runtime selector");
                    channel.getValue().merge(index, 1, Integer::sum);
                }
            }
            System.out.printf("SHARDS cpu=%d calls=%d shards=%s workers=%d selectors=%d rtp=%s rtcp=%s%n",
                    Runtime.getRuntime().availableProcessors(), count,
                    runtime.shards().stream().map(shard -> shard.occupied().get()).toList(),
                    runtime.shards().stream().mapToInt(shard -> shard.scheduler().getPoolSize()).sum(),
                    selectors.size(), rtpLoad, rtcpLoad);
            if (count >= selectors.size() && (rtpLoad.size() != selectors.size()
                    || rtcpLoad.size() != selectors.size()
                    || java.util.Collections.max(rtpLoad.values()) - java.util.Collections.min(rtpLoad.values()) > 1
                    || java.util.Collections.max(rtcpLoad.values()) - java.util.Collections.min(rtcpLoad.values()) > 1)) {
                throw new AssertionError("Selector registrations are uneven");
            }

            byte[] pcm = new byte[320];
            for (int i = 0; i < 160; i++) {
                short value = (short) (10000 * Math.sin(2 * Math.PI * 800 * i / 8000));
                pcm[i * 2] = (byte) value;
                pcm[i * 2 + 1] = (byte) (value >>> 8);
            }
            for (Peer peer : peers) {
                for (int i = 0; i < 16; i++) {
                    if (!peer.session.offerPcm(1, pcm)) throw new IllegalStateException("Offer refused");
                }
            }

            long origin = System.nanoTime();
            long start = origin + 1_600 * MS;
            long finish = start + measureSeconds * 1000 * MS;
            String recordings = System.getProperty("media.recordings");
            if (injections > 0 && recordings != null) {
                for (Peer peer : peers) {
                    if (peer.id < 2) {
                        peer.recordedPcm = new byte[16_000 * 2];
                        peer.recordStart = start + 400 * MS;
                    }
                }
            }
            long due = origin;
            long maxSendLateness = 0;
            int frame = 0;
            boolean measuring = false;
            int scheduled = 0;
            var threadMx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
            var osMx = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
            var threads = Arrays.stream(threadMx.getThreadInfo(threadMx.getAllThreadIds()))
                    .filter(info -> info != null && (info.getThreadName().startsWith("media-shard-")
                            || info.getThreadName().startsWith("service-scheduler-")))
                    .toList();
            long[] threadIds = threads.stream().mapToLong(info -> info.getThreadId()).toArray();
            long[] cpuStart = null;
            long processCpuStart = 0;
            long nextResourceSample = start;
            long nextProgress = start + TimeUnit.MINUTES.toNanos(1);
            long peakHeap = 0;
            int peakThreads = 0;
            ByteBuffer buffer = ByteBuffer.allocate(2048);
            while (System.nanoTime() < finish) {
                long now = System.nanoTime();
                if (!measuring && now >= start) {
                    measuring = true;
                    cpuStart = threadMx.getThreadCpuTime(threadIds);
                    processCpuStart = osMx.getProcessCpuTime();
                }
                if (now >= nextResourceSample) {
                    long heap = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
                    peakHeap = Math.max(peakHeap, heap);
                    peakThreads = Math.max(peakThreads, threadMx.getThreadCount());
                    nextResourceSample += TimeUnit.SECONDS.toNanos(1);
                }
                if (now >= nextProgress) {
                    System.out.printf("PROGRESS seconds=%d/%d sent_frames=%d%n",
                            (now - start) / (1_000 * MS), measureSeconds,
                            peers.stream().mapToInt(peer -> peer.sent).sum());
                    nextProgress += TimeUnit.MINUTES.toNanos(1);
                }
                if (scheduled < injections && now >= start + (scheduled + 1L) * 1_000 * MS) {
                    int ordinal = scheduled++;
                    Stall stall = stalls[ordinal];
                    scheduler.submit(task(PriorityQueueScheduler.MIXER_MIX_QUEUE, () -> {
                        stall.start = System.nanoTime();
                        long end = stall.start + 120 * MS;
                        while (System.nanoTime() < end) LockSupport.parkNanos(end - System.nanoTime());
                        stall.end = System.nanoTime();
                        System.out.printf("INJECT id=%d mixer_stall_ms=%.2f thread=%s%n",
                                ordinal + 1, (stall.end - stall.start) / (double) MS, Thread.currentThread().getName());
                    }), PriorityQueueScheduler.MIXER_MIX_QUEUE);
                }
                if (now >= due) {
                    if (measuring) maxSendLateness = Math.max(maxSendLateness, now - due);
                    for (Peer peer : peers) {
                        peer.send(frame);
                        if (!peer.session.offerPcm(1, pcm)) throw new AssertionError("Downlink input refused");
                    }
                    frame++;
                    due += TICK;
                }
                io.select(1);
                for (SelectionKey key : io.selectedKeys()) ((Peer) key.attachment()).read(buffer, measuring, stalls);
                io.selectedKeys().clear();
            }

            long[] cpuEnd = threadMx.getThreadCpuTime(threadIds);
            long processCpuEnd = osMx.getProcessCpuTime();
            int hottest = 0;
            double seconds = measureSeconds * 1e9;
            for (int i = 1; i < cpuEnd.length; i++) {
                if (cpuEnd[i] - cpuStart[i] > cpuEnd[hottest] - cpuStart[hottest]) hottest = i;
            }
            System.out.printf("CPU calls=%d process_core_equivalents=%.2f busiest_thread=%s core_fraction=%.2f%n",
                    count, (processCpuEnd - processCpuStart) / seconds, threads.get(hottest).getThreadName(),
                    (cpuEnd[hottest] - cpuStart[hottest]) / seconds);

            Thread.sleep(80); // Let the UDP selectors consume the final uplink batch.
            long[] allGaps = new long[BUCKETS];
            long samples = 0;
            long longestGap = 0;
            long sent = 0, rtpIn = 0, callbacks = 0, rtpOut = 0;
            int seqGaps = 0, affected = 0;
            double worstCallP95 = 0;
            for (Peer peer : peers) {
                if (peer.maxGap > 80 * MS) affected++;
                worstCallP95 = Math.max(worstCallP95, percentile(peer.gaps, peer.gapCount, .95));
                samples += peer.gapCount;
                longestGap = Math.max(longestGap, peer.maxGap);
                for (int bucket = 0; bucket < allGaps.length; bucket++) allGaps[bucket] += peer.gaps[bucket];
                sent += peer.sent;
                rtpIn += peer.session.receivedRtpPackets();
                callbacks += peer.callbacks.get();
                rtpOut += peer.received;
                seqGaps += peer.sequenceGaps;
            }
            long protectedWorst = 0;
            int isolated = 0;
            for (int i = 0; i < stalls.length; i++) {
                int impacted = 0;
                int outside = 0;
                for (Peer peer : peers) {
                    boolean protectedCall = peer.shard != 0;
                    if (peer.stallGaps[i] > 80 * MS) {
                        impacted++;
                        if (protectedCall) outside++;
                    }
                    if (protectedCall) protectedWorst = Math.max(protectedWorst, peer.stallGaps[i]);
                    System.out.printf("STALL_CALL id=%d call=%d shard=%d gap_ms=%.2f%n",
                            i + 1, peer.id, peer.shard, peer.stallGaps[i] / (double) MS);
                }
                if (stalls[i].end != Long.MAX_VALUE && outside == 0 && impacted > 0) isolated++;
                System.out.printf("STALL id=%d impacted=%d outside=%d%n", i + 1, impacted, outside);
            }
            if (injections > 0) {
                if (recordings != null) {
                    Path destination = Files.createDirectories(Path.of(recordings));
                    for (Peer peer : peers) {
                        if (peer.recordedPcm != null) {
                            writeWave(destination.resolve("shard-" + peer.shard + "-call-" + peer.id + ".wav"),
                                    peer.recordedPcm);
                        }
                    }
                }
                System.out.printf("ISOLATION shards=%d isolated=%d expected=%d outside_max_ms=%.2f%n",
                        shardCount, isolated, injections, protectedWorst / (double) MS);
                if (isolated != injections) throw new AssertionError("Fault isolation failed");
            }
            double drops = metrics.get("speech.gateway.media.callback.drops").counter().count();
            System.out.printf("RESULT calls=%d sec=%d sent_in=%d core_in=%d callbacks=%d peer_out=%d "
                            + "out_seq_gaps=%d rx_gap_p95_ms=%.2f worst_call_p95_ms=%.2f rx_gap_p99_ms=%.2f rx_gap_p999_ms=%.2f "
                            + "rx_gap_max_ms=%.2f calls_gap_gt80ms=%d peer_send_late_max_ms=%.2f callback_drops=%.0f%n",
                    count, measureSeconds, sent, rtpIn, callbacks, rtpOut, seqGaps, percentile(allGaps, samples, .95),
                    worstCallP95, percentile(allGaps, samples, .99), percentile(allGaps, samples, .999),
                    longestGap / (double) MS, affected,
                    maxSendLateness / (double) MS, drops);
            System.out.printf("RESOURCES peak_heap_mib=%.2f peak_threads=%d%n",
                    peakHeap / (1024.0 * 1024), peakThreads);
            if (sent != rtpIn || seqGaps != 0 || samples < count * (measureSeconds * 50L - 5)) {
                throw new AssertionError("RTP accounting failed");
            }
            if (injections == 0 && (percentile(allGaps, samples, .99) > 35
                    || percentile(allGaps, samples, .999) > 50)) {
                throw new AssertionError("RTP timing gates failed");
            }
        } finally {
            for (Peer peer : peers) peer.close();
            runtime.stop();
            metrics.close();
        }
        Thread.sleep(200);
        Map<String, Integer> lingering = new TreeMap<>();
        for (var entry : Thread.getAllStackTraces().entrySet()) {
            Thread thread = entry.getKey();
            if (!thread.isDaemon() && thread.getName().startsWith("media-shard-")) {
                var trace = Arrays.stream(entry.getValue())
                        .filter(frame -> frame.getClassName().contains("ConcurrentCyclicFIFO"))
                        .findFirst();
                String pool = thread.getName().contains("-critical") ? "critical" : "normal";
                lingering.merge(pool + "/" + thread.getState() + "/" + trace.isPresent(), 1, Integer::sum);
            }
        }
        System.out.printf("STOP calls=%d lingering_scheduler_threads_200ms_after_stop=%s%n", count, lingering);
        if (!lingering.isEmpty()) throw new AssertionError("Scheduler threads leaked");
    }

    private static double percentile(long[] histogram, long total, double quantile) {
        if (total == 0) return Double.NaN;
        long threshold = (long) Math.ceil(total * quantile);
        long cumulative = 0;
        for (int i = 0; i < histogram.length; i++) {
            cumulative += histogram[i];
            if (cumulative >= threshold) return (i + 1) * BUCKET_NANOS / (double) MS;
        }
        throw new IllegalStateException("Histogram count mismatch");
    }

    private static int decodeG711(int value, int format) {
        if (format == 0) {
            value ^= 255;
            int magnitude = (((value & 15) * 8 + 132) << ((value >>> 4) & 7)) - 132;
            return (value & 128) == 0 ? magnitude : -magnitude;
        }
        value ^= 85;
        int exponent = (value >>> 4) & 7;
        int magnitude = (value & 15) * 16;
        magnitude = exponent == 0 ? magnitude + 8 : (magnitude + 264) << (exponent - 1);
        return (value & 128) == 0 ? -magnitude : magnitude;
    }

    private static void writeWave(Path path, byte[] pcm) throws Exception {
        ByteBuffer wave = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        wave.putInt(0x46464952).putInt(36 + pcm.length).putInt(0x45564157);
        wave.putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 1);
        wave.putInt(8_000).putInt(16_000).putShort((short) 2).putShort((short) 16);
        wave.putInt(0x61746164).putInt(pcm.length).put(pcm);
        Files.write(path, wave.array());
    }
}
