#!/usr/bin/env python3
"""OpenAI-compatible local fixture. Reports which wire contracts were exercised."""
import base64
import hashlib
import json
import math
import struct
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import sys
from urllib.parse import urlsplit


def tone_frame(frequency):
    return b"".join(struct.pack("<h", int(10000 * math.sin(i * 2 * math.pi * frequency / 24000)))
                    for i in range(480))


FRAME = tone_frame(600)
LONG_REPLY_TONES = (600, 1000, 1400, 1800)
COUNTS = {"asr": 0, "tts": 0, "realtime": 0, "cancel": 0, "truncate": 0, "last_truncate_ms": 0,
          "second_speech": 0, "tts_active": 0}
LOCK = threading.Lock()
SCENARIO = "normal"

class ProviderFixture(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def send_body(self, content, content_type):
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(content)))
        self.end_headers()
        self.wfile.write(content)

    def do_POST(self):
        global SCENARIO
        if self.path.startswith("/scenario/"):
            scenario = self.path.rsplit("/", 1)[-1]
            assert scenario in {"normal", "asr-error", "slow-tts", "burst-tts", "followup-tts", "barge-in", "completed-barge-in",
                                "long-reply", "playback-overflow", "model-503", "model-disconnect"}
            with LOCK:
                SCENARIO = scenario
            self.send_body(b"{}", "application/json")
            return
        with LOCK:
            scenario = SCENARIO
        data = self.rfile.read(int(self.headers["Content-Length"]))
        if self.path == "/v1/audio/transcriptions":
            if b"RIFF" not in data or b"WAVE" not in data or b'name="model"' not in data:
                self.send_error(422, "Expected audio WAV multipart")
                return
            with LOCK:
                COUNTS["asr"] += 1
            if scenario == "asr-error":
                self.send_error(503, "Simulated ASR outage")
                return
            self.send_body(b'{"text":"received audio"}', "application/json")
        elif self.path == "/v1/audio/speech":
            request = json.loads(data)
            if request.get("input") != "received audio" or request.get("response_format") != "pcm":
                self.send_error(422, "Expected the ASR transcript in TTS input")
                return
            with LOCK:
                COUNTS["tts"] += 1
            if scenario == "slow-tts":
                self.slow_speech()
            elif scenario == "burst-tts":
                self.send_body(FRAME * 200, "application/octet-stream")
            elif scenario == "followup-tts":
                self.send_body(tone_frame(1100) * 20, "application/octet-stream")
            else:
                self.send_body(FRAME * 10, "application/octet-stream")
        else:
            self.send_error(404)

    def slow_speech(self):
        frames = 100
        with LOCK:
            COUNTS["tts_active"] += 1
        try:
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(len(FRAME) * frames))
            self.end_headers()
            for _ in range(frames):
                self.wfile.write(FRAME)
                time.sleep(0.02)
        except OSError:
            self.close_connection = True
        finally:
            with LOCK:
                COUNTS["tts_active"] -= 1

    def do_GET(self):
        if self.path == "/evidence":
            with LOCK:
                self.send_body(json.dumps(COUNTS).encode(), "application/json")
            return
        if urlsplit(self.path).path != "/v1/realtime" or self.headers.get("Upgrade", "").lower() != "websocket":
            self.send_error(404)
            return
        with LOCK:
            scenario = SCENARIO
        if scenario == "model-503":
            self.send_error(503, "Simulated Realtime handshake outage")
            return
        accept_key = base64.b64encode(hashlib.sha1(
            (self.headers["Sec-WebSocket-Key"] + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()
        ).digest()).decode()
        self.send_response(101)
        self.send_header("Connection", "Upgrade")
        self.send_header("Upgrade", "websocket")
        self.send_header("Sec-WebSocket-Accept", accept_key)
        self.end_headers()
        self.close_connection = True
        self.connection.settimeout(10)
        try:
            self.realtime(scenario)
        except (EOFError, OSError):
            pass

    def realtime(self, scenario):
        update = self.read_event()
        assert update["type"] == "session.update"
        audio = update["session"]["audio"]
        assert audio["input"]["format"] == audio["output"]["format"] == {"type": "audio/pcm", "rate": 24000}
        self.write_event({"type": "session.updated"})
        self.wait_for_audio(voiced=True, consecutive=4)
        if scenario == "model-disconnect":
            return
        with LOCK:
            COUNTS["realtime"] += 1
        self.write_event({"type": "input_audio_buffer.speech_started"})
        interrupted = scenario in {"barge-in", "completed-barge-in", "playback-overflow"}
        completed = scenario == "completed-barge-in"
        overflowed = scenario == "playback-overflow"
        if interrupted:
            # Real turn detection completes the first utterance before starting the answer.
            self.wait_for_audio(voiced=False, consecutive=6)
        self.write_event({"type": "response.created", "response": {"id": "call-reply"}})
        if interrupted:
            frame_count = 200 if completed else 75
            if overflowed:
                frame_count = 1800
                # Send faster than playback, while keeping each WebSocket event under 64 KiB.
                self.write_audio("call-reply", FRAME * 40, frame_count // 40)
                self.expect_cancel("call-reply")
                self.write_event({"type": "response.done", "response": {"id": "call-reply", "status": "cancelled"}})
            else:
                self.write_audio("call-reply", FRAME, frame_count)
            if completed:
                self.write_event({"type": "response.done", "response": {"id": "call-reply", "status": "completed"}})
            self.wait_for_audio(voiced=True, consecutive=3)
            with LOCK:
                COUNTS["second_speech"] += 1
            self.write_event({"type": "input_audio_buffer.speech_started"})
            if not completed and not overflowed:
                self.expect_cancel("call-reply")
            truncate = self.read_control()
            assert truncate["type"] == "conversation.item.truncate", truncate
            assert truncate["item_id"] == "call-reply-item" and truncate["content_index"] == 0, truncate
            end_ms = truncate["audio_end_ms"]
            assert 0 < end_ms < frame_count * 20 and end_ms % 20 == 0, truncate
            with LOCK:
                COUNTS["truncate"] += 1
                COUNTS["last_truncate_ms"] = end_ms
            self.write_audio("call-reply", tone_frame(1500), 12)
            if not completed and not overflowed:
                self.write_event({"type": "response.done", "response": {"id": "call-reply", "status": "cancelled"}})
            self.write_event({"type": "response.created", "response": {"id": "second-reply"}})
            self.write_audio("second-reply", tone_frame(1100), 10)
            self.write_event({"type": "response.done", "response": {"id": "second-reply", "status": "completed"}})
        elif scenario == "long-reply":
            for frequency in LONG_REPLY_TONES:
                self.write_audio("call-reply", tone_frame(frequency), 50)
            self.write_event({"type": "response.done", "response": {"id": "call-reply", "status": "completed"}})
        else:
            pcm = FRAME * 10
            # Event boundaries need not match either a 20 ms RTP frame or a resampling group.
            for offset in range(0, len(pcm), 642):
                self.write_audio("call-reply", pcm[offset:offset + 642], 1)
            self.write_event({"type": "response.done", "response": {"id": "call-reply", "status": "completed"}})
        while self.read_event():
            pass

    def wait_for_audio(self, voiced, consecutive):
        count = 0
        while count < consecutive:
            event = self.read_event()
            assert event["type"] == "input_audio_buffer.append"
            pcm = base64.b64decode(event["audio"])
            assert len(pcm) == len(FRAME)
            loud = any(abs(value[0]) > 1500 for value in struct.iter_unpack("<h", pcm))
            count = count + 1 if loud == voiced else 0

    def write_audio(self, response, frame, count):
        audio = base64.b64encode(frame).decode()
        for _ in range(count):
            self.write_event({"type": "response.output_audio.delta", "response_id": response,
                              "item_id": f"{response}-item", "content_index": 0, "delta": audio})

    def read_control(self):
        while True:
            event = self.read_event()
            if event["type"] != "input_audio_buffer.append":
                return event

    def expect_cancel(self, response_id):
        cancel = self.read_control()
        assert cancel == {"type": "response.cancel", "response_id": response_id}, cancel
        with LOCK:
            COUNTS["cancel"] += 1

    def read_event(self):
        header = self.rfile.read(2)
        if len(header) != 2 or header[0] & 0x0F == 8:
            raise EOFError
        assert header[0] == 0x81 and header[1] & 0x80
        length = header[1] & 0x7F
        if length == 126:
            length = struct.unpack(">H", self.rfile.read(2))[0]
        elif length == 127:
            length = struct.unpack(">Q", self.rfile.read(8))[0]
        assert length < 65536
        mask = self.rfile.read(4)
        content = self.rfile.read(length)
        return json.loads(bytes(value ^ mask[i % 4] for i, value in enumerate(content)))

    def write_event(self, event):
        data = json.dumps(event).encode()
        length = bytes([len(data)]) if len(data) < 126 else b"\x7e" + struct.pack(">H", len(data))
        self.wfile.write(b"\x81" + length + data)
        self.wfile.flush()


if __name__ == "__main__":
    with ThreadingHTTPServer(("127.0.0.1", 0), ProviderFixture) as server:
        Path(sys.argv[1]).write_text(str(server.server_port))
        server.serve_forever()
