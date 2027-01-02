"""在隔离 SIP 入口核对 G.711 可变包长、真实换端、保持、回退和重复按键。"""
import argparse
import audioop
from concurrent.futures import ThreadPoolExecutor
import json
import math
from pathlib import Path
import re
import select
import selectors
import socket
import struct
import tempfile
import time

from atd.fault_runtime import HOST, ROOT
from atd.playbook.fixture import Console
from extended.gateway import local
from phone import Phone, sessions, tone_frequency, wait_until


class Endpoint(Phone):
    def __init__(self, address, codec, ms):
        super().__init__(address, "9901", codec=codec, dtmf=True, send_media=False, response_timeout=3)
        self.ms, self.cseq = ms, 1
        self.seq, self.stamp = 65527, 0xfffffe06

    def formats(self, codec):
        return [codec, 101], [f"a=rtpmap:{codec} {'PCMU' if codec == 0 else 'PCMA'}/8000",
                              "a=rtpmap:101 telephone-event/8000", "a=fmtp:101 0-15"]

    def sdp(self, direction="sendrecv", host=HOST, pt=None):
        codec = self.payload_type if pt is None else pt
        formats, attributes = self.formats(codec)
        return "\r\n".join(("v=0", f"o=probe 8 {self.cseq} IN IP4 {HOST}", "s=probe",
            f"c=IN IP4 {host}", "t=0 0", f"m=audio {self.rtp.getsockname()[1]} RTP/AVP " + " ".join(map(str, formats)),
            *attributes, f"a=ptime:{self.ms}", f"a={direction}", ""))

    def invite(self):
        self.send("INVITE", 1, "invite", self.sdp())

    def refresh(self, mode="sendrecv", *, update=False, expected=200, host=HOST, pt=None, repeat=False):
        self.cseq += 1
        method = "UPDATE" if update else "INVITE"
        branch = f"change-{self.cseq}"
        offer = self.sdp(mode, host, pt)
        self.send(method, self.cseq, branch, offer)
        reply = self.response(method, self.cseq, expected)
        if repeat:
            self.send(method, self.cseq, branch, offer)
            second = self.response(method, self.cseq, expected)
            assert second.split("\r\n\r\n")[-1] == reply.split("\r\n\r\n")[-1]
        if not update:
            self.send("ACK", self.cseq, branch if expected != 200 else f"ack-{self.cseq}")
        if expected == 200:
            assert f"m=audio {self.remote_rtp[1]} RTP/AVP " in reply, reply[-500:]
            answer = {"sendonly":"recvonly", "recvonly":"sendonly"}.get(mode, mode)
            if host == "0.0.0.0":
                answer = "inactive"
            if answer != "sendrecv" or re.search(r"(?m)^a=(?:sendrecv|recvonly|sendonly|inactive)", reply):
                assert f"a={answer}" in reply.splitlines(), reply[-320:]

    def hang_up(self):
        if self.sender is not None:
            try:
                self.cseq += 1
                self.send("BYE", self.cseq, "bye")
                self.response("BYE", self.cseq)
            finally:
                self.stop_media()

    def send_rtp(self, pt, data, advance):
        header = struct.pack(">BBHII", 0x80, pt, self.seq & 65535, self.stamp & 0xffffffff, self.ssrc)
        self.rtp.sendto(header+data, self.remote_rtp)
        self.seq += 1
        self.stamp += advance

    def key(self):
        # 一个事件含三次终止通知，故意重复相同时间戳。
        for i in range(8):
            block = struct.pack(">BBH", 1, 10 if i < 5 else 138, min(6, i+1)*160)
            self.send_rtp((128 if not i else 0) | 101, block, 0)
            time.sleep(.020)
        self.stamp += 8*160


class MixedOffer(Endpoint):
    """宽带优先时保留同一条 G.711 路径。对端仍声明 Opus 和两种按键时钟。"""
    keep_event = True

    def formats(self, codec):
        formats, attributes = super().formats(codec)
        if not self.keep_event:
            formats, attributes = [codec], attributes[:1]
        if self.cseq > 1:
            return [113, 107, *formats], ["a=rtpmap:113 opus/48000/2", "a=rtpmap:107 telephone-event/48000", *attributes]
        return [113, *formats, 107], ["a=rtpmap:113 opus/48000/2", *attributes, "a=rtpmap:107 telephone-event/48000"]

    def renegotiate(self):
        self.refresh(repeat=True)
        self.keep_event = False
        try:
            self.refresh(update=True, expected=488)
        finally:
            self.keep_event = True

    def response(self, method, sequence, status=200):
        answer = super().response(method, sequence, status)
        if status == 200 and method in {"INVITE", "UPDATE"}:
            lines = answer.splitlines()
            payloads = next(line.split()[3:] for line in lines if line.startswith("m=audio "))
            assert payloads == [str(self.payload_type), "101"], payloads
            assert "a=rtpmap:101 telephone-event/8000" in lines
        return answer


def drain(sock):
    while select.select([sock], [], [], 0)[0]:
        sock.recv(4096)


def exercise(p, *, expect=True, renegotiate=None):
    # 12 个不同的标记音各占两帧，持续 480 ms，再补 240 ms 静音。两种时钟分别计数。
    tones = [400+150*i for i in range(12)]
    encode = audioop.lin2alaw if p.codec == "PCMA" else audioop.lin2ulaw
    voiced = b"".join(encode(struct.pack("<320h", *(round(8000*math.sin(2*math.pi*f*k/8000))
                    for k in range(320))), 2) for f in tones)
    audio = voiced + p.silence * 12
    # 信令往返期间保持发送时钟连续。两轮单独发送会把控制等待误算成网络迟到。
    boundary = len(audio)
    if renegotiate:
        audio += audio
    finish = len(audio) / 8000 + .04
    width = p.ms * 8
    seen, headers, spectrum = [], [], []
    drain(p.rtp)
    skew = 0.
    signal = None
    with selectors.DefaultSelector() as clock, ThreadPoolExecutor(max_workers=1) as signalling:
        clock.register(p.rtp, selectors.EVENT_READ)
        tx = 0
        start = time.monotonic()
        while (elapsed := time.monotonic()-start) < finish:
            if tx < len(audio) and elapsed >= tx/8000:
                if renegotiate and tx == len(voiced):
                    signal = signalling.submit(renegotiate)
                if renegotiate and tx == boundary:
                    assert signal is not None and signal.done(), "第二段标记音开始前未收到重协商结果"
                    signal.result()
                skew=max(skew, elapsed-tx/8000)
                p.send_rtp(p.payload_type, audio[tx:tx+width], width)
                tx += width
                continue
            due = tx/8000 if tx < len(audio) else finish
            if not clock.select(max(0, due-elapsed)):
                continue
            packet, peer = p.rtp.recvfrom(4096)
            if peer != p.remote_rtp or packet[1] & 127 != p.payload_type:
                continue
            assert len(packet) == 172
            headers.append(struct.unpack_from(">HI", packet, 2))
            f = tone_frequency(packet[12:], p.codec)
            spectrum.append((f, len(set(packet[12:])), max((v ^ (85 if p.codec == "PCMA" else 255)) & 127 for v in packet[12:])))
            if f:
                nearest = min(tones, key=lambda t:abs(t-f))
                if abs(nearest-f) < 75 and (not seen or seen[-1] != nearest):
                    seen.append(nearest)
    assert tx == len(audio), "话机未发完全部数据"
    if not expect:
        assert not headers, (p.codec, p.ms, "unexpected TX on hold", len(headers))
        return {}
    assert seen == (tones * 2 if renegotiate else tones), (p.codec, p.ms, seen, len(headers), round(skew*1000,2), spectrum)
    for (seq, ts), (nseq, nts) in zip(headers, headers[1:]):
        assert ((nseq-seq) & 65535) == 1
        assert ((nts-ts) & 0xffffffff) == 160, (ts, nts, seq, nseq)
    markers = [len(seen[:len(tones)]), len(seen[len(tones):])] if renegotiate else len(seen)
    return dict(codec=p.codec, packetMs=p.ms, wires=tx//width, markers=markers,
                outputPackets=len(headers), senderMaxMs=round(skew*1000, 2))


def check_mixed(addr, law, duration, audio):
    with MixedOffer(addr, law, duration) as caller:
        time.sleep(.06)
        result = exercise(caller, renegotiate=caller.renegotiate)
        caller.refresh(update=True)
        caller.key()
        wait_until(lambda: audio().get("dtmfReceived", 0) > 0, "双时钟协商后按键丢失")
        a = audio()
        assert a["rxPacketMs"] == duration and a["invalid"] == 0
        assert a["mediaRefreshes"] == 2 and a["mediaRefreshRejected"] == 1 and a["dtmfReceived"] == 1
        return dict(mixed=law, packetMs=duration, markers=result["markers"], senderMaxMs=result["senderMaxMs"],
                    refreshes=a["mediaRefreshes"], rejected=a["mediaRefreshRejected"], dtmf=a["dtmfReceived"])


def check(jar, directory, adaptive):
    with local(jar, directory, adaptive=adaptive, properties=("-Dmjsip.media.preferWide=true",)) as (addr, base):
        console = Console(base, "operations")
        def audio():
            return console.workspace()["lines"][0]["audio"]
        def released():
            wait_until(lambda:not sessions(base) and not console.workspace()["lines"], "会话没有归零")
        for law in ("PCMA", "PCMU"):
            for duration in (10, 20, 30, 40):
                with Endpoint(addr, law, duration) as p:
                    time.sleep(.06)
                    result = exercise(p)
                    a = audio()
                    if adaptive or duration != 20:
                        assert a["rxPacketMs"] == duration and a["decoded"] >= 30, a
                        assert a[f"packets{duration}Ms"] == result["wires"], a
                        assert a["gaps"] == a["late"] == a["partialLossMs"] == a["invalid"] == 0, a
                    print(json.dumps(dict(**result, adaptive=adaptive, decoded=a.get("decoded"))), flush=True)
                released()
            for duration in (10, 30, 40):
                result = check_mixed(addr, law, duration, audio)
                released()
                print(json.dumps(dict(**result, adaptive=adaptive, released=True)), flush=True)
        with Endpoint(addr, "PCMU", 20) as p:
            time.sleep(.06)
            p.refresh(pt=8, expected=488)
            p.refresh(host="192.0.2.7", expected=488)
            exercise(p)
            p.refresh("sendonly", repeat=True)
            exercise(p, expect=False)
            p.refresh(host="0.0.0.0")
            exercise(p, expect=False)
            p.refresh("recvonly")
            p.refresh("inactive")
            old = p.rtp
            with old:
                p.rtp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                p.rtp.bind((HOST, 0))
                p.ms = 30
                p.stamp, p.seq = 311, 1
                drain(old)
                p.refresh("sendrecv")
                exercise(p)
                assert not select.select([old], [], [], .02)[0], "旧 RTP 端口仍在收音"
            p.ms = 10
            p.refresh(update=True)
            exercise(p)
            p.key()
            wait_until(lambda:audio().get("dtmfReceived", 0) > 0, "未收到按键")
            p.refresh("sendrecv")
            a = audio()
            assert a["dtmfReceived"] == 1 and a["mediaMoves"] == 1 and a["mediaRefreshRejected"] == 2, a
            assert a["mediaHolds"] == a["mediaResumes"] == 1 and a["mediaRefreshes"] == 7, a
            assert a["mediaReceive"] == a["mediaSend"] == 1 and a["rxPacketMs"] == 10
            print(json.dumps(dict(adaptive=adaptive, **{k:v for k,v in a.items()
                if k.startswith("media") or k=="dtmfReceived"})), flush=True)
        released()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=ROOT/"target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar")
    parser.add_argument("--work", type=Path)
    parser.add_argument("--fixed", action="store_true")
    args = parser.parse_args()
    assert __debug__ and args.jar.is_file()
    if args.work:
        args.work.mkdir(parents=True)
        check(args.jar.resolve(), args.work.resolve(), not args.fixed)
    else:
        with tempfile.TemporaryDirectory(prefix="sip-media-") as root:
            check(args.jar.resolve(), Path(root), not args.fixed)
