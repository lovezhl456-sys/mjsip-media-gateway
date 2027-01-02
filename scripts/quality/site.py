"""生成可重放的控制台静态包，清单和压缩包位于站点之外。"""

from __future__ import annotations

import argparse
from hashlib import sha256
from io import BytesIO
import json
from pathlib import Path
import re
from tempfile import TemporaryDirectory
from zipfile import ZipFile, ZipInfo

from .suites import IncompleteBuild, ROOT, digest

ARTIFACTS = Path("target/quality")
INDEX = "console.json"
PACKAGE = "console.zip"
ALLOW = Path("console/tools/site-files.json")


def directories(root: Path = ROOT) -> set[str]:
    names = json.loads((root / ALLOW).read_bytes())
    if (
        not names
        or not isinstance(names, list)
        or len(names) != len(set(names))
        or set(names) & {"tests", "tools", "archive", "node_modules"}
        or not all(re.fullmatch("[a-z][a-z-]+", item) for item in names)
    ):
        raise IncompleteBuild("控制台静态目录清单不合法")
    return set(names)


def regular(path: Path) -> bytes:
    if path.is_symlink() or not path.is_file():
        raise IncompleteBuild(f"静态文件缺失或不是普通文件 {path.name}")
    return path.read_bytes()


def files(source: Path, allowed: set[str]) -> dict[str, bytes]:
    if source.is_symlink() or not source.is_dir():
        raise IncompleteBuild("需要实际站点目录")
    result = {"index.html": regular(source / "index.html")}
    for name in sorted(allowed):
        folder = source / name
        if folder.is_symlink() or not folder.is_dir():
            raise IncompleteBuild(f"网页缺少目录 {name}")
        for asset in sorted(folder.iterdir()):
            if not re.fullmatch(r"[a-z][a-z-]+\.(js|css|svg)", asset.name):
                raise IncompleteBuild(f"静态目录出现未登记的文件 {name}/{asset.name}")
            result[f"{name}/{asset.name}"] = regular(asset)
    return result


def snapshot(
    source: Path, tree: str, jar: str, api: str, *, allowed: set[str] | None = None
) -> tuple[bytes, bytes]:
    """排除系统时区、时间戳和权限差异。档案、网关配置及本机数据不进入静态包。"""
    assets = files(source, directories() if allowed is None else allowed)
    buffer = BytesIO()
    with ZipFile(buffer, "w") as target:
        for name, content in sorted(assets.items()):
            entry = ZipInfo(name)
            entry.create_system = 3
            entry.external_attr = 0o100644 << 16
            target.writestr(entry, content)
    package = buffer.getvalue()
    record = {
        "schema": 1,
        "tree": tree,
        "jar": jar,
        "api": api,
        "package": sha256(package).hexdigest(),
        "assets": {
            name: sha256(content).hexdigest()
            for name, content in sorted(assets.items())
        },
    }
    return json.dumps(record, sort_keys=True, indent=2).encode() + b"\n", package


def store(folder: Path, contents: tuple[bytes, bytes]) -> str:
    folder.mkdir(parents=True, exist_ok=True)
    if folder.is_symlink():
        raise IncompleteBuild("清单须存到真实目录")
    index, package = contents
    for name, data in ((PACKAGE, package), (INDEX, index)):
        path = folder / name
        if path.is_symlink():
            raise IncompleteBuild("交付文件不能为链接")
        path.write_bytes(data)
    return sha256(index).hexdigest()


def restore(folder: Path, identity: str, destination: Path) -> int:
    """只解包到未占用目录，不修改在线网页、用户配置和归档。"""
    index, package = regular(folder / INDEX), regular(folder / PACKAGE)
    if sha256(index).hexdigest() != identity:
        raise IncompleteBuild("指定站点版本与清单不一致")
    record = json.loads(index)
    if record["schema"] != 1 or sha256(package).hexdigest() != record["package"]:
        raise IncompleteBuild("静态包与版本清单不一致")
    expected = record["assets"]
    allowed = directories()
    with ZipFile(BytesIO(package)) as source:
        if (
            sorted(source.namelist()) != sorted(expected)
            or "index.html" not in expected
        ):
            raise IncompleteBuild("网页文件清单不完整或有重名")
        assets = {}
        for name, wanted in expected.items():
            if name != "index.html" and (
                not re.fullmatch(r"[a-z][a-z-]+/[a-z][a-z-]+\.(?:js|css|svg)", name)
                or name.partition("/")[0] not in allowed
            ):
                raise IncompleteBuild("包内包含非站点文件")
            body = source.read(name)
            if sha256(body).hexdigest() != wanted:
                raise IncompleteBuild(f"网页摘要不一致 {name}")
            assets[name] = body
    destination.mkdir(parents=True, exist_ok=False)
    for name, body in assets.items():
        path = destination / name
        path.parent.mkdir(exist_ok=True)
        with path.open("xb") as output:
            output.write(body)
        if digest(path) != expected[name]:
            raise IncompleteBuild(f"恢复后读回不一致 {name}")
    return len(assets)


def built(root: Path, tree: str, jar: str) -> tuple[bytes, bytes]:
    return snapshot(
        root / "console",
        tree,
        jar,
        digest(root / "docs/reference/api.json"),
        allowed=directories(root),
    )


def verify(root: Path, tree: str, jar: str, identity: str) -> None:
    folder = root / ARTIFACTS
    current = regular(folder / INDEX), regular(folder / PACKAGE)
    if sha256(current[0]).hexdigest() != identity or current != built(root, tree, jar):
        raise IncompleteBuild("静态站点与源码、接口或后端制品不一致")


def package(root: Path, tree: str, jar: str, release: bool) -> str:
    with TemporaryDirectory(prefix="voice-site-") as tmp:
        folder = root / ARTIFACTS if release else Path(tmp)
        identity = store(folder, built(root, tree, jar))
        dest = Path(tmp) / "restored"
        count = restore(folder, identity, dest)
        if files(dest, directories(root)) != files(root / "console", directories(root)):
            raise IncompleteBuild("解包网页与输入文件不同")
        print(f"站点重建通过 {count} 个文件，版本 {identity}")
        return identity


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="从已核对的离线包恢复控制台到新目录")
    parser.add_argument("--bundle", required=True, type=Path)
    parser.add_argument("--id", required=True)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    print("已恢复文件数", restore(args.bundle, args.id, args.output))
