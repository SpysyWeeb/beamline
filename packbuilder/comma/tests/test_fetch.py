"""packs-repo/build/fetch.py, one fetch job of the weekly workflow, against a made-up Geofabrik on
127.0.0.1 (no request leaves the machine) and a faked clock: the shards, the states an earlier level
fetched (of the run's day only), the connection check against faked sockets (each address once, 10 s in
all, the line that names what was tried), a refused machine, a 404 as an answer without a pause, the outline
before the extract, a download resumed by Range, an extract that does not match its .md5, two errors in
a row, the time budget and the give-up time after it, the states that failed at an earlier level asked for
last, the report after every state and the step outputs of the slots after it. Made-up file contents;
standard library only."""
import contextlib
import copy
import hashlib
import io
import json
import os
import platform
import re
import shutil
import socket
import sys
import tempfile
import threading
import unittest
from email.utils import formatdate
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import fixtures  # noqa: E402

BUILD = fixtures.REPO / "packs-repo" / "build"
PREFIX = "/north-america/us/"
DAY = "261206"


def load_scripts():
    """fetch.py and matrix.py as the workflow runs them (each imports weekly from its own folder); the
    import path is left as it was."""
    saved = list(sys.path)
    sys.path.insert(0, str(BUILD))
    try:
        import fetch as fetch_mod
        import matrix as matrix_mod
    finally:
        sys.path[:] = saved
    assert Path(fetch_mod.__file__).resolve().parent == BUILD and Path(matrix_mod.__file__).resolve().parent == BUILD
    return fetch_mod, matrix_mod


fetch, matrix = load_scripts()
weekly = fetch.weekly
TABLE = weekly.state_table()


def quiet(fn, *a, **k):
    with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
        return fn(*a, **k)


class FakeClock:
    """time.monotonic and time.sleep of the scripts: sleeping moves the clock, nothing waits."""

    def __init__(self):
        self.t, self.sleeps = 1000.0, []

    def __call__(self):
        return self.t

    def sleep(self, s):
        self.sleeps.append(s)
        self.t += s

    def advance(self, s):
        self.t += s


class FakeGeofabrik:
    """A made-up Geofabrik on 127.0.0.1: files by their path under the base folder. For a path, `behave`
    lists what its 1st, 2nd, ... request does: an HTTP status, ("cut", n) = the answer breaks off after
    n bytes, "drop" = the connection is closed without an answer. `advance` moves the clock by seconds
    when the path is asked for. Every request is recorded (method, path, Range, User-Agent)."""

    def __init__(self, clock=None):
        self.files, self.modified, self.behave, self.advance = {}, {}, {}, {}
        self.requests, self.ranges, self.clock = [], True, clock
        self.lock = threading.Lock()
        fake = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_HEAD(self):
                fake.answer(self, body=False)

            def do_GET(self):
                fake.answer(self, body=True)

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.daemon_threads = True
        self.thread = threading.Thread(target=self.server.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True)
        self.thread.start()
        self.base = f"http://127.0.0.1:{self.server.server_address[1]}{PREFIX.rstrip('/')}"

    def close(self):
        self.server.shutdown()
        self.server.server_close()

    def add_state(self, st, day=DAY, md5_ok=True, modified=None, size=5000):
        slug = TABLE[st]["slug"]
        name = f"{slug}-{day}.osm.pbf"
        data = (f"made-up extract of {slug} {day} ".encode() * (size // 20 + 1))[:size]
        self.files[f"{slug}/{name}"] = data
        digest = hashlib.md5(data).hexdigest() if md5_ok else "0" * 32
        self.files[f"{slug}/{name}.md5"] = f"{digest}  {name}\n".encode()
        self.files[f"{slug}/{slug}.poly"] = f"{slug}\n1\n-80.0 40.0\nEND\nEND\n".encode()
        if modified is not None:
            self.modified[f"{slug}/{name}.md5"] = modified
        return data

    def asked(self, method=None):
        return [r for r in self.requests if method is None or r["method"] == method]

    def answer(self, h, body):
        key = h.path.split("?", 1)[0]
        key = key[len(PREFIX):] if key.startswith(PREFIX) else key
        with self.lock:
            self.requests.append({"method": h.command, "path": key, "range": h.headers.get("Range"),
                                  "ua": h.headers.get("User-Agent")})
            n = sum(1 for r in self.requests if r["path"] == key and r["method"] == h.command) - 1
        if self.clock is not None and key in self.advance:
            self.clock.advance(self.advance[key])
        todo = self.behave.get(key, [])
        act = todo[n] if n < len(todo) else None
        if act == "drop":
            h.close_connection = True
            return
        if isinstance(act, int) or key not in self.files:
            h.send_response(act if isinstance(act, int) else 404)
            h.send_header("Content-Length", "0")
            h.end_headers()
            return
        data, start = self.files[key], 0
        rng = h.headers.get("Range")
        if rng and self.ranges:
            start = int(re.fullmatch(r"bytes=(\d+)-", rng).group(1))
            h.send_response(206)
            h.send_header("Content-Range", f"bytes {start}-{len(data) - 1}/{len(data)}")
        else:
            h.send_response(200)
        h.send_header("Content-Length", str(len(data) - start))
        if self.ranges:
            h.send_header("Accept-Ranges", "bytes")
        if key in self.modified:
            h.send_header("Last-Modified", formatdate(self.modified[key].timestamp(), usegmt=True))
        h.end_headers()
        if body:
            out = data[start:]
            if isinstance(act, tuple) and act[0] == "cut":
                out = out[:act[1]]
                h.close_connection = True
            h.wfile.write(out)


class FakeNet:
    """The socket module as connects() uses it, nothing on the network: getaddrinfo gives `addresses`
    ([(family, address)], or an OSError to raise); connecting to an address moves the clock by its
    seconds, then raises its error or connects (`outcome`: {address: (error or None, seconds)}). Every
    attempt is recorded with the time limit it was given."""

    AF_INET, AF_INET6, SOCK_STREAM = socket.AF_INET, socket.AF_INET6, socket.SOCK_STREAM

    def __init__(self, clock, addresses, outcome=None):
        self.clock, self.addresses, self.outcome, self.attempts = clock, addresses, outcome or {}, []
        net = self

        class Socket:
            def __init__(self, family, kind, proto):
                self.limit = None

            def __enter__(self):
                return self

            def __exit__(self, *a):
                return False

            def settimeout(self, seconds):
                self.limit = seconds

            def connect(self, address):
                error, seconds = net.outcome[address[0]]
                net.attempts.append((address[0], round(self.limit, 3)))
                net.clock.advance(seconds)
                if error is not None:
                    raise error
        self.socket = Socket

    def getaddrinfo(self, host, port, type=0):
        if isinstance(self.addresses, OSError):
            raise self.addresses
        return [(fam, socket.SOCK_STREAM, 6, "", (a, port) if fam == socket.AF_INET else (a, port, 0, 0))
                for fam, a in self.addresses]


def closed_port_url() -> tuple[str, socket.socket]:
    """A base address on 127.0.0.1 where nothing listens (bound, not listening: a connection is refused)."""
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.bind(("127.0.0.1", 0))
    return f"http://127.0.0.1:{s.getsockname()[1]}{PREFIX.rstrip('/')}", s


class Patched(unittest.TestCase):
    """Patches undone in tearDown; GITHUB_OUTPUT and GITHUB_STEP_SUMMARY point into a temporary folder."""

    def setUp(self):
        self.d = tempfile.TemporaryDirectory()
        self.tmp = Path(self.d.name)
        self.saved, self.env = [], {}
        for k in ("GITHUB_OUTPUT", "GITHUB_STEP_SUMMARY"):
            self.env[k] = os.environ.get(k)
            os.environ[k] = str(self.tmp / k.lower())

    def tearDown(self):
        for obj, name, value in reversed(self.saved):
            setattr(obj, name, value)
        for k, v in self.env.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v
        self.d.cleanup()

    def patch(self, obj, name, value):
        self.saved.append((obj, name, getattr(obj, name)))
        setattr(obj, name, value)

    def setenv(self, name, value):
        old = os.environ.get(name)
        self.addCleanup(lambda: os.environ.pop(name, None) if old is None else os.environ.__setitem__(name, old))
        if value is None:
            os.environ.pop(name, None)
        else:
            os.environ[name] = value

    def use_base(self, base):
        self.patch(weekly, "CONFIG", {**weekly.CONFIG, "geofabrik_base": base})

    def outputs(self) -> dict:
        p = Path(os.environ["GITHUB_OUTPUT"])
        lines = p.read_text(encoding="utf-8").splitlines() if p.exists() else []
        return dict(line.split("=", 1) for line in lines)


class Shards(unittest.TestCase):
    def test_shards_of_at_most_eight(self):
        keys = sorted(TABLE)
        self.assertEqual(len(keys), 51)
        for n, shards in ((1, 1), (8, 1), (9, 2), (51, 7)):
            states = list(reversed(keys[:n]))                    # the order given does not matter
            self.assertEqual(fetch.shard_count(n, 8), shards)
            got = [fetch.shard_states(states, s, 8) for s in range(shards)]
            self.assertEqual(sorted(x for g in got for x in g), sorted(states))   # each state in one shard
            self.assertLessEqual(max(map(len, got)), 8)
            for i, st in enumerate(sorted(states)):                 # state i of the sorted list: shard i mod n
                self.assertIn(st, got[i % shards])
        self.assertEqual([len(fetch.shard_states(keys, s, 8)) for s in range(7)], [8, 8, 7, 7, 7, 7, 7])

    def test_the_shard_size_fits_the_workflows_upload_steps(self):
        self.assertEqual(fetch.shard_size(), 8)
        self.assertEqual(fetch.SLOTS, 8)


class Reaching(Patched):
    URL = "https://download.geofabrik.de/north-america/us"
    V4, V4B, V6 = "192.0.2.10", "192.0.2.11", "2001:db8::10"          # documentation addresses
    REFUSED, UNREACHABLE = ConnectionRefusedError(111, "Connection refused"), OSError(101, "Network is unreachable")

    def net(self, addresses, outcome=None):
        clock = FakeClock()
        self.patch(fetch, "clock", clock)
        n = FakeNet(clock, addresses, outcome)
        self.patch(fetch, "socket", n)
        return n

    def test_every_address_refused_is_named_with_its_error_and_seconds(self):
        n = self.net([(socket.AF_INET, self.V4), (socket.AF_INET6, self.V6), (socket.AF_INET, self.V4)],
                     {self.V4: (self.REFUSED, 0.2), self.V6: (self.UNREACHABLE, 0.0)})
        self.assertEqual(fetch.connects(self.URL), "download.geofabrik.de port 443: IPv4 192.0.2.10 ConnectionRefusedError: "
                                                   "Connection refused (0.2 s); IPv6 2001:db8::10 OSError: Network is "
                                                   "unreachable (0.0 s)")
        self.assertEqual(n.attempts, [(self.V4, 10), (self.V6, 9.8)])     # each address once, 10 s in all

    def test_the_first_address_that_connects_ends_the_check(self):
        n = self.net([(socket.AF_INET6, self.V6), (socket.AF_INET, self.V4), (socket.AF_INET, self.V4B)],
                     {self.V6: (self.UNREACHABLE, 0.0), self.V4: (None, 0.1), self.V4B: (None, 0.1)})
        self.assertIsNone(fetch.connects(self.URL))
        self.assertEqual([a for a, _ in n.attempts], [self.V6, self.V4])

    def test_ten_seconds_for_the_whole_check(self):
        n = self.net([(socket.AF_INET, self.V4), (socket.AF_INET, self.V4B), (socket.AF_INET6, self.V6)],
                     {self.V4: (TimeoutError("timed out"), 7), self.V4B: (TimeoutError("timed out"), 3)})
        self.assertEqual(fetch.connects(self.URL), "download.geofabrik.de port 443: IPv4 192.0.2.10 TimeoutError: timed out "
                                                   "(7.0 s); IPv4 192.0.2.11 TimeoutError: timed out (3.0 s); IPv6 "
                                                   "2001:db8::10 not tried (10 s used)")
        self.assertEqual(n.attempts, [(self.V4, 10), (self.V4B, 3)])

    def test_a_name_that_does_not_resolve(self):
        n = self.net(socket.gaierror(-2, "Name or service not known"))
        self.assertEqual(fetch.connects(self.URL), "download.geofabrik.de port 443: the name does not resolve "
                                                   "(gaierror: [Errno -2] Name or service not known)")
        self.assertEqual(n.attempts, [])


class FetchTest(Patched):
    def setUp(self):
        super().setUp()
        self.clock = FakeClock()
        self.patch(fetch, "clock", self.clock)
        self.patch(fetch, "sleep", self.clock.sleep)
        self.g = FakeGeofabrik(self.clock)
        self.addCleanup(self.g.close)
        self.use_base(self.g.base)
        self.out, self.have = self.tmp / "out", self.tmp / "have"

    def run_fetch(self, states, level=1, shard=0, budget=2400):
        with contextlib.redirect_stdout(io.StringIO()) as log:
            rep = fetch.run(level, shard, states, DAY, self.have, self.out, budget)
        self.log = log.getvalue()
        return rep

    def report(self, level=1, shard=0):
        return json.loads((self.out / f"fetched-{level}-{shard}.json").read_text(encoding="utf-8"))

    def slug(self, st):
        return TABLE[st]["slug"]


class Fetching(FetchTest):
    def test_each_state_into_its_slot_as_the_state_job_takes_it(self):
        data = {st: self.g.add_state(st) for st in ("pa", "de", "oh")}
        self.setenv("RUNNER_NAME", "GitHub Actions 1000000123")
        rep = self.run_fetch(["pa", "de", "oh"])
        self.assertEqual(rep, self.report())
        self.assertEqual(rep["runner"], {"arch": platform.machine(), "name": "GitHub Actions 1000000123"})
        self.assertEqual(sorted(rep["fetched"]), ["de", "oh", "pa"])
        self.assertEqual((rep["absent"], rep["errors"], rep["refused"], rep["stopped"]), ([], {}, False, None))
        self.assertEqual(self.outputs(), {"s0": "de", "s1": "oh", "s2": "pa"})      # sorted: de, oh, pa
        for slot, st in enumerate(("de", "oh", "pa")):
            slug, rec = self.slug(st), rep["fetched"][st]
            folder = self.out / str(slot)
            self.assertEqual(sorted(p.name for p in folder.iterdir()),
                             sorted([f"{slug}-{DAY}.osm.pbf", f"{slug}-{DAY}.osm.pbf.md5", f"{slug}.poly"]))
            self.assertEqual((rec["file"], rec["bytes"], rec["md5"], rec["artifact"]),
                             (f"{slug}-{DAY}.osm.pbf", len(data[st]), hashlib.md5(data[st]).hexdigest(), f"extract-{st}"))
            # the state job's own check of a handed-over extract accepts the folder as the artifact gives it
            handed = self.tmp / "E" / f"extract-{st}"
            shutil.copytree(folder, handed)
            pbf, md5, poly = weekly.handed_extract(self.tmp / "E", st)
            self.assertEqual((pbf.name, md5, poly.name), (rec["file"], rec["md5"], f"{slug}.poly"))
        self.assertEqual(len(self.g.requests), 9)
        for r in self.g.requests:                       # the build's User-Agent; no listing, no "-latest"
            self.assertEqual((r["method"], r["ua"]), ("GET", weekly.UA["User-Agent"]))
            self.assertNotIn("latest", r["path"])
            self.assertFalse(r["path"].endswith("/"))
        self.assertEqual(self.clock.sleeps, [fetch.PAUSE_S] * 8)   # one request at a time, a pause before each but the first

    def test_the_states_an_earlier_level_fetched_are_not_asked_for(self):
        for st in ("pa", "de", "oh"):
            self.g.add_state(st)
        self.have.mkdir()
        (self.have / "fetched-1-0.json").write_text(json.dumps(
            {"level": 1, "shard": 0, "osm_date": DAY, "refused": False, "fetched": {"de": {"file": "x"}},
             "absent": ["oh"], "errors": {}, "stopped": None}))
        rep = self.run_fetch(["pa", "de", "oh"], level=2)
        self.assertEqual(sorted(rep["fetched"]), ["oh", "pa"])          # oh was absent at level 1: asked again
        self.assertFalse([r for r in self.g.requests if r["path"].startswith("delaware/")])
        self.assertEqual(self.outputs(), {"s1": "oh", "s2": "pa"})

    def test_a_report_of_another_day_does_not_count(self):
        for st in ("pa", "de"):
            self.g.add_state(st)
        self.have.mkdir()
        (self.have / "fetched-1-0.json").write_text(json.dumps(      # an earlier attempt of the run, another day
            {"level": 1, "shard": 0, "osm_date": "261205", "refused": False, "fetched": {"de": {}, "pa": {}},
             "absent": [], "errors": {}, "stopped": None}))
        rep = self.run_fetch(["pa", "de"], level=2)
        self.assertEqual(sorted(rep["fetched"]), ["de", "pa"])
        self.assertEqual(self.outputs(), {"s0": "de", "s1": "pa"})

    def test_nothing_left_ends_without_a_connection(self):
        base, s = closed_port_url()
        self.addCleanup(s.close)
        self.use_base(base)
        self.have.mkdir()
        (self.have / "fetched-1-0.json").write_text(json.dumps(
            {"level": 1, "shard": 0, "osm_date": DAY, "fetched": {"de": {}, "pa": {}}, "absent": [], "errors": {}}))
        rep = self.run_fetch(["pa", "de"], level=2)
        self.assertEqual((rep["refused"], rep["fetched"], rep["absent"], rep["errors"]), (False, {}, [], {}))
        self.assertEqual(self.report(2), rep)
        self.assertEqual(self.outputs(), {})

    def test_a_refused_machine_ends_its_job_with_a_report(self):
        base, s = closed_port_url()
        self.addCleanup(s.close)
        self.use_base(base)
        self.setenv("RUNNER_NAME", None)
        rep = self.run_fetch(["pa", "de"])
        self.assertEqual((rep["refused"], rep["fetched"], rep["absent"], rep["errors"]), (True, {}, [], {}))
        self.assertEqual(self.report(), rep)
        self.assertEqual(rep["runner"], {"arch": platform.machine(), "name": None})
        self.assertRegex(self.log, r"::warning::this machine is refused by Geofabrik \(127\.0\.0\.1 port \d+: IPv4 "
                                   r"127\.0\.0\.1 ConnectionRefusedError: Connection refused \(\d+\.\d s\)\)")
        self.assertEqual(self.outputs(), {})
        self.assertEqual(sorted(p.name for p in self.out.iterdir()), ["fetched-1-0.json"])

    def test_every_state_404_ends_without_one_pause(self):
        rep = self.run_fetch(["pa", "de", "oh", "wv"])
        self.assertEqual(rep["absent"], ["de", "oh", "pa", "wv"])
        self.assertEqual((rep["fetched"], rep["errors"], rep["stopped"]), ({}, {}, None))
        self.assertEqual(self.clock.sleeps, [])
        self.assertEqual([r["path"] for r in self.g.requests],
                         [f"{self.slug(st)}/{self.slug(st)}-{DAY}.osm.pbf.md5" for st in ("de", "oh", "pa", "wv")])
        self.assertEqual(sorted(p.name for p in self.out.iterdir()), ["fetched-1-0.json"])   # no slot folder left

    def test_the_outline_before_the_extract_so_a_missing_one_costs_no_download(self):
        self.g.add_state("pa")
        del self.g.files["pennsylvania/pennsylvania.poly"]
        rep = self.run_fetch(["pa"])
        self.assertEqual((rep["absent"], rep["fetched"], rep["errors"]), (["pa"], {}, {}))
        self.assertEqual([r["path"] for r in self.g.requests],
                         [f"pennsylvania/pennsylvania-{DAY}.osm.pbf.md5", "pennsylvania/pennsylvania.poly"])
        self.assertFalse((self.out / "0").exists())

    def test_a_broken_download_is_resumed_by_range(self):
        data = self.g.add_state("pa", size=50_000)
        pbf = f"pennsylvania/pennsylvania-{DAY}.osm.pbf"
        self.g.behave[pbf] = [("cut", 20_000)]
        rep = self.run_fetch(["pa"])
        self.assertEqual(rep["fetched"]["pa"]["md5"], hashlib.md5(data).hexdigest())
        gets = [r for r in self.g.requests if r["path"] == pbf]
        self.assertEqual([r["range"] for r in gets], [None, "bytes=20000-"])
        self.assertIn(fetch.RETRY_PAUSES_S[0], self.clock.sleeps)
        self.assertEqual((self.out / "0" / f"pennsylvania-{DAY}.osm.pbf").read_bytes(), data)

    def test_without_accept_ranges_the_download_starts_again(self):
        self.g.ranges = False
        data = self.g.add_state("pa", size=50_000)
        pbf = f"pennsylvania/pennsylvania-{DAY}.osm.pbf"
        self.g.behave[pbf] = [("cut", 20_000)]
        rep = self.run_fetch(["pa"])
        self.assertEqual(rep["fetched"]["pa"]["bytes"], len(data))
        self.assertEqual([r["range"] for r in self.g.requests if r["path"] == pbf], [None, None])

    def test_an_extract_that_does_not_match_its_md5_is_an_error_at_once(self):
        self.g.add_state("pa", md5_ok=False)
        rep = self.run_fetch(["pa"])
        self.assertIn("does not match its .md5", rep["errors"]["pa"])
        self.assertEqual(rep["fetched"], {})
        self.assertEqual(len([r for r in self.g.requests if r["path"].endswith(".osm.pbf")]), 1)  # not downloaded again here
        self.assertFalse((self.out / "0").exists())
        self.assertEqual(self.outputs(), {})

    def test_two_errors_in_a_row_stop_the_job(self):
        for st in ("de", "oh", "pa"):
            self.g.add_state(st)
        for st in ("de", "oh"):
            self.g.behave[f"{self.slug(st)}/{self.slug(st)}-{DAY}.osm.pbf.md5"] = [503, 503, 503]
        rep = self.run_fetch(["pa", "de", "oh"])
        self.assertEqual(sorted(rep["errors"]), ["de", "oh"])
        self.assertIn("3 tries", rep["errors"]["de"])
        self.assertEqual((rep["fetched"], rep["stopped"]), ({}, "two errors in a row"))
        self.assertFalse([r for r in self.g.requests if r["path"].startswith("pennsylvania/")])   # left to the next level
        self.assertEqual(self.clock.sleeps, [20, 60, 2, 20, 60])
        self.assertEqual(self.report(), rep)

    def test_an_absent_state_breaks_the_row(self):
        for st in ("de", "pa", "wv"):
            self.g.add_state(st)
        for st in ("de", "pa"):
            self.g.behave[f"{self.slug(st)}/{self.slug(st)}-{DAY}.osm.pbf.md5"] = [503, 503, 503]
        rep = self.run_fetch(["de", "oh", "pa", "wv"])                  # oh is not on the server
        self.assertEqual((sorted(rep["errors"]), rep["absent"], sorted(rep["fetched"]), rep["stopped"]),
                         (["de", "pa"], ["oh"], ["wv"], None))

    def test_no_state_is_started_after_the_budget(self):
        for st in ("de", "oh"):
            self.g.add_state(st)
        for name in (f"delaware-{DAY}.osm.pbf.md5", f"delaware-{DAY}.osm.pbf", "delaware.poly"):
            self.g.advance[f"delaware/{name}"] = 40
        rep = self.run_fetch(["de", "oh"], budget=100)
        self.assertEqual((sorted(rep["fetched"]), rep["stopped"]), (["de"], "budget"))
        self.assertFalse([r for r in self.g.requests if r["path"].startswith("ohio/")])

    def test_a_download_still_running_25_minutes_after_the_budget_is_given_up(self):
        for st in ("de", "oh"):
            self.g.add_state(st)
        # the clock: 2 s + 2 s of pauses before the extract's request, then 1600 s: 4 s past budget + 1500 s
        self.g.advance[f"delaware/delaware-{DAY}.osm.pbf"] = 1600
        rep = self.run_fetch(["de", "oh"], budget=100)
        self.assertEqual((rep["fetched"], rep["absent"], rep["errors"], rep["stopped"]), ({}, [], {}, "budget"))
        self.assertEqual(rep["ran_out"], ["de"])                        # not oh, which was not started
        self.assertFalse((self.out / "0").exists())                     # nothing half-fetched is handed on
        self.assertEqual(self.outputs(), {})
        self.assertFalse([r for r in self.g.requests if r["path"].startswith("ohio/")])

    def test_a_download_that_ends_within_25_minutes_after_the_budget_is_kept(self):
        for st in ("de", "oh"):
            self.g.add_state(st)
        self.g.advance[f"delaware/delaware-{DAY}.osm.pbf"] = 1590      # ends 6 s before budget + 1500 s
        rep = self.run_fetch(["de", "oh"], budget=100)
        self.assertEqual((sorted(rep["fetched"]), rep["stopped"]), (["de"], "budget"))
        self.assertEqual(self.outputs(), {"s0": "de"})

    def run_levels(self, states, levels, budget=2400):
        """The levels one after another as the workflow runs them, each reading the reports of those
        before it; their reports."""
        self.have.mkdir()
        reps = []
        for level in range(1, levels + 1):
            self.g.requests.clear()
            reps.append(self.run_fetch(states, level=level, budget=budget))
            shutil.copy(self.out / f"fetched-{level}-0.json", self.have)
        return reps

    def asked_states(self):
        """The states of the last level's requests, in the order they were first asked for."""
        slugs = {self.slug(st): st for st in TABLE}
        return list(dict.fromkeys(slugs[r["path"].split("/")[0]] for r in self.g.requests))

    def test_a_state_too_slow_for_a_level_does_not_hold_back_the_others_at_the_next(self):
        for st in ("de", "oh", "pa"):
            self.g.add_state(st)
        self.g.advance[f"delaware/delaware-{DAY}.osm.pbf"] = 9999
        first, second = self.run_levels(["de", "oh", "pa"], 2, budget=100)
        self.assertEqual((first["fetched"], first["stopped"]), ({}, "budget"))
        self.assertEqual(sorted(second["fetched"]), ["oh", "pa"])
        self.assertEqual(self.asked_states(), ["oh", "pa", "de"])       # still tried, after the others
        self.assertEqual(self.outputs(), {"s1": "oh", "s2": "pa"})      # the slots stay as they are

    def test_two_states_in_error_do_not_hold_back_the_others_at_the_next_level(self):
        for st in ("de", "md", "oh", "pa"):
            self.g.add_state(st, md5_ok=st in ("oh", "pa"))
        first, second = self.run_levels(["de", "md", "oh", "pa"], 2)
        self.assertEqual((first["fetched"], first["stopped"]), ({}, "two errors in a row"))
        self.assertEqual(sorted(second["fetched"]), ["oh", "pa"])
        self.assertEqual(self.asked_states(), ["oh", "pa", "de", "md"])

    def test_the_state_that_failed_most_often_is_asked_for_last(self):
        # level 1: de runs out; level 2: md, now before it, runs out; level 3: de again; level 4: md first
        for st in ("de", "md"):
            self.g.add_state(st)
            self.g.advance[f"{self.slug(st)}/{self.slug(st)}-{DAY}.osm.pbf"] = 9999
        reps = self.run_levels(["de", "md"], 4, budget=100)
        self.assertEqual([r["ran_out"] for r in reps], [["de"], ["md"], ["de"], ["md"]])

    def test_a_slot_output_follows_the_report_that_names_the_state(self):
        for st in ("de", "oh"):
            self.g.add_state(st)
        events = []
        real_write, real_output = fetch.write_report, fetch.set_output

        def write(path, rep):
            real_write(path, rep)
            events.append(("report", sorted(rep["fetched"])))

        def output(name, value):
            real_output(name, value)
            events.append(("output", value))
        self.patch(fetch, "write_report", write)
        self.patch(fetch, "set_output", output)
        self.run_fetch(["de", "oh"])
        self.assertEqual(events[:5], [("report", []), ("report", ["de"]), ("output", "de"), ("report", ["de", "oh"]),
                                      ("output", "oh")])

    def test_the_report_is_written_after_every_state(self):
        self.g.add_state("de")
        self.g.add_state("pa", md5_ok=False)                            # oh is not on the server
        snapshots = []
        real = fetch.write_report

        def keep(path, rep):
            real(path, rep)
            snapshots.append(json.loads(path.read_text(encoding="utf-8")))
        self.patch(fetch, "write_report", keep)
        self.run_fetch(["pa", "de", "oh"])
        seen = [(sorted(s["fetched"]), s["absent"], sorted(s["errors"])) for s in snapshots]
        self.assertEqual(seen[:4], [([], [], []), (["de"], [], []), (["de"], ["oh"], []), (["de"], ["oh"], ["pa"])])
        self.assertEqual(snapshots[-1], self.report())
        self.assertEqual(list(snapshots[0]), ["level", "shard", "osm_date", "runner", "refused", "fetched", "absent",
                                              "errors", "ran_out", "stopped"])
        self.assertEqual({k: snapshots[0][k] for k in ("level", "shard", "osm_date", "refused", "stopped")},
                         {"level": 1, "shard": 0, "osm_date": DAY, "refused": False, "stopped": None})
        self.assertEqual(snapshots[1]["fetched"]["de"]["artifact"], "extract-de")
        self.assertEqual(set(snapshots[1]["fetched"]["de"]), {"file", "md5", "bytes", "seconds", "bytes_per_s", "artifact"})

    def test_the_command_line(self):
        self.g.add_state("de")
        states = json.dumps(["pa", "de", "oh", "wv", "dc", "md", "ny", "nj", "va"])   # 9 states: 2 shards
        args = ["--level", "1", "--shard", "1", "--states", states, "--osm-date", DAY, "--have", str(self.have),
                "--out", str(self.out)]
        self.assertEqual(quiet(fetch.main, args), 0)
        rep = self.report(1, 1)
        self.assertEqual(sorted(rep["fetched"]), ["de"])                # shard 1 of dc, de, md, nj, ny, oh, pa, va, wv
        self.assertEqual(rep["absent"], ["nj", "oh", "va"])
        self.assertEqual(self.outputs(), {"s0": "de"})
        for bad in (["--states", '["pa", "pa"]'], ["--states", '["xx"]'], ["--states", "pa"], ["--osm-date", "2612"],
                    ["--shard", "2"], ["--level", "0"]):
            a = list(args)
            a[a.index(bad[0]) + 1] = bad[1]
            with self.assertRaises(SystemExit, msg=bad):
                quiet(fetch.main, a)


if __name__ == "__main__":
    unittest.main()
