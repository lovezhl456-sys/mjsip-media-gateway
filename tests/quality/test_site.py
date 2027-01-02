"""从独立样本核验网页与对应 JAR 的版本关系、可重建性和回退。"""

import json
from pathlib import Path
import tempfile
import unittest
from zipfile import ZipFile

from scripts.quality import site
from scripts.quality.suites import IncompleteBuild


class SiteBundleTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.stage = self.root / site.ARTIFACTS
        for path in (
            "console/tools",
            "console/archive",
            "console/app",
            "console/styles",
            "docs/reference",
        ):
            (self.root / path).mkdir(parents=True)
        (self.root / site.ALLOW).write_text('["app","styles"]')
        (self.root / "console/index.html").write_text("<title>电话</title>")
        (self.root / "console/app/page.js").write_text("export const voice=true")
        (self.root / "console/styles/page.css").write_text("body { color: black }")
        (self.root / "console/archive/current.wav").write_bytes(b"synthetic")
        (self.root / "docs/reference/api.json").write_text("{}")

    def save(self, jar):
        return site.store(self.stage, site.built(self.root, "tree", jar))

    def test_rebuild_excludes_archive_and_can_restore_to_new_folder(self):
        first = self.save("jar")
        previous = (self.stage / site.PACKAGE).read_bytes()
        (self.root / "console/archive/current.wav").write_bytes(b"updated")
        self.assertEqual(first, self.save("jar"))
        site.verify(self.root, "tree", "jar", first)
        self.assertEqual(previous, (self.stage / site.PACKAGE).read_bytes())
        with ZipFile(self.stage / site.PACKAGE) as archive:
            self.assertEqual(
                ["app/page.js", "index.html", "styles/page.css"], archive.namelist()
            )
        dest = self.root / "recovery"
        self.assertEqual(3, site.restore(self.stage, first, dest))
        self.assertTrue((dest / "app/page.js").read_bytes().endswith(b"true"))
        with self.assertRaises(FileExistsError):
            site.restore(self.stage, first, dest)
        self.assertNotEqual(first, self.save("new-jar"))

    def test_source_contract_backend_or_artifact_drift_is_detected(self):
        first = self.save("jar")
        with self.assertRaises(IncompleteBuild):
            site.verify(self.root, "tree", "new-jar", first)
        for file in (
            "docs/reference/api.json",
            "console/app/page.js",
            "target/quality/console.json",
            "target/quality/console.zip",
        ):
            with self.subTest(file=file):
                path = self.root / file
                original = path.read_bytes()
                path.write_bytes(original + b" ")
                with self.assertRaises(IncompleteBuild):
                    site.verify(self.root, "tree", "jar", first)
                path.write_bytes(original)
        index = json.loads((self.stage / site.INDEX).read_text())
        self.assertNotIn("archive/current.wav", index["assets"])

    def test_partial_package_and_links_do_not_restore(self):
        first = self.save("jar")
        (self.stage / site.PACKAGE).write_bytes(b"incomplete")
        dest = self.root / "missing"
        with self.assertRaises(IncompleteBuild):
            site.restore(self.stage, first, dest)
        self.assertFalse(dest.exists())
        (self.root / "console/app/unexpected.js").symlink_to(
            self.root / "console/archive/current.wav"
        )
        with self.assertRaises(IncompleteBuild):
            self.save("jar")
