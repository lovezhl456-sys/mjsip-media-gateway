"""Retain reproducible audio evidence from a SIP load run."""
import array
import json
import struct
import wave
from dataclasses import dataclass

from phone_timing import decode

RATE = 8000
RECORD = struct.Struct("<QHI160s")
REVIEW_GAP_NS = 40_000_000


@dataclass(frozen=True)
class Gap:
    elapsed: int
    previous: int
    current: int
    previous_sequence: int
    sequence: int
    timestamp: int


class CallCapture:
    def __init__(self, session_id, codec):
        self.session_id = session_id
        self.codec = codec
        self.sent = bytearray()
        self.received = bytearray()
        self.previous = None
        self.worst = []
        self.large_gaps = 0

    def add(self, sent, now, packet, voiced=False):
        sequence, timestamp = struct.unpack_from("!HI", packet, 2)
        (self.sent if sent else self.received).extend(RECORD.pack(now, sequence, timestamp, packet[12:]))
        if not voiced:
            return
        if self.previous:
            previous, previous_sequence = self.previous
            elapsed = now - previous
            self.large_gaps += elapsed >= REVIEW_GAP_NS
            if len(self.worst) < 5 or elapsed > self.worst[-1].elapsed:
                self.worst.append(Gap(elapsed, previous, now, previous_sequence, sequence, timestamp))
                self.worst.sort(key=lambda gap: -gap.elapsed)
                del self.worst[5:]
        self.previous = now, sequence

    def write_wav(self, output, wanted):
        origin = min(RECORD.unpack_from(track, 0)[0] for track in (self.sent, self.received) if track)
        table = [struct.pack("<h", decode(value, self.codec)) for value in range(256)]
        tracks = []
        timeline = []
        points = {}
        before = set(wanted.values())
        for channel, data in enumerate((self.sent, self.received)):
            track = bytearray()
            starts = {}
            for now, seq, timestamp, payload in RECORD.iter_unpack(data):
                sample = max(len(track) // 2, round((now - origin) * RATE / 1_000_000_000))
                if channel == 1:
                    if now in wanted:
                        points[now] = (sample, starts.get(wanted[now], sample))
                    if now in before:
                        starts[now] = sample + 160
                direction = "received" if channel else "sent"
                timeline.append(f"{direction}\t{now - origin}\t{sample}\t{seq}\t{timestamp}\n")
                track.extend(bytes(sample * 2 - len(track)))
                track.extend(b"".join(table[value] for value in payload))
            tracks.append(track)
        width = max(map(len, tracks))
        stereo = array.array("h", [0]) * width
        for channel, track in enumerate(tracks):
            pcm = array.array("h")
            pcm.frombytes(track)
            stereo[channel:len(pcm) * 2:2] = pcm
        with wave.open(str(output), "wb") as wav:
            wav.setparams((2, 2, RATE, 0, "NONE", "not compressed"))
            wav.writeframes(stereo.tobytes())
        with output.with_suffix(".tsv").open("w") as trace:
            trace.write("direction\toffset_ns\twav_sample\trtp_sequence\trtp_timestamp\n")
            trace.writelines(timeline)
        return points


def retain_evidence(calls, output):
    """Keep the five longest intervals above threshold and no routine load audio."""
    ranked = sorted(((gap, call) for call in calls for gap in call.capture.worst),
                    key=lambda item: -item[0].elapsed)[:5]
    selected = [(rank, gap, call) for rank, (gap, call) in enumerate(ranked, start=1)
                if gap.elapsed >= REVIEW_GAP_NS]
    rows = []
    for call in {item[2] for item in selected}:
        name = call.capture.session_id
        events = [(rank, gap) for rank, gap, owner in selected if owner is call]
        full = output / f"{name}-caller-timing.wav"
        points = call.capture.write_wav(full, {gap.current: gap.previous for _, gap in events})
        with wave.open(str(full), "rb") as wav:
            for rank, gap in events:
                received, previous_end = points[gap.current]
                start = max(0, previous_end - 3 * RATE)
                end = min(wav.getnframes(), previous_end + 3 * RATE)
                wav.setpos(start)
                clip = output / f"event-{rank:02d}-{name}.wav"
                with wave.open(str(clip), "wb") as excerpt:
                    excerpt.setparams(wav.getparams())
                    excerpt.writeframes(wav.readframes(end - start))
                rows.append({
                    "rank": rank, "session_id": name, "call_id": call.phone.call_id,
                    "codec": call.phone.codec, "rtp_sequence_before": gap.previous_sequence,
                    "rtp_sequence": gap.sequence, "rtp_timestamp": gap.timestamp,
                    "receive_gap_ms": gap.elapsed / 1_000_000,
                    "audio_gap_start_s": previous_end / RATE,
                    "next_audio_s": received / RATE,
                    "clip_gap_start_s": (previous_end - start) / RATE,
                    "full": full.name, "clip": clip.name,
                })
    output.parent.joinpath("events.json").write_text(json.dumps({
        "large_gaps": sum(call.capture.large_gaps for call in calls),
        "largest_observed_ms": [gap.elapsed / 1_000_000 for gap, _ in ranked],
        "events": sorted(rows, key=lambda row: row["rank"]),
    }, indent=2) + "\n")
