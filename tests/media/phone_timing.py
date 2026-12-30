#!/usr/bin/env python3
"""Measure first playout and cutover from actual RTP at a loopback SIP caller."""
import csv
import math
from pathlib import Path
import socket
import struct
import time
import wave

from phone import Phone, sessions, wait_until


def tone(payload):
    if len(set(payload)) <= 3:
        return None
    return 25 * sum(bool((left ^ right) & 0x80) for left, right in zip(payload, payload[1:]))


def receive(phone, inbound, deadline):
    phone.rtp.settimeout(max(.001, deadline - time.monotonic()))
    while time.monotonic() < deadline:
        try:
            packet, source = phone.rtp.recvfrom(2048)
        except socket.timeout:
            return None
        if source == phone.remote_rtp and len(packet) == 172 and packet[1] & 127 == phone.payload_type:
            now, payload = time.monotonic(), packet[12:]
            inbound.append((now, payload))
            return now, tone(payload)
    return None


def decode(value, codec):
    if codec == "PCMU":
        value ^= 255
        magnitude = ((value & 15) * 8 + 132) << ((value >> 4) & 7)
        return (magnitude - 132) * (-1 if value & 128 else 1)
    value ^= 85
    exponent = (value >> 4) & 7
    magnitude = (value & 15) * 16
    magnitude = (magnitude + 264) << (exponent - 1) if exponent else magnitude + 8
    return magnitude * (1 if value & 128 else -1)


def record(path, outbound, inbound, codec):
    """Stereo, with caller input on the left and received audio on the right."""
    origin = min(outbound[0][0], inbound[0][0])
    frames = round((max(outbound[-1][0], inbound[-1][0]) - origin) * 8000) + 160
    pcm = bytearray(frames * 4)
    for channel, track in enumerate((outbound, inbound)):
        for instant, payload in track:
            start = round((instant - origin) * 8000)
            for index, value in enumerate(payload):
                struct.pack_into("<h", pcm, (start + index) * 4 + channel * 2, decode(value, codec))
    with wave.open(str(path), "wb") as recording:
        recording.setparams((2, 2, 8000, 0, "NONE", "not compressed"))
        recording.writeframes(pcm)


def trial(target, extension, http, fixture, index, directory, set_scenario):
    codec = "PCMU" if index % 2 else "PCMA"
    outbound, inbound = [], []
    set_scenario(fixture, "barge-in")
    with Phone(target, extension, codec=codec, on_media_sent=lambda at, payload: outbound.append((at, payload))) as phone:
        phone.speak()
        old = []
        deadline = time.monotonic() + 5
        while len(old) < 6:
            packet = receive(phone, inbound, deadline)
            if packet is None:
                raise AssertionError("Caller did not receive initial response")
            at, frequency = packet
            if frequency is not None and abs(frequency - 600) <= 100:
                old.append(at)
        phone.speak()
        new = []
        deadline = time.monotonic() + 3
        while time.monotonic() < deadline:
            packet = receive(phone, inbound, deadline)
            if packet is None:
                break
            at, frequency = packet
            if frequency is None:
                continue
            if abs(frequency - 600) <= 100:
                old.append(at)
            elif abs(frequency - 1100) <= 100:
                new.append(at)
                if len(new) == 1:
                    deadline = min(deadline, at + .5)
            elif abs(frequency - 1500) <= 100:
                raise AssertionError("Caller received a stale model frame")
        assert len(new) >= 5, f"Only {len(new)} new reply frames reached the caller"
        voiced = [at for at, payload in outbound if payload != phone.silence]
        assert len(voiced) == 46, voiced
        assert old[-1] < new[0], "Old reply resumed after the next reply"
    wait_until(lambda: not sessions(http), "Measured call did not release its media")
    first_ms = (old[0] - voiced[22] - .020) * 1000
    cut_ms = max(0, (old[-1] + .020 - voiced[23]) * 1000)
    if index in (1, 2) or first_ms > 2500 or cut_ms > 600:
        record(directory / f"{index:02d}-{codec}.wav", outbound, inbound, codec)
    print(f"TIMING sample={index} codec={codec} first_ms={first_ms:.2f} cut_ms={cut_ms:.2f}", flush=True)
    return codec, first_ms, cut_ms


def measure(target, extension, http, fixture, destination, set_scenario):
    directory = Path(destination)
    directory.mkdir(parents=True, exist_ok=True)
    results = []
    with (directory / "timing.csv").open("w", newline="") as output:
        writer = csv.writer(output)
        writer.writerow(("sample", "codec", "first_ms", "cut_ms"))
        for index in range(1, 31):
            row = trial(target, extension, http, fixture, index, directory, set_scenario)
            results.append(row)
            writer.writerow((index, *row))
            output.flush()
    rank = math.ceil(len(results) * .95) - 1
    first = sorted(row[1] for row in results)[rank]
    cut = sorted(row[2] for row in results)[rank]
    print(f"TIMING_SUMMARY samples={len(results)} first_p95_ms={first:.2f} cut_p95_ms={cut:.2f}", flush=True)
    assert first <= 2500 and cut <= 600, "Caller RTP timing gates failed"
