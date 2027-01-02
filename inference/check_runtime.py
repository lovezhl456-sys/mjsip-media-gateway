"""离线核验 9989 外置推理环境。用实际模型解释器执行，无需导入推理模块。"""
from __future__ import annotations

import argparse
import hashlib
from importlib import metadata
import json
import os
from pathlib import Path
import platform
import sys

REFERENCE = Path(__file__).with_name("runtime-reference.json")
FAST_LIMIT = 8 * 1024 * 1024


def inspect_file(path: Path, size: int, checksum: str, full: bool):
    """小文件总是逐字节验摘要。快速模式只读取大分片的文件头。"""
    if not path.is_file():
        return "缺少文件"
    if size and path.stat().st_size != size:
        return "大小不符"
    with path.open("rb") as stream:
        if full or size <= FAST_LIMIT:
            if hashlib.file_digest(stream, "sha256").hexdigest() != checksum:
                return "摘要不符"
        elif path.suffix == ".safetensors":
            length = int.from_bytes(stream.read(8), "little")
            if not 0 < length <= min(32 * 1024 * 1024, size - 8):
                return "无效的张量头"
            items = json.loads(stream.read(length))
            end = max(v["data_offsets"][1] for k, v in items.items() if k != "__metadata__")
            if end + length + 8 != size:
                return "张量数据范围不符"
        elif len(stream.read(64)) != 64:
            return "权重不可读"
    return None


def verify(root: Path, reference: dict, full: bool):
    errors = []
    checked = 0
    deferred = 0

    def check(base, name, size, checksum):
        nonlocal checked, deferred
        try:
            issue = inspect_file(base / name, size, checksum, full)
        except (OSError, ValueError, KeyError, TypeError, IndexError, AttributeError, RecursionError):
            issue = "不可读或格式有误"
        if issue:
            errors.append(f"{issue} {name}")
        else:
            checked += 1
            deferred += int(not full and size > FAST_LIMIT)

    if platform.system() != "Darwin" or platform.machine() != "arm64":
        errors.append("参考平台为 Apple Silicon macOS")
    if platform.python_version() != reference["reference"]["python"]:
        errors.append("解释器版本与参考值不符，参考 Python " + reference["reference"]["python"])
    for package, version in reference["packages"].items():
        try:
            installed = metadata.distribution(package)
            if installed.version != version:
                errors.append(f"版本不符 {package}，参考 {version}")
            for path, (size, checksum) in reference["package_files"].get(package, {}).items():
                check(Path(str(installed.locate_file(""))), path, size, checksum)
        except (metadata.PackageNotFoundError, OSError, ValueError):
            errors.append(f"缺少或无法读取 {package}，参考 {version}")
    for name, checksum in reference["python_files"].items():
        check(root, name, 0, checksum)
    for model, files in reference["model_files"].items():
        directory = Path("local_mac/models") / model
        for name, (size, checksum) in files.items():
            check(root, str(directory / name), size, checksum)
    return errors, checked, deferred


def acoustic_reference(reference):
    """只减去检测器独占的源码与模型。公共依赖、主识别、短句识别和合成全量保留。"""
    detector = ("realtime/atd_server/", "local_mac/models/realtime1-mini-atd/")
    source = {k: v for k, v in reference["python_files"].items()
              if not k.startswith(detector) and k != "local_mac/atd_mlx.py"}
    weights = {k: v for k, v in reference["model_files"].items() if k != "realtime1-mini-atd"}
    return dict(reference, python_files=source, model_files=weights)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", default=os.environ.get("FISH_ROOT"), help="Fish 配套目录，默认读取 FISH_ROOT")
    parser.add_argument("--full", action="store_true", help="读取全部文件核对 SHA-256，约 11.3 GB")
    parser.add_argument("--without-detector", action="store_true", help="仅核验识别与合成，不授予判轮器启动资格")
    args = parser.parse_args()
    if not args.root:
        parser.error("请指定 --root 或 FISH_ROOT")
    if sys.version_info < (3, 11):
        parser.error("请用模型环境的 Python 3.12 执行")
    root = Path(args.root)
    if not (root / "local_mac").is_dir() or (not args.without_detector and not (root / "realtime").is_dir()):
        parser.error("需要 local_mac 目录，启用检测器时还需要 realtime 目录")
    reference = json.loads(REFERENCE.read_text(encoding="utf-8"))
    if args.without_detector:
        reference = acoustic_reference(reference)
        print("仅核验识别和合成环境，未核验 ATD。")
    errors, checked, deferred = verify(root, reference, args.full)
    for message in errors:
        print(message, file=sys.stderr)
    if errors:
        print(f"有 {len(errors)} 项不符合固定参考配置，不能据此确认环境一致。", file=sys.stderr)
        return 1
    print(f"参考版本一致。{len(reference['packages'])} 个依赖，{len(reference['model_files'])} 组模型，"
          f"{checked-deferred} 个文件的 SHA-256 一致。")
    if deferred:
        print(f"另有 {deferred} 个大文件只查大小与文件头，完整核验请加 --full。")
    print("未加载模型，未验证 Metal、端口或通话效果。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
