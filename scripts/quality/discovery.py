"""递归发现 Python 测试，核对 unittest 实际执行的类与方法。保留各套件原有的启动目录。"""

from __future__ import annotations

from collections.abc import Callable
import os
from pathlib import Path
import re
import sys

from .suites import ROOT, IncompleteBuild

PLAN = ROOT / "tests/quality/python-cases.tsv"


def discover(root: Path, inference: bool) -> dict[Path, list[Path]]:
    start = root / ("inference" if inference else "tests")
    groups: dict[Path, list[Path]] = {}
    for file in sorted(start.rglob("test*.py")):
        if {"__pycache__", "node_modules", ".venv"} & set(
            file.relative_to(start).parts
        ):
            continue
        if not file.is_file() or file.is_symlink():
            raise IncompleteBuild(f"测试须为普通文件 {file}")
        # 电话和判轮套件从本目录导入测试话机。工程检查需要从仓库根导入 scripts。
        category = file.relative_to(start).parts[0]
        cwd = (
            start
            if inference
            else (start / category if category in {"media", "turn"} else root)
        )
        name = file.relative_to(cwd).with_suffix("")
        if not all(s.isidentifier() for s in name.parts):
            raise IncompleteBuild(f"测试须能通过 Python 模块名导入 {name}")
        groups.setdefault(cwd, []).append(file)
    if not groups:
        raise IncompleteBuild(f"没有找到测试 {start}")
    return groups


def executed(output: str, modules: dict[str, str]) -> set[str]:
    total = re.search(r"^Ran ([1-9]\d*) tests? in ", output, re.M)
    ids = re.findall(r"^test\w* \(([\w.]+)\)", output, re.M)
    if not total or int(total[1]) != len(ids) or not output.strip().endswith("\nOK"):
        raise IncompleteBuild("unittest 实际用例为空、被跳过或执行清单不完整")
    rows = set()
    for case in ids:
        module, owner, method = case.rsplit(".", 2)
        if module not in modules:
            raise IncompleteBuild(f"用例须在自己的测试模块注册 {case}")
        rows.add(f"{modules[module]}\t{owner}.{method}")
    empty = set(modules.values()) - {row.split("\t")[0] for row in rows}
    if empty or len(rows) != len(ids):
        raise IncompleteBuild(f"空文件或用例重复 {sorted(empty)}")
    return rows


def collect(
    run: Callable[..., str], root: Path = ROOT, *, inference: bool = False
) -> set[str]:
    interpreter = os.environ["VOICE_MODEL_PYTHON"] if inference else sys.executable
    rows: set[str] = set()
    for folder, paths in discover(root, inference).items():
        modules = {
            ".".join(p.relative_to(folder).with_suffix("").parts): str(
                p.relative_to(root)
            )
            for p in paths
        }
        log = run(interpreter, "-B", "-m", "unittest", "-v", *modules, cwd=folder)
        batch = executed(log, modules)
        rows.update(batch)
        print(f"Python {folder.relative_to(root)} 发现并通过 {len(batch)} 项")
    return rows


def check(cases: set[str], *, inference: bool = False, plan: Path = PLAN) -> None:
    required = {
        row
        for row in plan.read_text().splitlines()
        if row.startswith("inference/") == inference
    }
    if not required or cases != required:
        raise IncompleteBuild(
            f"Python 用例清单有变化，缺少 {sorted(required - cases)}，新增 {sorted(cases - required)}"
        )
