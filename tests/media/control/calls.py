"""真实双腿互听、控制冲突、提示游标与同一来电的三次坐席接续。"""

import json
import time

from phone import Phone, wait_until as wait
from .fixture import gateway, operation, work, target, Agent, tone, hear


def control(jar):
    with gateway(jar) as (addr, api, _):

        def line(root=None):
            lines = work(api)["lines"]
            return next(s for s in lines if not root or s["callId"] == root)

        with Phone(addr, "9901", "PCMU") as a:
            time.sleep(0.2)
            root = line()["callId"]

            def do(action, status=200, **kwargs):
                return operation(api, line(root), action, status, **kwargs)

            do("requestTransfer", 409)
            do("play", 422, direction="output", mode="replace", clip="unknown")
            do("setMute", 422, direction="bad", muted=True)
            do("setMute", 422, direction="input")
            do("unknown", 422)
            do("setMute", 400, direction="input", muted="false")
            do("setMute", 400, direction="input", muted=1)
            do("setMute", 400, direction="input", muted=True, unexpected=True)
            assert line()["controls"]["revision"] == 0
            gen = line()["controls"]["generation"]
            do("hold")
            do("hold")
            assert line()["controls"]["generation"] == gen + 1
            tone(a, 475)
            hear(a, 475, True)
            do("resumeCall")
            tone(a, 475)
            hear(a, 475)
            stale = line()
            clip = do("play", direction="output", mode="replace", clip="test")["ref"]
            assert len(a.hear(0.44)) > 8
            do("pausePlayback", playId=clip)
            pos = line()["controls"]["positionMs"]
            assert 200 <= pos <= 800, pos
            a.hear(0.08)
            assert not a.hear(0.54)
            assert line()["controls"]["positionMs"] == pos
            print("pause ms", pos)
            do("resumePlayback", playId=clip)
            operation(api, stale, "hold", 409)
            heard = a.hear(4.1)
            assert (
                any(abs(x - 725) < 60 for x in heard[-10:])
                and line()["controls"]["mode"] == "active"
            )
            tr = api("/v1/operations/trace?id=" + root)
            assert [e["state"] for e in tr["events"] if e["kind"] == "play"] == [
                "queued",
                "first_tx",
                "paused",
                "continued",
                "completed",
            ]
            p = do("play", direction="output", mode="replace", clip="wait")["ref"]
            assert a.hear(0.65)
            do("pausePlayback", playId=p)
            old = line()
            do("hold")
            do("resumeCall")
            operation(api, old, "resumePlayback", 409, playId=p)
            do("resumePlayback", 409, playId=p)
            p = do("play", direction="output", mode="replace", clip="repeat")["ref"]
            do("stop", playId=p)
            print("stale/invalid commands rejected and stop verified")
            for direction in ["input", "output"]:
                do("setMute", direction=direction, muted=True)
                tone(a, 475)
                a.hear(0.09)
                hear(a, 475, True)
                do("setMute", direction=direction, muted=False)
                tone(a, 475)
                hear(a, 475)
            print("echo mute both verified")
            with Phone(addr, "9901", "PCMA") as b:
                time.sleep(0.2)
                other = next(
                    x["callId"] for x in work(api)["lines"] if x["callId"] != root
                )
                do("bridge", 422, scope="resumeBoth", peer=target(line(root)))

                def join():
                    return do("bridge", scope="resumeBoth", peer=target(line(other)))[
                        "ref"
                    ]

                link = join()
                do("bridge", 409, scope="resumeBoth", peer=target(line(other)))
                for direction in ["input", "output"]:
                    do("setMute", direction=direction, muted=True)
                    tone(a, 475)
                    tone(b, 975)
                    hear(a, 975, direction == "output")
                    hear(b, 475, direction == "input", duration=0.15)
                    do("setMute", direction=direction, muted=False)
                do(
                    "unbridge",
                    scope="resumeBoth",
                    peer=target(line(other)),
                    bridgeId=link,
                )
                tone(a, 475)
                tone(b, 975)
                hear(a, 475)
                hear(b, 975, duration=0.25)
                join()
            wait(lambda: line(root)["controls"]["mode"] == "active", "peer-release")
            tone(a, 425)
            hear(a, 425)
            print("paired legs, directional mute, unbridge, peer release all verified")
            do("hangup", scope="leg")
            a.accept_remote_hangup()
        wait(lambda: not api("/v1/sessions"), "release")
        tr = api("/v1/operations/trace?id=" + root)
        assert any(e["state"] == "completed" for e in tr["events"])
        assert not work(api)["lines"]
        actions = {
            e["fields"]["action"] for e in tr["events"] if e["kind"] == "command"
        }
        assert {
            "play",
            "stop",
            "hold",
            "resumeCall",
            "bridge",
            "unbridge",
            "setMute",
            "pausePlayback",
            "resumePlayback",
            "hangup",
        } <= actions
        return {"commands": sorted(actions), "legs": 2, "remaining": 0, "pauseMs": pos}


def transfer(jar):
    with gateway(jar, True) as (addr, api, sk):

        def sess():
            return api("/v1/sessions")

        def getjob(j, state):
            def isready():
                row = api("/v1/direct/calls/" + j["id"])
                return row if row["state"] == state else None

            ret = wait(isready, state, 5)
            return ret

        with Agent("7001", sk, registrar=addr) as desk:
            desk.register()
            with Phone(addr, "9901", "PCMU") as p:
                sid = next(s["id"] for s in sess() if s["call_id"] == p.call_id)
                path = "/v1/direct/sessions/" + sid + "/"

                def post(op):
                    return api(
                        path + op,
                        "POST",
                        {"target": "7001", "route": "9901"}
                        if op == "transfer"
                        else None,
                    )

                def line():
                    return work(api)["lines"][0]

                def echo(silent=False):
                    tone(p, 425)
                    hear(p, 425, silent)

                echo()
                hold = post("hold")
                assert hold == post("hold")
                echo(True)
                assert post("resume")["generation"] == hold["generation"] + 1
                echo()
                for case in ["busy", "cancel", "connected"]:
                    job = {
                        "id": operation(api, line(), "requestTransfer")["ref"],
                        "state": "queued",
                    }
                    if case == "busy":
                        api(
                            path + "transfer",
                            "POST",
                            {"target": "7001", "route": "9901"},
                            409,
                        )
                        offer = desk.read("INVITE")
                        desk.respond(offer, "486 Busy Here")
                        desk.read("ACK")
                        assert getjob(job, "ended")["reason"] == "sip_486"
                    if case == "cancel":
                        offer = desk.read("INVITE")
                        desk.respond(offer, "180 Ringing")
                        time.sleep(0.09)
                        operation(api, line(), "cancelTransfer", attemptId=job["id"])
                        desk.respond(desk.read("CANCEL"))
                        desk.respond(offer, "487 Request Terminated")
                        desk.read("ACK")
                        getjob(job, "ended")
                    if case == "connected":
                        desk.pick_up()
                        info = getjob(job, "bridged")
                        mapping = {x["call_id"]: x["id"] for x in sess()}
                        assert (
                            info["leg"] == mapping[desk.call_id]
                            and info["origin"] == mapping[p.call_id]
                        )
                        assert p.call_id != desk.call_id
                        tone(p, 475)
                        tone(desk, 975)
                        heard = p.hear(0.97)
                        peer = desk.hear(0.3)
                        assert (
                            min(len(heard), len(peer)) >= 10
                            and all(abs(x - 975) < 80 for x in heard)
                            and all(abs(x - 475) < 80 for x in peer)
                        )
                        desk.hang_up()
                        getjob(job, "ended")
                    echo()
            wait(lambda: not sess(), "release")
            root = work(api)["calls"][0]
            tr = api("/v1/operations/trace?id=" + root["id"])
            assert len(root["legs"]) == 4, root
            trace = [
                (e["leg"], e["state"], e["fields"].get("code", 0)) for e in tr["events"]
            ]
            for event in [
                ("B1", "INVITE", 486),
                ("B2", "CANCEL", 200),
                ("B2", "INVITE", 487),
                ("B3", "INVITE", 200),
                ("B3", "first_tx", 0),
                ("A", "first_tx", 0),
                ("B3", "returned_to_ai", 0),
            ]:
                assert event in trace, event
            assert p.call_id not in json.dumps(tr) and sk not in json.dumps(tr)
            assert not work(api)["lines"]
            return {
                "attempts": 3,
                "legs": 4,
                "remaining": 0,
                "callerHeard": len(heard),
                "seatHeard": len(peer),
            }
