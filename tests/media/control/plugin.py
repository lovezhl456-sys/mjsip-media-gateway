"""通过公开插件接口注入单次同步故障；分别验证网络实收、媒体代次、回执与最终释放。"""

from pathlib import Path
import runpy
import tempfile
import time

from extended.gateway import local
from phone import Phone, sessions, wait_until
from .fixture import ROOT, Workspace
from .observation import trial


def recovery(addr, base, step, kind):
    api = Workspace(base)
    with Phone(addr, "9907", response_timeout=6) as phone:
        row = wait_until(api.line, "等待接听")

        def echo():
            phone.speak(20)
            n = sum(abs(v - 500) < 70 for v in phone.hear(0.86))
            assert n >= 12, (step, kind, n)
            return n

        before = echo()
        play = api.op("play", direction="output", clip="test", mode="ifIdle")
        if step == "suspend":
            assert play[:2] == [500, "failed"]
        else:
            assert play[:2] == [200, "queued"]
            time.sleep(0.12)
            ref = api.line()["controls"]["playId"]
            assert ref
            stop = api.op("stop", playId=ref)
            assert stop[:2] == ([500, "failed"] if step == "resume" else [200, "done"])
        phone.hear(0.16)
        line = api.line()["controls"]
        assert line["mode"] == "active" and line["waiting"] == 0 and not line["playId"]
        assert line["generation"] > row["controls"]["generation"]
        after = echo()
        trace = api("/v1/operations/trace?id=" + row["callId"])["events"]
        failures = [
            e for e in trace if e["kind"] == "command" and e["state"] == "failed"
        ]
        if step == "none":
            assert not failures
        else:
            assert len(failures) == 1 and failures[0]["ref"]
            fields = failures[0]["fields"]
            assert (fields["step"], fields["recovery"]) == (step, "restored")
            assert fields["generation"] == line["generation"] > fields["before"]
        assert any(
            e["state"] == "speech_tx"
            and e["fields"]["generation"] == line["generation"]
            for e in trace
        )
    wait_until(lambda: not sessions(base) and not api.line(), "等待释放")
    return {
        "callback": step,
        "type": kind,
        "before": before,
        "after": after,
        "generation": line["generation"],
    }


def plugin(jar):
    with tempfile.TemporaryDirectory(prefix="control-callbacks-") as temp:
        folder = Path(temp)
        probe = folder / "probe.jar"
        build = runpy.run_path(str(ROOT / "examples/echo-provider/build.py"))["build"]
        build(jar, probe, source=Path(__file__).with_name("provider"))
        readings = []
        recoveries = []
        for metrics in ("normal", "slow", "fail"):
            work = folder / metrics
            work.mkdir()
            with local(
                jar,
                work,
                plugin=probe,
                plugin_id="control-probe",
                properties=["-Dfixture.metrics=" + metrics],
            ) as (addr, base):
                for query in (
                    [False, True, True, False] if metrics == "slow" else [True]
                ):
                    readings.append(trial(addr, base, metrics, query))
        for step, kind in [
            ("none", "none"),
            ("suspend", "runtime"),
            ("resume", "runtime"),
            ("suspend", "state"),
            ("resume", "state"),
        ]:
            work = folder / (step + kind)
            work.mkdir()
            options = [
                "-Dfixture.callback=" + step,
                "-Dfixture.state=" + str(kind == "state").lower(),
            ]
            with local(
                jar, work, plugin=probe, plugin_id="control-probe", properties=options
            ) as (addr, base):
                recoveries.append(recovery(addr, base, step, kind))
        return {"observations": readings, "recoveries": recoveries}
