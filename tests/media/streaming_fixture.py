#!/usr/bin/env python3
"""Loopback implementations of Tencent ASR, Aliyun ISI, and the business service."""
import base64
import hashlib
import hmac
import json
import math
import struct
import sys
import threading
import time
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, quote, urlsplit

LOCK = threading.Lock()
COUNTS = Counter()
TURNS = {}
VOICE_IDS = set()
SCENARIO = "normal"
STIMULUS = tuple(500 + index * 100 for index in range(8))
REPLIES = tuple(600 + index * 150 for index in range(8))
VAD_SILENCE_MS = 700


def count(key):
    with LOCK:
        COUNTS[key] += 1
        return COUNTS[key]


def signature(key, canonical):
    return base64.b64encode(hmac.new(key.encode(), canonical.encode(), hashlib.sha1).digest()).decode()


def tone(frequency):
    return b"".join(struct.pack("<h", int(12000 * math.sin(i * 2 * math.pi * frequency / 8000)))
                    for i in range(160))


class StreamingFixture(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_request(self, *_):
        # Requests can contain a signed URL or a token.
        pass

    def handle(self):
        try:
            super().handle()
        except (BrokenPipeError, ConnectionResetError):
            self.close_connection = True

    def body(self, value):
        data = json.dumps(value, ensure_ascii=False).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        global SCENARIO
        data = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        if self.path.startswith("/scenario/"):
            with LOCK:
                assert not any(COUNTS[key] for key in ("asr_active", "tts_active", "stream_active"))
                COUNTS.clear()
                TURNS.clear()
                VOICE_IDS.clear()
                SCENARIO = self.path.rsplit("/", 1)[1]
            self.body({})
            return
        if self.path != "/v1/speech/rpc":
            self.send_error(404)
            return
        request = json.loads(data)
        assert request["jsonrpc"] == "2.0" and self.headers["Authorization"] == "Bearer local-fixture"
        params = request["params"]
        turn_id = params["turnId"]
        if request["method"] == "speech.reply.cancel":
            with LOCK:
                COUNTS["cancel"] += 1
                TURNS.setdefault(turn_id, {"cancel": threading.Event()})["cancel"].set()
            self.body({"jsonrpc": "2.0", "id": request["id"], "result": {"cancelled": True}})
            return
        assert request["method"] == "speech.reply.start"
        assert turn_id == request["id"] and isinstance(params["generation"], int) and params["sessionId"]
        assert params["text"].startswith("测试转写-"), params
        with LOCK:
            COUNTS["rpc"] += 1
            if turn_id not in TURNS:
                TURNS[turn_id] = {"turn": COUNTS["rpc"], "text": params["text"],
                                  "cancel": threading.Event(), "generation": params["generation"]}
            scenario = SCENARIO
        if scenario == "slow-rpc":
            time.sleep(3)
        if scenario == "bad-rpc":
            self.body({"jsonrpc": "2.0", "id": "different-id", "result": {"accepted": True}})
        else:
            self.body({"jsonrpc": "2.0", "id": request["id"], "result": {"accepted": True}})

    def do_GET(self):
        uri = urlsplit(self.path)
        fields = {key: values[0] for key, values in parse_qs(uri.query).items()}
        if uri.path == "/evidence":
            with LOCK:
                evidence = dict(COUNTS, voice_ids=len(VOICE_IDS))
            self.body(evidence)
        elif uri.path == "/" and fields.get("Action") == "CreateToken":
            provided = fields.pop("Signature")
            canonical = "&".join(f"{quote(key, safe='')}={quote(value, safe='')}"
                                 for key, value in sorted(fields.items()))
            assert signature("fixture-aliyun-secret&", "GET&%2F&" + quote(canonical, safe="")) == provided
            assert fields["Action"] == "CreateToken" and fields["RegionId"] == "cn-shanghai"
            count("token")
            # Overlapping first turns must share the same refresh.
            time.sleep(0.1)
            self.body({"Token": {"Id": "fixture/token+value", "ExpireTime": int(time.time()) + 3600}})
        elif uri.path == "/asr/12345":
            self.tencent(uri, fields)
        elif uri.path == "/tts":
            assert self.headers["X-NLS-Token"] == "fixture/token+value"
            self.upgrade(self.aliyun, "tts_active")
        elif uri.path.startswith("/v1/speech/replies/") and uri.path.endswith("/stream"):
            self.reply_stream(uri.path.split("/")[-2])
        else:
            self.send_error(404)

    def reply_stream(self, turn_id):
        assert self.headers["Authorization"] == "Bearer local-fixture"
        with LOCK:
            turn = TURNS[turn_id]
            scenario = SCENARIO
        assert not turn["cancel"].is_set()
        count("stream_active")
        try:
            self.send_response(200)
            self.send_header("Content-Type", "application/x-ndjson; charset=utf-8")
            self.send_header("Transfer-Encoding", "chunked")
            self.end_headers()
            if scenario == "idle-reply":
                assert turn["cancel"].wait(8)
            elif scenario == "short-eof" and turn["turn"] == 1:
                self.chunk(b'{"type":"delta","text":"broken"}\n')
            else:
                frequency = int(turn["text"].split("-")[1])
                text = f"第一句-{frequency}"
                line = (json.dumps({"type": "delta", "text": text}, ensure_ascii=False) + "\n").encode()
                middle = line.index("第".encode()) + 1
                self.chunk(line[:middle])
                time.sleep(.015)
                self.chunk(line[middle:])
                time.sleep(.15)
                self.chunk('{"type":"delta","text":"。"}\n'.encode())
                waits_for_cancel = scenario == "cancel-stream" or (scenario == "barge" and turn["turn"] == 1)
                completed_barge = scenario == "completed-barge" and turn["turn"] == 1
                wait = 0.15 if completed_barge else 0.8
                if not turn["cancel"].wait(2.0 if waits_for_cancel else wait):
                    if not completed_barge:
                        self.chunk(b'{"type":"delta","text":"second sentence"}\n')
                    self.chunk(b'{"type":"done"}\n')
                    count("business_done")
            self.wfile.write(b"0\r\n\r\n")
            self.wfile.flush()
        except (EOFError, OSError):
            self.close_connection = True
        finally:
            with LOCK:
                COUNTS["stream_active"] -= 1

    def chunk(self, data):
        self.wfile.write(f"{len(data):x}\r\n".encode() + data + b"\r\n")
        self.wfile.flush()

    def tencent(self, uri, fields):
        provided = fields.pop("signature")
        canonical = "&".join(f"{key}={value}" for key, value in sorted(fields.items()))
        assert signature("fixture-tencent-secret", "asr.cloud.tencent.com/asr/v2/12345?" + canonical) == provided
        assert self.headers["Authorization"] == provided
        assert fields["engine_model_type"] == "8k_zh" and fields["voice_format"] == "1"
        assert fields["needvad"] == "1" and fields["filter_empty_result"] == "0"
        assert int(fields["vad_silence_time"]) == VAD_SILENCE_MS
        voice_id = fields["voice_id"]
        with LOCK:
            assert voice_id not in VOICE_IDS
            VOICE_IDS.add(voice_id)
            scenario = SCENARIO
            connection_number = len(VOICE_IDS)
        if scenario == "reject-asr":
            self.send_error(503)
            return
        self.upgrade(lambda: self.recognize(voice_id, scenario, connection_number), "asr_active")

    def recognize(self, voice_id, scenario, connection_number):
        if scenario == "stall-asr":
            self.frame()
            return
        self.event({"code": 0, "voice_id": voice_id})
        speaking = False
        index = start = elapsed = last_voice_end = 0
        previous_packet = None
        frequency = 600
        while True:
            opcode, pcm = self.frame()
            if opcode == 1:
                assert json.loads(pcm) == {"type": "end"}
                count("asr_end")
                self.event({"code": 0, "voice_id": voice_id, "final": 1})
                return
            assert opcode == 2 and len(pcm) == 3200
            now = time.monotonic()
            if previous_packet is not None and now - previous_packet < .150:
                count("asr_bad_pacing")
            previous_packet = now
            count("asr_packet")
            if connection_number > 1 and scenario == "reconnect":
                count("reconnected_packet")
            voiced = []
            for offset in range(0, 3200, 320):
                samples = [sample for sample, in struct.iter_unpack("<h", pcm[offset:offset + 320])]
                if sum(abs(sample) > 1500 for sample in samples) > 30:
                    crossings = sum((a < 0) != (b < 0) for a, b in zip(samples, samples[1:]))
                    voiced.append((offset // 16, crossings * 25))
            if scenario == "exhaust-asr" or (voiced and scenario == "reconnect" and connection_number == 1):
                return
            if voiced:
                last_voice_end = elapsed + voiced[-1][0] + 20
            if voiced and not speaking:
                speaking = True
                start = elapsed + voiced[0][0]
                stimulus = min(range(len(STIMULUS)), key=lambda i: abs(STIMULUS[i] - voiced[0][1]))
                frequency = REPLIES[stimulus]
                if scenario != "final-only":
                    self.asr_event(voice_id, 0, index, start, elapsed + 200, "")
                    self.asr_event(voice_id, 1, index, start, elapsed + 200, "partial")
                if scenario in ("barge", "completed-barge") and index > 0:
                    self.asr_event(voice_id, 2, index - 1, 0, start, "测试转写-1950")
            elif speaking and elapsed + 200 - last_voice_end >= VAD_SILENCE_MS:
                speaking = False
                reply_frequency = 1100 if scenario in ("barge", "completed-barge") and index else frequency
                for _ in range(2):
                    self.asr_event(voice_id, 2, index, start, last_voice_end, f"测试转写-{reply_frequency}")
                index += 1
            elapsed += 200

    def asr_event(self, voice_id, kind, index, start, end, text):
        self.event({"code": 0, "voice_id": voice_id, "result": {"slice_type": kind, "index": index,
                    "start_time": start, "end_time": end, "voice_text_str": text}})

    def aliyun(self):
        opcode, data = self.frame()
        assert opcode == 1
        message = json.loads(data)
        header = message["header"]
        assert header["name"] == "StartSynthesis" and header["appkey"] == "fixture-app"
        assert header["namespace"] == "SpeechSynthesizer"
        expected = {"format": "pcm", "sample_rate": 8000, "voice": "xiaoyun"}
        assert all(message["payload"][key] == value for key, value in expected.items())
        task_id = header["task_id"]
        assert len(task_id) == 32 and len(header["message_id"]) == 32
        text = message["payload"]["text"]
        if text == "second sentence":
            count("tts_tail_text")
            frequency, frames = 1950, 11
        else:
            assert text.startswith("第一句-") and text.endswith("。"), text
            frequency = int(text.removeprefix("第一句-").removesuffix("。"))
            first_text_number = count("tts_first_text")
            if SCENARIO == "tts-error-first" and first_text_number == 1:
                self.nls_event(task_id, "TaskFailed", 40000000)
                assert self.frame()[0] == 8
                return
            frames = 140 if frequency == 600 and SCENARIO in ("barge", "completed-barge") else 16

        raw = tone(frequency) * frames
        # Network fragments and complete WS messages both cross PCM frame/sample boundaries.
        self.send_frame(2, raw[:129], fin=False)
        self.send_frame(0, raw[129:651])
        for i in range(651, len(raw), 4007):
            self.send_frame(2, raw[i:i + 4007])
        if text != "second sentence" and frequency == 600 and SCENARIO in ("barge", "cancel-stream"):
            assert self.frame()[0] == 8
            return
        self.send_frame(2, tone(frequency)[:288])
        self.nls_event(task_id, "SynthesisCompleted")
        count("tts_done")
        assert self.frame()[0] == 8

    def nls_event(self, task_id, name, status=20000000):
        self.event({"header": {"name": name, "task_id": task_id, "status": status}})

    def upgrade(self, handler, active):
        assert self.headers["Upgrade"].lower() == "websocket"
        key = self.headers["Sec-WebSocket-Key"] + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        self.send_response(101)
        self.send_header("Connection", "Upgrade")
        self.send_header("Upgrade", "websocket")
        self.send_header("Sec-WebSocket-Accept", base64.b64encode(hashlib.sha1(key.encode()).digest()).decode())
        self.end_headers()
        self.close_connection = True
        self.connection.settimeout(15)
        count(active)
        try:
            handler()
        except (EOFError, OSError):
            pass
        except BaseException:
            count("fixture_protocol_error")
            raise
        finally:
            with LOCK:
                COUNTS[active] -= 1

    def frame(self):
        header = self.rfile.read(2)
        if len(header) != 2 or header[0] & 15 == 8:
            raise EOFError
        opcode = header[0] & 15
        assert header[1] & 128
        length = header[1] & 127
        if length == 126:
            length = struct.unpack(">H", self.rfile.read(2))[0]
        mask = self.rfile.read(4)
        data = self.rfile.read(length)
        if len(data) != length:
            raise EOFError
        return opcode, bytes(value ^ mask[index % 4] for index, value in enumerate(data))

    def event(self, value):
        self.send_frame(1, json.dumps(value, ensure_ascii=False).encode())

    def send_frame(self, opcode, data, fin=True):
        length = bytes([len(data)]) if len(data) < 126 else b"\x7e" + struct.pack(">H", len(data))
        self.wfile.write(bytes([(128 if fin else 0) | opcode]) + length + data)
        self.wfile.flush()


if __name__ == "__main__":
    with ThreadingHTTPServer(("127.0.0.1", 0), StreamingFixture) as server:
        Path(sys.argv[1]).write_text(str(server.server_port))
        server.serve_forever()
