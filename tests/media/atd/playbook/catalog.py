"""通过真实管理入口改变隔离目录，并在更新前后重新拨号。"""
from atd.playbook.fixture import sent, hear
from phone import Phone, wait_until, sessions


def publication(lab):
    api = lab.console.api
    start = lab.console.workspace()
    draft = next(d for d in start["drafts"] if d["id"] == "service")
    original = draft["source"]
    revision = start["revision"]
    assert start["numbers"] == ["9988"] and start["bindings"] == {"9988": "service@1"}
    api("draft", {"revision": revision, "source": original}, 403, {"Origin": "http://localhost:9999"})
    api("draft", {"revision": revision, "source": original}, 403, {"X-Voice-Playbook": "expired"})
    api("publish", {"number": "9989", "revision": revision, "id": "service"}, 422)
    api("draft", {"revision": revision, "source": original.replace("key_1: collect", "key_1: nowhere")}, 422)
    plan = api("validate", {"source": original})
    assert api("validate", {"form": plan["form"]})["id"] == "service"
    view = api("simulate", {"source": original, "steps": [{"type": "key", "value": "1907042#"}]})
    assert view["scene"] == "lookup" and len(view["waiting"]) == 1 and not lab.business.orders
    with lab.call("pinned_v1") as phone:
        sent(phone, 500)
        new = original.replace("请说出测试订单号后六位", "双版本，请输入六位")
        saved = api("draft", {"revision": revision, "source": new})
        api("draft", {"revision": revision, "source": original}, 409)
        published = api("publish", {"number": "9988", "revision": saved["revision"], "id": "service"})
        assert published["bindings"]["9988"] == "service@2"
        phone.dial_digits("1")
        sent(phone, 800)
    assert lab.report["version"] == 1
    with lab.call("pinned_v2") as phone:
        sent(phone, 500)
        restored = api("restore", {"revision": published["revision"], "number": "9988", "id": "service", "version": 1})
        phone.dial_digits("1")
        sent(phone, 1100)
    assert lab.report["version"] == 2
    with lab.call("restored_v1") as phone:
        sent(phone, 500)
        phone.dial_digits("1")
        sent(phone, 800)
    assert lab.report["version"] == 1
    disabled = api("disable", {"number": "9988", "revision": restored["revision"]})
    with Phone(lab.target, "9988", answer_status=503):
        pass
    wait_until(lambda: not sessions(lab.base), "停用后席位未释放")
    api("restore", {"revision": disabled["revision"], "number": "9988", "id": "service", "version": 1})
    assert lab.console.workspace()["bindings"]["9988"] == "service@1"


def silence(lab):
    api = lab.console.api
    draft = """id: timeout
name: 超时测试
initial: input
scenes:
  input:
    say: 请说出测试订单号后六位。
    field: order_suffix
    accept: [keypad]
    pattern: "^[0-9]{6}$"
    keypad_finish: "#"
    total_timeout_ms: 1200
    inter_digit_timeout_ms: 500
    retries: 0
    on:
      valid: finish
      exhausted: finish
      cancelled: finish
  finish:
    say: 没有收到有效输入，再见。
    action: end_call
"""
    saved = api("draft", {"revision": lab.console.workspace()["revision"], "source": draft})
    live = api("publish", {"number": "9988", "revision": saved["revision"], "id": "timeout"})
    for mode in ("no_media", "inter_digit"):
        with lab.call(mode, media=mode != "no_media") as phone:
            hear(phone, 800)
            if mode == "inter_digit":
                phone.dial_digits("0")
            hear(phone, 2300)
            phone.accept_remote_hangup()
        assert any(e["event"] == "timeout" and e["detail"] == ("total" if mode == "no_media" else "inter_digit")
                   for e in lab.report["events"])
    api("restore", {"revision": live["revision"], "number": "9988", "id": "service", "version": 1})
