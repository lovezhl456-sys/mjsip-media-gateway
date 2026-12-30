"""在 9989 真正发出三段 G.711 音频时中止上行，分别检验首包、续播与外部打断。"""
import argparse
import hashlib
import json
from pathlib import Path
import socket
import threading
import time
from urllib.request import Request, urlopen

from phone import Phone, sessions, wait_until
from .fixture import COUNTS, gateway
from .simulator import Signals, SOUNDS

# 每段 32 个 20 ms 帧。按音高检查段落、次序以及是否真的送出。
class Reply(Signals):
    def synthesize(self,owner,text):
        if text=="First." and self.early:
            self.requested.set()
            assert self.silent.wait(2)
            # 让上行尾部在 TTS 到达前排空。
            time.sleep(.24)
        return super().synthesize(owner,text)


class Peer(Phone):
    def __init__(self,target,codec,early):
        self.requested=threading.Event()
        self.silent=threading.Event()
        self.uplink=[]
        self.kind=early
        super().__init__(target,"9989",codec=codec,on_media_sent=self.packet)

    def packet(self,at,payload):
        self.uplink.append(time.monotonic_ns())
        if self.requested.is_set() and not self.silent.is_set():
            self.silent.set()
            self.stopped.wait(1.26)

    def collect(self,http,scenario):
        key=next(iter(sessions(http)))
        start=time.monotonic_ns()
        self.speak(22)
        heard=[]
        generation=None
        while time.monotonic_ns()-start<10_000_000_000:
            self.rtp.settimeout(.12)
            try:packet,source=self.rtp.recvfrom(2048)
            except socket.timeout:
                if heard and time.monotonic_ns()-heard[-1][0]>1_820_000_000:break
                continue
            if source!=self.remote_rtp or len(packet)!=172 or packet[1]&127!=self.payload_type:continue
            pcm=packet[12:]
            if len(set(pcm))<=3:continue
            hz=25*sum(bool((a^b)&128) for a,b in zip(pcm,pcm[1:]))
            heard.append([time.monotonic_ns(),int.from_bytes(packet[2:4],"big"),int.from_bytes(packet[4:8],"big"),hz])
            if len(heard)==5 and scenario in ("mid","cut"):
                self.requested.set()
            if scenario=="cut" and len(heard)==8:
                generation=sessions(http)[key]["generation"]
                with urlopen(Request(f"{http}/v1/sessions/{key}/interrupt",method="POST"),timeout=3) as response:
                    assert response.status in (200,202,204)
                wait_until(lambda:sessions(http)[key]["generation"]==generation+1,"interrupt")
            if len(heard)>=96:break
        assert list(sessions(http))==[key]
        gaps=[(b[0]-a[0])/1e6 for a,b in zip(heard,heard[1:])]
        silent=max(zip(self.uplink,self.uplink[1:]),key=lambda x:x[1]-x[0])
        ticks=[(b[2]-a[2])%2**32 for a,b in zip(heard,heard[1:])]
        counts=[sum(abs(r[3]-v)<=100 for r in heard) for v in SOUNDS.values()]
        ordered=all(abs(row[3]-list(SOUNDS.values())[min(i//32,2)])<=100 for i,row in enumerate(heard))
        return dict(codec=self.codec,scenario=scenario,tones=counts,ordered=ordered,
                    maxRtpGapSamples=max(ticks,default=0),maxArrivalGapMs=round(max(gaps,default=0),2),
                    maxInputGapMs=round((silent[1]-silent[0])/1e6,2),
                    during=sum(silent[0]<=r[0]<silent[1] for r in heard),
                    afterFirstMs=round((heard[-1][0]-heard[0][0])/1e6,2) if heard else None,
                    interrupt=generation is not None,span=silent,frames=heard)


def ok(item):
    silent=item["scenario"]!="normal"
    if not item["ordered"] or (silent and item["maxInputGapMs"]<1200):return False
    if item["scenario"]=="cut":
        return item["interrupt"] and 8<=len(item["frames"])<=13 and item["tones"][1:]==[0,0]
    return (item["tones"]==[32]*3 and item["maxRtpGapSamples"]<=320
            and item["maxArrivalGapMs"]<=120 and (not silent or item["during"]>=25))


if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("folder",type=Path)
    p.add_argument("--jar",type=Path,required=True)
    p.add_argument("--codecs",nargs="+",choices=["PCMA","PCMU"],default=["PCMU","PCMA"])
    p.add_argument("--cases",nargs="+",choices=["normal","mid","early","cut"],default=["normal","mid","early","cut"])
    p.add_argument("--timing",action="store_true")
    opt=p.parse_args()
    opt.folder.mkdir(parents=True,exist_ok=False)
    meta={"jar":hashlib.sha256(opt.jar.read_bytes()).hexdigest(),"calls":[]}
    settings={"MJSIP_FRAME_TIMING":"on","MJSIP_ATD_TEST_PIN":hashlib.sha256(Path(__file__).read_bytes()).hexdigest()} if opt.timing else {}
    with gateway(Reply,jar=opt.jar,directory=opt.folder,settings=settings,options=("--gateway.routing.routes[9989].idle-keepalive=true",)) as (target,url):
        for codec in opt.codecs:
            for case in opt.cases:
                with Peer(target,codec,case=="early") as phone:
                    Reply.early=phone.kind
                    Reply.requested=phone.requested
                    Reply.silent=phone.silent
                    result=phone.collect(url,case)
                wait_until(lambda:not sessions(url) and not COUNTS["active"],"calls must drain",6)
                result["ok"]=ok(result)
                meta["calls"].append(result)
                (opt.folder/"result.json").write_text(json.dumps(meta,indent=2))
                print("PASS" if result["ok"] else "FAIL",codec,case,result["tones"],
                      result["maxRtpGapSamples"],result["maxArrivalGapMs"],result["during"],flush=True)
    assert all(c["ok"] for c in meta["calls"]), "未满足全部时钟、顺序或取消条件"
