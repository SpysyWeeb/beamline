"""build_pack.py without Planetiler: the state it reads from the state table, the tile extent it hands to
Planetiler, the build record, and the outline census_clip.write_geojson writes.

Stand-in modules: build_pack.py imports pyshp (`shapefile`) through census_clip.py and `pmtiles` through
finish_pack.py. Where one of these (or shapely, psutil) cannot be imported, this test puts an empty
stand-in module into sys.modules for as long as build_pack.py is imported. Afterwards it takes the
stand-ins out of sys.modules again, together with every module of packbuilder/map imported meanwhile
(they hold names from the stand-ins), so no other test meets them. Nothing here reads a shapefile or a
PMTiles file: the MD5 check, the profile jar, the outline writer and Planetiler itself are replaced by
fakes, in a made-up repository folder.

    python3 -m unittest discover -s packbuilder/map/tests
"""
import contextlib
import importlib
import importlib.util
import io
import json
import os
import sys
import tempfile
import types
import unittest
from pathlib import Path
from unittest import mock

MAP_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(MAP_DIR))

# top-level package -> its submodules that build_pack.py's imports need
OUTSIDE_PACKAGES = {"shapefile": [], "shapely": ["shapely.geometry"], "psutil": [],
                    "pmtiles": ["pmtiles.reader", "pmtiles.tile", "pmtiles.writer"]}
STOOD_IN = set()  # the packages that were replaced by stand-ins


class Placeholder:
    """A name imported from a stand-in module."""


class StandIn(types.ModuleType):
    """An empty module: every name imported from it is a Placeholder."""

    def __getattr__(self, name):
        if name.startswith("__"):
            raise AttributeError(name)
        return Placeholder()


def in_map_dir(module) -> bool:
    file = getattr(module, "__file__", None)
    return bool(file) and Path(file).resolve().is_relative_to(MAP_DIR)


@contextlib.contextmanager
def stand_ins():
    """Stand-ins for the outside packages that cannot be imported, while the body runs. On exit, when any
    was needed, the stand-ins and every module of packbuilder/map imported meanwhile leave sys.modules
    (the caller keeps the module objects it holds)."""
    before = set(sys.modules)
    added = []
    for top, subs in OUTSIDE_PACKAGES.items():
        try:
            for name in (top, *subs):
                importlib.import_module(name)
        except ImportError:
            STOOD_IN.add(top)
            for name in (top, *subs):
                if name not in sys.modules:
                    sys.modules[name] = StandIn(name)
                    added.append(name)
    try:
        yield
    finally:
        if added:
            for name in set(sys.modules) - before:
                if name in added or in_map_dir(sys.modules[name]):
                    del sys.modules[name]


def load_build_pack(env: dict | None = None):
    """A fresh copy of build_pack.py, imported with only the given BEAMLINE_* variables set (it reads them
    at import)."""
    environ = {k: v for k, v in os.environ.items() if not k.startswith("BEAMLINE_")}
    environ.update(env or {})
    spec = importlib.util.spec_from_file_location("build_pack_under_test", MAP_DIR / "build_pack.py")
    module = importlib.util.module_from_spec(spec)
    with stand_ins(), mock.patch.dict(os.environ, environ, clear=True):
        spec.loader.exec_module(module)
    return module


def box_outline(box) -> dict:
    """A one-feature GeoJSON outline: the rectangle of box [west, south, east, north]."""
    w, s, e, n = box
    return {"type": "FeatureCollection", "features": [{"type": "Feature", "properties": {}, "geometry": {
        "type": "Polygon", "coordinates": [[[w, s], [e, s], [e, n], [w, n], [w, s]]]}}]}


def poly_text(name: str, box) -> str:
    """An Osmosis .poly file (Geofabrik's form) of one rectangle."""
    w, s, e, n = box
    points = [(w, s), (e, s), (e, n), (w, n), (w, s)]
    return "\n".join([name, "1", *(f"   {x:E}   {y:E}" for x, y in points), "END", "END", ""])


SOURCES = ("natural_earth_vector.gpkg.zip", "water-polygons-split-3857.zip", "land-polygons-split-3857.zip",
           "qrank.csv.gz", "pgf-encoding.zip")


def run_main(bp, root: Path, argv: list, clip_box, poly: str | None = None, ok: bool = False) -> dict:
    """bp.main() for argv in the made-up repository root. The outline writer writes the rectangle clip_box,
    `poly` (if given) is written as the state's data/osm/<slug>.poly, and Planetiler is a fake that only
    takes the command (and, with ok, writes a raw pack). Returns {"code", "cmd" (with the root as <REPO>),
    "record" (the raw build record, when ok), "finish_clip", "stdout"}."""
    bp.REPO = root
    bp.MAP = root / "data" / "map"
    bp.WORK = bp.MAP / "work"
    bp.SOURCES = bp.WORK / "data" / "sources"
    bp.OUT_DIR = root / bp.CONFIG["output_dir"]
    bp.RAW_DIR = root / bp.CONFIG["raw_dir"]
    jar = bp.MAP / "bin" / "profile.jar"
    jar.parent.mkdir(parents=True, exist_ok=True)
    jar.write_bytes(b"jar")
    bp.jar_path = lambda: jar
    bp.md5_ok = lambda path, wait_minutes=0: "0" * 32
    bp.SOURCES.mkdir(parents=True, exist_ok=True)
    manifest = {}
    for need in SOURCES:
        (bp.SOURCES / need).write_bytes(b"x")
        manifest[need] = {"sha256": "0" * 64, "bytes": 1, "last_modified": "-", "url": "-"}
    (bp.SOURCES / "manifest.json").write_text(json.dumps(manifest))
    clip_src = root / bp.CONFIG["clip"]["file"]
    clip_src.parent.mkdir(parents=True, exist_ok=True)
    clip_src.write_bytes(b"census zip")
    if poly is not None:
        (root / "data" / "osm").mkdir(parents=True, exist_ok=True)
        slug = json.loads((MAP_DIR.parents[1] / "packbuilder/states/states.json").read_text())["states"][argv[0]]["slug"]
        (root / "data" / "osm" / f"{slug}.poly").write_text(poly)

    def write_geojson(usps, out):
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(json.dumps(box_outline(clip_box)))

    got = {}

    def run_measured(cmd, log_path, cwd=None, env=None):
        got["cmd"] = [str(c) for c in cmd]
        if ok:
            raw = Path(next(c for c in got["cmd"] if c.startswith("--output="))[len("--output="):])
            raw.write_bytes(b"raw pack")
        return {"returncode": 0 if ok else 1, "command": list(got["cmd"]), "wall_seconds": 1.0,
                "peak_rss_gib": 0.1}

    def finish_and_record(raw, raw_record, out, record, clip, variant):
        got["finish_clip"] = clip
        return 0

    bp.write_geojson = write_geojson
    bp.run_measured = run_measured
    bp.finish_and_record = finish_and_record
    out = io.StringIO()
    with mock.patch.object(sys, "argv", ["build_pack.py", *argv]), contextlib.redirect_stdout(out):
        code = bp.main()
    records = sorted(bp.RAW_DIR.glob("*.build.json")) if bp.RAW_DIR.exists() else []
    return {"code": code, "stdout": out.getvalue(),
            "cmd": [c.replace(str(root), "<REPO>") for c in got["cmd"]] if "cmd" in got else None,
            "record": json.loads(records[0].read_text()) if records else None,
            "finish_clip": got.get("finish_clip")}


WEEKLY_ENV = {"BEAMLINE_SNAPSHOT": "261130", "BEAMLINE_THREADS": "2", "BEAMLINE_JAVA_HEAP": "3g"}
POI_DROP = ("--beamline_poi_drop_kinds=tree,shrub,crossing,street_lamp,bench,waste_basket,picnic_table,"
            "bicycle_parking,post_box,letter_box,switch,signal,buffer_stop,tram_crossing,turning_circle,"
            "turning_loop,loading_dock,camp_pitch,parking_space,vending_machine,milestone,public_bookcase,"
            "navigationaid,holding_position,census,boundary_stone,firepit,bbq,waste_disposal,drinking_water")
# Pennsylvania's Planetiler command under the weekly build's settings, as build_pack.py built it before it
# read the state table and worked out a tile extent (taken from that version with run_main). A deliberate
# change of the command (a new option, other POI kinds) changes this list too.
PA_WEEKLY_COMMAND = [
    "java", "-Xmx3g", "-jar", "<REPO>/data/map/bin/profile.jar", "--area=pa",
    "--osm-path=<REPO>/data/osm/pennsylvania-261130.osm.pbf",
    "--output=<REPO>/data/map/work/raw-v2/pa-261130-z14.pmtiles",
    "--minzoom=0", "--maxzoom=14", "--threads=2",
    "--clip=<REPO>/data/map/work/clip-v2/pa.geojson", "--clip-buffer=0",
    "--ne-path=<REPO>/data/map/work/data/sources/natural_earth_vector.gpkg.zip",
    "--osm-water-path=<REPO>/data/map/work/data/sources/water-polygons-split-3857.zip",
    "--osm-land-path=<REPO>/data/map/work/data/sources/land-polygons-split-3857.zip",
    "--landcover-path=<REPO>/data/map/work/empty-landcover.gpkg",
    "--tmpdir=<REPO>/data/map/work/tmp/pa-261130-z14",
    "--force", "--beamline_lanes_minzoom=14", "--beamline_top_zoom_clamp=true",
    "--beamline_buildings_detail_at_top=false", POI_DROP]

# Real boxes [west, south, east, north]: the envelope of Geofabrik's .poly of the state, and the box of the
# state's Census TIGER/Line 2026 outline (Alaska's after its parts east of 0 are left out; Pennsylvania's
# is the bounds of its published pack).
PA_POLY = [-80.52275, 39.6644, -74.68761, 42.51649]
PA_CLIP = [-80.519851, 39.719799, -74.689561, 42.516072]
IL_POLY = [-91.51608, 36.96731, -87.49264, 42.50941]
IL_CLIP = [-91.513079, 36.970298, -87.019935, 42.508481]
AK_POLY = [-180.0, 49.8089, 180.0, 72.98845]
AK_CLIP = [-179.231086, 51.175092, -129.974167, 71.439786]


class BuildPackTest(unittest.TestCase):

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def build(self, argv, clip_box, poly_box=None, env=WEEKLY_ENV, ok=False):
        return run_main(load_build_pack(env), self.root, argv, clip_box,
                        poly=None if poly_box is None else poly_text(argv[0], poly_box), ok=ok)

    def test_pennsylvania_command_is_the_same_as_before(self):
        r = self.build(["pa"], PA_CLIP, PA_POLY)
        self.assertEqual(PA_WEEKLY_COMMAND, r["cmd"])
        self.assertNotIn("tile extent", r["stdout"])

    def test_pennsylvania_command_with_build_config_defaults(self):
        r = self.build(["pa"], PA_CLIP, PA_POLY, env={})
        expected = [c.replace("261130", "261114") for c in PA_WEEKLY_COMMAND]
        expected[1], expected[9] = "-Xmx4g", "--threads=4"
        self.assertEqual(expected, r["cmd"])

    def test_pennsylvania_record_has_no_extent_and_the_outline_goes_to_the_finish_step(self):
        r = self.build(["pa"], PA_CLIP, PA_POLY, ok=True)
        rec = r["record"]
        self.assertIsNone(rec["extent"])
        self.assertIsNone(rec["bounds"])
        self.assertEqual({"file": "data/osm/pennsylvania-261130.osm.pbf", "md5": "0" * 32}, rec["osm"])
        self.assertEqual("PA", rec["clip"]["state"])
        self.assertEqual(self.root / "data/map/work/clip-v2/pa.geojson", r["finish_clip"])

    def test_illinois_gets_the_union_of_its_poly_and_outline_boxes(self):
        r = self.build(["il"], IL_CLIP, IL_POLY, ok=True)
        union = [-91.51608, 36.96731, -87.019935, 42.50941]
        self.assertEqual("--bounds=-91.51608,36.96731,-87.019935,42.50941", r["cmd"][-1])
        self.assertEqual(1, sum(c.startswith("--bounds=") for c in r["cmd"]))
        self.assertEqual("--osm-path=<REPO>/data/osm/illinois-261130.osm.pbf", r["cmd"][5])
        self.assertEqual(union, r["record"]["extent"])
        self.assertIsNone(r["record"]["bounds"], "an extent is never recorded as bounds")
        self.assertIsNotNone(r["finish_clip"], "the finish step still takes the header bounds from the outline")
        self.assertIn("tile extent", r["stdout"])

    def test_alaska_gets_the_outline_box(self):
        r = self.build(["ak"], AK_CLIP, AK_POLY, ok=True)
        self.assertEqual("--bounds=" + ",".join(str(v) for v in AK_CLIP), r["cmd"][-1])
        self.assertEqual(AK_CLIP, r["record"]["extent"])
        self.assertIsNone(r["record"]["bounds"])
        self.assertIsNotNone(r["finish_clip"])

    def test_extent_option_overrides_and_needs_no_poly(self):
        r = self.build(["pa", "--extent=-81,39,-74,43"], PA_CLIP, poly_box=None, ok=True)
        self.assertEqual(PA_WEEKLY_COMMAND + ["--bounds=-81.0,39.0,-74.0,43.0"], r["cmd"])
        self.assertEqual([-81.0, 39.0, -74.0, 43.0], r["record"]["extent"])
        self.assertIsNone(r["record"]["bounds"])

    def test_sample_area_keeps_its_meaning(self):
        r = self.build(["pa", "--bounds=-80.2,42.0,-79.9,42.2", "--tag", "erie"], PA_CLIP, poly_box=None, ok=True)
        self.assertEqual("--bounds=-80.2,42.0,-79.9,42.2", r["cmd"][-1])
        self.assertEqual(1, sum(c.startswith("--bounds=") for c in r["cmd"]))
        self.assertEqual("-80.2,42.0,-79.9,42.2", r["record"]["bounds"])
        self.assertIsNone(r["record"]["extent"])

    def test_bounds_and_extent_together_are_refused(self):
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            self.build(["pa", "--bounds=-80,42,-79,43", "--extent=-81,39,-74,43"], PA_CLIP, PA_POLY)

    def test_a_malformed_extent_is_refused(self):
        for bad in ("-81,39,-74", "-74,39,-81,43", "a,b,c,d"):
            with self.subTest(bad), contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                self.build(["pa", f"--extent={bad}"], PA_CLIP, PA_POLY)

    def test_an_extent_off_the_globe_empty_or_not_finite_is_refused(self):
        for bad in ("-181,39,-74,43", "-81,39,181,43", "-81,-91,-74,43", "-81,39,-74,91", "-81,39,-81,43",
                    "-81,43,-74,43", "nan,39,-74,43", "-81,39,inf,43", "-inf,39,-74,43"):
            err = io.StringIO()
            with self.subTest(bad):
                with contextlib.redirect_stderr(err), self.assertRaises(SystemExit):
                    self.build(["pa", f"--extent={bad}"], PA_CLIP, PA_POLY)
                self.assertIn("-180 <= W < E <= 180 and -90 <= S < N <= 90", err.getvalue())
        r = self.build(["pa", "--extent=-180,-90,180,90"], PA_CLIP, PA_POLY)
        self.assertEqual("--bounds=-180.0,-90.0,180.0,90.0", r["cmd"][-1])

    def test_a_missing_poly_stops_the_build(self):
        with self.assertRaisesRegex(SystemExit, r"data/osm/pennsylvania\.poly missing"):
            self.build(["pa"], PA_CLIP, poly_box=None)

    def test_any_state_of_the_table_is_accepted_and_others_are_not(self):
        r = self.build(["dc"], [-77.119759, 38.791645, -76.909395, 38.99511],
                       [-77.1201, 38.79099, -76.90906, 38.99603])
        self.assertEqual("--area=dc", r["cmd"][4])
        self.assertEqual("--osm-path=<REPO>/data/osm/district-of-columbia-261130.osm.pbf", r["cmd"][5])
        self.assertFalse(any(c.startswith("--bounds=") for c in r["cmd"]))
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            run_main(load_build_pack(WEEKLY_ENV), self.root, ["pr"], PA_CLIP)


class FinishAndRecordTest(unittest.TestCase):
    """The real finish_and_record, with finish() and map_part() faked: the outline goes to the finish step
    (which then sets the header bounds from it) unless the record has a sample area, `bounds`. A tile
    extent alone changes nothing there."""

    def test_the_outline_goes_to_the_finish_step_unless_bounds_is_set(self):
        bp = load_build_pack()
        memory = types.SimpleNamespace(rss=1 << 30)
        fake_psutil = types.SimpleNamespace(Process=lambda: types.SimpleNamespace(memory_info=lambda: memory))
        sample, extent = "-80.2,42.0,-79.9,42.2", [-91.51608, 36.96731, -87.019935, 42.50941]
        records = {"an old record, without the extent key": {"bounds": None},
                   "extent only": {"bounds": None, "extent": extent},
                   "bounds only": {"bounds": sample},
                   "bounds and extent": {"bounds": sample, "extent": extent}}
        for label, fields in records.items():
            with self.subTest(label), tempfile.TemporaryDirectory() as d:
                root = Path(d)
                raw, raw_record, clip = root / "raw.pmtiles", root / "raw.build.json", root / "clip.geojson"
                out = root / "out" / "pack.pmtiles"
                raw.write_bytes(b"raw pack")
                raw_record.write_text(json.dumps({"wall_seconds": 1.0, **fields}))
                got = {}

                def finish(src, dst, outline, force=False):
                    got["outline"] = outline
                    dst.write_bytes(b"pack")
                    return {"seconds": 0.5, "tiles_changed": 0}

                with mock.patch.object(bp, "finish", finish), mock.patch.object(bp, "map_part", lambda *a: {}), \
                        mock.patch.dict(sys.modules, {"psutil": fake_psutil}), \
                        contextlib.redirect_stdout(io.StringIO()):
                    code = bp.finish_and_record(raw, raw_record, out, out.with_suffix(".build.json"), clip, "z14")
                self.assertEqual(0, code)
                self.assertEqual(None if fields["bounds"] else clip, got["outline"])


class StandInTest(unittest.TestCase):

    def test_no_module_keeps_a_stand_in_after_the_import(self):
        load_build_pack()
        left = []
        for name, module in list(sys.modules.items()):
            if isinstance(module, StandIn):
                left.append(name)
            left += [f"{name}.{key}" for key, value in list(getattr(module, "__dict__", {}).items())
                     if isinstance(value, (StandIn, Placeholder))]
        self.assertEqual([], left)


class WriteGeojsonTest(unittest.TestCase):
    """census_clip.write_geojson with the Census file replaced by a made-up outline."""

    def setUp(self):
        with stand_ins():
            import census_clip
        if "shapely" in STOOD_IN:
            self.skipTest("shapely cannot be imported here, so census_clip.py holds a stand-in of it")
        self.census_clip = census_clip
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.out = Path(tmp.name) / "clip.geojson"

    def write(self, geometry: dict):
        from shapely.geometry import shape
        rec = {"STUSPS": "XX", "NAME": "Somewhere", "GEOID": "99"}
        with mock.patch.object(self.census_clip, "state_outline", lambda usps: (rec, shape(geometry))):
            _, written = self.census_clip.write_geojson("XX", self.out)
        return json.loads(self.out.read_text(encoding="utf-8"))["features"][0]["geometry"], written

    def test_parts_beyond_the_180th_meridian_are_left_out(self):
        mainland = [[(-160.0, 58.0), (-150.0, 58.0), (-150.0, 65.0), (-160.0, 65.0), (-160.0, 58.0)]]
        near_islands = [[(172.5, 52.7), (173.5, 52.7), (173.5, 53.0), (172.5, 53.0), (172.5, 52.7)]]
        geometry, written = self.write({"type": "MultiPolygon", "coordinates": [mainland, near_islands]})
        self.assertEqual(1, len(geometry["coordinates"]))
        self.assertEqual((-160.0, 58.0, -150.0, 65.0), written.bounds)

    def test_an_outline_west_of_zero_is_written_as_the_census_gives_it(self):
        from shapely.geometry import mapping, shape
        ring = [(-80.5, 39.7), (-74.7, 39.7), (-74.7, 42.5), (-80.5, 42.5), (-80.5, 39.7)]
        island = [(-75.0, 39.0), (-74.9, 39.0), (-74.9, 39.1), (-75.0, 39.0)]
        for geometry in ({"type": "Polygon", "coordinates": [ring]},
                         {"type": "MultiPolygon", "coordinates": [[ring], [island]]}):
            with self.subTest(geometry["type"]):
                written, _ = self.write(geometry)
                self.assertEqual(json.loads(json.dumps(mapping(shape(geometry)))), written)


if __name__ == "__main__":
    unittest.main()
