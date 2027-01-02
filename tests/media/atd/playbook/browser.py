"""按本地控制台模板渲染一次性站点，配合官方浏览器用例核验草稿、发布、冲突与回退。"""

from contextlib import ExitStack
from pathlib import Path
import sys, os, subprocess, json, time, tempfile
from urllib.request import urlopen
from atd.fault_runtime import ROOT, database, gateway, private_port
from atd.fault_services import Services
from atd.playbook.fixture import Voice
from phone import wait_until


def run(repo, jar):
    with ExitStack() as s:
        work = Path(
            s.enter_context(tempfile.TemporaryDirectory(prefix="playbook-test-"))
        ).resolve()
        db = s.enter_context(database())
        services = Services(s, inference=Voice)
        db.configure(services.ports[-1])
        port = private_port()
        seat = work / "seat.json"
        seat.write_text(
            json.dumps(dict(phase="ready", calls=0, at=int(time.time() * 1000)))
        )
        routes = work / "routes.conf"
        site = work / "site"
        subprocess.run(
            ["node", "console/tools/stage-site.mjs", site, seat, routes],
            cwd=repo,
            check=True,
            timeout=25,
        )
        _, address, _ = s.enter_context(
            gateway(
                jar,
                db,
                *services.ports,
                playbook={"voice-test": {"console-port": port}},
            )
        )
        assert (
            address.startswith("http://127.0.0.1:")
            and port >= 30000
            and int(address.rsplit(":", 1)[1]) >= 30000
        )
        text = (
            routes.read_text()
            .replace("127.0.0.1:19792", address.split("//")[-1])
            .replace(":8080", ":" + str(port))
        )
        assert "proxy_pass http://127.0.0.1:19792" not in text
        conf = work / "nginx.conf"
        conf.write_text(
            'daemon off;\nmaster_process off;\nerror_log stderr warn;\npid "'
            + str(work / "pid")
            + '";\nevents{worker_connections 512;}\nhttp{types { text/html html; application/javascript js; text/css css; application/json json; image/svg+xml svg; audio/wav wav; } access_log off; client_body_temp_path "'
            + str(work / "body")
            + '"; proxy_temp_path "'
            + str(work / "proxy")
            + '"; server{ listen 127.0.0.1:'
            + str(port)
            + ";\n"
            + text
            + "\n}}\n"
        )
        proc = subprocess.Popen(
            ["nginx", "-p", str(work), "-c", str(conf), "-e", "stderr"]
        )
        try:
            url = "http://127.0.0.1:" + str(port) + "/voice-center/"

            def ready():
                if proc.poll() != None:
                    raise RuntimeError("临时站点启动失败")
                try:
                    with urlopen(url, timeout=1) as resp:
                        return resp.status == 200
                except OSError:
                    return False

            wait_until(ready, "等临时站点就绪", 4)
            with services.scenario("preview") as case:
                case.tts = []
                case.spoken = "查订单"
                result = subprocess.run(
                    [
                        "node",
                        "console/tests/playbooks-browser.mjs",
                        "--isolated-writes",
                    ],
                    cwd=repo,
                    env=dict(os.environ, PLAYBOOK_TEST_SITE=url),
                    check=True,
                    timeout=130,
                    text=True,
                    stdout=subprocess.PIPE,
                )
                print(result.stdout)
                assert all(
                    phrase in result.stdout
                    for phrase in ("21 个场景", "三个桌面尺寸", "多窗口冲突")
                )
                assert not case.posts
                print("剧本页面检查结束，业务替身，无模型请求。")
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=8)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=3)


if __name__ == "__main__":
    if not __debug__ or len(sys.argv) != 2:
        raise SystemExit("需要目标网关 JAR 与启用断言的解释器")
    run(ROOT, Path(sys.argv[1]).resolve(strict=True))
