"""Python 3.12 本机隔离电话测试。真实 ATD/ASR/TTS 和专用测试库，外部文字接口由回环替身代替。"""
import argparse
import audioop
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import time
from urllib.request import Request, urlopen

from atd.fixture import port, ROOT, HOST
from atd.text_fixture import LocalText
from phone import Phone, sessions, wait_until


def fetch(url, body=None, content_type="application/json"):
    request = Request(url, data=body, headers={"Content-Type": content_type})
    with urlopen(request, timeout=16) as response:
        return response.read()


@contextmanager
def gateway(args):
    keep = ("PATH", "JAVA_HOME", "HOME", "LANG", "TMPDIR", "MJSIP_ATD_DB_URL",
            "MJSIP_ATD_DB_USER", "MJSIP_ATD_DB_PASSWORD", "MJSIP_ATD_DB_PROFILE")
    env = {k: os.environ[k] for k in keep if k in os.environ}
    if not env.get("MJSIP_ATD_DB_URL", "").startswith("jdbc:mysql://127.0.0.1:"):
        raise RuntimeError("请指定独立的回环测试库")
    endpoint = f"http://{HOST}:{args.fixture_port}/v1/chat/completions"
    binding = "\n".join((env["MJSIP_ATD_DB_PROFILE"], str(args.version), endpoint, args.model))
    sip, http = port(socket.SOCK_DGRAM), port(socket.SOCK_STREAM)
    address = f"http://{HOST}:{http}"
    env.update(HTTP_PORT=str(http), SIP_PORT=str(sip), SIP_ANSWER_DELAY_MS="0",
               RTP_MIN_PORT="46230", RTP_MAX_PORT="46249", ATD_TURN_POLICY="followup",
               ATD_GATEWAY_JAR=str(args.jar.resolve()), MJSIP_ATD_ALLOW_LOCAL_LLM="true",
               MJSIP_ATD_TEST_PIN=hashlib.sha256(binding.encode()).hexdigest())
    with tempfile.TemporaryDirectory() as temp:
        if args.gateway_port:
            env["MJSIP_ATD_PROBE_AUDIO_PORT"]=str(args.gateway_port)
        ready_file=Path(temp)/"ready"
        env["MJSIP_ATD_ADMISSION_FILE"]=str(ready_file)
        ready_file.write_text("open")
        log = Path(temp) / "gateway.log"
        with log.open("wb") as output:
            proc = subprocess.Popen(["bash", "deploy/java-atd.sh"], cwd=ROOT,
                                    env=env, stdout=output, stderr=output)
            try:
                def ready():
                    if proc.poll() is not None:
                        raise RuntimeError("测试进程启动失败，请核对专用端口、制品和数据库配置")
                    try:
                        return bool(fetch(address + "/healthz"))
                    except OSError:
                        return False

                wait_until(ready, "Java startup", 20)
                fetch(address + "/actuator/health")
                fetch(address + "/actuator/prometheus")
                stop=threading.Event()
                def heartbeat():
                    while not stop.wait(1):
                        ready_file.touch()
                refresh=threading.Thread(target=heartbeat,daemon=True)
                refresh.start()
                try:
                    yield (HOST, sip), address, log
                finally:
                    stop.set()
                    refresh.join()
            except Exception:
                # 仅输出固定事件名、窗口号和时刻，不输出配置、正文或原始日志。
                print("gateway events", [(e, i) for e, i, _ in probe_events(log, 0)][-50:])
                raise
            finally:
                proc.terminate()
                proc.wait(timeout=12)


def utterance(text):
    data = json.dumps(dict(text=text, lang="zh", speed=1.0)).encode()
    pcm = fetch("http://127.0.0.1:19372/v1/tts", data)
    return audioop.ratecv(pcm, 2, 1, 24000, 8000, None)[0]


def ask(phone, pcm):
    encode = audioop.lin2alaw if phone.codec == "PCMA" else audioop.lin2ulaw
    data = encode(pcm, 2)
    phone.pending.extend((phone.payload_type, data[i:i+160], 0) for i in range(0, len(data)-159, 160))


def probe_events(log, start):
    result = []
    with log.open("rb") as stream:
        stream.seek(start)
        for row in stream:
            fields = row.decode(errors="ignore").split()
            if len(fields) == 7 and fields[0] == "ATD_PROBE":
                result.append((fields[3], int(fields[4]), int(fields[2])))
    return result


def listen(phone, terminal, timeout=16):
    decode = audioop.alaw2lin if phone.codec == "PCMA" else audioop.ulaw2lin
    output = bytearray()
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        phone.rtp.settimeout(0.06)
        try:
            packet, source = phone.rtp.recvfrom(2048)
            assert source == phone.remote_rtp
            output.extend(decode(packet[12:], 2))
        except socket.timeout:
            pass
        if terminal(output):
            return bytes(output)
    raise AssertionError("未收齐电话结果")


def detector_free():
    data = json.loads(fetch("http://127.0.0.1:19300/health"))
    return (data["protocol"] == "atd-detector/1" and data["ok"]
            and not data["sessions"] and not data["draining"])


def verify(target, address, log, fixture, mode, codec, first, second, silence):
    wait_until(detector_free, "ATD not ready", 12)
    fixture.reset(mode)
    start = log.stat().st_size

    def seen(name, owner):
        return any((event, turn) == (name, owner) for event, turn, _ in probe_events(log, start))

    with Phone(target, "9989", codec=codec) as phone:
        wait_until(lambda: seen("ready", 0), "model configuration", 8)
        if mode=="barge":
            with Phone(target,"9989",codec=codec,answer_status=486):
                pass
            assert len(sessions(address))==1
        time.sleep(silence)
        ask(phone, first)
        if mode == "barge":
            sample = listen(phone, lambda pcm: len(pcm) >= 16000 and seen("first_content", 1))
            assert audioop.rms(sample, 2) > 180
        else:
            sample = listen(phone, lambda _: seen("recovery_needed", 1))
            assert not sample or audioop.rms(sample, 2) < 100
        ask(phone, second)
        answer = listen(phone, lambda _: seen("done", 2))
        assert audioop.rms(answer, 2) > 180
    wait_until(lambda: not sessions(address) and detector_free(), "媒体会话或判轮席位未释放", 8)
    assert len(fixture.requests) == 2, "同一问题重复提交或模型请求丢失"
    assert "鞋" in fixture.requests[-1][-1]["content"]
    if mode == "barge":
        assert seen("cancel", 1) and seen("goal_switch", 2)
        assert [m["role"] for m in fixture.requests[1]] == ["system", "user"]
    # 只检验第二轮尾部。前面可能包含打断确认前已发送的合法下行帧。
    tail = audioop.ratecv(answer[-64000:], 2, 1, 8000, 16000, None)[0]
    tail += bytes(-len(tail) % 640)
    transcript = json.loads(fetch("http://127.0.0.1:19372/v1/asr", tail, "application/octet-stream"))["text"]
    assert "鞋" in transcript and "外套" not in transcript and "食物" not in transcript, "新答语音内容不匹配"
    events = probe_events(log, start)
    times = {event: t for event, turn, t in events if turn == 2}
    committed = times.get("commit_draft", times.get("commit_final"))
    ms = (times["first_content"] - committed) / 1e6
    print(f"PASS {codec} {mode} requests=2 second_commit_to_content_ms={ms:.1f}", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=ROOT / "target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar")
    parser.add_argument("--gateway-port", type=int, help="只把声学服务接入本机网关，文字仍走零费率回环替身")
    parser.add_argument("--fixture-port", type=int, default=19400)
    parser.add_argument("--version", type=int, default=1)
    parser.add_argument("--model", default="mock")
    parser.add_argument("--initial-silence", type=float, default=1.2, help="来电首句话前静音秒数")
    args = parser.parse_args()
    if not 0 <= args.initial_silence <= 5:
        parser.error("首段静音须在 0 到 5 秒之间")
    with LocalText(args.fixture_port, args.model) as fixture, gateway(args) as entry:
        threading.Thread(target=fixture.serve_forever, daemon=True).start()
        try:
            first = utterance("我计划周末去爬山，请问一般需要提前准备哪些东西？")
            second = utterance("我换个问题，应该穿运动鞋还是皮鞋？")
            for mode, codec in [("barge", "PCMU"), ("empty", "PCMA"), ("error", "PCMU")]:
                verify(*entry, fixture, mode, codec, first, second, args.initial_silence)
        finally:
            fixture.shutdown()
