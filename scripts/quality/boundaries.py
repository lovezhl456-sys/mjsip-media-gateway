"""检查编译结果。类名按顶层类型归并，第三方依赖和 JDK 不参与环判定。"""

from __future__ import annotations

from collections import defaultdict
from pathlib import Path
import subprocess

from .suites import IncompleteBuild, MODULES, ROOT

Edge = tuple[str, str]
BASE = "com.remond.speechgateway."


def cycles(edges: set[Edge]) -> set[tuple[str, ...]]:
    # Tarjan 只输出含多个节点的强连通分量。嵌套声明不视为跨类型依赖。
    out: dict[str, set[str]] = defaultdict(set)
    for source, target in edges:
        out[source].add(target)
    seen: dict[str, int] = {}
    low: dict[str, int] = {}
    live: set[str] = set()
    stack: list[str] = []
    result = set()

    def visit(node: str) -> None:
        seen[node] = low[node] = len(seen)
        live.add(node)
        stack.append(node)
        for child in sorted(out.get(node, ())):
            if child not in seen:
                visit(child)
                low[node] = min(low[node], low[child])
            elif child in live:
                low[node] = min(low[node], seen[child])
        if seen[node] != low[node]:
            return
        group = []
        while True:
            member = stack.pop()
            live.remove(member)
            group.append(member)
            if member == node:
                break
        if len(group) > 1:
            result.add(tuple(sorted(group)))

    for start in sorted(out):
        if start not in seen:
            visit(start)
    return result


def exceptions(path: Path) -> set[tuple[str, ...]]:
    allowed = set()
    for row in path.read_text().splitlines():
        if row.startswith("#"):
            continue
        package, members, reason = row.split("\t")
        if not reason.strip() or "." in members or len(members.split()) < 2:
            raise IncompleteBuild("类型依赖例外需要同包类型名和原因")
        allowed.add(tuple(sorted(f"{BASE}{package}.{name}" for name in members.split())))
    return allowed


def check(edges: set[Edge], allowed: set[tuple[str, ...]]) -> None:
    packages = {(a.rpartition(".")[0], b.rpartition(".")[0]) for a, b in edges}
    loops = cycles(packages)
    if loops:
        raise IncompleteBuild(f"禁止跨包依赖环 {sorted(loops)}")
    for a, b in packages:
        left, right = a.removeprefix(BASE), b.removeprefix(BASE)
        if (left in {"service", "direct", "sip"} and right == "operations") or (
            left in {"provider.openai", "playbook.runtime"} and right == "routing"
        ) or (left.startswith("media") and right in {"assembly", "service", "web", "operations"}):
            raise IncompleteBuild(f"禁止反向依赖 {left} → {right}")
    found = cycles(edges)
    if found != allowed:
        raise IncompleteBuild(f"新类型环 {sorted(found - allowed)}，过期例外 {sorted(allowed - found)}")


def verify(root: Path = ROOT) -> None:
    groups = [root / directory / "target/classes" for directory in MODULES.values()]
    owned: set[str] = set()
    for folder in groups:
        names = {
            ".".join(f.relative_to(folder).with_suffix("").parts).split("$")[0]
            for f in folder.glob("com/remond/**/*.class")
        }
        if not names or names & owned:
            raise IncompleteBuild(f"缺少编译结果或存在重叠的自有类型 {folder}")
        owned.update(names)
    data = subprocess.check_output(
        ["jdeps", "--ignore-missing-deps", "-verbose:class", "-filter:none", *map(str, groups)],
        text=True, timeout=90
    )
    edges = set()
    for line in data.splitlines():
        parts = line.split()
        if len(parts) < 4 or parts[1] != "->":
            continue
        a, b = parts[0].partition("$")[0], parts[2].partition("$")[0]
        if a in owned and b in owned and a != b:
            edges.add((a, b))
    allowed = exceptions(root / "tests/quality/cycles.tsv")
    if not edges:
        raise IncompleteBuild("未识别自有字节码引用")
    check(edges, allowed)
    count = len({node.rpartition(".")[0] for node in owned})
    print(f"Java 自有包 {count}，顶层类型 {len(owned)}，依赖 {len(edges)}，跨包环 0，同包例外 {len(allowed)}")


if __name__ == "__main__":
    verify()
