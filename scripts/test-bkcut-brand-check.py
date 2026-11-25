# SPDX-License-Identifier: AGPL-3.0-or-later
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

spec = importlib.util.spec_from_file_location("brand_check", Path(__file__).with_name("bkcut-brand-check.py"))
brand = importlib.util.module_from_spec(spec)
spec.loader.exec_module(brand)


class ExactBrandExceptions(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.locale = self.root / "src/crates/concat/locales/en.json"
        self.locale.parent.mkdir(parents=True)
        layer = self.locale.parent.parent / "product-locales/overlay.json"
        layer.parent.mkdir()
        layer.write_text(json.dumps({"schema": 1, "protected_keys": [],
            "locales": {"en": {"added": {}, "overrides": {}, "removed": {}}}}), encoding="utf-8")
        self.marker = self.root / "credential.rs"
        self.marker.write_text('const MARKER: &str = "BKCAT:historical";\n', encoding="utf-8")
        self.values = {"name": "BK CUT", "mirror": "Concat's mirror", "verb": "Concatenate"}
        self.registry = {"schema": 1, "localeExceptions": [{
            "language": "en", "key": "mirror",
            "sha256": brand.digest(self.values["mirror"]), "reason": "actual upstream mirror"
        }], "requiredHistoricalMarkers": [{
            "path": "credential.rs", "line": 'const MARKER: &str = "BKCAT:historical";',
            "reason": "historical fixture"
        }]}

    def check(self):
        self.locale.write_text(json.dumps(self.values), encoding="utf-8")
        return brand.check(self.root, self.registry)

    def test_exact_exception_and_normal_word(self):
        result = self.check()
        self.assertTrue(result["passed"])
        self.assertEqual(result["acceptedExceptions"], 1)
        self.assertFalse(result["releaseApproved"])

    def test_other_key_not_covered(self):
        self.values["name"] = "Concat's mirror"
        self.assertFalse(self.check()["passed"])

    def test_changed_exception_rejected(self):
        self.values["mirror"] += " and Concat editor"
        self.assertFalse(self.check()["passed"])

    def test_missing_exception_rejected(self):
        self.values["mirror"] = "BK CUT"
        self.assertFalse(self.check()["passed"])

    def test_duplicate_or_missing_historical_marker_rejected(self):
        self.marker.write_text(self.marker.read_text() * 2, encoding="utf-8")
        self.assertFalse(self.check()["passed"])
        self.marker.write_text("", encoding="utf-8")
        self.assertFalse(self.check()["passed"])


if __name__ == "__main__":
    unittest.main()
