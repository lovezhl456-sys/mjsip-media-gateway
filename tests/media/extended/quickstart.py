"""首次回环只用标准库、JDK 和已打包网关。测试号码只存在于这个临时实例中。"""
import argparse
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from urllib.request import Request, urlopen

from extended.gateway import local
from phone import Phone, sessions, wait_until

ROOT = Path(__file__).resolve().parents[3]


def check_tone(phone: Phone, hz: int) -> int:
    half = 4000 // hz
    wave = (bytes([159])*half + bytes([31])*half) * (80 // half)
    phone.pending.extend((phone.payload_type, wave, 0) for _ in range(16))
    tones = phone.hear(3, frequency=hz, frames=8)
    heard = sum(abs(tone - hz) <= 100 for tone in tones)
    if heard < 8:
        raise RuntimeError(f"RTP 回环失败，期望 {hz} Hz，收到 {heard} 帧")
    wait_until(lambda: not phone.pending, "上行帧未发完")
    return heard


def run(jar: Path, plugin: bool, temp: Path) -> dict:
    addon = temp / "echo-provider.jar" if plugin else None
    if addon:
        subprocess.run([sys.executable, "-B", str(ROOT / "examples/echo-provider/build.py"),
                        str(jar), str(addon)], check=True)
    route = "9907" if plugin else "9901"
    with local(jar, temp, plugin=addon) as (address, base):
        with Phone(address, route, response_timeout=5) as phone:
            state = sessions(base)
            if len(state) != 1:
                raise RuntimeError("SIP 已接听，但会话数量不为一")
            key, entry = next(iter(state.items()))
            first = check_tone(phone, 500)
            request = Request(f"{base}/v1/sessions/{key}/interrupt", method="POST")
            with urlopen(request, timeout=3) as response:
                change = json.load(response)
            if (entry["generation"], change["generation"], change["session_id"]) != (1, 2, key):
                raise RuntimeError("打断后代次与会话不符")
            second = check_tone(phone, 1000)
        wait_until(lambda: not sessions(base), "BYE 后没有释放会话", 5)
    proof = {"route": route, "codec": "PCMU", "echo500": first, "echo1000": second,
             "generation": [1, 2], "remaining": 0}
    if plugin:
        closed = re.findall(r"demo-echo closed frames=(\d+) interrupts=(\d+)", (temp / "gateway.log").read_text())
        if len(closed) != 1 or int(closed[0][0]) < first + second or int(closed[0][1]) != 1:
            raise RuntimeError(f"外部提供方的处理、打断或释放次数不符 {closed}")
        proof["providerClosed"] = 1
    return proof


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", type=Path, default=ROOT / "target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar")
    parser.add_argument("--plugin", action="store_true")
    args = parser.parse_args()
    if not __debug__:
        parser.error("请关闭 Python 优化以保留回环断言")
    if not args.jar.is_file():
        parser.error("未找到网关，请先按 docs/deployment/reproduce.md 构建，或指定 --jar")
    with tempfile.TemporaryDirectory(prefix="speech-quickstart-") as name:
        temp = Path(name)
        try:
            result = run(args.jar.resolve(), args.plugin, temp)
        except Exception:
            log = temp / "gateway.log"
            if log.exists():
                print("\n".join(log.read_text(errors="replace").splitlines()[-22:]), file=sys.stderr)
            raise
        print(json.dumps(result))
        print("双向音频回环通过，打断后收到新音调，通话和临时进程均已关闭。")


if __name__ == "__main__":
    main()
