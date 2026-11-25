# SPDX-License-Identifier: AGPL-3.0-or-later
import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location("inventory", Path(__file__).with_name("bkcut-brand-source-inventory.py"))
inventory = importlib.util.module_from_spec(spec)
spec.loader.exec_module(inventory)

class SourceBrandReviewTests(unittest.TestCase):
    def setUp(self):
        self.row = {"path": "ui/test.slint", "contextSha256": "a"*64}
        self.entry = {**self.row, "count": 1, "status": "approved_compat",
                      "reason": "exact technical fixture"}
    def evaluate(self, rows=None, entries=None):
        return inventory.evaluate([self.row] if rows is None else rows,
                                  {"contexts": [self.entry] if entries is None else entries})
    def test_exact_approved_context(self):
        self.assertTrue(self.evaluate()["sourceGatePassed"])
    def test_pending_is_not_release_approved(self):
        self.entry["status"] = "pending"
        result = self.evaluate()
        self.assertTrue(result["inventoryMatched"])
        self.assertFalse(result["sourceGatePassed"])
    def test_changed_or_new_or_duplicate_is_refused(self):
        for rows in ([{**self.row, "contextSha256": "b"*64}],
                     [self.row, self.row], [self.row, {"path": "other", "contextSha256": "a"*64}]):
            self.assertFalse(self.evaluate(rows=rows)["sourceGatePassed"])
    def test_stale_and_unreadable_are_refused(self):
        self.assertFalse(self.evaluate(rows=[])["sourceGatePassed"])
        self.assertFalse(self.evaluate(rows=[{"path": "ui/test.slint"}])["sourceGatePassed"])
    def test_malformed_or_duplicate_approval_is_refused(self):
        with self.assertRaises(ValueError):
            self.evaluate(entries=[self.entry, self.entry])
        with self.assertRaises(ValueError):
            self.evaluate(entries=[{**self.entry, "contextSha256": ""}])
        with self.assertRaises(ValueError):
            self.evaluate(entries=[{**self.entry, "reason": ""}])

if __name__ == "__main__":
    unittest.main()
