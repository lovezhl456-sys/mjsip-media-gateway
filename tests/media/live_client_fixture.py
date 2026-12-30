#!/usr/bin/env python3
"""Loopback Live client, Responses and Alibaba standard TTS on one fixture port."""
import base64
from http.server import ThreadingHTTPServer
import json
from pathlib import Path
import struct
import sys

from provider_fixture import tone_frame
from streaming_fixture import count, StreamingFixture, tone


class LiveClientFixture(StreamingFixture):
    def do_POST(self):
        if self.path != "/v1/responses":
            return super().do_POST()
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        assert not self.headers.get("Authorization")
        assert body["model"] == "gpt-6-luna" and body["reasoning"]["effort"] == "none" and not body["store"]
        history = body["input"]
        text = history[-1]["content"]
        if text == "修正星期日":
            assert [item["role"] for item in history] == ["user", "developer", "user"], history
            assert history[0]["content"] == "订单双阶段950"
            frequency = 1550
        else:
            assert len(history) == 1 and text.startswith("订单双阶段"), history
            frequency = int(text.removeprefix("订单双阶段"))
        count("luna")
        self.body({"status": "completed", "output": [
            {"type": "message", "content": [{"type": "output_text", "text": f"{frequency}。"}]},
        ]})

    def do_GET(self):
        if self.path == "/v1/live/sessions":
            assert not self.headers.get("Authorization")
            return self.upgrade(self.live, "live_active")
        return super().do_GET()

    def live(self):
        opcode, payload = self.frame()
        start = json.loads(payload)
        assert opcode == 1 and start["type"] == "session.start"
        assert start["session"]["delegation"]["type"] == "client"
        assert start["session"]["audio"]["format"]["rate"] == 24000
        channel = count("live_started")
        self.event({"type": "session.started", "session": {"id": str(channel), "model": "gpt-live-1"}})
        silence = 20
        index = 0
        pending = None
        while True:
            opcode, payload = self.frame()
            event = json.loads(payload)
            assert opcode == 1
            kind = event["type"]
            if kind == "session.close":
                count("live_closed")
                self.event({"type": "session.closed", "reason": "close_requested"})
                return
            if kind == "session.instructions.append":
                content = event["content"]
                if "现在直接" in content:
                    count("agent_start")
                    self.send_audio(2000, 20)
                if "已完成" in content:
                    count("agent_complete")
                    assert "已完整送出的话：" in content
                if "已经打断" in content:
                    count("agent_interrupted")
                self.event({"type": "session.instructions.appended", "client_event_id": event["event_id"]})
                continue
            assert kind == "session.input_audio.append", kind
            pcm = base64.b64decode(event["audio"], validate=True)
            assert len(pcm) == 960
            voiced = max(abs(sample) for (sample,) in struct.iter_unpack("<h", pcm)) > 350
            if pending is not None:
                frames, delegate_id, text = pending
                if frames == 1:
                    offset = index * 2000
                    self.event({"type": "session.input_transcript.delta", "event_id": "tail-" + delegate_id,
                                "start_ms": offset, "end_ms": offset + 150, "delta": text})
                    pending = None
                else:
                    pending = frames - 1, delegate_id, text
            if voiced and silence >= 12:
                index += 1
                delegation = {"type": "session.delegation.created", "offset_ms": index * 2000,
                              "delegation": {"id": f"round-{index}", "target": "client"}}
                self.event(delegation)
                self.event(delegation)
                if index == 1:
                    self.send_audio(550, 10)
                    text = "订单双阶段" + str(650 + 300 * channel)
                else:
                    self.event(dict(delegation, offset_ms=0, delegation={"id": "stale", "target": "client"}))
                    text = "修正星期日"
                pending = 8, f"round-{index}", text
            silence = 0 if voiced else silence + 1

    def send_audio(self, frequency, frames):
        pcm = tone_frame(frequency) * frames
        for offset in range(0, len(pcm), 482):
            self.event({"type": "session.output_audio.delta",
                        "delta": base64.b64encode(pcm[offset:offset + 482]).decode()})

    def aliyun(self):
        opcode, message = self.frame()
        request = json.loads(message)
        assert opcode == 1 and request["header"]["name"] == "StartSynthesis"
        payload = request["payload"]
        assert (payload["format"], payload["sample_rate"], payload["voice"]) == ("pcm", 8000, "xiaoyun")
        frequency = int(payload["text"].removesuffix("。"))
        pcm = tone(frequency) * (150 if frequency != 1550 else 28)
        for offset in range(0, len(pcm), 2513):
            self.send_frame(2, pcm[offset:offset + 2513])
        self.nls_event(request["header"]["task_id"], "SynthesisCompleted")
        count("tts_done")
        self.frame()


if __name__ == "__main__":
    with ThreadingHTTPServer(("127.0.0.1", 0), LiveClientFixture) as server:
        Path(sys.argv[1]).write_text(str(server.server_port))
        server.serve_forever()
