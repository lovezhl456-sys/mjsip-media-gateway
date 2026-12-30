#!/usr/bin/env python3
"""Validate MOSS voice, playback receipts and call cleanup via actual RTP."""
import argparse
from contextlib import ExitStack
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from phone import Phone, sessions, wait_until
from rtp_probe import audible, evidence, set_scenario


class Probe:
    def __init__(self, options):
        self.target = ("127.0.0.1", options.sip_port)
        self.http = f"http://127.0.0.1:{options.http_port}"
        self.fixture = f"http://127.0.0.1:{options.fixture_port}"
        self.extension = "9900" if options.through_switch else "test"

    def phone(self, codec="PCMU", status=200):
        return Phone(self.target, self.extension, codec=codec, answer_status=status)

    def settle(self):
        wait_until(lambda: not sessions(self.http), "SIP sessions still active")
        wait_until(lambda: not self.observe().get("active"), "MOSS sockets still active")
        result = self.observe()
        assert not result.get("fixture_protocol_error"), result

    def scenario(self, name):
        self.settle()
        set_scenario(self.fixture, name)

    def observe(self):
        return evidence(self.fixture)

    def wait_for_uplink(self):
        wait_until(lambda: self.observe().get("paced_silence"), "MOSS did not receive paced silence")
        wait_until(lambda: self.observe().get("audio_frames", 0) >= 50, "Silence uplink stopped")

    def audio(self, codec):
        self.scenario("normal")
        with self.phone(codec) as phone:
            self.wait_for_uplink()
            call = next(iter(sessions(self.http).values()))
            assert call["speech_status"]["state"] == "ready", call
            request = Request(f"{self.http}/v1/sessions/{call['id']}/interrupt", data=b"{}", method="POST",
                              headers={"Content-Type": "application/json"})
            try:
                with urlopen(request, timeout=2) as response:
                    raise AssertionError(f"Manual interrupt returned {response.status}")
            except HTTPError as error:
                assert error.code == 409, error
            phone.speak()
            audible(phone)
            wait_until(lambda: self.observe().get("completed"), "MOSS never received playback.completed")
        self.settle()
        print(f"PASS {codec} 静音节奏、双方音频、完整播放回执、REST 冲突和挂断", flush=True)

    def barge(self):
        self.scenario("barge")
        with self.phone() as phone:
            self.wait_for_uplink()
            phone.speak()
            wait_until(lambda: self.observe().get("initial_speech"), "First utterance did not reach MOSS")
            wait_until(lambda: self.observe().get("initial_pause"), "Pause after first utterance did not reach MOSS")
            audible(phone)
            phone.speak(frames=38)
            tones = audible(phone, 1100)
            first = next(i for i, hz in enumerate(tones) if abs(hz - 1100) <= 100)
            assert all(abs(hz - 600) > 100 and abs(hz - 1900) > 100 for hz in tones[first:]), tones
            wait_until(lambda: self.observe().get("completed"), "New reply did not finish")
            assert self.observe().get("stopped") == self.observe().get("audio_during_playback") == 1
        self.settle()
        print("PASS 插话、片段进度与停止回执、迟到旧音频和同一通话下一轮", flush=True)

    def failures(self):
        for scenario in ("handshake-rejected", "bad-media"):
            self.scenario(scenario)
            with self.phone(status=503):
                pass
            self.settle()
            print(f"PASS {scenario} 返回 SIP 503 并回收", flush=True)
        self.scenario("disconnect")
        with self.phone() as phone:
            wait_until(lambda: self.observe().get("paced_silence"), "Missing initial silence")
            phone.speak()
            phone.accept_remote_hangup()
        self.settle()
        print("PASS 接通后异常断线，主叫收到 BYE", flush=True)

    def cancel(self):
        self.scenario("pending")

        class CancelledPhone(Phone):
            def connect(phone):
                phone.invite()
                wait_until(lambda: self.observe().get("attached_requests"), "Missing pending WebSocket")
                phone.send("CANCEL", 1, "invite")
                phone.response("CANCEL", 1)
                phone.response("INVITE", 1, 487)
                phone.send("ACK", 1, "invite")

        with CancelledPhone(self.target, self.extension):
            pass
        self.settle()
        print("PASS MOSS 加入会话前 CANCEL，WebSocket 与 RTP 回收", flush=True)

    def capacity(self):
        self.scenario("normal")
        with ExitStack() as stack:
            phones = [stack.enter_context(self.phone()) for _ in range(3)]
            rows = sessions(self.http)
            assert len(rows) == 3
            assert len({call["local_rtp_address"] for call in rows.values()}) == 3, rows
            with self.phone(status=503):
                pass
            assert self.observe()["attached_requests"] == 3
            for phone in phones:
                phone.speak()
                audible(phone)
            wait_until(lambda: self.observe().get("completed") == 3, "Overlapping calls did not all complete")
        self.settle()
        with self.phone():
            pass
        self.settle()
        print("PASS 三路独立 RTP、第四路 503、释放后可重新接通", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--expanded", action="store_true")
    parser.add_argument("--through-switch", action="store_true")
    for name in ("sip_port", "http_port", "fixture_port"):
        parser.add_argument(name, type=int)
    options = parser.parse_args()
    probe = Probe(options)
    probe.audio("PCMU")
    if options.expanded:
        probe.audio("PCMA")
        probe.barge()
        probe.failures()
        probe.cancel()
        probe.capacity()
