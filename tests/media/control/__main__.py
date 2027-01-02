"""使用一个指定 JAR，按场景建立和清空独立回环环境。"""

import argparse
import json
from pathlib import Path

from .agent import mute
from .calls import control, transfer
from .plugin import plugin

scenarios = {
    "control": control,
    "transfer": transfer,
    "mute": mute,
    "plugin-controls": plugin,
}
parser = argparse.ArgumentParser()
parser.add_argument("scenario", choices=scenarios)
parser.add_argument("--jar", type=Path, required=True)
args = parser.parse_args()
if not __debug__:
    parser.error("需要启用断言")
result = scenarios[args.scenario](args.jar.resolve(strict=True))
print(json.dumps({args.scenario: result}, ensure_ascii=False))
