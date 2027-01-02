"""语音、查单、预约和回调夹具。仅处理脚本内的测试数据。"""
from contextlib import contextmanager
import json
import secrets
import subprocess
import threading
import time
from http.server import ThreadingHTTPServer
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from atd.fault_runtime import HOST, private_port, database, gateway
from atd.fault_services import Inference, Muted, Services
from phone import Phone, sessions, wait_until
from provider_fixture import ProviderFixture, tone_frame

# 每段声音在实际发送的 RTP 中都有可核对的频率标记。
TONES = {"这里是测试": 500, "测试订单号": 800, "完整的六位": 1100, "已经发货": 1400, "没有查到": 1700,
         "暂时无法查询": 2000, "尚未": 2300, "无法接通人工": 2600, "坐席未接听": 2900, "坐席繁忙": 3200,
         "模拟预约的成功": 1700, "请核对模拟预约": 1400, "请说确认提交": 2000, "请说预约": 1100,
         "没有收到有效": 2300, "双版本": 1100, "未获受理": 2900, "还在核实": 2600,
         "多笔订单匹配": 2300, "没有查询": 2900, "条件已清除": 3200}


class Voice(Inference):
    def do_POST(self):
        case = self.server.case
        raw = self.rfile.read(int(self.headers["Content-Length"]))
        if self.path in ("/v1/asr", "/v1/short-asr"):
            self.send_body(json.dumps({"text": case.spoken}).encode(), "application/json")
        elif self.path == "/v1/tts":
            text = json.loads(raw)["text"]
            case.tts.append(text)
            hz = next((f for s, f in TONES.items() if s in text), 350)
            if "请说确认提交" in text and case.name == "partial":
                case.partial.set()
                case.release.wait(8)
            self.send_body(tone_frame(hz) * 10, "application/octet-stream")
        else:
            self.send_error(404)


class Business(Muted, ProviderFixture):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        key = body["eventId"]
        assert self.headers["Idempotency-Key"] == key
        data = body["data"]
        if self.path == "/playbook/order":
            digits = data["order_suffix"]
            self.server.orders.append(digits)
            if digits == "503503":
                self.send_error(503)
                return
            if digits == "111111":
                self.server.slow.set()
                self.server.release.wait(6)
            if digits == "222222":
                time.sleep(4)
            status = {"907042": "shipped", "111111": "shipped", "888888": "ambiguous",
                      "403403": "unauthorized"}.get(digits, "missing")
        elif self.path == "/playbook/booking":
            assert set(data) <= {"day", "time", "party", "seat"}
            self.server.bookings.append((key, data))
            if self.server.late_booking:
                time.sleep(4)
            status = "accepted"
        elif self.path == "/playbook/summary":
            assert not any(name in str(data) for name in ("order_suffix", "907042", "spokenText", "transcript"))
            self.server.summaries.append(key)
            if len(self.server.summaries) == 1:
                self.send_error(503)
                return
            status = "received"
        else:
            self.send_error(404)
            return
        self.send_body(json.dumps({"eventId": key, "outcome": status}).encode(), "application/json")


class Console:
    def __init__(self, base, service="playbooks"):
        self.base = base + "/v1/" + service + "/"
        self.headers = {"X-Voice-Console": "1", "Origin": "http://127.0.0.1:8080",
                        "Content-Type": "application/json", "Sec-Fetch-Site": "same-origin"}
        header = "X-Voice-Operation" if service == "operations" else "X-Voice-Playbook"
        self.headers[header] = self.workspace()["ticket"]

    def workspace(self):
        return self.api("workspace")

    def api(self, path, body=None, status=200, headers=None):
        request = Request(self.base + path, headers={**self.headers, **(headers or {})},
                          data=None if body is None else json.dumps(body).encode())
        try:
            with urlopen(request, timeout=4) as response:
                assert response.status == status
                return json.load(response)
        except HTTPError as error:
            result = json.loads(error.read())
            assert error.code == status, (error.code, result.get("error"))
            return result

    def report(self, run):
        return self.api("report", {"id": run})["run"]["report"]


class Lab:
    def __init__(self, stack, jar, direct=False):
        self.db = stack.enter_context(database())
        self.services = Services(stack, inference=Voice)
        self.db.configure(self.services.ports[-1])
        server = self.business = stack.enter_context(ThreadingHTTPServer((HOST, private_port()), Business))
        server.summaries, server.orders, server.bookings = [], [], []
        server.slow, server.release = threading.Event(), threading.Event()
        server.late_booking = False
        threading.Thread(target=server.serve_forever, args=(.05,), daemon=True).start()
        stack.callback(server.shutdown)
        options = {"playbooks": {"business-port": server.server_port, "timeout-ms": 3000},
                   "routing": {"routes": {"9901": {"mode": "local-echo"}}}}
        if direct:
            cert, key = (self.db.directory / name for name in ("seat.pem", "seat.key"))
            subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", str(key),
                            "-out", str(cert), "-days", "1", "-subj", "/CN=localhost"],
                           check=True, capture_output=True)
            self.seat_key = secrets.token_hex(24)
            options["routing"]["routes"]["9902"] = {"mode": "external"}
            options["direct"] = {"enabled": True, "control-enabled": True, "browser-routes": "9988",
                                 "agents": "7001", "playbook-seat": "7001", "bridge-route": "9902",
                                 "control-token": secrets.token_hex(24), "agent-key-7001": self.seat_key,
                                 "certificate": str(cert), "key": str(key)}
        self.target, self.base, self.log = stack.enter_context(
            gateway(jar, self.db, *self.services.ports, playbook=options))
        self.console = Console(self.base)
        assert self.console.workspace()["seats"] == direct
        self.report = None

    @contextmanager
    def call(self, name, codec="PCMA", media=True):
        start = time.monotonic()
        prior = {item["id"] for item in self.console.workspace()["runs"]}
        before = self.db.ledger()
        with self.services.scenario(name) as case:
            self.case = case
            case.spoken, case.tts, case.partial = "", [], threading.Event()
            try:
                with Phone(self.target, "9988", codec, dtmf=True, send_media=media) as caller:
                    yield caller
                wait_until(lambda: not sessions(self.base) and not self.services.slot.locked(), "会话尚未释放", 5)
                run = wait_until(lambda: next((r for r in self.console.workspace()["runs"] if r["id"] not in prior),
                                              None), "没有本通摘要")
                self.report = self.console.report(run["id"])
                assert not case.posts and self.db.ledger() == before, "固定剧本不能创建文字模型请求"
                print(json.dumps(dict(case=name, codec=codec, version=run["version"], released=True,
                       tts=len(case.tts), events=run["events"], elapsed_s=round(time.monotonic()-start, 3),
                       model_requests=0)), flush=True)
            except Exception:
                print(json.dumps(dict(case=name, tts=case.tts, events=[row.split()[3] for row in
                    self.log.read_text(errors="ignore").splitlines() if row.startswith("ATD_PROBE ")][-28:]),
                    ensure_ascii=False), flush=True)
                raise

    def speak(self, caller, words):
        self.case.spoken = words
        caller.speak(24)


def hear(caller, hz, timeout=6):
    tones = caller.hear(timeout, hz, 6)
    assert sum(abs(value - hz) <= 100 for value in tones) >= 6, (hz, tones[:12], tones[-12:])


def sent(caller, hz, timeout=6):
    hear(caller, hz, timeout)
    caller.hear(.62)
