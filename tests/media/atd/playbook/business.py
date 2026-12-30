"""验证业务失败、乱序、挂断、半句与确认时真正下发的内容。"""
import time

from atd.playbook.fixture import hear, sent
from phone import wait_until


def orders(lab):
    for suffix, hz, outcome in (("000011", 1700, "missing"), ("503503", 2000, "unavailable"),
                                  ("222222", 2000, "unavailable"), ("403403", 2900, "unauthorized"),
                                  ("888888", 2300, "ambiguous")):
        with lab.call("order_" + suffix) as p:
            sent(p, 500)
            p.dial_digits("1" + suffix + "#")
            sent(p, hz, 9)
        assert any(e["event"] == outcome for e in lab.report["events"])
        if suffix == "222222":
            assert any(e["detail"] == "timeout" for e in lab.report["events"])


def late(lab):
    server = lab.business
    server.release.clear()
    server.slow.clear()
    with lab.call("correct_slow_order") as p:
        sent(p, 500)
        p.dial_digits("1")
        sent(p, 800)
        p.dial_digits("111111#")
        assert server.slow.wait(4)
        before = time.monotonic()
        lab.speak(p, "不对，查另一个")
        hear(p, 800, 2.7)
        assert time.monotonic() - before < 2.7
        assert sum("测试订单号" in text for text in lab.case.tts) == 2
        server.release.set()
        p.hear(.45)
        p.dial_digits("000001#")
        sent(p, 1700)
        assert not any("已经发货" in text for text in lab.case.tts)
    assert any(e["event"] == "late_result" for e in lab.report["events"])
    server.release.clear()
    server.slow.clear()
    with lab.call("hangup_in_flight") as p:
        sent(p, 500)
        p.dial_digits("1")
        sent(p, 800)
        p.dial_digits("111111#")
        assert server.slow.wait(4)
        before = time.monotonic()
    assert time.monotonic() - before < 1.8, "挂机不应等业务返回"
    server.release.set()
    assert not any(e["event"] == "shipped" for e in lab.report["events"])


def booking(lab):
    before = len(lab.business.bookings)
    with lab.call("partial") as p:
        sent(p, 500)
        p.dial_digits("2")
        sent(p, 1100)
        lab.speak(p, "周三下午三点两个人")
        hear(p, 1400)
        assert lab.case.partial.wait(3)
        p.dial_digits("*")
        wait_until(lambda: not p.pending, "未发出返回键")
        lab.case.release.set()
        sent(p, 3200)
    assert not any(e["event"] == "delivered" and e["detail"] == "confirmation" for e in lab.report["events"])
    assert any(e["event"] == "prompt_revoked" for e in lab.report["events"])
    assert len(lab.business.bookings) == before
    with lab.call("edit_and_confirm") as p:
        sent(p, 500)
        p.dial_digits("2")
        sent(p, 1100)
        for utterance in ("周三下午三点两个人", "改到周五", "改成四个人", "撤回刚才的人数修改"):
            lab.speak(p, utterance)
            sent(p, 2000)
        assert len(lab.business.bookings) == before
        lab.speak(p, "确认提交")
        sent(p, 1700)
    assert len(lab.business.bookings) == before + 1
    ticket, facts = lab.business.bookings[-1]
    assert facts == {"day": "周五", "time": "下午三点", "party": "两个人"}, facts
    entry = lab.console.api("report", {"id": lab.report["id"]})
    assert len(entry["receipts"]) == 1
    assert entry["receipts"][0]["outcome"] == "accepted" and entry["receipts"][0]["eventId"] == ticket
    assert not any(value in str(entry) for value in facts.values())


def late_booking(lab):
    before = len(lab.business.bookings)
    lab.business.late_booking = True
    try:
        with lab.call("late_write_receipt") as p:
            sent(p, 500)
            p.dial_digits("2")
            sent(p, 1100)
            lab.speak(p, "周三下午三点两个人")
            sent(p, 2000)
            lab.speak(p, "确认提交")
            sent(p, 2600, 9)
            p.hear(1.2)
            assert not any("模拟预约的成功" in sentence for sentence in lab.case.tts)
        entry = lab.console.api("report", {"id": lab.report["id"]})
        assert len(lab.business.bookings) == before + 1
        assert entry["receipts"][0]["outcome"] == "accepted"
        outcomes = [e["detail"] for e in lab.report["events"] if e["event"] == "transaction"]
        assert outcomes == ["unknown", "accepted"], outcomes
        assert any(e["event"] == "late_result" for e in lab.report["events"])
    finally:
        lab.business.late_booking = False
