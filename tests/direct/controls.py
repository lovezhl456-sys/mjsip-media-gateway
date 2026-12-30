"""仅用本机 UDP 分机检验直连控制。复用网关原有的发包时钟、模拟来电与媒体接收器。"""
import audioop
from contextlib import ExitStack
import json
import math
from pathlib import Path
import re
import runpy
import socket
import struct
import threading
import time
from urllib.error import HTTPError
from urllib.request import build_opener, ProxyHandler, Request
from uuid import uuid4

kit = runpy.run_path(str(Path(__file__).resolve().parents[1]/'media/phone.py'))
Phone, wait = kit['Phone'], kit['wait_until']
host, base = '127.0.0.1', 'http://127.0.0.1:18278'
target = host, 15978
client = build_opener(ProxyHandler({}))


def sessions():
    return kit['sessions'](base)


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
    def __init__(self, number, key=None, port=0):
        super().__init__(target, number, codec='PCMA')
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
        msg = [f'REGISTER sip:{host}:15978 SIP/2.0',
               f'Via: SIP/2.0/UDP {host}:{self.port};rport;branch=z9hG4bK{uuid4().hex}',
               f'From: {address};tag=seat', f'To: {address}', f'Call-ID: {self.regid}', f'CSeq: {n} REGISTER',
               f'Contact: <{contact}>', f'Expires: {ttl}', f'X-Direct-Token: {key}',
               'Max-Forwards: 2', 'Content-Length: 0', '', '']
        self.sip.sendto('\r\n'.join(msg).encode(),target)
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
            self.target=target


def exercise(case, work, env, browser):
    def api(path, body=None, method='POST', status=200, unauthorized=False):
        auth='invalid' if unauthorized else env['GATEWAY_DIRECT_CONTROL_TOKEN']
        req=Request(base+'/v1/direct/'+path,data=None if body is None else json.dumps(body).encode(),
                    method=method,headers={'Content-Type':'application/json','Authorization':'Bearer '+auth})
        try:
            with client.open(req,timeout=3) as resp:
                result=json.load(resp)
                assert resp.status==status,(resp.status,status)
                return result
        except HTTPError as err:
            assert err.code==status,(path,err.code,status,err.read()[:300])
    def state(job, expected, timeout=4):
        def check():
            current=api('calls/'+job['id'],method='GET')
            if expected!='ended':assert current['state']!='ended',current
            return current if current['state']==expected else False
        return wait(check,expected,timeout)
    def cancel(job):
        api('calls/'+job['id'],method='DELETE')
    def session(call):
        return next(s['id'] for s in sessions().values() if s['call_id']==call.call_id)
    checks={}
    def mark(name, result=True):
        print(name,result,flush=True)
        checks[name]=result
        (work/'checks.json').write_text(json.dumps(checks,ensure_ascii=False,indent=2))
    seatkey=env['GATEWAY_DIRECT_AGENT_KEY_7001']
    dial={'target':'7001','route':'9901'}
    if case=='control':
        api('calls',dial,status=403,unauthorized=True)
        api('calls',{'target':'55555555','route':'9901'},status=404)
        api('calls',{'target':'7001','route':'9902'},status=404)
        with Phone(target,'8800',answer_status=403),Phone(target,'9902',answer_status=403):pass
        mark('unauthorized_and_unknown_blocked')
        with Endpoint('7001',seatkey) as seat:
            seat.register(wrong=True,status=403)
            seat.register(other=True,status=400)
            seat.register()
            seat.register(seq=2,status=500)
            seat.register()
            mark('registration_renewal_and_replay')
            job=api('calls',dial)
            seat.pick_up(verify_retry=True)
            state(job,'connected')
            tone(seat,600)
            mark('dial_pcma_echo_and_retransmit',assert_hears(seat,600))
            second=api('calls',dial)
            time.sleep(.2)
            state(second,'queued')
            seat.hang_up()
            assert state(job,'ended')['reason']=='peer_hangup'
            seat.pick_up()
            state(second,'connected')
            cancel(second)
            seat.accept_remote_hangup()
            state(second,'ended')
            mark('busy_queue_next_and_local_bye')
            seat.register(ttl=0)
            pending=api('calls',dial)
            time.sleep(.2)
            state(pending,'queued')
            cancel(pending)
            state(pending,'ended')
            mark('deregister_and_cancel')
            seat.register(ttl=1)
            time.sleep(1.1)
            expired=api('calls',dial)
            time.sleep(.15)
            state(expired,'queued')
            seat.register()
            seat.pick_up(invalid=True)
            assert state(expired,'ended')['reason']=='invalid_media_address'
            mark('expiry_renewal_and_nonlocal_sdp_rejected')
        with Endpoint('8800',port=15979) as trunk:
            job=api('calls',dict(dial,target='8800'))
            trunk.pick_up()
            state(job,'connected')
            tone(trunk,825)
            mark('static_trunk',assert_hears(trunk,825))
            trunk.hang_up()
            state(job,'ended')
            # 新建反方向对话，不能沿用上通出局 BYE 的远端 Contact。
            Phone.__init__(trunk, target, '8800', codec='PCMA')
            trunk.caller=trunk.address
            Phone.connect(trunk)
            tone(trunk,650)
            mark('incoming_trunk',assert_hears(trunk,650))
            Phone.hang_up(trunk)
    elif case=='handoff':
        with Endpoint('7001',seatkey) as seat:
            seat.register()
            proc=browser('handoff','9989','handoff',True)
            sid='probe-'+'1'*32
            wait(lambda:sid in sessions(),'ATD call missing',12)
            time.sleep(1.15)
            j=api('sessions/'+sid+'/transfer',dial)
            seat.pick_up()
            state(j,'bridged')
            tone(seat,950,40)
            mark('seat_heard_browser_450hz',assert_hears(seat,450,duration=1.15))
            seat.hang_up()
            state(j,'ended')
            g=sessions()[sid]['generation']
            assert g>=3
            mark('resumed_generation',g)
            if env.get("FAIL_FIRST_SYNTH")=="1":
                wait(lambda:' synthesis_failed ' in (work/'18278.log').read_text(),'missing synthesis failure',26)
                assert sessions()[sid]['generation']==g
                mark('synthesis_failure_kept_original_call',True)
            else:
                wait(lambda:sid in sessions() and sessions()[sid]['generation']>g,'ATD did not interrupt',30)
                mark('barge_in_generation',sessions()[sid]['generation'])
            assert proc.wait(45)==0
    elif case=='timeouts':
        with Endpoint('7001',seatkey) as seat,Phone(target,'9901') as caller:
            path='sessions/'+session(caller)+'/'
            j=api(path+'transfer',dial)
            assert state(j,'ended',18)['reason']=='queue_timeout'
            tone(caller,425)
            mark('queue_timeout_restored',assert_hears(caller,425))
            seat.register()
            j=api(path+'transfer',dial)
            state(j,'dialing')
            assert state(j,'ended',8)['reason']=='no_response'
            tone(caller,425)
            mark('no_answer_restored',assert_hears(caller,425))
            queued=[api('calls',dict(dial,target='7002')) for _ in range(32)]
            api('calls',dict(dial,target='7002'),status=429)
            for task in queued:cancel(task)
            for task in queued:state(task,'ended')
            mark('queue_overflow_rejected',429)
    elif case=='bridge':
        with Endpoint('7001',seatkey) as seat,Phone(target,'9901') as caller:
            seat.register()
            path='sessions/'+session(caller)+'/'
            tone(caller,425)
            mark('source_echo',assert_hears(caller,425))
            hold=api(path+'hold')
            assert api(path+'hold')==hold
            tone(caller,425)
            mark('hold_silent',assert_hears(caller,425,True))
            assert api(path+'resume')['generation']==hold['generation']+1
            tone(caller,425)
            mark('resume_echo',assert_hears(caller,425))
            j=api(path+'transfer',dial)
            api(path+'transfer',dial,status=409)
            seat.pick_up()
            state(j,'bridged')
            tone(caller,475)
            tone(seat,975)
            a=caller.hear(.95)
            b=seat.hear(.3)
            assert min(len(a),len(b))>=10 and all(abs(x-975)<80 for x in a) and all(abs(x-475)<80 for x in b),(a,b)
            mark('bidirectional_pcmu_pcma',{'caller_heard_hz':round(sum(a)/len(a)),'seat_heard_hz':round(sum(b)/len(b))})
            seat.hang_up()
            state(j,'ended')
            tone(caller,425)
            mark('peer_hangup_restored',assert_hears(caller,425))
            j=api(path+'transfer',dial)
            invite=seat.read('INVITE')
            seat.respond(invite,'486 Busy Here')
            seat.read('ACK')
            assert state(j,'ended')['reason']=='sip_486'
            tone(caller,425)
            mark('reject_restored',assert_hears(caller,425))
            j=api(path+'transfer',dial)
            invite=seat.read('INVITE')
            seat.respond(invite,'180 Ringing')
            cancel(j)
            seat.respond(seat.read('CANCEL'))
            seat.respond(invite,'487 Request Terminated')
            seat.read('ACK')
            state(j,'ended')
            tone(caller,425)
            mark('cancel_restored',assert_hears(caller,425))
            j=api(path+'transfer',dial)
            seat.pick_up()
            state(j,'bridged')
            caller.hang_up()
            seat.accept_remote_hangup()
            state(j,'ended')
            mark('origin_hangup_closes_both')
    else:
        raise AssertionError(case)
    wait(lambda:not sessions(),'remaining sessions')
