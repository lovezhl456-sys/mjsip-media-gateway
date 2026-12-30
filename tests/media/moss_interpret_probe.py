#!/usr/bin/env python3
"""Validate tagged input, two translated replies, and per-call captions over SIP/RTP."""
import argparse
import json
from urllib.error import HTTPError
from urllib.request import urlopen
from uuid import uuid4

from phone import Phone, sessions, wait_until
from rtp_probe import audible, evidence

parser = argparse.ArgumentParser()
parser.add_argument("--expanded", action="store_true")
parser.add_argument("--through-switch", action="store_true")
parser.add_argument("sip_port", type=int)
parser.add_argument("http_port", type=int)
parser.add_argument("fixture_port", type=int)
args = parser.parse_args()
fixture = f"http://127.0.0.1:{args.fixture_port}"
gateway = f"http://127.0.0.1:{args.http_port}"
def check_pair(language_header, expected):
    identifier = "probe-" + uuid4().hex
    path = f"{gateway}/v1/sessions/{identifier}/translation"
    headers = {"X-Mjsip-Probe": identifier}
    if language_header:
        headers["X-Mjsip-Translation"] = language_header
    previous = evidence(fixture).get("interpret_ready", 0)
    completed = evidence(fixture).get("interpret_completed", 0)
    with Phone(("127.0.0.1", args.sip_port), "9900" if args.through_switch else "test",
               invite_headers=headers) as phone:
        wait_until(lambda: evidence(fixture).get("interpret_ready") == previous + 1, "Tagged silence not received")
        phone.speak(frames=35)
        audible(phone)
        wait_until(lambda: evidence(fixture).get("interpret_completed") == completed + 2,
                   "Missing playback acknowledgments")
        if not args.through_switch:
            with urlopen(path, timeout=2) as response:
                rows = json.load(response)
            assert [row["kind"] for row in rows] == ["source", "translation", "translation"], rows
            assert [row["text"] for row in rows] == expected, rows
            assert all(row["sourceTurn"] == "1" and row["complete"] for row in rows), rows
            assert rows[-1]["runId"] == "translation-2"
    wait_until(lambda: not sessions(gateway), "SIP sessions remained after hangup")
    wait_until(lambda: not evidence(fixture).get("active"), "MOSS session remained after hangup")
    assert not evidence(fixture).get("fixture_protocol_error")
    try:
        urlopen(path, timeout=2)
        raise AssertionError("Subtitle history was exposed after hangup")
    except HTTPError as error:
        assert error.code == 404


check_pair(None, ["Friday at three.", "星期五", "三点。"])
if not args.through_switch:
    check_pair("zh,en", ["星期五三点。", "Friday", "at three."])
    previous = evidence(fixture).get("interpret_ready")
    for pair in ("zh,zh", "xx,en"):
        with Phone(("127.0.0.1", args.sip_port), "test", answer_status=488,
                   invite_headers={"X-Mjsip-Translation": pair}):
            pass
    assert evidence(fixture).get("interpret_ready") == previous
print("PASS MOSS 同传方向、连续两句播放回执、双语字幕和挂断回收")
