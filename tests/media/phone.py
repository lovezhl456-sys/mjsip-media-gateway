"""Small loopback SIP caller with a paced RTP stream for the system tests."""
import collections
import json
import re
import selectors
import socket
import struct
import threading
import time
from urllib.request import urlopen
from uuid import uuid4


def sessions(http):
    with urlopen(f"{http}/v1/sessions", timeout=2) as response:
        return {session["id"]: session for session in json.load(response)}


def wait_until(check, description, timeout=3):
    deadline = time.monotonic() + timeout
    while True:
        result = check()
        if result:
            return result
        if time.monotonic() >= deadline:
            raise AssertionError(description)
        time.sleep(0.025)


def decode(value, codec):
    if codec == "PCMU":
        value ^= 255
        magnitude = ((value & 15) * 8 + 132) << ((value >> 4) & 7)
        return (magnitude - 132) * (-1 if value & 128 else 1)
    value ^= 85
    exponent = (value >> 4) & 7
    magnitude = (value & 15) * 16
    magnitude = (magnitude + 264) << (exponent - 1) if exponent else magnitude + 8
    return magnitude * (1 if value & 128 else -1)


def tone_frequency(payload, codec):
    """按有效过零点的间隔估算标记音，允许滤波器启动延迟、静音帧尾和三个码字的 2 kHz 正弦。"""
    pcm = [decode(x, codec) for x in payload]
    threshold = max(40, max(map(abs, pcm), default=0)//6)
    edges = []
    positive = None
    for index, sample in enumerate(pcm):
        # 低通建立过程的低电平振铃和数码静音均不计为声波周期。
        if abs(sample) <= threshold:
            continue
        if positive is not None and (sample > 0) != positive:
            edges.append(index)
        positive = sample > 0
    if len(edges) < 3:
        return 25*len(edges) if edges else None
    return round(4000*(len(edges)-1)/(edges[-1]-edges[0]))


class Phone:
    def __init__(self, target, extension, codec="PCMU", dtmf=False, answer_status=200, send_media=True,
                 response_timeout=8, invite_headers=None, on_media_sent=None):
        self.invite_headers = invite_headers or {}
        self.target = target
        self.codec = codec
        self.payload_type = {"PCMU": 0, "PCMA": 8}[codec]
        self.silence = bytes([0xff if codec == "PCMU" else 0xd5]) * 160
        self.call_id = uuid4().hex
        self.ssrc = int(self.call_id[-8:], 16)
        self.uri = f"sip:{extension}@{target[0]}:{target[1]}"
        self.to = f"<{self.uri}>"
        self.dtmf_requested = dtmf
        self.answer_status = answer_status
        self.response_timeout = response_timeout
        self.send_media = send_media
        self.on_media_sent = on_media_sent
        self.dtmf_payload_type = None
        self.pending = collections.deque()
        self.stopped = threading.Event()
        self.sender = None

    def __enter__(self):
        self.sip = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.rtp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            self.sip.bind(("127.0.0.1", 0))
            self.rtp.bind(("127.0.0.1", 0))
            self.caller = f"sip:probe@127.0.0.1:{self.sip.getsockname()[1]}"
            self.connect()
            return self
        except BaseException:
            self.__exit__()
            raise

    def __exit__(self, *_):
        try:
            self.hang_up()
        finally:
            self.sip.close()
            self.rtp.close()

    def send(self, method, sequence, branch, body="", to=None):
        content_type = "Content-Type: application/sdp\r\n" if body else ""
        extra = ""
        if method == "INVITE":
            extra = "".join(f"{name}: {value}\r\n" for name, value in self.invite_headers.items())
        request = (
            f"{method} {self.uri} SIP/2.0\r\n"
            f"Via: SIP/2.0/UDP 127.0.0.1:{self.sip.getsockname()[1]};rport;branch=z9hG4bK{self.call_id}-{branch}\r\n"
            f"From: <{self.caller}>;tag={self.call_id}\r\nTo: {to or self.to}\r\nCall-ID: {self.call_id}\r\n"
            f"CSeq: {sequence} {method}\r\nContact: <{self.caller}>\r\nMax-Forwards: 70\r\n"
            f"{extra}{content_type}Content-Length: {len(body)}\r\n\r\n{body}"
        )
        self.sip.sendto(request.encode("ascii"), self.target)

    def response(self, method, sequence, status=200):
        deadline = time.monotonic() + self.response_timeout
        while time.monotonic() < deadline:
            self.sip.settimeout(max(0.01, deadline - time.monotonic()))
            reply = self.sip.recv(8192).decode("ascii")
            if (not reply.startswith("SIP/2.0 1")
                    and re.search(rf"(?im)^CSeq:\s*{sequence}\s+{method}\s*$", reply)):
                assert reply.startswith(f"SIP/2.0 {status} "), reply.splitlines()[0]
                return reply
        raise AssertionError(f"SIP {method} {sequence} did not receive {status}")

    def invite(self):
        payloads = f"{self.payload_type} 101" if self.dtmf_requested else str(self.payload_type)
        offer = [
            "v=0", "o=probe 1 1 IN IP4 127.0.0.1", "s=probe", "c=IN IP4 127.0.0.1", "t=0 0",
            f"m=audio {self.rtp.getsockname()[1]} RTP/AVP {payloads}",
            f"a=rtpmap:{self.payload_type} {self.codec}/8000", "a=ptime:20", "a=sendrecv",
        ]
        if self.dtmf_requested:
            offer.extend(["a=rtpmap:101 telephone-event/8000", "a=fmtp:101 0-15"])
        self.send("INVITE", 1, "invite", "\r\n".join(offer) + "\r\n")

    def connect(self):
        self.invite()
        accepted = self.response("INVITE", 1, self.answer_status)
        self.to = re.search(r"(?im)^To:\s*(.+?)\r?$", accepted).group(1)
        if self.answer_status != 200:
            self.send("ACK", 1, "invite")
            return
        contact = re.search(r"(?im)^Contact:\s*<([^>]+)>", accepted)
        if contact:
            self.uri = contact.group(1)
        media = re.search(r"(?m)^m=audio (\d+) RTP/AVP ([0-9 ]+)\r?$", accepted)
        assert media and str(self.payload_type) in media.group(2).split(), accepted
        self.remote_rtp = self.target[0], int(media.group(1))
        if self.dtmf_requested:
            dtmf = re.search(r"(?im)^a=rtpmap:(\d+) telephone-event/8000", accepted)
            assert dtmf, accepted
            self.dtmf_payload_type = int(dtmf.group(1))
        self.send("ACK", 1, "ack")
        self.sender = threading.Thread(target=self.transmit, name="probe-rtp")
        self.sender.start()

    def speak(self, frames=23):
        levels = (b"\x9f", b"\x1f") if self.codec == "PCMU" else (b"\xaa", b"\x2a")
        payload = (levels[0] * 8 + levels[1] * 8) * 10
        self.pending.extend((self.payload_type, payload, 0) for _ in range(frames))

    def dial_digits(self, digits):
        for digit in digits:
            code = "0123456789*#ABCD".index(digit)
            for index in range(8):
                flags = 10 | (0x80 if index >= 5 else 0)
                duration = min(index + 1, 6) * 160
                frame = struct.pack(">BBH", code, flags, duration)
                payload_type = self.dtmf_payload_type | (0x80 if index == 0 else 0)
                self.pending.append((payload_type, frame, index * 160))
            self.pending.extend((self.payload_type, self.silence, 0) for _ in range(8))

    def transmit(self):
        if not self.send_media:
            return
        packet_interval = 0.02
        deadline = time.monotonic()
        sequence = 0
        # A selector keeps the simulated telephone on its RTP clock even when thread waits coalesce.
        with selectors.DefaultSelector() as clock:
            while not self.stopped.is_set():
                try:
                    payload_type, payload, timestamp_offset = self.pending.popleft()
                except IndexError:
                    payload_type, payload, timestamp_offset = self.payload_type, self.silence, 0
                header = struct.pack(">BBHII", 0x80, payload_type, sequence & 0xffff,
                                     (sequence * 160 - timestamp_offset) & 0xffffffff, self.ssrc)
                self.rtp.sendto(header + payload, self.remote_rtp)
                if self.on_media_sent is not None and payload_type == self.payload_type:
                    self.on_media_sent(time.monotonic(), payload)
                sequence += 1
                # Use a fixed clock so an oversleep does not delay every later packet.
                deadline += packet_interval
                now = time.monotonic()
                if now - deadline > 5 * packet_interval:
                    deadline = now + packet_interval
                clock.select(max(0, deadline - now))

    def hear(self, duration, frequency=None, frames=None):
        """Collect non-silent tone estimates from G.711 RTP packets."""
        deadline = time.monotonic() + duration
        tones = []
        while time.monotonic() < deadline:
            try:
                self.rtp.settimeout(max(0.01, deadline - time.monotonic()))
                packet, source = self.rtp.recvfrom(2048)
            except socket.timeout:
                break
            if source != self.remote_rtp or len(packet) != 172 or packet[1] & 127 != self.payload_type:
                continue
            payload = packet[12:]
            estimated = tone_frequency(payload, self.codec)
            if estimated is None:
                continue
            tones.append(estimated)
            if frames is not None and sum(abs(tone - frequency) <= 100 for tone in tones) >= frames:
                break
        return tones

    def hang_up(self):
        if self.sender is None:
            return
        try:
            self.send("BYE", 2, "bye")
            self.response("BYE", 2)
        finally:
            self.stop_media()

    def accept_remote_hangup(self):
        self.sip.settimeout(6)
        while True:
            packet, source = self.sip.recvfrom(8192)
            message = packet.decode("ascii").splitlines()
            if message[0].startswith("BYE "):
                break
        headers = [row for row in message[1:] if row.split(":", 1)[0].lower()
                   in {"via", "to", "from", "call-id", "cseq"}]
        assert any(row.lower().startswith("call-id:") and row.split(":", 1)[1].strip() == self.call_id
                   for row in headers), message
        response = "\r\n".join(["SIP/2.0 200 OK", *headers, "Content-Length: 0", "", ""])
        self.sip.sendto(response.encode("ascii"), source)
        self.stop_media()

    def stop_media(self):
        self.stopped.set()
        self.sender.join()
        self.sender = None
