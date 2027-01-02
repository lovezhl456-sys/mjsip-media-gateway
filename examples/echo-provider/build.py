"""用目标网关的公开接口和原有运行库编译外部插件，不复制网关类到插件。"""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile

SOURCE = Path(__file__).resolve().parent / "src/main"


def build(gateway: Path, output: Path, *, source: Path = SOURCE) -> None:
    gateway = gateway.resolve(strict=True)
    output = output.resolve()
    if gateway == output:
        raise ValueError("插件与主程序路径不能相同")
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="echo-provider-") as work:
        temp = Path(work)
        subprocess.run(["jar", "--extract", "--file", str(gateway),
                        "BOOT-INF/classes", "BOOT-INF/lib"], cwd=temp, check=True)
        classes = temp / "provider"
        libraries = os.pathsep.join(("BOOT-INF/classes", "BOOT-INF/lib/*"))
        subprocess.run(["javac", "--release", "21", "-proc:none", "-encoding", "UTF-8",
                        "-Xlint:all,-path", "-Werror", "-cp", libraries, "-d", str(classes),
                        *sorted((source.resolve() / "java").rglob("*.java"))], cwd=temp, check=True)
        subprocess.run(["jar", "--create", "--file", str(output), "-C", str(classes), ".",
                        "-C", str(source.resolve() / "resources"), "."], cwd=temp, check=True)


if __name__ == "__main__":
    args = argparse.ArgumentParser()
    args.add_argument("gateway", type=Path)
    args.add_argument("output", type=Path)
    options = args.parse_args()
    build(options.gateway, options.output)
