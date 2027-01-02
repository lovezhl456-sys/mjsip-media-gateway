"""检查进程实际返回的通话、采样与故障结果。单独的退出码 0 不能证明子场景都运行过。"""

from __future__ import annotations

import json

from .suites import IncompleteBuild

SCENARIOS = ("control", "transfer", "mute", "plugin-controls")


def verify(name: str, output: str) -> None:
    lines = [line for line in output.splitlines() if line.startswith("{")]
    if name not in SCENARIOS or len(lines) != 1:
        raise IncompleteBuild(f"缺少独立回环记录 {name}")
    row = json.loads(lines[0])[name]
    if name == "control":
        required = {
            "hold",
            "resumeCall",
            "play",
            "pausePlayback",
            "resumePlayback",
            "stop",
            "setMute",
            "bridge",
            "unbridge",
            "hangup",
        }
        ok = (
            row["legs"] == 2
            and not row["remaining"]
            and required <= set(row["commands"])
            and 200 <= row["pauseMs"] <= 800
        )
    elif name == "transfer":
        ok = (row["attempts"], row["legs"], row["remaining"]) == (3, 4, 0) and min(
            row["callerHeard"], row["seatHeard"]
        ) >= 10
    elif name == "mute":
        ok = all(
            row[k]["muted"] == 0 and min(row[k]["resumed"], row[k]["bound"]) >= 30
            for k in ("input", "output")
        )
    else:
        readings, results = row["observations"], row["recoveries"]
        all_samples = [(r["metric"], r["query_during_playback"]) for r in readings]
        faults = [(r["callback"], r["type"]) for r in results]
        ok = (
            all_samples
            == [
                ("normal", True),
                ("slow", False),
                ("slow", True),
                ("slow", True),
                ("slow", False),
                ("fail", True),
            ]
            and faults
            == [
                ("none", "none"),
                ("suspend", "runtime"),
                ("resume", "runtime"),
                ("suspend", "state"),
                ("resume", "state"),
            ]
            and all(
                min(r["before"], r["after"]) >= 12 and r["generation"] >= 3
                for r in results
            )
            and all(
                r["frames"] == 25
                and r["max_ms"] < 180
                and not r["remaining"]
                and (
                    not r["query_during_playback"]
                    or (r["read"]["http"], r["read"]["lines"]) == (200, 2)
                )
                for r in readings
            )
        )
    if not ok:
        raise IncompleteBuild(f"控制回环证据不完整 {name}")
    print(name, json.dumps(row, ensure_ascii=False))
