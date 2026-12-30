"""在隔离端口验证 Java ATD 线路的实际 SIP、PCMA/PCMU 以及插话取消。全程使用本地模型替身。"""
import argparse
from pathlib import Path
import time
from urllib.request import Request, urlopen
from phone import Phone, sessions, wait_until
from atd.fixture import COUNTS, DROP, REJECT, first_reply_fault, gateway


def boundary(target, http):
    """隔离一席用满、新来电被拒绝、外部打断、失联后再次接通。"""
    def idle():
        wait_until(lambda: not sessions(http) and not COUNTS["active"], "call did not drain", 5)

    lag=[0]
    def jitter(now, payload):
        lag[0]+=1
        if lag[0] in (28, 61):
            time.sleep(.045)

    with Phone(target,"9989",dtmf=True,on_media_sent=jitter) as first:
        key=next(iter(sessions(http)))
        REJECT.set()
        try:
            with Phone(target,"9989",answer_status=503):
                pass
        finally:
            REJECT.clear()
        wait_until(lambda:list(sessions(http))==[key], "busy reject affected first call")
        first.dial_digits("11#")
        time.sleep(.9)
        first.speak()
        assert len(first.hear(6,700,4))>=4
        initial=sessions(http)[key]["generation"]
        with urlopen(Request(f"{http}/v1/sessions/{key}/interrupt",method="POST"),timeout=2) as response:
            assert response.status in (200,202,204)
        wait_until(lambda:sessions(http)[key]["generation"]==initial+1,"external interrupt")
        assert not any(freq>2000 for freq in first.hear(.35)), "old TTS crossed interrupt"
        first.speak()
        assert sum(abs(x-1600)<120 for x in first.hear(6,1600,5))>=5
    idle()
    with Phone(target,"9989") as second:
        DROP.set()
        try:
            second.accept_remote_hangup()
        finally:
            DROP.clear()
    idle()
    with Phone(target,"9989") as retry:
        retry.speak()
        assert sum(abs(x-700)<120 for x in retry.hear(6,700,4))>=4
    idle()
    print("PASS busy reject, jitter, external interrupt, disconnect and next call")


def recovery(target,http,codec,fault):
    """用户和会话不变。空答不进入助手历史，过期合成、旧结束与失败消息不干扰新轮。"""
    with first_reply_fault(fault):
        count=COUNTS["fault"]
        starts=COUNTS["playing_True"]
        resumed=COUNTS["resumed"]
        with Phone(target,"9989",codec=codec) as phone:
            key=next(iter(sessions(http)))
            phone.speak(22)
            wait_until(lambda:COUNTS["fault"]>count,"missing "+fault,6)
            assert not phone.hear(19.5 if fault=="timeout" else .55),fault+" leaked audio"
            assert list(sessions(http))==[key],fault+" disconnected"
            assert COUNTS["playing_True"]==starts,fault+" reported false playback"
            phone.speak(22)
            heard=phone.hear(6,1600,8)
            assert len(heard)>=8 and all(abs(x-1600)<120 for x in heard),(fault,heard)
            assert COUNTS["resumed"]==resumed+1
            assert list(sessions(http))==[key]
        wait_until(lambda:not sessions(http) and not COUNTS["active"],"recovery leaked")
    print("PASS",codec,fault,"same call, same history, next answer heard, stale reply ignored")


def check(jar=None):
    with gateway(jar=jar) as (target,http):
        for codec in ("PCMU","PCMA"):
            with Phone(target,"9989",codec=codec) as phone:
                time.sleep(.5)
                phone.speak(22)
                first=phone.hear(6,700,5)
                assert len(first)>=5 and all(abs(x-700)<120 for x in first),(first,COUNTS)
                phone.speak(20)
                rest=phone.hear(6,1600,8)
                assert sum(abs(x-1600)<120 for x in rest)>=8 and max(rest)<2000,(rest,COUNTS)
                assert sum(abs(x-700)<120 for x in rest)<23,rest
            wait_until(lambda:not sessions(http) and not COUNTS["active"],"SIP or WS leaked")
            print(codec,"first, interrupt, replacement and hangup OK")
        assert COUNTS["speech.reply.cancel"]==2 and COUNTS["speech.reply.commit"]>=2,COUNTS
        for fault in ("empty","stop","no_status","blank","failed","zero","silence"):
            for codec in ("PCMU","PCMA"):
                recovery(target,http,codec,fault)
        # 走生产的 18 秒无进展时限，验证没有任何回答消息时也能原通重问。
        recovery(target,http,"PCMU","timeout")
        boundary(target,http)
        print(dict(COUNTS))


if __name__=="__main__":
    options=argparse.ArgumentParser(description=__doc__)
    options.add_argument("--jar",type=Path,help="使用指定的直连候选包，默认使用普通 Maven 构建产物")
    check(options.parse_args().jar)
