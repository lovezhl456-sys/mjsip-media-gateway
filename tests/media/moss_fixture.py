#!/usr/bin/env python3
"""MOSS Live protocol fixture for the real SIP and RTP loopback tests."""
import json
import math
import struct
import threading
import sys
import time
from collections import Counter
from http.server import ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from provider_fixture import ProviderFixture

PCM = {"format": "pcm16", "sample_rate": 16000, "channels": 1, "framing": "s16le"}
SCENARIO = "normal"
COUNTS = Counter()
LOCK = threading.Lock()


def count(key):
    with LOCK:
        COUNTS[key] += 1


def tone(hz, milliseconds):
    return b"".join(struct.pack("<h", int(11000 * math.sin(2 * math.pi * hz * i / 16000)))
                    for i in range(milliseconds * 16))


class MossFixture(ProviderFixture):
    def do_GET(self):
        endpoint = urlsplit(self.path)
        if endpoint.path == "/evidence":
            with LOCK:
                self.send_body(json.dumps(COUNTS).encode(), "application/json")
            return
        self.interpreting = endpoint.path == "/v1/realtime/interpret"
        expected = {"model": ["moss-live-1.0"]}
        if self.interpreting:
            query = parse_qs(endpoint.query)
            self.source = query.get("source", [""])[0]
            assert self.source in {"en", "zh"}
            expected.update(source=[self.source], target=["zh" if self.source == "en" else "en"],
                            voice=["fixture-voice"])
            self.path = "/v1/realtime?" + endpoint.query
        else:
            assert endpoint.path == "/v1/realtime"
        assert parse_qs(endpoint.query) == expected
        if self.headers.get("Authorization") != "Bearer fixture-moss":
            self.send_error(401)
            return
        with LOCK:
            self.scenario = SCENARIO
        if self.scenario == "handshake-rejected":
            self.send_error(429)
            return
        super().do_GET()

    def do_POST(self):
        global SCENARIO
        assert self.path.startswith("/scenario/")
        with LOCK:
            assert not COUNTS["active"]
            COUNTS.clear()
            SCENARIO = self.path.rsplit("/", 1)[1]
        self.send_body(b"{}", "application/json")

    def realtime(self, _scenario):
        count("active")
        try:
            if self.interpreting:
                self.interpret()
            else:
                self.moss(self.scenario)
        except (EOFError, OSError):
            pass
        except BaseException:
            count("fixture_protocol_error")
            raise
        finally:
            with LOCK:
                COUNTS["active"] -= 1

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
        payload = self.rfile.read(length)
        if len(payload) != length:
            raise EOFError
        return opcode, bytes(value ^ mask[index % 4] for index, value in enumerate(payload))

    def send_frame(self, opcode, payload, fin=True):
        length = bytes([len(payload)]) if len(payload) < 126 else b"\x7e" + struct.pack(">H", len(payload))
        self.wfile.write(bytes([(128 if fin else 0) | opcode]) + length + payload)
        self.wfile.flush()

    def receive(self):
        opcode, payload = self.frame()
        if opcode == 1:
            return json.loads(payload)
        if self.interpreting:
            assert opcode == 2 and len(payload) == 641 and payload[0] == 0, (opcode, len(payload))
            payload = payload[1:]
        assert opcode == 2 and len(payload) == 640, (opcode, len(payload))
        self.recent_audio.append(time.monotonic())
        count("audio_frames")
        return payload

    def expect(self, expected):
        while True:
            request = self.receive()
            if isinstance(request, dict):
                assert request == expected, (request, expected)
                return

    def utterance(self, voiced, minimum=4):
        matching = 0
        while matching < minimum:
            received = self.receive()
            if isinstance(received, dict):
                self.controls.append(received)
                continue
            samples = struct.unpack("<320h", received)
            active = max(samples) - min(samples) > 3500
            if voiced == active:
                matching += 1
            elif not voiced:
                matching = 0

    def message(self, action, **data):
        self.write_event({"action": action, "data": data})

    def chunk(self, reply, chunk, pcm):
        self.message("response.audio.context", **reply, chunk_id=chunk)
        # Fragmentation may occur in the middle of a PCM sample.
        self.send_frame(2, pcm[:41], fin=False)
        self.send_frame(0, pcm[41:])

    def reply(self, reply, hz, tail_ms, done=True):
        self.message("response.audio.started", **reply)
        self.chunk(reply, "a", tone(hz, 30))
        self.chunk(reply, "b", tone(hz, tail_ms))
        if done:
            self.message("response.audio.done", **reply)
            self.message("response.ended", **reply, status="completed")

    def completed(self, reply):
        self.expect(dict(reply, action="playback.chunk.completed", chunk_id="a"))
        self.expect(dict(reply, action="playback.chunk.completed", chunk_id="b"))
        self.expect(dict(reply, action="playback.completed"))
        count("completed")

    def interpret(self):
        self.recent_audio = []
        self.controls = []
        self.expect({"action": "attach_session"})
        self.message("session_attached", session_id="interpret-fixture")
        self.expect({"action": "media.mode", "binary_protocol": "tagged-v1"})
        self.expect({"action": "media.configure", "playback": "client", "input_audio": {"format": "pcm16"},
                     "output_audio": {"format": "pcm16", "sample_rate": 16000}})
        self.message("media.configured", error="", playback="client", input_audio=PCM, output_audio=PCM)
        self.expect({"action": "mic_state", "enabled": True})
        self.utterance(False)
        count("interpret_ready")
        self.utterance(True)
        english = self.source == "en"
        source = "Friday at three." if english else "星期五三点。"
        self.message("input.transcript.updated", turn="1", text=source[:3])
        self.message("input.transcript.done", turn="1", text=source)
        texts = ("星期五", "三点。") if english else ("Friday", "at three.")
        for run, text in zip(("translation-1", "translation-2"), texts):
            self.message("output.transcript.updated", run_id=run, source_turn="1", text=text[:1])
            self.message("output.transcript.done", run_id=run, source_turn="1", text=text)
            self.message("response.audio.started", run_id=run)
            self.chunk({"run_id": run}, "1", tone(600, 240))
            self.message("response.audio.done", run_id=run)
            self.expect(dict(action="playback.chunk.completed", run_id=run, chunk_id="1"))
            self.expect(dict(action="playback.completed", run_id=run))
            self.message("response.ended", run_id=run, status="completed")
            count("interpret_completed")
        while isinstance(self.receive(), bytes):
            pass
        raise AssertionError("Unexpected interpretation control")

    def moss(self, scenario):
        self.recent_audio = []
        self.controls = []
        self.expect({"action": "attach_session", "memory_scope": "session"})
        count("attached_requests")
        if scenario == "pending":
            self.frame()
            raise AssertionError("Media arrived before session_attached")
        self.message("session_attached", session_id="fixture", memory_scope="session", delegation="none")
        self.expect({"action": "change_voice", "voice_name": "fixture-voice"})
        self.message("voice_changed", name="fixture-voice")
        self.expect({"action": "session.update", "session": {
            "persona": {"name": "电话助手", "prompt": "做简短的电话测试"}, "instructions": "中文回答"}})
        self.message("session.updated", error="", tools=[])
        self.expect({"action": "media.configure", "playback": "client", "input_audio": {"format": "pcm16"},
                     "output_audio": {"format": "pcm16", "sample_rate": 16000}})
        output_pcm = dict(PCM, sample_rate=48000) if scenario == "bad-media" else PCM
        self.message("media.configured", error="", playback="client", input_audio=PCM, output_audio=output_pcm)
        if scenario == "bad-media":
            self.frame()
            raise AssertionError("Media arrived with an unsupported sample rate")
        self.expect({"action": "mic_state", "enabled": True})
        count("ready")
        self.utterance(False, minimum=6)
        assert self.recent_audio[5] - self.recent_audio[0] >= 0.075
        count("paced_silence")
        self.utterance(True)
        count("initial_speech")
        if scenario == "disconnect":
            return
        self.utterance(False, minimum=5)
        count("initial_pause")
        self.message("input.transcript.done", text="测试电话", turn="user-1")
        first = {"run_id": "first", "turn_id": "model-1"}
        if scenario == "barge":
            self.reply(first, 600, 1800)
            self.utterance(True)
            self.message("input.speech.started")
            self.utterance(True, minimum=5)
            count("audio_during_playback")
            self.message("response.audio.stop", **first, reason="interrupt")
            second = {"run_id": "second", "turn_id": "model-2"}
            self.reply(second, 1100, 351)
            self.chunk(first, "late", tone(1900, 20))
            self.message("response.audio.stop", **first, reason="duplicate")
            self.message("response.interrupted", **first, reason="interrupt")
            assert self.controls == [dict(first, action="playback.chunk.completed", chunk_id="a")], self.controls
            while True:
                stop = self.receive()
                if isinstance(stop, dict):
                    played = stop.pop("played_audio_ms")
                    assert stop == dict(first, action="playback.stopped") and 0 < played < 1800, (stop, played)
                    count("stopped")
                    break
            self.completed(second)
        else:
            started = time.monotonic()
            self.reply(first, 600, 351)
            self.completed(first)
            assert time.monotonic() - started >= 0.30, "Premature playback.completed"
        while isinstance(self.receive(), bytes):
            pass
        raise AssertionError("Unexpected control after playback completed")


if __name__ == "__main__":
    with ThreadingHTTPServer(("127.0.0.1", 0), MossFixture) as server:
        Path(sys.argv[1]).write_text(str(server.server_port))
        server.serve_forever()
