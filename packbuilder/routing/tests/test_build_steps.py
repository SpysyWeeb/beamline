"""build.py's steps without osmium, psutil or Valhalla: each state's cut on its own and the report
file, the merge of several states, the map time of the boundaries step, the pair check.

STAND-INS: setUpModule puts stand-in modules named osmium, osmium.filter, osmium.io, osmium.osm,
osmium.osm.mutable and psutil into sys.modules before build.py is imported (driveways.py, merge_osm.py
and common.py import them at their top; no test calls them), and a stand-in route_lib (the pairs
step imports it, and it imports Valhalla). A module cleanup (run also when setUpModule fails) takes
them out again together with every project module imported under them, and asserts that none is
left in sys.modules.

    python3 -m unittest discover -s packbuilder/routing/tests      (repo root)

Every path the steps write is moved into a temporary folder; the boxes are the state table's own.
"""
from __future__ import annotations

import contextlib
import importlib
import importlib.util
import io
import json
import os
import shutil
import sys
import tempfile
import types
import unittest
from pathlib import Path
from unittest import mock

ROUTING = Path(__file__).resolve().parents[1]
STAND_INS = ("osmium", "osmium.filter", "osmium.io", "osmium.osm", "osmium.osm.mutable", "psutil", "route_lib")
PROJECT = ("build", "common", "driveways", "fetch_boundaries", "merge_osm")
ENV = {"BEAMLINE_ROUTING_STATES": "pa,oh,ca,ny", "BEAMLINE_SNAPSHOT": "261130", "BEAMLINE_THREADS": "2"}
MAP_TIME = "2026-11-29T21:20:59Z"

_saved: dict = {}
_before: set = set()
_path: list = []
_env = mock.patch.dict(os.environ, ENV)
build = C = G = fetch_boundaries = route_lib = None
IMPORTED: dict = {}  # what common.py made of ENV when it was imported


def setUpModule():
    global build, C, G, fetch_boundaries, route_lib
    for name in PROJECT:
        assert name not in sys.modules, f"{name} was imported before its stand-ins"
    _before.update(sys.modules)
    _path[:] = sys.path
    unittest.addModuleCleanup(remove_stand_ins)
    for name in STAND_INS:
        _saved[name] = sys.modules.get(name)
        m = types.ModuleType(name, f"stand-in {name}, for the tests of build.py")
        m.STAND_IN = True
        sys.modules[name] = m
    sys.modules["osmium"].filter = sys.modules["osmium.filter"]
    sys.modules["osmium"].io = sys.modules["osmium.io"]
    sys.modules["osmium"].osm = sys.modules["osmium.osm"]
    sys.modules["osmium.osm"].mutable = sys.modules["osmium.osm.mutable"]
    _env.start()
    os.environ.pop("BEAMLINE_ROUTING_MAP_TIME", None)
    sys.path.insert(0, str(ROUTING))
    build = importlib.import_module("build")
    fetch_boundaries = importlib.import_module("fetch_boundaries")
    C, G, route_lib = build.C, build.G, sys.modules["route_lib"]
    IMPORTED.update(states=dict(C.STATES), graph_name=C.GRAPH_NAME, map_time=C.MAP_TIME, merged=C.MERGED_PBF.name)


def remove_stand_ins():
    _env.stop()
    sys.path[:] = _path  # build.py and fetch_boundaries.py put their folder on it too
    for name, mod in list(sys.modules.items()):
        f = getattr(mod, "__file__", None)
        if name not in _before and f and Path(f).resolve().parent == ROUTING:
            del sys.modules[name]
    for name in STAND_INS:
        if _saved[name] is None:
            sys.modules.pop(name, None)
        else:
            sys.modules[name] = _saved[name]
    left = sorted(n for n, m in sys.modules.items() if getattr(m, "STAND_IN", False))
    assert not left, f"stand-ins left in sys.modules: {left}"
    left = [n for n in PROJECT if n in sys.modules]
    assert not left, f"modules imported under the stand-ins left in sys.modules: {left}"


def quiet(fn, *a, **kw):
    with contextlib.redirect_stdout(io.StringIO()):
        return fn(*a, **kw)


POLY = "made-up\n1\n   -3.0 10.0\n   -1.0 10.0\n   -1.0 12.0\n   -3.0 12.0\nEND\nEND\n"


class Steps(unittest.TestCase):
    """Each test runs with every data path of common.py and build.py in a temporary folder."""

    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="routing-steps-"))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        d = self.tmp / "routing"
        paths = {"DATA": d, "OSM_IN": self.tmp / "osm", "BOUNDARIES_PBF": d / "osm" / "boundaries-261130.osm.pbf",
                 "BUILD": d / "build", "TILE_DIR": d / "build" / "valhalla_tiles", "ADMIN_DB": d / "build" / "admins.sqlite",
                 "TZ_DB": d / "build" / "tz_world.sqlite", "BUILD_CONFIG": d / "build" / "valhalla.json",
                 "DOWNLOADS": d / "downloads", "PACKS": d / "packs", "DEVICE": d / "device", "RESULTS": d / "results",
                 "LOGS": d / "logs"}
        for k, v in paths.items():
            self.set(C, k, v)
        self.set(build, "STAMPS", d / "build" / "stamps")
        self.set(build, "REPORT", d / "packs" / "report.json")
        self.use_states("pa", "oh", "ca")
        C.OSM_IN.mkdir(parents=True)

    def set(self, obj, name, value):
        p = mock.patch.object(obj, name, value, create=obj is route_lib)  # the stand-in route_lib starts empty
        p.start()
        self.addCleanup(p.stop)

    def use_states(self, *keys):
        self.set(C, "STATES", {k: C.TABLE[k]["slug"] for k in keys})
        self.set(C, "GRAPH_NAME", G.graph_name(keys))
        self.set(C, "MERGED_PBF", C.DATA / "osm" / f"{C.GRAPH_NAME}-{C.SNAPSHOT}.osm.pbf")

    def extracts(self) -> list[Path]:
        out = []
        for slug in C.STATES.values():
            p = C.OSM_IN / f"{slug}-{C.SNAPSHOT}.osm.pbf"
            p.write_bytes(b"extract " + slug.encode())
            out.append(p)
        return out


class Imports(Steps):
    def test_common_reads_the_states_of_the_environment(self):
        # four states: the graph is named by their count, and so is the merged input
        self.assertEqual(IMPORTED, {"states": {k: C.TABLE[k]["slug"] for k in ("pa", "oh", "ca", "ny")},
                                    "graph_name": "us4", "map_time": "", "merged": "us4-261130.osm.pbf"})

    def test_a_map_time_that_is_not_one_ends_the_import_of_common(self):
        spec = importlib.util.spec_from_file_location("common_with_a_bad_map_time", ROUTING / "common.py")
        for bad in ("2026-13-29T21:20:59Z", "2026-11-29T21:20:59Z junk"):
            with self.subTest(bad), mock.patch.dict(os.environ, {"BEAMLINE_ROUTING_MAP_TIME": bad}):
                with self.assertRaises(SystemExit) as cm:
                    spec.loader.exec_module(importlib.util.module_from_spec(spec))  # not put in sys.modules
                self.assertIn("BEAMLINE_ROUTING_MAP_TIME", str(cm.exception.code))
        self.assertNotIn("common_with_a_bad_map_time", sys.modules)
        with mock.patch.dict(os.environ, {"BEAMLINE_ROUTING_MAP_TIME": MAP_TIME}):
            good = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(good)
        self.assertEqual(good.MAP_TIME, MAP_TIME)

    def test_fetch_boundaries_lists_every_state_and_the_country(self):
        self.assertEqual(fetch_boundaries.RELATIONS, G.boundary_relations(G.state_table()))
        self.assertEqual(len(fetch_boundaries.RELATIONS), 52)

    def test_a_map_time_on_the_command_line_is_not_read_from_a_file(self):
        # the stand-in osmium has no reader: reading a header here would fail
        self.assertEqual(fetch_boundaries.map_time(MAP_TIME), MAP_TIME)

    def test_the_pairs_step_is_part_of_all(self):
        self.assertEqual(list(build.STEPS)[-2:], ["packs", "pairs"])


class Inputs(Steps):
    def setUp(self):
        super().setUp()
        self.runs, self.opened, self.waited = [], [], []
        self.merge_returncode, self.driveways_error = 0, None
        self.set(C, "wait_for_osm_input", self.wait)
        self.set(C, "run_measured", self.run_measured)
        self.set(build.driveways, "open_entrances", self.open_entrances)
        self.set(C, "record_measurement", lambda key, value: None)
        self.temporary = C.MERGED_PBF.with_name(f"pa-oh-ca-{C.SNAPSHOT}.merged.osm.pbf")

    def wait(self, name):
        """The download, if one is running, ends while waiting."""
        self.waited.append(name)
        p = C.OSM_IN / name
        if not p.exists():
            p.write_bytes(b"downloaded " + name.encode())
        return p

    def run_measured(self, cmd, log, env=None, cwd=None):
        self.runs.append(list(cmd))
        Path(cmd[cmd.index("--output") + 1]).write_bytes(b"merged")
        return {"returncode": self.merge_returncode, "log": "logs/osmium_merge.log"}

    def open_entrances(self, pbf, out):
        self.opened.append((pbf, out))
        if self.driveways_error:
            raise self.driveways_error
        out.write_bytes(b"graph input")
        return {"driveways_opened": 2}

    def run_inputs(self):
        with mock.patch("shutil.which", return_value="/usr/bin/osmium"):
            return quiet(build.step_inputs, False)

    def built_then_deleted(self, *gone):
        """step_inputs once, then the extracts of the states [gone] deleted."""
        self.extracts()
        self.run_inputs()
        self.runs.clear(), self.opened.clear(), self.waited.clear()
        for s in gone:
            (C.OSM_IN / f"{C.STATES[s]}-{C.SNAPSHOT}.osm.pbf").unlink()

    def test_several_states_are_merged_with_osmium_and_the_extracts_stay(self):
        pbfs = self.extracts()
        merged = self.temporary
        self.run_inputs()
        self.assertEqual(self.runs, [["/usr/bin/osmium", "merge", "--verbose", "--overwrite", "--output", merged, *pbfs]])
        self.assertEqual(self.opened, [(merged, C.MERGED_PBF)])
        self.assertFalse(merged.exists())
        self.assertTrue(C.MERGED_PBF.exists())
        self.assertTrue(all(p.exists() for p in pbfs))

    def test_every_extract_is_waited_for(self):
        self.run_inputs()  # none here yet: a first build waits for a download still running
        self.assertEqual(self.waited, [f"{C.STATES[s]}-{C.SNAPSHOT}.osm.pbf" for s in ("pa", "oh", "ca")])
        self.assertTrue(C.MERGED_PBF.exists())

    def test_a_failed_merge_ends_the_step_and_leaves_no_temporary_file(self):
        self.extracts()
        self.merge_returncode = 1
        with self.assertRaises(SystemExit) as cm:
            self.run_inputs()
        self.assertEqual(cm.exception.code, "osmium merge failed, see logs/osmium_merge.log")
        self.assertEqual(self.opened, [])
        self.assertFalse(self.temporary.exists())
        self.assertFalse(C.MERGED_PBF.exists())
        self.assertFalse((build.STAMPS / "inputs.json").exists())

    def test_a_failed_driveways_pass_leaves_no_temporary_file(self):
        self.extracts()
        self.driveways_error = OSError("made-up read error")
        with self.assertRaises(OSError):
            self.run_inputs()
        self.assertEqual(len(self.opened), 1)
        self.assertFalse(self.temporary.exists())
        self.assertFalse((build.STAMPS / "inputs.json").exists())

    def test_a_rerun_after_the_extracts_were_deleted_skips_without_waiting(self):
        self.built_then_deleted("pa", "oh", "ca")
        out = io.StringIO()
        with contextlib.redirect_stdout(out), mock.patch("shutil.which", return_value="/usr/bin/osmium"):
            build.step_inputs(False)
        self.assertEqual(out.getvalue(), "[inputs] the extracts are gone and the graph's input built from them is here, skipping\n")
        self.assertEqual((self.waited, self.runs, self.opened), ([], [], []))
        self.assertEqual(C.MERGED_PBF.read_bytes(), b"graph input")

    def test_a_rerun_with_some_extracts_deleted_fails_at_once_naming_them(self):
        self.built_then_deleted("oh", "ca")
        with self.assertRaises(SystemExit) as cm:
            self.run_inputs()
        names = [f"{C.STATES[s]}-{C.SNAPSHOT}.osm.pbf" for s in ("pa", "oh", "ca")]
        self.assertNotIn("\n", cm.exception.code)
        self.assertTrue(cm.exception.code.endswith(f": {names[1]}, {names[2]}"), cm.exception.code)
        self.assertEqual((self.waited, self.runs), ([], []))

    def test_a_rerun_without_the_extracts_and_another_driveways_rule_fails_at_once(self):
        self.built_then_deleted("pa", "oh", "ca")
        self.set(build.driveways, "RULE", "another rule")
        with self.assertRaises(SystemExit):
            self.run_inputs()
        self.assertEqual((self.waited, self.runs), ([], []))

    def test_a_forced_rerun_without_the_extracts_fails_at_once(self):
        self.built_then_deleted("pa", "oh", "ca")
        with mock.patch("shutil.which", return_value="/usr/bin/osmium"), self.assertRaises(SystemExit):
            quiet(build.step_inputs, True)
        self.assertEqual((self.waited, self.runs), ([], []))

    def test_a_stamp_of_other_extracts_does_not_stop_the_wait(self):
        self.use_states("pa", "oh")
        self.built_then_deleted("pa", "oh")
        self.use_states("pa", "oh", "ca")  # another graph: its extracts may still be downloading
        self.run_inputs()
        self.assertEqual(len(self.waited), 3)

    def test_a_rerun_without_the_extracts_or_the_graphs_input_fails_at_once(self):
        self.built_then_deleted("pa", "oh", "ca")
        C.MERGED_PBF.unlink()
        with self.assertRaises(SystemExit):
            self.run_inputs()
        self.assertEqual((self.waited, self.runs), ([], []))

    def test_several_states_without_osmium_end_with_one_line_before_the_wait(self):
        with mock.patch("shutil.which", return_value=None), self.assertRaises(SystemExit) as cm:
            quiet(build.step_inputs, False)
        self.assertIn("osmium-tool", str(cm.exception.code))
        self.assertNotIn("\n", str(cm.exception.code))
        self.assertEqual((self.runs, self.waited), ([], []))

    def test_one_state_uses_its_extract_unmerged(self):
        self.use_states("pa")
        pbfs = self.extracts()
        with mock.patch("shutil.which", return_value=None):  # no osmium needed
            quiet(build.step_inputs, False)
        self.assertEqual(self.runs, [])
        self.assertEqual(self.opened, [(pbfs[0], C.DATA / "osm" / f"pa-{C.SNAPSHOT}.osm.pbf")])
        self.assertTrue(pbfs[0].exists())


class Boundaries(Steps):
    def setUp(self):
        super().setUp()
        self.runs = []
        self.set(C, "run_measured", self.run_measured)

    def run_measured(self, cmd, log, env=None, cwd=None):
        self.runs.append(list(cmd))
        log.parent.mkdir(parents=True, exist_ok=True)
        log.write_text('[boundaries] made up\n{"relations": 52}\n')
        C.BOUNDARIES_PBF.parent.mkdir(parents=True, exist_ok=True)
        C.BOUNDARIES_PBF.write_bytes(b"boundaries")
        return {"returncode": 0, "log": "logs/fetch_boundaries.log"}

    def test_a_given_map_time_reads_no_extract(self):
        self.set(C, "MAP_TIME", MAP_TIME)  # and no extract is in data/osm
        quiet(build.step_boundaries, False)
        self.assertEqual(self.runs[0][1:], [C.HERE / "fetch_boundaries.py", C.BOUNDARIES_PBF, MAP_TIME])
        stamp = json.loads((build.STAMPS / "boundaries.json").read_text())
        self.assertEqual(stamp["input_signature"], {"map_time": MAP_TIME, "relations": sorted(fetch_boundaries.RELATIONS)})
        quiet(build.step_boundaries, False)  # done: skipped without an extract
        self.assertEqual(len(self.runs), 1)

    def test_boundaries_of_another_relation_list_are_fetched_again(self):
        self.set(C, "MAP_TIME", MAP_TIME)
        quiet(build.step_boundaries, False)
        f = build.STAMPS / "boundaries.json"
        stamp = json.loads(f.read_text())
        stamp["input_signature"]["relations"] = sorted(fetch_boundaries.RELATIONS)[:11]
        f.write_text(json.dumps(stamp))
        quiet(build.step_boundaries, False)
        self.assertEqual(len(self.runs), 2)

    def test_without_a_map_time_the_first_states_extract_is_named(self):
        self.set(C, "MAP_TIME", "")
        quiet(build.step_boundaries, False)
        self.assertEqual(self.runs[0][1:], [C.HERE / "fetch_boundaries.py", C.BOUNDARIES_PBF,
                                            C.OSM_IN / f"{C.STATES['pa']}-{C.SNAPSHOT}.osm.pbf"])

    def test_without_a_map_time_a_stamp_without_the_relations_is_fetched_again(self):
        # a stamp of the boundaries of fewer relations, written before the list was part of it
        self.set(C, "MAP_TIME", "")
        self.extracts()
        quiet(build.step_boundaries, False)
        f = build.STAMPS / "boundaries.json"
        stamp = json.loads(f.read_text())
        self.assertEqual(stamp["input_signature"]["relations"], sorted(fetch_boundaries.RELATIONS))
        del stamp["input_signature"]["relations"]
        f.write_text(json.dumps(stamp))
        quiet(build.step_boundaries, False)
        self.assertEqual(len(self.runs), 2)


class MakePack(Steps):
    """make_pack with valhalla_build_extract and the tile headers left out."""

    def setUp(self):
        super().setUp()
        self.returncode = 0
        self.tiles = [{"path": "2/000/100.gph", "level": 2, "bytes": 100, "sha256": "s1", "build_id": 18098,
                       "dataset_id": 5, "version": "3.9.1"}]
        self.set(C, "run_measured", lambda cmd, log, env=None, cwd=None: {"returncode": self.returncode,
                                                                          "log": "logs/extract_pa.log"})
        self.set(C, "file_hash", lambda path: "made-up")
        self.set(build, "tar_manifest", lambda tar: self.tiles)

    def cut(self):
        gj = C.PACKS / "_polygons" / "pa"
        gj.mkdir(parents=True)
        tar = C.PACKS / "pa" / f"routing-pa-{C.SNAPSHOT}.tar"
        tar.parent.mkdir(parents=True)
        tar.write_bytes(b"tar")
        return build.make_pack("pa", gj)

    def test_pennsylvania_alone_keeps_its_graph_build_form(self):
        self.use_states("pa")
        self.assertEqual(self.cut()["graph_build"], "261130-pa-v3.9.1-b18098")
        man = json.loads((C.PACKS / "pa" / "manifest.json").read_text())
        self.assertEqual(man["graph_build"], "261130-pa-v3.9.1-b18098")

    def test_four_states_through_common_and_make_pack(self):
        # the states and the graph's name common.py made of ENV's four states
        self.set(C, "STATES", IMPORTED["states"])
        self.set(C, "GRAPH_NAME", IMPORTED["graph_name"])
        self.assertEqual(C.GRAPH_NAME, "us4")
        self.assertEqual(IMPORTED["merged"], "us4-261130.osm.pbf")
        self.assertEqual(self.cut()["graph_build"], "261130-us4-v3.9.1-b18098")
        man = json.loads((C.PACKS / "pa" / "manifest.json").read_text())
        self.assertEqual(man["graph_build"], "261130-us4-v3.9.1-b18098")

    def test_a_failed_extract_raises(self):
        self.returncode = 1
        with self.assertRaises(RuntimeError) as cm:
            self.cut()
        self.assertEqual(str(cm.exception), "valhalla_build_extract failed for pa, see logs/extract_pa.log")

    def test_a_cut_without_a_tile_raises(self):
        self.tiles = []
        with self.assertRaises(RuntimeError) as cm:
            self.cut()
        self.assertEqual(str(cm.exception), "the cut of pa holds no tile")
        self.assertFalse((C.PACKS / "pa" / "manifest.json").exists())


class Packs(Steps):
    """step_packs with a stand-in make_pack (valhalla_build_extract and the tile headers need Valhalla)."""

    def setUp(self):
        super().setUp()
        for slug in C.STATES.values():
            (C.OSM_IN / f"{slug}.poly").write_text(POLY)
        self.failing: set[str] = set()
        self.builds: dict[str, str] = {}
        self.set(build, "make_pack", self.make_pack)

    def make_pack(self, state, gj_dir):
        self.assertTrue((gj_dir / f"{state}.geojson").exists())
        out = C.PACKS / state
        out.mkdir(parents=True, exist_ok=True)
        (out / f"routing-{state}-{C.SNAPSHOT}.tar").write_bytes(b"half")
        if state in self.failing:
            raise RuntimeError(f"valhalla_build_extract failed for {state}, see logs/extract_{state}.log")
        tiles = {"pa": ["0/000/001.gph", "2/000/100.gph"], "oh": ["0/000/001.gph", "2/000/200.gph"],
                 "ca": ["2/000/300.gph"]}[state]
        man = {"graph_build": self.builds.get(state, f"261130-{C.GRAPH_NAME}-v3.9.1-b7"),
               "tiles": [{"path": p, "level": int(p[0]), "bytes": 100, "sha256": p} for p in tiles]}
        (out / "manifest.json").write_text(json.dumps(man))
        return {"tiles": len(tiles), "tar_bytes": 4, "levels": {"0": {"tiles": 1, "bytes": 100}},
                "graph_build": man["graph_build"]}

    def report(self) -> dict:
        return json.loads(build.REPORT.read_text())

    def cut_states(self) -> list[str]:
        cut = []
        self.set(build, "make_pack", lambda state, gj: cut.append(state) or self.make_pack(state, gj))
        return cut

    def test_a_failed_cut_of_three_costs_its_state_only(self):
        self.failing = {"oh"}
        quiet(build.step_packs, False)  # no SystemExit: two packs were cut
        r = self.report()
        self.assertEqual(r["format"], "beamline-routing-build-report/1")
        self.assertEqual((r["snapshot"], r["graph_name"], r["graph_build"]), ("261130", "pa-oh-ca", "261130-pa-oh-ca-v3.9.1-b7"))
        self.assertEqual(list(r["states"]), ["pa", "oh", "ca"])
        self.assertEqual({s: e["cut"] for s, e in r["states"].items()}, {"pa": "ok", "oh": "failed", "ca": "ok"})
        self.assertEqual(r["states"]["oh"]["error"], "valhalla_build_extract failed for oh, see logs/extract_oh.log")
        self.assertEqual(r["shared_tiles"], [])  # pa and ca share no tile; oh has no pack
        self.assertFalse((C.PACKS / "oh").exists())
        self.assertTrue((C.PACKS / "ca" / "manifest.json").exists())
        self.assertTrue((build.STAMPS / "packs.json").exists())

    def test_shared_tiles_of_the_cut_packs(self):
        quiet(build.step_packs, False)
        self.assertEqual(self.report()["shared_tiles"],
                         [{"states": ["oh", "pa"], "tiles": 1, "bytes": 100, "identical": True}])

    def test_no_pack_cut_fails_the_step_and_the_report_is_written(self):
        self.failing = {"pa", "oh", "ca"}
        with self.assertRaises(SystemExit) as cm:
            quiet(build.step_packs, False)
        self.assertTrue(cm.exception.code)  # a message: exit status 1
        self.assertIn("no pack was cut", cm.exception.code)
        r = self.report()
        self.assertIsNone(r["graph_build"])
        self.assertEqual({e["cut"] for e in r["states"].values()}, {"failed"})
        self.assertEqual(sorted(p.name for p in C.PACKS.iterdir()), ["_polygons", "report.json"])
        self.assertFalse((build.STAMPS / "packs.json").exists())

    def test_the_step_is_done_only_with_its_report(self):
        cut = self.cut_states()
        quiet(build.step_packs, False)
        quiet(build.step_packs, False)  # done
        self.assertEqual(cut, ["pa", "oh", "ca"])
        build.REPORT.unlink()
        quiet(build.step_packs, False)
        self.assertEqual(cut, ["pa", "oh", "ca"] * 2)
        self.assertTrue(build.REPORT.exists())

    def test_a_write_of_the_report_that_breaks_off_leaves_the_last_one_whole(self):
        quiet(build.step_packs, False)
        before = build.REPORT.read_text()
        with mock.patch.object(C, "save_json", broken_write), self.assertRaises(OSError):
            quiet(build.step_packs, True)
        self.assertEqual(build.REPORT.read_text(), before)

    def test_different_graph_builds_fail_the_step(self):
        self.builds = {"oh": "261130-pa-oh-ca-v3.9.1-b8"}
        with self.assertRaises(SystemExit) as cm:
            quiet(build.step_packs, False)
        self.assertIn("pa, ca 261130-pa-oh-ca-v3.9.1-b7", cm.exception.code)
        self.assertIn("oh 261130-pa-oh-ca-v3.9.1-b8", cm.exception.code)
        self.assertIsNone(self.report()["graph_build"])


def broken_write(path, obj):
    """C.save_json that breaks off half-way, as on a full disk."""
    path.write_text(json.dumps(obj)[:20])
    raise OSError("made-up: no space left")


class Pairs(Steps):
    def setUp(self):
        super().setUp()
        self.asked, self.configs = [], []
        self.set(route_lib, "actor", lambda cfg: self.configs.append(cfg) or "actor")
        self.set(route_lib, "request", lambda locs: {"locations": locs})
        self.set(route_lib, "route", self.route)
        C.BUILD_CONFIG.parent.mkdir(parents=True)
        C.BUILD_CONFIG.write_text(json.dumps({"mjolnir": {"tile_dir": "x", "tile_extract": "x.tar"}, "logging": {"type": "std_out"}}))

    def route(self, actor, req):
        self.asked.append(req["locations"])
        return {"trip": {"summary": {"length": 100.0, "time": 3600.0}}}

    def write_report(self, shared):
        build.REPORT.parent.mkdir(parents=True, exist_ok=True)
        build.REPORT.write_text(json.dumps({"format": "beamline-routing-build-report/1", "shared_tiles": shared}))

    def test_every_pair_that_shares_a_tile_is_routed_on_the_uncut_tiles(self):
        self.write_report([{"states": ["ca", "oh"], "tiles": 1, "bytes": 1, "identical": True},
                           {"states": ["oh", "pa"], "tiles": 1, "bytes": 1, "identical": True}])
        quiet(build.step_pairs, False)
        r = json.loads(build.REPORT.read_text())
        self.assertEqual(r["pair_check"], [
            {"states": ["ca", "oh"], "result": "routed", "detail": "100.0 km, 60 min"},
            {"states": ["oh", "pa"], "result": "routed", "detail": "100.0 km, 60 min"}])
        self.assertEqual(self.asked[1], [G.box_centre(C.TABLE["oh"]["bbox"]), G.box_centre(C.TABLE["pa"]["bbox"])])
        self.assertEqual(self.configs[0]["mjolnir"], {"tile_dir": str(C.TILE_DIR), "tile_extract": "", "traffic_extract": ""})

    def test_an_engine_that_cannot_be_opened_is_each_pairs_result(self):
        self.write_report([{"states": ["oh", "pa"], "tiles": 1, "bytes": 1, "identical": True}])
        self.set(route_lib, "actor", mock.Mock(side_effect=RuntimeError("no tiles in the folder")))
        quiet(build.step_pairs, False)  # no SystemExit: the check gates nothing
        self.assertEqual(json.loads(build.REPORT.read_text())["pair_check"],
                         [{"states": ["oh", "pa"], "result": "not routed", "detail": "no tiles in the folder"}])

    def test_one_state_does_nothing(self):
        self.use_states("pa")
        quiet(build.step_pairs, False)
        self.assertFalse(build.REPORT.exists())
        self.assertEqual(self.configs, [])

    def test_a_checked_report_is_skipped(self):
        self.write_report([{"states": ["oh", "pa"], "tiles": 1, "bytes": 1, "identical": True}])
        quiet(build.step_pairs, False)
        quiet(build.step_pairs, False)  # done
        self.assertEqual(len(self.asked), 1)
        quiet(build.step_pairs, True)
        self.assertEqual(len(self.asked), 2)

    def test_no_pair_opens_no_engine(self):
        self.write_report([])
        quiet(build.step_pairs, False)
        self.assertEqual(json.loads(build.REPORT.read_text())["pair_check"], [])
        self.assertEqual((self.configs, self.asked), ([], []))

    def test_a_missing_or_unreadable_report_ends_the_step_with_one_line(self):
        for name, text in (("missing", None), ("not json", "{half"), ("no shared_tiles", "{}"), ("a list", "[]"),
                           ("a pair of one state", '{"shared_tiles": [{"states": ["pa"]}]}')):
            with self.subTest(name):
                build.REPORT.unlink(missing_ok=True)
                if text is not None:
                    self.write_report([])
                    build.REPORT.write_text(text)
                with self.assertRaises(SystemExit) as cm:
                    quiet(build.step_pairs, False)
                self.assertTrue(cm.exception.code.startswith("[pairs] "), cm.exception.code)
                self.assertIn("run the packs step first", cm.exception.code)
                self.assertNotIn("\n", cm.exception.code)
        self.assertEqual(self.configs, [])

    def test_no_road_near_a_centre_is_asked_with_the_wide_search(self):
        self.write_report([{"states": ["oh", "pa"], "tiles": 1, "bytes": 1, "identical": True}])

        def route(actor, req):
            self.asked.append(req["locations"])
            if all(loc.get("search_cutoff") == G.WIDE_SEARCH_M for loc in req["locations"]):
                return {"trip": {"summary": {"length": 100.0, "time": 3600.0}}}
            return {"error": "171 No suitable edges near location"}
        self.set(route_lib, "route", route)
        quiet(build.step_pairs, False)
        self.assertEqual(json.loads(build.REPORT.read_text())["pair_check"], [
            {"states": ["oh", "pa"], "result": "routed", "detail": "wide search (search_cutoff 150000 m): 100.0 km, 60 min"}])
        self.assertEqual(len(self.asked), 2)

    def test_a_write_of_the_pair_check_that_breaks_off_leaves_the_packs_report_whole(self):
        self.write_report([{"states": ["oh", "pa"], "tiles": 1, "bytes": 1, "identical": True}])
        before = build.REPORT.read_text()
        with mock.patch.object(C, "save_json", broken_write), self.assertRaises(OSError):
            quiet(build.step_pairs, False)
        self.assertEqual(build.REPORT.read_text(), before)


if __name__ == "__main__":
    unittest.main()
