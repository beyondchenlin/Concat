#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
import importlib.util
from pathlib import Path
import unittest

spec=importlib.util.spec_from_file_location("extractor",Path(__file__).with_name("bkcut-extract-locales.py"))
e=importlib.util.module_from_spec(spec)
spec.loader.exec_module(e)


class LocaleDeltaTests(unittest.TestCase):
    def test_exact_reconstruction(self):
        b={"_":{"name":"English"},"start.old":"Old","common.title":"Concat {0}","common.keep":"Keep"}
        o={"_":{"name":"English"},"common.title":"BK CUT {0}","common.keep":"Keep","agent.new":"New {1}"}
        d=e.delta(b,o)
        self.assertEqual(d["added"],{"agent.new":"New {1}"})
        self.assertEqual(d["overrides"],{"common.title":"BK CUT {0}"})
        self.assertEqual(d["removed"],["start.old"])
        self.assertEqual(e.apply_delta(b,d),o)
        self.assertEqual(e.validate_delta("en",d,o,b),{"changed":2,"removed":1})

    def test_duplicate_and_invalid_locale_rejected(self):
        for raw in (b'{"_":{"name":"English"},"k":"a","k":"b"}',b'{"_":{"name":"English"},"k":1}',b'{}'):
            with self.assertRaises(ValueError):
                e.strict_locale(raw)

    def test_collision_rejected(self):
        change={"added":{"agent.new":"New"},"overrides":{},"removed":[]}
        with self.assertRaises(ValueError):
            e.validate_delta("en",change,{"agent.new":"New"},{"agent.new":"Target"})
        with self.assertRaises(ValueError):
            e.apply_delta({"agent.new":"Target"},change)

    def test_placeholders_are_multiset_and_index_sensitive(self):
        change={"added":{"agent.new":"{0} {0}"},"overrides":{},"removed":[]}
        with self.assertRaises(ValueError):
            e.validate_delta("de",change,{"agent.new":"{0} {1}"},{})
        self.assertEqual(e.placeholders("{1} {0} {1}"),e.placeholders("{1} {1} {0}"))
        with self.assertRaises(ValueError):
            e.delta({"_":{"name":"English"},"key":"{0}"},{"_":{"name":"English"},"key":"{1}"})

    def test_unreviewed_metadata_or_removal_rejected(self):
        with self.assertRaises(ValueError):
            e.delta({"_":{"name":"English"}},{"_":{"name":"Changed"}})
        with self.assertRaises(ValueError):
            e.apply_delta({"_":{"name":"English"}},{"added":{},"overrides":{},"removed":["_"]})
        with self.assertRaises(ValueError):
            e.apply_delta({"_":{"name":"English"}},{"added":{},"overrides":{"unknown":"x"},"removed":[]})


if __name__=="__main__":
    unittest.main(verbosity=2)
