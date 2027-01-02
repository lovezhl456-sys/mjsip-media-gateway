"""一端播放程序自带提示。另一端测试插件的指标回调有三种耗时，观察只读查询是否改变实际到达节拍。"""

from concurrent.futures import ThreadPoolExecutor
import socket
import time

from phone import Phone, wait_until, sessions, tone_frequency
from .fixture import Workspace, command


def timed(read):
    start = time.monotonic()
    code, value = read("/v1/operations/workspace")
    return {
        "duration_ms": round(1000 * (time.monotonic() - start), 2),
        "http": code,
        "lines": len(value.get("lines", [])),
        "samples": sorted(row["acousticStatus"] for row in value.get("lines", [])),
    }


def trial(addr, base, option, query=True):
    api = Workspace(base)
    line, read = api.line, api.read
    result = {"metric": option, "query_during_playback": query}
    with Phone(addr, "9901", response_timeout=6) as primary:
        row = wait_until(line, "等主叫就绪")
        result["before"] = timed(read)
        with Phone(addr, "9907", response_timeout=6):
            wait_until(lambda: len(sessions(base)) == 2, "等两通都接通")
            time.sleep(0.2)
            play = command(row, "play", direction="output", clip="test", mode="ifIdle")
            rc, value = read("/v1/operations/command", play)
            assert rc == 200 and value["state"] == "queued"
            result["play"] = rc
            start = time.monotonic()
            arrivals = []
            with ThreadPoolExecutor(max_workers=1) as thread:
                primary.rtp.settimeout(0.4)
                while len(arrivals) < 25 and time.monotonic() - start < 3.3:
                    try:
                        packet, peer = primary.rtp.recvfrom(3000)
                    except socket.timeout:
                        continue
                    if (
                        peer != primary.remote_rtp
                        or len(packet) != 172
                        or packet[1] & 127 != 0
                    ):
                        continue
                    hz = tone_frequency(packet[12:], primary.codec)
                    if hz is None or not 380 <= hz <= 470:
                        continue
                    arrivals.append(time.monotonic())
                    if query and len(arrivals) == 4:
                        response = thread.submit(timed, read)
                assert len(arrivals) == 25, len(arrivals)
                result["read"] = response.result(timeout=4) if query else None
            deltas = [round((b - a) * 1000, 2) for a, b in zip(arrivals, arrivals[1:])]
            result.update(
                frames=len(arrivals),
                intervals_ms=deltas,
                max_ms=max(deltas),
                elapsed_ms=round(1000 * (arrivals[-1] - arrivals[0]), 2),
            )
        wait_until(lambda: len(sessions(base)) == 1, "等副通话结束")
        result["after"] = timed(read)
    wait_until(lambda: not sessions(base), "等全部释放")
    result["remaining"] = len(sessions(base))
    assert result["remaining"] == 0
    # 使用首段 25 帧。容忍共享机器短时调度抖动，能检出 550 ms 的整段停顿。
    assert result["max_ms"] < 180 and result["elapsed_ms"] < 800, result
    if query:
        reply = result["read"]
        assert (reply["http"], reply["lines"]) == (200, 2), result
        status = {"slow": "pending", "fail": "failed", "normal": "ok"}[option]
        assert sorted(["ok", status]) == reply["samples"], result
        assert reply["duration_ms"] < 450, result
    return result
