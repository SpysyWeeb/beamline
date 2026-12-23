"""build.py when something goes wrong: the boundaries step tries a failed fetch again, and a tool that
fails for good ends its step with the end of its log printed.

Nothing is downloaded and no tool runs: C.run_measured is a stand-in that writes a made-up log. The
stand-ins for osmium, psutil and route_lib, and the temporary data folders, are those of test_build_steps.py.

    python3 -m unittest discover -s packbuilder/routing/tests      (repo root)
"""
from __future__ import annotations

import contextlib
import io
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import test_build_steps as base  # noqa: E402

setUpModule = base.setUpModule
MAP_TIME = base.MAP_TIME
REASON = "urllib.error.HTTPError: HTTP Error 503: made up"


class Faults(base.Steps):
    """`failures` tools in a row fail with REASON as the last line of their log; the next one passes.
    The tries numbered in `brings` leave a new outline in the folder of fetch_boundaries.py."""

    def setUp(self):
        super().setUp()
        self.failures, self.brings, self.runs, self.pauses = 99, (), [], []
        self.set(base.C, "run_measured", self.run_measured)
        self.set(base.C, "valhalla_exe", lambda name: Path(name))
        self.set(base.C, "valhalla_env", dict)
        self.set(base.C, "MAP_TIME", MAP_TIME)
        self.set(base.build.time, "sleep", self.pauses.append)

    def run_measured(self, cmd, log, env=None, cwd=None):
        self.runs.append(list(cmd))
        failed = len(self.runs) <= self.failures
        if len(self.runs) in self.brings:
            outline = base.C.BOUNDARIES_PBF.parent / f"boundaries-{base.C.SNAPSHOT}-parts" / f"{len(self.runs)}.osm.pbf"
            outline.parent.mkdir(parents=True, exist_ok=True)
            outline.write_bytes(b"outline")
        log.parent.mkdir(parents=True, exist_ok=True)
        log.write_text("$ made up\n" + "an early line\n" * 100 + (f"{REASON}\n" if failed else '{"relations": 52}\n'))
        return {"returncode": int(failed), "log": base.C.rel(log)}

    def run_to_its_end(self, fn, *a) -> tuple[str, object]:
        """What fn printed, and what it ended with when it ended the step."""
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            try:
                fn(*a)
            except (SystemExit, RuntimeError) as e:
                return out.getvalue(), e
        return out.getvalue(), None


class BoundaryTries(Faults):
    def test_a_short_fault_costs_a_pause_and_not_the_build(self):
        self.failures = 2
        said, end = self.run_to_its_end(base.build.step_boundaries, False)
        self.assertIsNone(end)
        self.assertEqual(self.pauses, [30, 60])
        self.assertEqual(said.count(REASON), 2)  # why each try failed
        self.assertTrue((base.build.STAMPS / "boundaries.json").exists())
        # Overpass is asked by the first try only: it can take 20 minutes to give no answer
        fetch = [base.C.HERE / "fetch_boundaries.py", base.C.BOUNDARIES_PBF, MAP_TIME]
        self.assertEqual([r[1:] for r in self.runs], [fetch, [*fetch, "osmapi"], [*fetch, "osmapi"]])

    def test_a_fault_that_stays_ends_the_step_with_its_reason(self):
        said, end = self.run_to_its_end(base.build.step_boundaries, False)
        self.assertIsInstance(end, SystemExit)
        self.assertEqual(end.code, "boundary fetch failed for good: 4 more tries brought no new outline, see "
                                   + base.C.rel(base.C.LOGS / "fetch_boundaries.log"))
        self.assertEqual(len(self.runs), 5)
        self.assertEqual(self.pauses, [30, 60, 120, 240])  # none after the last try
        self.assertTrue(said.endswith(f"{REASON}\n"), said[-300:])
        self.assertFalse((base.build.STAMPS / "boundaries.json").exists())

    def test_scattered_faults_do_not_end_a_fetch_that_goes_on(self):
        self.failures, self.brings = 12, range(1, 13)
        _said, end = self.run_to_its_end(base.build.step_boundaries, False)
        self.assertIsNone(end)
        self.assertEqual(self.pauses, [30] * 12)

    def test_a_new_outline_starts_the_count_of_tries_anew(self):
        self.brings = (4,)
        _said, end = self.run_to_its_end(base.build.step_boundaries, False)
        self.assertIsInstance(end, SystemExit)
        self.assertEqual(self.pauses, [30, 60, 120, 30, 60, 120, 240])

    def test_the_next_try_asks_only_for_the_outlines_still_missing(self):
        """What makes a new try cheap, in fetch_boundaries.py: every outline it got stays."""
        fb, asked, broken = base.fetch_boundaries, [], [True]

        def download(rid, dest):
            asked.append(rid)
            if len(asked) == 3 and broken:
                raise OSError("made-up network fault")
            dest.write_bytes(b"<osm/>")
            return 0.1

        def convert(xml, pbf):
            pbf.write_bytes(b"outline")
            return {"newest_element": MAP_TIME}
        self.set(fb, "_osmapi", download)
        self.set(fb, "_sorted_pbf", convert)
        self.set(fb.merge_osm, "merge", lambda out, parts: {"parts": len(parts)})
        relations = [mock.Mock(id=rid) for rid in fb.RELATIONS]
        with (mock.patch.object(fb.osmium, "FileProcessor", lambda *a: relations, create=True),
              mock.patch.object(fb.osmium.osm, "RELATION", "relation", create=True)):
            with self.assertRaises(OSError):
                base.quiet(fb.fetch, base.C.BOUNDARIES_PBF, MAP_TIME, "osmapi")
            self.assertEqual(base.build.outlines_kept(), 2)  # it counts in the folder fetch() really uses
            broken.clear()
            got = base.quiet(fb.fetch, base.C.BOUNDARIES_PBF, MAP_TIME, "osmapi")
        ids = list(fb.RELATIONS)
        self.assertEqual(asked, ids[:3] + ids[2:])
        self.assertEqual(got["merged"], {"parts": 52})


class FailedTool(Faults):
    def test_the_end_of_its_log_is_printed_before_the_step_ends(self):
        import tzdb

        self.extracts()
        self.set(base.C, "wait_for_osm_input", lambda name: base.C.OSM_IN / name)
        self.set(tzdb, "fetch_shapefile", lambda folder: folder / "made-up")
        build = base.build
        for fn, args, message in (
                (build.step_inputs, (False,), "osmium merge failed"),
                (build.step_timezones, (False,), "timezone db failed"),
                (build.step_admins, (False,), "valhalla_build_admins failed"),
                (build.step_tiles, (False,), "valhalla_build_tiles failed with exit code 1"),
                (build.make_pack, ("pa", base.C.PACKS), "valhalla_build_extract failed for pa")):
            with self.subTest(message), mock.patch("shutil.which", return_value="/usr/bin/osmium"):
                said, end = self.run_to_its_end(fn, *args)
                self.assertTrue(str(end).startswith(message), end)
                self.assertIn(", see ", str(end))
                self.assertTrue(said.endswith(f"{REASON}\n"), said[-300:])
                self.assertLess(said.count("\n"), 50)  # the end of the log, not all of it

    def test_a_log_that_cannot_be_read_does_not_hide_the_failure(self):
        self.set(base.C, "run_measured", lambda *a, **kw: {"returncode": 1, "log": "logs/not-there.log"})
        _said, end = self.run_to_its_end(base.build.step_admins, False)
        self.assertEqual(end.code, "valhalla_build_admins failed, see logs/not-there.log")

    def test_the_config_tools_own_error_reaches_the_steps_output(self):
        tool = self.tmp / "tool"
        tool.write_text("#!/bin/sh\necho 'made-up reason' >&2\nexit 3\n")
        tool.chmod(0o755)
        self.set(sys, "executable", str(tool))
        kept = os.dup(2)
        self.addCleanup(os.close, kept)
        with tempfile.TemporaryFile() as err:
            os.dup2(err.fileno(), 2)
            try:
                with self.assertRaises(base.build.subprocess.CalledProcessError):
                    base.build.build_config_dict()
            finally:
                os.dup2(kept, 2)
            err.seek(0)
            self.assertEqual(err.read(), b"made-up reason\n")


if __name__ == "__main__":
    unittest.main()
