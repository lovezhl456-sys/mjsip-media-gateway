"""验证两段续说的提交、实收和不可比条件。"""
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from score_pairs import compare


class TurnPairTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        for arm in ("off", "guard"):
            (self.root / arm).mkdir()
            self.case(arm)

    def case(self, arm, **extra):
        path = self.root / arm / f"test-{arm}-PCMA.json"
        wav = path.with_suffix(".wav")
        wav.write_bytes(b"synthetic")
        data = dict(name="test", arm=arm, codec="PCMA", released=True, session_started=True,
                    failures=[], rejected_packets=0, gaps=0, wav=wav.name, wav_sha256=hashlib.sha256(wav.read_bytes()).hexdigest(),
                    input="f"*64, encoded_sha256="a"*64, manifest_sha256="b"*64,
                    window_ms=8000, cue=2000, end=3000, first_utterance_end_ms=1100,
                    followup_start_ms=2040, followup_end_ms=2930, commits=1,
                    probes=[dict(kind="commit_final", rx=3400, in_window=True)],
                    received=[[3600, 4100]], issues=["missing_followup_commit"],
                    checks={"/healthz": 200, "/actuator/health": 200, "/actuator/prometheus": 200})
        data.update(extra)
        path.write_text(json.dumps(data), encoding="utf-8")

    def pair(self):
        return compare(self.root, "off", "guard", ["test"])

    def test_corrected_commit_does_not_hide_an_actual_interruption(self):
        self.case("off", commits=2, probes=[dict(kind="commit_draft", rx=1850, in_window=True),
                  dict(kind="commit_final", rx=3150, in_window=True)], received=[[2500, 2630], [3400, 6100]])
        result = self.pair()
        self.assertEqual(result["summary"]["baseline"]["early_voices"], 1)
        self.assertEqual(result["summary"]["baseline"]["multiple"], 1)
        self.assertEqual(result["summary"]["candidate"]["early_voices"], 0)
        self.assertIsNone(result["median_voice_delta_ms"])

    def test_missing_voice_and_early_commit_are_different(self):
        self.case("guard", received=[], probes=[dict(kind="commit_final", rx=2100, in_window=True)])
        summary = self.pair()["summary"]["candidate"]
        self.assertEqual((summary["missing_audio"], summary["early_commits"], summary["early_voices"]), (1, 1, 0))

    def test_only_comparable_pairs_count_towards_latency(self):
        self.case("guard", received=[[3640, 5000]], probes=[dict(kind="commit_final", rx=3400, in_window=True),
                  dict(kind="commit_final", rx=8400, in_window=False)])
        self.assertEqual(self.pair()["median_voice_delta_ms"], 40)

    def test_reject_incomplete_or_unmatched_calls(self):
        for bad in (dict(input="c"*64), dict(manifest_sha256="d"*64), dict(released=False), dict(gaps=1),
                    dict(commits=0), dict(rejected_packets=1), dict(wav_sha256="0"*64), dict(followup_end_ms=None)):
            with self.subTest(bad=bad):
                self.case("guard", **bad)
                with self.assertRaises(ValueError):
                    self.pair()

    def test_missing_or_duplicate_case_fails_closed(self):
        for keys in (["nope"], ["test", "test"], ["../test"]):
            with self.assertRaises(ValueError):
                compare(self.root, "off", "guard", keys)
