"""回环信号由独立 FFmpeg、libopus 和待验包的 G.729 发送端生成。每个样本均为合成单音。"""
import ctypes as ct
from ctypes.util import find_library
import math
import os
from pathlib import Path
import struct
import subprocess
from zipfile import ZipFile

OPUS = 115
G722 = 9
G729 = 18
RATE = {OPUS: 16000, G722: 16000, G729: 8000}
TONE = {OPUS: 5100, G722: 4600, G729: 650}
MAPPING = {OPUS: "opus/48000/2", G722: "G722/8000", G729: "G729/8000"}


def ffmpeg(src, dst, data):
    return subprocess.run(["ffmpeg", "-hide_banner", "-loglevel", "error", *src, "-i", "pipe:0", *dst, "pipe:1"],
                          input=data, capture_output=True, check=True).stdout


def opus(frames, encode):
    name = os.environ.get("TEST_OPUS_LIBRARY") or find_library("opus")
    if not name and Path("/opt/homebrew/lib/libopus.dylib").is_file():
        name = "/opt/homebrew/lib/libopus.dylib"
    if not name:
        raise RuntimeError("需要本机 libopus 共享库，或指定 TEST_OPUS_LIBRARY")
    lib = ct.CDLL(name)
    counter = ct.c_int()
    prefix = "opus_encoder" if encode else "opus_decoder"
    create = getattr(lib, prefix + "_create")
    create.restype = ct.c_void_p
    destroy = getattr(lib, prefix + "_destroy")
    destroy.argtypes = [ct.c_void_p]
    args = [16000, 1] + ([2049] if encode else []) + [ct.byref(counter)]
    handle = ct.c_void_p(create(*args))
    assert handle.value and counter.value == 0
    transform = lib.opus_encode if encode else lib.opus_decode
    transform.argtypes = [ct.c_void_p, ct.c_char_p, ct.c_int, ct.c_void_p, ct.c_int] + ([] if encode else [ct.c_int])
    result = []
    try:
        for data in frames:
            output = ct.create_string_buffer(1275 if encode else 640)
            if encode:
                assert len(data) == 640
                n = transform(handle, data, 320, output, 1275)
                assert 0 < n <= 1275
                result.append(output.raw[:n])
            else:
                assert transform(handle, data, len(data), output, 320, 0) == 320
                result.append(output.raw)
    finally:
        destroy(handle)
    return result


def prepare(jar, temp):
    with ZipFile(jar) as archive:
        for entry in archive.namelist():
            if entry.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/")) and not entry.endswith("/"):
                archive.extract(entry, temp)
    cp = "BOOT-INF/classes" + os.pathsep + "BOOT-INF/lib/*"
    subprocess.run(["java", "-cp", cp, str(Path(__file__).with_name("SendG729.java").resolve()), "g729.bin"],
                   check=True, cwd=temp)
    g729 = (temp / "g729.bin").read_bytes()
    assert len(g729) == 2000
    def wave(f):
        return struct.pack("<320h", *(round(9500*math.sin(i*math.tau*f/16000)) for i in range(320)))
    g722 = ffmpeg(["-f", "s16le", "-ar", "16000", "-ac", "1"], ["-c:a", "g722", "-f", "g722"], wave(TONE[G722])*100)
    assert len(g722) == 16000
    return {G729: [g729[i:i+20] for i in range(0, len(g729), 20)],
            G722: [g722[i:i+160] for i in range(0, len(g722), 160)],
            OPUS: opus([wave(TONE[OPUS])]*100, True)}


def decode(pt, frames):
    if pt == OPUS:
        return b"".join(opus(frames, False))
    fmt = "g722" if pt == G722 else "g729"
    return ffmpeg(["-f", fmt], ["-ar", str(RATE[pt]), "-ac", "1", "-f", "s16le"], b"".join(frames))


def levels(pt, payloads, frequency):
    data = decode(pt, payloads)
    step = RATE[pt]//50
    scores = []
    for k in range(0, len(data)-2*step+1, 2*step):
        pcm = struct.unpack_from("<%dh" % step, data, k)
        w = math.tau*frequency/RATE[pt]
        x = sum(y*math.cos(w*n) for n, y in enumerate(pcm))
        y = sum(y*math.sin(w*n) for n, y in enumerate(pcm))
        scores.append(2*math.hypot(x, y)/step)
    return scores
