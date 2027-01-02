"""公开版本按公开标签生成。私有候选仅生成本地统计，不复制私有提交标题。"""

from __future__ import annotations

import argparse
from collections import Counter
import json
import os
from pathlib import Path
import re
import subprocess
from typing import Any

from .reference import ROOT, check_or_write

PUBLIC = "lovezhl456-sys/mjsip-media-gateway"
URL = "https://github.com/" + PUBLIC
FIRST = "f5de5c217ba296070a47eef3af7d2225344bfa28"
INDEX = Path("docs/releases/public.json")
VERSION = re.compile(r"v\d{4}\.\d{2}\.\d{2}(?:\.\d+)?")
KINDS = {"feat": "新增", "fix": "修复", "docs": "文档", "build": "构建", "test": "测试",
         "chore": "维护", "refactor": "重构", "release": "发布", "perf": "性能", "ci": "持续集成"}


def git(repo: Path, *args: str) -> str:
    return subprocess.check_output(["git", "-C", str(repo), *args], timeout=30, text=True).strip()


def summary(repo: Path, span: str) -> tuple[dict[str, int], list[str]]:
    counts: Counter[str] = Counter()
    for title in git(repo, "log", "--format=%s", "--no-merges", span).splitlines():
        match = re.match(r"([a-z]+)(?:\([^)]+\))?!?:", title)
        counts[KINDS.get(match[1] if match else "", "其他")] += 1
    names = []
    for author in git(repo, "shortlog", "-s", "--no-merges", "--group=author",
                      "--group=trailer:co-authored-by", span).splitlines():
        name = author.split(maxsplit=1)[1].strip()
        if not re.fullmatch(r"[\w .\-\[\]]{1,80}", name):
            raise ValueError("署名中含有邮箱或特殊字符，请核实 .mailmap")
        names.append(name)
    if not names or not counts:
        raise ValueError("提交范围内没有可统计的变更")
    return dict(sorted(counts.items())), sorted(set(names))


def public_history(repo: Path, until: str | None = None) -> list[dict[str, Any]]:
    origin = git(repo, "remote", "get-url", "origin").removesuffix(".git")
    if origin not in (URL, f"git@github.com:{PUBLIC}", f"ssh://git@github.com/{PUBLIC}"):
        raise ValueError("只能从指定的公开仓库读取发布历史")
    tags = [name for name in git(repo, "tag", "--list", "v*").splitlines() if VERSION.fullmatch(name)]
    tags.sort(key=lambda tag: tuple(map(int, tag[1:].split("."))))
    if until:
        if until not in tags:
            raise ValueError("找不到指定公开标签")
        tags = tags[:tags.index(until) + 1]
    items: list[dict[str, Any]] = []
    for tag in tags:
        commit = git(repo, "rev-parse", f"{tag}^{{commit}}")
        if git(repo, "rev-list", "--max-parents=0", commit) != FIRST:
            raise ValueError("公开历史的根提交不同，请核对检出和标签")
        previous = items[-1]["commit"] if items else None
        if previous and git(repo, "merge-base", previous, commit) != previous:
            raise ValueError("公开标签之间不具备线性版本关系")
        title = git(repo, "for-each-ref", "--format=%(subject)", "refs/tags/" + tag)
        counts, names = summary(repo, f"{previous}..{commit}" if previous else commit)
        date = git(repo, "for-each-ref", "--format=%(creatordate:short)", "refs/tags/" + tag)
        items.append(dict(tag=tag, date=date, title=title, commit=commit,
                          categories=counts, contributors=names))
    validate(items)
    return items


def validate(items: list[dict[str, Any]]) -> None:
    if not items or items[0]["commit"] != FIRST:
        raise ValueError("公开版本索引为空或来源不符")
    seen: set[str] = set()
    for item in items:
        if (not VERSION.fullmatch(item["tag"]) or item["tag"] in seen or
                not re.fullmatch(r"[0-9a-f]{40}", item["commit"]) or not item["contributors"] or
                not item["categories"] or any(n < 1 for n in item["categories"].values()) or
                any(not re.fullmatch(r"[\w .\-\[\]]{1,80}", name) for name in item["contributors"]) or
                re.search(r"[@<>/\\\n]", item["title"])):
            raise ValueError("公开版本数据不完整或含不适合发布的字段")
        seen.add(item["tag"])


def stats(categories: dict[str, int], names: list[str]) -> str:
    counts = "、".join(f"{key} {count}" for key, count in categories.items())
    contributors = "、".join(f"`{name}`" for name in names)
    return f"按非合并提交分类　{counts}。贡献者　{contributors}。"


def render(items: list[dict[str, Any]], notes: str) -> dict[Path, str]:
    validate(items)
    descriptions = json.loads((ROOT / "docs/releases/highlights.json").read_text())
    page = []
    for item in reversed(items):
        note = descriptions.get(item["tag"], {})
        if any(key not in {"feature", "fix", "migration"} or not isinstance(value, str)
               or not value.strip() or re.search(r"[@<>\n]|/Users/|localhost", value)
               for key, value in note.items()):
            raise ValueError("公开版本说明字段不适合发布")
        page.append({**item, "highlights": note})
    lines = ["# 语音中控版本记录", "", "前半部分为候选说明。公开版本按独立公开历史统计，"
             "每个范围从上一标签之后算起，包含作者和共同作者。合并提交不重复计入。", "", notes.strip(),
             "", "## 已公开版本", ""]
    for item in page:
        tag, commit = item["tag"], item["commit"]
        lines.extend([f"### {tag}　{item['title']}", "",
                      f"[发布说明]({URL}/releases/tag/{tag}) · [源码]({URL}/tree/{tag}) · "
                      f"[提交 `{commit[:12]}`]({URL}/commit/{commit})",
                      "", stats(item["categories"], item["contributors"]), ""])
        for field, label in (("feature", "功能"), ("fix", "修复"), ("migration", "使用与迁移")):
            if field in item["highlights"]:
                lines.extend([f"- {label}　{item['highlights'][field]}", ""])
    return {Path("CHANGELOG.md"): "\n".join(lines),
            Path("console/guides/releases.js"): "// 由 scripts.contracts.changelog 生成，仅含公开版本。\n"
            + "export const releases = " + json.dumps(page, ensure_ascii=False, indent=2) + "\n"}


def local_draft(root: Path, base: str = "") -> Path:
    head = git(root, "rev-parse", "HEAD")
    if base:
        if not re.fullmatch(r"[0-9a-f]{7,40}", base):
            raise ValueError("本机候选基线请指定提交摘要")
        base = git(root, "rev-parse", "--verify", base + "^{commit}")
        if git(root, "merge-base", base, head) != base:
            raise ValueError("候选基线不是当前提交的祖先")
    counts, names = summary(root, f"{base}..{head}" if base else head)
    scope = f"`{base[:12]}..{head[:12]}`" if base else f"截至 `{head[:12]}` 的全部可达历史"
    body = (root / "docs/releases/unreleased.md").read_text()
    dest = root / "target/quality/release-notes.md"
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.write_text(f"# 本机候选说明草稿\n\n统计范围　{scope}\n\n{stats(counts, names)}\n\n"
                    + body + "\n维护者需核对本次实际变更和兼容说明。公开版本另从公开标签生成。\n")
    return dest


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--write", action="store_true")
    parser.add_argument("--from-public", type=Path)
    parser.add_argument("--until")
    parser.add_argument("--local", action="store_true")
    args = parser.parse_args()
    if args.local:
        if args.from_public or args.write or args.until:
            parser.error("本机候选说明与公开记录分开生成")
        print(local_draft(ROOT, os.getenv("GATEWAY_CHANGELOG_BASE", "")))
        return
    if args.until and not args.from_public:
        parser.error("--until 仅用于读取公开标签")
    if args.from_public:
        items = public_history(args.from_public, args.until)
    else:
        items = json.loads((ROOT / INDEX).read_text())
    files = render(items, (ROOT / "docs/releases/unreleased.md").read_text())
    files[INDEX] = json.dumps(items, ensure_ascii=False, indent=2) + "\n"
    check_or_write(files, args.write)
    print(f"版本记录核对完成，共 {len(items)} 个公开版本。")


if __name__ == "__main__":
    main()
