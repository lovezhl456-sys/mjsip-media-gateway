"""从 Spring 映射、Javadoc、记录组件和控制消息生成可检索的接口说明。"""

from __future__ import annotations

import argparse
from collections import Counter
import json
from pathlib import Path
import subprocess
from typing import Any

from . import commands

ROOT = Path(__file__).resolve().parents[2]
GROUPS = {
    "HealthController": ("就绪状态", "本机网关", "deployment/README.md"),
    "SessionController": ("媒体会话", "手工 RTP 会话与探针", "../CONTRACT.md"),
    "WebSocketConfiguration": ("媒体会话", "每通至多一个 Agent", "../CONTRACT.md"),
    "VoiceTestSocket": ("网页拨测", "须启用网页语音测试", "deployment/voice-test.md"),
    "OperationsController": ("通话控制", "本机控制台和已启用的追踪", "operations.md"),
    "PlaybookController": ("业务剧本", "本机控制台和已启用的剧本库", "playbooks.md"),
    "DiagnosticController": ("运行诊断", "本机控制台和受管诊断", "deployment/diagnostics.md"),
    "BrowserSip": ("浏览器直连", "直连模式和指定来源", "direct-local.md"),
    "DirectProbeAccess": ("浏览器直连", "直连模式和探针条件", "direct-local.md"),
    "CallControl": ("直连与坐席", "直连呼控模式与对应角色授权", "direct-local.md"),
}

# 这些入口在方法体读取 JSON，Spring 签名本身不包含参数模型。
BODIES = {
    "/v1/operations/command": ("正文 CallDesk.Command", "CallDesk.Result", "操作通话腿"),
    "/v1/operations/policy": ("正文 BufferPolicies.Change", "已保存的线路策略", "更新缓冲与媒体策略"),
    "/v1/operations/rtc": ("正文 RtcProbe.Request", "自检会话结果", "网页媒体自检，须启用拨测"),
    "/v1/playbooks/{operation}": ("正文 JSON 对象", "按剧本动作返回结果", "校验、演练、发布和回退"),
}

SCHEMAS = (
    "SessionController.CreateSessionRequest", "SessionController.InterruptRequest",
    "SessionSnapshot", "SpeechStatus", "SpeechBackend.TranslationCaption", "SpeechBackend.LiveProbeEvent",
    "CallDesk.Command", "CallDesk.Target", "CallDesk.Result", "CallDesk.Line", "GatewaySession.Controls",
    "BufferPolicies.Change", "BufferPolicies.Choice", "MediaPolicy", "BufferPolicies.Effective",
    "RtcProbe.Request", "TraceHub.Trace", "TraceHub.Head", "TraceHub.Branch", "TraceHub.Event",
    "CallControl.Dial", "CallControl.View", "CallControl.Waiting", "CallControl.Claim", "CallControl.PairedClaim",
    "Rehearsal.Step", "Rehearsal.View",
)


def collect(surface: str) -> dict[str, Any]:
    routes: list[dict[str, str]] = []
    records: dict[str, dict[str, str]] = {}
    events, operations, actions = {}, [], []
    for row in surface.splitlines():
        kind, *values = row.split("\t")
        if kind == "record":
            name, fields, file, line = values
            if name in records and name in SCHEMAS:
                raise ValueError(f"数据类型重名 {name}")
            records[name] = dict(fields=fields, file=file, line=line)
        elif kind == "event":
            label, name = values
            if label in events:
                raise ValueError(f"重复控制事件 {label}")
            events[label] = name
        elif kind == "operation":
            operations.append(values[0])
        elif kind == "action":
            actions.append(values[0])
        elif kind == "route":
            verb, path, owner, method, params, result, condition, doc, file, line = values
            group, access, guide = GROUPS[owner]
            if not path.startswith("/") or not doc:
                raise ValueError(f"路径或说明缺失 {owner}.{method}")
            if path in BODIES:
                body, result, purpose = BODIES[path]
                params = " · ".join(filter(None, (params, body)))
                doc = f"{purpose}。{doc}"
            routes.append(dict(verb=verb, path=path, owner=owner, method=method, params=params,
                               result=result, condition=condition, summary=doc, group=group, access=access,
                               guide=guide, file=file, line=line))
        else:
            raise ValueError(f"未识别的源码记录 {kind}")
    counts = Counter((r["verb"], r["path"]) for r in routes)
    if duplicates := [k for k, n in counts.items() if n > 1]:
        raise ValueError(f"重复入口 {duplicates}")
    if set(GROUPS) != {r["owner"] for r in routes} or not set(BODIES) <= {r["path"] for r in routes}:
        raise ValueError("控制器或手工请求体登记与源码不符")
    if not all((events, operations, actions)):
        raise ValueError("缺少事件、剧本操作或通话命令清单")
    order = list(GROUPS)
    routes.sort(key=lambda r: (order.index(r["owner"]), r["path"], r["verb"]))
    return {"routes": routes, "events": dict(sorted(events.items())),
            "actions": sorted(actions), "operations": sorted(operations), "commands": commands.examples(actions),
            "schemas": {k: records[k] for k in [*SCHEMAS, *sorted(events.values())]}}


def source(item: dict[str, str], label: str) -> str:
    return f"[`{label}`](../../{item['file']}#L{item['line']})"


def markdown(data: dict[str, Any]) -> str:
    routes = data["routes"]
    ws = sum(item["verb"] == "WS" for item in routes)
    doc = [
        "# 语音中控接口参考", "",
        f"共 {len(routes)-ws} 个 HTTP 动词与路径组合、{ws} 个 WebSocket 地址。"
        "这里列出网关源码声明的入口。注册条件和访问要求决定实际可用范围。"
        "不含 Actuator、静态文件、反向代理别名、推理服务和厂商接口。",
        "",
        "[快速上手](../guides/quickstart.md) · [会话与音频合同](../../CONTRACT.md) · [机器可读索引](api.json)",
        "",
        "由 `python3.12 -B -m scripts.contracts.reference --write` 生成。路径、签名、条件、字段和动作来自 Java 源码。"
        "语义与典型错误来自处理方法的 Javadoc，分组和动态 JSON 正文由生成器补充。"
        "参数中没标可选的值按 Spring 绑定要求提供。记录字段列出声明类型，具体必填规则取决于操作。"
        "响应的可选字段可能省略。本页不枚举动态 Map 中的每一个键。",
    ]
    last = ""
    for entry in routes:
        if last != entry["group"]:
            last = entry["group"]
            doc.extend(["", "## " + last])
        name = entry["owner"] + "." + entry["method"]
        doc.extend(["", f"### `{entry['verb']} {entry['path']}`", "", entry["summary"], "",
                    f"- 适用范围　{entry['access']} · [场景说明](../{entry['guide']})",
                    "- 绑定参数　" + ("`" + entry["params"] + "`" if entry["params"] else "无额外声明的绑定参数"),
                    f"- 返回值　`{entry['result']}`", "- 处理方法　" + source(entry, name)])
        if entry["condition"]:
            doc.append(f"- 注册条件　`{entry['condition']}`")
    doc.extend(["", "## 动作与事件", "", "### 通话控制", "",
                *commands.markdown(data["commands"]), "### 剧本操作", "",
                "、".join(f"`{a}`" for a in data["operations"]), "", "### Agent 控制消息", ""])
    for event, name in data["events"].items():
        doc.append(f"- `{event}`　" + source(data["schemas"][name], name))
    doc.extend(["", "## 请求与响应字段", ""])
    for name, schema in data["schemas"].items():
        doc.extend(["### " + name, "", source(schema, name), "", "`" + schema["fields"] + "`", ""])
    return "\n".join(doc)


def render(data: dict[str, Any]) -> dict[Path, str]:
    # 控制台无需打包源文件路径或 Java 内部行号，页面仅在打开时加载。
    page = {k: data[k] for k in ("events", "actions", "operations", "commands")}
    page["routes"] = [
        {key: val for key, val in item.items() if key not in ("file", "guide", "line")}
        for item in data["routes"]
    ]
    page["schemas"] = {key: val["fields"] for key, val in data["schemas"].items()}
    return {
        Path("docs/reference/api.md"): markdown(data),
        Path("docs/reference/api.json"): json.dumps(data, ensure_ascii=False, indent=2) + "\n",
        Path("console/guides/catalog.js"): "// 由 scripts.contracts.reference 生成。\nexport const catalog = "
        + json.dumps(page, ensure_ascii=False, indent=2) + "\n",
    }


def check_or_write(files: dict[Path, str], write: bool, root: Path = ROOT) -> None:
    stale = []
    for path, value in files.items():
        target = root / path
        if write:
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(value, encoding="utf-8")
        elif not target.is_file() or target.read_text(encoding="utf-8") != value:
            stale.append(str(path))
    if stale:
        raise ValueError("生成文件缺失或与源码不符 " + ", ".join(stale))


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--write", action="store_true")
    write = parser.parse_args().write
    output = subprocess.check_output(
        ["java", "-Dfile.encoding=UTF-8", "scripts/contracts/ApiSurface.java"],
        cwd=ROOT, text=True, encoding="utf-8", timeout=90,
    )
    data = collect(output)
    try:
        check_or_write(render(data), write)
    except ValueError as error:
        raise SystemExit(f"{error}。运行 python3.12 -B -m scripts.contracts.reference --write 后审查差异。") from error
    print(f"接口参考核对完成，共 {len(data['routes'])} 项入口，{len(data['schemas'])} 个记录类型。")


if __name__ == "__main__":
    main()
