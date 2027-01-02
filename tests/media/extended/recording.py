"""逐方向读回两种 WAV，用独立频谱投影排除把窄带数据升采样后当作宽带。"""
import json
import math
import struct
import wave

from phone import wait_until


def verify(directory, tone):
    status=directory/"status.json"
    wait_until(status.is_file,"等待测试录音收尾", timeout=5)
    meta=wait_until(lambda:json.loads(status.read_bytes() or "{}"),"录音状态为空")
    assert meta["complete"] and not meta["dropped_frames"], meta
    assert min(meta["wide_rx_frames"],meta["wide_tx_frames"])>=85,meta
    with wave.open(str(directory/"call.wav")) as file:
        assert file.getparams()[:3]==(2,2,8000)
        count=file.getnframes()
    with wave.open(str(directory/"call-16k.wav")) as file:
        assert file.getparams()[:3]==(2,2,16000)
        assert file.getnframes()==2*count
        samples=struct.unpack(f"<{4*count}h",file.readframes(file.getnframes()))
    kernel=[complex(math.cos(math.tau*tone*i/16000),math.sin(math.tau*tone*i/16000)) for i in range(320)]
    hits=[]
    for side in (0,1):
        pcm=samples[side::2]
        scores=[abs(sum(s*w for s,w in zip(pcm[i:i+320],kernel)))/160 for i in range(0,len(pcm)-319,320)]
        hits.append(sum(v>400 for v in scores))
    assert min(hits)>=65,(tone,hits)
    print("WAV 8k/16k",tone,"Hz stereo",hits,"native",meta["wide_rx_frames"],meta["wide_tx_frames"],flush=True)
