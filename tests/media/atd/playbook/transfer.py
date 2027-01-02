"""真实本机注册、拒接、桥接和媒体恢复。"""
import runpy
import time

from atd.fault_runtime import ROOT
from atd.playbook.fixture import sent
from phone import wait_until, sessions

fixture = runpy.run_path(str(ROOT / "tests/direct/endpoint.py"))
Endpoint, tone, assert_hears = (fixture[key] for key in ("Endpoint", "tone", "assert_hears"))


def transfer(lab):
    with lab.call("leave_queue") as phone:
        sent(phone, 500)
        phone.dial_digits("0")
        wait_until(lambda: not phone.pending, "没有发送按键")
        phone.dial_digits("*")
        sent(phone, 500)
    assert any(e["event"] == "seat_cancelled" for e in lab.report["events"]), lab.report["events"]
    for status, hz, outcome in (("486 Busy Here", 3200, "busy"), ("603 Decline", 2900, "rejected")):
        with Endpoint("7001", lab.seat_key, registrar=lab.target) as seat, lab.call(outcome) as phone:
            seat.register()
            sent(phone, 500)
            phone.dial_digits("0")
            seat.respond(seat.read("INVITE"), status)
            seat.read("ACK")
            sent(phone, hz)
            seat.register(0)
        assert any(e["event"] == "seat_" + outcome for e in lab.report["events"])
        assert not any(e["event"] == "bridged" for e in lab.report["events"])
    with Endpoint("7001", lab.seat_key, registrar=lab.target) as seat, lab.call("bridge_return") as phone:
        seat.register()
        sent(phone, 500)
        phone.dial_digits("1")
        sent(phone, 800)
        lab.speak(phone, "转人工")
        seat.pick_up()
        wait_until(lambda: len(sessions(lab.base)) == 2, "没有建立坐席通道")
        time.sleep(.18)
        count = len(lab.case.tts)
        tone(seat, 950, 44)
        tone(phone, 450, 44)
        assert_hears(phone, 950)
        assert_hears(seat, 450)
        assert len(lab.case.tts) == count, "人工服务期间 AI 仍在发声"
        seat.hang_up()
        seat.register(0)
        sent(phone, 800)
        phone.dial_digits("907042#")
        sent(phone, 1400)
    events = lab.report["events"]
    transitions = [e["event"] for e in events]
    assert transitions.index("seat_queued") < transitions.index("seat_bridged") < transitions.index("returned_to_ai")
    assert any(e["event"] == "returned_to_ai" and e["target"] == "collect" for e in events)
