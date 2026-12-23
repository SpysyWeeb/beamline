"""python -m unittest discover packbuilder/catalog/tests (docs/architecture-downloads.md 7.5)."""
import hashlib
import io
import json
import os
import random
import shutil
import sys
import tempfile
import threading
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
sys.path.insert(0, str(HERE.parents[2] / "android" / "scripts"))
sys.path.insert(0, str(HERE.parents[1] / "comma" / "tests"))

import build_catalog  # noqa: E402
import catalog_client  # noqa: E402
import catalog_format as cf  # noqa: E402
import read_pack  # noqa: E402
import serve_packs  # noqa: E402
import test_weekly as tw  # noqa: E402  (its made-up GitHub; its own tests are not run from here)


GRAPH_BUILD = "261114-pa-v3.9.1-b1"           # a made-up road build


def sha(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def make_pack(folder: Path, state="PA", pack_id=None, version=202611152241, manifest_version=3, seed=1,
              graph_build=None) -> Path:
    """A tiny pack: three parts, one compressible; graph_build, when given, is the routing part's road build."""
    rnd = random.Random(seed)
    folder.mkdir(parents=True, exist_ok=True)
    parts = {
        "map": ("map.pmtiles", bytes(rnd.getrandbits(8) for _ in range(200_000))),
        "routing": ("routing.tar", b"".join(f"tile {i % 997} of the routing set\n".encode() for i in range(12_000))),
        "search": ("search.sqlite", bytes(rnd.getrandbits(8) for _ in range(70_000))),
    }
    m = {"manifest_version": manifest_version, "pack_id": pack_id or f"us-{state.lower()}", "name": "Pennsylvania",
         "country": "US", "state": state, "osm_snapshot": "2026-11-14", "created_utc": "2026-11-15T22:41:07Z",
         "bounds": [-80.51985, 39.7198, -74.68956, 42.51607], "attribution": "© OpenStreetMap contributors", "parts": {}}
    if manifest_version >= 3:
        m["pack_version"] = version
    for name, (file, data) in parts.items():
        (folder / file).write_bytes(data)
        m["parts"][name] = {"file": file, "format": "test", "format_version": 1, "bytes": len(data), "sha256": sha(data),
                            "attribution": "© OpenStreetMap contributors"}
    if graph_build is not None:
        m["parts"]["routing"]["graph_build"] = graph_build
    (folder / "manifest.json").write_text(json.dumps(m, indent=1), encoding="utf-8")
    return folder


def build(*args) -> int:
    out, err = io.StringIO(), io.StringIO()
    with redirect_stdout(out), redirect_stderr(err):
        rc = build_catalog.main([str(a) for a in args])
    build.last_out, build.last_err = out.getvalue(), err.getvalue()
    return rc


def archive_of(pack: Path, tar: Path) -> Path:
    """The pack folder as a pack archive (manifest first)."""
    import tarfile
    with tarfile.open(tar, "w", format=tarfile.USTAR_FORMAT) as t:
        for name in ["manifest.json", "map.pmtiles", "routing.tar", "search.sqlite"]:
            t.add(pack / name, arcname=name)
    return tar


def entries(site: Path) -> list:
    return json.loads((site / "catalog" / "catalog.json").read_text(encoding="utf-8"))["packs"]


class Server:
    def __init__(self, root: Path, **kw):
        self.opts = serve_packs.Options(root, out=io.StringIO(), **kw)
        self.httpd = serve_packs.make_server(self.opts, "127.0.0.1", 0)
        self.port = self.httpd.server_address[1]
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    def url(self, path="/catalog/catalog.json"):
        return f"http://127.0.0.1:{self.port}{path}"

    def close(self):
        self.httpd.shutdown()
        self.httpd.server_close()


class CatalogTests(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="g-catalog-"))
        self.pack = make_pack(self.tmp / "us-pa")
        self.site = self.tmp / "site"
        self.assertEqual(0, build("--out", self.site, "--pack", self.pack), build.last_err)
        self.release = self.site / "us-pa-202611152241"

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def serve(self, **kw) -> Server:
        s = Server(self.site, **kw)
        self.addCleanup(s.close)
        return s

    def get(self, server: Server, out: Path):
        return catalog_client.get_pack(server.url(), "PA", out, False, 3, 3, quiet=True)

    def get_until_done(self, server: Server, out: Path, tries=6) -> int:
        """Runs get again after each cut (--cut-after cuts every path once); returns the number of cuts."""
        for cuts in range(tries):
            try:
                self.get(server, out)
                return cuts
            except ConnectionError:
                continue
        self.fail("never finished")

    def test_site_layout_and_compression_rule(self):
        cat = json.loads((self.site / "catalog" / "catalog.json").read_text(encoding="utf-8"))
        e = cat["packs"][0]
        enc = {p["name"]: p["transfer"]["encoding"] for p in e["parts"]}
        self.assertEqual({"map": "identity", "routing": "gzip", "search": "identity"}, enc)
        sizes = [p["transfer"]["bytes"] for p in e["parts"]]
        self.assertEqual(sorted(sizes), sizes)
        self.assertTrue((self.release / "routing.tar.gz").is_file())
        self.assertTrue((self.release / "transfer.json").is_file())
        with open(self.release / "routing.tar.gz", "rb") as f:
            head = f.read(10)
        self.assertEqual(0, head[3] & 0x08, "no file name in the gzip header")
        self.assertEqual(b"\0\0\0\0", head[4:8], "no time in the gzip header")
        _, usable, unusable = cf.parse((self.site / "catalog" / "catalog.json").read_bytes(), "http://127.0.0.1:8765/catalog/catalog.json")
        self.assertEqual(1, len(usable))
        self.assertEqual([], unusable)
        self.assertEqual(0, build("--out", self.site, "--check"), build.last_out)

    def test_get_gives_a_pack_folder_that_read_pack_verifies(self):
        s = self.serve()
        out = self.get(s, self.tmp / "got")
        m = read_pack.read_manifest(out)
        with redirect_stdout(io.StringIO()):
            self.assertTrue(read_pack.verify(out, m))
        self.assertEqual({"manifest.json", "map.pmtiles", "routing.tar", "search.sqlite"}, {p.name for p in out.iterdir()})
        for r in s.opts.log:
            want = {"Host", "User-Agent", "Accept-Encoding", "Connection"} | ({"Range", "If-Match"} if r["range"] else set())
            self.assertEqual(want, set(r["headers"]))
            self.assertEqual("Beamline-Packs/1", r["headers"]["User-Agent"])
            self.assertEqual("GET", r["method"])

    def test_a_cut_transfer_resumes_with_range(self):
        s = self.serve(cut_after=50_000)
        out = self.tmp / "got"
        with self.assertRaises(ConnectionError):
            self.get(s, out)
        self.assertEqual(50_000, (out / ".transfer-search").stat().st_size)  # the smallest part comes first
        self.assertEqual(1, self.get_until_done(s, out))  # map.pmtiles is cut once too (routing.tar.gz is under 50 KB)
        ranged = [r for r in s.opts.log if r["range"]]
        self.assertTrue(any(r["range"] == "bytes=50000-" and r["status"] == 206 and r["if_match"] for r in ranged), s.opts.log)
        with redirect_stdout(io.StringIO()):
            self.assertTrue(read_pack.verify(out, read_pack.read_manifest(out)))

    def test_an_ignored_range_starts_over_and_is_still_correct(self):
        s = self.serve(cut_after=50_000, ignore_range=True)
        out = self.tmp / "got"
        self.assertEqual(2, self.get_until_done(s, out))  # search.sqlite and map.pmtiles, once each
        self.assertTrue(any(r["range"] and r["status"] == 200 for r in s.opts.log))
        with redirect_stdout(io.StringIO()):
            self.assertTrue(read_pack.verify(out, read_pack.read_manifest(out)))

    def test_a_corrupted_file_fails_as_damaged(self):
        f = self.release / "map.pmtiles"
        data = bytearray(f.read_bytes())
        data[1000] ^= 0xFF
        f.unlink()  # a hard link to the input pack: replace it, never write through it
        f.write_bytes(bytes(data))
        s = self.serve()
        s.httpd.daemon_threads = False  # so that close() waits for the end of every request
        with self.assertRaises(catalog_client.Damaged):
            self.get(s, self.tmp / "got")
        s.close()  # the server notes a request only after the client has all of the answer
        self.assertEqual(2, len([r for r in s.opts.log if r["path"].endswith("/map.pmtiles")]))

    def test_redirects_off_the_local_server_are_refused(self):
        s = self.serve()
        target = "/us-pa-202611152241/map.pmtiles"
        s.opts.redirects[target] = f"http://127.0.0.1:{s.port + 1}{target}"
        with self.assertRaises(catalog_client.Refused):
            self.get(s, self.tmp / "a")
        s.opts.redirects[target] = f"https://127.0.0.1:{s.port}{target}"
        with self.assertRaises(catalog_client.Refused):
            self.get(s, self.tmp / "b")
        rules = catalog_client.Rules("https://github.com/O/R/releases/download/catalog/catalog.json")
        self.assertFalse(rules.redirect_allowed("https://github.com/x", "http://example.org/x"))
        self.assertFalse(rules.redirect_allowed("https://github.com/x", "https://127.0.0.1/x"))
        self.assertFalse(rules.redirect_allowed("https://github.com/x", "https://10.200.0.5/x"))
        self.assertTrue(rules.redirect_allowed("https://github.com/x", "https://release-assets.githubusercontent.com/x?sig=1"))
        with self.assertRaises(catalog_client.Refused):
            catalog_client.Rules("http://example.org/catalog/catalog.json")

    def test_the_catalog_is_the_same_bytes_when_built_twice(self):
        os.environ["SOURCE_DATE_EPOCH"] = "1763246467"
        try:
            a, b = self.tmp / "a", self.tmp / "b"
            self.assertEqual(0, build("--out", a, "--pack", self.pack))
            self.assertEqual(0, build("--out", b, "--pack", self.pack))
        finally:
            del os.environ["SOURCE_DATE_EPOCH"]
        self.assertEqual((a / "catalog/catalog.json").read_bytes(), (b / "catalog/catalog.json").read_bytes())
        self.assertEqual((a / "us-pa-202611152241/routing.tar.gz").read_bytes(), (b / "us-pa-202611152241/routing.tar.gz").read_bytes())
        # a second run over the same site changes nothing
        before = (self.site / "catalog/catalog.json").read_bytes()
        self.assertEqual(0, build("--out", self.site, "--pack", self.pack))
        self.assertEqual(before, (self.site / "catalog/catalog.json").read_bytes())

    def test_a_rerun_reuses_transfer_json_without_compressing(self):
        (self.site / "catalog" / "catalog.json").unlink()  # an interrupted publish: release folder there, list not
        gz = self.release / "routing.tar.gz"
        mtime = gz.stat().st_mtime_ns
        real = build_catalog.gzip.GzipFile
        build_catalog.gzip.GzipFile = None  # compressing would fail now
        try:
            self.assertEqual(0, build("--out", self.site, "--pack", self.pack), build.last_err)
        finally:
            build_catalog.gzip.GzipFile = real
        self.assertIn("(reused)", build.last_out)
        self.assertEqual(mtime, gz.stat().st_mtime_ns)

    def test_a_published_release_folder_is_left_untouched(self):
        before = {p.name: p.read_bytes() for p in self.release.iterdir()}
        changed = make_pack(self.tmp / "us-pa-changed", seed=2)  # same pack_version, other bytes
        self.assertEqual(0, build("--out", self.site, "--pack", changed), build.last_err)
        self.assertIn("already published", build.last_out)
        self.assertEqual(before, {p.name: p.read_bytes() for p in self.release.iterdir()})

    def test_paths_outside_the_scope_are_refused(self):
        cat = json.loads((self.site / "catalog" / "catalog.json").read_text(encoding="utf-8"))
        for bad in ["../../x", "/abs", "http://h/x", "a/../../b", "%2e%2e/x", "a//b", "a?b"]:
            cat["packs"][0]["parts"][0]["transfer"]["path"] = bad
            with self.assertRaises(cf.CatalogRefused) as c:
                cf.parse(json.dumps(cat).encode(), "http://127.0.0.1:8765/catalog/catalog.json")
            self.assertEqual("OUTSIDE_SCOPE", c.exception.reason, bad)

    def test_two_packs_of_one_state_and_a_wrong_id_are_refused(self):
        other = make_pack(self.tmp / "us-pa-2", version=202611160000, seed=3)
        self.assertEqual(1, build("--out", self.tmp / "s2", "--pack", self.pack, "--pack", other))
        self.assertIn("same state", build.last_err)
        wrong = make_pack(self.tmp / "wrong", pack_id="us-oh")
        self.assertEqual(1, build("--out", self.tmp / "s3", "--pack", wrong))
        self.assertIn("is not us- and its state", build.last_err)

    def test_a_version_2_manifest_needs_the_flag(self):
        v2 = make_pack(self.tmp / "v2", manifest_version=2)
        self.assertEqual(1, build("--out", self.tmp / "s4", "--pack", v2))
        self.assertIn("manifest_version 2", build.last_err)
        self.assertEqual(0, build("--out", self.tmp / "s5", "--pack", v2, "--manifest-versions", "2,3"))
        cat = json.loads((self.tmp / "s5/catalog/catalog.json").read_text(encoding="utf-8"))
        self.assertEqual(202611152241, cat["packs"][0]["pack_version"])  # from created_utc

    def test_the_accepted_pack_versions_stand_in_one_place(self):
        site, v4 = self.tmp / "s12", make_pack(self.tmp / "v4", manifest_version=4)
        self.assertEqual(0, build("--out", site, "--pack", v4, "--manifest-versions", "4"), build.last_err)
        data = (site / "catalog/catalog.json").read_bytes()
        server = Server(site)
        self.addCleanup(server.close)

        def usable():
            return [e["id"] for e in cf.parse(data, server.url())[1]]

        def listed():
            out = io.StringIO()
            with redirect_stdout(out):
                self.assertEqual(0, catalog_client.main(["list", server.url()]))
            return out.getvalue()
        self.assertEqual([], usable())
        self.assertIn("NEEDS_NEWER_APP", listed())
        self.assertEqual(1, build("--out", self.tmp / "s13", "--pack", v4))
        with mock.patch.object(cf, "MANIFEST_VERSIONS", (3, 4)):
            with self.subTest("the reader"):
                self.assertEqual(["us-pa"], usable())
            with self.subTest("the client's list"):
                self.assertIn("PA  Pennsylvania: build 202611152241", listed())
            with self.subTest("the client's get"), redirect_stdout(io.StringIO()):
                self.assertEqual(0, catalog_client.main(["get", server.url(), "PA", "--out", str(self.tmp / "got")]))
            for version, pack in ((3, self.pack), (4, v4)):
                with self.subTest("the builder", version=version):
                    self.assertEqual(0, build("--out", self.tmp / f"s14-{version}", "--pack", pack, "--check"), build.last_err)

    def test_an_archive_input_gives_the_same_entry(self):
        tar = archive_of(self.pack, self.tmp / "us-pa.tar")
        self.assertEqual(0, build("--out", self.tmp / "s6", "--archive", tar), build.last_err)
        self.assertEqual(entries(self.site), entries(self.tmp / "s6"))

    def test_the_entry_carries_the_road_build(self):
        pack = make_pack(self.tmp / "us-pa-built", graph_build=GRAPH_BUILD)
        self.assertEqual(0, build("--out", self.tmp / "s7", "--pack", pack, "--check"), build.last_out)
        self.assertEqual(GRAPH_BUILD, entries(self.tmp / "s7")[0]["graph_build"])

    def test_without_a_road_build_the_entry_has_no_such_key(self):
        keys = ["id", "state", "name", "pack_version", "manifest_version", "osm_snapshot", "credit", "bounds", "manifest", "parts"]
        self.assertEqual(keys, list(entries(self.site)[0]))
        for i, value in enumerate(["", 5]):     # not a non-empty string: not copied
            with self.subTest(value=value):
                pack = make_pack(self.tmp / f"us-pa-odd{i}", graph_build=value)
                site = self.tmp / f"s8-{i}"
                self.assertEqual(0, build("--out", site, "--pack", pack, "--check"), build.last_out)
                self.assertEqual(keys, list(entries(site)[0]))

    def test_a_malformed_road_build_makes_only_its_entry_unusable(self):
        cat = json.loads((self.site / "catalog" / "catalog.json").read_text(encoding="utf-8"))
        cat["packs"].append(dict(cat["packs"][0], id="us-oh", state="OH", name="Ohio"))

        def parse():
            _, usable, unusable = cf.parse(json.dumps(cat).encode(), "http://127.0.0.1:8765/catalog/catalog.json")
            return [e["id"] for e in usable], unusable
        for bad in [261114, "", "   ", "b" * 129, None]:
            with self.subTest(bad=bad):
                cat["packs"][0]["graph_build"] = bad
                self.assertEqual((["us-oh"], [("us-pa", "PA", "Pennsylvania", "BROKEN", "graph_build")]), parse())
        for good in [GRAPH_BUILD, "b" * 128]:
            with self.subTest(good=good):
                cat["packs"][0]["graph_build"] = good
                self.assertEqual((["us-pa", "us-oh"], []), parse())
        del cat["packs"][0]["graph_build"]
        self.assertEqual((["us-pa", "us-oh"], []), parse())

    def test_a_manifest_of_another_road_build_disagrees_with_the_entry(self):
        pack = make_pack(self.tmp / "us-pa-built", graph_build=GRAPH_BUILD)
        self.assertEqual(0, build("--out", self.tmp / "s9", "--pack", pack), build.last_err)
        e = entries(self.tmp / "s9")[0]
        m = json.loads((pack / "manifest.json").read_text(encoding="utf-8"))
        self.assertTrue(catalog_client.manifest_agrees(m, e, e["parts"]))
        other = dict(e, graph_build="261121-pa-v3.9.1-b2")
        self.assertFalse(catalog_client.manifest_agrees(m, other, other["parts"]))
        without = {k: v for k, v in e.items() if k != "graph_build"}
        self.assertTrue(catalog_client.manifest_agrees(m, without, without["parts"]))
        del m["parts"]["routing"]["graph_build"]                # the entry names a build, the manifest none
        self.assertTrue(catalog_client.manifest_agrees(m, e, e["parts"]))

    def test_an_archive_input_gives_the_same_entry_with_the_road_build(self):
        pack = make_pack(self.tmp / "us-pa-built", graph_build=GRAPH_BUILD)
        self.assertEqual(0, build("--out", self.tmp / "s10", "--pack", pack), build.last_err)
        tar = archive_of(pack, self.tmp / "us-pa-built.tar")
        self.assertEqual(0, build("--out", self.tmp / "s11", "--archive", tar), build.last_err)
        a, b = entries(self.tmp / "s10"), entries(self.tmp / "s11")
        self.assertEqual(a, b)
        self.assertEqual(GRAPH_BUILD, a[0]["graph_build"])

    def test_an_entry_published_without_the_road_build_is_left_as_it_is(self):
        before = entries(self.site)[0]
        again = make_pack(self.tmp / "us-pa-again", graph_build=GRAPH_BUILD)    # the same build, now naming its road build
        ohio = make_pack(self.tmp / "us-oh", state="OH", version=202611160000, seed=4, graph_build=GRAPH_BUILD)
        self.assertEqual(0, build("--out", self.site, "--pack", ohio, "--pack", again, "--check"), build.last_out)
        self.assertIn("already published", build.last_out)
        self.assertEqual(before, {e["id"]: e for e in entries(self.site)}["us-pa"])

    def test_prune_removes_release_folders_no_entry_names(self):
        stray = self.site / "us-pa-1"
        stray.mkdir()
        (stray / "x").write_text("x")
        self.assertEqual(0, build("--out", self.site, "--prune"))
        self.assertFalse(stray.exists())
        self.assertTrue(self.release.is_dir())


class ServerTests(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp(prefix="g-serve-"))
        (self.tmp / "d").mkdir()
        (self.tmp / "d" / "f.bin").write_bytes(bytes(range(256)) * 10)
        self.s = Server(self.tmp)

    def tearDown(self):
        self.s.close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def req(self, method="GET", path="/d/f.bin", headers=None):
        import http.client
        c = http.client.HTTPConnection("127.0.0.1", self.s.port, timeout=10)
        c.request(method, path, headers=headers or {})
        r = c.getresponse()
        body = r.read()
        c.close()
        return r, body

    def test_ranges_etags_and_methods(self):
        r, body = self.req()
        self.assertEqual(200, r.status)
        etag = r.getheader("ETag")
        self.assertFalse(etag.startswith("W/"))
        self.assertEqual("bytes", r.getheader("Accept-Ranges"))
        r, body = self.req(headers={"Range": "bytes=2500-"})
        self.assertEqual((206, "bytes 2500-2559/2560", 60), (r.status, r.getheader("Content-Range"), len(body)))
        r, _ = self.req(headers={"Range": "bytes=10-19"})
        self.assertEqual("bytes 10-19/2560", r.getheader("Content-Range"))
        r, _ = self.req(headers={"Range": "bytes=2560-"})
        self.assertEqual((416, "bytes */2560"), (r.status, r.getheader("Content-Range")))
        r, body = self.req(headers={"Range": "bytes=0-1,5-6"})
        self.assertEqual((200, 2560), (r.status, len(body)))
        r, _ = self.req(headers={"Range": "bytes=5-", "If-Match": '"other"'})
        self.assertEqual(412, r.status)
        r, _ = self.req(headers={"If-None-Match": etag})
        self.assertEqual(304, r.status)
        r, body = self.req(headers={"Range": "bytes=5-", "If-Range": '"other"'})
        self.assertEqual((200, 2560), (r.status, len(body)))
        r, body = self.req(headers={"Range": "bytes=5-", "If-Range": etag})
        self.assertEqual((206, 2555), (r.status, len(body)))
        r, _ = self.req("POST")
        self.assertEqual(405, r.status)
        r, body = self.req("HEAD")
        self.assertEqual((200, b""), (r.status, body))
        for bad in ["/d/../d/f.bin", "/d/.f", "/%2e%2e/x", "/d//f.bin", "/nothing"]:
            self.assertEqual(404, self.req(path=bad)[0].status, bad)
        self.assertNotIn("127.0.0.1", self.s.opts.out.getvalue(), "no client address without --log-clients")
        self.assertIn("Range=bytes=2500- 206 60 UA=", self.s.opts.out.getvalue())

    def test_fail_every(self):
        self.s.opts.fail_every = 2
        self.assertEqual([200, 503, 200, 503], [self.req()[0].status for _ in range(4)])


class WeeklyPublishTests(tw.GitHubTest):
    def test_the_publish_takes_every_pack_version_the_tools_accept(self):
        """The first week of a new pack version: Pennsylvania has it, Ohio's build failed and keeps its old pack."""
        self.published_before("pa", "oh")
        self.hand_over("pa")
        file = self.inn / "results" / "result-pa" / "result.json"
        result = json.loads(file.read_text(encoding="utf-8"))
        result["catalog_entry"]["manifest_version"] = 4
        file.write_text(json.dumps(result), encoding="utf-8")
        with mock.patch.object(tw.weekly.catalog_code().cf, "MANIFEST_VERSIONS", (3, 4)):
            self.run_publish()
        published = json.loads(self.gh.releases["catalog"]["assets"]["catalog.json"])
        self.assertEqual({"PA": 4, "OH": 3}, {e["state"]: e["manifest_version"] for e in published["packs"]})


if __name__ == "__main__":
    unittest.main()
