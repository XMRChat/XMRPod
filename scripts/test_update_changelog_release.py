import unittest

from update_changelog_release import latest_version


class LatestVersionTest(unittest.TestCase):
    def test_skips_unreleased_heading(self):
        self.assertEqual("0.1.25", latest_version([
            "## [Unreleased]", "", "## [0.1.25] - 2026-12-20", "## [0.1.24] - 2026-10-22"
        ]))

    def test_accepts_release_without_unreleased_heading(self):
        self.assertEqual("0.1.25", latest_version(["## [0.1.25] - 2026-12-20"]))

    def test_rejects_changelog_without_a_release(self):
        with self.assertRaises(ValueError):
            latest_version(["# Changelog", "## [Unreleased]"])
