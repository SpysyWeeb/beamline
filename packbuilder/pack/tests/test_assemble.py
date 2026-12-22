"""Tests of packbuilder/pack/assemble.py and android/scripts/read_pack.py on tiny made-up inputs.

    python -m unittest discover packbuilder/pack/tests
"""
import contextlib
import hashlib
import io
import json
import re
import shutil
import sqlite3
import subprocess
import sys
import tarfile
import tempfile
import unittest
from datetime import datetime, timezone
from pathlib import Path
from unittest import mock

REPO = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(REPO / "packbuilder" / "pack"))
sys.path.insert(0, str(REPO / "packbuilder" / "catalog"))
sys.path.insert(0, str(REPO / "android" / "scripts"))
sys.path.insert(0, str(REPO / "tools"))
import assemble  # noqa: E402
import catalog_format  # noqa: E402
import export_packs_repo  # noqa: E402
import read_pack  # noqa: E402

FP = "97c8d281115ec4d4b186051b18efe3f15bb5b1c74d60902854665f83d228d73a"  # the street keys of pack version 3
OSM = "© OpenStreetMap contributors"


def sha(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


class Inputs:
    """One made-up set of builder outputs for PA in a temporary folder."""

    def __init__(self, root: Path, map_snapshot="2026-11-14", search_fp=FP, addr_fp=FP, map_sha=None,
                 engine="3.9.1", table="2", schema="4.15.2", tile_type="mvt"):
        self.root = root
        pm = b"PMTiles\x03" + bytes(200)
        self.map = root / "pa-261114-z14.pmtiles"
        self.map.write_bytes(pm)
        info = {"schema": "protomaps-basemap", "schema_version": schema, "min_zoom": 0, "max_zoom": 14,
                "tile_type": tile_type, "schema_extensions": {"lanes_minzoom": 14, "top_zoom": 14},
                "clip": {"file": "data/map/work/data/census/tl_2026_us_state.zip", "sha256": "b" * 64, "state": "PA"},
                "osm_snapshot": map_snapshot, "bounds": [-80.5, 39.7, -74.7, 42.5],
                "bytes": len(pm), "sha256": map_sha or sha(pm)}
        self.map.with_suffix(".map.json").write_text(json.dumps(info), encoding="utf-8")
        self.routing = root / "routing"
        self.routing.mkdir()
        buf = io.BytesIO()
        with tarfile.open(fileobj=buf, mode="w", format=tarfile.USTAR_FORMAT) as t:
            data = bytes(range(64)) * 20
            ti = tarfile.TarInfo("index.bin")
            ti.size = len(data)
            t.addfile(ti, io.BytesIO(data))
        tar = buf.getvalue()
        (self.routing / "routing-pa-261114.tar").write_bytes(tar)
        (self.routing / "manifest.json").write_text(json.dumps({
            "format": "beamline-routing-pack/1", "state": "pa", "snapshot": "261114",
            "graph_build": f"261114-pa-oh-v{engine}-b53087", "valhalla_version": engine,
            "tar": "routing-pa-261114.tar", "tar_bytes": len(tar), "tar_sha256": sha(tar), "tiles": []}), encoding="utf-8")
        self.search = root / "pa-search.sqlite"
        self.db(self.search, {"schema_version": "1", "state": "PA", "addr_key_table_version": table,
                              "addr_key_fingerprint": search_fp, "ranking_sha256": "c" * 64,
                              "osm_source": "data/osm/pennsylvania-261114.osm.pbf"}, rows=50)
        self.addresses = root / "pa-addresses-slim.sqlite"
        self.db(self.addresses, {"schema_version": "1", "state": "PA", "normalisation_table_version": table,
                                 "key_fingerprint": addr_fp, "variant": "slim (device file)",
                                 "osm_extract": "pennsylvania-261114.osm.pbf",
                                 "credit": f"{OSM}; U.S. Census Bureau TIGER/Line; USDOT National Address Database"}, rows=500)

    @staticmethod
    def db(p: Path, meta: dict, rows: int):
        con = sqlite3.connect(p)
        con.execute("CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT)")
        con.executemany("INSERT INTO meta VALUES (?,?)", list(meta.items()))
        con.execute("CREATE TABLE filler(x TEXT)")
        con.executemany("INSERT INTO filler VALUES (?)", [("x" * 100,)] * rows)
        con.commit()
        con.close()

    def src(self):
        return {"map": str(self.map), "routing": str(self.routing), "search": str(self.search),
                "addresses": str(self.addresses)}


CREATED = datetime(2026, 11, 16, 4, 5, tzinfo=timezone.utc)


class AssembleTest(unittest.TestCase):

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.out = self.root / "out"

    def tearDown(self):
        self.tmp.cleanup()

    def run_ok(self, inputs, with_addresses=True):
        return assemble.assemble("pa", inputs.src(), self.out, with_addresses, True, True, CREATED)

    def test_archive_and_folder_are_format_3_and_verify(self):
        r = self.run_ok(Inputs(self.root))
        tar = self.out / "us-pa-2026-11-14.tar"
        self.assertTrue(tar.is_file())
        m = read_pack.read_manifest(tar)
        self.assertEqual(3, m["manifest_version"])
        self.assertEqual(202611160405, m["pack_version"])
        self.assertEqual(202611160405, r["pack_version"])
        self.assertEqual("2026-11-16T04:05:00Z", m["created_utc"])
        self.assertEqual([], read_pack.problems(m))
        self.assertTrue(read_pack.verify(tar, m))
        self.assertTrue(read_pack.verify(self.out / "us-pa", m))
        self.assertEqual(["map", "routing", "routing_index", "search", "addresses"], list(m["parts"]))
        self.assertEqual("tl_2026_us_state.zip", m["parts"]["map"]["clip"]["file"], "a file name, no local path")
        self.assertEqual({"lanes_minzoom": 14, "top_zoom": 14}, m["parts"]["map"]["schema_extensions"])
        self.assertEqual(FP, m["parts"]["search"]["addr_key_fingerprint"])
        self.assertEqual(FP, m["parts"]["addresses"]["key_fingerprint"])
        self.assertEqual("slim", m["parts"]["addresses"]["variant"])
        self.assertEqual(OSM, m["attribution"])
        self.assertEqual(f"{OSM}; U.S. Census Bureau TIGER/Line; USDOT National Address Database", read_pack.credit(m))
        self.assertEqual(OSM, read_pack.credit(m, skipped=("addresses",)))
        # manifest first, then the parts from the smallest to the largest
        with tarfile.open(tar) as t:
            members = t.getmembers()
        self.assertEqual("manifest.json", members[0].name)
        sizes = [e.size for e in members[1:]]
        self.assertEqual(sorted(sizes), sizes)
        self.assertTrue(all(e.isfile() and "/" not in e.name for e in members))
        # the routing index is the routing builder's manifest, byte for byte
        self.assertEqual((self.root / "routing" / "manifest.json").read_bytes(), (self.out / "us-pa" / "routing.json").read_bytes())

    def test_without_house_numbers(self):
        self.run_ok(Inputs(self.root), with_addresses=False)
        m = read_pack.read_manifest(self.out / "us-pa")
        self.assertNotIn("addresses", m["parts"])
        self.assertEqual([], read_pack.problems(m))
        self.assertEqual(OSM, read_pack.credit(m))

    def test_different_fingerprints_are_refused(self):
        with self.assertRaisesRegex(assemble.Refused, "different street keys"):
            self.run_ok(Inputs(self.root, addr_fp="d" * 64))
        self.assertFalse((self.out / "us-pa").exists())

    def test_different_snapshots_are_refused(self):
        with self.assertRaisesRegex(assemble.Refused, "not from one OpenStreetMap snapshot"):
            self.run_ok(Inputs(self.root, map_snapshot="2026-11-21"))

    def test_a_file_that_differs_from_its_record_is_refused(self):
        with self.assertRaisesRegex(assemble.Refused, "its record says"):
            self.run_ok(Inputs(self.root, map_sha="e" * 64))

    def test_read_pack_refuses_version_2(self):
        m = {"manifest_version": 2, "parts": {}}
        self.assertEqual(["manifest_version 2: an old pack format; rebuild the pack"], read_pack.problems(m))


class PackVersionTest(unittest.TestCase):
    """What a pack version stands for: the pack and the sources it is built from must match it."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.out = self.root / "out"

    def tearDown(self):
        self.tmp.cleanup()

    def refused(self, *words, **other):
        with self.assertRaises(assemble.Refused) as refusal:
            assemble.assemble("pa", Inputs(self.root, **other).src(), self.out, True, True, True, CREATED)
        for word in (*words, "a new value needs a new pack version"):
            self.assertIn(word, str(refusal.exception))
        self.assertFalse(self.out.exists())

    def test_another_route_engine_is_refused(self):
        self.refused("pack version 3 stands for routing valhalla_version 3.9.1, this pack has 3.10.0", engine="3.10.0")

    def test_another_street_table_is_refused(self):
        self.refused("search addr_key_table_version 2, this pack has 3",
                     "addresses normalisation_table_version 2, this pack has 3", table="3")

    def test_another_street_key_fingerprint_is_refused(self):
        self.refused(f"search addr_key_fingerprint {FP}, this pack has {'d' * 64}",
                     f"addresses key_fingerprint {FP}, this pack has {'d' * 64}", search_fp="d" * 64, addr_fp="d" * 64)

    def test_another_map_schema_is_refused(self):
        self.refused("map schema_major 4, this pack has 5", schema="5.0.0")

    def test_another_kind_of_map_tile_is_refused(self):
        self.refused("map tile_type mvt, this pack has mlt", tile_type="mlt")

    def test_another_format_of_a_part_is_refused(self):
        search_part = assemble.search_part

        def format_2(path, usps):
            part, snapshot = search_part(path, usps)
            return {**part, "format_version": 2}, snapshot
        with mock.patch.object(assemble, "search_part", format_2):
            self.refused("search format_version 1, this pack has 2")

    def test_a_newer_map_of_the_same_schema_is_assembled(self):
        assemble.assemble("pa", Inputs(self.root, schema="4.16.0").src(), self.out, True, False, True, CREATED)
        self.assertTrue((self.out / "us-pa").is_dir())

    def test_the_pack_versions_of_the_tools_and_the_app_fit_together(self):
        """assemble.py and read_pack.py keep a number of their own, because each must work alone. The demo app
        (android/demo/states) has its own too and is left out on purpose: it also opens packs of version 2.

        The lowest accepted version may be below the others: it stays while the published list holds such a pack."""
        app = (REPO / "android/core/packs/src/main/kotlin/io/github/spysyweeb/beamline/packs/PackManifest.kt").read_text(
            encoding="utf-8")
        lowest, highest = catalog_format.MANIFEST_VERSIONS
        app_reads = int(re.search(r"const val SUPPORTED_VERSION = (\d+)", app).group(1))
        made = assemble.MANIFEST_VERSION
        self.assertEqual(app_reads, highest, "PackManifest.kt and the highest of catalog_format.py")
        self.assertEqual(made, read_pack.SUPPORTED_MANIFEST, "assemble.py and read_pack.py")
        self.assertIn(made, range(lowest, highest + 1), "assemble.py makes packs that catalog_format.py does not accept")
        self.assertIn(lowest, assemble.PACK_VERSIONS, "the lowest of catalog_format.py is no version assemble.py knows")

    def sample_parts(self) -> dict:
        sample = REPO / "android/core/packs/src/test/resources/manifest-v3.json"
        parts = json.loads(sample.read_text(encoding="utf-8"))["parts"]
        del parts["future_part"]  # a name no pack has: it tests that the app ignores it
        return parts

    def test_version_3_is_what_the_apps_sample_manifest_says(self):
        parts = self.sample_parts()
        self.assertEqual(set(parts), set(assemble.PACK_VERSIONS[3]))
        assemble.check_version(parts, "the sample has")

    def test_the_format_of_every_part_and_the_maps_schema_are_compared(self):
        # the fields are written out here: a field missing from PACK_VERSIONS must fail, not be skipped
        fields = [(name, field) for name in ("map", "routing", "routing_index", "search", "addresses")
                  for field in ("format", "format_version")] + [("map", "schema")]
        for name, field in fields:
            with self.subTest(part=name, field=field):
                parts = self.sample_parts()
                was = parts[name][field]
                parts[name][field] = "another"
                with self.assertRaises(assemble.Refused) as refusal:
                    assemble.check_version(parts, "this pack has")
                self.assertIn(f"stands for {name} {field} {was}, this pack has another: a new value",
                              str(refusal.exception))

    def test_the_sources_of_this_repository_match(self):
        assemble.check_sources()

    def check_changed_sources(self, file: str, old: str, new: str) -> str:
        """The answer of the quick check in a copy of the sources in which one file is changed."""
        for name in ("pack/assemble.py", "routing/requirements.txt", "addresses/key_fingerprint.py", "addresses/addrlib"):
            source, copy = REPO / "packbuilder" / name, self.root / "packbuilder" / name
            copy.parent.mkdir(parents=True, exist_ok=True)
            (shutil.copytree if source.is_dir() else shutil.copyfile)(source, copy)
        changed = self.root / "packbuilder" / file
        text = changed.read_text(encoding="utf-8")
        self.assertEqual(1, text.count(old), f"{old} in {file}")
        changed.write_text(text.replace(old, new), encoding="utf-8")
        run = subprocess.run([sys.executable, "-B", "-c", "import assemble\ntry: assemble.check_sources()\n"
                              "except assemble.Refused as e: print(e)"],
                             cwd=self.root / "packbuilder" / "pack", capture_output=True, text=True)
        self.assertEqual("", run.stderr)
        return run.stdout

    def test_sources_with_another_route_engine_are_refused(self):
        self.assertIn("routing valhalla_version 3.9.1, the sources have 3.10.0",
                      self.check_changed_sources("routing/requirements.txt", "pyvalhalla==3.9.1 ", "pyvalhalla==3.10.0 "))

    def test_sources_with_another_street_table_are_refused(self):
        said = self.check_changed_sources("addresses/addrlib/us_street_norm.json", '"version": 2,', '"version": 3,')
        self.assertIn("search addr_key_table_version 2, the sources have 3", said)
        self.assertNotIn("fingerprint", said)

    def test_sources_with_other_street_keys_are_refused(self):
        said = self.check_changed_sources("addresses/addrlib/us_street_norm.json", '["n", "north", ', '["n", ')
        self.assertIn(f"search addr_key_fingerprint {FP}, the sources have ", said)
        self.assertNotIn("table_version", said)

    def test_the_export_refuses_such_sources_before_anything_else(self):
        dest, printed = self.root / "packs", io.StringIO()
        with mock.patch.object(export_packs_repo.assemble, "check_sources", side_effect=assemble.Refused("another engine")), \
                mock.patch.object(export_packs_repo, "plan", side_effect=AssertionError("the export went on")), \
                mock.patch.object(sys, "argv", ["export_packs_repo.py", "--dest", str(dest)]), \
                contextlib.redirect_stdout(printed):
            self.assertEqual(1, export_packs_repo.main())
        self.assertEqual("export refused: another engine; nothing was written\n", printed.getvalue())
        self.assertFalse(dest.exists())


class CommandLineTest(unittest.TestCase):
    """main(): the state comes from the state table, the part files always from the command line."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.out = self.root / "out"
        self.inputs = Inputs(self.root)

    def tearDown(self):
        self.tmp.cleanup()

    def main(self, *argv):
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            return assemble.main(list(argv))

    def parts(self, *skip):
        src = self.inputs.src()
        return [x for k, v in src.items() if k not in skip for x in (f"--{k}", v)]

    def test_name_and_postal_code_from_the_state_table(self):
        code = self.main("pa", *self.parts(), "--out", str(self.out), "--no-archive",
                         "--created-utc", "2026-11-16T04:05:00Z")
        self.assertEqual(0, code)
        m = json.loads((self.out / "us-pa" / "manifest.json").read_text(encoding="utf-8"))
        self.assertEqual(("us-pa", "Pennsylvania", "PA"), (m["pack_id"], m["name"], m["state"]))

    def test_every_state_of_the_table_is_a_choice(self):
        with mock.patch.object(assemble, "assemble", return_value={}) as fake:
            for key in assemble.states():
                self.assertEqual(0, self.main(key, *self.parts(), "--out", str(self.out)))
        self.assertEqual(51, fake.call_count)
        with self.assertRaises(SystemExit):
            self.main("pr", *self.parts(), "--out", str(self.out))

    def test_another_state_refuses_pennsylvania_parts(self):
        self.assertEqual(1, self.main("dc", *self.parts(), "--out", str(self.out)))

    def test_part_files_must_be_given(self):
        for missing in ("map", "routing", "search", "addresses"):
            with self.subTest(missing), self.assertRaises(SystemExit):
                self.main("pa", *self.parts(missing), "--out", str(self.out))
        self.assertEqual(0, self.main("pa", *self.parts("addresses"), "--no-addresses", "--out", str(self.out),
                                      "--no-archive"))
        m = json.loads((self.out / "us-pa" / "manifest.json").read_text(encoding="utf-8"))
        self.assertNotIn("addresses", m["parts"])


if __name__ == "__main__":
    unittest.main()
