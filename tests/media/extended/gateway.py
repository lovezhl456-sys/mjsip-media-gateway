"""扩展媒体和 SIP 互通共用的独立回环实例。"""
from contextlib import contextmanager
import json
import os
import socket
import subprocess
from urllib.request import urlopen

from atd.fault_runtime import HOST, private_port
from phone import wait_until


@contextmanager
def local(jar, temp, *, adaptive=True, properties=(), record_ids=(), denoise=False, plugin=None, plugin_id="demo-echo", direct=None, jitter=60):
    sip = private_port(socket.SOCK_DGRAM)
    http = private_port()
    rtp = private_port(socket.SOCK_DGRAM, width=12)
    while rtp <= sip < rtp+12:
        sip = private_port(socket.SOCK_DGRAM)
    ops = temp / "ops"
    ops.mkdir(exist_ok=True)
    config = {"routing": {"routes": {"9901": {"mode": "local-echo"}}}, "operations": {"directory": str(ops)}}
    launch = ["-jar", str(jar)]
    if direct is not None:
        config["direct"] = direct
        config["routing"]["routes"]["9902"] = {"mode": "external"}
    if plugin is not None:
        config["routing"]["routes"]["9907"] = {"backend": plugin_id, "options": {"profile": "echo"}}
        launch = [f"-Dloader.path={plugin}", "-cp", str(jar), "org.springframework.boot.loader.launch.PropertiesLauncher"]
    if record_ids:
        config["recording"]={"directory":str(temp/"recordings"),"session-ids":list(record_ids)}
    if denoise:
        config["routing"]["routes"]["9901"]["uplink-denoise"]=True
    env = dict(PATH=os.environ["PATH"], HOME=str(temp), SIP_PORT=str(sip), HTTP_PORT=str(http),
               RTP_MIN_PORT=str(rtp), RTP_MAX_PORT=str(rtp+11), HTTP_BIND_IP=HOST, SIP_BIND_IP=HOST,
               SIP_ADVERTISE_IP=HOST, SIP_ANSWER_DELAY_MS="0", RTP_BIND_IP=HOST, RTP_ADVERTISE_IP=HOST,
               RTP_JITTER_MS=str(jitter), SPRING_APPLICATION_JSON=json.dumps({"gateway":config}), SPEECH_MODE="external")
    base = f"http://{HOST}:{http}"
    with (temp/"gateway.log").open("wb") as log:
        proc = subprocess.Popen(["java",*properties,f"-Dmjsip.media.adaptive={str(adaptive).lower()}","-Dmjsip.media.codecs=true",
                                 "-XX:ActiveProcessorCount=4","-Xmx360m", *launch],
                                env=env, cwd=temp, stdout=log, stderr=subprocess.STDOUT)
        try:
            def ready():
                if proc.poll() is not None:
                    raise RuntimeError("隔离网关启动失败")
                try:
                    with urlopen(base+"/healthz",timeout=1) as response:
                        return json.load(response)["status"] == "UP"
                except OSError:
                    return False
            wait_until(ready,"等待隔离网关",25)
            yield (HOST,sip),base
        finally:
            proc.terminate()
            try:
                proc.wait(10)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(5)
