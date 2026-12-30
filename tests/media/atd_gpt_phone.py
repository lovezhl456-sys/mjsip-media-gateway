#!/usr/bin/env python3
"""向已启动的本机隔离 9989 逐题拨号。只使用固定 WAV，不根据模型输出移动第二问或延长窗口。

清单采用 JSON 行。例 {"id":"A1","wav":"call.wav","cue_ms":6800,"end_ms":8600,
"window_ms":20000,"codec":"PCMA"}。时间从整段来电首帧算起，含前导静音。
也可以用 first_wav、second_wav、first_at_ms、second_at_ms 合成固定输入。
--arm 和 --policy 记录操作者给定的组别和配置摘要，实际策略由隔离 JVM 启动时设置。
"""
from __future__ import annotations

import argparse
import http.client
import json
import os
from pathlib import Path
import re
import selectors
import struct
import subprocess
import threading
import time

from atd.phone_evidence import assess, relative, trace_line
from atd.phone_samples import digest, label, manifest
from phone import Phone, wait_until

HOST = "127.0.0.1"


def local(port, route):
    """固定回环，禁用 HTTP 代理与重定向，不读取网关凭据。"""
    conn = http.client.HTTPConnection(HOST, port, timeout=2)
    try:
        conn.request("GET", route)
        response = conn.getresponse()
        if response.status != 200:
            raise RuntimeError("本机健康检查未通过")
        if route in ("/v1/sessions", "/health"):
            return json.loads(response.read(131072))
        return response.status
    finally:
        conn.close()


def idle(args):
    detector = local(args.detector_port, "/health")
    return (detector.get("protocol") == "atd-detector/1" and detector.get("ok") is True
            and detector.get("sessions") == 0 and not detector.get("draining")
            and local(args.http_port, "/v1/sessions") == [])


class ProbeLog:
    def __init__(self, path):
        self.path = path
        self.position = path.stat().st_size
        self.events = []
        self.channel = None
        self.seen_ns = None

    def read(self):
        with self.path.open("rb") as source:
            source.seek(self.position)
            for line in iter(source.readline, b""):
                if not line.endswith(b"\n"):
                    break
                self.position += len(line)
                if not line.startswith((b"ATD_PROBE ", b"ATD_TIMING ")):
                    continue
                event = trace_line(line.decode("ascii", errors="replace"))
                if not event:
                    continue
                if event["kind"] == "ready":
                    if self.channel is not None:
                        raise RuntimeError("隔离实例出现多通电话")
                    self.channel = event["channel"]
                    self.seen_ns = time.monotonic_ns()
                self.events.append(event)
        return [e for e in self.events if self.channel is None or e["channel"] == self.channel]

    def ready(self):
        events = self.read()
        if any(event["kind"] == "failed" for event in events):
            raise RuntimeError("Java 会话未就绪")
        return self.channel is not None


class Capture:
    """由 Phone 唯一发包线程一次排入整段输入。接收线程永远不触发第二问。"""
    def __init__(self, item, extend_ms=0):
        self.item = item
        self.duration = item.window + extend_ms
        self.frames = tuple((8 if item.codec == "PCMA" else 0, item.encoded[n:n+160], 0)
                            for n in range(0, len(item.encoded), 160))
        self.armed = threading.Event()
        self.loaded = False
        self.first_ns = None
        self.tx, self.rx = [], []
        self.rejected = 0
        self.finished = False

    def arm(self, pending):
        self.pending = pending
        self.armed.set()

    def sent(self, at, payload):
        if not self.armed.is_set():
            return
        if not self.loaded:
            self.pending.extend(self.frames)
            self.loaded = True
            return
        at_ns = round(at * 1e9)
        if self.first_ns is None:
            self.first_ns = at_ns
        if at_ns - self.first_ns < self.duration*1e6:
            self.tx.append((round((at_ns-self.first_ns)/1e6, 3), payload))

    def collect(self, phone):
        deadline = time.monotonic_ns() + 2_000_000_000
        with selectors.DefaultSelector() as poll:
            poll.register(phone.rtp, selectors.EVENT_READ)
            while True:
                if self.first_ns is not None:
                    deadline = self.first_ns + round(self.duration * 1e6)
                remaining = (deadline-time.monotonic_ns())/1e9
                if remaining <= 0:
                    if self.first_ns is None:
                        raise TimeoutError("未启动输入时钟")
                    self.finished = True
                    return
                if not poll.select(min(remaining, .02)):
                    continue
                packet, source = phone.rtp.recvfrom(4096)
                at = time.monotonic_ns()
                if self.first_ns is None or at < self.first_ns or at >= self.first_ns + self.duration*1e6:
                    continue
                if (source != phone.remote_rtp or len(packet) != 172 or packet[0] != 0x80
                        or packet[1] & 0x7f != phone.payload_type):
                    self.rejected += 1
                    continue
                sequence, timestamp = struct.unpack_from(">HI", packet, 2)
                self.rx.append((round((at-self.first_ns)/1e6, 3), sequence, timestamp, packet[12:]))


def policy_metadata(path):
    if path is None:
        return {}
    data = path.read_bytes()
    # 仅公开与实验相关的布尔参数，其他指令、环境和凭据均不得写入报告。
    switches = [s for s in data.decode().split()
                if re.fullmatch(r"-Dmjsip\.atd\.[a-zA-Z]{1,48}=(?:true|false)", s)]
    return {"args": switches, "policy_sha256": digest(data)}


def one(args, item, prefix):
    capture = Capture(item, args.extend_ms)
    checks, failures = {}, []
    log = None
    released, session_started = False, False
    stage = "preflight"
    try:
        wait_until(lambda: idle(args), "隔离环境未空闲", timeout=12)
        for path in ("/healthz", "/actuator/health", "/actuator/prometheus"):
            checks[path] = local(args.http_port, path)
        log = ProbeLog(args.log)
        stage = "sip"
        channel=os.environ.get("MJSIP_ATD_PROBE_CHANNEL","")
        if channel and not re.fullmatch("[0-9a-f]{32}",channel):
            raise ValueError("无效的本机测试通道")
        with Phone((HOST, args.sip_port), "9989", codec=item.codec,
                   invite_headers={"X-Mjsip-Test-Channel":channel} if channel else {},
                   on_media_sent=capture.sent) as phone:
            session_started = True
            stage = "ready"
            wait_until(log.ready, "未收到 Java 就绪事件", timeout=9)
            stage = "media"
            capture.arm(phone.pending)
            capture.collect(phone)
            stage = "bye"
    except (OSError, ValueError, AssertionError, RuntimeError, http.client.HTTPException) as exc:
        # 只留 SIP 状态码，禁止把原始报文、地址或其他异常正文写入证据。
        refused=re.match(r"^SIP/2[.]0 ([3-6][0-9]{2})\b",str(exc)) if stage=="sip" else None
        failures.append("sip:"+refused.group(1) if refused else stage + ":" + type(exc).__name__)
    finally:
        if log is not None:
            try:
                released = bool(wait_until(lambda: idle(args), "会话未释放", timeout=10))
            except (OSError, ValueError, AssertionError, RuntimeError, http.client.HTTPException) as exc:
                failures.append("release:" + type(exc).__name__)
    try:
        events = log.read() if log else []
    except (OSError, RuntimeError) as exc:
        failures.append("trace:" + type(exc).__name__)
        events = []
    start = capture.first_ns
    if start is None:
        result = dict(**item.summary(), probes=events, playback="failed", issues=["no_input_clock"])
    else:
        if not capture.finished:
            failures.append("incomplete_window")
        scheduled = capture.tx[:item.frames]
        if len(scheduled) != item.frames or b"".join(data for _, data in scheduled) != item.encoded:
            failures.append("incomplete_input")
        ready = next((p["at_ns"] for p in events if p["kind"] == "ready"), None)
        if ready is None or not 0 <= log.seen_ns-ready <= 1_000_000_000:
            failures.append("incompatible_monotonic_clocks")
        result, audio = assess(item, capture.tx, capture.rx, relative(events, start, item.window), args.extend_ms)
        path = Path(str(prefix)+".wav")
        with path.open("xb") as handle:
            handle.write(audio)
        result.update(wav=path.name, wav_sha256=digest(audio), origin_ns=start,
                      ready_log_delay_ms=round((log.seen_ns-ready)/1e6, 3) if ready is not None else None,
                      rejected_packets=capture.rejected)
    result.update(arm=args.arm, checks=checks, released=released, session_started=session_started,
                  failures=failures, policy=args.policy_info, manifest_sha256=args.manifest_sha,
                  sip_port=args.sip_port, http_port=args.http_port, detector_port=args.detector_port)
    return result


def allowed_destination(path):
    path = path.resolve()
    if path.is_relative_to(Path(__file__).resolve().parents[2]):
        raise ValueError("录音及证据不能写入网关源码目录")
    root = next((p for p in (path, *path.parents) if (p/".git").exists()), None)
    if root is not None:
        ignored = subprocess.run(["git", "-C", str(root), "check-ignore", "--quiet", "--", str(path)],
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if ignored.returncode:
            raise ValueError("录音及证据只允许保存在 Git 仓库外或其忽略路径")
    return path


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--sip-port", type=int, required=True)
    parser.add_argument("--http-port", type=int, required=True)
    parser.add_argument("--detector-port", type=int, default=19300)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--log", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--arm", type=label, required=True)
    parser.add_argument("--case", action="append", type=label)
    parser.add_argument("--codec", choices=["PCMA", "PCMU"])
    parser.add_argument("--policy", type=Path)
    parser.add_argument("--extend-ms", type=int, default=0,
                        help="额外录音观察播完情况，毫秒。正式窗口内的判据不变")
    parser.add_argument("--check-only", action="store_true", help="仅核对样本和窗口，不拨号且不输出文件")
    args = parser.parse_args()
    ports = {args.sip_port, args.http_port, args.detector_port}
    if len(ports) != 3 or min(ports) < 1024 or max(ports) > 65535:
        parser.error("需要三个独立的本机非特权端口")
    if not 0 <= args.extend_ms <= 60000:
        parser.error("附加观察必须在 0 到 60000 毫秒内")
    samples = manifest(args.manifest, args.case, args.codec)
    args.manifest_sha = digest(args.manifest.read_bytes())
    args.policy_info = policy_metadata(args.policy)
    if args.check_only:
        for item in samples:
            print(json.dumps(item.summary(), ensure_ascii=False))
        return 0
    destination = allowed_destination(args.out)
    destination.mkdir(parents=True, exist_ok=True)
    paths = [destination / f"{s.name}-{args.arm}-{s.codec}" for s in samples]
    output = destination / "results.jsonl"
    for filepath in [output, *(Path(str(p)+ext) for p in paths for ext in (".wav", ".json"))]:
        allowed_destination(filepath)
    if output.is_symlink() or any(Path(str(p)+ext).exists() for p in paths for ext in (".wav", ".json")):
        parser.error("有同题同组记录，请保留原始尝试并为复测指定新目录")
    args.log.stat()
    failed = False
    with output.open("a", encoding="utf-8") as rows:
        for item, prefix in zip(samples, paths):
            # 先独占本题记录，再允许发 INVITE。中途退出也不能无意间重复拨打同一付费样本。
            with Path(str(prefix)+".json").open("x", encoding="utf-8") as report:
                report.write(json.dumps(dict(name=item.name, arm=args.arm, codec=item.codec, playback="incomplete"))+"\n")
                report.flush()
                result = one(args, item, prefix)
                row = json.dumps(result, ensure_ascii=False, allow_nan=False, separators=(",", ":"))
                report.seek(0)
                report.truncate()
                report.write(row+"\n")
            rows.write(row+"\n")
            rows.flush()
            print(json.dumps({k: result.get(k) for k in ("name", "arm", "codec", "overlap", "tail",
                             "voice", "content_ms", "playback", "issues", "failures", "released")}), flush=True)
            failed |= bool(result["failures"])
            if not result["released"]:
                break
    return int(failed)


if __name__ == "__main__":
    raise SystemExit(main())
