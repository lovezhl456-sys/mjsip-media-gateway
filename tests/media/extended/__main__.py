"""在 tests/media 执行 python3.12 -B -m extended，使用全新回环网关，无需数据库。"""
import argparse
from pathlib import Path
import tempfile
import time
from uuid import uuid4

from atd.fault_runtime import ROOT
from extended.gateway import local
from atd.playbook.fixture import Console
from extended.caller import Caller, send_and_receive
from extended.samples import G722, G729, OPUS, TONE, prepare
from extended.recording import verify
from phone import wait_until, sessions


def target(line):
    control = line["controls"]
    return dict(callId=line["callId"],leg=line["leg"],expectedRevision=control["revision"],generation=control["generation"])


def trial(jar, temp):
    samples = prepare(jar,temp)
    recordings={pt:"probe-"+uuid4().hex for pt in (G722,OPUS)}
    with local(jar,temp,record_ids=recordings.values()) as (addr,base):
        ops = Console(base, "operations")
        assert ops.workspace()["media"]["extended"]
        def released():
            wait_until(lambda:not sessions(base) and not ops.workspace()["lines"], "资源没有全部释放", 5)
        with Caller(addr,OPUS,packet_ms=40,status=488):
            pass
        released()
        for pt in [G722,G729,OPUS]:
            with Caller(addr,pt) as p:
                send_and_receive([p],samples)
                audio = ops.workspace()["lines"][0]["audio"]
                assert audio["payloadType"] == pt and audio["clockRate"] == p.clock
                assert audio["codecErrors"] == 0 and audio["decoded"] >= 90, audio
            released()
            if pt in recordings:
                # 录音探针不开放呼叫控制，另开一通确认同一条宽带路径收到并写回实际高频。
                probe=Caller(addr,pt)
                probe.invite_headers["X-Mjsip-Probe"]=recordings[pt]
                with probe:
                    send_and_receive([probe],samples)
                    assert not ops.workspace()["lines"]
                released()
                verify(temp/"recordings"/recordings[pt],TONE[pt])
        rules = ops.workspace()["policies"]
        ops.api("policy", dict(revision=rules[0]["revision"],choice=dict(
            route="9901", transport="udp", profile="lan", settings={"codecs":"wide"})))
        with Caller(addr,OPUS,extra=" 0 9") as a, Caller(addr,G722) as b:
            def active_pair():
                lines = ops.workspace()["lines"]
                return lines if len(lines) == 2 else None
            lines = wait_until(active_pair, "两边没有接通")
            command = dict(commandId=str(uuid4()),target=target(lines[0]),peer=target(lines[1]),
                           expiresAt=int(time.time()*1000)+8000,action="bridge",scope="resumeBoth")
            assert not ops.api("command",command)["error"]
            send_and_receive([a,b],samples)
        released()
        rules = ops.workspace()["policies"]
        ops.api("policy", dict(revision=rules[0]["revision"],choice=dict(
            route="9901", transport="udp", profile="inherit", settings={"codecs":"g711"})))
        with Caller(addr,OPUS,status=488):
            pass
        released()
        print("PASS 40 ms Opus rejected, wideband preferred, G.711 restriction, all calls released")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=ROOT/"target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar")
    args = parser.parse_args()
    assert __debug__ and args.jar.is_file()
    with tempfile.TemporaryDirectory(prefix="codec-check-") as directory:
        trial(args.jar.resolve(),Path(directory))
