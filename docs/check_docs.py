"""校验语音中控文档中的链接、两种架构图和部署参数，不启动服务。"""
from collections import Counter
import json
from html.parser import HTMLParser
from pathlib import Path
import re
import shutil
import sys
import subprocess
from urllib.parse import unquote, urlsplit

DOCS = Path(__file__).resolve().parent
ROOT = DOCS.parent
ARCH = DOCS / 'architecture'
DEPLOY = DOCS / 'deployment'


def check(ok, message):
    if not ok:
        raise SystemExit(message)


class Diagram(HTMLParser):
    def __init__(self):
        super().__init__()
        self.ids = set()
        self.links = []
        self.arrows = 0
        self.labels = []
        self.await_label = False
        self.in_text = False

    def handle_starttag(self, tag, attrs):
        values = dict(attrs)
        if 'id' in values:
            self.ids.add(values['id'])
        if tag == 'a':
            self.links.append(values['href'])
        if 'marker-end' in values:
            self.arrows += 1
            self.await_label = True
        if tag == 'text':
            self.in_text = True

    def handle_data(self, data):
        if self.in_text and self.await_label:
            self.labels.append(data.strip())
            self.await_label = False

    def handle_endtag(self, tag):
        if tag == 'text':
            self.in_text = False


def check_diagram():
    page = (ARCH / 'java-atd.html').read_text(encoding='utf-8')
    graph = (ARCH / 'README.md').read_text(encoding='utf-8')
    view = Diagram()
    view.feed(page)
    edges = re.findall(r'^\s*\w+\s+(?:-->|-\.->)\|([^|]+)\|', graph, re.M)
    rows = re.findall(r'<th scope="row">[^<]+ → [^<]+</th><td>([^<]+)</td>', page)
    check(edges and len(edges) == view.arrows, '架构图连线数量不一致')
    check(Counter(edges) == Counter(view.labels) == Counter(rows),
          'Mermaid、横版图和源码表的连线标签不一致')
    for url in view.links:
        check(url.startswith('#') and url[1:] in view.ids, '横版图锚点失效 ' + url)
    return len(edges)


def check_examples():
    # 对 Markdown 中的协议示例和命令只解析语法，不运行服务。
    examples: Counter[str] = Counter()
    parser = shutil.which('bash')
    for page in [DOCS / 'atd-cascade.md', DOCS / 'playbooks.md', DOCS / 'direct-local.md',
                 DOCS / 'direct-relay.md', DEPLOY / 'README.md', DEPLOY / 'java-control.md', DEPLOY / 'optional-media.md', DEPLOY / 'experience.md',
                 DEPLOY / 'ten-turn.md', DEPLOY / 'caller-evidence.md', DEPLOY / 'voice-test.md', DOCS / 'verification/README.md']:
        content = page.read_text(encoding='utf-8')
        for _, language, body in re.findall(
                r'^(```|~~~)(json|bash)\n(.*?)^\1[ \t]*$', content, re.M | re.S):
            examples[language] += 1
            if language == 'json':
                message = json.loads(body)
                check(isinstance(message, dict) and message.get('type'),
                      f'{page.name} 协议示例需要消息类型')
            elif parser:
                subprocess.run([parser, '-n'], input=body, text=True, check=True)
    check(examples['json'] and examples['bash'], '缺少接口或命令示例')
    if not parser:
        print('当前环境无 Bash，跳过示例语法检查')


def check_links():
    count = 0
    pages = sorted(DOCS.rglob('*.md'))
    for page in [*pages, ROOT / 'README.md', ROOT / 'AGENTS.md', ROOT / 'CHANGELOG.md']:
        text = page.read_text(encoding='utf-8')
        check(not re.search(r'\\n#{1,6} ', text), f'{page.name} 标题前有未展开的换行符')
        for href in re.findall(r'\]\(([^)\n]+)\)', text):
            if page.parent == ROOT and not href.startswith('docs/'):
                continue
            url = urlsplit(href)
            if url.scheme in ('https', 'http') or not url.path:
                continue
            dest = (page.parent / unquote(url.path)).resolve()
            check(ROOT in dest.parents and dest.is_file(), f'{page.name} 链接失效 {href}')
            count += 1
    return count


def check_deployment():
    guide = (DEPLOY / 'README.md').read_text(encoding='utf-8')
    params = set()
    java = ROOT / 'src/main/java/com/remond/speechgateway/provider/atd/AtdSpeechCall.java'
    features = java.parent / 'TurnFeatures.java'
    source = features.read_text(encoding='utf-8') if java.is_file() else None
    if source is not None:
        check('System.getenv(), Boolean::getBoolean' in source, '每通启动配置未绑定 JVM 参数来源')
    config = (DEPLOY / 'configuration.md').read_text(encoding='utf-8')
    for name in ('p0.args', 'reply.args'):
        check('@docs/deployment/' + name in guide, name + ' 缺少用法')
        lines = (DEPLOY / name).read_text(encoding='utf-8').splitlines()
        check(lines, name + ' 为空')
        for line in lines:
            value = re.fullmatch(r'-D(mjsip\.atd\.[a-zA-Z0-9]+)=true', line)
            if value is None or line in params:
                raise SystemExit('非法或重复的 JVM 参数 ' + line)
            check('`' + value[1] + '`' in config, '配置索引未说明 ' + line)
            if source is not None:
                check('flags.test("' + value[1] + '")' in source, '中控未读取 ' + line)
            params.add(line)
    # 独立选项允许逐个对照。核对入口和索引，并避免它们被现有参数组合隐式打开。
    launch = (DEPLOY / 'java-control.md').read_text(encoding='utf-8')
    extra = {'firstQuestion': features, 'measuredEnd': features, 'responsivePause': features,
             'localAck': features, 'contextFocus': features, 'trimFirst': features, 'idleCatchUp': java,
             'dualTurn': java.parent / 'TurnMode.java',
             'dynamicEnd': features,
             'bargeGuard': java.parent / 'OverlapFloor.java',
             'previewHead': java.parent / 'control' / 'ReplyController.java',
             'freshTail': java.parent / 'control' / 'JavaSpeechController.java'}
    for key, entry in extra.items():
        flag = 'mjsip.atd.' + key
        arg = '-D' + flag + '=true'
        check(arg not in params, '独立开关进入组合参数 ' + arg)
        check('`' + flag + '`' in config and '`' + arg + '`' in launch, '独立参数缺少配置或启动说明 ' + arg)
        if source is not None:
            method = 'flags.test' if entry == features else 'Boolean.getBoolean'
            check(method + '("' + flag + '")' in entry.read_text(encoding='utf-8'), 'Java 未读取 ' + arg)
        params.add(arg)
    # 工程组合独立审核。首问提前准备沿用当前模型与授权，不引入新路由、短答或本机模型开关。
    expected = {'tailCheck','confirmedEnd','measuredEnd','dynamicEnd','previewHead',
                'trimFirst','responsivePause','bargeGuard','contextFocus','focusAfterAudio','firstQuestion','idleCatchUp','dualTurn'}
    bundle = (DEPLOY / 'experience.args').read_text(encoding='utf-8').splitlines()
    check(len(bundle)==len(expected) and set(bundle)=={'-Dmjsip.atd.'+k+'=true' for k in expected},
          '电话体验参数缺失、重复或超出范围')
    check('@docs/deployment/experience.args' in guide, '缺少电话体验用法')
    if source is None:
        print('检出内容不含直连扩展源码，跳过 Java 参数读取检查')
    return len(params)


if __name__ == '__main__':
    check_examples()
    for module in ('reference', 'changelog'):
        subprocess.run([sys.executable, '-B', '-m', 'scripts.contracts.' + module], cwd=ROOT, check=True)
    print(f'文档核验通过，{check_links()} 个仓内链接，'
          f'{check_diagram()} 条架构连线，{check_deployment()} 个 JVM 参数。')
