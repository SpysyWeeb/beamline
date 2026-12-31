"""Run the project's Python tests, each file in a process of its own, and say how many ran and what did not.

    python tools/ci/run_python_tests.py               the files whose packages are installed here
    python tools/ci/run_python_tests.py --need-all    a missing package is a problem too (the checks on GitHub)

The packages: python -m pip install -r tools/ci/requirements.txt (Python 3.12). Exit code 1 when a test fails, a
file ran no test or takes longer than five minutes, a file of the list below is gone, or a test file (test_*.py) is
not on the list.
"""
from __future__ import annotations

import argparse
import importlib.util
import json
import os
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]

# Every test file, with the packages (by import name) without which it cannot run or would skip its main part.
TESTS = {
    "android/feature/about/scripts/test_notices.py": "",
    "android/feature/about/scripts/test_rust_crates.py": "",
    "android/scripts/phone/test_phone.py": "",
    "android/scripts/test_check_network_rule.py": "",
    "packbuilder/addresses/tests/test_addrlib.py": "numpy shapely",
    "packbuilder/addresses/tests/test_centroid.py": "numpy osmium shapely shapefile",
    "packbuilder/addresses/tests/test_point_fetch.py": "",
    "packbuilder/addresses/tests/test_states.py": "",
    "packbuilder/addresses/tests/test_towns.py": "numpy osmium shapely shapefile",
    "packbuilder/addresses/tests/test_word_lists.py": "",
    "packbuilder/catalog/tests/test_catalog.py": "",
    "packbuilder/catalog/tests/test_state_shapes.py": "",
    "packbuilder/comma/tests/test_catalog.py": "",
    "packbuilder/comma/tests/test_check_addresses.py": "",
    "packbuilder/comma/tests/test_check_state.py": "",
    "packbuilder/comma/tests/test_device_pack.py": "",
    "packbuilder/comma/tests/test_fetch.py": "",
    "packbuilder/comma/tests/test_mapd.py": "",
    "packbuilder/comma/tests/test_matrix.py": "yaml",
    "packbuilder/comma/tests/test_roads.py": "",
    "packbuilder/comma/tests/test_search_code.py": "",
    "packbuilder/comma/tests/test_weekly.py": "",
    "packbuilder/map/tests/test_build_pack.py": "",
    "packbuilder/map/tests/test_extent.py": "",
    "packbuilder/map/tests/test_fetch_sources.py": "",
    "packbuilder/map/tests/test_finish.py": "pmtiles",
    "packbuilder/pack/tests/test_assemble.py": "",
    "packbuilder/routing/test_driveways.py": "osmium",
    "packbuilder/routing/test_presets.py": "psutil valhalla",
    "packbuilder/routing/tests/test_build_faults.py": "",
    "packbuilder/routing/tests/test_build_steps.py": "",
    "packbuilder/routing/tests/test_graph_states.py": "",
    "packbuilder/search/tests/test_boundary_rebuild.py": "numpy shapely",
    "packbuilder/search/tests/test_doors.py": "numpy shapely",
    "packbuilder/search/tests/test_everyday.py": "",
    "packbuilder/search/tests/test_in_place.py": "",
    "packbuilder/search/tests/test_lines.py": "",
    "packbuilder/search/tests/test_meta_bbox.py": "",
    "packbuilder/search/tests/test_no_county.py": "numpy shapely",
    "packbuilder/search/tests/test_quality.py": "",
    "packbuilder/search/tests/test_route_names.py": "numpy shapely",
    "packbuilder/search/tests/test_saved_places.py": "",
    "packbuilder/search/tests/test_signals.py": "",
    "packbuilder/search/tests/test_state_table.py": "",
    "packbuilder/search/tests/test_state_words.py": "",
    "packbuilder/search/tests/test_street_zip.py": "numpy shapely",
    "packbuilder/search/tests/test_table_box.py": "",
    "packbuilder/states/tests/test_states.py": "",
    "tools/ci/test_checks_file.py": "yaml",
    "tools/ci/test_run_python_tests.py": "",
    "tools/gauge/route_tests/test_ends_gauge.py": "psutil valhalla",
    "tools/gauge/route_tests/test_lights_count.py": "psutil valhalla",
    "tools/gauge/route_tests/test_route_gauge.py": "psutil valhalla",
    "tools/gauge/tests/test_gauge.py": "",
    "tools/osm_fix/test_osm_fix.py": "",
    "tools/release_tests/test_release.py": "",
    "tools/release_tests/test_shared_with_the_project.py": "",
}

# Files whose every test needs something that is not in the repository: here all of them may skip.
NEEDS_DATA = (
    "packbuilder/comma/tests/test_device_pack.py",
    "packbuilder/search/tests/test_everyday.py",
    "packbuilder/search/tests/test_in_place.py",
)

LEFT_OUT = {
    "packbuilder/routing/test_routing.py": "it checks built routing packs, not the code; run it by hand after a build",
}

FILE_LIMIT_S = 300  # the slowest file takes about half a minute; the job on GitHub has 20 minutes for all of them

# Past the limit faulthandler prints where every thread stands and ends the process.
ONE_FILE = """
import faulthandler, json, sys, unittest
from pathlib import Path
file, answer, limit = Path(sys.argv[1]), Path(sys.argv[2]), float(sys.argv[3])
del sys.argv[1:]
faulthandler.dump_traceback_later(limit, exit=True)

class Result(unittest.TextTestResult):
    ran = 0
    def stopTest(self, test):  # a skipped subtest or class is in `skipped` too, but is not a test of its own
        super().stopTest(test)
        self.ran += not any(one is test for one, why in self.skipped)

tests = unittest.defaultTestLoader.discover(str(file.parent), pattern=file.name)
result = unittest.TextTestRunner(resultclass=Result).run(tests)
answer.write_text(json.dumps({"ok": result.wasSuccessful(), "ran": result.ran,
                              "skipped": [[test.id(), why] for test, why in result.skipped]}), encoding="utf-8")
"""


def run_file(root: Path, name: str) -> tuple[dict, str]:
    """What the tests of one file gave, and all they printed."""
    with tempfile.TemporaryDirectory() as folder:
        answer, printed = Path(folder) / "answer.json", Path(folder) / "printed.txt"
        with printed.open("wb") as out:  # a file, not a pipe: a program the tests left behind would hold a pipe open
            code = subprocess.run([sys.executable, "-B", "-u", "-c", ONE_FILE, name, str(answer), str(FILE_LIMIT_S)],
                                  cwd=root, env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"},
                                  stdout=out, stderr=subprocess.STDOUT).returncode
        said = printed.read_text(encoding="utf-8", errors="replace")
        if code == 0 and answer.is_file():
            return json.loads(answer.read_text(encoding="utf-8")), said
        return {"ok": False, "ran": 0, "skipped": []}, f"{said}\nthe process ended early, exit code {code}"


def count(n: int, what: str) -> str:
    return f"{n} {what}{'' if n == 1 else 's'}"


def run(root: Path, tracked, tests: dict, needs_data, left_out: dict, need_all: bool) -> int:
    problems = [f"{name}: is not on the list in tools/ci/run_python_tests.py"
                for name in tracked if name not in tests and name not in left_out]
    not_run = [f"{name}: {why}" for name, why in left_out.items()]
    skipped, ran, files = [], 0, 0
    for name, packages in tests.items():
        missing = [p for p in packages.split() if importlib.util.find_spec(p) is None]
        if not (root / name).is_file():
            problems.append(f"{name}: is on the list but not there")
        elif missing:
            (problems if need_all else not_run).append(f"{name}: needs {', '.join(missing)} (not installed)")
        else:
            start = time.monotonic()
            result, said = run_file(root, name)
            seconds = time.monotonic() - start
            files += 1
            ran += result["ran"]
            skipped += [f"{name}: {test}: {why}" for test, why in result["skipped"]]
            if not result["ok"]:
                problems.append(f"{name}: failed")
                print(said)
            elif not result["ran"] and not (name in needs_data and result["skipped"]):
                problems.append(f"{name}: ran no test")
            print(f"{result['ran']:4} ran {len(result['skipped']):3} skipped {seconds:6.1f} s  {name}", flush=True)
    for title, lines in (("SKIPPED", skipped), ("NOT RUN", not_run), ("PROBLEM", problems)):
        if lines:
            print("", *(f"{title}: {line}" for line in lines), sep="\n")
    print(f"\n{count(ran, 'test')} ran in {count(files, 'file')}, {len(skipped)} skipped, "
          f"{count(len(not_run), 'file')} not run, {count(len(problems), 'problem')}")
    return 1 if problems else 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--need-all", action="store_true", help="a package that is not installed is a problem")
    need_all = parser.parse_args().need_all
    tracked = subprocess.run(["git", "ls-files", "test_*.py", "*/test_*.py"], cwd=REPO, check=True,
                             capture_output=True, text=True).stdout.splitlines()
    return run(REPO, tracked, TESTS, NEEDS_DATA, LEFT_OUT, need_all)


if __name__ == "__main__":
    sys.exit(main())
