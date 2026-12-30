"""固定输入与观察窗口。只解码本机 PCM WAV，不调用语音或文字模型。"""
from __future__ import annotations

import audioop
from dataclasses import dataclass
import hashlib
import json
import math
from pathlib import Path
import re
import wave


def digest(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def label(value):
    if not isinstance(value, str) or not re.fullmatch(r"[\w-]{1,64}", value):
        raise ValueError("题号与策略名称只允许字母、数字、汉字、下划线和短横线")
    return value


def milliseconds(row, name, default=None):
    value = row.get(name, default)
    if type(value) not in (int, float) or not math.isfinite(value) or not 0 <= value <= 120000:
        raise ValueError(f"{name} 必须为 0 到 120000 之间的毫秒数")
    return value


def pcm8(path: Path, channel: int):
    with wave.open(str(path), "rb") as audio:
        channels, width, rate, count = audio.getparams()[:4]
        if (channels not in (1, 2) or width != 2 or not 8000 <= rate <= 96000
                or not 0 < count <= 120 * rate or not 0 <= channel < channels):
            raise ValueError("来电要求 8–96 kHz、16 位、单或双声道 PCM WAV，时长不超过 120 秒")
        data = audio.readframes(count)
        if len(data) != count * channels * width:
            raise ValueError("来电音频不完整")
    if channels == 2:
        data = audioop.tomono(data, 2, 1-channel, channel)
    return data if rate == 8000 else audioop.ratecv(data, 2, 1, rate, 8000, None)[0]


@dataclass(frozen=True)
class Sample:
    name: str
    codec: str
    cue: float
    end: float
    window: float
    sources: tuple[str, ...]
    raw: bytes
    encoded: bytes

    @property
    def frames(self):
        return len(self.encoded) // 160

    def summary(self):
        return dict(name=self.name, codec=self.codec, cue=self.cue, end=self.end,
                    window_ms=self.window, input=digest(self.raw), encoded_sha256=digest(self.encoded),
                    source_sha256=self.sources, planned_packets=self.frames)


def sample(row, folder: Path, codec=None):
    name = label(row.get("id"))
    codec = codec or row.get("codec", "PCMA")
    if codec not in ("PCMA", "PCMU"):
        raise ValueError("仅支持 PCMA 或 PCMU")
    cue = milliseconds(row, "cue_ms")
    end = milliseconds(row, "end_ms")
    window = milliseconds(row, "window_ms")
    if not 0 < cue < end < window:
        raise ValueError("要求 0 < cue_ms < end_ms < window_ms，时间相对整段来电起点")
    channel = row.get("channel", 0)
    if type(channel) is not int or channel not in (0, 1):
        raise ValueError("channel 只能为 0 或 1")
    sources = []

    def read(key):
        path = folder / row[key]
        pcm = pcm8(path, channel)
        sources.append(digest(path.read_bytes()))
        return pcm

    if "wav" in row:
        if any(key in row for key in ("first_wav", "second_wav", "second_at_ms")):
            raise ValueError("完整音轨和分段音轨只能选择一种")
        raw = read("wav")
    else:
        first, second = read("first_wav"), read("second_wav")
        first_at = milliseconds(row, "first_at_ms", 0)
        second_at = milliseconds(row, "second_at_ms", cue)
        if first_at >= second_at or second_at > cue:
            raise ValueError("两段音频放置时刻错误")
        first = bytes(2 * round(first_at * 8)) + first
        gap = 2 * round(second_at * 8) - len(first)
        if gap < 0:
            raise ValueError("两段来电互相覆盖")
        raw = first + bytes(gap) + second
    samples = round(window * 8)
    if len(raw) > samples * 2 and audioop.max(raw[samples * 2:], 2) >= 328:
        raise ValueError("固定窗口外仍有来电语音，拒绝截断")
    raw = raw[:samples * 2].ljust(samples * 2, b"\0")
    encode = audioop.lin2alaw if codec == "PCMA" else audioop.lin2ulaw
    encoded = encode(raw + bytes(-len(raw) % 320), 2)
    return Sample(name, codec, cue, end, window, tuple(sources), raw, encoded)


def manifest(path: Path, cases=None, codec=None):
    content = path.read_text(encoding="utf-8-sig")
    if content.lstrip().startswith("["):
        rows = json.loads(content)
    else:
        rows = [json.loads(line) for line in content.splitlines() if line.strip()]
    selected, seen = [], set()
    for row in rows:
        if not isinstance(row, dict):
            raise ValueError("每行必须是一个题目对象")
        if cases and row.get("id") not in cases:
            continue
        item = sample(row, path.parent, codec)
        if (item.name, item.codec) in seen:
            raise ValueError("同题同编码重复，拒绝自动重拨")
        seen.add((item.name, item.codec))
        selected.append(item)
    if not selected or cases and set(cases) - {item.name for item in selected}:
        raise ValueError("找不到指定题目")
    return selected
