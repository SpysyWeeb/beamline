"""Tests of .github/workflows/checks.yml: what must run on every push, and that nothing hides a red check.

    python -m unittest discover -s tools/ci -p test_checks_file.py        (needs PyYAML)
"""
import unittest
from pathlib import Path

import yaml

REPO = Path(__file__).resolve().parents[2]


class ChecksFile(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.checks = yaml.safe_load((REPO / ".github" / "workflows" / "checks.yml").read_text(encoding="utf-8"))
        cls.jobs = cls.checks["jobs"]

    def test_every_job_runs_on_every_push(self):
        push = self.checks[True]["push"]                               # YAML reads the key `on` as true
        self.assertEqual({"branches": ["dev", "main"]}, push)          # and no paths-ignore or the like beside it
        self.assertEqual({"scans", "tests", "python-tests"}, set(self.jobs))
        for name, job in self.jobs.items():
            self.assertNotIn("if", job, name)
            self.assertNotIn("needs", job, name)

    def test_no_job_and_no_step_may_fail_and_stay_green(self):
        for name, job in self.jobs.items():
            for part in (job, *job["steps"]):
                self.assertNotIn("continue-on-error", part, f"{name}: {part.get('name')}")

    def test_a_later_push_stops_no_run(self):
        # even with cancel-in-progress off, a group keeps one waiting run only: a third push would drop the second's
        for name, part in {"the file": self.checks, **self.jobs}.items():
            self.assertNotIn("concurrency", part, name)

    def test_no_step_decides_that_the_unit_tests_are_not_needed(self):
        self.assertEqual(["failure()"], [s["if"] for s in self.jobs["tests"]["steps"] if "if" in s])
        self.assertIn({"name": "Unit tests", "working-directory": "android",
                       "run": "bash ./gradlew test -Pbeamline.allowNoOverview=true --continue --no-daemon"},
                      self.jobs["tests"]["steps"])

    def test_every_scan_runs_even_when_one_before_it_fails(self):
        scans = [s for s in self.jobs["scans"]["steps"] if "run" in s]
        for s in scans:
            self.assertEqual("${{ !cancelled() }}", s.get("if"), s["name"])
            self.assertEqual(1, len(s["run"].splitlines()), f"{s['name']}: the first of two commands could hide the second")
        self.assertEqual(["python android/scripts/check_network_rule.py scan",
                          "python android/scripts/check_network_rule.py privacy",
                          "python android/scripts/check_private_logs.py selftest",
                          "python android/scripts/check_private_logs.py scan",
                          "python tools/check_contracts.py"], [s["run"] for s in scans])

    def test_the_python_tests_run_with_every_package(self):
        self.assertIn({"name": "Python tests", "if": "${{ !cancelled() }}",
                       "run": "python tools/ci/run_python_tests.py --need-all"}, self.jobs["python-tests"]["steps"])


if __name__ == "__main__":
    unittest.main()
