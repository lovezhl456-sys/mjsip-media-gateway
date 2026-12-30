"""本机独立网关验证 PCMU 1、4、8 路上行。用语音波形匹配确认时延，并按 SDK 回执区分降噪与原声。"""
import concurrent.futures as futures
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import subprocess
import runpy
import threading
import time
import uuid
from urllib.request import build_opener, ProxyHandler

import numpy as np
from websockets.sync.client import connect
from websockets.exceptions import ConnectionClosed

gateway = Path(__file__).resolve().parents[2]
root = gateway.parent
lab = Path(os.environ.get("DENOISE_LAB", gateway / "target/denoise-perf")).resolve()
lab.mkdir(parents=True, exist_ok=True)
Phone = runpy.run_path(str(Path(__file__).with_name("phone.py")))["Phone"]
http = build_opener(ProxyHandler({}))
java = Path(os.environ["JAVA_HOME"]) / "bin/java" if os.environ.get("JAVA_HOME") else "java"
jar = gateway / "target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar"
audio = Path(os.environ.get("CALL_TEST_ROOT", root / "mjsip-call-test")) / "site/samples/order-2.wav"
if not jar.is_file() or not audio.is_file():
    raise SystemExit("缺少当前网关 JAR 或 CALL_TEST_ROOT/site/samples/order-2.wav")
encoded = subprocess.check_output(["ffmpeg", "-v", "error", "-i", str(audio),
                                   "-ar", "8000", "-ac", "1", "-f", "mulaw", "-"])
frames = [encoded[i:i+160] for i in range(0, min(len(encoded)-159, 160*240), 160)]
raw = subprocess.run(["ffmpeg", "-v", "error", "-f", "mulaw", "-ar", "8000", "-ac", "1",
                      "-i", "-", "-f", "s16le", "-"], input=b"".join(frames),
                     capture_output=True, check=True).stdout
reference = np.frombuffer(raw, "<i2").astype(float)


def get(path):
    with http.open("http://127.0.0.1:24988/" + path, timeout=2) as response:
        return response.read()


def metric(name):
    pattern = rb"^" + name + rb" ([\d.eE+-]+)"
    match = re.search(pattern, get("actuator/prometheus"), re.M)
    return float(match[1]) if match else None


def phone_call(barrier):
    trace_id = "probe-" + uuid.uuid4().hex
    sent, received, times = [], [], []
    with Phone(("127.0.0.1", 24970), "9904", invite_headers={"X-Mjsip-Probe": trace_id},
               on_media_sent=lambda t, p: sent.append((t, p))) as phone:
        with connect("ws://127.0.0.1:24988/v1/sessions/" + trace_id + "/media", open_timeout=4, proxy=None) as ws:
            def receive():
                try:
                    for packet in ws:
                        if isinstance(packet, bytes):
                            times.append(time.monotonic())
                            received.append(packet[28:])
                except ConnectionClosed:
                    pass

            worker = threading.Thread(target=receive)
            worker.start()
            try:
                barrier.wait(timeout=12)
                time.sleep(.3)
                phone.pending.extend((phone.payload_type, frame, 0) for frame in frames)
                time.sleep(len(frames) * .02 + .6)
            finally:
                ws.close()
                worker.join(2)

    start = next(i for i, (_, value) in enumerate(sent)
                 if value == frames[0] and [p for _, p in sent[i:i+5]] == frames[:5])
    wave = np.frombuffer(b"".join(received), "<i2").astype(float)
    matches = []
    eligible = 0
    for index in range(20, len(frames)-12, 8):
        segment = reference[160*index:160*index+480]
        norm = np.linalg.norm(segment)
        if norm < 11000:
            continue
        eligible += 1
        sent_at = sent[start+index][0]
        expected = next((i for i,t in enumerate(times) if t >= sent_at), 0) * 160
        low = max(0, expected-1200)
        chunk = wave[low:expected+3600]
        if len(chunk) < len(segment):
            continue
        energy = np.r_[0, np.cumsum(chunk**2)]
        power = np.maximum(1, energy[len(segment):]-energy[:-len(segment)])
        correlation = np.correlate(chunk, segment, "valid") / (norm*np.sqrt(power))
        peak = int(np.argmax(correlation))
        if correlation[peak] < .52:
            continue
        offset = low + peak
        # Include the within-frame sample offset to measure the causal DSP delay.
        delay_ms = (times[offset//160]-sent_at)*1000 + (offset%160)/8
        matches.append([index, round(delay_ms, 3), round(float(correlation[peak]), 3)])
    return {"id":trace_id, "wire_frames":len(times), "matches":matches, "eligible":eligible}


@contextmanager
def summaries():
    # 仅接收本批回环实例的帧计数，避免依赖外部监控服务或读取历史拨测结果。
    results = {}
    class Collector(BaseHTTPRequestHandler):
        def do_POST(self):
            size = int(self.headers.get("Content-Length", "0"))
            if self.path != "/api/events" or not 0 < size <= 1048576:
                self.send_error(400)
                return
            for event in json.loads(self.rfile.read(size))["events"]:
                if event["phase"] == "uplink.denoise_summary":
                    results[event["trace_id"]] = event["facts"]
            self.send_response(204)
            self.end_headers()

        def log_message(self, *args):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Collector) as server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}/api/events", results
        finally:
            server.shutdown()
            thread.join()


def validate_call(row, mode, results):
    deadline = time.monotonic() + 8
    while row["id"] not in results and time.monotonic() < deadline:
        time.sleep(.05)
    facts = results.pop(row["id"], None)
    row['denoise'] = facts
    if not facts or facts.get('enabled') is not (mode == 'on') or facts.get('fallback_frames') != 0:
        return 'missing summary, wrong mode or fallback'
    if mode == 'off' and facts['processed_frames'] != 0:
        return 'unexpected processed frames'
    count = facts['processed_frames' if mode == 'on' else 'raw_frames']
    if count < len(frames) * .8:
        return 'insufficient audio frames'
    if row['eligible'] < 5 or len(row['matches']) < row['eligible'] * .8:
        return 'insufficient waveform matches'
    return None


def run(mode, endpoint, results):
    route = {"mode":"external", "sample-rate":8000, "uplink-denoise":mode == "on"}
    env = {
        **{k:os.environ[k] for k in ("HOME","PATH","JAVA_HOME","TMPDIR","LANG") if k in os.environ},
        "HTTP_BIND_IP":"127.0.0.1", "HTTP_PORT":"24988",
        "SIP_BIND_IP":"127.0.0.1", "SIP_PORT":"24970", "SIP_ANSWER_DELAY_MS":"0",
        "RTP_BIND_IP":"127.0.0.1", "RTP_MIN_PORT":"47000", "RTP_MAX_PORT":"47099",
        "SPRING_APPLICATION_JSON":json.dumps({"gateway":{"routing":{"routes":{"9904":route}}}}),
        "SPEECH_MODE":"external", "VOICE_TRACE_URL":endpoint,
        "MJSIP_DENOISE_LIBRARY":os.getenv("MJSIP_DENOISE_LIBRARY", str(gateway/"target/libmjsip_uplink_denoise.dylib")),
    }
    with (lab/f"perf-{mode}.log").open("w") as log:
        proc = subprocess.Popen([java, "-jar", jar], env=env, stdout=log, stderr=subprocess.STDOUT)
    try:
        for _ in range(80):
            if proc.poll() is not None:
                raise RuntimeError("benchmark gateway exited during startup")
            try:
                if json.loads(get("healthz")).get("status") == "UP":
                    break
            except OSError:
                pass
            time.sleep(.2)
        else:
            raise RuntimeError("benchmark gateway did not become ready")
        for concurrency in (1, 4, 8):
            drops = metric(b"speech_gateway_media_callback_drops_total")
            cpu = metric(b"process_cpu_time_ns_total")
            start = time.monotonic()
            with futures.ThreadPoolExecutor(concurrency) as pool:
                barrier = threading.Barrier(concurrency)
                rows = list(pool.map(lambda _:phone_call(barrier), range(concurrency)))
            elapsed = time.monotonic() - start
            cpu_end = metric(b"process_cpu_time_ns_total")
            drops_end = metric(b"speech_gateway_media_callback_drops_total")
            for row in rows:
                row["error"] = validate_call(row, mode, results)
            idle = json.loads(get("v1/sessions")) == []
            result = {
                "mode":mode, "concurrency":concurrency, "wall_s":elapsed,
                "cpu_cores":(cpu_end-cpu)/1e9/elapsed if None not in (cpu, cpu_end) else None,
                "callback_drops":drops_end-drops if None not in (drops, drops_end) else None,
                "idle":idle, "calls":rows, "valid":idle and all(not row["error"] for row in rows),
            }
            path = lab / f"perf-{mode}-{concurrency}.json"
            path.write_text(json.dumps(result))
            print(mode, concurrency, [len(row["matches"]) for row in rows], flush=True)
            if not result["valid"]:
                raise RuntimeError(f"invalid {mode}/{concurrency} benchmark; inspect {path}")
    finally:
        proc.terminate()
        proc.wait(timeout=20)


if __name__ == "__main__":
    with summaries() as (endpoint, results):
        for mode in ("off", "on"):
            run(mode, endpoint, results)
