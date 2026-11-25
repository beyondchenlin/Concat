#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
import importlib.util
from pathlib import Path
import subprocess
import tempfile
import unittest

spec = importlib.util.spec_from_file_location("stats", Path(__file__).with_name("bkcut-upstream-stats.py"))
stats = importlib.util.module_from_spec(spec)
spec.loader.exec_module(stats)


class StatsTest(unittest.TestCase):
    def test_nul_paths_rename_binary(self):
        raw = b"M\0ordinary file\0R100\0old\tfile\0new\tfile\0A\0image.png\0"
        self.assertEqual(stats.parse_name_status(raw)[1], {"status": "R100", "paths": ["old\tfile", "new\tfile"]})
        result = stats.parse_numstat(b"2\t3\tordinary file\0" + b"0\t0\t\0old\tfile\0new\tfile\0" + b"-\t-\timage.png\0")
        self.assertEqual(result[("ordinary file",)]["additions"], 2)
        self.assertEqual(result[("old\tfile", "new\tfile")]["deletions"], 0)
        self.assertTrue(result[("image.png",)]["binary"])

    def test_invalid_preview_is_not_pass(self):
        with self.assertRaises(ValueError):
            stats.parse_preview(b"error\0", 128)
        with self.assertRaises(ValueError):
            stats.parse_preview(b"a" * 40 + b"\0\0", 1)
        self.assertEqual(stats.parse_preview(b"a" * 40 + b"\0", 0), ("a" * 40, []))

    def test_actual_three_way(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "repo"
            repo.mkdir()

            def git(*args):
                return subprocess.check_output(["git", "-C", str(repo), "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid", *args], stderr=subprocess.STDOUT).decode().strip()

            git("init", "-b", "base")
            (repo / "conflict.txt").write_text("base\n", encoding="utf-8")
            (repo / "old file.txt").write_text("rename unchanged\n", encoding="utf-8")
            (repo / "delete.txt").write_text("delete\n", encoding="utf-8")
            git("add", ".")
            git("commit", "-m", "base")
            base = git("rev-parse", "HEAD")
            git("switch", "-c", "own")
            (repo / "conflict.txt").write_text("own\n", encoding="utf-8")
            git("mv", "old file.txt", "new file.txt")
            git("rm", "delete.txt")
            git("add", ".")
            git("commit", "-m", "own")
            own = git("rev-parse", "HEAD")
            git("switch", "-c", "target", base)
            (repo / "conflict.txt").write_text("upstream\n", encoding="utf-8")
            (repo / "upstream.txt").write_text("new\n", encoding="utf-8")
            git("add", ".")
            git("commit", "-m", "target")
            target = git("rev-parse", "HEAD")
            result = stats.analyze(repo, own, target, root / "report")
            self.assertEqual(result["base"], base)
            self.assertEqual(result["exclusive_commits"], ["1", "1"])
            self.assertEqual(result["own_status"], {"M": 1, "D": 1, "R": 1})
            self.assertEqual(result["upstream_status"], {"M": 1, "A": 1})
            self.assertEqual(result["preview_exit"], 1)
            self.assertEqual(result["conflicts"], ["conflict.txt"])
            self.assertEqual(git("status", "--porcelain"), "")
            self.assertEqual(git("rev-parse", "HEAD"), target)
            clean = stats.analyze(repo, base, target, root / "clean")
            self.assertEqual(clean["preview_exit"], 0)
            self.assertEqual(clean["conflict_count"], 0)
            with self.assertRaises(FileExistsError):
                stats.analyze(repo, own, target, root / "report")


if __name__ == "__main__":
    unittest.main(verbosity=2)
