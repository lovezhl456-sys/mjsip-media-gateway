"""只用于两段输入应合为一问的合成 SIP 对照。不输出录音、口令、转写或原始事件。"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
from pathlib import Path
import re
from statistics import median

DIGEST = re.compile(r"[0-9a-f]{64}")
KEY = re.compile(r"[A-Za-z0-9_-]{1,64}")
HEALTH = ("/healthz", "/actuator/health", "/actuator/prometheus")


def when(value, limit):
    if type(value) not in (int, float) or not math.isfinite(value) or not 0 <= value < limit:
        raise ValueError("缺少窗口内有效的实收时刻")
    return value


def read_case(folder, key, arm):
    if not KEY.fullmatch(key) or not KEY.fullmatch(arm):
        raise ValueError("仅使用不含个人信息的题号和组名")
    choices = [folder / f"{key}-{arm}-{codec}.json" for codec in ("PCMA", "PCMU")]
    found = [p for p in choices if p.is_file()]
    if len(found) != 1:
        raise ValueError(f"{key} 缺少记录或存在多种编码，请分开比对")
    path = found[0]
    item = json.loads(path.read_text(encoding="utf-8"))
    if (item["name"] != key or item["arm"] != arm
            or item["codec"] not in ("PCMA", "PCMU") or not path.stem.endswith("-" + item["codec"])):
        raise ValueError(f"{key} 题号、组别或编码不符")
    if (item["released"] is not True or item["session_started"] is not True or item["failures"] != []
            or item["rejected_packets"] != 0 or item["gaps"] != 0
            or any(item["checks"].get(url) != 200 for url in HEALTH)):
        raise ValueError(f"{key} 呼叫、输入、收包或释放校验失败")
    audio = path.with_suffix(".wav")
    if (item["wav"] != audio.name or not audio.is_file() or audio.is_symlink()
            or hashlib.sha256(audio.read_bytes()).hexdigest() != item["wav_sha256"]):
        raise ValueError(f"{key} 实收录音与记录不一致")
    for field in ("input", "encoded_sha256", "manifest_sha256"):
        if not DIGEST.fullmatch(item[field]):
            raise ValueError(f"{key} 输入摘要无效")
    return item


def assess(item):
    limit = item["window_ms"]
    if type(limit) is not int or limit <= 0:
        raise ValueError("录音窗口无效")
    boundary = when(item["followup_end_ms"], limit)
    if not when(item["first_utterance_end_ms"], limit) < when(item["followup_start_ms"], limit) < boundary:
        raise ValueError("两段实发人声的顺序异常")
    events = [p for p in item["probes"] if p["in_window"]]
    commits = [when(e["rx"], limit) for e in events if e["kind"] in ("commit_draft", "commit_final")]
    if len(commits) != item["commits"]:
        raise ValueError("提交次数与事件不符")
    voices = []
    for start, end in item["received"]:
        if not when(start, limit) < end <= limit:
            raise ValueError("实收有声区间异常")
        voices.append(start)
    # 缺少实收时不报成未抢答。原工具的第二轮缺失标记不适用于应合并为一轮的题。
    return dict(commits=len(commits), early_commit=bool(commits and min(commits) < boundary),
                early_voice=min(voices) < boundary if voices else None,
                voice_ms=round(min(voices) - boundary, 3) if voices else None,
                commit_ms=round(min(commits) - boundary, 3) if commits else None,
                hold=any(e["kind"] == "ten_hold" for e in events),
                resumed=any(e["kind"] == "ten_resumed" for e in events),
                failed=any(e["kind"] in ("failed", "synthesis_failed", "notice_requested") for e in events))


def comparable(value):
    return (value["commits"] == 1 and not value["early_commit"]
            and value["early_voice"] is False and not value["failed"])


def compare(root, baseline, candidate, keys):
    if baseline == candidate or not keys or len(set(keys)) != len(keys):
        raise ValueError("需提供两个不同组名和不重复的匿名题号")
    rows = []
    for key in keys:
        left, right = (read_case(root / arm, key, arm) for arm in (baseline, candidate))
        # 额外观察时间只记录尾部。以拨测工具核对过的计划输入为准，不将额外静音算进来。
        for field in ("manifest_sha256", "input", "encoded_sha256", "window_ms", "cue", "end", "codec"):
            if left[field] != right[field]:
                raise ValueError(f"{key} 输入条件不一致（{field}）")
        rows.append(dict(case=key, codec=left["codec"], encoded=left["encoded_sha256"],
                         baseline=assess(left), candidate=assess(right)))
    summaries = {}
    for name in ("baseline", "candidate"):
        values = [row[name] for row in rows]
        summaries[name] = dict(early_commits=sum(v["early_commit"] for v in values),
                               early_voices=sum(v["early_voice"] is True for v in values),
                               missing_audio=sum(v["early_voice"] is None for v in values),
                               multiple=sum(v["commits"] > 1 for v in values),
                               missing_commit=sum(not v["commits"] for v in values),
                               failures=sum(v["failed"] for v in values))
    diffs = [r["candidate"]["voice_ms"] - r["baseline"]["voice_ms"] for r in rows
             if comparable(r["baseline"]) and comparable(r["candidate"])]
    return dict(n=len(rows), arms=[baseline, candidate], summary=summaries, matched=len(diffs),
                median_voice_delta_ms=round(median(diffs), 3) if diffs else None, rows=rows)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path, help="包含两组拨测输出目录的私有父目录")
    parser.add_argument("--baseline", default="off")
    parser.add_argument("--candidate", default="guard")
    parser.add_argument("--cases", required=True, nargs="+")
    args = parser.parse_args()
    try:
        print(json.dumps(compare(args.root, args.baseline, args.candidate, args.cases), ensure_ascii=False, indent=2))
    except (OSError, ValueError, KeyError, TypeError) as exc:
        parser.error(str(exc) if type(exc) is ValueError else "缺少必需字段或拨测文件不可用")
