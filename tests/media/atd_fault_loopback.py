"""在全新回环库验证 Java ATD 空答恢复、持久故障提示、SIP BYE 和下一通复用。

指定 MYSQL_HOME 和 JDK 21。python3.12 -B tests/media/atd_fault_loopback.py --jar <网关制品>
只用模型替身。G.711 频率标记证明提示走过 RTP，不能代替真实语音的可懂度评测。
"""
import argparse
from contextlib import contextmanager, ExitStack, nullcontext
import json
from pathlib import Path
import time
from urllib.request import Request, urlopen

from atd.fault_runtime import ROOT, database, gateway
from atd.fault_services import Services, QUESTIONS
from phone import Phone, sessions, wait_until


RECOVERY = ("empty", "stop", "no_status", "blank", "failed", "zero", "silence", "odd_pcm", "501", "503", "timeout")
TERMINAL = dict.fromkeys(("401", "notice_failure", "notice_timeout"), "atd_model_auth")
REPEATED = ("repeated_503", "repeated_timeout", "repeated_silence", "503_then_silence", "timeout_then_silence")
TERMINAL.update(dict.fromkeys(REPEATED, "atd_model_unavailable"))
TERMINAL.update(stale="atd_stale_profile", exhausted="atd_budget",
                disabled="atd_disabled", db_down="atd_database", settlement="atd_settlement")
ADMISSION = {"no_balance": "atd_budget", "inactive": "atd_disabled", "offline": "atd_database",
             "legacy_tick": "atd_rejected", "wrong_detector": "atd_rejected", "wrong_pcm": "atd_inference"}
CASES = (*RECOVERY, *TERMINAL, *ADMISSION, "interrupt", "reset_on_audio", "busy", "healthy")


@contextmanager
def inject(db, mode):
    """只在本脚本刚初始化的库内注入。模型绑定回到固定的测试版本，不清空账本。"""
    commands = {
        "stale": "profile_version=3", "no_balance": "budget_usd=allocated_usd",
        # 可容纳 1 个输入 token 加最大输出，但容纳不下实际请求。建呼后改费率会被正确判为配置过期。
        "exhausted": "budget_usd=allocated_usd+0.00025",
        "inactive": "enabled=0", "disabled": "enabled=0"}
    if mode in commands:
        db.sql(f"UPDATE atd_model_profile SET {commands[mode]} WHERE profile_name='atd'")
    elif mode in ("offline", "db_down"):
        db.manage("stop")
    elif mode == "settlement":
        db.sql("""CREATE TRIGGER reject_settlement BEFORE UPDATE ON atd_model_request
                  FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='simulated'""")
    try:
        yield
    finally:
        if mode in commands:
            db.sql("UPDATE atd_model_profile SET enabled=1,profile_version=2,budget_usd=10 WHERE profile_name='atd'")
        elif mode in ("offline", "db_down"):
            db.manage("start")
        elif mode == "settlement":
            db.sql("DROP TRIGGER reject_settlement")


class Probe:
    def __init__(self, log):
        self.log = log
        self.offset = log.stat().st_size

    def read(self):
        with self.log.open("rb") as stream:
            stream.seek(self.offset)
            rows = (line.decode(errors="ignore").split() for line in stream)
            return [(row[3], int(row[4]), int(row[2])) for row in rows if len(row) == 7 and row[0] == "ATD_PROBE"]

    def seen(self, name, owner=None):
        return any(event == name and (owner is None or owner == key) for event, key, _ in self.read())

    def wait(self, name, turn=None, timeout=6):
        wait_until(lambda: self.seen(name, turn), "缺少事件 " + name, timeout)


def signal(phone, hz, frames=8):
    heard = phone.hear(7, hz, frames)
    assert len(heard) >= frames and all(abs(value-hz) <= 100 for value in heard), ("RTP 内容不匹配", heard[:20])
    return len(heard)


def recover(phone, address, case, probe):
    key, = sessions(address)
    phone.speak(22)
    mark = "synthesis_failed" if case.name in ("failed", "zero", "silence", "odd_pcm") else "recovery_needed"
    probe.wait(mark, 1, 24 if case.name == "timeout" else 6)
    assert not phone.hear(.16), "旧回答泄漏到下行"
    assert list(sessions(address)) == [key] and not probe.seen("first_sent", 1)
    if case.name == "timeout":
        case.release.set()
    phone.speak(22)
    received = signal(phone, 1600)
    probe.wait("done", 2)
    assert list(sessions(address)) == [key]
    assert case.faults and len(case.posts) == 2 and not case.notices
    assert QUESTIONS[0] in case.posts[0][-1]["content"] and QUESTIONS[1] in case.posts[1][-1]["content"]
    assert any(message["role"] == "user" and QUESTIONS[0] in message["content"] for message in case.posts[1][:-1])
    assert not any(message["role"] == "assistant" for message in case.posts[1]), "未播出的回答被记入历史"
    assert not probe.seen("failed")
    return dict(same_session=True, reply_frames=received, recovered=mark)


def disjoint_failures(phone, address, case, probe):
    """插话撤回应忽略，真正的发声回执应清零。都不允许旧音混入新答。"""
    key, = sessions(address)
    phone.speak(22)
    if case.name == "interrupt":
        initial = sessions(address)[key]["generation"]
        wait_until(lambda: case.posts and (probe.seen("commit_draft") or probe.seen("commit_final")),
                   "正式请求尚未进入传输", 6)
        with urlopen(Request(f"{address}/v1/sessions/{key}/interrupt", method="POST"), timeout=2) as response:
            assert response.status in (200, 202, 204)
        wait_until(lambda: sessions(address)[key]["generation"] > initial, "旧代次未撤回")
        case.release.set()
        last = 3
    else:
        probe.wait("recovery_needed", 1)
        phone.speak(22)
        signal(phone, 1600)
        probe.wait("done", 2)
        phone.hear(.2)
        last = 4
    phone.speak(22)
    probe.wait("recovery_needed", last-1)
    assert not phone.hear(.15)
    phone.speak(22)
    heard = signal(phone, 1600)
    probe.wait("done", last)
    assert len(case.posts) == last and not case.notices and list(sessions(address)) == [key]
    return dict(same_session=True, reply_frames=heard)


def terminate(phone, db, case, probe):
    mode = case.name
    with inject(db, mode) if mode != "exhausted" else nullcontext():
        phone.speak(22)
        if mode in REPEATED:
            mark = "synthesis_failed" if mode == "repeated_silence" else "recovery_needed"
            probe.wait(mark, 1, 24 if "timeout" in mode else 6)
            assert not phone.hear(.15)
            phone.speak(22)
        probe.wait("notice_requested", timeout=24 if mode == "repeated_timeout" else 6)
        received = 0
        if mode in ("notice_timeout", "notice_failure"):
            probe.wait("notice_timeout" if mode == "notice_timeout" else "notice_failed", timeout=11)
            assert not phone.hear(.08)
        else:
            received = signal(phone, 2200)
            probe.wait("notice_done")
        phone.accept_remote_hangup()
    probe.wait(TERMINAL[mode])
    assert case.notices == 1 and sum(e == "notice_requested" for e, _, _ in probe.read()) == 1
    expected = 2 if mode in REPEATED else 1 if mode in ("401", "settlement", "notice_failure", "notice_timeout") else 0
    assert len(case.posts) == expected, "持久故障引起额外模型请求"
    return dict(bye=True, notice_frames=received, reason=TERMINAL[mode])


def verify(entry, services, db, codec, mode):
    target, address, log = entry
    probe = Probe(log)
    start = time.monotonic()
    before = db.ledger()
    with services.scenario(mode) as case:
        try:
            if mode in ADMISSION:
                with inject(db, mode), Phone(target, "9989", codec=codec, answer_status=503):
                    probe.wait(ADMISSION[mode])
                assert not case.posts and not case.notices and not probe.seen("ready")
                result = dict(sip=503, reason=ADMISSION[mode])
            else:
                before_answer = inject(db, mode) if mode == "exhausted" else nullcontext()
                with before_answer, Phone(target, "9989", codec=codec) as phone:
                    probe.wait("ready", 0)
                    if mode in RECOVERY:
                        result = recover(phone, address, case, probe)
                    elif mode in ("interrupt", "reset_on_audio"):
                        result = disjoint_failures(phone, address, case, probe)
                    elif mode in TERMINAL:
                        result = terminate(phone, db, case, probe)
                    else:
                        if mode == "busy":
                            key, = sessions(address)
                            with Phone(target, "9989", codec=codec, answer_status=503):
                                pass
                            wait_until(lambda: list(sessions(address)) == [key], "忙线拒绝影响了首通")
                        phone.speak(22)
                        result = dict(reply_frames=signal(phone, 700), busy_rejected=mode == "busy")
                        probe.wait("done", 1)
                        assert len(case.posts) == 1 and not case.notices
            wait_until(lambda: not sessions(address) and not services.slot.locked(), "媒体会话或判轮席位未释放", 7)
            delta = tuple(end-init for init, end in zip(before, db.ledger()))
            assert delta[0] == len(case.posts), ("预占与模型请求数不一致", delta, len(case.posts))
            assert delta[3] == int(mode == "settlement"), ("预占状态异常", delta)
            result.update(case=mode, codec=codec, posts=len(case.posts), released=True,
                          ledger=dict(zip(("total", "actual", "unknown", "reserved", "unsent"), delta)),
                          elapsed_s=round(time.monotonic()-start, 2))
            print(json.dumps(result, ensure_ascii=False), flush=True)
        except BaseException:
            print("FAIL", codec, mode, "posts", len(case.posts), "turns", case.turn,
                  [(mark, key) for mark, key, _ in probe.read()][-40:], flush=True)
            raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=ROOT/"target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar")
    parser.add_argument("--cases", choices=CASES, nargs="+", default=CASES)
    parser.add_argument("--codecs", choices=("PCMA", "PCMU"), nargs="+", default=("PCMA", "PCMU"))
    args = parser.parse_args()
    if not args.jar.is_file() or not __debug__:
        parser.error("请指定构建后的 JAR，并启用 Python 断言")
    with ExitStack() as stack:
        db = stack.enter_context(database())
        services = Services(stack)
        db.configure(services.ports[-1])
        entry = stack.enter_context(gateway(args.jar, db, *services.ports))
        for codec in args.codecs:
            for mode in args.cases:
                verify(entry, services, db, codec, mode)


if __name__ == "__main__":
    main()
