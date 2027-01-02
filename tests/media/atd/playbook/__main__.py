"""在 tests/media 运行 python3.12 -B -m atd.playbook。只使用独立空库、模拟语音与业务服务。"""
import argparse
from contextlib import ExitStack
from pathlib import Path
from urllib.request import urlopen

from atd.fault_runtime import ROOT
from atd.playbook.fixture import Lab, hear, sent
from atd.playbook.transfer import transfer
from atd.playbook.business import orders, late, booking, late_booking
from atd.playbook.catalog import publication, silence
from atd.playbook.operations import controls, directory, cancel_race
from phone import wait_until


def keypad(lab):
    for codec in ("PCMA", "PCMU"):
        before = len(lab.business.orders)
        with lab.call("keypad", codec) as p:
            sent(p, 500)
            p.dial_digits("1")
            sent(p, 800)
            p.dial_digits("12#")
            sent(p, 1100)
            p.dial_digits("907042#")
            hear(p, 1400)
            sent(p, 500)
        assert lab.business.orders[before:] == ["907042"]
        events = lab.report["events"]
        assert [e["target"] for e in events if e["event"] == "key_1"] == ["collect"]
        assert sum(e["event"] == "retry" for e in events) == 1
        assert sum(e["event"] == "delivered" and e["scene"] == "collect" for e in events) == 2
        assert "907042" not in str(lab.report)
    first = lab.business.summaries[0]
    wait_until(lambda: lab.business.summaries.count(first) == 2, "摘要没有用原编号重投", 6)


def spoken(lab):
    with lab.call("spoken", "PCMU") as p:
        sent(p, 500)
        p.hear(.5)
        lab.speak(p, "查订单")
        sent(p, 800)
        p.hear(.2)
        lab.speak(p, "九零七零四二")
        hear(p, 1400)
        sent(p, 500)
    assert any(e["event"] == "intent_query_order" and e["target"] == "collect" for e in lab.report["events"])
    assert sum(e["event"] == "requested" for e in lab.report["events"]) == 1


def no_seat(lab):
    with lab.call("no_seat") as p:
        sent(p, 500)
        p.dial_digits("0")
        hear(p, 2600)
        sent(p, 500)
    assert any(e["event"] == "seat_unavailable" for e in lab.report["events"])


CASES = {"publication": publication, "silence": silence, "keypad": keypad, "spoken": spoken, "no_seat": no_seat, "transfer": transfer,
         "orders": orders, "late": late, "booking": booking, "late_booking": late_booking, "controls": controls,
         "directory": directory, "cancel_race": cancel_race}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=ROOT/"target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar")
    parser.add_argument("--cases", choices=list(CASES), nargs="+", default=list(CASES))
    args = parser.parse_args()
    assert __debug__ and args.jar.is_file()
    for direct in (False, True):
        selected = [name for name in args.cases if (name in {"transfer", "cancel_race"}) == direct]
        if not selected:
            continue
        with ExitStack() as stack:
            lab = Lab(stack, args.jar, direct)
            for path in ("/healthz", "/actuator/health", "/actuator/prometheus"):
                with urlopen(lab.base + path, timeout=3) as response:
                    assert response.status == 200 and response.read()
            for case in selected:
                CASES[case](lab)


if __name__ == "__main__":
    main()
