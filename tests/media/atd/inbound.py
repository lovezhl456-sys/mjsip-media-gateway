"""本机 9989 短话音：正常送达和积压后一次送达使用相同的 RTP 包、序号和时间戳。"""
import argparse
import hashlib
import json
from pathlib import Path
import selectors
import struct
import threading
import time
from phone import Phone, sessions, wait_until
from .fixture import Speech, COUNTS, gateway


class Observe(Speech):
    def frames(self):
        for pcm,event in super().frames():
            if self.detector and pcm:
                COUNTS["input"]+=1
                if max(abs(x[0]) for x in struct.iter_unpack("<h",pcm))>1500:
                    COUNTS["active_input"]+=1
            yield pcm,event


class Buffered(Phone):
    def __init__(self,target,codec,case):
        super().__init__(target,"9989",codec)
        self.case=case
        self.ready=threading.Event()
        self.delivered=threading.Event()
        self.when=[]
        self.sent=0

    def transmit(self):
        if not self.ready.wait(5):return
        self.started=time.monotonic_ns()
        frames=0 if self.case=="silent" else 8
        self.speak(frames)
        with selectors.DefaultSelector() as clock:
            n=0
            while not self.stopped.is_set():
                # 前 400 ms 正常静音。短音的 160 ms 和随后 320 ms 静音一起送到同一真实端口。
                idx=n-20
                delayed=self.case!="normal" and 0<=idx<24
                due=self.started+(43 if delayed else n)*20_000_000
                while (left:=due-time.monotonic_ns())>0:clock.select(left*1e-9)
                if self.stopped.is_set():break
                now=time.monotonic_ns()
                if idx==0:self.start=now
                data=self.silence
                # 中间一段为短音，验证突发时有前后静音也能保住它。
                offset=4 if self.case=="middle" else 0
                if offset<=idx<offset+frames:
                    data=self.pending.popleft()[1]
                    self.sent+=1
                hdr=struct.pack(">BBHII",128,self.payload_type,n&65535,(n*160)&0xffffffff,self.ssrc)
                self.rtp.sendto(hdr+data,self.remote_rtp)
                if 0<=idx<24:self.when.append(round((now-self.start)/1e6,3))
                if idx==23:self.delivered.set()
                n+=1

    def run(self):
        self.ready.set()
        assert self.delivered.wait(4),"测试端没送完"
        tones=self.hear(3.4,700,6)
        t=time.monotonic_ns()
        good=sum(abs(f-700)<=100 for f in tones)
        active=COUNTS['active_input']
        passed=(active==0 and not tones and not COUNTS['tts.start']) if self.case=="silent" else (
            active>=6 and good>=6 and COUNTS['tts.start']==1)
        return dict(case=self.case,codec=self.codec,injected=self.sent,deliveredMs=self.when,
                    input=COUNTS["input"],active=active,asr=COUNTS["asr.open"],final=COUNTS["asr.finalize"],
                    tts=COUNTS["tts.start"],heard=good,sixthMs=round((t-self.start)*1e-6,2) if good>=6 else None,passed=passed)


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("directory",type=Path)
    parser.add_argument("--jar",type=Path,required=True)
    parser.add_argument("--guard",action="store_true")
    parser.add_argument("--repeat",type=int,choices=range(1,6),default=1)
    parser.add_argument("--cases",nargs="+",choices=("normal","burst","middle","silent"),default=["normal","burst","middle","silent"])
    opt=parser.parse_args()
    opt.directory.mkdir(exist_ok=False)
    experiments=[]
    result=dict(jar=hashlib.sha256(opt.jar.read_bytes()).hexdigest(),guard=opt.guard,calls=experiments)
    settings={"MJSIP_FRAME_TIMING":"on","MJSIP_ATD_TEST_PIN":hashlib.sha256(Path(__file__).read_bytes()).hexdigest()}
    if opt.guard:settings["MJSIP_UPLINK_GUARD"]="on"
    with gateway(Observe,jar=opt.jar,directory=opt.directory,settings=settings) as (target,http):
        for _ in range(opt.repeat):
            for codec in ("PCMU","PCMA"):
                for case in opt.cases:
                    COUNTS.clear()
                    with Buffered(target,codec,case) as peer:
                        wait_until(lambda:COUNTS['active']==2,"model pair")
                        row=peer.run()
                        assert len(sessions(http))==1
                    wait_until(lambda:not sessions(http) and not COUNTS['active'],"release",6)
                    experiments.append(row)
                    (opt.directory/'result.json').write_text(json.dumps(result,indent=2))
                    print(codec,case,row['passed'],row['active'],row['asr'],row['tts'],row["heard"],row["sixthMs"],flush=True)
    assert all(x["passed"] for x in experiments),"有未通过的上行场景"


if __name__=='__main__':main()
