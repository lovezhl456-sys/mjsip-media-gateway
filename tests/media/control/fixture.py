"""用同一张操作票执行真实请求。临时配置不读取本机坐席或提示。"""

from contextlib import contextmanager, closing
import json
import math
from pathlib import Path
import runpy
import secrets
import struct
import subprocess
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import uuid
import wave

from extended.gateway import local

ROOT = Path(__file__).resolve().parents[3]
kit = runpy.run_path(str(ROOT / "tests/direct/endpoint.py"))
Agent, tone, hear = kit["Endpoint"], kit["tone"], kit["assert_hears"]


EXAMPLES = json.loads((ROOT / "docs/reference/api.json").read_bytes())["commands"]


def check_receipt(request, status, actual):
    # 录入的是匿名化编号与预期响应。运行时只替换本进程产生的标识。
    if status == 200:
        item = EXAMPLES["items"][request["action"]]
        assert set(request) == set(item["request"]), request["action"]
        expected = dict(item["success"], commandId=request["commandId"])
        if expected["ref"]:
            assert actual["ref"]
            expected["ref"] = actual["ref"]
        assert actual == expected
        return
    example = next(e["response"] for e in EXAMPLES["errors"] if e["code"] == status)
    expected = dict(example)
    if "commandId" in expected:
        expected["commandId"] = request["commandId"]
    if status == 409 and request["action"] != "hold":
        assert actual["error"]
        expected["error"] = actual["error"]
    assert actual == expected, (request["action"], actual)


class Workspace:
    def __init__(self, base, control=""):
        self.base = base
        self.ticket = ""
        self.control = control

    def read(self, path, data=None, method=None):
        headers = {
            "X-Voice-Console": "1",
            "X-Voice-Operation": self.ticket,
            "Content-Type": "application/json",
            "Origin": "http://127.0.0.1:8080",
        }
        if path.startswith("/v1/direct/"):
            headers["Authorization"] = "Bearer " + self.control
        req = Request(
            self.base + path,
            method=method,
            data=None if data is None else json.dumps(data).encode(),
            headers=headers,
        )
        try:
            result = urlopen(req, timeout=5)
        except HTTPError as error:
            result = error
        with closing(result):
            body = json.load(result)
            if isinstance(body, dict) and "ticket" in body:
                self.ticket = body["ticket"]
            return result.code, body

    def __call__(self, path, method="GET", data=None, status=200):
        code, body = self.read(path, data, method)
        assert code == status, (path.split("?")[0], code, status)
        return body

    def line(self):
        rows = work(self)["lines"]
        return rows[0] if rows else None

    def op(self, action="setMute", **opts):
        body = command(self.line(), action, **opts)
        url = "/v1/operations/command"
        status, value = self.read(url, body)
        assert self.read(url, body) == (status, value)
        check_receipt(body, status, value)
        return [status, value.get("state"), value.get("error")]


def work(api):
    return api("/v1/operations/workspace")


def target(line):
    c = line["controls"]
    return dict(
        callId=line["callId"],
        leg=line["leg"],
        expectedRevision=c["revision"],
        generation=c["generation"],
    )


def command(line, action, **opts):
    return dict(
        commandId=str(uuid.uuid4()),
        target=target(line),
        action=action,
        expiresAt=int(time.time() * 1000) + 12000,
        **opts,
    )


def operation(api, line, action, status=200, **opts):
    body = command(line, action, **opts)
    url = "/v1/operations/command"
    value = api(url, "POST", body, status)
    assert api(url, "POST", body, status) == value
    check_receipt(body, status, value)
    if status == 200:
        assert not value["error"]
    if status in (422, 409):
        assert value["state"] == ("invalid" if status == 422 else "rejected")
    return value


@contextmanager
def gateway(jar, staffed=False):
    with tempfile.TemporaryDirectory(prefix="control-") as name:
        temp = Path(name)
        folder = temp / "ops/prompts"
        folder.mkdir(parents=True)
        for clip, hz in (("wait", 425), ("repeat", 725)):
            with wave.open(str(folder / (clip + ".wav")), "wb") as output:
                output.setparams((1, 2, 8000, 0, "NONE", "not compressed"))
                output.writeframes(
                    struct.pack(
                        "<16000h",
                        *(
                            int(6000 * math.sin(2 * math.pi * hz * i / 8000))
                            for i in range(16000)
                        ),
                    )
                )
        control, seat = secrets.token_hex(32), secrets.token_hex(32)
        direct = None
        if staffed:
            cert, key = temp / "cert.pem", temp / "key.pem"
            subprocess.run(
                [
                    "openssl",
                    "req",
                    "-x509",
                    "-newkey",
                    "rsa:2048",
                    "-nodes",
                    "-keyout",
                    key,
                    "-out",
                    cert,
                    "-days",
                    "1",
                    "-subj",
                    "/CN=localhost",
                ],
                check=True,
                capture_output=True,
                timeout=20,
            )
            direct = {
                "enabled": True,
                "control-enabled": True,
                "browser-routes": "9901",
                "playbook-seat": "7001",
                "agents": "7001",
                "bridge-route": "9902",
                "control-token": control,
                "agent-key-7001": seat,
                "certificate": str(cert),
                "key": str(key),
            }
        with local(
            jar,
            temp,
            direct=direct,
            jitter=20,
            properties=["-Dmjsip.media.frontend=balanced"],
        ) as (addr, base):
            api = Workspace(base, control)
            assert {p["id"] for p in work(api)["prompts"]} == {"wait", "repeat", "test"}
            yield addr, api, seat
