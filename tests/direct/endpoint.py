"""共享 UDP 坐席夹具，注册和收发均限定在回环地址。"""
import audioop
import math
from pathlib import Path
import re
import runpy
import socket
import struct
import threading
import time
from uuid import uuid4

Phone = runpy.run_path(str(Path(__file__).resolve().parents[1]/'media/phone.py'))['Phone']
host = '127.0.0.1'


def field(msg, key):
    return re.search(rf'(?im)^{key}:\s*(.+?)\r?$', msg).group(1)


def tone(p, hz, count=30):
    frame = struct.pack('<160h', *(int(8100*math.sin(2*math.pi*hz*i/8000)) for i in range(160)))
    pcm = (audioop.lin2alaw if p.codec == 'PCMA' else audioop.lin2ulaw)(frame, 2)
    p.pending.extend((p.payload_type, pcm, 0) for _ in range(count))


def assert_hears(p, hz, silent=False, duration=.9):
    heard = p.hear(duration)
    n = sum(abs(value - hz) <= 70 for value in heard)
    assert (not heard if silent else n >= 8), (hz, silent, len(heard), heard[:12])
    return n


class Endpoint(Phone):
    def __init__(self, number, key=None, port=0, registrar=(host, 15978)):
        super().__init__(registrar, number, codec='PCMA')
        self.registrar = registrar
        self.number, self.key, self.port = number, key, port
        self.regid = uuid4().hex
        self.regseq = 0

    def connect(self):
        if self.port:
            self.sip.close()
            self.sip = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            self.sip.bind((host, self.port))
        self.port = self.sip.getsockname()[1]
        self.address = f'sip:{self.number}@{host}:{self.port}'

    def read(self, method, timeout=3):
        deadline = time.monotonic() + timeout
        while True:
            self.sip.settimeout(max(.01, deadline-time.monotonic()))
            data, sender = self.sip.recvfrom(16384)
            msg = data.decode()
            if msg.startswith(method+' ') and sender[0]==host:
                self.peer = sender
                return msg
            if time.monotonic() >= deadline:
                raise AssertionError(method + ' timeout')

    def register(self, ttl=60, status=200, wrong=False, other=False, seq=None):
        self.regseq += 1
        n = seq or self.regseq
        address = f'<sip:{self.number}@{host}>'
        key = 'incorrect' if wrong else self.key
        contact = self.address if not other else f'sip:{self.number}@{host}:12345'
        msg = [f'REGISTER sip:{host}:{self.registrar[1]} SIP/2.0',
               f'Via: SIP/2.0/UDP {host}:{self.port};rport;branch=z9hG4bK{uuid4().hex}',
               f'From: {address};tag=seat', f'To: {address}', f'Call-ID: {self.regid}', f'CSeq: {n} REGISTER',
               f'Contact: <{contact}>', f'Expires: {ttl}', f'X-Direct-Token: {key}',
               'Max-Forwards: 2', 'Content-Length: 0', '', '']
        self.sip.sendto('\r\n'.join(msg).encode(),self.registrar)
        resp = self.response('REGISTER',n,status)
        if status==200:
            assert field(resp,'Expires') == str(ttl)
            if ttl:assert self.address in field(resp,'Contact')

    def respond(self, request, status='200 OK', body=''):
        headers = [f'SIP/2.0 {status}']+[f'{key}: {field(request,key)}' for key in ('Via','Call-ID','CSeq','From')]
        to = field(request,'To')
        headers.extend(['To: '+to+('' if ';tag=' in to else ';tag=seat'), f'Contact: <{self.address}>'])
        if body: headers.append('Content-Type: application/sdp')
        msg = '\r\n'.join([*headers, f'Content-Length: {len(body)}','','',]) + body
        self.sip.sendto(msg.encode(),self.peer)

    def pick_up(self, verify_retry=False, invalid=False):
        self.offer = self.read('INVITE')
        self.call_id = field(self.offer,'Call-ID')
        assert self.offer.startswith(f'INVITE {self.address} ') and field(self.offer,'Content-Length')=='0'
        if verify_retry: assert self.read('INVITE')==self.offer
        self.respond(self.offer,'180 Ringing')
        addr='192.0.2.1' if invalid else host
        body='\r\n'.join(['v=0','o=- 1 1 IN IP4 127.0.0.1','s=-','c=IN IP4 '+addr,'t=0 0',
            f'm=audio {self.rtp.getsockname()[1]} RTP/AVP 8','a=rtpmap:8 PCMA/8000','a=ptime:20','a=sendrecv',''])
        self.respond(self.offer,body=body)
        ack = self.read('ACK')
        if invalid:
            assert 'm=audio 0 ' in ack
            self.respond(self.read('BYE'))
            return
        if verify_retry:
            self.respond(self.offer,body=body)
            assert self.read('ACK')==ack
        self.remote_rtp = host,int(re.search(r'(?m)^m=audio (\d+) RTP/AVP 8',ack).group(1))
        self.stopped.clear()
        self.pending.clear()
        self.sender = threading.Thread(target=self.transmit,name='seat-rtp')
        self.sender.start()

    def hang_up(self):
        if self.sender is None:return
        try:
            self.target=self.peer
            self.uri=field(self.offer,'Contact').strip('<>')
            req=[f'BYE {self.uri} SIP/2.0', f'Via: SIP/2.0/UDP {host}:{self.port};branch=z9hG4bK{uuid4().hex}',
                 'From: '+field(self.offer,'To')+';tag=seat','To: '+field(self.offer,'From'),
                 f'Call-ID: {self.call_id}', 'CSeq: 2 BYE', 'Content-Length: 0','','']
            self.sip.sendto('\r\n'.join(req).encode(),self.peer)
            self.response('BYE',2)
        finally:
            self.stop_media()
            self.target=self.registrar
