"""从真实手工建呼路径核对幂等、并发竞争和释放。只使用临时回环网关。"""

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import json
from pathlib import Path
import socket
import subprocess
import tempfile
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from extended.gateway import local
from phone import sessions


def request(base, method, path, body=None):
    payload = (
        body
        if isinstance(body, bytes)
        else json.dumps(body).encode()
        if body is not None
        else None
    )
    req = Request(
        base + "/v1/sessions" + path,
        method=method,
        data=payload,
        headers={"Content-Type": "application/json"},
    )
    try:
        response = urlopen(req, timeout=7)
    except HTTPError as error:
        response = error
    with closing(response):
        content = response.read()
        return (
            response.code,
            json.loads(content) if content else None,
            response.headers.get("Location"),
        )


def exercise(base, address):
    def create(body):
        return request(base, "POST", "", body)

    original = dict(
        id="contract",
        call_id="same",
        remote_rtp_address=address,
        codec="PCMU",
        model_sample_rate=16000,
    )
    invalid = (
        {"model_sample_rate": 12000},
        {"model_sample_rate": 8000.75},
        {"model_sample_rate": "8000"},
        {"modelSampleRate": 8000},
        {"telephone_event_payload_type": 101.25},
        {"telephone_event_payload_type": True},
        {"codec": 8},
        {"call_id": 42},
    )
    for fields in invalid:
        assert create(dict(original, **fields))[0] == 400, fields
        assert not sessions(base)
    created = create(original)
    assert created[0] == 201 and created[2].endswith("/v1/sessions/contract")
    for item in (
        original,
        dict(
            original,
            id=None,
            call_id=" same ",
            codec="pcmu",
            telephone_event_payload_type=101,
        ),
    ):
        status, replay, location = create(item)
        assert status == 201 and replay["id"] == created[1]["id"]
        assert (
            replay["local_rtp_address"] == created[1]["local_rtp_address"]
            and location == created[2]
        )
    for change in (
        {"id": "changed"},
        {"codec": "PCMA"},
        {"model_sample_rate": 8000},
        {"telephone_event_payload_type": 102},
        {"remote_rtp_address": "127.0.0.1:29442"},
    ):
        if change.get("remote_rtp_address") == address:
            change["remote_rtp_address"] = "127.0.0.1:29444"
        status, error, _ = create(dict(original, **change))
        assert (status, error["error"]) == (409, "session_parameters_conflict"), (
            change.keys(),
            status,
            error,
        )
    assert create(dict(original, model_sample_rate=12000))[0] == 400
    assert create(dict(original, call_id="another"))[0] == 400
    assert len(sessions(base)) == 1
    bad = (
        {"generation": 77},
        {"generation": 2.8},
        {"generation": "2"},
        {"generationId": 77},
        b"null",
        {"generation": 0},
        {"generation": None},
        {"reason": False},
        b'{"generation":2,"generation":2}',
        b'{"generation":2}{}',
    )
    for payload in bad:
        assert request(base, "POST", "/contract/interrupt", payload)[0] == 400, payload
        assert sessions(base)["contract"]["generation"] == 1
    for generation, body in ((2, None), (3, {"reason": "manual", "generation": 3})):
        status, changed, _ = request(base, "POST", "/contract/interrupt", body)
        assert status == 200 and changed == {
            "type": "generation_changed",
            "session_id": "contract",
            "generation": generation,
            "reason": "interrupt" if body is None else "manual",
        }, changed
    agent = subprocess.run(
        ["node", str(Path(__file__).with_name("interrupt.mjs")), base],
        check=True,
        text=True,
        capture_output=True,
        timeout=10,
    )
    assert json.loads(agent.stdout) == {"invalid": 9, "next": 4}
    assert sessions(base)["contract"]["generation"] == 4
    for generation, body in ((5, {"reason": "next"}), (6, {})):
        status, updated, _ = request(base, "POST", "/contract/interrupt", body)
        assert status == 200 and updated == {
            "type": "generation_changed",
            "session_id": "contract",
            "generation": generation,
            "reason": body.get("reason", "interrupt"),
        }, updated
    assert request(base, "DELETE", "/contract")[0] == 204
    assert request(base, "GET", "/contract")[0] == 404
    with ThreadPoolExecutor(max_workers=6) as pool:
        replies = list(pool.map(create, [original] * 6))
    assert all(r[0] == 201 for r in replies)
    assert len({r[1]["local_rtp_address"] for r in replies}) == len(sessions(base)) == 1
    assert request(base, "DELETE", "/contract")[0] == 204
    assert not sessions(base)
    return {
        "same": 201,
        "conflicts": 5,
        "invalid": 400,
        "badCreate": len(invalid),
        "badInterrupt": len(bad),
        "badAgent": 9,
        "parallel": 6,
        "allocated": 1,
        "remaining": 0,
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", required=True, type=Path)
    jar = parser.parse_args().jar.resolve(strict=True)
    if not __debug__:
        parser.error("需要开启断言")
    with (
        tempfile.TemporaryDirectory(prefix="rest-contract-") as temp,
        socket.socket(type=socket.SOCK_DGRAM) as peer,
    ):
        peer.bind(("127.0.0.1", 0))
        with local(jar, Path(temp)) as (_, base):
            print(json.dumps(exercise(base, "127.0.0.1:" + str(peer.getsockname()[1]))))
