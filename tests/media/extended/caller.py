"""只在独立回环端口发 RTP 和 SIP。保留对端原始 SDP 属性供协商核对。"""
import selectors
import struct
import time

from extended.samples import G729, OPUS, MAPPING, TONE, levels
from phone import Phone


class Caller(Phone):
    def __init__(self, target, pt, *, extension="9901", status=200, extra="", packet_ms=20):
        super().__init__(target, extension, send_media=False, answer_status=status)
        self.payload_type = pt
        self.extra = extra
        self.packet_ms = packet_ms
        self.clock = 48000 if pt == OPUS else 8000

    def invite(self):
        pt = self.payload_type
        offer = [
            "v=0", "o=probe 1 1 IN IP4 127.0.0.1", "s=probe", "c=IN IP4 127.0.0.1", "t=0 0",
            f"m=audio {self.rtp.getsockname()[1]} RTP/AVP {pt}{self.extra} 107",
            f"a=rtpmap:{pt} {MAPPING[pt]}", f"a=ptime:{self.packet_ms}", "a=sendrecv",
            f"a=rtpmap:107 telephone-event/{self.clock}", "a=fmtp:107 0-15",
        ]
        if pt == OPUS:
            offer.append(f"a=fmtp:{pt} useinbandfec=1;maxaveragebitrate=32000;maxplaybackrate=16000")
        if pt == G729:
            offer.append(f"a=fmtp:{pt} annexb=no")
        self.send("INVITE", 1, "invite", "\r\n".join(offer) + "\r\n")

    def response(self, method, *args):
        response = super().response(method, *args)
        if method == "INVITE" and self.answer_status == 200:
            attrs = response.lower().splitlines()
            pt = self.payload_type
            assert f"a=rtpmap:{pt} {MAPPING[pt]}".lower() in attrs, attrs[-15:]
            assert f"a=rtpmap:107 telephone-event/{self.clock}" in attrs, attrs[-15:]
            if pt == OPUS:
                assert any(a.startswith(f"a=fmtp:{pt} ") and "useinbandfec=1" in a for a in attrs)
            elif pt == G729:
                assert f"a=fmtp:{pt} annexb=no" in attrs
            media = next(a for a in attrs if a.startswith("m=audio "))
            assert set(media.split()[3:]) == {str(pt), "107"}
        return response


def send_and_receive(phones, samples):
    received = {p: [] for p in phones}
    with selectors.DefaultSelector() as clock:
        for p in phones:
            clock.register(p.rtp, selectors.EVENT_READ, p)
        start = time.monotonic()
        step = 0
        while True:
            now = time.monotonic()-start
            if step < 100 and now >= step*.02:
                for p in phones:
                    pt = p.payload_type
                    ts = 8000+step*(p.clock//50)
                    header = struct.pack("!BBHII", 128, pt, 100+step, ts, p.ssrc)
                    p.rtp.sendto(header + samples[pt][step], p.remote_rtp)
                step += 1
                continue
            if now >= 2.3:
                break
            for key, _ in clock.select(max(0, (step*.02 if step < 100 else 2.3)-now)):
                p = key.data
                packet, src = p.rtp.recvfrom(2048)
                if src != p.remote_rtp or len(packet) <= 12:
                    continue
                _, kind, seq, ts, _ = struct.unpack_from("!BBHII", packet)
                assert kind & 127 == p.payload_type
                received[p].append((seq, ts, packet[12:]))
    assert step == 100
    for p, data in received.items():
        pt = p.payload_type
        # 故意停止上行 300 ms，末尾最多补偿三帧。补声不参与原始音频能否到达的判断。
        assert 90 <= len(data) <= 103, (pt, len(data))
        deltas = [((b[1]-a[1]) & 0xffffffff) for a,b in zip(data,data[1:])]
        assert all(0 < delta and delta % (p.clock//50) == 0 for delta in deltas), (pt, deltas)
        assert all((b[0]-a[0]) & 65535 == 1 for a,b in zip(data, data[1:]))
        expected = TONE[phones[(phones.index(p)+1) % len(phones)].payload_type]
        scores = levels(pt, [r[2] for r in data], expected)
        heard = sum(score > 400 for score in scores[:100])
        assert heard >= 65, (pt, expected, heard, round(max(scores, default=0)))
        print("bridge" if len(phones)>1 else "echo", MAPPING[pt], "pt", pt, "rx", len(data),
              "timestamp_step", p.clock//50, "tone_hz", expected, "tone_frames", heard, flush=True)
