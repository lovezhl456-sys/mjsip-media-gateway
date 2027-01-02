"""隔离的操作台命令与实际电话媒体。输入和业务均为合成夹具。"""
import time
from uuid import uuid4

from atd.playbook.fixture import Console, sent, hear
from phone import wait_until


def command(desk, action, **options):
    line = desk.workspace()["lines"][0]
    c = line["controls"]
    return dict(commandId=str(uuid4()), action=action, expiresAt=int(time.time()*1000)+10000,
                target=dict(callId=line["callId"], leg=line["leg"], expectedRevision=c["revision"],
                            generation=c["generation"]), **options)


def controls(lab):
    desk = Console(lab.base, "operations")
    with lab.call("operator") as caller:
        sent(caller, 500)
        body = command(desk, "play", clip="test", direction="output", mode="replace")
        desk.api("command", body, 403, {"X-Voice-Operation": "expired"})
        desk.api("command", body, 403, {"Origin": "http://127.0.0.1:9999"})
        desk.api("command", dict(body, expiresAt=1, commandId=str(uuid4())), 409)
        reply = desk.api("command", body)
        assert reply == desk.api("command", body)
        desk.api("command", dict(body, clip="unknown"), 409)
        hear(caller, 425)
        desk.api("command", command(desk, "play", clip="test", direction="output", mode="enqueue"))
        assert desk.workspace()["lines"][0]["controls"]["waiting"] == 1
        pause = command(desk, "pausePlayback", playId=reply["ref"])
        desk.api("command", pause)
        caller.hear(.16)
        assert not caller.hear(.35), "暂停后仍在送音"
        desk.api("command", command(desk, "resumePlayback", playId=reply["ref"]))
        hear(caller, 425)
        desk.api("command", command(desk, "stop", playId=reply["ref"]))
        sent(caller, 500)
        desk.api("command", dict(pause, commandId=str(uuid4())), 409)
        desk.api("command", command(desk, "hold"))
        caller.dial_digits("1")
        caller.hear(.7)
        desk.api("command", command(desk, "resumeCall"))
        sent(caller, 500)
        caller.dial_digits("1")
        sent(caller, 800)
    trace = desk.api("trace?id=" + body["target"]["callId"])
    log = [e["state"] for e in trace["events"] if e["kind"] == "play"]
    assert log == ["queued", "first_tx", "queued", "paused", "continued", "stopped", "revoked"], log


def directory(lab):
    api = lab.console.api
    original = lab.console.workspace()
    source = """id: directory
initial: select
scenes:
  select:
    field: extension
    say: 这里是测试分机，请输入四位。
    accept: [keypad]
    pattern: ^[0-9]{4}$
    keypad_finish: full
    total_timeout_ms: 6000
    inter_digit_timeout_ms: 1500
    retry_say: 没有查到分机，请重试。
    retries: 1
    on:
      match_0066: desk
      cancelled: front
      exhausted: front
  desk:
    say: 请说预约，或按零返回。
    on:
      key_0: select
  front:
    say: 没有收到有效分机。
    after_sent: select
"""
    saved = api("draft", {"revision": original["revision"], "source": source})
    active = api("publish", {"number": "9988", "revision": saved["revision"], "id": "directory"})
    with lab.call("extension") as caller:
        sent(caller, 500)
        caller.dial_digits("1234")
        sent(caller, 1700)
        caller.dial_digits("0066")
        sent(caller, 1100)
        caller.dial_digits("0")
        sent(caller, 500)
        caller.dial_digits("*")
        hear(caller, 2300)
    assert "0066" not in str(lab.report["events"])
    api("restore", {"revision": active["revision"], "number": "9988", "id": "service", "version": 1})


def cancel_race(lab):
    import runpy
    from atd.fault_runtime import ROOT
    endpoint = runpy.run_path(str(ROOT / "tests/direct/endpoint.py"))["Endpoint"]
    desk = Console(lab.base, "operations")
    with endpoint("7001", lab.seat_key, registrar=lab.target) as seat, lab.call("cancel_race") as caller:
        seat.register()
        sent(caller, 500)
        body = command(desk, "requestTransfer")
        attempt = desk.api("command", body)["ref"]
        invite = seat.read("INVITE")
        seat.respond(invite, "180 Ringing")
        time.sleep(.14)
        desk.api("command", command(desk, "cancelTransfer", attemptId=str(uuid4())), 409)
        desk.api("command", command(desk, "cancelTransfer", attemptId=attempt))
        seat.respond(seat.read("CANCEL"))
        seat.respond(invite)
        assert "m=audio 0 " in seat.read("ACK")
        seat.respond(seat.read("BYE"))
        wait_until(lambda: not desk.workspace()["lines"][0]["attemptId"], "坐席未释放")
        sent(caller, 500)
        seat.register(0)
    rows = desk.api("trace?id=" + body["target"]["callId"])["events"]
    signals = [(e["state"], e["fields"]["code"]) for e in rows if e["kind"] == "sip" and e["leg"] == "B1"]
    assert ("CANCEL", 200) in signals and ("INVITE", 200) in signals and ("BYE", 200) in signals
    assert not any(e["state"] == "bridged" for e in rows)
    assert any(e["state"] == "cancelled" and e["ref"] == attempt for e in rows)
