"""把两套 Maven 结果、实际回环和制品绑定到同一源码树。复核期间只读。"""

from __future__ import annotations

import json
import os
import subprocess
from hashlib import sha256
from pathlib import Path

from . import site
from .suites import (
    JAR,
    MODULES,
    PLAN,
    PROFILES,
    ROOT,
    IncompleteBuild,
    digest,
    reports,
    verify,
)

PROOF = Path("target/quality/verified.json")
NOTES = Path("target/quality/release-notes.md")
CHECKS = (
    "static",
    "documentation",
    "release-notes",
    "console",
    "quality-tests",
    "python",
    "inference",
    "rust",
    "base",
    "coverage",
    "boundaries",
    "quickstart",
    "plugin",
    "media-engine",
    "package",
    "interop",
    "dtmf",
    "playbooks",
    "faults",
    "console-artifact",
    "console-browser",
    "developer-browser",
    "session-contract",
    "playbooks-browser",
    "control",
    "transfer",
    "mute",
    "plugin-controls",
    "webrtc",
)


def source(root: Path) -> str:
    def git(*args: str) -> str:
        return subprocess.check_output(
            ["git", "-C", str(root), *args], timeout=30, text=True
        ).strip()

    if git("status", "--porcelain", "--untracked-files=all"):
        raise IncompleteBuild("完整交付需要干净的独立检出")
    return git("rev-parse", "HEAD^{tree}")


def report_digest(root: Path) -> str:
    value = sha256()
    for module, path in MODULES.items():
        for item in sorted(
            (root / path / "target/surefire-reports").glob("TEST-*.xml")
        ):
            value.update(f"{module}/{item.name} {digest(item)}\n".encode())
    return value.hexdigest()


def summary(cases: dict[str, list[str]]) -> dict[str, object]:
    return {
        "count": sum(map(len, cases.values())),
        "suites": len(cases),
        "tests": sha256(json.dumps(cases, sort_keys=True).encode()).hexdigest(),
    }


def expected(profile: str, plan: Path) -> dict[str, object]:
    cases: dict[str, list[str]] = {}
    for line in plan.read_text(encoding="utf-8").splitlines()[1:]:
        scope, suite, method = line.split("\t")
        if scope in ("both", profile):
            cases.setdefault(suite, []).append(method)
    verify(profile, cases, plan)
    return summary(cases)


def coverage_gate(coverage: dict[str, int]) -> None:
    for hit, total, floor, label in (
        ("covered", "lines", 70, "行"),
        ("branches_covered", "branches", 60, "分支"),
    ):
        value, count = coverage.get(hit, 0), coverage.get(total, 0)
        if not 0 < value <= count or 100 * value < floor * count:
            raise IncompleteBuild(f"缺少有效的基础 Java {label}覆盖率或低于 {floor}%")


def validate(
    record: dict, tree: str, jar: str, snapshot: str, plan: Path = PLAN
) -> None:
    if (
        record.get("schema") != 1
        or record.get("tree") != tree
        or record.get("jar") != jar
    ):
        raise IncompleteBuild("源码树或制品与验收记录不一致")
    if record.get("plan") != digest(plan) or record.get("reports") != snapshot:
        raise IncompleteBuild("测试清单或当前报告已发生变化")
    if record.get("profiles") != {k: expected(k, plan) for k in PROFILES}:
        raise IncompleteBuild("基础或原生媒体的测试集不完整")
    checks = record.get("checks", {})
    if set(checks) != set(CHECKS) or any(checks[k] != "passed" for k in CHECKS):
        raise IncompleteBuild("未通过所有发布必检项")
    coverage_gate(record.get("coverage", {}))


def verify_release(root: Path = ROOT) -> dict:
    proof = root / PROOF
    if proof.is_symlink() or not proof.is_file():
        raise IncompleteBuild(
            "没有完整验收记录，请先运行 python3 -B -m scripts.quality release"
        )
    record = json.loads(proof.read_bytes())
    notes = root / NOTES
    if notes.is_symlink() or not notes.is_file() or digest(notes) != record.get("notes"):
        raise IncompleteBuild("候选说明缺失或与验收记录不一致")
    plan = root / PLAN.relative_to(ROOT)
    verify("media-engine", reports(root), plan)
    validate(record, source(root), digest(root / JAR), report_digest(root), plan)
    site.verify(root, record["tree"], record["jar"], record.get("site", ""))
    return record


def seal(
    tree: str, jar: str, snapshot: str, profiles: dict, checks: dict, coverage: dict, site_id: str
) -> None:
    # 任一阶段失败都不会生成可发布的标记。切换程序还会在停机前再读一次。
    record = dict(
        schema=1,
        site=site_id,
        tree=tree,
        jar=jar,
        reports=snapshot,
        notes=digest(ROOT / NOTES),
        plan=digest(PLAN),
        profiles=profiles,
        checks=checks,
        coverage=coverage,
    )
    validate(record, source(ROOT), digest(ROOT / JAR), report_digest(ROOT))
    site.verify(ROOT, tree, jar, site_id)
    proof = ROOT / PROOF
    proof.parent.mkdir(parents=True, exist_ok=True)
    temp = proof.with_name(f"{proof.name}.{os.getpid()}")
    temp.write_text(
        json.dumps(record, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    os.replace(temp, proof)
