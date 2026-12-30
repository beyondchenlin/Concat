# SPDX-License-Identifier: AGPL-3.0-or-later
from pathlib import Path
import json
import tempfile
import unittest

import bkcut_workbench_snapshot as backup


class OfflineBackup(unittest.TestCase):
    def setUp(self):
        home = tempfile.TemporaryDirectory()
        self.addCleanup(home.cleanup)
        self.root = Path(home.name)
        self.asset = self.root / "media" / "图集" / "001.jpg"
        self.asset.parent.mkdir(parents=True)
        self.asset.write_bytes(b"first")
        self.project = self.root / "projects"
        self.project.mkdir()
        (self.project / "empty").mkdir()
        (self.project / "project.concat").write_bytes(b"example")
        self.snapshot = self.root / "snapshot"

    def test_restore_to_new_tree_keeps_bytes_after_old_writer_deletes_media(self):
        backup.capture(self.snapshot, [self.asset.parents[1], self.project])
        self.asset.unlink()
        trial = self.root / "trial"
        backup.restore(self.snapshot, trial)
        self.assertEqual((trial / "files/0/图集/001.jpg").read_bytes(), b"first")
        self.assertTrue((trial / "files/1/empty").is_dir())
        self.assertFalse(self.asset.exists())
        with self.assertRaises(FileExistsError):
            backup.restore(self.snapshot, trial)
        with self.assertRaises(ValueError):
            backup.restore(self.snapshot, self.project / "trial")

    def test_source_mapping_is_required_before_restoring(self):
        backup.capture(self.snapshot, [self.project])
        path = self.snapshot / "manifest.json"
        data = json.loads(path.read_text(encoding="utf-8"))
        del data["sources"]
        for roots in [None, [], ["relative"], [str(self.project)] * 2]:
            if roots is not None:
                data["sources"] = roots
            path.write_text(json.dumps(data), encoding="utf-8")
            with self.assertRaises(ValueError):
                backup.verify(self.snapshot)

    def test_tamper_blocks_restore_and_sources_cannot_contain_backup(self):
        with self.assertRaises(ValueError):
            backup.capture(self.project / "snap", [self.project])
        backup.capture(self.snapshot, [self.project])
        (self.snapshot / "files/0/project.concat").write_bytes(b"changed")
        with self.assertRaises(ValueError):
            backup.restore(self.snapshot, self.root / "trial")
        self.assertFalse((self.root / "trial").exists())


if __name__ == "__main__":
    unittest.main()
