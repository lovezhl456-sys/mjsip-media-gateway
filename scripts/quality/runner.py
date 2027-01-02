"""固定测试入口，不把额外的本地构建筛选参数带进验收。"""

from __future__ import annotations

import json
import os
from pathlib import Path
import re
import subprocess
import sys
from xml.etree import ElementTree as ET

from . import boundaries, calls, discovery, proof, site
from .suites import JAR, PLAN, ROOT, IncompleteBuild, digest, inventory, reports, verify

JACOCO = "0.8.13"
PYTHON = [sys.executable, "-B"]
MEDIA = ROOT / "tests/media"
JAR_PATH = ROOT / JAR


def run(*cmd: str, cwd: Path = ROOT, seconds: int = 300) -> str:
    env = os.environ.copy()
    for key in (
        "MAVEN_ARGS",
        "MAVEN_OPTS",
        "JAVA_TOOL_OPTIONS",
        "_JAVA_OPTIONS",
        "JDK_JAVA_OPTIONS",
        "NODE_OPTIONS",
        "PYTHONOPTIMIZE",
    ):
        env.pop(key, None)
    env["PYTHONDONTWRITEBYTECODE"] = "1"
    print(f"→ {Path(cmd[0]).name} " + " ".join(cmd[1:4]), flush=True)
    result = subprocess.run(
        cmd,
        cwd=cwd,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        timeout=seconds,
    )
    if result.returncode:
        lines = result.stdout.splitlines()
        # 长日志的末尾往往只有汇总，保留最先失败的断言名称和编译错误。
        failures = [line[:320] for line in lines[:-35] if line.startswith(
            ("not ok ", "[ERROR]", "FAIL ", "AssertionError:", "error: "))]
        print("\n".join(failures[:12] + lines[-35:]), file=sys.stderr)
        raise IncompleteBuild(f"{cmd[0]} 退出码 {result.returncode}")
    return result.stdout


def static() -> None:
    run(
        "ruff",
        "check",
        "--select",
        "E9,F63,F7,F82,F84",
        "inference",
        "tests",
        "docs/check_docs.py",
        "scripts/quality",
        "scripts/contracts",
        "examples/echo-provider",
    )
    run(
        "mypy",
        "--python-version",
        "3.12",
        "--ignore-missing-imports",
        "--check-untyped-defs",
        "inference",
        "scripts/quality",
        "scripts/contracts",
        "docs/check_docs.py",
        "examples/echo-provider",
    )
    for name in ("lint", "typecheck"):
        run("npm", "run", name, cwd=ROOT / "console")
    for manifest in ("media-engine", "uplink-denoise"):
        run(
            "cargo",
            "fmt",
            "--manifest-path",
            f"native/{manifest}/Cargo.toml",
            "--",
            "--check",
        )


def native_checks() -> None:
    for module in ("media-engine", "uplink-denoise"):
        args = (
            "--release",
            "--locked",
            "--offline",
            "--manifest-path",
            f"native/{module}/Cargo.toml",
        )
        text = run("cargo", "test", *args, seconds=600)
        if not re.search(
            r"test result: ok\. [1-9]\d* passed; 0 failed; 0 ignored;", text
        ):
            raise IncompleteBuild(f"{module} 未完成 Rust 测试")
        run(
            "cargo",
            "clippy",
            *args,
            "--all-targets",
            "--",
            "-D",
            "warnings",
            seconds=600,
        )


def console_tests(full: bool = True) -> None:
    args = ["--full"] if full else []
    output = run("node", "console/tools/check-tests.mjs", "--exact", *args)
    summary = re.search(r"^console-cases=([1-9]\d*) files=([1-9]\d*) archive=(\d+)$", output, re.M)
    if not summary or (full and int(summary[3]) < 4) or (not full and int(summary[3])):
        raise IncompleteBuild("控制台未执行完整用例")
    print("控制台通过", summary[1], "其中完整归档", summary[3])


def portable(full: bool = False) -> None:
    console_tests(full)
    discovery.check(discovery.collect(run))


def test_inventory() -> None:
    cases = discovery.collect(run) | discovery.collect(run, inference=True)
    print(run("node", "console/tools/check-tests.mjs", "--inventory").strip())
    discovery.PLAN.write_text("\n".join(sorted(cases)) + "\n")
    print("请审查网页和 Python 用例清单的差异。未生成发布记录。")


def java_tool(kind: str, classifier: str) -> Path:
    cache = Path(os.environ.get("MAVEN_REPO_LOCAL", ROOT / ".m2/repository")).resolve()
    artifact = f"org.jacoco.{kind}"
    path = (
        cache
        / "org/jacoco"
        / artifact
        / JACOCO
        / f"{artifact}-{JACOCO}-{classifier}.jar"
    )
    if not path.is_file():
        raise IncompleteBuild(f"离线依赖缺少 {path.name}，请按质量指南准备")
    return path


def build(profile: str, temp: Path) -> dict[str, list[str]]:
    options = ["./scripts/mvnw", "-o", "clean", "verify"]
    if profile == "base":
        agent = java_tool("agent", "runtime")
        options.append(
            f'-DargLine="-javaagent:{agent}=destfile={temp}/base.exec,includes=com.remond.*,append=true"'
        )
    else:
        options.append("-Pmedia-engine")
    run(*options, seconds=1200)
    run("java", "scripts/CheckGatewayBuild.java")
    return reports(ROOT)


def line_coverage(temp: Path) -> dict[str, int]:
    xml = temp / "coverage.xml"
    args = [
        "java",
        "-jar",
        str(java_tool("cli", "nodeps")),
        "report",
        str(temp / "base.exec"),
    ]
    for mod in (".", "components/llm", "components/voice-test-ws"):
        args += ["--classfiles", f"{mod}/target/classes"]
    run(*args, "--xml", str(xml))
    report = ET.parse(xml)
    line = report.find("./counter[@type='LINE']")
    branch = report.find("./counter[@type='BRANCH']")
    if line is None or branch is None:
        raise IncompleteBuild("缺少 JaCoCo 行或分支数据")
    hit = int(line.attrib["covered"])
    total = hit + int(line.attrib["missed"])
    result = {
        "covered": hit,
        "lines": total,
        "branches_covered": int(branch.attrib["covered"]),
        "branches": int(branch.attrib["covered"]) + int(branch.attrib["missed"]),
    }
    proof.coverage_gate(result)
    print(
        f"基础 Java 行覆盖率 {hit}/{total} = {hit / total:.2%}，分支覆盖率 "
        f"{result['branches_covered'] / result['branches']:.2%}"
    )
    return result


def loopback(name: str, *command: str) -> None:
    text = run(*PYTHON, *command, "--jar", str(JAR_PATH), cwd=MEDIA, seconds=1200)
    if name == "dtmf":
        if text.count("released") < 2:
            raise IncompleteBuild("缺少原生按键回环释放记录")
        return
    records = [json.loads(row) for row in text.splitlines() if row.startswith("{")]
    if name == "interop":
        media = {(r["codec"], r["packetMs"]) for r in records if "codec" in r}
        expected = {
            (codec, ms) for codec in ("PCMU", "PCMA") for ms in (10, 20, 30, 40)
        }
        if media != expected or not any(r.get("mediaMoves") == 1 for r in records):
            raise IncompleteBuild("缺少包长或换端证据")
        mixed = [r for r in records if "mixed" in r]
        required = {(codec, ms) for codec in ("PCMU", "PCMA") for ms in (10, 30, 40)}
        if (len(mixed) != len(required) or {(r["mixed"], r["packetMs"]) for r in mixed} != required
                or not all(r["markers"] == [12, 12] and r["released"] and r["refreshes"] == 2
                           and r["rejected"] == 1 and r["dtmf"] == 1 for r in mixed)):
            raise IncompleteBuild("缺少混合编码、按键时钟与刷新后的音频证据")
    else:
        observed = sorted(
            f"{r['codec']}/{r['case']}" for r in records if r.get("released")
        )
        if observed != (ROOT / f"tests/quality/{name}.txt").read_text().splitlines():
            raise IncompleteBuild(f"{name} 缺少完整回收记录")
    print(name, len(records))


def browser() -> None:
    for script in ("control-browser.mjs", "player-browser.mjs", "developer-browser.mjs"):
        output = run("node", f"console/tests/{script}")
        if script == "developer-browser.mjs" and any(
            f"开发文档通过 {theme}" not in output for theme in ("light", "dark")
        ):
            raise IncompleteBuild("缺少开发文档双主题交互证据")
    names = ["rtc", "keys", "captions", "page", "seat"]
    text = run(*PYTHON, "tests/direct/browser/verify.py", *names, seconds=700)
    if not all(f"{name} PASS" in text for name in names):
        raise IncompleteBuild("网页回环缺少结果")
    print("浏览器", " ".join(names))


def execute(mode: str, temp: Path) -> None:
    release = mode == "release"
    refresh = mode == "inventory"
    if not __debug__ or sys.version_info[:2] != (3, 12):
        raise IncompleteBuild("使用 Python 3.12 并打开断言")
    tree = proof.source(ROOT) if release else ""
    checks: dict[str, str] = {}
    if not refresh:
        static()
        checks["static"] = "passed"
        print(run(*PYTHON, "docs/check_docs.py").strip())
        checks["documentation"] = "passed"
        portable(full=True)
        checks.update({"console": "passed", "quality-tests": "passed", "python": "passed"})
        discovery.check(discovery.collect(run, inference=True), inference=True)
        checks["inference"] = "passed"
        native_checks()
        checks["rust"] = "passed"
    base = build("base", temp)
    boundaries.verify()
    checks["boundaries"] = "passed"
    coverage = line_coverage(temp)
    if not refresh:
        print("基础测试", verify("base", base))
        checks.update(base="passed", coverage="passed")
    native = build("media-engine", temp)
    if refresh:
        PLAN.write_text(inventory(base, native), encoding="utf-8")
        print("请审查变更的测试清单。没有生成发布记录。")
        return
    print("原生测试", verify("media-engine", native))
    checks.update({"media-engine": "passed", "package": "passed"})
    jar, snapshot = digest(ROOT / JAR), proof.report_digest(ROOT)
    os.environ.update(MJSIP_TEST_MEDIA_ENGINE="1", DIRECT_JAR=str(JAR_PATH))
    for mode_name, flags in (("quickstart", []), ("plugin", ["--plugin"])):
        output = run(*PYTHON, "-m", "extended.quickstart", "--jar", str(JAR_PATH), *flags, cwd=MEDIA)
        result = json.loads(output.splitlines()[0])
        if (result.get("generation") != [1, 2] or result.get("remaining") != 0
                or min(result.get("echo500", 0), result.get("echo1000", 0)) < 8
                or (flags and result.get("providerClosed") != 1)):
            raise IncompleteBuild("双向媒体或提供方关闭证据缺失")
        print(mode_name, result)
        checks[mode_name] = "passed"
    contract = json.loads(run(*PYTHON, "-m", "extended.session_contract", "--jar", str(JAR_PATH), cwd=MEDIA))
    if contract != {"same": 201, "conflicts": 5, "invalid": 400, "badCreate": 8, "badInterrupt": 10,
                    "badAgent": 9, "parallel": 6, "allocated": 1, "remaining": 0}:
        raise IncompleteBuild("会话创建、重试、冲突或释放证据不全")
    print("REST", contract)
    checks["session-contract"] = "passed"
    for label, args in (
        ("interop", ["-m", "extended.interop"]),
        ("dtmf", ["-m", "extended.digits"]),
        ("playbooks", ["-m", "atd.playbook"]),
        ("faults", ["atd_fault_loopback.py"]),
    ):
        loopback(label, *args)
        checks[label] = "passed"
    for label in calls.SCENARIOS:
        text = run(*PYTHON, "-m", "control", label, "--jar", str(JAR_PATH), cwd=MEDIA, seconds=360)
        calls.verify(label, text)
        checks[label] = "passed"
    book = run(*PYTHON, "-m", "atd.playbook.browser", str(JAR_PATH), cwd=MEDIA, seconds=240)
    if not all(mark in book for mark in ("三个桌面尺寸", "历史回退", "多窗口冲突", "无模型请求")):
        raise IncompleteBuild("剧本编辑、发布和恢复检查不完整")
    print(book.strip())
    checks["playbooks-browser"] = "passed"
    browser()
    checks.update({"console-browser": "passed", "webrtc": "passed", "developer-browser": "passed"})
    site_id = site.package(ROOT, tree, jar, release)
    checks["console-artifact"] = "passed"
    if release:
        run(*PYTHON, "-m", "scripts.contracts.changelog", "--local")
        checks["release-notes"] = "passed"
        proof.seal(
            tree,
            jar,
            snapshot,
            {"base": proof.summary(base), "media-engine": proof.summary(native)},
            checks,
            coverage,
            site_id,
        )
        proof.verify_release()
    print("验证通过", mode, jar)
