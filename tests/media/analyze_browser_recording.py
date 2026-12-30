"""Find audible-level gaps in a synthetic-tone browser playback recording."""
import array
import json
from pathlib import Path
import statistics
import subprocess
import sys
import wave

EDGE_SECONDS = 0.6
WINDOW_SECONDS = 0.005
LEVEL_FRACTION = 0.10
REVIEW_GAP_SECONDS = 0.04


def analyze(run):
    staging = run / "routine-recordings"
    review = run / "review-recordings"
    raw = staging / "browser-stereo.webm"
    output = staging / "browser-stereo.wav"
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", str(raw),
                    "-c:a", "pcm_s16le", str(output)], check=True)
    with wave.open(str(output), "rb") as wav:
        assert wav.getnchannels() == 2 and wav.getsampwidth() == 2
        rate, frames = wav.getframerate(), wav.getnframes()
        pcm = array.array("h")
        pcm.frombytes(wav.readframes(frames))
    width = round(rate * WINDOW_SECONDS)
    start = round(EDGE_SECONDS * rate)
    end = frames - start
    windows = []
    for first in range(start, end - width, width):
        right = pcm[2 * first + 1:2 * (first + width):2]
        left = pcm[2 * first:2 * (first + width):2]
        windows.append((first, max(map(abs, left)), max(map(abs, right))))
    assert windows and statistics.median(row[1] for row in windows) > 1000, "no synthetic uplink"
    level = statistics.median(row[2] for row in windows)
    gaps = []
    begin = None
    for first, _, peak in windows:
        if peak < max(1, level * LEVEL_FRACTION):
            if begin is None:
                begin = first
        elif begin is not None:
            gaps.append((begin / rate, first / rate))
            begin = None
    if begin is not None:
        gaps.append((begin / rate, end / rate))
    stats = json.loads((run / "playback-stats.json").read_text())
    ranked = sorted(gaps, key=lambda gap: gap[0] - gap[1])
    marked = [{"from_s": a, "to_s": b, "duration_ms": 1000 * (b - a)}
              for a, b in ranked[:5] if b - a >= REVIEW_GAP_SECONDS]
    if level <= 100:
        marked = [{"from_s": EDGE_SECONDS, "to_s": frames / rate - EDGE_SECONDS,
                   "reason": "no sustained downstream tone"}]
    concealments = []
    for before, after in zip(stats, stats[1:]):
        delta = after.get("concealedSamples", 0) - before.get("concealedSamples", 0)
        if delta > 0:
            concealments.append({"from_s": before["offsetMs"] / 1000,
                                 "to_s": min(after["offsetMs"] / 1000, frames / rate),
                                 "concealed_samples": delta,
                                 "reason": "browser-reported concealment"})
    concealments.sort(key=lambda event: -event["concealed_samples"])
    marked.extend(concealments[:max(0, 5 - len(marked))])
    if marked:
        review.mkdir(exist_ok=True)
        target = review / output.name
        output.replace(target)
        with wave.open(str(target), "rb") as wav:
            for index, event in enumerate(marked, start=1):
                first = max(0, round((event["from_s"] - 3) * rate))
                last = min(wav.getnframes(), round((event["from_s"] + 3) * rate))
                wav.setpos(first)
                clip = review / f"browser-event-{index:02d}.wav"
                with wave.open(str(clip), "wb") as excerpt:
                    excerpt.setparams(wav.getparams())
                    excerpt.writeframes(wav.readframes(last - first))
                event["clip"] = clip.name
                event["clip_offset_s"] = event["from_s"] - first / rate
    counters = {}
    if len(stats) > 1:
        for key in ("packetsReceived", "packetsLost", "concealedSamples", "concealmentEvents"):
            if key in stats[0] and key in stats[-1]:
                counters[key] = stats[-1][key] - stats[0][key]
    summary = {"duration_s": frames / rate, "sample_rate": rate, "channels": 2,
               "downstream_median_window_peak": level, "counters": counters,
               "longest_low_level_interval_ms": 1000 * (ranked[0][1] - ranked[0][0]) if ranked else 0,
               "events": marked}
    (run / "playback-analysis.json").write_text(json.dumps(summary, indent=2) + "\n")
    if marked:
        match = [path.name for path in staging.iterdir() if path.is_dir()]
        (run / "events.json").write_text(json.dumps({"events": [], "keep_recording_ids": match}) + "\n")
    # This compressed source and a routine WAV are only staging material.
    raw.unlink()
    output.unlink(missing_ok=True)


if __name__ == "__main__":
    analyze(Path(sys.argv[1]))
