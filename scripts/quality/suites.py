"""按模块、测试类和测试方法核对清单。数量相同也不能替代不同的用例。"""

from __future__ import annotations

from collections import Counter
from hashlib import sha256
from pathlib import Path
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[2]
MODULES = {
    "llm": "components/llm",
    "voice-test-ws": "components/voice-test-ws",
    "gateway": ".",
}
PLAN = ROOT / "tests/quality/java-cases.tsv"
PROFILES = ("base", "media-engine")
JAR = Path("target/mjsip-media-gateway-0.1.0-SNAPSHOT.jar")
Cases = dict[str, list[str]]


class IncompleteBuild(ValueError):
    """验证数据不完整或与候选版本不匹配。"""


def digest(path: Path) -> str:
    if path.is_symlink() or not path.is_file():
        raise IncompleteBuild(f"缺少普通文件 {path.name}")
    with path.open("rb") as stream:
        value = sha256()
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            value.update(block)
        return value.hexdigest()


def reports(root: Path) -> Cases:
    result: Cases = {}
    for module, base in MODULES.items():
        folder = root / base / "target/surefire-reports"
        files = sorted(folder.glob("TEST-*.xml"))
        if not files:
            raise IncompleteBuild(f"{module} 没有测试报告")
        for path in files:
            suite = ElementTree.parse(path).getroot()
            name = suite.attrib["name"]
            key = f"{module}/{name}"
            if key in result or path.is_symlink() or path.name != f"TEST-{name}.xml":
                raise IncompleteBuild(f"测试报告重复或归属错误 {key}")
            if suite.tag != "testsuite" or any(
                int(suite.attrib[k]) != 0 for k in ("errors", "failures", "skipped")
            ):
                raise IncompleteBuild(f"有失败或未执行的测试 {key}")
            methods: list[str] = []
            for case in suite.findall("testcase"):
                method = case.attrib["name"]
                if (
                    case.attrib["classname"] != name
                    or not method
                    or "\n" in method
                    or "\t" in method
                    or any(
                        case.find(tag) is not None
                        for tag in ("error", "failure", "skipped")
                    )
                ):
                    raise IncompleteBuild(f"测试项有异常 {key}")
                methods.append(method)
            if (
                not methods
                or len(methods) != int(suite.attrib["tests"])
                or len(set(methods)) != len(methods)
            ):
                raise IncompleteBuild(f"实际测试项与报告不一致 {key}")
            result[key] = sorted(methods)
    return result


def flatten(cases: Cases) -> set[tuple[str, str]]:
    return {(suite, method) for suite, names in cases.items() for method in names}


def inventory(base: Cases, native: Cases, root: Path = ROOT) -> str:
    common = flatten(base)
    all_cases = flatten(native)
    if not common or not common < all_cases:
        raise IncompleteBuild("需要基础和包含额外原生用例的两套独立全量报告")
    for module, prefix in MODULES.items():
        sources = root / prefix / "src/test/java"
        expected = {
            f"{module}/" + ".".join(p.relative_to(sources).with_suffix("").parts)
            for p in sources.rglob("*.java")
            if p.name.endswith(("Test.java", "Tests.java", "TestCase.java"))
        }
        if not expected or expected - native.keys():
            raise IncompleteBuild(
                f"{module} 存在未发现的测试类 {sorted(expected - native.keys())}"
            )
    lines = ["scope\tsuite\tcase"]
    for entry in sorted(all_cases):
        suite, method = entry
        scope = "both" if entry in common else "media-engine"
        lines.append(f"{scope}\t{suite}\t{method}")
    return "\n".join(lines) + "\n"


def verify(profile: str, cases: Cases, plan: Path = PLAN) -> int:
    if profile not in PROFILES:
        raise IncompleteBuild(f"未知验证配置 {profile}")
    rows = plan.read_text(encoding="utf-8").splitlines()
    if not rows or rows[0] != "scope\tsuite\tcase":
        raise IncompleteBuild("测试清单格式错误")
    expected: set[tuple[str, str]] = set()
    known: set[tuple[str, str]] = set()
    for line in rows[1:]:
        scope, suite, method = line.split("\t")
        entry = (suite, method)
        if entry in known or scope not in {"both", "media-engine"} or not method:
            raise IncompleteBuild(f"清单重复或配置不合法 {suite}")
        known.add(entry)
        if scope in {"both", profile}:
            expected.add(entry)
    actual = flatten(cases)
    if actual != expected or not expected:
        missing = sorted(expected - actual)
        extra = sorted(actual - expected)
        raise IncompleteBuild(
            f"{profile} 缺少 {len(missing)} 项 {missing[:3]}，未登记 {len(extra)} 项 {extra[:3]}"
        )
    groups = Counter(s.split("/", 1)[0] for s, _ in expected)
    if set(groups) != MODULES.keys():
        raise IncompleteBuild("缺少必测模块")
    return len(expected)
