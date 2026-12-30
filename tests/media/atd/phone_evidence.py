"""按实际 G.711 收发时刻测量。保留标注与实发两种口径，Java 的“完成”与实收分开。"""
from __future__ import annotations

import array
import audioop
import io
import re
import sys
import wave

from .phone_samples import Sample, digest


def trace_line(row):
    """只提取本次电话的白名单结构，不复制日志、原文或请求头。"""
    parts = row.split()
    if len(parts) < 7 or parts[0] not in ("ATD_PROBE", "ATD_TIMING"):
        return None
    tag, channel, at, kind, owner, through, position = parts[:7]
    if not re.fullmatch(r"[a-fA-F0-9-]{8,64}", channel) or not re.fullmatch(r"[a-z0-9_]{1,48}", kind):
        return None
    if not all(re.fullmatch(r"-?\d{1,20}", s) for s in (at, owner, through, position)):
        return None
    event = dict(channel=channel, at_ns=int(at), kind=kind, owner=int(owner),
                 through=int(through), position=int(position))
    if tag == "ATD_TIMING":
        fields = {}
        for field in parts[7:]:
            if not re.fullmatch(r"[a-z0-9_]{1,48}=-?\d{1,20}", field):
                return None
            key, value = field.split("=")
            fields[key] = int(value)
        event["fields"] = fields
    elif len(parts) != 7:
        return None
    return event


def relative(events, start_ns, window):
    probes = []
    for event in events:
        rx = round((event["at_ns"] - start_ns) / 1e6, 3)
        probes.append(dict(event, rx=rx, in_window=0 <= rx < window))
    return probes


def track(packets, codec, samples):
    """保留到达时间轴。迟到留空，重叠覆盖，绝不按每包 20ms 将空档压缩。"""
    out = bytearray(samples * 2)
    decode = audioop.alaw2lin if codec == "PCMA" else audioop.ulaw2lin
    for at_ms, encoded in packets:
        begin = round(at_ms * 8)
        if begin < 0 or begin >= samples:
            continue
        pcm = decode(encoded, 2)
        end = min(samples * 2, begin * 2 + len(pcm))
        out[begin * 2:end] = pcm[:end - begin * 2]
    return bytes(out)


def stereo(left, right):
    if len(left) != len(right) or len(left) % 2:
        raise ValueError("双轨样本数量不同")
    frames = bytearray(len(left) * 2)
    frames[0::4], frames[1::4] = left[::2], left[1::2]
    frames[2::4], frames[3::4] = right[::2], right[1::2]
    target = io.BytesIO()
    with wave.open(target, "wb") as audio:
        audio.setparams((2, 2, 8000, 0, "NONE", "not compressed"))
        audio.writeframes(frames)
    return target.getvalue()


def spans(pcm, offset=0):
    """20 ms 帧均方根至少 100，首尾定位到幅值至少 328 的样本，合并小于 160 ms 的间隔。"""
    active, merged = [], []
    for start in range(0, len(pcm), 320):
        chunk = pcm[start:start+320]
        if audioop.rms(chunk, 2) < 100 or audioop.max(chunk, 2) < 328:
            continue
        values = array.array("h", chunk)
        if sys.byteorder != "little":
            values.byteswap()
        left = next(i for i, value in enumerate(values) if abs(value) >= 328)
        right = len(values) - next(i for i, value in enumerate(reversed(values)) if abs(value) >= 328)
        a = (offset + start//2 + left) / 8
        b = (offset + start//2 + right) / 8
        active.append([a, b])
        if merged and a - merged[-1][1] < 160:
            merged[-1][1] = b
        else:
            merged.append([a, b])
    return active, merged


def difference(a, b):
    return None if a is None or b is None else round(a-b, 3)


def covers(intervals, at):
    return at is not None and any(a <= at < b for a, b in intervals)


def transmitted_point(tx_times, ms):
    """将题目标注映射回包含该样本的实际发送帧，不假定发包时钟无漂移。"""
    index, within = divmod(ms, 20)
    if int(index) >= len(tx_times):
        return None
    return round(tx_times[int(index)] + within, 3)


def assess(item: Sample, tx, rx, probes, extend_ms=0):
    """tx、rx 的时刻相对首个固定输入包。rx 还携带序号和 RTP 时间戳。"""
    size = round(item.window * 8)
    duration = item.window + extend_ms
    full_tx = [p for p in tx if 0 <= p[0] < duration]
    full_rx = [p for p in rx if 0 <= p[0] < duration]
    tx = [p for p in tx if 0 <= p[0] < item.window]
    rx = [p for p in rx if 0 <= p[0] < item.window]
    all_left = track(full_tx, item.codec, round(duration*8))
    all_right = track(((t, data) for t, _, _, data in full_rx), item.codec, round(duration*8))
    left = all_left[:size*2]
    right = all_right[:size*2]
    _, sent = spans(left)
    _, heard = spans(right)
    times = [t for t, _ in tx]
    cue_actual, end_actual = (transmitted_point(times, t) for t in (item.cue, item.end))
    boundary = item.cue if cue_actual is None else cue_actual
    callers = [s for s in sent if s[1] > boundary-80 and s[0] < item.end+300]
    question_start = callers[0][0] if callers else None
    question_end = callers[-1][1] if callers else None
    initial_voice = [s for s in sent if s[1] <= boundary-80]

    # 第一问未送出、未识别或二次开口前未出声均应单列，不能用新答填旧答。
    events = [e for e in probes if e["in_window"]]
    commits = [e for e in events if e["kind"] in ("commit_draft", "commit_final")]
    first_owners = {e["owner"] for e in events if e["rx"] < boundary and
                    e["kind"] in ("turn_start", "turn_end", "commit_draft", "commit_final")}
    first = [e for e in commits if e["owner"] in first_owners]
    later = [e for e in commits if e["owner"] not in first_owners]
    initial = first[0]["owner"] if first else None
    final = later[0]["owner"] if later else None

    def mark(owner, *kinds):
        return next((e["rx"] for e in events if e["owner"] == owner and e["kind"] in kinds), None)

    def turn(owner):
        result = {"owner": owner}
        for field in ("draft", "draft_first", "draft_reuse", "asr_final", "llm_first", "first_clause",
                      "tts_request", "tts_audio", "release", "first_sent", "first_content", "queue_cleared",
                      "response_complete", "response_limited", "done", "cancel", "recovery_needed", "synthesis_failed"):
            result[field] = mark(owner, field)
        result["commit"] = mark(owner, "commit_draft", "commit_final")
        result["commit_to_content_ms"] = difference(result["first_content"], result["commit"])
        result["effective_request"] = result["draft"] if result["draft_reuse"] is not None else result["commit"]
        return result

    old, new = turn(initial), turn(final)
    # RTP 的首个新答包不早于 Java 允许放音。旧答即使在第二问末声后恢复也仍算作旧声。
    notice_at = next((e["rx"] for e in events if e["kind"] == "notice_requested"), None)
    limit = size if notice_at is None else round(notice_at * 8)
    cut = limit if new["release"] is None else max(0, min(limit, round(new["release"] * 8)))
    old_frames, old_audio = spans(right[:cut * 2])
    _, new_audio = spans(right[cut * 2:limit * 2], cut)
    old_end = old_audio[-1][1] if initial is not None and old_audio else None
    onset = new_audio[0][0] if new_audio else None
    overlap = initial is not None and covers(old_frames, question_start)
    gaps = sum((b[1]-a[1]) % 65536 != 1 for a, b in zip(rx, rx[1:]))
    early = onset is not None and onset < item.end
    issues = []
    if len(first) != 1:
        issues.append("missing_initial_commit" if not first else "multiple_initial_commits")
    if len(later) != 1:
        issues.append("missing_followup_commit" if not later else "multiple_followup_commits")
    if not initial_voice or not callers:
        issues.append("missing_caller_audio")
    if old_end is None:
        issues.append("missing_first_voice")
    if not overlap:
        issues.append("no_actual_overlap")
    if onset is None:
        issues.append("missing_followup_voice")
    if early:
        issues.append("premature_voice")
    if gaps:
        issues.append("rtp_sequence_gap")
    if new["response_limited"] is not None:
        issues.append("response_limited")
    if new["first_content"] is None:
        issues.append("missing_content_receipt")
    if any(e["kind"] in {"failed", "recovery_needed", "synthesis_failed", "notice_requested"} for e in events):
        issues.append("engine_failure")
    finished = new["done"] is not None and bool(new_audio)
    if final is not None and not finished:
        issues.append("unfinished_at_window")
    state = ("missing" if onset is None else "limited" if new["response_limited"] is not None
             else "complete" if finished else "cancelled" if new["cancel"] is not None else "truncated")
    record = dict(
        **item.summary(), initial=initial, final=final, transmitted=sent, received=heard, notice_ms=notice_at,
        initial_audio=old_audio, followup_audio=new_audio, cue_sent_ms=cue_actual, end_sent_ms=end_actual,
        first_utterance_start_ms=initial_voice[0][0] if initial_voice else None,
        first_utterance_end_ms=initial_voice[-1][1] if initial_voice else None,
        followup_start_ms=question_start, followup_end_ms=question_end, old_end_ms=old_end,
        new_voice_ms=onset, overlap=overlap, overlap_at_cue=initial is not None and covers(old_frames, item.cue),
        overlap_merged=initial is not None and covers(old_audio, question_start),
        tail=difference(old_end, item.cue), voice=difference(onset, item.end),
        tail_actual_ms=difference(old_end, question_start), voice_actual_ms=difference(onset, question_end),
        request_ms=difference(new["effective_request"], item.end),
        commit_ms=difference(new["commit"], item.end), content_ms=difference(new["first_content"], item.end),
        first_turn=old, second_turn=new, done=finished, truncated=state == "truncated",
        playback=state, issues=issues, gaps=gaps, commits=len(commits), probes=probes,
        tx_ms=times, rx_packets=[[t, seq, stamp] for t, seq, stamp, _ in rx],
        tx_sha256=digest(b"".join(data for _, data in tx)),
        rx_sha256=digest(b"".join(data for _, _, _, data in rx)))
    # 正式判定完成后才查看延长窗口，严禁用延长期间的首答或回执回填缺失值。
    extended = [e for e in probes if boundary <= e["rx"] < duration]
    owner = final if final is not None else next((e["owner"] for e in extended
            if e["kind"] in ("commit_draft", "commit_final") and e["owner"] not in first_owners), None)
    done_at = next((e["rx"] for e in extended if e["owner"] == owner and e["kind"] == "done"), None)
    release = next((e["rx"] for e in extended if e["owner"] == owner and e["kind"] == "release"), None)
    index = round(8 * (duration if release is None else max(0, release)))
    notice = next((e["rx"] for e in probes if 0 <= e["rx"] < duration and
                   e["kind"] == "notice_requested"), duration)
    _, followup_extended = spans(all_right[index*2:2*round(notice*8)], index)
    record.update(extend_ms=extend_ms, recording_ms=duration, done_extended=done_at is not None and bool(followup_extended),
                  extended=dict(owner=owner, done_at_ms=done_at, followup_audio=followup_extended,
                                rx_packets=[[t, seq, stamp] for t, seq, stamp, _ in full_rx if t >= item.window]))
    return record, stereo(all_left, all_right)
