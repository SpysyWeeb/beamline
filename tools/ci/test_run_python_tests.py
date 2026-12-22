"""Tests of run_python_tests.py on a small made-up project in a temporary folder.

    python tools/ci/run_python_tests.py runs them with all the others; alone:
    python -m unittest discover -s tools/ci -p test_run_python_tests.py
"""
import contextlib
import io
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import run_python_tests as runner  # noqa: E402

HEAD = "import unittest\nclass Made(unittest.TestCase):\n"
PASSES = HEAD + "    def test_one(self): pass\n    def test_two(self): pass\n"
FAILS = HEAD + "    def test_one(self): self.fail('the made-up fault')\n"
ONE_SKIPPED = PASSES + "    @unittest.skip('no made-up map here')\n    def test_three(self): pass\n"
ALL_SKIPPED = HEAD + "    @unittest.skip('no made-up map here')\n    def test_one(self): pass\n"
SUBTESTS_SKIPPED = PASSES + """
    def test_three(self):
        for state in "abcd":
            with self.subTest(state): self.skipTest('no made-up map here')
"""
CLASS_SKIPPED = PASSES + """
class NoMap(unittest.TestCase):
    @classmethod
    def setUpClass(cls): raise unittest.SkipTest('no made-up map here')
    def test_three(self): pass
    def test_four(self): pass
"""
# a test that waits for a program that does not end, and a thread that keeps the process alive after the tests
HANGS = """
import subprocess, sys, unittest
class Made(unittest.TestCase):
    def test_hangs(self):
        print('said before it hung')
        subprocess.run([sys.executable, '-c', 'import time; time.sleep(30)'])
"""
HANGS_AT_THE_END = """
import threading, time, unittest
class Made(unittest.TestCase):
    def test_one(self):
        print('said before it hung')
        threading.Thread(target=time.sleep, args=(30,)).start()
"""
NO_SUCH_PACKAGE = "a_package_nobody_has"


class RunnerTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)

    def run_files(self, files, tests=None, tracked=None, left_out=None, needs_data=(), need_all=False):
        """The exit code and the text of a run over `files` (path: source); by default each is on the list and tracked."""
        for name, source in files.items():
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(source, encoding="utf-8")
        said = io.StringIO()
        with contextlib.redirect_stdout(said):
            code = runner.run(self.root, list(files) if tracked is None else tracked,
                              dict.fromkeys(files, "") if tests is None else tests,
                              needs_data, left_out or {}, need_all)
        return code, said.getvalue()

    def test_counts_what_ran_and_names_every_skipped_test_with_its_reason(self):
        code, said = self.run_files({"a/test_x.py": PASSES, "b/test_x.py": ONE_SKIPPED})
        self.assertEqual(0, code, said)
        self.assertIn("4 tests ran in 2 files, 1 skipped, 0 files not run, 0 problems", said)
        self.assertIn("b/test_x.py: test_x.Made.test_three: no made-up map here", said)

    def test_skipped_subtests_and_a_skipped_class_take_nothing_from_the_tests_that_ran(self):
        code, said = self.run_files({"a/test_x.py": SUBTESTS_SKIPPED})
        self.assertEqual(0, code, said)
        self.assertIn("3 tests ran in 1 file, 4 skipped", said)
        code, said = self.run_files({"a/test_x.py": CLASS_SKIPPED})
        self.assertEqual(0, code, said)
        self.assertIn("2 tests ran in 1 file, 1 skipped", said)

    def test_a_file_that_hangs_is_stopped_and_named_and_the_files_after_it_still_run(self):
        for source, where in ((HANGS, "in test_hangs"), (HANGS_AT_THE_END, "threading.py")):
            with self.subTest(where), mock.patch.object(runner, "FILE_LIMIT_S", 3):
                start = time.monotonic()
                code, said = self.run_files({"a/test_x.py": source, "b/test_y.py": PASSES})
                self.assertLess(time.monotonic() - start, 25)
                self.assertEqual(1, code, said)
                self.assertIn("said before it hung", said)
                self.assertIn(where, said)
                self.assertIn("PROBLEM: a/test_x.py: failed", said)
                self.assertIn("2 tests ran in 2 files", said)

    def test_a_failing_test_fails_the_run_and_the_files_after_it_still_run(self):
        code, said = self.run_files({"a/test_x.py": FAILS, "b/test_y.py": PASSES})
        self.assertEqual(1, code)
        self.assertIn("the made-up fault", said)
        self.assertIn("3 tests ran in 2 files", said)

    def test_a_file_that_cannot_be_loaded_or_ends_early_fails_the_run(self):
        for source in (f"import {NO_SUCH_PACKAGE}\n", "import os\nos._exit(0)\n"):
            with self.subTest(source):
                code, said = self.run_files({"a/test_x.py": source})
                self.assertEqual(1, code, said)
                self.assertIn("PROBLEM: a/test_x.py", said)

    def test_a_listed_file_that_is_gone_fails_the_run(self):
        code, said = self.run_files({"a/test_x.py": PASSES}, tests={"a/test_x.py": "", "a/test_gone.py": ""})
        self.assertEqual(1, code)
        self.assertIn("PROBLEM: a/test_gone.py: is on the list but not there", said)

    def test_a_test_file_nobody_put_on_the_list_fails_the_run(self):
        code, said = self.run_files({"a/test_x.py": PASSES, "a/test_new.py": PASSES}, tests={"a/test_x.py": ""})
        self.assertEqual(1, code)
        self.assertIn("PROBLEM: a/test_new.py: is not on the list", said)

    def test_a_file_that_runs_nothing_fails_the_run(self):
        for source in ("", "def test_one(): pass\n", ALL_SKIPPED):
            with self.subTest(source):
                code, said = self.run_files({"a/test_x.py": source})
                self.assertEqual(1, code, said)
                self.assertIn("PROBLEM: a/test_x.py: ran no test", said)

    def test_a_file_that_needs_data_may_skip_everything_but_not_be_empty(self):
        self.assertEqual(0, self.run_files({"a/test_x.py": ALL_SKIPPED}, needs_data=("a/test_x.py",))[0])
        self.assertEqual(1, self.run_files({"a/test_x.py": ""}, needs_data=("a/test_x.py",))[0])

    def test_a_missing_package_is_said_and_is_a_problem_only_when_all_are_needed(self):
        files = {"a/test_x.py": PASSES, "b/test_y.py": PASSES}
        tests = {"a/test_x.py": "", "b/test_y.py": f"json {NO_SUCH_PACKAGE}"}
        code, said = self.run_files(files, tests)
        self.assertEqual(0, code, said)
        self.assertIn(f"NOT RUN: b/test_y.py: needs {NO_SUCH_PACKAGE}", said)
        self.assertIn("2 tests ran in 1 file, 0 skipped, 1 file not run", said)
        code, said = self.run_files(files, tests, need_all=True)
        self.assertEqual(1, code, said)
        self.assertIn(f"PROBLEM: b/test_y.py: needs {NO_SUCH_PACKAGE}", said)

    def test_a_file_left_out_is_said_with_its_reason_every_time(self):
        code, said = self.run_files({"a/test_x.py": PASSES, "a/test_y.py": FAILS}, tests={"a/test_x.py": ""},
                                    left_out={"a/test_y.py": "needs a made-up machine"}, need_all=True)
        self.assertEqual(0, code, said)
        self.assertIn("NOT RUN: a/test_y.py: needs a made-up machine", said)


if __name__ == "__main__":
    unittest.main()
