#!/usr/bin/env python3
"""Assert streaming reply and cancellation against real loopback SIP/RTP."""
import argparse
import math
import threading
from concurrent.futures import ThreadPoolExecutor
from urllib.request import urlopen

from phone import Phone, sessions, wait_until
from rtp_probe import evidence, set_scenario
from streaming_fixture import REPLIES, STIMULUS


def hear(phone, frequency, duration=5):
    tones = phone.hear(duration, frequency=frequency, frames=5)
    assert sum(abs(tone - frequency) <= 65 for tone in tones) >= 5, (frequency, tones)
    return tones


def speak(phone, frequency):
    levels = (0x9f, 0x1f) if phone.codec == "PCMU" else (0xaa, 0x2a)
    frame = bytes(levels[math.sin(2 * math.pi * frequency * i / 8000) < 0] for i in range(160))
    phone.pending.extend((phone.payload_type, frame, 0) for _ in range(20))


class Probe:
    def __init__(self, args):
        self.http = f"http://127.0.0.1:{args.http_port}"
        self.fixture = f"http://127.0.0.1:{args.fixture_port}"
        self.target = "127.0.0.1", args.sip_port
        self.extension = "9900" if args.through_switch else "test"

    def observe(self):
        return evidence(self.fixture)

    def status(self):
        rows = sessions(self.http)
        assert len(rows) == 1, rows
        return next(iter(rows.values()))["speech_status"]["state"]

    def metrics(self):
        with urlopen(self.http + "/actuator/prometheus", timeout=2) as response:
            return response.read().decode()

    def sent_frames(self):
        return int(float(next(line.split()[-1] for line in self.metrics().splitlines()
                              if line.startswith("speech_gateway_streaming_rtp_frames_total "))))

    def settle(self):
        wait_until(lambda: not sessions(self.http), "SIP sessions still active")
        def empty():
            counters = self.observe()
            return counters if not any(counters.get(key) for key in ("asr_active", "tts_active", "stream_active")) else None

        snapshot = wait_until(empty, "Streaming connections still active", timeout=5)
        assert not snapshot.get("fixture_protocol_error") and not snapshot.get("asr_bad_pacing"), snapshot
        return snapshot

    def scenario(self, name):
        self.settle()
        set_scenario(self.fixture, name)

    def phone(self, codec="PCMU", status=200):
        return Phone(self.target, self.extension, codec=codec, answer_status=status)

    def first_audio(self, codec, scenario):
        self.scenario(scenario)
        sent_before = self.sent_frames()
        with self.phone(codec) as phone:
            wait_until(lambda: self.observe().get("asr_packet", 0) >= 3, "ASR did not receive paced silence")
            assert not self.observe().get("rpc") and self.status() == "ready"
            phone.speak()
            heard = hear(phone, 600)
            snap = self.observe()
            assert snap["rpc"] == snap["tts_first_text"] == 1, snap
            assert not snap.get("business_done") and not snap.get("tts_tail_text"), snap
            tones = heard + phone.hear(1.4)
            first = [i for i, tone in enumerate(tones) if abs(tone - 600) < 70]
            # The zero padding in the final partial frame lowers the zero-crossing estimate.
            second = [i for i, tone in enumerate(tones) if 1700 <= tone <= 2020]
            assert first and second and first[-1] < second[0], tones
            assert self.sent_frames() - sent_before == 29
            if self.extension == "9900":
                print(f"  网关发送 29 帧，FreeSWITCH 主叫分句收到 {len(first)}/17 和 {len(second)}/12 帧",
                      flush=True)
            else:
                assert len(first) == 17 and len(second) == 12, tones
            wait_until(lambda: self.observe().get("tts_done") == 2, "Two TTS tasks did not complete")
            assert self.observe()["rpc"] == self.observe()["tts_tail_text"] == 1
        assert self.settle()["asr_end"] == 1
        print(f"PASS {codec} 连续静音、稳态去重、业务结束前播报和挂断", flush=True)

    def barge(self, scenario):
        self.scenario(scenario)
        with self.phone() as phone:
            phone.speak()
            hear(phone, 600)
            if scenario == "completed-barge":
                wait_until(lambda: self.observe().get("tts_done") == 1, "Old synthesis did not finish")
            phone.speak(frames=20)
            wait_until(lambda: self.observe().get("cancel") == 1, "Barge-in did not cancel the old business turn")
            tones = hear(phone, 1100)
            first_new = next(i for i, tone in enumerate(tones) if abs(tone - 1100) <= 65)
            assert all(abs(tone - 600) > 95 and not 1700 <= tone <= 2020 for tone in tones[first_new:]), tones
            expected = 3 if scenario == "completed-barge" else 2
            wait_until(lambda: self.observe().get("tts_done") == expected, "Replacement reply did not finish")
            assert self.observe()["rpc"] == 2
        assert self.settle()["voice_ids"] == 1
        print(f"PASS {scenario} 插话清理旧轮，原 ASR 连接继续识别", flush=True)

    def hangup(self):
        self.scenario("cancel-stream")
        with self.phone() as phone:
            phone.speak()
            hear(phone, 600)
            assert self.observe()["stream_active"] == self.observe()["tts_active"] == 1
        snapshot = self.settle()
        assert snapshot["cancel"] == 1 and snapshot["asr_end"] == 1 and not snapshot.get("business_done"), snapshot
        print("PASS 播报中 BYE 取消流、TTS 与 ASR", flush=True)

    def reply_failure(self, scenario, recovers=False, provider="业务"):
        self.scenario(scenario)
        with self.phone() as phone:
            phone.speak()
            wait_until(lambda: self.status() == "degraded", "Reply failure did not degrade", timeout=8)
            wait_until(lambda: self.observe().get("cancel") == 1, "Business failure did not cancel")
            assert not self.observe().get("tts_done")
            if recovers:
                phone.speak()
                hear(phone, 600)
                wait_until(lambda: self.status() == "ready", "Next turn did not recover")
        self.settle()
        print(f"PASS {provider}故障 {scenario} 正确终止当前轮", flush=True)

    def reconnect(self):
        self.scenario("reconnect")
        with self.phone() as phone:
            # This stimulus ends before the reconnect backoff so the next utterance is distinct.
            phone.speak(frames=5)
            wait_until(lambda: self.observe().get("reconnected_packet", 0) >= 2 and self.status() == "ready",
                       "ASR did not reconnect")
            assert not self.observe().get("rpc"), self.observe()
            phone.speak()
            hear(phone, 600)
            assert self.observe()["rpc"] == 1, self.observe()
        assert self.settle()["voice_ids"] == 2
        print("PASS 通话内 ASR 断线重连，新 voice_id 和后续回合正常", flush=True)

    def asr_unavailable(self, initial):
        self.scenario("reject-asr" if initial else "exhaust-asr")
        with self.phone(status=503 if initial else 200) as phone:
            if not initial:
                phone.accept_remote_hangup()
        counters = self.settle()
        assert counters["voice_ids"] == (1 if initial else 3), counters
        with urlopen(self.http + "/actuator/health", timeout=2) as response:
            assert response.status == 200
        print(f"PASS ASR {'应答前 503' if initial else '重连耗尽后 BYE'}，网关健康", flush=True)

    def cancel_during_setup(self):
        self.scenario("stall-asr")
        fixture = self.observe

        class CancelPhone(Phone):
            def connect(self):
                self.invite()
                wait_until(lambda: fixture().get("asr_active") == 1, "ASR handshake did not start")
                self.send("CANCEL", 1, "invite")
                self.response("CANCEL", 1)
                self.response("INVITE", 1, 487)
                self.send("ACK", 1, "invite")

        with CancelPhone(self.target, self.extension):
            self.settle()
        assert self.observe()["voice_ids"] == 1 and not self.observe().get("rpc")
        print("PASS ASR 等待确认期间 SIP CANCEL 关闭 WebSocket", flush=True)

    def load(self):
        self.scenario("normal")
        for _ in range(3):
            barrier = threading.Barrier(8, timeout=8)

            def call(index):
                with self.phone("PCMA" if index % 2 else "PCMU") as phone:
                    barrier.wait()
                    speak(phone, STIMULUS[index])
                    tones = hear(phone, REPLIES[index])
                    assert all(abs(tone - REPLIES[index]) <= 65 for tone in tones), (index, tones)
                    barrier.wait()

            with ThreadPoolExecutor(max_workers=8) as pool:
                list(pool.map(call, range(8)))
            self.settle()
        snapshot = self.settle()
        assert snapshot["voice_ids"] == snapshot["rpc"] == snapshot["asr_end"] == 24, snapshot
        metrics = self.metrics()
        assert "speech_gateway_streaming_calls 0.0" in metrics
        assert "speech_gateway_streaming_replies 0.0" in metrics
        assert 'stage="first_audible_rtp"' in metrics
        print("PASS 24 通，峰值 8 路，独立音色标记，无串音或残留，指标可读取", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("sip_port", type=int)
    parser.add_argument("http_port", type=int)
    parser.add_argument("fixture_port", type=int)
    parser.add_argument("--through-switch", action="store_true")
    parser.add_argument("--expanded", action="store_true")
    args = parser.parse_args()
    probe = Probe(args)
    probe.first_audio("PCMU", "normal")
    if args.expanded:
        probe.first_audio("PCMA", "final-only")
        probe.barge("barge")
        probe.barge("completed-barge")
        probe.hangup()
        probe.reply_failure("bad-rpc")
        probe.reply_failure("short-eof", recovers=True)
        probe.reply_failure("tts-error-first", recovers=True, provider="阿里 TTS")
        if not args.through_switch:
            probe.reply_failure("idle-reply")
            probe.reply_failure("slow-rpc")
            probe.asr_unavailable(initial=True)
            probe.cancel_during_setup()
        probe.reconnect()
        probe.asr_unavailable(initial=False)
        probe.load()
