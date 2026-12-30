"""Move reviewed evidence out of this run's staging folder, then purge normal audio."""
import csv
import json
from pathlib import Path
import shutil
import sys


def finalize(run):
    review = run / "review-recordings"
    staging = run / "routine-recordings"
    index = run / "events.json"
    if not staging.exists():
        return
    recordings = sorted(path for path in staging.iterdir() if path.is_dir())
    statuses = {}
    events = json.loads(index.read_text()) if index.exists() else {"events": []}
    keep = {event["session_id"] for event in events["events"]}
    keep.update(events.get("keep_recording_ids", []))
    review.mkdir(exist_ok=True)
    for recording in recordings:
        status = recording / "status.json"
        statuses[recording.name] = json.loads(status.read_text()) if status.exists() else {"complete": False}
        if not statuses[recording.name].get("complete"):
            keep.add(recording.name)
        if recording.name not in keep:
            continue
        shutil.move(str(recording), review / recording.name)
    for event in events["events"]:
        directory = review / event["session_id"]
        trace = directory / "frames.tsv"
        if not trace.exists():
            continue
        previous = None
        with trace.open() as file:
            for frame in csv.DictReader(file, delimiter="\t"):
                if frame["direction"] != "sent":
                    continue
                if (int(frame["rtp_sequence"]) == event["rtp_sequence"]
                        and int(frame["rtp_timestamp"]) == event["rtp_timestamp"]
                        and previous and int(previous["rtp_sequence"]) == event["rtp_sequence_before"]):
                    event["gateway_send_gap_ms"] = (int(frame["offset_ns"]) - int(previous["offset_ns"])) / 1e6
                    event["gateway_rtp_timestamp_delta"] = ((int(frame["rtp_timestamp"])
                                                              - int(previous["rtp_timestamp"])) & 0xffffffff)
                    event["gateway_next_audio_s"] = int(frame["wav_sample"]) / 8000
                    event["gateway"] = f"{event['session_id']}/call.wav"
                    break
                previous = frame
    if index.exists():
        index.write_text(json.dumps(events, indent=2) + "\n")
    shutil.rmtree(staging)
    (run / "cleanup.json").write_text(json.dumps({
        "deleted_routine_recordings": len(recordings) - len(keep.intersection(statuses)),
        "retained_gateway_recordings": sorted(keep.intersection(statuses)),
        "complete": sum(status.get("complete", False) for status in statuses.values()),
        "dropped_frames": sum(status.get("dropped_frames", 0) for status in statuses.values()),
        "recordings": statuses,
    }, indent=2) + "\n")


if __name__ == "__main__":
    finalize(Path(sys.argv[1]))
