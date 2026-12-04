"""The search build's states come from the state table (packbuilder/states/states.json).

    python3 -m unittest discover -s packbuilder/search/tests

Standard library only: importing build.py reads the table and nothing else (numpy, shapely and
osmium are imported by the steps that use them).
"""
import json
import os
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
SEARCH = os.path.dirname(HERE)
REPO = os.path.dirname(os.path.dirname(SEARCH))
sys.path.insert(0, SEARCH)
import build  # noqa: E402

# what the hand-kept list of build.py gave for its three states before the table (extracts of 261114)
BEFORE = {
    "pa": {"pbf": "data/osm/pennsylvania-261114.osm.pbf", "poly": "data/osm/pennsylvania.poly",
           "name": "Pennsylvania", "abbr": "PA", "iso": "US-PA"},
    "oh": {"pbf": "data/osm/ohio-261114.osm.pbf", "poly": "data/osm/ohio.poly",
           "name": "Ohio", "abbr": "OH", "iso": "US-OH"},
    "ca": {"pbf": "data/osm/california-261114.osm.pbf", "poly": "data/osm/california.poly",
           "name": "California", "abbr": "CA", "iso": "US-CA"},
}


def run_build(args, snapshot):
    # -I as the weekly build runs it; -B as -I ignores PYTHONDONTWRITEBYTECODE
    env = dict(os.environ, BEAMLINE_SNAPSHOT=snapshot)
    return subprocess.run([sys.executable, "-I", "-B", os.path.join(SEARCH, "build.py"), *args], cwd=REPO,
                          env=env, capture_output=True, text=True, timeout=60)


class StateTableTest(unittest.TestCase):
    def test_every_state_of_the_table(self):
        with open(os.path.join(REPO, "packbuilder", "states", "states.json"), encoding="utf-8") as f:
            table = json.load(f)["states"]
        states = build.load_states()
        self.assertEqual(51, len(states))
        self.assertEqual(sorted(table), sorted(states))
        self.assertEqual({"pbf": "data/osm/district-of-columbia-261114.osm.pbf",
                          "poly": "data/osm/district-of-columbia.poly", "name": "District of Columbia",
                          "abbr": "DC", "iso": "US-DC"}, states["dc"])

    def test_pennsylvania_ohio_california_as_before(self):
        states = build.load_states()
        self.assertEqual(BEFORE, {k: states[k] for k in BEFORE})

    def test_the_snapshot_names_the_extract(self):
        states = build.load_states("261130")
        self.assertEqual("data/osm/pennsylvania-261130.osm.pbf", states["pa"]["pbf"])
        self.assertEqual("data/osm/new-york-261130.osm.pbf", states["ny"]["pbf"])
        self.assertEqual("data/osm/new-york.poly", states["ny"]["poly"])

    def test_a_table_that_cannot_be_used_ends_with_one_line(self):
        with tempfile.TemporaryDirectory() as d:
            table = os.path.join(d, "states.json")
            for case, text in (("missing", None), ("not JSON", "{not json"), ("no states key", "{}"),
                               ("a list", "[]"), ("an entry without slug", '{"states": {"xx": {"name": "X"}}}'),
                               ("empty", '{"states": {}}')):
                with self.subTest(case):
                    if text is not None:
                        with open(table, "w", encoding="utf-8") as f:
                            f.write(text)
                    with self.assertRaises(SystemExit) as cm:
                        build.load_states(table=table)
                    msg = str(cm.exception.code)
                    self.assertTrue(msg.startswith(f"state table {table}: "), msg)
                    self.assertNotIn("\n", msg)

    def test_the_weekly_command_line(self):
        # the weekly build runs: build.py --state <st> --out-dir ... --work-dir ... with BEAMLINE_SNAPSHOT
        # set; here only the check step, which stops at the missing extract and names its path
        with tempfile.TemporaryDirectory() as d:
            work = os.path.join(d, "work")
            r = run_build(["--state", "dc", "--step", "check", "--out-dir", d, "--work-dir", work], "991231")
            self.assertEqual(1, r.returncode, r.stderr)
            self.assertIn("missing data/osm/district-of-columbia-991231.osm.pbf or its .md5", r.stderr)
            r = run_build(["--state", "pr", "--step", "check", "--out-dir", d, "--work-dir", work], "991231")
            self.assertEqual(2, r.returncode, "a key the table does not have is refused")
            self.assertIn("invalid choice: 'pr'", r.stderr)
            r = run_build(["--state", "pa", "--step", "check", "--out-dir", d, "--work-dir", work], "99123")
            self.assertEqual(1, r.returncode)
            self.assertIn("BEAMLINE_SNAPSHOT='99123': expected YYMMDD", r.stderr)


if __name__ == "__main__":
    unittest.main()
