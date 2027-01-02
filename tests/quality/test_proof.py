"""不调用网络或发布器，核对构建和验收记录是否能相互替代。"""

from copy import deepcopy
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from scripts.quality import proof, runner, suites


class ReleaseProofTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.plan = self.root / "cases.tsv"
        self.plan.write_text(
            "scope\tsuite\tcase\nboth\tgateway/A\tone\nboth\tgateway/A\ttwo\n"
            "both\tllm/B\tone\nboth\tvoice-test-ws/C\tone\nmedia-engine\tgateway/Codec\tpcm\n"
        )
        self.native = {
            "gateway/A": ["one", "two"],
            "llm/B": ["one"],
            "voice-test-ws/C": ["one"],
            "gateway/Codec": ["pcm"],
        }
        self.base = {k: v for k, v in self.native.items() if k != "gateway/Codec"}
        self.record = dict(
            schema=1,
            tree="head",
            jar="digest",
            plan=suites.digest(self.plan),
            reports="xml",
            profiles={
                "base": proof.summary(self.base),
                "media-engine": proof.summary(self.native),
            },
            checks=dict.fromkeys(proof.CHECKS, "passed"),
            coverage={
                "covered": 80,
                "lines": 100,
                "branches_covered": 65,
                "branches": 100,
            },
        )

    def validate(self, record):
        proof.validate(record, "head", "digest", "xml", self.plan)

    def test_binding_to_tests_source_jar_reports_and_all_phases(self):
        self.validate(self.record)
        for key in ("tree", "jar", "plan", "reports"):
            with self.subTest(key=key), self.assertRaises(suites.IncompleteBuild):
                self.validate({**self.record, key: "other"})
        for step in proof.CHECKS:
            record = deepcopy(self.record)
            del record["checks"][step]
            with self.subTest(step=step), self.assertRaises(suites.IncompleteBuild):
                self.validate(record)
        with self.assertRaises(suites.IncompleteBuild):
            self.validate(
                {**self.record, "profiles": {"base": proof.summary(self.base)}}
            )
        with self.assertRaises(suites.IncompleteBuild):
            self.validate(
                {**self.record, "coverage": {**self.record["coverage"], "covered": 69}}
            )
        with self.assertRaises(suites.IncompleteBuild):
            self.validate(
                {
                    **self.record,
                    "coverage": {**self.record["coverage"], "branches_covered": 59},
                }
            )

    def test_omitting_a_control_scenario_cannot_pass_with_empty_or_partial_evidence(self):
        from scripts.quality import calls

        self.assertTrue(set(calls.SCENARIOS) | {"playbooks-browser"} <= set(proof.CHECKS))
        for label in calls.SCENARIOS:
            with self.subTest(label=label), self.assertRaises(suites.IncompleteBuild):
                calls.verify(label, "done")
        partial = '{"plugin-controls":{"observations":[],"recoveries":[]}}'
        with self.assertRaises(suites.IncompleteBuild):
            calls.verify("plugin-controls", partial)
        with self.assertRaises(suites.IncompleteBuild):
            calls.verify("transfer", '{"transfer":{"attempts":2,"legs":3,"remaining":0}}')

    def test_dual_clock_requires_every_packet_length_and_audio_after_rejection(self):
        basic = [dict(codec=c, packetMs=ms) for c in ("PCMA", "PCMU") for ms in (10, 20, 30, 40)]
        mixed = [dict(mixed=r["codec"], packetMs=r["packetMs"], markers=[12, 12], released=True,
                      refreshes=2, rejected=1, dtmf=1) for r in basic if r["packetMs"] != 20]
        for rows in (mixed[:-1], mixed[:-1] + mixed[:1], [dict(mixed[0], markers=[12, 0]), *mixed[1:]]):
            log = "\n".join(json.dumps(r) for r in [*basic, {"mediaMoves": 1}, *rows])
            with self.subTest(rows=rows), patch.object(runner, "run", return_value=log):
                with self.assertRaisesRegex(suites.IncompleteBuild, "混合编码"):
                    runner.loopback("interop")

    def test_equal_count_is_not_equal_coverage(self):
        self.assertEqual(suites.verify("base", self.base, self.plan), 4)
        self.assertEqual(suites.verify("media-engine", self.native, self.plan), 5)
        for subset in (["one"], ["two", "substitute"], []):
            with self.subTest(subset=subset), self.assertRaises(suites.IncompleteBuild):
                suites.verify("base", {**self.base, "gateway/A": subset}, self.plan)
        with self.assertRaises(suites.IncompleteBuild):
            suites.verify("media-engine", self.base, self.plan)

    def test_removed_production_suite_is_detected(self):
        for module in suites.MODULES.values():
            folder = self.root / module / "src/test/java"
            folder.mkdir(parents=True)
            (folder / "RequiredTest.java").touch()
        with self.assertRaisesRegex(suites.IncompleteBuild, "RequiredTest"):
            suites.inventory(self.base, self.native, self.root)

    def test_missing_archive_or_empty_test_output_blocks_delivery(self):
        for output in (
            "",
            "# tests 2\n# skipped 1\n# cancelled 0\n# todo 0\n# fail 0\n",
        ):
            with (
                patch.object(runner, "run", return_value=output),
                self.assertRaises(suites.IncompleteBuild),
            ):
                runner.console_tests()

    def test_missing_reports_and_skipped_test_fail_even_when_totals_are_green(self):
        with self.assertRaises(suites.IncompleteBuild):
            suites.reports(self.root)
        for folder in suites.MODULES.values():
            reports = self.root / folder / "target/surefire-reports"
            reports.mkdir(parents=True)
            (reports / "TEST-T.xml").write_text(
                '<testsuite name="T" tests="1" failures="0" errors="0" skipped="0">'
                '<testcase name="ok" classname="T"/></testsuite>'
            )
        self.assertEqual(len(suites.reports(self.root)), 3)
        (reports / "TEST-T.xml").write_text(
            '<testsuite name="T" tests="1" failures="0" errors="0" skipped="0">'
            '<testcase name="ok" classname="T"><skipped/></testcase></testsuite>'
        )
        with self.assertRaises(suites.IncompleteBuild):
            suites.reports(self.root)
