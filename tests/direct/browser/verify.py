"""用实际拨测页、SIP.js 与本机 MOSS 协议夹具验证 Java 直连，不读取外部模型配置。"""
from contextlib import ExitStack
from pathlib import Path
import json
import os
import secrets
import shutil
import socket
import subprocess as sp
import sys
import tempfile
import time
from urllib.request import build_opener, ProxyHandler

gateway = Path(__file__).resolve().parents[3]
web = Path(os.environ.get('CALL_TEST_ROOT', gateway.parent/'mjsip-call-test'))/'site'
installed = gateway/'target/direct/mjsip-media-gateway-direct.jar'
jar = Path(os.environ.get('DIRECT_JAR',installed if installed.is_file()
                           else gateway/'target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar'))
http = build_opener(ProxyHandler({}))
base = 'http://127.0.0.1:18278'


def get(url):
    with http.open(url,timeout=1) as resp:
        return json.load(resp)


def wait(condition,limit=12):
    end=time.monotonic()+limit
    while time.monotonic()<end:
        try:
            if condition():return
        except OSError:pass
        time.sleep(.08)
    raise AssertionError('timeout waiting for local fixture')


def run(work,cases):
    unknown = set(cases) - {'keys','captions','page','seat','peer','portal','load','rtc'}
    if unknown:
        raise ValueError(f'未知直连测试 {sorted(unknown)}')
    env={k:os.environ[k] for k in ('HOME','JAVA_HOME','LANG','PATH','TMPDIR','PW','BROWSER_BIN') if k in os.environ}
    if os.getenv("MJSIP_TEST_MEDIA_ENGINE")=="1":
        env["MJSIP_TEST_MEDIA_ENGINE"]="1"
        env["JAVA_TOOL_OPTIONS"]="-Dmjsip.media.codecs=true -Dmjsip.media.adaptive=true -Dmjsip.media.frontend=balanced"
    env.update(NO_PROXY='127.0.0.1,localhost',LAB_WORK=str(work))
    tcp = [18278]
    udp = [15978,*range(47300,47340)]
    if 'peer' in cases:
        tcp.append(18431)
        udp.extend([15972,*range(47400,47440)])
    for kind,ports in [(socket.SOCK_STREAM,tcp),(socket.SOCK_DGRAM,udp)]:
        for port in ports:
            with socket.socket(socket.AF_INET,kind) as sock:
                if kind==socket.SOCK_STREAM:sock.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1)
                sock.bind(('127.0.0.1',port))
                if kind==socket.SOCK_STREAM:sock.listen(1)
    assert (web/'index.html').is_file() and jar.is_file()
    with ExitStack() as stack:
        def start(name,command, *, extra=None):
            log=stack.enter_context((work/(name+'.log')).open('wb'))
            child=sp.Popen(command,cwd=work,env=env if extra is None else {**env, **extra},stdout=log,stderr=log)
            def stop():
                if child.poll() is None:
                    child.terminate()
                    try:child.wait(8)
                    except sp.TimeoutExpired:child.kill();child.wait()
            stack.callback(stop)
            return child
        portfile=work/'moss.port'
        start('fixture',[sys.executable,'-B',str(gateway/'tests/media/moss_fixture.py'),str(portfile)])
        wait(lambda:portfile.is_file() and portfile.read_text().isdigit())
        port=portfile.read_text()
        env.update(MOSS_API_KEY='fixture-moss',MOSS_VOICE_ID='fixture-voice',
                   MOSS_MODEL='moss-live-1.0',MOSS_MAX_CONNECTIONS='3',
                   MOSS_REALTIME_URL=f'ws://127.0.0.1:{port}/v1/realtime',
                   MOSS_INTERPRET_URL=f'ws://127.0.0.1:{port}/v1/realtime/interpret',
                   HTTP_PORT='18278',SIP_PORT='15978',RTP_MIN_PORT='47300',RTP_MAX_PORT='47339')
        for args in (['genpkey','-algorithm','EC','-pkeyopt','ec_paramgen_curve:prime256v1','-pkeyopt','ec_param_enc:named_curve','-out','key.pem'],
                     ['req','-new','-x509','-key','key.pem','-days','1','-sha256','-subj','/CN=127.0.0.1','-out','cert.pem']):
            sp.run(['openssl',*args],cwd=work,env=env,check=True)
        # 仅挂载仓库的公开资源。证书、录音和验收输出不在静态目录。
        www=work/'web'
        www.mkdir()
        def excluded(directory, names):
            return [name for name in names if name.startswith('.') or (Path(directory)/name).is_symlink()]
        shutil.copytree(web,www/'mjsip-call-test',ignore=excluded)
        if 'load' in cases:
            env['SIPJS']=str(www/'mjsip-call-test/vendor/sip-0.21.1.min.js')
            env['RTC_LOAD']=os.getenv('RTC_LOAD','8')
            env['RTC_SECONDS']=os.getenv('RTC_SECONDS','30')
            if not (1<=int(env['RTC_LOAD'])<=12 and 10<=int(env['RTC_SECONDS'])<=1800):
                raise ValueError('并发限 1 至 12 路，持续时间限 10 至 1800 秒')
        shutil.copyfile(jar,work/'test.jar')
        stack.callback((work/'test.jar').unlink,missing_ok=True)
        cmd=['java','-Xmx360m','-XX:ActiveProcessorCount=4','-jar',str(work/'test.jar'),
             '--gateway.direct.enabled=true','--gateway.direct.workbench=true',
             '--gateway.direct.certificate=cert.pem','--gateway.direct.key=key.pem',
             '--gateway.direct.browser-routes=9901,9904,9905',
             '--gateway.routing.routes[9901].mode=local-echo',
             '--gateway.routing.routes[9904].mode=external',
             '--gateway.routing.routes[9905].mode=moss-interpret',
             '--gateway.routing.routes[9905].idle-keepalive=true',
             '--spring.web.resources.static-locations=file:./web/']
        if "rtc" in cases:
            for assets in ("app","domain","control"):
                shutil.copytree(gateway/"console"/assets,www/assets,ignore=excluded)
            cmd.extend(["--gateway.voice-test.enabled=true","--gateway.voice-test.console-port=18278",
                        "--gateway.operations.directory="+str(work/"operations")])
        if 'seat' in cases:
            cmd.extend(['--gateway.direct.control-enabled=true','--gateway.direct.web-seats=7001,7002',
                        '--gateway.direct.assistance-seat=7001','--gateway.direct.bridge-route=9902',
                        '--gateway.routing.routes[9902].mode=external'])
            env.update(GATEWAY_DIRECT_CONTROL_TOKEN=secrets.token_hex(32),
                       GATEWAY_DIRECT_AGENT_KEY_7001=secrets.token_hex(32),
                       GATEWAY_DIRECT_AGENT_KEY_7002=secrets.token_hex(32))
        if 'peer' in cases:
            # 固定回环配置，不读取用户的常驻分机、上游地址和录音目录。
            (work/'peer.toml').write_text("""addr = "127.0.0.1"
external_ip = "127.0.0.1"
http_addr = "127.0.0.1:18431"
udp_port = 15972
codecs = ["pcmu", "pcma"]
rtp_bind_ip = "127.0.0.1"
rtp_start_port = 47400
rtp_end_port = 47439
media_cache_path = ".local/media-cache"
[handler]
type = "local_voice"
[recording]
enabled = false
auto_start = false
[callrecord]
type = "local"
root = ".local/cdr"
""")
            stack.callback((work/'peer.toml').unlink, missing_ok=True)
            (work/'.local').mkdir()
            env.update(ACTIVE_CALL_LOCAL_RTP='1',ACTIVE_CALL_NATIVE_OUTBOX=str(work/'.local/native'))
            active=start('active',[os.environ['ACTIVE_CALL_BIN'],'--conf','peer.toml'])
            wait(lambda:active.poll()!=None or get('http://127.0.0.1:18431/healthz'))
            if active.poll()!=None:raise RuntimeError('Active Call startup failed')
            cmd.remove('--gateway.direct.browser-routes=9901,9904,9905')
            cmd.extend(['--gateway.direct.active-call-enabled=true','--gateway.direct.active-call-port=15972',
                        '--gateway.direct.active-routes=9921','--gateway.direct.browser-routes=9901,9904,9905,9921',
                        '--gateway.routing.routes[9921].mode=external','--gateway.routing.routes[9921].sample-rate=8000'])
        private={}
        # 中继必须是独立回环测试服务。密钥只传给 Java，不进入浏览器子进程或命令行。
        if os.getenv("RTC_TEST_TURN_PORT"):
            port_number=int(os.environ["RTC_TEST_TURN_PORT"])
            if not set(cases).issubset({"load","rtc"}) or not 1024<=port_number<=65535:
                raise ValueError("中继测试只能使用 load、rtc 和非特权回环端口")
            private["MJSIP_TURN_SECRET"]=os.environ["RTC_TEST_TURN_SECRET"]
            cmd.extend(["--gateway.ice.mode=relay",f"--gateway.ice.turn=turn:127.0.0.1:{port_number}?transport=udp"])
            env["RTC_RELAY_REQUIRED"]="1"
        # 让 macOS 的自检与受管程序使用同一套系统工具，避免开发机上的 OpenSSL 掩盖兼容性错误。
        if 'rtc' in cases and sys.platform=='darwin':
            cmd[0]=str(Path(shutil.which('java',path=env['PATH'])).resolve())
            private['PATH']='/usr/bin:/bin:/usr/sbin:/sbin'
        java=start('gateway',cmd,extra=private)
        # 冷启动和浏览器握手分开计时，建呼、收包与回收断言保持独立。
        wait(lambda:java.poll()!=None or get(base+'/direct/status')['accepting'],limit=40)
        if java.poll()!=None:raise RuntimeError('网关启动失败')
        for case in cases:
            script={'seat':'seat.cjs','load':'load.cjs','rtc':'rtc.cjs'}.get(case,'probe.cjs')
            timeout=90+int(env['RTC_SECONDS']) if case=='load' else 120
            sp.run(['node',str(Path(__file__).with_name(script)),case],
                   cwd=work,env=env,timeout=timeout,check=True)
            wait(lambda:not get(base+'/v1/sessions') and get(base+'/direct/status')['freeMediaSlots']==20)
            if case=='peer':
                wait(lambda:not get('http://127.0.0.1:18431/v1/sessions'))
            print(case,'PASS',flush=True)
        evidence=get(f'http://127.0.0.1:{port}/evidence')
        assert not evidence.get('fixture_protocol_error')
        (work/'moss.json').write_text(json.dumps(evidence))


if __name__=='__main__':
    if not __debug__:raise SystemExit('请启用断言')
    os.umask(0o077)
    with tempfile.TemporaryDirectory(prefix='direct-tests-') as temp:
        work=Path(os.environ.get('BROWSER_EVIDENCE',temp)).resolve()
        if 'BROWSER_EVIDENCE' in os.environ:work.mkdir(parents=True,exist_ok=False)
        try:run(work,sys.argv[1:] or ['keys','captions','page'])
        finally:
            for path in ('cert.pem','key.pem'):(work/path).unlink(missing_ok=True)
