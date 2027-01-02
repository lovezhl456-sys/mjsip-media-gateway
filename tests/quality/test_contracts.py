import json
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from scripts.contracts import changelog, reference
from scripts.quality import proof
from scripts.quality.suites import IncompleteBuild


class ContractsTest(unittest.TestCase):
    def test_renaming_a_route_or_wire_key_is_detected_without_editing_checkout(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            sources = Path("src/main/java")
            shutil.copytree(reference.ROOT / sources, root / sources)
            controller = root / sources / "com/remond/speechgateway/web/SessionController.java"
            text = controller.read_text()
            controller.write_text(text.replace("/{id}/interrupt", "/{id}/review-changed")
                                  .replace('"remote_rtp_address"', '"renamed_rtp"'))
            gateway = controller.parents[1]
            desk = gateway / "operations/CallDesk.java"
            desk.write_text(desk.read_text().replace("required=true) long expectedRevision",
                                                     "required=false) long expectedRevision"))
            response = gateway / "protocol/GenerationChangedEvent.java"
            response.write_text(response.read_text().replace('"session_id"', '"changed_id"'))
            surface = subprocess.check_output(
                ["java", "-Dfile.encoding=UTF-8", str(reference.ROOT / "scripts/contracts/ApiSurface.java")],
                cwd=root, timeout=90, text=True)
            data = reference.collect(surface)
            self.assertIn("/v1/sessions/{id}/review-changed", {e["path"] for e in data["routes"]})
            self.assertIn("renamed_rtp", data["schemas"]["SessionController.CreateSessionRequest"]["fields"])
            current = json.loads((reference.ROOT / "docs/reference/api.json").read_text())
            self.assertIn("expectedRevision long（必填）", current["schemas"]["CallDesk.Target"]["fields"])
            self.assertNotIn("（必填）", data["schemas"]["CallDesk.Target"]["fields"])
            self.assertIn("changed_id", data["schemas"]["GenerationChangedEvent"]["fields"])
            self.assertIn("session_id", current["schemas"]["GenerationChangedEvent"]["fields"])
            self.assertEqual(next(r["result"] for r in current["routes"] if r["path"].endswith("/{id}/interrupt")),
                             "GenerationChangedEvent")
            for path, content in reference.render(data).items():
                with self.subTest(path=path), self.assertRaisesRegex(ValueError, "与源码不符"):
                    reference.check_or_write({path: content}, False)

    def test_legacy_transcript_and_command_sets_are_visible(self):
        data = json.loads((reference.ROOT / "docs/reference/api.json").read_text())
        fields = data["schemas"][data["events"]["transcript"]]["fields"]
        for name in ["sessionId", "session_id"]:
            self.assertIn(name, fields)
        self.assertIn("unbridge", data["actions"])
        self.assertIn("restore", data["operations"])

    def test_public_history_rejects_private_repository_and_foreign_root(self):
        with patch.object(changelog, "git", return_value="https://github.com/example/private"):
            with self.assertRaisesRegex(ValueError, "公开仓库"):
                changelog.public_history(Path("."))
        with patch.object(changelog, "git", side_effect=[changelog.URL, "v2026.12.30", "a"*40, "b"*40]):
            with self.assertRaisesRegex(ValueError, "根提交"):
                changelog.public_history(Path("."))

    def test_private_summary_only_exports_counts_and_display_names(self):
        with patch.object(changelog, "git", side_effect=["feat: hidden subject\nfix(api): internal", "1\tdemo"]):
            stats, names = changelog.summary(Path("."), "HEAD")
        self.assertEqual(stats, {"新增": 1, "修复": 1})
        self.assertEqual(names, ["demo"])
        with patch.object(changelog, "git", side_effect=["feat: private", "1\tname@example.com"]):
            with self.assertRaises(ValueError):
                changelog.summary(Path("."), "HEAD")

    def test_release_rejects_a_changed_or_missing_draft(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            (root / proof.PROOF).parent.mkdir(parents=True)
            (root / proof.PROOF).write_text('{"notes":"old"}')
            for exists in (False, True):
                if exists:
                    (root / proof.NOTES).write_text("different")
                with self.assertRaisesRegex(IncompleteBuild, "候选说明"):
                    proof.verify_release(root)
