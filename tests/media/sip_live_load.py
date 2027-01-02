#!/usr/bin/env python3
"""Drive full-duplex audio on real SIP dialogs plus a separate short-call route."""
import concurrent.futures
import json
import math
import os
from pathlib import Path
from uuid import UUID, uuid5
import re
import selectors
import socket
import struct
import sys
import time
from urllib.request import urlopen

from phone import Phone, sessions, wait_until
from recording_evidence import CallCapture, retain_evidence

NS = 1_000_000_000
FRAME = 20_000_000
REVIEW = os.environ.get("SIP_LOAD_REVIEW_DIRECTORY")
NAMESPACE = UUID(os.environ["SIP_LOAD_RECORDING_NAMESPACE"]) if REVIEW else None


def probe_id(index):
    return "probe-" + uuid5(NAMESPACE, str(index)).hex


def percentile(values, fraction):
    values = sorted(values)
    return values[max(0, math.ceil(len(values) * fraction) - 1)] if values else 0


class Call:
    def __init__(self, index, phone):
        self.index = index
        self.phone = phone
        self.frequency = 500 + index % 8 * 150
        levels = (0x9F, 0x1F) if phone.codec == "PCMU" else (0xAA, 0x2A)
        wave = bytes(levels[int((i * self.frequency // 4000) & 1)] for i in range(160))
        self.packet = bytearray(12) + wave
        self.last_sequence = None
        self.last_voiced = None
        self.total = 0
        self.voiced = 0
        self.correct = 0
        self.missing = 0
        self.intervals = []
        self.capture = CallCapture(probe_id(index), phone.codec) if REVIEW else None
        self.phone.rtp.setblocking(False)

    def send(self, frame_id):
        struct.pack_into("!BBHII", self.packet, 0, 0x80, self.phone.payload_type,
                         frame_id & 0xffff, (frame_id * 160) & 0xffffffff, self.phone.ssrc)
        self.phone.rtp.sendto(self.packet, self.phone.remote_rtp)
        if self.capture:
            self.capture.add(True, time.monotonic_ns(), self.packet)

    def drain(self, measuring):
        while True:
            try:
                packet, source = self.phone.rtp.recvfrom(2048)
            except BlockingIOError:
                return
            if source != self.phone.remote_rtp or len(packet) != 172 or packet[1] & 127 != self.phone.payload_type:
                continue
            if not measuring:
                continue
            self.total += 1
            seq = struct.unpack_from("!H", packet, 2)[0]
            if self.last_sequence is not None:
                gap = (seq - self.last_sequence - 1) & 0xffff
                if gap < 32768:
                    self.missing += gap
            self.last_sequence = seq
            pcm = packet[12:]
            crossings = sum(bool((left ^ right) & 0x80) for left, right in zip(pcm, pcm[1:]))
            now = time.monotonic_ns()
            if self.capture:
                self.capture.add(False, now, packet, crossings >= 8)
            if crossings < 8:
                continue
            self.voiced += 1
            if abs(crossings * 25 - self.frequency) <= 75:
                self.correct += 1
            if self.last_voiced is not None:
                self.intervals.append((now - self.last_voiced) / 1_000_000)
            self.last_voiced = now


class LoadPhone(Phone):
    def invite(self):
        while self.rtp.getsockname()[1] == 65535:
            previous = self.rtp
            self.rtp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            try:
                self.rtp.bind(("127.0.0.1", 0))
            finally:
                previous.close()
        return super().invite()

    def response(self, method, sequence, status=200):
        deadline = time.monotonic() + self.response_timeout
        while time.monotonic() < deadline:
            self.sip.settimeout(max(0.01, deadline - time.monotonic()))
            wire, source = self.sip.recvfrom(8192)
            if source != self.target or not wire.startswith(b"SIP/2.0 "):
                continue
            reply = wire.decode("ascii")
            if (not reply.startswith("SIP/2.0 1")
                    and re.search(rf"(?im)^CSeq:\s*{sequence}\s+{method}\s*$", reply)):
                assert reply.startswith(f"SIP/2.0 {status} "), reply.splitlines()[0]
                return reply
        raise AssertionError(f"SIP {method} {sequence} did not receive {status}")


def gauges(http):
    with urlopen(f"{http}/actuator/prometheus", timeout=2) as response:
        body = response.read().decode()
    matches = re.findall(r"(?m)^speech_gateway_media_slots_used(?:\{[^\n]*\})? (\d+(?:\.\d+)?)$", body)
    assert matches, "media slot gauge not visible"
    return sum(float(value) for value in matches)


def run(sip, http, count, seconds, short_cps, existing_calls=0):
    target = ("127.0.0.1", sip)
    http = f"http://127.0.0.1:{http}"
    calls = []

    def open_live(index):
        phone = LoadPhone(target, "9902", codec="PCMA" if index % 2 else "PCMU", send_media=False,
                          invite_headers={"X-Mjsip-Probe": probe_id(index)} if REVIEW else None)
        started = time.monotonic_ns()
        phone.__enter__()
        return Call(index, phone), (time.monotonic_ns() - started) / 1_000_000

    def short_call(_index):
        started = time.monotonic_ns()
        with LoadPhone(target, "9901", send_media=False, response_timeout=4) as _phone:
            duration = (time.monotonic_ns() - started) / 1_000_000
            time.sleep(0.24)
        return duration

    def end_live(call):
        call.phone.__exit__()

    with concurrent.futures.ThreadPoolExecutor(max_workers=12) as setup, selectors.DefaultSelector() as selector:
        try:
            setup_results = [setup.submit(open_live, index) for index in range(count)]
            setup_times = []
            failures = []
            for future in setup_results:
                try:
                    call, latency = future.result()
                    calls.append(call)
                    setup_times.append(latency)
                    selector.register(call.phone.rtp, selectors.EVENT_READ, call)
                except Exception as failure:
                    failures.append(str(failure))
            print(json.dumps({"phase": "setup", "live": len(calls), "failures": failures,
                              "active": len(sessions(http)), "slots": gauges(http),
                              "invite_p95_ms": percentile(setup_times, .95)}), flush=True)
            assert not failures and len(calls) == count and len(sessions(http)) == count + existing_calls
            assert gauges(http) == count + existing_calls
            start = time.monotonic_ns() + 1_000_000_000
            finish = start + NS * seconds
            next_frame = start - 1_000_000_000
            frame_id = 0
            frame_delays = []
            expected_sent = 0
            scheduled_short = 0
            short_tasks = []
            with concurrent.futures.ThreadPoolExecutor(max_workers=24) as short_pool:
                while (now := time.monotonic_ns()) < finish:
                    measuring = now >= start
                    if measuring:
                        while (scheduled_short < short_cps * seconds
                               and now >= start + scheduled_short * NS // max(1, short_cps)):
                            short_tasks.append(short_pool.submit(short_call, scheduled_short))
                            scheduled_short += 1
                    if now >= next_frame:
                        delay = now - next_frame
                        if measuring:
                            frame_delays.append(delay / 1_000_000)
                        if delay >= FRAME:
                            skipped = delay // FRAME
                            frame_id += skipped
                            next_frame += skipped * FRAME
                        for call in calls:
                            call.send(frame_id)
                        if measuring:
                            expected_sent += 1
                        frame_id += 1
                        next_frame += FRAME
                    wait_ns = max(0, min(5_000_000, next_frame - time.monotonic_ns()))
                    for key, _ in selector.select(wait_ns / NS):
                        key.data.drain(measuring)
                short_failures = []
                durations = []
                for task in short_tasks:
                    try:
                        durations.append(task.result())
                    except Exception as failure:
                        short_failures.append(str(failure))
            gaps = [gap for call in calls for gap in call.intervals]
            usable = min(call.correct for call in calls)
            result = {"phase": "media", "seconds": seconds, "live": len(calls),
                      "short_started": scheduled_short, "short_succeeded": len(durations),
                      "short_failures": short_failures, "short_invite_p95_ms": percentile(durations, .95),
                      "short_invite_p99_ms": percentile(durations, .99), "sent_per_call": expected_sent,
                      "rtp_received": sum(call.total for call in calls), "rtp_missing": sum(call.missing for call in calls),
                      "voiced_received": sum(call.voiced for call in calls),
                      "voiced_correct": sum(call.correct for call in calls), "worst_correct": usable,
                      "voiced_gap_p99_ms": percentile(gaps, .99), "voiced_gap_max_ms": max(gaps, default=0),
                      "caller_send_p99_ms": percentile(frame_delays, .99),
                      "active_after_churn": len(sessions(http))}
            print(json.dumps(result), flush=True)
            assert usable >= expected_sent * 0.85, "a call lost a large part of expected echo"
            assert result["voiced_correct"] >= result["voiced_received"] * 0.99
            assert result["active_after_churn"] == count + existing_calls
        finally:
            for call in calls:
                selector.unregister(call.phone.rtp)
            cleanup = [setup.submit(end_live, call) for call in calls]
            for completed in cleanup:
                completed.result()
    wait_until(lambda: len(sessions(http)) == existing_calls and gauges(http) == existing_calls,
               "load calls and media resources drain", timeout=8)
    print(json.dumps({"phase": "drain", "active": existing_calls, "slots": existing_calls}), flush=True)
    if REVIEW:
        retain_evidence(calls, Path(REVIEW))
    assert not short_failures and len(durations) == short_cps * seconds


if __name__ == "__main__":
    run(*map(int, sys.argv[1:]))
