"""本机 9989 真实 SIP/RTP 入口。模拟识别、话轮事件和合成，仅监听回环地址。"""
import base64
from collections import Counter
from http.server import ThreadingHTTPServer
import json
import math
import os
from pathlib import Path
import socket
import struct
import subprocess
import tempfile
import threading
import time
from urllib.request import urlopen
from contextlib import contextmanager

from phone import wait_until
from provider_fixture import ProviderFixture

HOST = "127.0.0.1"
COUNTS = Counter()
REJECT = threading.Event()
DROP = threading.Event()
# 回环套件串行驱动，每次在新来电前选定故障，挂断并排空后才切换。
FIRST_REPLY = None


@contextmanager
def first_reply_fault(value):
    global FIRST_REPLY
    assert FIRST_REPLY is None and not COUNTS["active"]
    FIRST_REPLY=value
    try:
        yield
    finally:
        FIRST_REPLY=None


ROOT = Path(__file__).resolve().parents[3]


def tone(hz):
    # 每个消息不超过已有协议夹具的 64 KB 帧上限。
    return base64.b64encode(b"".join(struct.pack("<h", int(7500*math.sin(2*math.pi*hz*n/24000)))
                                     for n in range(24*640))).decode()


class Speech(ProviderFixture):
    def do_GET(self):
        self.detector = self.path.startswith("/v1/atd/session")
        assert self.path==("/v1/atd/session?sr=16000" if self.detector else "/speech")
        if not self.detector and REJECT.is_set():
            self.send_error(503)
            return
        self.path="/v1/realtime"
        super().do_GET()

    def frames(self):
        while True:
            header=self.rfile.read(2)
            if len(header)!=2 or (header[0]&15)==8:break
            length=header[1]&127
            if length==126:length=struct.unpack(">H",self.rfile.read(2))[0]
            assert length<65536 and header[1]&128
            mask=self.rfile.read(4)
            payload=bytes(b^mask[n%4] for n,b in enumerate(self.rfile.read(length)))
            if (header[0]&15)==2:
                assert len(payload)==640
                yield payload,None
            else:yield None,json.loads(payload)

    def realtime(self, scenario):
        COUNTS["active"]+=1
        try:
            if self.detector:self.detect()
            else:self.speech()
        finally:COUNTS["active"]-=1

    def phrases(self):
        return ("Test.",)

    def synthesize(self,owner,text):
        return tone(700 if owner==1 else 1600)

    def detect(self):
        frames=0
        stage=0
        active=0
        for pcm,obj in self.frames():
            if obj is not None:
                assert obj["type"]=="playing"
                COUNTS["playing_"+str(obj["value"])]+=1
                continue
            frames+=1
            if max(abs(value) for value, in struct.iter_unpack("<h",pcm))>1500:
                active+=1
            if frames%16:continue
            event=None
            if stage==0 and active:
                event="turn_start"
                stage=1
            elif stage==1 and not active:
                stage=2
                event="eager"
            elif stage==2:stage=3
            elif stage==3:
                stage=0
                event="turn_end"
            active=0
            self.write_event(dict(type="tick",token=event or "silent",end_ms=frames*20,
                                  events=[dict(type=event,start_ms=frames*20-320)] if event else []))

    def speech(self):
        frames=0
        for pcm,obj in self.frames():
            if pcm:
                if DROP.is_set():
                    self.connection.shutdown(socket.SHUT_RDWR)
                    return
                frames+=1
                continue
            k=obj["type"]
            COUNTS[k]+=1
            owner=obj.get("id")
            if k=="open":
                assert obj["recover_tts"] is True
                self.write_event(dict(type="ready"))
            elif k=="asr.open":
                if obj["overlap"]:
                    self.write_event(dict(type="asr.hint",id=owner,intent="request",through=frames*20))
                self.write_event(dict(type="asr.partial",id=owner,revision=1,through=frames*20,text="Hello"))
            elif k in ("asr.refresh","asr.finalize"):
                final=k=="asr.finalize"
                self.write_event(dict(type="asr.final" if final else "asr.partial",id=owner,
                                      through=obj["through"],revision=3 if final else 2,text="Hello"))
            elif k in ("speech.reply.start","speech.reply.commit"):
                if FIRST_REPLY=="timeout" and owner==1:
                    COUNTS["fault"]+=1
                    continue
                if FIRST_REPLY and owner==2:
                    assert obj["history"]==[{"role":"user","content":"Hello"}],obj["history"]
                    self.write_event(dict(type="reply.done",id=1,finish="empty"))
                    self.write_event(dict(type="tts.pcm",id=1,pcm=tone(2400),text="old"))
                    COUNTS["resumed"]+=1
                if owner==1 and FIRST_REPLY in ("empty","stop","blank","no_status"):
                    if FIRST_REPLY=="blank":
                        self.write_event(dict(type="reply.segment",id=owner,text="\t   "))
                    cause={} if FIRST_REPLY=="no_status" else dict(finish="empty" if FIRST_REPLY=="empty" else "stop")
                    self.write_event(dict(type="reply.done",id=owner,**cause))
                    COUNTS["fault"]+=1
                    continue
                for phrase in self.phrases():
                    if FIRST_REPLY and owner==2:
                        self.write_event(dict(type="reply.segment",id=owner,text="  "))
                    self.write_event(dict(type="reply.segment",id=owner,text=phrase))
                self.write_event(dict(type="reply.done",id=owner))
            elif k=="tts.start":
                if FIRST_REPLY and owner==1:
                    assert FIRST_REPLY in ("failed","zero","silence")
                    fault=dict(type="tts.failed",id=owner,text=obj["text"])
                    if FIRST_REPLY!="failed":
                        raw=bytes(960*8) if FIRST_REPLY=="silence" else b""
                        fault.update(type="tts.pcm",pcm=base64.b64encode(raw).decode())
                    self.write_event(fault)
                    COUNTS["fault"]+=1
                    continue
                if FIRST_REPLY:
                    self.write_event(dict(type="tts.failed",id=1,text=obj["text"]))
                self.write_event(dict(type="tts.pcm",id=owner,pcm=self.synthesize(owner,obj["text"]),text=obj["text"]))
            elif k=="speech.reply.cancel":
                self.write_event(dict(type="tts.pcm",id=owner,pcm=tone(2400),text="late"))


def port(kind):
    with socket.socket(socket.AF_INET,kind) as s:
        s.bind((HOST,0))
        return s.getsockname()[1]


@contextmanager
def gateway(fixture=Speech, *, jar=None, directory=None, settings=None, options=()):
    sip,api=port(socket.SOCK_DGRAM),port(socket.SOCK_STREAM)
    http=f"http://{HOST}:{api}"
    with (ThreadingHTTPServer((HOST,0),fixture) as a, ThreadingHTTPServer((HOST,0),fixture) as b,
          (tempfile.TemporaryFile() if directory is None else (directory/"gateway.log").open("w+b")) as log):
        for srv in (a,b):threading.Thread(target=srv.serve_forever,daemon=True).start()
        env=dict(os.environ,HTTP_PORT=str(api),SIP_PORT=str(sip),RTP_MIN_PORT="46100",RTP_MAX_PORT="46119",
                 SIP_BIND_IP=HOST,SIP_ADVERTISE_IP=HOST,RTP_BIND_IP=HOST,RTP_ADVERTISE_IP=HOST,
                 SPEECH_MODE="external",SIP_ANSWER_DELAY_MS="0",HTTP_BIND_IP=HOST,
                 MJSIP_ATD_PORT=str(a.server_port),MJSIP_SPEECH_PORT=str(b.server_port),MJSIP_ATD_PREFETCH="on")
        if settings:env.update(settings)
        jar=jar or ROOT/"target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar"
        proc=subprocess.Popen(["java","-jar",str(jar),"--gateway.routing.routes[9989].mode=atd-cascade",*options],
                              env=env,stdout=log,stderr=log)
        try:
            def ready():
                if proc.poll() is not None:
                    log.seek(0)
                    raise AssertionError(log.read()[-1800:].decode(errors="replace"))
                try:
                    with urlopen(http+"/healthz",timeout=1) as stream:return stream.status==200
                except OSError:return False
            wait_until(ready,"JAR not ready",20)
            yield (HOST,sip),http
        finally:
            proc.terminate()
            proc.wait(timeout=12)
            for srv in (a,b):srv.shutdown()
