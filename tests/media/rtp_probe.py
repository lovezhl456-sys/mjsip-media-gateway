#!/usr/bin/env python3
"""Exercise real loopback phone calls with the HTTP and Realtime protocol fixture."""
import argparse
import base64
import json
import os
import socket
import struct
from itertools import groupby
from urllib.request import Request, urlopen
from uuid import uuid4

from phone import Phone, sessions, wait_until
from provider_fixture import LONG_REPLY_TONES


def evidence(fixture):
    with urlopen(f"{fixture}/evidence", timeout=2) as response:
        return json.load(response)


def set_scenario(fixture, name):
    request = Request(f"{fixture}/scenario/{name}", data=b"", method="POST")
    with urlopen(request, timeout=2) as response:
        assert response.status == 200


def attach_agent(http, session_id):
    """Read control frames from the real gateway's WebSocket."""
    _, endpoint = http.split("://", 1)
    host, port = endpoint.rsplit(":", 1)
    connection = socket.create_connection((host, int(port)), timeout=4)
    key = base64.b64encode(uuid4().bytes).decode()
    connection.sendall(
        (f"GET /v1/sessions/{session_id}/media HTTP/1.1\r\nHost: {endpoint}\r\n"
         f"Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
         f"Sec-WebSocket-Key: {key}\r\n\r\n").encode("ascii"))
    return connection


def dtmf_messages(stream, limit):
    texts = []
    for _ in range(limit):
        opcode, length = struct.unpack("BB", stream.read(2))
        assert not length & 0x80, "Server WebSocket frame cannot be masked"
        if length == 126:
            length = struct.unpack(">H", stream.read(2))[0]
        elif length == 127:
            length = struct.unpack(">Q", stream.read(8))[0]
        payload = stream.read(length)
        if opcode & 0x0f == 1:
            event = json.loads(payload)
            if event["type"] == "dtmf":
                texts.append(event["digit"])
                if len(texts) == 4:
                    break
    return texts


def audible(phone, frequency=600, frames=5):
    tones = phone.hear(6, frequency=frequency, frames=frames)
    assert sum(abs(tone - frequency) <= 100 for tone in tones) >= frames, (frequency, frames, tones)
    return tones


def one_session(http, previous):
    def new_session():
        current = sessions(http).keys() - previous
        assert len(current) <= 1, f"Call unexpectedly created {len(current)} sessions"
        return next(iter(current), None)
    return wait_until(new_session, "Call did not create a gateway session")


def cleared(http):
    wait_until(lambda: not sessions(http), "BYE did not release the calls")


def idle_hangup(target, extension, http):
    with Phone(target, extension, send_media=False) as phone:
        one_session(http, set())
        assert not phone.hear(0.35), "Idle caller received voiced audio"
    cleared(http)
    print("PASS 主叫全程未发 RTP，挂断后会话回收")


def unavailable_realtime_during_setup(target, extension, http, fixture):
    set_scenario(fixture, "model-503")
    with Phone(target, extension, answer_status=503):
        cleared(http)
        with urlopen(f"{http}/healthz", timeout=2) as response:
            assert response.status == 200
    print("PASS Realtime 握手失败在接听前返回 503，本机仍健康", flush=True)


def realtime_disconnect_after_answer(target, extension, http, fixture):
    set_scenario(fixture, "model-disconnect")
    with Phone(target, extension) as phone:
        session_id = one_session(http, set())
        assert sessions(http)[session_id]["speech_status"]["state"] == "ready"
        phone.speak()
        phone.accept_remote_hangup()
    cleared(http)
    print("PASS Realtime 接通后断线，主叫收到 BYE 且会话释放", flush=True)


def happy_path(target, extension, http, fixture, mode, codec="PCMU", gateway_codec=None):
    set_scenario(fixture, "normal")
    before = evidence(fixture)
    with Phone(target, extension, codec=codec) as phone:
        session = one_session(http, set())
        if gateway_codec is not None:
            negotiated = sessions(http)[session]["codec"]
            assert negotiated == gateway_codec, (negotiated, gateway_codec)
        phone.speak()
        audible(phone, frames=10 if gateway_codec is not None else 5)
        counters = evidence(fixture)
        keys = ("asr", "tts") if mode == "cascade" else ("realtime",)
        assert all(counters[key] == before[key] + 1 for key in keys), counters
    cleared(http)
    media = codec if gateway_codec is None else f"{codec} ↔ {gateway_codec}"
    print(f"PASS {mode} {media} 双向媒体及 BYE", flush=True)


def silence_and_noise(target, extension, http, fixture):
    set_scenario(fixture, "normal")
    before = evidence(fixture)
    with Phone(target, extension) as phone:
        one_session(http, set())
        assert not phone.hear(0.65), "Silence produced non-silent audio"
        phone.speak(frames=2)
        assert not phone.hear(0.75), "A two-frame input produced a spoken reply"
        quiet = evidence(fixture)
        assert (before["asr"], before["tts"]) == (quiet["asr"], quiet["tts"]), quiet
        phone.speak()
        audible(phone)
        answered = evidence(fixture)
        assert answered["asr"] == before["asr"] + 1 and answered["tts"] == before["tts"] + 1, answered
    cleared(http)
    print("PASS 静音和短噪声不送识别，随后讲话能正常播回", flush=True)


def during_tts_hangup(target, extension, http, fixture):
    set_scenario(fixture, "slow-tts")
    with Phone(target, extension) as phone:
        one_session(http, set())
        phone.speak()
        audible(phone)
        assert evidence(fixture)["tts_active"] == 1, "TTS stream finished before hangup"
        phone.hang_up()
        cleared(http)
        phone.hear(0.2)
        assert not phone.hear(0.55), "Call still received non-silent RTP after hangup"
    wait_until(lambda: evidence(fixture)["tts_active"] == 0, "TTS fixture did not release its stream")
    print("PASS 播报中主动挂断，媒体和会话释放", flush=True)


def outage_and_retry(target, extension, http, fixture):
    set_scenario(fixture, "asr-error")
    before = evidence(fixture)
    with Phone(target, extension) as phone:
        id_ = one_session(http, set())
        phone.speak()
        wait_until(lambda: evidence(fixture)["asr"] == before["asr"] + 1, "First ASR request missing")
        assert not phone.hear(0.5), "ASR 503 unexpectedly produced audio"
        assert evidence(fixture)["tts"] == before["tts"], "ASR 503 incorrectly triggered TTS"
        assert id_ in sessions(http), "ASR failure tore down the SIP call"
        wait_until(lambda: sessions(http)[id_]["speech_status"] == {"state": "degraded", "reason": "asr_failed"},
                   "ASR failure did not degrade the call's speech status")
        set_scenario(fixture, "normal")
        phone.speak()
        audible(phone)
        assert evidence(fixture)["tts"] == before["tts"] + 1, "The next turn did not recover"
        wait_until(lambda: sessions(http)[id_]["speech_status"]["state"] == "ready",
                   "Successful speech did not restore readiness")
    cleared(http)
    print("PASS ASR 返回 503 时通话保留，下一轮讲话恢复", flush=True)


def overlapping_calls(target, extension, http, fixture):
    set_scenario(fixture, "normal")
    with Phone(target, extension) as first:
        first_id = one_session(http, set())
        with Phone(target, extension) as second:
            second_id = one_session(http, {first_id})
            active = sessions(http)
            assert active[first_id]["local_rtp_address"] != active[second_id]["local_rtp_address"], active
            first.hang_up()
            wait_until(lambda: sessions(http).keys() == {second_id}, "Hangup affected another call")
            second.speak()
            audible(second)
    cleared(http)
    print("PASS 两通电话使用独立 RTP 端口，挂断一通后另一通仍能收音和播报", flush=True)


def dtmf_call(target, extension, http, fixture):
    set_scenario(fixture, "normal")
    with Phone(target, extension, dtmf=True) as phone:
        id_ = one_session(http, set())
        with attach_agent(http, id_) as ws, ws.makefile("rb") as stream:
            assert stream.readline().startswith(b"HTTP/1.1 101"), "WebSocket upgrade failed"
            for _ in range(20):
                if stream.readline() == b"\r\n":
                    break
            wait_until(lambda: sessions(http)[id_]["media_client_attached"], "Agent WebSocket not attached")
            phone.dial_digits("11#")
            digits = dtmf_messages(stream, 105)
            assert digits == ["1", "1", "#"], digits
    cleared(http)
    print("PASS 电话实际按键 11#，WebSocket 按序收到且没有重复事件", flush=True)


def long_reply(target, extension, http, fixture):
    set_scenario(fixture, "long-reply")
    with Phone(target, extension) as phone:
        id_ = one_session(http, set())
        phone.speak()
        heard = phone.hear(7)
        tones = [min(LONG_REPLY_TONES, key=lambda expected: abs(actual - expected)) for actual in heard]
        counts = [tones.count(frequency) for frequency in LONG_REPLY_TONES]
        assert all(count >= 35 for count in counts), counts
        ordered = [frequency for frequency, run in groupby(tones) if len(list(run)) > 2]
        assert ordered == list(LONG_REPLY_TONES), ordered
        assert sessions(http)[id_]["speech_status"]["state"] == "ready"
    cleared(http)
    print(f"PASS 四秒长回复按顺序播放，四段收到的帧数 {counts}", flush=True)


def cascade_barge_in(target, extension, http, fixture):
    set_scenario(fixture, "burst-tts")
    with Phone(target, extension) as phone:
        id_ = one_session(http, set())
        phone.speak()
        audible(phone, 600)
        initial = sessions(http)[id_]["generation"]
        set_scenario(fixture, "followup-tts")
        phone.speak()
        heard = audible(phone, 1100)
        assert sessions(http)[id_]["generation"] == initial + 1, "Cascade did not interrupt its queued reply"
        assert sum(abs(tone - 600) <= 100 for tone in heard) < 70, "Old Cascade reply kept playing"
    cleared(http)
    print("PASS 级联长回复积压时插话，清除旧音频并播放下一轮回复", flush=True)


def barge_in(target, extension, http, fixture, scenario="barge-in"):
    set_scenario(fixture, scenario)
    completed = scenario == "completed-barge-in"
    overflowed = scenario == "playback-overflow"
    before = evidence(fixture)
    with Phone(target, extension) as phone:
        id_ = one_session(http, set())
        phone.speak()
        audible(phone, 600)
        if overflowed:
            wait_until(lambda: evidence(fixture)["cancel"] == before["cancel"] + 1,
                       "The overflowing response was not cancelled")
            assert sessions(http)[id_]["speech_status"] == {
                "state": "degraded", "reason": "realtime_playback_overflow"
            }
        initial = sessions(http)[id_]["generation"]
        phone.speak()
        wait_until(lambda: evidence(fixture)["second_speech"] == before["second_speech"] + 1,
                   "Realtime model did not receive the second utterance")
        heard = audible(phone, 1100)
        assert not any(abs(tone - 1500) <= 100 for tone in heard), heard
        assert sum(abs(tone - 600) <= 100 for tone in heard) < 50, "Old backlog kept playing after interruption"
        assert sessions(http)[id_]["generation"] == initial + 1, "Barge-in did not advance generation"
        after = evidence(fixture)
        assert after["cancel"] == before["cancel"] + (0 if completed else 1), after
        assert after["truncate"] == before["truncate"] + 1, after
        assert sessions(http)[id_]["speech_status"]["state"] == "ready"
    cleared(http)
    phase = {"completed-barge-in": "模型生成完成后", "playback-overflow": "长回复溢出后"}.get(scenario, "模型生成中")
    print(f"PASS {phase}插话，模型音频截断到 {after['last_truncate_ms']} ms，迟到旧音频被丢弃，新回复可听",
          flush=True)


def wrong_dialog_bye(target, extension, http, fixture):
    set_scenario(fixture, "normal")
    with Phone(target, extension) as phone:
        id_ = one_session(http, set())
        mismatched = phone.to.split(";tag=", 1)[0] + ";tag=wrong-dialog"
        phone.send("BYE", 2, "wrong-tag", to=mismatched)
        phone.response("BYE", 2, 481)
        assert id_ in sessions(http), "A BYE for another dialog terminated this call"
        phone.speak()
        audible(phone)
    cleared(http)
    print("PASS 错误对话标签的 BYE 返回 481，正确通话仍能播报", flush=True)


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("sip_port", type=int)
    p.add_argument("http_port", type=int)
    p.add_argument("fixture_port", type=int)
    p.add_argument("mode", choices=("cascade", "realtime"))
    p.add_argument("--through-switch", action="store_true")
    p.add_argument("--transcode-extension")
    p.add_argument("--expanded", action="store_true")
    args = p.parse_args()
    target = "127.0.0.1", args.sip_port
    extension = "9900" if args.through_switch else "test"
    http = f"http://127.0.0.1:{args.http_port}"
    fixture = f"http://127.0.0.1:{args.fixture_port}"
    happy_path(target, extension, http, fixture, args.mode)
    if args.expanded and args.mode == "cascade":
        cascade_barge_in(target, extension, http, fixture)
        happy_path(target, extension, http, fixture, args.mode, codec="PCMA")
        if args.transcode_extension:
            happy_path(target, args.transcode_extension, http, fixture, args.mode, codec="PCMA", gateway_codec="PCMU")
        idle_hangup(target, extension, http)
        silence_and_noise(target, extension, http, fixture)
        outage_and_retry(target, extension, http, fixture)
        during_tts_hangup(target, extension, http, fixture)
        overlapping_calls(target, extension, http, fixture)
        dtmf_call(target, extension, http, fixture)
        if not args.through_switch:
            wrong_dialog_bye(target, extension, http, fixture)
    if args.expanded and args.mode == "realtime":
        long_reply(target, extension, http, fixture)
        barge_in(target, extension, http, fixture)
        barge_in(target, extension, http, fixture, "completed-barge-in")
        barge_in(target, extension, http, fixture, "playback-overflow")
        if not args.through_switch:
            unavailable_realtime_during_setup(target, extension, http, fixture)
        realtime_disconnect_after_answer(target, extension, http, fixture)
    if args.mode == "realtime" and (destination := os.environ.get("MEDIA_PHONE_TIMING_DIR")):
        from phone_timing import measure
        measure(target, extension, http, fixture, destination, set_scenario)
