"""仅用本机 UDP 分机检验直连控制。复用网关原有的发包时钟、模拟来电与媒体接收器。"""
from contextlib import ExitStack
import json
from pathlib import Path
import runpy
import time
from urllib.error import HTTPError
from urllib.request import build_opener, ProxyHandler, Request

kit = runpy.run_path(str(Path(__file__).resolve().parents[1]/'media/phone.py'))
Phone, wait = kit['Phone'], kit['wait_until']
host, base = '127.0.0.1', 'http://127.0.0.1:18278'
target = host, 15978
client = build_opener(ProxyHandler({}))


def sessions():
    return kit['sessions'](base)


seat_fixture = runpy.run_path(str(Path(__file__).with_name("endpoint.py")))
Endpoint, tone, assert_hears = (seat_fixture[name] for name in ("Endpoint", "tone", "assert_hears"))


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
