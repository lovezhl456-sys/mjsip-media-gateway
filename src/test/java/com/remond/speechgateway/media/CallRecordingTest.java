package com.remond.speechgateway.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.remond.speechgateway.config.RecordingProperties;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.restcomm.media.core.rtp.RtpPacket;

class CallRecordingTest {
    private static final String PROBE = "probe-1234567890abcdef1234567890abcdef";

    @TempDir
    Path directory;

    @Test
    void browserCaptureRequiresBothOptInsAndAnExactSessionId() {
        var disabled = new RecordingProperties(directory,Set.of());
        var enabled = new RecordingProperties(directory,Set.of(),true);
        assertThat(CallRecording.prepare(disabled,PROBE,true)).isNull();
        assertThat(CallRecording.prepare(enabled,PROBE,false)).isNull();
        assertThat(CallRecording.prepare(enabled,"probe-other",true)).isNull();
        try (var prepared = CallRecording.prepare(enabled,PROBE,true)) {
            assertThat(prepared).isNotNull();
            assertThat(directory.resolve(PROBE)).isDirectory();
        }
    }

    @Test
    void backupWritesOnlyAfterConsentAndNeverOverwritesThePrimary() throws Exception {
        var options = new RecordingProperties(directory,Set.of(),true);
        assertThat(CallRecording.prepare(options,PROBE,false,MediaSessionSpec.RecordingLeg.STANDBY)).isNull();
        try (var first = CallRecording.prepare(options,PROBE,true,MediaSessionSpec.RecordingLeg.PRIMARY);
             var other = CallRecording.prepare(options,PROBE,true,MediaSessionSpec.RecordingLeg.STANDBY)) {
            var a = first.start(ignored -> {});
            var b = other.start(ignored -> {});
            try (a; b) {
                a.received(new PcmPacket(new byte[320],8000,System.nanoTime()));
                b.received(new PcmPacket(new byte[320],8000,System.nanoTime()));
            }
            assertThat(a.finished().get(2,TimeUnit.SECONDS)).isTrue();
            assertThat(b.finished().get(2,TimeUnit.SECONDS)).isTrue();
            assertThat(Files.readString(directory.resolve(PROBE).resolve("capture.json"))).contains("PRIMARY");
            assertThat(Files.readString(directory.resolve("standby").resolve(PROBE).resolve("capture.json"))).contains("STANDBY");
        }
    }

    @Test
    void rejoiningTheSameStandbyPreservesEveryPreviousSegment() throws Exception {
        Path first = CallRecording.newStandbySegment(directory);
        Files.writeString(first.resolve("capture.json"), "earlier");
        Path next = CallRecording.newStandbySegment(directory);
        String pattern = "relay-" + ProcessHandle.current().pid() + "-[0-9a-f]{32}";
        assertThat(next).isNotEqualTo(first);
        assertThat(next.getParent()).isEqualTo(directory);
        assertThat(first.getFileName().toString()).matches(pattern);
        assertThat(next.getFileName().toString()).matches(pattern);
        assertThat(Files.readString(first.resolve("capture.json"))).isEqualTo("earlier");
    }

    @Test
    void recordsOnlySelectedSessionsAndFinalizesSeparateDirections() throws Exception {
        var properties = new RecordingProperties(directory, Set.of(PROBE));
        assertThat(CallRecording.prepare(properties, "another-call")).isNull();

        CallRecording recording;
        try (CallRecording.Prepared prepared = CallRecording.prepare(properties, PROBE)) {
            recording = prepared.start(ignored -> {});
        }
        try (recording) {
            byte[] uplink = new byte[320];
            Arrays.fill(uplink, (byte) 0x03);
            recording.received(new PcmPacket(uplink, 8000, System.nanoTime()));

            byte[] payload = new byte[160];
            Arrays.fill(payload, (byte) 0xaa);
            RtpPacket packet = new RtpPacket(172, false);
            packet.wrap(false, 8, 321, 654, 987, payload, 0, payload.length);
            recording.sent(packet);
        }

        Path output = directory.resolve(PROBE);
        Path status = output.resolve("status.json");
        assertThat(recording.finished().get(2, TimeUnit.SECONDS)).isTrue();
        byte[] bytes = Files.readAllBytes(output.resolve("call.wav"));
        ByteBuffer wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        assertThat(wav.getShort(22)).isEqualTo((short) 2);
        assertThat(wav.getInt(24)).isEqualTo(8000);
        int nonzeroUplink = 0;
        int nonzeroDownlink = 0;
        for (int offset = 44; offset < bytes.length; offset += 4) {
            if (wav.getShort(offset) != 0) {
                assertThat(wav.getShort(offset)).isEqualTo((short) 0x0303);
                nonzeroUplink++;
            }
            if (wav.getShort(offset + 2) != 0) {
                assertThat(wav.getShort(offset + 2)).isEqualTo((short) 32256);
                nonzeroDownlink++;
            }
        }
        assertThat(nonzeroUplink).isEqualTo(160);
        assertThat(nonzeroDownlink).isEqualTo(160);
        assertThat(Files.readString(output.resolve("frames.tsv"))).contains("\t321\t654");
        assertThat(Files.readString(status)).contains("\"complete\":true", "\"dropped_frames\":0");
        assertThat(Files.exists(output.resolve("left.pcm"))).isFalse();
        assertThat(Files.exists(output.resolve("right.pcm"))).isFalse();
    }
}
