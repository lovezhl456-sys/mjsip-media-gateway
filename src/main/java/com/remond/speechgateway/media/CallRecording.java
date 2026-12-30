package com.remond.speechgateway.media;

import com.remond.speechgateway.config.RecordingProperties;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import org.restcomm.media.core.rtp.RtpPacket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class CallRecording implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(CallRecording.class);
    private static final int SAMPLE_RATE = 8000;
    private static final long NANOSECONDS_PER_SAMPLE = 125_000;
    private static final int MAX_PENDING_FRAMES = 256;
    private static final long MAX_SAMPLES = (Integer.MAX_VALUE - 44L) / 4;
    private static final byte[] ZEROS = new byte[8192];

    private final Path directory;
    private final MediaSessionSpec.RecordingLeg leg;
    private final long origin = System.nanoTime();
    private final Instant started = Instant.now();
    private final ArrayDeque<Frame> pending = new ArrayDeque<>();
    private final CompletableFuture<Boolean> finished = new CompletableFuture<>();
    private boolean closed;
    private long dropped;

    static Prepared prepare(RecordingProperties options, String sessionId) {
        return prepare(options, sessionId, false);
    }

    static Prepared prepare(RecordingProperties options, String sessionId, boolean browserRequested) {
        return prepare(options,sessionId,browserRequested,MediaSessionSpec.RecordingLeg.SINGLE);
    }

    static Prepared prepare(RecordingProperties options, String sessionId, boolean browserRequested,
            MediaSessionSpec.RecordingLeg leg) {
        // 旧的精确白名单继续生效。网页录音还需要部署开关、来电请求和合法探针名。
        boolean browser = options.browserRequests() && browserRequested
                && sessionId != null && sessionId.matches("probe-[a-f0-9]{32}");
        if (!browser && !options.sessionIds().contains(sessionId)) {
            return null;
        }
        try {
            Path root = Files.createDirectories(options.directory());
            if (leg == MediaSessionSpec.RecordingLeg.STANDBY) {
                if (!browser) return null;
                root = root.resolve("standby");
                if (Files.isSymbolicLink(root)) throw new IOException("Invalid standby recording path");
                Files.createDirectories(root);
                // 同一通再次建立备用连接时保留旧文件。只有本次明确开启恢复的启动器允许多段。
                Path first = root.resolve(sessionId);
                if ("1".equals(System.getenv("DIRECT_PAIR_REARM"))
                        && Files.isDirectory(first, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        && Files.isRegularFile(first.resolve("capture.json"), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    return new Prepared(newStandbySegment(first),leg);
                }
            }
            return new Prepared(Files.createDirectory(root.resolve(sessionId)),leg);
        } catch (IOException | SecurityException error) {
            LOGGER.warn("Unable to open recording for {}", sessionId, error);
            return null;
        }
    }

    // 从坐席多次返回时可能重新使用同一个备用 JVM。分段独立创建，不能覆盖上一次的文件。
    static Path newStandbySegment(Path first) throws IOException {
        String token = java.util.UUID.randomUUID().toString().replace("-", "");
        return Files.createDirectory(first.resolve("relay-" + ProcessHandle.current().pid() + "-" + token));
    }

    static final class Prepared implements AutoCloseable {
        private Path directory;

        private final MediaSessionSpec.RecordingLeg leg;

        private Prepared(Path directory, MediaSessionSpec.RecordingLeg leg) {
            this.directory = directory;
            this.leg = leg;
        }

        CallRecording start(Consumer<CallRecording> register) {
            CallRecording recording = new CallRecording(directory,leg);
            register.accept(recording);
            try {
                recording.start();
            } catch (RuntimeException | Error failure) {
                recording.finished.complete(false);
                throw failure;
            }
            directory = null;
            return recording;
        }

        @Override
        public void close() {
            if (directory != null) {
                try {
                    Files.deleteIfExists(directory);
                } catch (IOException | SecurityException error) {
                    LOGGER.debug("Unable to remove unused recording directory {}", directory, error);
                }
            }
        }
    }

    private CallRecording(Path directory, MediaSessionSpec.RecordingLeg leg) {
        this.leg = leg;
        this.directory = directory;
    }

    private void start() {
        Thread writer = new Thread(this::writeRecording, "gateway-recording-" + directory.getFileName());
        writer.setDaemon(true);
        writer.start();
    }

    CompletableFuture<Boolean> finished() {
        return finished;
    }

    String sessionId() {
        return directory.getFileName().toString();
    }

    void received(PcmPacket packet) {
        offer(new Frame(packet.timestampNs(), false, -1, -1, 0, packet.pcm16le()));
    }

    void sentPcm(byte[] pcm) {
        offer(new Frame(System.nanoTime(), true, -1, -1, -1, pcm));
    }

    void sent(RtpPacket packet) {
        long now = System.nanoTime();
        int type = packet.getPayloadType();
        int length = packet.getPayloadLength();
        if ((type != 0 && type != 8) || length < 1 || length > 160) {
            return;
        }
        byte[] payload = new byte[length];
        packet.getPayload(payload);
        offer(new Frame(now, true, packet.getSeqNumber(), packet.getTimestamp(), type, payload));
    }

    private synchronized void offer(Frame frame) {
        if (closed) {
            return;
        }
        if (pending.size() >= MAX_PENDING_FRAMES) {
            dropped++;
            return;
        }
        pending.addLast(frame);
        notifyAll();
    }

    private synchronized Frame next() throws InterruptedException {
        while (!closed && pending.isEmpty()) {
            wait();
        }
        return pending.pollFirst();
    }

    @Override
    public synchronized void close() {
        closed = true;
        notifyAll();
    }

    private void writeRecording() {
        Path left = directory.resolve("left.pcm");
        Path right = directory.resolve("right.pcm");
        Path temporary = directory.resolve("call.wav.part");
        long[] samples = new long[2];
        boolean complete = false;
        try {
            try (OutputStream uplink = new BufferedOutputStream(Files.newOutputStream(left));
                    OutputStream downlink = new BufferedOutputStream(Files.newOutputStream(right));
                    BufferedWriter events = Files.newBufferedWriter(directory.resolve("frames.tsv"))) {
                events.write("direction\toffset_ns\twav_sample\trtp_sequence\trtp_timestamp\n");
                boolean paired = leg != MediaSessionSpec.RecordingLeg.SINGLE;
                if (paired) {
                    String batch = System.getenv("DIRECT_PAIR_RUN");
                    if (batch == null || !batch.matches("[a-f0-9]{32}")) batch = "";
                    String name = directory.getFileName().toString();
                    String segment = leg == MediaSessionSpec.RecordingLeg.STANDBY
                            && name.matches("relay-[0-9]+-[a-f0-9]{32}") ? name : "";
                    Files.writeString(directory.resolve("capture.json"), """
                            {"started_utc":"%s","origin_monotonic_ns":%d,"leg":"%s","process":%d,"run":"%s","segment":"%s"}
                            """.formatted(started,origin,leg,ProcessHandle.current().pid(),batch,segment));
                }
                Frame frame;
                while ((frame = next()) != null) {
                    int channel = frame.sent() ? 1 : 0;
                    long offset = Math.max(0, frame.at() - origin);
                    long start = Math.max(samples[channel], (offset + NANOSECONDS_PER_SAMPLE / 2)
                            / NANOSECONDS_PER_SAMPLE);
                    byte[] pcm = frame.sent() && frame.payloadType() >= 0 ? G711.decode(frame.data(), frame.payloadType()) : frame.data();
                    if (start + pcm.length / 2 > MAX_SAMPLES) {
                        throw new IOException("Recording exceeds WAV size limit");
                    }
                    OutputStream track = frame.sent() ? downlink : uplink;
                    pad(track, 2 * (start - samples[channel]));
                    track.write(pcm);
                    samples[channel] = start + pcm.length / 2;
                    events.write((frame.sent() ? "sent" : "received") + "\t" + offset + "\t" + start
                            + "\t" + frame.sequence() + "\t" + frame.rtpTimestamp() + "\n");
                    // 仅双实例在独立录音线程按帧送到操作系统。骤停时不宣称尾部完整。
                    if (paired) {
                        track.flush();
                        events.flush();
                    }
                }
            }
            interleave(left, right, temporary, Math.max(samples[0], samples[1]));
            Files.move(temporary, directory.resolve("call.wav"));
            complete = dropped == 0;
        } catch (IOException | RuntimeException error) {
            LOGGER.warn("Recording failed for {}", directory.getFileName(), error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } finally {
            close();
            boolean statusWritten = false;
            try {
                Files.deleteIfExists(left);
                Files.deleteIfExists(right);
                Files.deleteIfExists(temporary);
                Files.writeString(directory.resolve("status.json"), """
                        {"started_utc":"%s","origin_monotonic_ns":%d,"dropped_frames":%d,"complete":%s}
                        """.formatted(started, origin, dropped, complete));
                statusWritten = true;
            } catch (IOException error) {
                LOGGER.warn("Unable to finalize recording for {}", directory.getFileName(), error);
            } finally {
                finished.complete(statusWritten && complete);
            }
        }
    }

    private static void pad(OutputStream stream, long bytes) throws IOException {
        while (bytes > 0) {
            int count = (int) Math.min(bytes, ZEROS.length);
            stream.write(ZEROS, 0, count);
            bytes -= count;
        }
    }

    private static void interleave(Path left, Path right, Path result, long samples) throws IOException {
        int dataBytes = Math.toIntExact(samples * 4);
        try (var uplink = new BufferedInputStream(Files.newInputStream(left));
                var downlink = new BufferedInputStream(Files.newInputStream(right));
                var output = new BufferedOutputStream(Files.newOutputStream(result))) {
            ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            header.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + dataBytes)
                    .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16)
                    .putShort((short) 1).putShort((short) 2)
                    .putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 4)
                    .putShort((short) 4).putShort((short) 16)
                    .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(dataBytes);
            output.write(header.array());

            byte[] l = new byte[8192];
            byte[] r = new byte[8192];
            byte[] stereo = new byte[16384];
            while (samples > 0) {
                int count = (int) Math.min(samples, l.length / 2);
                int leftCount = uplink.readNBytes(l, 0, count * 2);
                int rightCount = downlink.readNBytes(r, 0, count * 2);
                for (int i = 0; i < count * 2; i += 2) {
                    stereo[i * 2] = i < leftCount ? l[i] : 0;
                    stereo[i * 2 + 1] = i < leftCount ? l[i + 1] : 0;
                    stereo[i * 2 + 2] = i < rightCount ? r[i] : 0;
                    stereo[i * 2 + 3] = i < rightCount ? r[i + 1] : 0;
                }
                output.write(stereo, 0, count * 4);
                samples -= count;
            }
        }
    }

    private record Frame(long at, boolean sent, int sequence, long rtpTimestamp, int payloadType, byte[] data) {}
}
