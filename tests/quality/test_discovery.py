"""小型副本运行真实测试入口，防止只检查总数或单层目录。"""

from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import textwrap
import unittest

from scripts.quality import discovery, runner
from scripts.quality.suites import ROOT, IncompleteBuild


class DiscoveryTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.deep = self.root / "tests/media/nested"
        self.deep.mkdir(parents=True)

    def test_nested_python_automatically_runs_and_removal_or_same_count_rename_fails(
        self,
    ):
        source = self.deep / "test_audio.py"
        plan = self.root / "required.tsv"
        plan.write_text("tests/media/nested/test_audio.py\tAudio.test_send\n")
        content = "import unittest\nclass Audio(unittest.TestCase):\n    def test_send(self): self.assertTrue(True)\n"
        source.write_text(content)
        with redirect_stdout(StringIO()), redirect_stderr(StringIO()):
            discovery.check(discovery.collect(runner.run, self.root), plan=plan)
            for wrong in (
                content.replace("(True)", "(False)"),
                content.replace("send", "skip"),
                "",
            ):
                source.write_text(wrong)
                with self.subTest(content=wrong), self.assertRaises(IncompleteBuild):
                    discovery.check(discovery.collect(runner.run, self.root), plan=plan)
            source.unlink()
            with self.assertRaises(IncompleteBuild):
                discovery.collect(runner.run, self.root)

    def test_browser_nested_failure_empty_file_and_removed_case_block_the_real_entry(
        self,
    ):
        tools = self.root / "tools"
        tools.mkdir()
        program = tools / "check-tests.mjs"
        shutil.copyfile(ROOT / "console/tools/check-tests.mjs", program)
        (self.root / "tests/required.tsv").write_text(
            "tests/media/nested/phone.test.mjs\tplay\n"
        )
        source = self.deep / "phone.test.mjs"
        valid = "import test from 'node:test'\ntest('play',()=>{})\n"
        source.write_text(valid)

        def check():
            return subprocess.run(
                ["node", str(program)],
                cwd=self.root,
                timeout=15,
                capture_output=True,
                text=True,
            )

        ok = check()
        self.assertEqual(0, ok.returncode, ok.stderr)
        extra = self.deep / "other.test.mjs"
        extra.write_text(
            valid.replace("play", "other").replace("=>{}", "=>{throw Error('nested')}")
        )
        self.assertNotEqual(0, check().returncode)
        extra.write_text(valid.replace("play", "other"))
        for wrong in (
            valid.replace("play", "different"),
            "",
            valid.replace("test(", "test.skip("),
        ):
            source.write_text(wrong)
            with self.subTest(source=wrong):
                failed = check()
                self.assertNotEqual(0, failed.returncode)
                if not wrong:
                    self.assertIn("phone.test.mjs", failed.stderr)
        source.unlink()
        self.assertNotEqual(0, check().returncode)

    def test_public_release_draft_branch_and_tag_arguments(self):
        workflow = (ROOT / ".github/workflows/release-draft.yml").read_text()
        block = textwrap.dedent(
            workflow.split("        run: |\n", 1)[1].split("      - uses:", 1)[0]
        )
        self.assertNotIn("${{", block)
        for kind, name in (("branch", "master"), ("tag", "v2026.12.30")):
            # 仅截取原工作流传给草稿生成器的参数，不访问 Git 远端。
            script = "function python() { printf '%s\\n' \"$@\"; }\n" + block
            args = subprocess.check_output(
                ["bash", "-e", "-c", script],
                cwd=self.root,
                timeout=10,
                env=dict(os.environ, GITHUB_REF_TYPE=kind, GITHUB_REF_NAME=name),
                text=True,
            ).splitlines()
            expected = [
                "-B",
                "-m",
                "scripts.contracts.changelog",
                "--from-public",
                ".",
                "--write",
            ]
            self.assertEqual(
                expected + (["--until", name] if kind == "tag" else []), args
            )
