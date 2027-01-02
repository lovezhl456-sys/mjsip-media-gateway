"""动作名称来自 Java 解码器。这里补充使用约束与可由隔离回环复核的匿名样本。"""

from __future__ import annotations

import json
from typing import Any

COMMAND_ID = "00000000-0000-4000-8000-000000000021"
REFERENCE = "00000000-0000-4000-8000-000000000022"
TARGET = dict(
    callId="00000000-0000-4000-8000-000000000023",
    leg="A",
    expectedRevision=2,
    generation=3,
)
PEER = dict(
    callId="00000000-0000-4000-8000-000000000024",
    leg="A",
    expectedRevision=1,
    generation=2,
)
# 中文名、查询别名、前置条件、字段可选值、请求增量、成功状态、关联编号。
COMMANDS: dict[str, tuple[str, str, str, str, dict[str, Any], str, str]] = {
    "setMute": (
        "静音与解除",
        "输入静音 输出静音 静音输入 静音输出 解除静音 取消静音 恢复输入 恢复输出",
        "仅原服务或桥接中可用。先断开 Agent。静音期间不能绑定新 Agent，按键单独处理。",
        "direction 选 input 或 output，muted 用 true 或 false。输入指本腿说话，输出指本腿听到的声音。",
        dict(direction="output", muted=True),
        "done",
        "",
    ),
    "hold": (
        "保持通话",
        "等待 暂停通话",
        "先解除静音并断开 Agent。已有提示会被撤销。",
        "无附加字段。重复保持不会再次换代。",
        {},
        "done",
        "",
    ),
    "resumeCall": (
        "恢复通话",
        "解除保持 取消保持 回切",
        "仅能解除操作员保持。播放暂停请用继续播放。",
        "无附加字段。操作完成后读取新代次。",
        {},
        "done",
        "",
    ),
    "play": (
        "播放提示",
        "播放音频 播放提示音 排队播放 替换播放 提示音",
        "先解除静音并断开 Agent。只向当前通话腿播放登记的提示。",
        "clip 取 workspace.prompts 的 id，direction 固定 output。mode 选 ifIdle、replace 或 enqueue，最多再排三条。",
        dict(clip="test", direction="output", mode="ifIdle"),
        "queued",
        REFERENCE,
    ),
    "pausePlayback": (
        "暂停播放",
        "暂停提示音 播放暂停",
        "当前提示正在播放。按已发帧暂停，保留播放游标。",
        "playId 取本腿 controls.playId。",
        dict(playId=REFERENCE),
        "done",
        REFERENCE,
    ),
    "resumePlayback": (
        "继续播放",
        "恢复播放 续播",
        "该提示已暂停且没有被替换。旧代次的回执不推进游标。",
        "playId 取当前暂停的提示编号。",
        dict(playId=REFERENCE),
        "done",
        REFERENCE,
    ),
    "stop": (
        "停止播放",
        "停止提示 清空队列",
        "提示仍在播放或暂停。停止后清空等候提示，恢复原语音链。",
        "playId 必须与当前提示一致。",
        dict(playId=REFERENCE),
        "done",
        REFERENCE,
    ),
    "requestTransfer": (
        "转接人工",
        "转接 请求转接 转人工坐席 人工转接",
        "已配置坐席。受理后仍须核对接听和双向首帧。",
        "无附加字段。ref 是本次转接编号，不能指定任意号码。",
        {},
        "queued",
        REFERENCE,
    ),
    "cancelTransfer": (
        "取消转接",
        "撤销转人工 取消转人工 撤销转接 取消排队",
        "转接已受理且尚未桥接。取消结果需查看轨迹。",
        "attemptId 使用当前尝试编号。",
        dict(attemptId=REFERENCE),
        "cancelling",
        REFERENCE,
    ),
    "bridge": (
        "桥接两腿",
        "合并通话 双向通话",
        "同一进程内两个不同的可控腿都已应答，且均未静音。",
        "peer 与 target 同结构，分别读取版本。scope 固定 resumeBoth。",
        dict(peer=PEER, scope="resumeBoth"),
        "done",
        REFERENCE,
    ),
    "unbridge": (
        "解除桥接",
        "解桥 结束人工",
        "使用当前桥接编号，按关系类型选择回切去向。",
        "bridgeId 必填。手动桥接用 scope=resumeBoth 并提供 peer。坐席桥接用 scope=releaseSeat，无需 peer，返回 cancelling。",
        dict(bridgeId=REFERENCE, scope="resumeBoth", peer=PEER),
        "done",
        REFERENCE,
    ),
    "hangup": (
        "挂断通话",
        "挂机 结束通话 双方挂断",
        "当前腿仍可控。等待 BYE 及最终释放后再判断是否结束。",
        "scope 选 leg 仅挂本腿，或 all 结束关联双方。",
        dict(scope="leg"),
        "ending",
        "",
    ),
}

NOTE = (
    "示例编号与时间已经替换。先从同源工作区读取 ticket、通话腿、revision 和 generation，"
    "在 target 中把 revision 写为 expectedRevision。使用新 UUID，expiresAt 取当前 Unix 毫秒加 10000。"
    "请求头使用 X-Voice-Console: 1、X-Voice-Operation: ticket 和 Content-Type: application/json。"
    "相同编号重试须保持整个正文不变。"
)


def examples(names: list[str]) -> dict[str, Any]:
    if sorted(names) != sorted(COMMANDS):
        raise ValueError("Java 动作和中文示例不一致")
    commands = {}
    for name, (label, terms, when, parameters, options, state, ref) in COMMANDS.items():
        request = dict(
            commandId=COMMAND_ID,
            action=name,
            target=TARGET,
            expiresAt=1893456010000,
            **options,
        )
        success = dict(commandId=COMMAND_ID, state=state, ref=ref, error="")
        commands[name] = dict(
            label=label,
            terms=terms,
            when=when,
            parameters=parameters,
            request=request,
            success=success,
        )
    errors = [
        dict(
            code=400,
            example="多写未知字段或将布尔值写成字符串",
            response={"error": "控制参数无效"},
        ),
        dict(
            code=422,
            example="静音缺少 muted 或方向无效",
            response=dict(
                commandId=COMMAND_ID,
                state="invalid",
                ref="",
                error="请核对动作、目标和参数",
            ),
        ),
        dict(
            code=409,
            example="沿用旧代次或旧版本",
            response=dict(
                commandId=COMMAND_ID, state="rejected", ref="", error="通话状态已经变化"
            ),
        ),
        dict(
            code=500,
            example="保持回调失败且已用新代次恢复",
            response=dict(
                commandId=COMMAND_ID,
                state="failed",
                ref="",
                error="控制失败，已恢复通话，请刷新状态",
            ),
        ),
    ]
    return dict(note=NOTE, items=commands, errors=errors)


def markdown(data: dict[str, Any]) -> list[str]:
    rows = [data["note"], ""]
    for name, item in data["items"].items():
        rows.extend(
            [
                f"#### {item['label']} `{name}`",
                "",
                item["when"],
                "",
                item["parameters"],
                "",
                "提交请求",
                "",
                "```json",
                json.dumps(item["request"], ensure_ascii=False, indent=2),
                "```",
                "",
                "HTTP 200",
                "",
                "```json",
                json.dumps(item["success"], ensure_ascii=False),
                "```",
                "",
            ]
        )
    rows.extend(["#### 控制失败时", ""])
    for case in data["errors"]:
        rows.extend(
            [
                f"HTTP {case['code']}　{case['example']}",
                "",
                "```json",
                json.dumps(case["response"], ensure_ascii=False),
                "```",
                "",
            ]
        )
    return rows
