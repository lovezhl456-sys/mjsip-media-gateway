"""校验通话状态、WebSocket 关闭码和电话端实收。静音时只拒绝新连接，不缓存待恢复的音频。"""

import json
from pathlib import Path
import subprocess
import tempfile

from extended.gateway import local
from phone import sessions, Phone, wait_until
from .fixture import Workspace


def send(api, phone, key, direction, order):
    base = api.base
    info = sessions(base)[key]
    cmd = [
        "node",
        str(Path(__file__).with_name("tone.mjs")),
        base,
        key,
        str(info["model_sample_rate"]),
    ]
    with subprocess.Popen(cmd, text=True, stdout=subprocess.PIPE) as child:
        try:

            def connected():
                return sessions(base)[key]["media_client_attached"]

            wait_until(lambda: connected() or child.poll() is not None, "等待媒体接入")
            assert connected() == (order != "before")
            if order == "after":
                assert api.op(direction=direction, muted=True)[:2] == [409, "rejected"]
            field = "mute" + direction.capitalize()
            assert api.line()["controls"][field] == (order == "before")
            tones = phone.hear(1.17)
            output, _ = child.communicate(timeout=6)
            assert child.returncode == 0
            value = json.loads(output)
            assert value["errors"] == 0
            matches = sum(abs(f - 1000) < 70 for f in tones)
            if order == "before":
                assert matches == value["count"] == 0 and not tones
                assert (value["code"], value["reason"]) == (
                    1008,
                    "media direction muted",
                ), value
            else:
                assert value["count"] == 40 and 30 <= matches <= 40, (value, matches)
            wait_until(lambda: not connected(), "等待 Agent 释放")
            assert api.line()["controls"][field] == (order == "before")
            return matches
        finally:
            if child.poll() is None:
                child.terminate()


def mute(jar):
    summary = {}
    with tempfile.TemporaryDirectory() as temp:
        with local(
            jar, Path(temp), properties=["-Dgateway.routing.routes.9902.mode=external"]
        ) as (addr, base):
            api = Workspace(base)
            for direction in ("input", "output"):
                with Phone(addr, "9902", response_timeout=6) as phone:
                    wait_until(api.line, "等待接听")
                    key = next(iter(sessions(base)))
                    assert not phone.hear(0.25)
                    assert api.op(direction=direction, muted=True)[:2] == [200, "done"]
                    before = send(api, phone, key, direction, "before")
                    assert api.op(direction=direction, muted=False)[:2] == [200, "done"]
                    resumed = send(api, phone, key, direction, "resume")
                    after = send(api, phone, key, direction, "after")
                    summary[direction] = dict(
                        muted=before, resumed=resumed, bound=after
                    )
                wait_until(lambda: not sessions(base) and not api.line(), "等待释放")
    return summary
