"""给回环浏览器及 UDP 测试提供相同的分段音。可选插入一段本地合成中文。"""
import argparse
import base64
from contextlib import ExitStack
from http.server import ThreadingHTTPServer
import json
from pathlib import Path
import threading
import time
import wave

from .fixture import HOST, Speech, tone

SOUNDS={"First.":700,"Second.":1100,"Last.":1600}


class Signals(Speech):
    audio={k:tone(v) for k,v in SOUNDS.items()}

    def phrases(self):
        return self.audio

    def synthesize(self,owner,text):
        pcm=self.audio[text]
        print("FIXTURE_READY",time.monotonic_ns(),owner,len(pcm),flush=True)
        return pcm

    def do_GET(self):
        if self.path=="/health":
            self.send_body(b'{"status":"UP"}',"application/json")
            return
        super().do_GET()


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("status",type=Path)
    parser.add_argument("--wave",type=Path)
    opt=parser.parse_args()
    if opt.wave:
        with wave.open(str(opt.wave)) as f:
            assert (f.getframerate(),f.getsampwidth(),f.getnchannels())==(24000,2,1)
            assert 0<f.getnframes()<=24000*6
            pcm=f.readframes(f.getnframes())
        for offset in range(0,len(pcm),960*32):
            Signals.audio[f"Phrase {offset//(960*32)}."]=base64.b64encode(pcm[offset:offset+960*32]).decode()
    with ExitStack() as stack:
        ports=[]
        for _ in range(2):
            server=stack.enter_context(ThreadingHTTPServer((HOST,0),Signals))
            threading.Thread(target=server.serve_forever,daemon=True).start()
            ports.append(server.server_port)
        with opt.status.open("x") as f:json.dump(ports,f)
        threading.Event().wait()
