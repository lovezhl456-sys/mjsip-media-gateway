"""验证真实带内时钟与独立电话事件、菜单音频和释放。需要可创建隔离空库的 MySQL。"""
from contextlib import ExitStack
import argparse
import os
from pathlib import Path
import selectors
import struct
import time

from atd.fault_runtime import ROOT
from atd.playbook.fixture import Lab, Console
from extended.caller import Caller
from extended.samples import OPUS, G722, opus, ffmpeg, levels
from phone import sessions, wait_until


def trial(lab, pt):
    count = 150
    if pt == OPUS:
        silence = opus([bytes(640)]*count, True)
    else:
        data = ffmpeg(["-f","s16le","-ar","16000","-ac","1"], ["-c:a","g722","-f","g722"], bytes(640*count))
        silence = [data[n:n+160] for n in range(0,len(data),160)]
    desk = Console(lab.base,"operations")
    before = {item["id"] for item in lab.console.workspace()["runs"]}
    ledger = lab.db.ledger()
    with lab.services.scenario("wide_key") as case:
        case.spoken,case.tts = "",[]
        with Caller(lab.target,pt,extension="9988") as p, selectors.DefaultSelector() as timer:
            frames = []
            timer.register(p.rtp,selectors.EVENT_READ)
            ticks = p.clock//50
            start = time.monotonic()
            i = 0
            while True:
                now = time.monotonic()-start
                if i<count and now>=i*.02:
                    n = i-65
                    if 0<=n<8:
                        # 一个按键，一个起点，五次更新和三次结束，变更时间戳前保持同一 SSRC。
                        kind,ts = 107,8000+65*ticks
                        body = struct.pack("!BBH",1,10+(128 if n>=5 else 0),min(n+1,6)*ticks)
                    else:
                        kind,ts,body = pt,8000+i*ticks,silence[i]
                    packet = struct.pack("!BBHII",128,kind,i+100,ts,p.ssrc)+body
                    p.rtp.sendto(packet,p.remote_rtp)
                    i += 1
                    continue
                if now>=count*.02:
                    break
                if timer.select(max(0,i*.02-now)):
                    packet,source = p.rtp.recvfrom(2048)
                    if source == p.remote_rtp and packet[1]&127 == pt:
                        frames.append(packet[12:])
            audio = desk.workspace()["lines"][0]["audio"]
            assert audio["gaps"] == 0 and audio["codecErrors"] == 0, audio
            assert sum("测试订单号" in sentence for sentence in case.tts)==1, case.tts
        wait_until(lambda:not sessions(lab.base) and not lab.services.slot.locked(), "通话没有完整释放", 5)
        run = wait_until(lambda:next((r for r in lab.console.workspace()["runs"] if r["id"] not in before),None),
                         "没有找到本通回执")
        report = lab.console.report(run["id"])
        assert [e["target"] for e in report["events"] if e["event"]=="key_1"]==["collect"]
        assert not case.posts and ledger==lab.db.ledger()
        heard = sum(v>2500 for v in levels(pt,frames,800))
        assert heard>=6, (pt,heard)
        print("PASS",pt,"event=107",p.clock,"Hz","key_1=1","prompt_frames",heard,"gaps",audio["gaps"],
              "plc_ms",audio["plcMs"],"released",flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar",type=Path,default=ROOT/"target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar")
    args = parser.parse_args()
    assert __debug__ and args.jar.is_file()
    os.environ["MJSIP_TEST_MEDIA_ENGINE"] = "1"
    with ExitStack() as stack:
        lab = Lab(stack,args.jar.resolve())
        for codec in (OPUS,G722):
            trial(lab,codec)
