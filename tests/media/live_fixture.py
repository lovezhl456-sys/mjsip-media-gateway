#!/usr/bin/env python3
"""Local GPT-Live primary WebSocket fixture used by the SIP/RTP acceptance tests."""
import base64
import hashlib
import json
from http.server import ThreadingHTTPServer
from pathlib import Path
import struct
import sys
import threading
import time

from provider_fixture import ProviderFixture, tone_frame


class LiveFixture(ProviderFixture):
    lock = threading.Lock()
    scenario = "normal"
    evidence = {"started": 0, "audio_calls": 0, "silent_frames": 0, "closed": 0, "connected": 0}

    def do_POST(self):
        scenario = self.path.removeprefix("/scenario/")
        if scenario not in {"normal", "disconnect", "timeout", "reject"}:
            self.send_error(404)
            return
        with self.lock:
            type(self).scenario = scenario
        self.send_body(b"ok", "text/plain")

    def do_GET(self):
        if self.path == "/evidence":
            with self.lock:
                snapshot = dict(self.evidence)
            self.send_body(json.dumps(snapshot).encode(), "application/json")
            return
        if self.path != "/v1/live/sessions" or self.headers.get("Upgrade", "").lower() != "websocket":
            self.send_error(404)
            return
        assert not self.headers.get("Authorization")
        with self.lock:
            scenario = self.scenario
            self.evidence["connected"] += 1
            frequency = 500 + self.evidence["connected"] % 5 * 300
        accept_key = base64.b64encode(hashlib.sha1(
            (self.headers["Sec-WebSocket-Key"] + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()
        ).digest()).decode()
        self.send_response(101)
        self.send_header("Connection", "Upgrade")
        self.send_header("Upgrade", "websocket")
        self.send_header("Sec-WebSocket-Accept", accept_key)
        self.end_headers()
        self.close_connection = True
        self.connection.settimeout(16)
        try:
            self.run_session(scenario, frequency)
        except (EOFError, OSError):
            pass

    def run_session(self, scenario, frequency):
        start = self.read_event()
        assert start["type"] == "session.start", start
        assert start["session"]["model"] == "gpt-live-1"
        assert start["session"]["audio"] == {"format": {"type": "audio/pcm", "rate": 24000},
                                             "output": {"voice": "marin"}}
        delegation = start["session"]["delegation"]
        assert delegation["type"] == "responses" and delegation["responses"]["model"] == "gpt-6-luna"
        if scenario == "timeout":
            self.read_event()
            return
        if scenario == "reject":
            self.write_event({"type": "error", "error": {"code": "invalid_session"}})
            return
        with self.lock:
            self.evidence["started"] += 1
        self.write_event({"type": "session.started", "session": {"id": str(frequency), "model": "gpt-live-1"}})
        if scenario == "disconnect":
            time.sleep(0.45)
            return
        seen_audio = False
        for _ in range(12000):
            event = self.read_event()
            if event["type"] == "session.close":
                with self.lock:
                    self.evidence["closed"] += 1
                self.write_event({"type": "session.closed", "reason": "close_requested"})
                return
            assert event["type"] == "session.input_audio.append", event["type"]
            pcm = base64.b64decode(event["audio"], validate=True)
            assert len(pcm) == 960, len(pcm)
            voiced = max(abs(sample) for (sample,) in struct.iter_unpack("<h", pcm)) > 350
            if not any(pcm):
                with self.lock:
                    self.evidence["silent_frames"] += 1
            if not seen_audio and voiced:
                seen_audio = True
                with self.lock:
                    self.evidence["audio_calls"] += 1
                self.send_audio(frequency, 12)

    def send_audio(self, frequency, frames):
        self.write_event({"type": "session.delegation.created", "delegation": {"target": "responses"}})
        self.write_event({"type": "response.event", "event": {"type": "response.completed"}})
        payload = tone_frame(frequency) * frames
        # Fragment between 20 ms boundaries and use even-sized PCM chunks.
        for offset in range(0, len(payload), 482):
            delta = base64.b64encode(payload[offset:offset + 482]).decode()
            self.write_event({"type": "session.output_audio.delta", "delta": delta})


if __name__ == "__main__":
    with ThreadingHTTPServer(("127.0.0.1", 0), LiveFixture) as server:
        Path(sys.argv[1]).write_text(str(server.server_port))
        server.serve_forever()
