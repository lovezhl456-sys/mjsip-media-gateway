"""Java 中控的本机模型替身。仅接受合成测试数据，绝不连接真实服务。"""
import audioop
from contextlib import contextmanager
from http.server import ThreadingHTTPServer
import json
import threading

from atd.fixture import HOST, Speech
from atd.fault_runtime import private_port
from provider_fixture import ProviderFixture, tone_frame


NOTICE = "抱歉，服务暂时不可用，请稍后再拨。"
QUESTIONS = ("请问出行要准备什么东西？", "那如果下雨还要带什么呢？")


class Scenario:
    def __init__(self, name):
        self.name = name
        self.posts = []
        self.notices = 0
        self.turn = 0
        self.faults = 0
        self.release = threading.Event()


class Muted:
    def handle(self):
        try:
            super().handle()
        except (ConnectionResetError, BrokenPipeError):
            # 撤回或挂断可在任意时刻关闭回环长连接。
            self.close_connection = True

    def log_message(self, *args):
        pass


class Detector(Muted, Speech):
    def do_GET(self):
        if self.path != "/v1/atd/session?sr=16000":
            self.send_error(404)
            return
        if not self.server.slot.acquire(blocking=False):
            self.send_error(503)
            return
        try:
            super().do_GET()
        finally:
            self.server.slot.release()

    def realtime(self, _):
        case = self.server.case
        if case.name=="legacy_tick":
            # 兼容进程直接产生事件。不能将第一个 tick 当作 Java 独立检测器的握手。
            self.write_event(dict(type="tick",k=0,end_ms=320,token="silent",events=[]))
        else:
            protocol="atd-detector/0" if case.name=="wrong_detector" else "atd-detector/1"
            self.write_event(dict(type="ready",protocol=protocol))
        frames = stage = 0
        speaking = playing = False
        for pcm, control in self.frames():
            if control is not None:
                assert control["type"] == "playing"
                playing = bool(control["value"])
                continue
            speaking |= audioop.max(pcm, 2) > 1500
            frames += 1
            if frames % 16:
                continue
            token = "silent"
            if speaking:
                token = "speak" if stage else "taken"
                if not stage:
                    case.turn += 1
                stage = 1
            elif stage == 1:
                token, stage = "eager", 2
            elif stage == 2:
                token, stage = "turn_end", 0
            self.write_event(dict(type="tick", k=frames//16-1, token=token, end_ms=frames*20,
                                  p_eot=0.99 if token == "turn_end" else 0.05, playing=playing))
            speaking = False


class Inference(Muted, ProviderFixture):
    def do_GET(self):
        if self.path != "/health":
            self.send_error(404)
            return
        self.send_body(json.dumps(dict(protocol="atd-inference/1", ok=True,
                                       input_hz=16000, output_hz=8000 if self.server.case.name=="wrong_pcm" else 24000)).encode(), "application/json")

    def do_POST(self):
        case = self.server.case
        body = self.rfile.read(int(self.headers["Content-Length"]))
        if self.path in ("/v1/asr", "/v1/short-asr"):
            text = QUESTIONS[0 if case.turn <= 1 else 1]
            self.send_body(json.dumps({"text": text}).encode(), "application/json")
            return
        if self.path != "/v1/tts":
            self.send_error(404)
            return
        text = json.loads(body)["text"]
        mode = case.name
        if text == NOTICE:
            case.notices += 1
            if mode == "notice_timeout":
                case.release.wait(14)
                return
            if mode == "notice_failure":
                self.send_error(503)
                return
            payload = tone_frame(2200) * 18
        elif mode in ("repeated_silence", "503_then_silence", "timeout_then_silence"):
            case.faults += 1
            payload = bytes(960*8)
        elif "雨伞" in text:
            payload = tone_frame(1600) * 18
        elif mode in ("failed", "zero", "silence", "odd_pcm"):
            case.faults += 1
            if mode == "failed":
                self.send_error(503)
                return
            payload = {"zero": b"", "silence": bytes(960*8), "odd_pcm": b"\1"}[mode]
        else:
            payload = tone_frame(700) * 18
        self.send_body(payload, "application/octet-stream")


class Text(Muted, ProviderFixture):
    def do_GET(self):
        self.send_error(404)

    def do_POST(self):
        case = self.server.case
        mode = case.name
        if "Authorization" in self.headers or self.path != "/v1/chat/completions":
            self.send_error(400)
            return
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        assert request["model"] == "mock" and request["stream"] is True
        messages = request["messages"]
        case.posts.append(messages)
        first = len(case.posts) == 1
        unavailable = (mode == "repeated_503" or first and mode == "503_then_silence"
                       or mode == "reset_on_audio" and len(case.posts) in (1, 3)
                       or mode == "interrupt" and len(case.posts) == 2)
        if unavailable or mode in ("notice_timeout", "notice_failure", "401") or first and mode in ("501", "503"):
            case.faults += 1
            self.send_error(503 if unavailable else 401 if mode.startswith("notice_") else int(mode))
            return
        if mode == "repeated_timeout" or first and mode in ("timeout", "timeout_then_silence", "interrupt"):
            case.faults += 1
            case.release.wait(25)
        content = "带上饮用水。" if first else "带上雨伞。"
        if first and mode in ("empty", "stop", "no_status", "blank", "settlement"):
            content = "   " if mode == "blank" else ""
            case.faults += 1
        events = []
        if content or first and mode == "stop":
            events.append(dict(choices=[dict(index=0, delta=dict(content=content))]))
        if first and mode == "no_status":
            events.append(dict(choices=[dict(index=0, delta=dict(role="assistant"))]))
        else:
            events += [dict(choices=[dict(index=0, delta={}, finish_reason="stop")]),
                       dict(choices=[], usage=dict(prompt_tokens=21, completion_tokens=8 if content else 0))]
        chunks = [("data: " + json.dumps(dict(pkt, model="mock")) + "\n\n").encode() for pkt in events]
        try:
            self.send_body(b"".join(chunks) + b"data: [DONE]\n\n", "text/event-stream")
        except OSError:
            self.close_connection = True


class Services:
    def __init__(self, stack, *, inference=Inference):
        self.servers = []
        for handler in (Detector, inference, Text):
            server = stack.enter_context(ThreadingHTTPServer((HOST, private_port()), handler))
            threading.Thread(target=server.serve_forever, args=(.05,), daemon=True).start()
            stack.callback(server.shutdown)
            self.servers.append(server)
        self.slot = self.servers[0].slot = threading.Lock()
        self.ports = tuple(server.server_port for server in self.servers)

    @contextmanager
    def scenario(self, name):
        assert not self.slot.locked()
        case = Scenario(name)
        for server in self.servers:
            server.case = case
        try:
            yield case
        finally:
            case.release.set()
