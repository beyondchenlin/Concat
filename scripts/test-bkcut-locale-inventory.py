# SPDX-License-Identifier: AGPL-3.0-or-later
import unittest

import locales


class KotlinLocaleInventory(unittest.TestCase):
    def test_caption_toggle_collects_only_the_literal_key(self):
        source = '''
            CaptionToggle("textPanel.captionSemantic", enabled, change)
            CaptionToggle(key, false, change)
            // CaptionToggle("retired.key", false, change)
        '''
        self.assertEqual(locales.kotlin_keys(source, "Captions.kt"), {"textPanel.captionSemantic"})

    def test_conditional_collects_both_actions_without_condition_or_arguments(self):
        source = '''
            locale.text(if (clip.kind == "audio.local" && clip.path.isBlank())
                "media.extract" else "media.open", "file.wav")
            api.locale.text("media.title")
            // locale.text(if (flag) "old.on" else "old.off")
        '''
        self.assertEqual(locales.kotlin_keys(source, "Feed.kt"),
                         {"media.extract", "media.open", "media.title"})

    def test_dynamic_branch_does_not_hide_static_sibling(self):
        source = 'locale.text(if (mode == "auto") "settings.auto" else "settings.$mode")'
        self.assertEqual(locales.kotlin_keys(source, "Appearance.kt"), {"settings.auto"})

    def test_recovery_keys_do_not_leak_into_main_catalogue(self):
        for path, receiver in [(locales.PROFILE_ACTIVITY, "text"),
                               (locales.PROFILE_SETTINGS, "profileText")]:
            with self.subTest(path=path):
                source = f'{receiver}.text("restore")\nlocale.text("common.cancel")'
                self.assertEqual(locales.kotlin_keys(source, path), {"common.cancel"})


if __name__ == "__main__":
    unittest.main()
