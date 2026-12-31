"""Tests of check_network_rule.py (the manifest check). Standard library only:

  python -m unittest discover -s android/scripts -p "test_*.py"
"""
from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import check_network_rule as rule  # noqa: E402

OLD = sorted(rule.UP_TO_SDK_30)


def manifest(permissions: dict[str, str]) -> str:
    """A release manifest with these permissions (name: its other attributes) and the app's two services."""
    lines = "".join(f'<uses-permission android:name="{name}" {more}/>' for name, more in permissions.items())
    services = "".join(f'<service android:name="x.{name}" android:foregroundServiceType="{kind}" android:exported="false"/>'
                       for name, kind in rule.APP_SERVICES.items())
    return ('<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="x">'
            f"{lines}<application>{services}</application></manifest>")


class ManifestTest(unittest.TestCase):
    listed = {p: 'android:maxSdkVersion="30"' if p in OLD else "" for p in rule.APP_PERMISSIONS}

    def problems(self, permissions):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "AndroidManifest.xml"
            path.write_text(manifest(permissions), encoding="utf-8")
            return rule.check_manifest(path, "release", "app")

    def test_exactly_the_list_passes(self):
        self.assertEqual(self.problems(self.listed), [])

    def test_a_permission_more_or_less_is_found(self):
        for more in ("BLUETOOTH_SCAN", "BLUETOOTH_ADVERTISE", "ACCESS_BACKGROUND_LOCATION"):
            self.assertIn(f"permission not on the list: android.permission.{more}",
                          self.problems({**self.listed, f"android.permission.{more}": ""}))
        for name in self.listed:
            left = {p: more for p, more in self.listed.items() if p != name}
            self.assertEqual(self.problems(left), [f"permission missing: {name}"])

    def test_the_old_bluetooth_permissions_end_with_android_11(self):
        for name in OLD:
            for more in ("", 'android:maxSdkVersion="32"'):
                self.assertEqual(self.problems({**self.listed, name: more}), [f"permission without android:maxSdkVersion 30: {name}"])


if __name__ == "__main__":
    unittest.main()
