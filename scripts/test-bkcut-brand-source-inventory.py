# SPDX-License-Identifier: AGPL-3.0-or-later
import importlib.util
import re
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
    def test_upstream_store_template_is_not_a_product_packaging_job(self):
        # The Store template and executable aliases are upstream compatibility entries.
        # Review that decision again if the job graph or its repository guard changes.
        workflow = Path(__file__).resolve().parents[1] / ".github/workflows/store.yml"
        jobs = workflow.read_text(encoding="utf-8").split("\njobs:\n", 1)[1]
        self.assertEqual(re.findall(r"^  (\S+):", jobs, re.M), ["package"])
        conditions = re.findall(r"^    if: (.+)$", jobs, re.M)
        self.assertEqual(conditions, ["github.repository == 'jub0t/Concat'"])

    def test_shared_rust_scope_includes_core_but_not_vendor(self):
        self.assertEqual(inventory.scope("src/crates/concat-worker/src/lib.rs"), "shared-rust")
        self.assertEqual(inventory.scope("src/crates/concat-api/src/contract.rs"), "shared-rust")
        self.assertIsNone(inventory.scope("src/crates/concat-x/src/third_party/file.rs"))

    def test_rust_multiline_literals_and_comments(self):
        source = "\n".join([
            "// Concat is only a comment",
            "/* nested /* Concat */ comment */",
            "let ordinary = \"first line",
            "Concat is visible\";",
            "let raw = r##\"a // quote",
            "BK CAT is visible\"##;",
            "let char = '\"';",
            "let borrow: &'static str = \"concat.json\";",
            "let escaped = \"quote: \\\" // Concat\";",
            "let byte = b\"Concat\";",
            "let c = c\"Concat\";",
        ])
        self.assertEqual(inventory.rust_brand_lines(source), {4, 6, 8, 9, 10, 11})

    def test_unterminated_rust_tokens_refuse(self):
        for source in ['let bad = "Concat', '/* Concat', 'let raw = r#"Concat"']:
            with self.assertRaises(ValueError):
                inventory.rust_brand_lines(source)

    def test_exact_approved_context(self):
        self.assertTrue(self.evaluate()["sourceGatePassed"])
    def test_pending_is_not_release_approved(self):
        self.entry["status"] = "pending"
        result = self.evaluate()
        self.assertTrue(result["inventoryMatched"])
        self.assertFalse(result["sourceGatePassed"])
    def test_deferred_identity_is_dispositioned_but_formally_blocked(self):
        self.entry.update(status="deferred_identity", requiredGate="G3I")
        result = self.evaluate()
        self.assertTrue(result["allContextsDispositioned"])
        self.assertEqual(result["deferredIdentityCount"], 1)
        self.assertEqual(result["approvedOccurrences"], 0)
        self.assertFalse(result["sourceGatePassed"])
        self.assertFalse(self.evaluate(rows=[self.row, self.row])["allContextsDispositioned"])
        self.entry.pop("requiredGate")
        with self.assertRaises(ValueError):
            self.evaluate()
        self.entry["requiredGate"] = "anything"
        with self.assertRaises(ValueError):
            self.evaluate()
        self.entry.update(status="approved_compat", requiredGate="G4")
        with self.assertRaises(ValueError):
            self.evaluate()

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
