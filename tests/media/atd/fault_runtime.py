"""每次创建独立空库与回环 Java 进程，不接受已有连接、数据目录或模型凭据。"""
from contextlib import ExitStack, contextmanager
import hashlib
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import tempfile
from urllib.error import HTTPError
from urllib.request import urlopen

from atd.fixture import ROOT, HOST
from phone import wait_until


def private_port(kind=socket.SOCK_STREAM, *, width=1):
    """服务只使用当前探测过的高端口。媒体的 RTP/RTCP 端口成对检查。"""
    for _ in range(64):
        first = 30000 + 2 * secrets.randbelow(6500)
        with ExitStack() as group:
            try:
                for port in range(first, first + width):
                    channel = group.enter_context(socket.socket(socket.AF_INET, kind))
                    channel.bind((HOST, port))
                return first
            except OSError:
                continue
    raise RuntimeError("未找到可用的回环测试端口")


class Database:
    def __init__(self, directory):
        self.directory = directory
        self.env = {key: os.environ[key] for key in ("MYSQL_HOME", "PATH", "HOME") if key in os.environ}
        self.env.update(ATD_MYSQL_DIR=str(directory / "mysql"), ATD_MYSQL_PORT=str(private_port()))
        self.running = False

    def manage(self, action, sql=""):
        result = subprocess.run(["bash", "deploy/mysql/local.sh", action], cwd=ROOT, env=self.env,
                                input=sql, capture_output=True, text=True, timeout=75)
        if result.returncode:
            raise RuntimeError("独立 MySQL 操作失败 " + action)
        if action in ("start", "stop"):
            self.running = action == "start"
        return result.stdout.strip()

    def sql(self, query):
        return self.manage("admin", query).splitlines()[1:]

    def configure(self, port):
        self.sql(f"""UPDATE atd_model_profile SET enabled=TRUE, profile_version=2,
                endpoint='http://{HOST}:{port}/v1/chat/completions', timeout_ms=26000, max_output_tokens=120,
                input_usd_per_million=1, output_usd_per_million=2, budget_usd=10, call_limit_usd=0
                WHERE profile_name='atd'""")

    def ledger(self):
        row, = self.sql("""SELECT COUNT(*), SUM(state='ACTUAL'), SUM(state='UNKNOWN'), SUM(state='RESERVED'),
                            SUM(state='UNSENT'), SUM(charged_usd) =
                              (SELECT allocated_usd FROM atd_model_profile WHERE profile_name='atd') AS matched
                           FROM atd_model_request WHERE profile_name='atd'""")
        fields = tuple(int(v) if v != "NULL" else 0 for v in row.split("\t"))
        if fields[0]:
            assert fields[5] == 1, "明细和预占余额不符"
        return fields[:5]


@contextmanager
def database():
    home = Path(os.environ.get("MYSQL_HOME", ""))
    if not home.is_absolute() or not (home / "bin/mysqld").is_file():
        raise ValueError("请指定本机 MySQL 8.4 安装根目录 MYSQL_HOME")
    directory = Path(tempfile.mkdtemp(prefix="mjsip-fault-", dir="/private/tmp" if Path("/private/tmp").is_dir() else "/tmp"))
    db = Database(directory)
    try:
        db.manage("init")
        db.manage("start")
        yield db
    finally:
        if db.running:
            db.manage("stop")
        if any((directory / "mysql" / marker).exists() for marker in ("mysql.pid", "db.sock")):
            raise RuntimeError("未能核对本次测试库是否已退出，保留 " + str(directory))
        shutil.rmtree(directory)


def startup_ready(address):
    # 媒体线程开始接包后，Spring 仍可能短时拒绝业务流量。
    for path in ("/healthz", "/actuator/health/readiness"):
        try:
            with urlopen(address + path, timeout=1) as response:
                if response.status != 200:
                    return False
        except HTTPError as error:
            error.close()
            if error.code == 503:
                return False
            raise RuntimeError(f"启动检查 {path} HTTP {error.code}") from error
        except OSError:
            return False
    return True


@contextmanager
def gateway(jar, db, detector_port, speech_port, model_port, *, playbook=None):
    env = {k: os.environ[k] for k in ("PATH", "JAVA_HOME", "HOME", "LANG", "TMPDIR") if k in os.environ}
    if os.getenv("MJSIP_TEST_MEDIA_ENGINE")=="1":
        env["JAVA_TOOL_OPTIONS"]="-Dmjsip.media.codecs=true -Dmjsip.media.adaptive=true -Dmjsip.media.frontend=balanced"
    http = private_port()
    sip = private_port(socket.SOCK_DGRAM)
    media = private_port(socket.SOCK_DGRAM, width=12)
    while media <= sip < media + 12:
        sip = private_port(socket.SOCK_DGRAM)
    address = f"http://{HOST}:{http}"
    binding = f"atd\n2\nhttp://{HOST}:{model_port}/v1/chat/completions\nmock"
    env.update(HTTP_PORT=str(http), SIP_PORT=str(sip), SIP_ANSWER_DELAY_MS="0",
               RTP_MIN_PORT=str(media), RTP_MAX_PORT=str(media+11), ATD_GATEWAY_JAR=str(jar.resolve()),
               MJSIP_ATD_PORT=str(detector_port), MJSIP_SPEECH_PORT=str(speech_port),
               MJSIP_ATD_ALLOW_LOCAL_LLM="true", MJSIP_ATD_TEST_PIN=hashlib.sha256(binding.encode()).hexdigest())
    if playbook is not None:
        import json
        env.update(MJSIP_PLAYBOOK_DIR=str(db.directory / "playbooks"),
                   SPRING_APPLICATION_JSON=json.dumps({"gateway": playbook}))
    log = db.directory / "gateway.log"
    # 只有 Java 子进程加载本次新库的网关口令。管理脚本独立通过本次的 Unix socket 操作。
    with log.open("wb") as output:
        command = 'set -e; source "$1"; exec bash deploy/java-atd.sh'
        proc = subprocess.Popen(["bash", "-c", command, "atd-fault", str(db.directory / "mysql/gateway.env")],
                                cwd=ROOT, env=env, stdout=output, stderr=output)
        try:
            def ready():
                if proc.poll() is not None:
                    issues = [row for row in log.read_text(errors="ignore").splitlines()
                              if "Caused by:" in row and not any(word in row.lower() for word in
                              ("password", "token", "secret", "key", "credential"))]
                    raise RuntimeError("Java 网关启动失败，请检查测试制品和 JDK 21", issues[-2:])
                return startup_ready(address)

            wait_until(ready, "Java startup: /healthz and /actuator/health/readiness", 25)
            yield (HOST, sip), address, log
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=12)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=5)
