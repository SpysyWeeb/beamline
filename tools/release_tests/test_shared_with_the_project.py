"""What the release tool shares with other files of the project: update.json with the app that reads it,
the scans and the job names with the checks on GitHub.

    python -m unittest discover -s tools/release_tests
"""
import re
import sys
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / "tools"))
from release_lib import checks, emulator, source, update  # noqa: E402
from release_lib.apks import ARM64, UNIVERSAL, Facts  # noqa: E402
from release_lib.outside import Refused  # noqa: E402

READER = REPO / "android/core/download/src/main/kotlin/io/github/spysyweeb/beamline/download"
APKS = {
    ARM64: {"file": "beamline-0.2.0-arm64.apk", "size": 29_000_000, "sha256": "a" * 64},
    UNIVERSAL: {"file": "beamline-0.2.0.apk", "size": 85_000_000, "sha256": "b" * 64},
}


def text(facts=Facts(60, "0.2.0", 26), notes="Clearer signs – and quicker search.", apks=APKS) -> str:
    return update.update_text(facts, notes, "2026-12-01T12:00:00Z", apks)


class UpdateFile(unittest.TestCase):
    def test_the_example_file_is_what_the_tool_writes(self):
        example = Path(__file__).with_name("example-update.json").read_text(encoding="utf-8")
        self.assertEqual(example, text())

    def test_what_the_app_would_refuse_is_never_written(self):
        big = {UNIVERSAL: {**APKS[UNIVERSAL], "size": update.MAX_APK_BYTES + 1}}
        odd = {UNIVERSAL: {**APKS[UNIVERSAL], "file": "beam line.apk"}}
        for wrong in ({"facts": Facts(60, "0" * 41, 26)}, {"notes": " "}, {"notes": "x" * 65_000}, {"apks": big}, {"apks": odd}):
            with self.subTest(str(wrong)[:60]), self.assertRaises(Refused):
                text(**wrong)

    def test_the_longest_notes_still_fit_the_apps_limit(self):
        self.assertLessEqual(len(text(notes="x" * (update.MAX_NOTES_BYTES - 2)).encode()), update.MAX_FILE_BYTES)

    def test_the_limits_are_those_of_the_app(self):
        app = (READER / "AppUpdate.kt").read_text(encoding="utf-8")
        self.assertIn("MAX_UPDATE_JSON = 64 * 1024\n", (READER / "AppUpdater.kt").read_text(encoding="utf-8"))
        self.assertEqual(64 * 1024, update.MAX_FILE_BYTES)
        self.assertIn("MAX_APK_BYTES = 300L * 1024 * 1024\n", app)
        self.assertEqual(300 * 1024 * 1024, update.MAX_APK_BYTES)
        self.assertIn(f"name.length <= {update.MAX_NAME_CHARS})", app)
        self.assertIn(f'Regex("^{update.APK_FILE}$")'.replace("\\", "\\\\"), app)


class TheEmulator(unittest.TestCase):
    def test_it_is_a_lane_of_its_own(self):
        lanes = dict(re.findall(r"^  (\w+)\) BL_PORT=(\d+) ;;$", (REPO / "tools/round/env.sh").read_text(encoding="utf-8"), re.M))
        self.assertIn(emulator.LANE, lanes)
        self.assertEqual(len(lanes), len(set(lanes.values())), "two lanes share a port")


class ChecksOnGitHub(unittest.TestCase):
    def setUp(self):
        workflow = (REPO / ".github/workflows" / checks.WORKFLOW).read_text(encoding="utf-8")
        parts = re.split(r"^  ([\w-]+):\n", workflow.split("\njobs:\n")[1], flags=re.M)
        self.jobs = dict(zip(parts[1::2], parts[2::2]))

    def test_the_local_scans_are_those_of_the_scans_job(self):
        self.assertEqual(set(source.SCANS), set(re.findall(r"\bpython ((?:android|tools)/.+)", self.jobs["scans"])))

    def test_the_required_jobs_and_the_test_step_have_these_names(self):
        self.assertLessEqual(set(checks.REQUIRED), set(self.jobs))
        self.assertIn(f"- name: {checks.TESTS_STEP}\n", self.jobs["tests"])


if __name__ == "__main__":
    unittest.main()
