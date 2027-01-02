import argparse
from pathlib import Path
import subprocess
import sys
import tempfile

from . import proof, runner
from .suites import ROOT


def main() -> None:
    parser = argparse.ArgumentParser(description="语音中控质量检查")
    parser.add_argument(
        "mode", choices=("pr", "release", "verify", "inventory", "static", "portable", "test-inventory")
    )
    mode = parser.parse_args().mode
    if mode == "verify":
        result = proof.verify_release()
        print("交付记录与源码、两套清单及制品一致", result["jar"])
        return
    if mode == "portable":
        runner.portable()
        return
    if mode == "test-inventory":
        runner.test_inventory()
        return
    if mode == "static":
        runner.static()
        return
    if mode == "release":
        # 同一目录重跑失败不能遗留上一轮成功标记。
        (ROOT / proof.PROOF).unlink(missing_ok=True)
    with tempfile.TemporaryDirectory(prefix="voice-quality-") as tmp:
        runner.execute(mode, Path(tmp).resolve())


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, KeyError, subprocess.SubprocessError) as failure:
        print("质量检查未通过", failure, file=sys.stderr)
        raise SystemExit(1) from failure
