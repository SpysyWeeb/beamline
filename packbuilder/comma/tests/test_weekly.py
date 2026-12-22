"""packs-repo/build/weekly.py with its comma side, without Linux, network or GitHub:

- the run: every comma step (Mapd's setup, the three parts, their check, comma.json) is kept apart, so
  a failed or missing comma part fails only the comma side; the phone's packs and catalog.json are
  built, checked and published as if there were no comma side (step() is faked: the comma scripts run
  in-process, Mapd's admission is left out, the Linux-only builders are stood in for by fixtures);
- gather and publish (a folder, and GitHub through a faked gh that can fail on cue): why a planned state
  keeps its published pack, the drafts, the switch, the catalogs merged and checked, pruning and the
  store; a state's comma side only when its result passed it and every comma file is the one its entry
  gives, otherwise comma.json keeps the state's published entry and publish ends as failed; gh's retries
  and the token's hour (no real pause); compare-catalog and seed-local of the dry publish; Pennsylvania
  alone against the publish before gather (the same bytes, and gh's commands but for named differences);
- the extract fetch: the dated fallback when the latest Geofabrik extract cannot be used (a faked
  fetch; no request leaves the machine);
- build/setup_ubuntu.sh and the workflow.
Made-up pack (Erie, PA); standard library only."""
import argparse
import contextlib
import hashlib
import importlib.util
import io
import json
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import tarfile
import tempfile
import time
import types
import unittest
from datetime import datetime, timedelta, timezone
from unittest import mock
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import fixtures  # noqa: E402
import catalog  # noqa: E402  (puts packbuilder/catalog on the path)
import build_catalog  # noqa: E402
import check as comma_check  # noqa: E402
import common  # noqa: E402
import search_code  # noqa: E402

spec = importlib.util.spec_from_file_location("weekly", fixtures.REPO / "packs-repo" / "build" / "weekly.py")
weekly = importlib.util.module_from_spec(spec)
spec.loader.exec_module(weekly)

BUILD = "us-pa-202611211859"
OLD, OLDER = "us-pa-202611080000", "us-pa-202611010000"
COMMA_FILES = {"search-code.tar", "roads.tar", "roads.tar.gz", "mapd.tar", "mapd.tar.gz"}


def quiet(fn, *a):
    with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
        return fn(*a)


REAL_STEP = weekly.step
SLEEPER = [sys.executable, "-c", "import time; time.sleep(120)"]


class FakeSteps:
    """weekly.step without Linux: the comma scripts run in-process (catalog.py; check.py without
    Mapd's admission, which needs Linux; search_code.py), roads.py and mapd.py are stood in for by the
    fixtures (a step in `broken` writes a broken part and still exits 0), the phone's checks write
    passing results, and a step in `fail` exits 1 having done nothing. A step in `hang` is the real
    weekly.step running a command that sleeps, under the time limit it was given. Every call is
    recorded, with its time limit (self.limits) and environment (self.envs)."""

    def __init__(self, fail=(), broken=(), missing=(), catalog_check_fails=False, hang=(), state_skipped=()):
        self.calls, self.fail, self.broken, self.missing = [], set(fail), set(broken), set(missing)
        self.catalog_check_fails, self.hang, self.limits = catalog_check_fails, set(hang), {}
        self.cmds, self.envs, self.state_skipped = {}, {}, list(state_skipped)

    def __call__(self, run, name, cmd, env=None, check=True, time_limit_s=None):
        self.calls.append(name)
        self.limits[name] = time_limit_s
        self.cmds[name] = [str(c) for c in cmd]
        self.envs[name] = env
        if name in self.hang:
            return REAL_STEP(run, name, SLEEPER, env, check, time_limit_s)
        weekly.LOGS.mkdir(parents=True, exist_ok=True)
        (weekly.LOGS / f"{name}.log").write_text(f"made-up log of {name}\n", encoding="utf-8")
        cmd = [str(c) for c in cmd]
        script = next((c for c in cmd if c.endswith(".py")), "")
        args = cmd[cmd.index(script) + 1:] if script else []
        if name in self.fail:
            rc = 1
        elif name in self.missing:                    # exits 0 having written nothing
            rc = 0
        else:
            rc = self.run(name, script.replace("\\", "/"), args)
        run.setdefault("steps", {})[name] = {"returncode": rc}
        if rc and check:
            raise SystemExit(f"step {name} failed (exit {rc})")
        return rc

    def run(self, name, script, args):
        def arg(flag):
            return args[args.index(flag) + 1]
        if script.endswith("packbuilder/catalog/build_catalog.py"):
            return quiet(build_catalog.main, args)
        if script.endswith("packbuilder/comma/catalog.py"):
            if self.catalog_check_fails:          # comma.json written, then its check fails
                quiet(catalog.main, [a for a in args if a != "--check"])
                return 1
            return quiet(catalog.main, args)
        if script.endswith("packbuilder/comma/check.py"):
            i = args.index("--mapd")
            return quiet(comma_check.main, args[:i] + args[i + 2:])
        if script.endswith("packbuilder/comma/search_code.py"):
            return quiet(search_code.main, args)
        if script.endswith("packbuilder/comma/roads.py"):
            if name in self.broken:
                fixtures.tar_with(Path(arg("--out")), [("../14/1/1.rt", b"x", "file")])
            else:
                fixtures.fake_roads_tar(Path(arg("--out")))
            return 0
        if script.endswith("packbuilder/comma/mapd.py"):
            if args[0] == "setup":                    # Go and Mapd's build: Linux; the test makes the program
                return 0
            out = Path(arg("--out"))
            fixtures.fake_mapd_tar(out, work=out.parent.parent / f".{out.parent.name}-mapd-work")
            return 0
        if script.endswith("packbuilder/search/tests/run_tests.py"):
            Path(arg("--json")).write_text(json.dumps({"summary": {"all": {"n": 100, "top5": 100, "gap": 0}}}))
            return 0
        if script.endswith("build/check_routes.py"):
            Path(arg("--out")).parent.mkdir(parents=True, exist_ok=True)
            summary = {"ok": True}
            if "--generated-from" in args:
                summary["generated"] = {"ok": True, "trips": 5, "passed": 5, "need": 4}
            Path(arg("--out")).write_text(json.dumps({"summary": summary}))
            return 0
        if script.endswith("packbuilder/pack/assemble.py"):      # the made-up pack, whatever the parts
            fixtures.fake_pack(weekly.OUT / "packs" / f"us-{args[0]}")
            return 0
        if script.endswith("build/check_state.py"):              # the pack against the state table: passed
            out = Path(weekly.REPO) / arg("--out")                # its paths: from the repository, where steps run
            out.parent.mkdir(parents=True, exist_ok=True)
            checks = [{"name": "routing_levels", "result": "passed",
                       "numbers": {"tiles_by_level": {"0": 1, "1": 4, "2": 60}}}]
            checks += [{"name": n, "result": "skipped", "why": "made up"} for n in self.state_skipped]
            out.write_text(json.dumps({"state": "PA", "ok": True, "failed": [], "skipped": self.state_skipped,
                                       "checks": checks}))
            return 0
        return 0


class FakeGitHub:
    """The gh commands weekly.py runs, on releases held in memory ({tag: {"draft", "assets": {name: bytes}}},
    oldest first), each logged with its words, answering as gh does: the list newest first and cut at its
    --limit; an upload with --clobber deletes the file and then uploads it; a download of a file the
    release lacks fails with "no assets match the file pattern"; an asset's view carries its digest
    ("sha256:<hex>") unless self.digests is False; an edit changes the draft state only when given
    --draft=. fault() makes the next matching commands fail with GitHub's words: after doing their work
    when done=True (an answer lost on the way), or, for an upload with --clobber, after deleting the file
    and before uploading it when gap=True. fault_at(n, kind) makes the n-th command (counted from 1, in
    self.log) fail before it took effect ("before") or after (its answer lost, "lost"). The token's rate
    limit: self.remaining and self.reset. self.unsafe: each delete or set-to-draft of a release that a
    published catalog named at that moment."""

    def __init__(self, releases=None, remaining=1000):
        self.releases, self.log, self.faults = releases if releases is not None else {}, [], []
        self.remaining, self.reset, self.digests = remaining, int(time.time()) + 600, True
        self.at, self.unsafe = {}, []

    def fault(self, words, said, times=1, done=False, gap=False):
        self.faults.append([list(words), said, times, done, gap])

    def fault_at(self, n, kind):
        self.at[n] = kind

    def named(self) -> set:
        """The builds the published catalog.json and comma.json name now."""
        out = set()
        for name in weekly.CATALOGS:
            data = self.releases.get("catalog", {"assets": {}})["assets"].get(name)
            cat = json.loads(data) if data else {}
            out |= weekly.named_builds(cat) if isinstance(cat, dict) else set()
        return out

    def run(self, cmd, capture_output=False, text=False, check=False, **_kw):
        if not cmd or cmd[0] != "gh":
            raise AssertionError(f"only gh is faked: {cmd}")
        args = [str(c) for c in cmd[1:]]
        self.log.append(args)
        kind = self.at.pop(len(self.log), None)
        f = next((f for f in self.faults if f[2] > 0 and all(any(x == w or x.endswith("/" + w) for x in args)
                                                              for w in f[0])), None)
        if kind:
            if kind == "lost":
                self.handle(args)
            out, err, rc = "", {"lost": "HTTP 502: Bad Gateway",
                                "before": "error connecting to api.github.com: dial tcp: i/o timeout"}[kind], 1
        elif f:
            f[2] -= 1
            if f[3]:
                self.handle(args)
            elif f[4] and args[1] == "upload" and "--clobber" in args and args[2] in self.releases:
                for x in args[3:]:
                    self.releases[args[2]]["assets"].pop(Path(x).name, None)
            out, err, rc = "", f[1], 1
        else:
            out, err, rc = self.handle(args)
        if check and rc:
            raise subprocess.CalledProcessError(rc, cmd)
        return subprocess.CompletedProcess(cmd, rc, out if text else out.encode(), err if text else err.encode())

    def handle(self, a):
        if a[:2] == ["api", "rate_limit"]:
            core = {"limit": 1000, "remaining": self.remaining, "reset": self.reset, "used": 1000 - self.remaining}
            return json.dumps({"resources": {"core": core}}), "", 0
        verb, tag = a[1], a[2] if len(a) > 2 else None
        if verb == "list":
            rows = [{"tagName": t, "isDraft": r["draft"]} for t, r in reversed(self.releases.items())]
            return json.dumps(rows[:int(a[a.index("--limit") + 1])] if "--limit" in a else rows[:30]), "", 0
        if verb == "create":
            if tag in self.releases:
                return "", "HTTP 422: Validation Failed (tag_name already_exists)", 1
            self.releases[tag] = {"draft": "--draft" in a, "assets": {}}
            return "", "", 0
        if tag not in self.releases:
            return "", "release not found", 1
        r = self.releases[tag]
        if verb == "view":
            def asset(n, b):
                return {"name": n, "size": len(b), **({"digest": "sha256:" + hashlib.sha256(b).hexdigest()}
                                                      if self.digests else {})}
            return (json.dumps({"assets": [asset(n, b) for n, b in r["assets"].items()]}) if "--json" in a else ""), "", 0
        if verb == "upload":
            files = [x for x in a[3:] if not x.startswith("--")]
            if "--clobber" in a:
                for f in files:
                    r["assets"].pop(Path(f).name, None)
            for f in files:
                if Path(f).name in r["assets"]:
                    return "", f"asset under the same name already exists: {Path(f).name}", 1
                r["assets"][Path(f).name] = Path(f).read_bytes()
            return "", "", 0
        if verb == "edit":
            if any(x.startswith("--draft=") for x in a):
                if "--draft=true" in a and not r["draft"] and tag in self.named():
                    self.unsafe.append(a)                        # a public release a catalog names, hidden
                r["draft"] = "--draft=true" in a
            return "", "", 0
        if verb == "delete":
            if not r["draft"] and tag in self.named():
                self.unsafe.append(a)                            # a public release a catalog names, deleted
            del self.releases[tag]
            return "", "", 0
        if verb == "download":
            name, folder = a[a.index("--pattern") + 1], Path(a[a.index("--dir") + 1])
            if name not in r["assets"]:
                return "", "no assets match the file pattern", 1
            folder.mkdir(parents=True, exist_ok=True)
            (folder / name).write_bytes(r["assets"][name])
            return "", "", 0
        raise AssertionError(f"gh {a} is not faked")

    def state(self) -> dict:
        return {t: (r["draft"], sorted(r["assets"])) for t, r in self.releases.items()}


def old_comma_json(*tags) -> bytes:
    """A comma.json published before, naming these builds of Pennsylvania (made-up files, the real shape)."""
    cc = weekly.catalog_code()

    def part(tag, name, file):
        return {"name": name, "file": file, "optional": False, "bytes": 10, "sha256": "0" * 64,
                "transfer": {"path": f"../{tag}/{file}", "encoding": "identity", "bytes": 10, "sha256": "0" * 64}}
    packs = [{"id": "us-pa", "state": "PA", "name": "Pennsylvania", "pack_version": int(t[6:]),
              "osm_snapshot": "2026-10-31", "bounds": fixtures.ERIE_BOUNDS, "valhalla_version": "3.9.1",
              "credit": "© OpenStreetMap contributors",
              "parts": [part(t, n, f) for n, f in (("routing", "routing.tar"), ("search", "search.sqlite"),
                                                   ("search_code", "search-code.tar"), ("roads", "roads.tar"))]}
             for t in tags]
    return (json.dumps({"format": cc.FORMAT, "serial": 20261101000000, "generated_utc": "2026-11-01T00:00:00Z",
                        "licence": cc.cf.LICENCE, "engines": cc.engines(), "packs": packs}, indent=1) + "\n").encode()


def fill_store(store) -> None:
    """The store as a publish on this machine leaves it: every input that differs from its index, put into it."""
    idx = store.index()
    dest = weekly.DATA / "store-tmp" / "inputs-here"
    assets = weekly.export_inputs(weekly.items(), idx, dest)
    weekly.put_inputs(store, [(dest, assets, set(assets))], idx)


def clone(entry: dict, st: str, name: str, version: int) -> dict:
    """The made-up Pennsylvania build's catalog.json or comma.json entry as another state's or another
    week's build (its files are the same bytes under the other build's folder)."""
    e = json.loads(json.dumps(entry).replace(BUILD, f"us-{st}-{version}"))
    e.update(id=f"us-{st}", state=st.upper(), name=name, pack_version=version)
    return e


class WeeklyTest(unittest.TestCase):
    def setUp(self):
        self.d = tempfile.TemporaryDirectory()
        self.tmp = Path(self.d.name)
        self.saved = []
        self.addCleanup(self.undo)                              # also when a setUp fails half-way
        # the configuration these tests rest on, whatever config.json says (its states change at every step)
        self.patch(weekly, "CONFIG", json.loads(json.dumps(weekly.CONFIG)))
        weekly.CONFIG.update(states=["pa"], keep_builds=2)
        weekly.CONFIG["routing"].update(shards=8, threads=4, memory_max=None)
        weekly.reset_waits()
        env = mock.patch.dict(os.environ)                       # a test's environment ends with it
        env.start()
        self.addCleanup(env.stop)
        for k in ("GITHUB_ACTIONS", "GITHUB_REF", "GITHUB_SHA", "GITHUB_STEP_SUMMARY", "BEAMLINE_STATES"):
            os.environ.pop(k, None)
        out, data = self.tmp / "out", self.tmp / "data"
        for k, v in {"OUT": out, "RUN_JSON": out / "run.json", "LOGS": out / "logs", "COMMA": out / "comma",
                     "DATA": data, "COMMA_DATA": data / "comma", "MAPD_TOOL": data / "comma" / "mapd-tool",
                     "COMMA_SETUP": data / "comma" / "setup.json"}.items():
            self.patch(weekly, k, v)
        # a faked failed request never makes the log look at a real server's addresses (no network here)
        self.patch(weekly, "reach", lambda url, every_s=20.0: None)
        self.old_epoch = os.environ.get("SOURCE_DATE_EPOCH")
        os.environ["SOURCE_DATE_EPOCH"] = str(common.utc_epoch(fixtures.CREATED))
        # The made-up pack's search.sqlite is not a search file: check.py's question to the search code
        # (search_code.answers, run for real in test_search_code) is stood in for; a test sets self.answer.
        self.answer = None
        self.patch(search_code, "answers", self.fake_answers)
        self.waits = []                                         # no test sleeps: every pause is recorded
        self.patch(weekly, "wait", lambda seconds, why: self.waits.append(round(seconds)))

    def fake_answers(self, tar, db, addresses, state, *a, **k):
        search_code.verify(tar, None, None)                  # what answers() checks before running anything
        if self.answer:
            raise common.Refused(self.answer)
        return {"probes": "known", "answered": [{"query": "Erie", "title": "Erie", "state": state}]}

    def undo(self):
        for obj, name, value in reversed(self.saved):
            setattr(obj, name, value)
        self.saved.clear()

    def tearDown(self):
        if self.old_epoch is None:
            os.environ.pop("SOURCE_DATE_EPOCH", None)
        else:
            os.environ["SOURCE_DATE_EPOCH"] = self.old_epoch
        self.d.cleanup()

    def patch(self, obj, name, value):
        self.saved.append((obj, name, getattr(obj, name)))
        setattr(obj, name, value)

    # ---------------------------------------------------------------- a site as the run leaves it
    def site(self, comma_ok=True) -> dict:
        """The phone's pack and site, the comma parts and, through the run's own build_comma_catalog,
        comma.json with the comma result recorded in run.json (or a run.json whose comma side failed)."""
        out = weekly.OUT
        man = fixtures.fake_pack(out / "packs" / "us-pa")
        fixtures.fake_parts(out / "comma" / "us-pa", manifest_path=out / "packs" / "us-pa" / "manifest.json")
        steps = FakeSteps()
        self.patch(weekly, "step", steps)
        run = {"checks_passed": True, "comma": {"ok": None}, "packs": {"pa": {"pack_version": man["pack_version"]}}}
        weekly.build_site(run)
        self.assertIsNone(quiet(weekly.build_comma_catalog, run))
        self.assertIs(run["comma"]["ok"], True)
        if not comma_ok:  # every comma file and comma.json's own record are right: only "ok" says no
            run["comma"].update(ok=False, failed={"stage": "check", "why": "made up"})
        run.update(states=["pa"], checks={"pa": {"ok": True, "first_publish": True}})
        weekly.save_run(run)
        weekly.write_result(run, None, None, False)          # data/out/results/result-pa/, as run leaves it
        self.cat = json.loads((out / "site" / "catalog" / "catalog.json").read_text(encoding="utf-8"))
        self.comma_bytes = (out / "site" / "catalog" / "comma.json").read_bytes()
        self.comma = json.loads(self.comma_bytes)
        return run

    def last_week(self, dest: Path) -> bytes:
        """A folder as last week's publish left it: two builds, catalog.json naming the newer, comma.json
        naming the older (its comma side had failed the week after). Returns comma.json's bytes."""
        site = json.loads((weekly.OUT / "site" / "catalog" / "catalog.json").read_text(encoding="utf-8"))
        for t in (OLD, OLDER):
            (dest / t).mkdir(parents=True)
            (dest / t / "manifest.json").write_text("{}")
        (dest / "catalog").mkdir()
        cat = {**site, "serial": 20261108000000, "generated_utc": "2026-11-08T00:00:00Z",
               "packs": [clone(site["packs"][0], "pa", "Pennsylvania", int(OLD[6:]))]}
        (dest / "catalog" / "catalog.json").write_text(json.dumps(cat, indent=1))
        old = old_comma_json(OLDER)
        (dest / "catalog" / "comma.json").write_bytes(old)
        return old

    def gather(self, dest=None, planned=("pa",), results=None, packs=None, routing_report=None, missing=None):
        """gather from data/out (a local run's results and site), or the folders given; --local dest, else --github."""
        quiet(weekly.cmd_gather, argparse.Namespace(
            results=str(results or weekly.OUT / "results"), packs=str(packs or weekly.OUT / "site"),
            planned=json.dumps(list(planned)), routing_report=routing_report, missing=missing,
            github=dest is None, local=None if dest is None else str(dest)))
        return json.loads((weekly.OUT / "gather.json").read_text(encoding="utf-8"))

    def publish(self, dest=None, inputs=None, shared=None, store_release=None):
        a = argparse.Namespace(github=dest is None, local=None if dest is None else str(dest),
                               store=None if store_release else str(self.tmp / "store"), store_release=store_release,
                               inputs=inputs, shared_inputs=shared)
        return quiet(weekly.cmd_publish, a)

    def publish_local(self, dest: Path, planned=("pa",)):
        """The local build's sequence after run: gather from its results and site, then publish into dest."""
        self.gather(dest, planned)
        return self.publish(dest)

    def report(self) -> dict:
        return json.loads((weekly.OUT / "publish-report.json").read_text(encoding="utf-8"))

    def run_json(self) -> dict:
        return json.loads(weekly.RUN_JSON.read_text(encoding="utf-8"))


# ==================================================================== the run: the comma side kept apart
class RunKeepsTheCommaSideApart(WeeklyTest):
    def setUp(self):
        super().setUp()
        w = weekly
        self.patch(w, "restore_inputs", lambda run, store: {"format": "beamline-inputs/1", "assets": {}})

        def fetch(run, store=None):
            run["snapshot"], run["osm_snapshot"] = "261120", "2026-11-20"
            return "261120"
        self.patch(w, "fetch_extracts", fetch)
        self.patch(w, "refresh_inputs", lambda run, idx: None)
        self.patch(w, "build_parts", lambda run, keep_work: {"pa": {}})

        def assemble(run, parts, keep_work):
            man = fixtures.fake_pack(w.OUT / "packs" / "us-pa")
            run.setdefault("packs", {})["pa"] = {
                "pack_id": man["pack_id"], "pack_version": man["pack_version"], "osm_snapshot": man["osm_snapshot"],
                "graph_build": "test", "parts": {k: v["bytes"] for k, v in man["parts"].items()},
                "total_bytes": sum(v["bytes"] for v in man["parts"].values())}
        self.patch(w, "assemble", assemble)
        self.setup_record(True)

    def setup_record(self, ok: bool, error: str = ""):
        weekly.MAPD_TOOL.mkdir(parents=True, exist_ok=True)
        (weekly.MAPD_TOOL / "mapd").write_bytes(b"made up")
        rec = {"ok": ok} if ok else {"ok": False, "error": error, "log": "data/comma/setup-mapd.log"}
        weekly.COMMA_SETUP.write_text(json.dumps(rec))
        if not ok:
            (weekly.COMMA_DATA / "setup-mapd.log").write_text("go: cannot reach the module proxy\n")

    def run_build(self, steps: FakeSteps) -> str:
        self.patch(weekly, "step", steps)
        a = argparse.Namespace(store=str(self.tmp / "store"), store_release=None, previous_catalog=None,
                               allow_smaller=False, keep_work=False)
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(io.StringIO()):
            weekly.cmd_run(a)                                   # never ends as failed for the comma side
        return buf.getvalue()

    def assert_phone_only_publish(self, run_text: str, stage: str):
        run = self.run_json()
        self.assertTrue(run["checks_passed"])                   # the phone's checks: the comma result is not among them
        self.assertNotIn("comma", run["checks"]["pa"])
        self.assertIs(run["comma"]["ok"], False)
        self.assertEqual(run["comma"]["failed"]["stage"], stage)
        self.assertIn("THE COMMA SIDE FAILED", run_text)
        site = weekly.OUT / "site"
        self.assertTrue((site / "catalog" / "catalog.json").is_file())
        self.assertFalse((site / "catalog" / "comma.json").exists())
        self.assertIn("FAILED", (weekly.OUT / "summary.md").read_text(encoding="utf-8"))
        dest = self.tmp / "published"
        old = self.last_week(dest)
        with self.assertRaises(SystemExit) as cm:              # ends as failed ...
            self.publish_local(dest)
        self.assertIn("the comma side of pa is not written (its comma side failed", str(cm.exception))
        # ... after publishing the phone's side exactly as without a comma side
        names = {p.name for p in (dest / BUILD).iterdir()}
        phone = {q["transfer"]["path"].split("/")[-1] for q in
                 json.loads((site / "catalog" / "catalog.json").read_text(encoding="utf-8"))["packs"][0]["parts"]}
        self.assertEqual(names, phone | {"manifest.json", "RELEASE-NOTES.md"})
        self.assertFalse(names & COMMA_FILES)
        self.assertIn("no comma parts", (dest / BUILD / "RELEASE-NOTES.md").read_text(encoding="utf-8"))
        self.assertEqual((dest / "catalog" / "catalog.json").read_bytes(), (site / "catalog" / "catalog.json").read_bytes())
        self.assertEqual((dest / "catalog" / "comma.json").read_bytes(), old)     # last week's, untouched
        # keep_builds 2 would delete the oldest, but the published comma.json names it
        self.assertEqual(sorted(p.name for p in dest.iterdir()), sorted(["catalog", BUILD, OLD, OLDER]))
        rep = self.report()
        self.assertEqual((rep["states"]["pa"]["result"], rep["uploaded"]), ("published", {"catalog.json": True}))
        self.assertEqual(rep["after"]["comma.json"], rep["before"]["comma.json"])
        with self.assertRaises(SystemExit):
            quiet(weekly.cmd_comma_status, None)

    def test_all_comma_steps_pass(self):
        steps = FakeSteps()
        text = self.run_build(steps)
        self.assertNotIn("COMMA SIDE FAILED", text)
        run = self.run_json()
        self.assertTrue(run["checks_passed"])
        self.assertIs(run["comma"]["ok"], True)
        # every comma step has the comma time limit; the phone's steps run as before, without one
        comma_steps = {"comma-search-code-pa", "comma-roads-pa", "comma-mapd-pa", "check-comma-pa", "comma-catalog"}
        self.assertLessEqual(comma_steps, set(steps.limits))
        self.assertEqual({n: steps.limits[n] for n in comma_steps}, {n: 1800 for n in comma_steps})
        self.assertEqual({n: v for n, v in steps.limits.items() if n not in comma_steps}, {n: None for n in steps.limits
                                                                                         if n not in comma_steps})
        check = json.loads((weekly.OUT / "checks" / "comma-pa.json").read_text())
        self.assertTrue(check["search_answers"]["ok"])
        self.assertEqual(check["search_code"]["release"], 1)
        comma_json = weekly.OUT / "site" / "catalog" / "comma.json"
        self.assertEqual(run["comma"]["comma_json"]["sha256"], hashlib.sha256(comma_json.read_bytes()).hexdigest())
        self.assertEqual(steps.calls[-1], "comma-catalog")
        dest = self.tmp / "published"
        self.last_week(dest)
        self.publish_local(dest)                                # no SystemExit
        self.assertEqual((dest / "catalog" / "comma.json").read_bytes(), comma_json.read_bytes())
        names = {p.name for p in (dest / BUILD).iterdir()}
        for q in json.loads(comma_json.read_bytes())["packs"][0]["parts"]:
            self.assertIn(q["transfer"]["path"].split("/")[-1], names)
        self.assertEqual(sorted(p.name for p in dest.iterdir()), sorted(["catalog", BUILD, OLD]))   # as before
        self.assertEqual(self.report()["states"]["pa"]["comma"], "published")
        quiet(weekly.cmd_comma_status, None)

    def test_an_invalid_part_fails_the_comma_check_and_stops_comma_json(self):
        steps = FakeSteps(broken={"comma-roads-pa"})
        text = self.run_build(steps)
        self.assertIn("check-comma-pa", steps.calls)
        self.assertNotIn("comma-catalog", steps.calls)          # no comma.json is written
        self.assertIn("catalog", steps.calls)                   # the phone's catalog is
        self.assertFalse(json.loads((weekly.OUT / "checks" / "comma-pa.json").read_text())["roads"]["ok"])
        self.assert_phone_only_publish(text, "check")

    def test_a_part_missing_after_its_builder_makes_the_check_fail(self):
        steps = FakeSteps(missing={"comma-mapd-pa"})            # mapd.py "passes" but writes no mapd.tar
        text = self.run_build(steps)
        self.assertIn("check-comma-pa", steps.calls)
        self.assertNotIn("comma-catalog", steps.calls)
        result = json.loads((weekly.OUT / "checks" / "comma-pa.json").read_text())
        self.assertEqual((result["search_code"]["ok"], result["roads"]["ok"], result["mapd"]["ok"]), (True, True, False))
        self.assert_phone_only_publish(text, "check")

    def test_a_missing_part_stops_the_rest_of_the_comma_side(self):
        steps = FakeSteps(fail={"comma-roads-pa"})              # roads.py exits 1: no roads.tar
        text = self.run_build(steps)
        self.assertNotIn("comma-mapd-pa", steps.calls)
        self.assertNotIn("check-comma-pa", steps.calls)
        self.assertNotIn("comma-catalog", steps.calls)
        self.assertEqual(self.run_json()["comma"]["skipped"], ["check", "catalog"])
        self.assert_phone_only_publish(text, "parts")

    def test_a_failed_mapd_setup_skips_every_comma_step(self):
        self.setup_record(False, "packbuilder/comma/mapd.py setup failed (exit 1)")
        steps = FakeSteps()
        text = self.run_build(steps)
        self.assertFalse([c for c in steps.calls if "comma" in c])
        self.assertTrue((weekly.LOGS / "setup-mapd.log").is_file())      # kept with this run's logs
        self.assertIn("setup failed", self.run_json()["comma"]["failed"]["why"])
        self.assert_phone_only_publish(text, "setup")

    def test_search_code_that_does_not_answer_fails_the_comma_check(self):
        self.answer = "the search code does not answer from this search file: 'Peach Street': no results"
        steps = FakeSteps()
        text = self.run_build(steps)
        self.assertIn("check-comma-pa", steps.calls)
        self.assertNotIn("comma-catalog", steps.calls)
        result = json.loads((weekly.OUT / "checks" / "comma-pa.json").read_text())
        self.assertEqual((result["search_code"]["ok"], result["search_answers"]["ok"], result["roads"]["ok"]),
                         (True, False, True))
        self.assertIn("Peach Street", result["search_answers"]["error"])
        self.assert_phone_only_publish(text, "check")

    def test_a_comma_step_past_its_time_limit_is_killed_and_fails_the_comma_side(self):
        """A stalled step (here: the Mapd build, a command that sleeps) is killed at the comma time limit and
        counts as that step's failure; the phone's packs go on."""
        self.patch(weekly, "CONFIG", json.loads(json.dumps(weekly.CONFIG)))
        weekly.CONFIG["comma"]["step_time_limit_s"] = 1
        steps = FakeSteps(hang={"comma-mapd-pa"})
        t0 = time.time()
        text = self.run_build(steps)
        self.assertLess(time.time() - t0, 60)
        rec = self.run_json()["steps"]["comma-mapd-pa"]
        self.assertEqual((rec["returncode"], rec["timed_out"], rec["time_limit_s"]), (weekly.TIMED_OUT, True, 1))
        self.assertIn("time limit of 1 s", self.run_json()["comma"]["failed"]["why"])
        self.assertIn("ran past its time limit", (weekly.LOGS / "comma-mapd-pa.log").read_text(encoding="utf-8"))
        self.assertNotIn("check-comma-pa", steps.calls)
        self.assert_phone_only_publish(text, "parts")

    def test_a_comma_check_past_its_time_limit_fails_the_comma_side(self):
        self.patch(weekly, "CONFIG", json.loads(json.dumps(weekly.CONFIG)))
        weekly.CONFIG["comma"]["step_time_limit_s"] = 1
        steps = FakeSteps(hang={"check-comma-pa"})
        text = self.run_build(steps)
        self.assertIn("time limit", self.run_json()["comma"]["failed"]["why"])
        self.assertNotIn("comma-catalog", steps.calls)
        self.assert_phone_only_publish(text, "check")

    def test_a_comma_json_whose_check_failed_is_not_left_to_publish(self):
        steps = FakeSteps(catalog_check_fails=True)
        text = self.run_build(steps)
        self.assertEqual(steps.calls[-1], "comma-catalog")
        self.assert_phone_only_publish(text, "catalog")

    def test_cmd_setup_goes_on_after_a_failed_mapd_setup(self):
        steps = FakeSteps(fail={"setup-mapd"})
        self.patch(weekly, "step", steps)
        self.patch(weekly, "java_major", lambda: 25)
        self.patch(weekly, "VENV", self.tmp / "venv")
        quiet(weekly.cmd_setup, None)                           # no SystemExit
        self.assertEqual(steps.calls[-1], "setup-mapd")
        self.assertFalse(json.loads(weekly.COMMA_SETUP.read_text())["ok"])

    def test_setup_survives_a_failed_mapd_setup(self):
        """cmd_setup's last step: a failure is recorded, never raised (go.dev, the Go proxy or
        StarPilot's repository unreachable, a missing pin)."""
        self.patch(weekly, "step", FakeSteps(fail={"setup-mapd"}))
        self.assertFalse(quiet(weekly.setup_comma, {}))
        rec = json.loads(weekly.COMMA_SETUP.read_text())
        self.assertFalse(rec["ok"])
        self.assertTrue((weekly.COMMA_DATA / "setup-mapd.log").is_file())

        def crash(*_a, **_k):
            raise OSError("no such file: .venv/map/bin/python")
        self.patch(weekly, "step", crash)
        self.assertFalse(quiet(weekly.setup_comma, {}))
        self.assertIn("OSError", json.loads(weekly.COMMA_SETUP.read_text())["error"])
        self.patch(weekly, "step", FakeSteps())
        (weekly.MAPD_TOOL / "mapd").write_bytes(b"made up")
        self.assertTrue(quiet(weekly.setup_comma, {}))
        # a stalled fetch or module download: killed at the comma time limit, recorded, never raised
        self.patch(weekly, "CONFIG", json.loads(json.dumps(weekly.CONFIG)))
        weekly.CONFIG["comma"]["step_time_limit_s"] = 1
        steps = FakeSteps(hang={"setup-mapd"})
        self.patch(weekly, "step", steps)
        self.assertFalse(quiet(weekly.setup_comma, {}))
        self.assertEqual(steps.limits["setup-mapd"], 1)
        rec = json.loads(weekly.COMMA_SETUP.read_text())
        self.assertFalse(rec["ok"])
        self.assertIn("time limit of 1 s", rec["error"])
        self.assertIn("ran past its time limit", (weekly.COMMA_DATA / "setup-mapd.log").read_text(encoding="utf-8"))

    # ---------------------------------------------------------------- result.json, whatever the run's end
    def result(self) -> dict:
        return json.loads((weekly.OUT / "result.json").read_text(encoding="utf-8"))

    def test_result_of_a_good_run(self):
        self.patch(weekly, "REPO", self.tmp)                    # the per-state inputs live under the test's folder
        zip_ = weekly.DATA / "addresses-pa" / "download" / "county.zip"
        zip_.parent.mkdir(parents=True)
        zip_.write_bytes(b"made-up census file")
        self.run_build(FakeSteps())
        r = self.result()
        cat = json.loads((weekly.OUT / "site" / "catalog" / "catalog.json").read_text(encoding="utf-8"))
        comma = json.loads((weekly.OUT / "site" / "catalog" / "comma.json").read_text(encoding="utf-8"))
        self.assertEqual((r["format"], r["state"], r["pack_id"], r["pack_version"]),
                         ("beamline-state-result/1", "pa", "us-pa", 202611211859))
        self.assertEqual((r["ok"], r["failed_stage"], r["error"]), (True, None, None))
        self.assertEqual(r["checks"], self.run_json()["checks"])
        self.assertTrue(r["checks"]["pa"]["ok"])
        self.assertIs(r["first_publish"], True)                 # no published catalog to compare with
        self.assertEqual((r["graph_build"], r["osm_snapshot"]), ("test", "2026-11-20"))
        self.assertEqual(r["catalog_entry"], cat["packs"][0])
        self.assertEqual((r["comma_ok"], r["comma_entry"]), (True, comma["packs"][0]))
        self.assertEqual(r["sizes"]["parts"], self.run_json()["packs"]["pa"]["parts"])
        self.assertEqual(r["sizes"]["transfer_bytes"], self.run_json()["catalog"]["packs"][0]["transfer_bytes"])
        self.assertIn({"name": "check-state-pa", "wall_s": None, "peak_mib": None}, r["steps"])
        self.assertIsNone(r["downloads"])                        # no address download report
        # the one-job run: publish packs the state's inputs itself, nothing goes to data/out/inputs-out/
        self.assertEqual(r["inputs_out"], [])
        self.assertFalse((weekly.OUT / "inputs-out").exists())

    def test_result_with_the_address_downloads_and_a_failed_comma_side(self):
        downloads = {"format": "beamline-address-downloads/1",
                     "census": {"files": 3, "bytes": 1200, "seconds": 4.5, "retries": 1, "failed": 0}}
        p = weekly.DATA / "addresses-pa" / "reports" / "downloads.json"
        p.parent.mkdir(parents=True)
        p.write_text(json.dumps(downloads))
        self.run_build(FakeSteps(fail={"comma-roads-pa"}))
        r = self.result()
        self.assertEqual(r["downloads"], downloads)
        self.assertEqual((r["ok"], r["comma_ok"], r["comma_entry"]), (True, False, None))   # the phone's side passed

    def test_result_of_a_failed_stage(self):
        def fetch(run, store=None):
            raise SystemExit("Geofabrik: made-up failure")
        self.patch(weekly, "fetch_extracts", fetch)
        with self.assertRaises(SystemExit):
            self.run_build(FakeSteps())
        r = self.result()
        self.assertEqual((r["ok"], r["failed_stage"], r["error"]), (False, "extracts", "Geofabrik: made-up failure"))
        self.assertEqual((r["pack_version"], r["catalog_entry"], r["inputs_out"], r["first_publish"]),
                         (None, None, [], None))

    def test_result_of_a_failed_check(self):
        with self.assertRaises(SystemExit):
            self.run_build(FakeSteps(fail={"check-read-pack-pa"}))
        r = self.result()
        self.assertEqual((r["ok"], r["failed_stage"]), (False, "checks"))
        self.assertIn("a check failed", r["error"])
        self.assertFalse(r["checks"]["pa"]["ok"])
        self.assertEqual(r["pack_version"], 202611211859)
        self.assertIsNone(r["catalog_entry"])                    # no site was written

    def test_result_of_a_failure_after_the_checks_passed(self):
        def site(run):
            raise SystemExit("made-up failure of the site")
        self.patch(weekly, "build_site", site)
        with self.assertRaises(SystemExit):
            self.run_build(FakeSteps())
        r = self.result()
        self.assertTrue(r["checks"]["pa"]["ok"])
        self.assertEqual((r["ok"], r["failed_stage"], r["error"]), (False, "catalog", "made-up failure of the site"))

    def test_an_error_text_leaves_out_the_repositorys_path(self):
        missing = weekly.REPO / "data" / "osm" / "made-up.osm.pbf"

        def fetch(run, store=None):
            raise FileNotFoundError(2, "No such file or directory", str(missing))
        self.patch(weekly, "fetch_extracts", fetch)
        with self.assertRaises(FileNotFoundError):
            self.run_build(FakeSteps())
        r = self.result()
        self.assertEqual(r["failed_stage"], "extracts")
        self.assertNotIn(str(weekly.REPO), r["error"])
        self.assertIn("'data/osm/made-up.osm.pbf'", r["error"])


# ==================================================================== publish: gather and the local form
class PublishLocal(WeeklyTest):
    """The local sequence after run (gather from data/out, publish --local into a folder of releases)."""

    def test_release_files(self):
        self.site()
        c = {"catalog_entry": self.cat["packs"][0], "comma_entry": self.comma["packs"][0], "comma": None}
        files = weekly.release_files(c)
        names = [f["path"].split("/")[-1] for f in files]
        self.assertEqual(names[0], "manifest.json")
        self.assertTrue(all(Path(f["path"]).parent.name == BUILD for f in files))
        cp = {p["name"]: p["transfer"]["path"].split("/")[-1] for p in self.comma["packs"][0]["parts"]}
        for n in ("search_code", "roads", "mapd", "routing", "search", "addresses"):
            self.assertIn(cp[n], names)
        self.assertEqual(len(names), len(set(names)))                  # a shared file once
        phone_only = [f["path"].split("/")[-1] for f in weekly.release_files({**c, "comma": "its comma side failed"})]
        self.assertFalse(set(phone_only) & COMMA_FILES)
        self.assertEqual(set(names) - set(phone_only), {cp["search_code"], cp["roads"], cp["mapd"]})

    def test_comma_problem_takes_exactly_three_cases(self):
        self.site()
        self.assertIsNone(weekly.comma_problem(self.cat, self.comma_bytes))     # the run's own: every build its entry

        def changed(fn, cat=self.cat, **kw):
            c = json.loads(self.comma_bytes)
            fn(c)
            return weekly.comma_problem(cat, json.dumps(c).encode(), **kw)
        self.assertIn("has no entry for", changed(lambda c: c.update(packs=[])))
        self.assertIn("outside its release",
                      changed(lambda c: c["packs"][0]["parts"][3]["transfer"].update(path=f"../{OLD}/search-code.tar")))
        self.assertIn("outside its release",
                      changed(lambda c: c["packs"][0]["parts"][3]["transfer"].update(path=f"../{BUILD}/../x")))
        self.assertIn("SHA-256", changed(lambda c: c["packs"][0]["parts"][4]["transfer"].update(bytes=1)))
        self.assertIn("SHA-256", changed(lambda c: c["packs"][0]["parts"][0]["transfer"].update(sha256="0" * 64)))
        self.assertIn("not beamline-comma-catalog/1", changed(lambda c: c.update(format="beamline-comma-catalog/2")))
        # the serial: a real UTC time, at most two days ahead of this clock (the comma refuses others)
        self.assertIn("not a real UTC time", changed(lambda c: c.update(serial=20261121185960)))
        self.assertIn("not a real UTC time", changed(lambda c: c.update(serial=20261131000000)))
        self.assertIn("not 14 digits", changed(lambda c: c.update(serial=2026112118590)))
        ahead = int((datetime.now(timezone.utc) + timedelta(days=2, hours=1)).strftime("%Y%m%d%H%M%S"))
        self.assertIn("two days ahead", changed(lambda c: c.update(serial=ahead)))
        soon = int((datetime.now(timezone.utc) + timedelta(days=1)).strftime("%Y%m%d%H%M%S"))
        self.assertIsNone(changed(lambda c: c.update(serial=soon)))
        # a publish of two states: Ohio this run's with its comma side, Pennsylvania's comma side failed
        pa, oh = self.cat["packs"][0], clone(self.cat["packs"][0], "oh", "Ohio", 202611211859)
        two = {**self.cat, "packs": [oh, pa]}
        mine, earlier = clone(self.comma["packs"][0], "oh", "Ohio", 202611211859), clone(self.comma["packs"][0], "pa",
                                                                                          "Pennsylvania", int(OLDER[6:]))
        before = {"packs": [earlier]}
        files_ok = {"file_problem": lambda *a: None}

        def two_states(packs, ours=frozenset({"us-oh"}), **kw):
            return changed(lambda c: c.update(packs=packs), cat=two, before=before, ours=set(ours), **{**files_ok, **kw})
        self.assertIsNone(two_states([mine, earlier]))                      # case 2: the entry published before
        self.assertIsNone(two_states([mine]))                               # case 3: no entry
        self.assertIsNone(two_states([mine, self.comma["packs"][0]], ours={"us-oh", "us-pa"}))   # case 1 for both
        # nothing else passes
        self.assertIn("neither this run's nor", two_states([mine, self.comma["packs"][0]]))   # its comma side failed
        self.assertIn("neither this run's nor", two_states([mine, {**earlier, "credit": "other"}]))
        self.assertIn(f"catalog.json {BUILD}", two_states([mine, earlier], ours={"us-oh", "us-pa"}))
        self.assertIn("has no entry for us-oh", two_states([earlier]))
        self.assertIn("twice", two_states([mine, mine]))
        self.assertIn("a pack catalog.json does not have", two_states([mine, clone(mine, "ny", "New York", 202611211859)]))
        self.assertIn("us-oh-202611211859/routing.tar.gz is missing", two_states([mine], file_problem=None))  # ours: its files
        self.assertIn("without parts", two_states([{**mine, "parts": []}]))

    def test_a_comma_json_published_with_a_serial_ahead_of_the_clock_cannot_be_followed(self):
        self.site()
        dest = self.tmp / "published"
        self.last_week(dest)
        c = json.loads((dest / "catalog" / "comma.json").read_bytes())
        c["serial"] = int((datetime.now(timezone.utc) + timedelta(days=3)).strftime("%Y%m%d%H%M%S"))
        (dest / "catalog" / "comma.json").write_text(json.dumps(c))
        with self.assertRaises(SystemExit) as cm:
            self.publish_local(dest)
        self.assertIn("two days ahead", str(cm.exception))
        self.assertEqual(json.loads((dest / "catalog" / "comma.json").read_bytes()), c)
        self.assertTrue((dest / "catalog" / "catalog.json").is_file())  # the phone's side went on
        self.assertEqual(self.report()["states"]["pa"]["result"], "published")

    # ---------------------------------------------------------------- the phone's side: checked before anything
    def assert_kept(self, dest: Path, words: str, change=None):
        """pa keeps last week's pack: nothing of it is published, the catalogs stay, publish ends as failed."""
        self.last_week(dest)
        before = {n: (dest / "catalog" / n).read_bytes() for n in ("catalog.json", "comma.json")}
        if change:                                    # after gather: publish's own check finds it
            self.gather(dest)
            change()
            run = (lambda: self.publish(dest))
        else:
            run = (lambda: self.publish_local(dest))
        with self.assertRaises(SystemExit) as cm:
            run()
        self.assertIn("kept their published pack: pa", str(cm.exception))
        self.assertIn(words, self.report()["states"]["pa"]["why"])
        self.assertFalse((dest / BUILD).exists() or (dest / f".{BUILD}.draft").exists())
        self.assertEqual({n: (dest / "catalog" / n).read_bytes() for n in before}, before)
        self.assertEqual(self.report()["uploaded"], {})

    def flip(self, name):
        f = weekly.OUT / "site" / BUILD / name
        raw = bytearray(f.read_bytes())
        raw[-1] ^= 0xFF                                       # same size, other bytes
        f.write_bytes(bytes(raw))

    def test_a_changed_phone_file_keeps_the_state(self):
        self.site()
        self.flip("map.pmtiles")
        self.assert_kept(self.tmp / "published", f"a file does not match: {BUILD}/map.pmtiles")

    def test_a_file_that_changes_after_gather_keeps_the_state(self):
        self.site()
        self.assert_kept(self.tmp / "published", f"a file does not match: {BUILD}/map.pmtiles",
                         lambda: self.flip("map.pmtiles"))

    def test_a_missing_phone_file_keeps_the_state(self):
        self.site()
        (weekly.OUT / "site" / BUILD / "manifest.json").unlink()
        self.assert_kept(self.tmp / "published", "manifest.json is missing")

    def test_a_result_without_its_catalog_entry_keeps_the_state(self):
        self.site()
        p = weekly.OUT / "results" / "result-pa" / "result.json"
        r = json.loads(p.read_text())
        r["catalog_entry"] = None
        p.write_text(json.dumps(r))
        self.assert_kept(self.tmp / "published", "names no catalog entry of its own build")

    def test_a_failed_comma_result_is_never_published(self):
        """Every comma file is fine, but the result says the comma side failed: the decision is the result's."""
        self.site(comma_ok=False)
        dest = self.tmp / "published"
        old = self.last_week(dest)
        with self.assertRaises(SystemExit):
            self.publish_local(dest)
        self.assertEqual((dest / "catalog" / "comma.json").read_bytes(), old)
        self.assertFalse({p.name for p in (dest / BUILD).iterdir()} & COMMA_FILES)
        self.assertTrue((dest / OLDER).is_dir())                          # the published comma.json names it

    def assert_comma_held_back(self, after_gather: bool):
        """roads.tar changed (found by gather, or after it by publish's own check): only the comma side waits."""
        self.site()
        dest = self.tmp / "published"
        old = self.last_week(dest)
        if after_gather:
            self.gather(dest)
        self.flip("roads.tar")
        with self.assertRaises(SystemExit) as cm:
            self.publish(dest) if after_gather else self.publish_local(dest)
        self.assertIn(f"a comma file does not match: {BUILD}/roads.tar", str(cm.exception))
        self.assertEqual((dest / "catalog" / "comma.json").read_bytes(), old)
        self.assertTrue((dest / BUILD / "manifest.json").is_file())     # the phone's side is published
        self.assertNotIn("roads.tar", {p.name for p in (dest / BUILD).iterdir()})

    def test_a_changed_comma_file_holds_back_only_the_comma_side(self):
        self.assert_comma_held_back(after_gather=False)

    def test_a_comma_file_that_changes_after_gather_holds_back_only_the_comma_side(self):
        self.assert_comma_held_back(after_gather=True)

    def test_the_files_are_hard_links_of_the_packs_or_copies_where_a_link_is_refused(self):
        self.site()
        site = weekly.OUT / "site"
        for refused in (False, True):
            dest = self.tmp / f"published-{refused}"
            with mock.patch.object(weekly.os, "link", side_effect=OSError(18, "Invalid cross-device link")) \
                    if refused else contextlib.nullcontext():
                self.publish_local(dest)
            self.assertEqual((dest / "catalog" / "catalog.json").read_bytes(), (site / "catalog" / "catalog.json").read_bytes())
            for q in [self.cat["packs"][0]["manifest"]] + [p["transfer"] for p in self.cat["packs"][0]["parts"]]:
                name = q["path"].split("/")[-1]
                self.assertEqual(os.path.samefile(dest / BUILD / name, site / BUILD / name), not refused, name)
                self.assertEqual(hashlib.sha256((dest / BUILD / name).read_bytes()).hexdigest(), q["sha256"], name)
            self.assertTrue(quiet(catalog.check_site, dest))                 # every file comma.json names, re-read
            self.assertTrue(quiet(build_catalog.check_site, dest, {3}))      # and catalog.json's
            self.assertIn("RELEASE-NOTES.md", {p.name for p in (dest / BUILD).iterdir()})

    def test_publishing_again_finds_it_published_and_leaves_the_catalogs(self):
        self.site()
        dest = self.tmp / "published"
        self.publish_local(dest)
        self.assertTrue((self.tmp / "store").is_dir())                    # the store folder made when absent
        files = {p: p.read_bytes() for p in (dest / "catalog").iterdir()}
        g = self.gather(dest)
        self.assertEqual(g["already"], ["pa"])
        self.publish(dest)                                                # no SystemExit
        rep = self.report()
        self.assertEqual((rep["states"]["pa"]["result"], rep["uploaded"]), ("already published", {}))
        self.assertEqual({p: p.read_bytes() for p in (dest / "catalog").iterdir()}, files)
        self.assertEqual(sorted(p.name for p in dest.iterdir()), ["catalog", BUILD])

    def test_the_build_the_published_catalog_names_with_other_files_is_kept(self):
        self.site()
        dest = self.tmp / "published"
        self.publish_local(dest)
        p = weekly.OUT / "results" / "result-pa" / "result.json"
        r = json.loads(p.read_text())
        r["catalog_entry"]["credit"] = "made up"
        p.write_text(json.dumps(r))
        self.assertEqual(self.gather(dest)["kept"], {"pa": f"the published catalog names {BUILD} with other files"})

    def test_several_states_of_one_local_run(self):
        """A local run of two states (one job, no --extracts-from): a result per state, then the same two
        commands as for one."""
        out = weekly.OUT
        self.patch(weekly, "step", FakeSteps())
        os.environ["BEAMLINE_STATES"] = "pa,oh"
        self.addCleanup(os.environ.pop, "BEAMLINE_STATES", None)
        fixtures.fake_pack(out / "packs" / "us-pa")
        man = fixtures.fake_pack(out / "packs" / "us-oh")
        man.update(pack_id="us-oh", state="OH", name="Ohio")
        (out / "packs" / "us-oh" / "manifest.json").write_text(json.dumps(man, indent=2) + "\n", encoding="utf-8")
        for st in ("pa", "oh"):
            fixtures.fake_parts(out / "comma" / f"us-{st}", manifest_path=out / "packs" / f"us-{st}" / "manifest.json")
        run = {"states": ["pa", "oh"], "checks_passed": True, "comma": {"ok": None},
               "packs": {st: {"pack_version": man["pack_version"]} for st in ("pa", "oh")},
               "checks": {st: {"ok": True, "first_publish": True} for st in ("pa", "oh")}}
        weekly.build_site(run)
        self.assertIsNone(quiet(weekly.build_comma_catalog, run))
        weekly.write_result(run, None, None, False)
        self.assertEqual(sorted(p.name for p in (out / "results").iterdir()), ["result-oh", "result-pa"])
        self.assertFalse((out / "result.json").exists())                 # a run of one state's own file only
        dest = self.tmp / "published"
        self.publish_local(dest, planned=("pa", "oh"))
        self.assertEqual(sorted(p.name for p in dest.iterdir()), ["catalog", "us-oh-202611211859", BUILD])
        cat = json.loads((dest / "catalog" / "catalog.json").read_bytes())
        self.assertEqual([e["id"] for e in cat["packs"]], ["us-oh", "us-pa"])
        self.assertEqual((dest / "catalog" / "catalog.json").read_bytes(),
                         (out / "site" / "catalog" / "catalog.json").read_bytes())
        self.assertEqual((dest / "catalog" / "comma.json").read_bytes(), (out / "site" / "catalog" / "comma.json").read_bytes())

    def test_prune(self):
        tags = [OLDER, OLD, BUILD, "us-pa-202610250000"]
        both = {"packs": [{"id": "us-pa", "pack_version": 202611211859}, {"id": "us-pa", "pack_version": 202611010000}]}
        self.assertEqual(weekly.prune_list(tags, 1, both), ["us-pa-202610250000", OLD])
        # a file named in another build's release folder keeps that build too
        files = {"packs": [{"id": "us-pa", "pack_version": 202611211859,
                            "parts": [{"transfer": {"path": f"../{OLD}/routing.tar.gz"}}]}]}
        self.assertEqual(weekly.prune_list(tags, 1, files), ["us-pa-202610250000", OLDER])
        self.assertEqual(quiet(weekly.prune, tags, 1, {"packs": []}, None), [])  # the published comma.json not known
        # the addition: a left-over newer than catalog.json's build and named by no catalog is deleted, and
        # never counts among the newest two
        newer, cat = "us-pa-202611291200", {"packs": [{"id": "us-pa", "pack_version": 202611080000}]}
        self.assertEqual(weekly.prune(tags[:2] + [newer], 2, cat, []), [newer])
        self.assertEqual(weekly.prune(tags + [newer], 2, cat, []), sorted([newer, BUILD, "us-pa-202610250000"]))
        self.assertEqual(weekly.prune([OLD, newer], 2, cat, [{"id": "us-pa", "pack_version": 202611291200}]), [])
        # a state kept for weeks keeps its build, however many newer builds of others come and go
        weeks = [f"us-oh-2026{m:02d}010000" for m in range(1, 9)]
        kept = {"packs": [{"id": "us-oh", "pack_version": 202601010000}, {"id": "us-pa", "pack_version": 202611080000}]}
        self.assertNotIn("us-oh-202601010000", weekly.prune(weeks + [OLD, OLDER], 2, kept, []))
        self.assertIn("us-oh-202608010000", weekly.prune(weeks + [OLD, OLDER], 2, kept, []))   # newer, named by none


class ReleaseNotes(WeeklyTest):
    # MAIN_NOTES was recorded, not written: main's build/weekly.py release_notes() of the made-up
    # Pennsylvania entry below (a scratch script loads main's file and this test's site(), and prints it).
    MAIN_NOTES = (
        "Pennsylvania pack 202611211859, OpenStreetMap data of 2026-11-20.\n\nParts as installed: routing_index 0.0 MB, "
        "search 0.1 MB, addresses 0.1 MB, routing 0.1 MB, map 0.0 MB. The app reads them through the catalog (release "
        "'catalog'); file formats: README. The comma parts (search-code.tar, roads.tar, mapd.tar) are read through "
        "comma.json of the same release.\n\nMap data © OpenStreetMap contributors, available under the Open Database "
        "License (ODbL 1.0): https://www.openstreetmap.org/copyright. House numbers also from the U.S. Census Bureau "
        "TIGER/Line files and the USDOT National Address Database (public domain), and the City of Scranton GIS (PDDL "
        "1.0). See ATTRIBUTION.md in this repository.\n")

    def test_each_credit_once_in_its_order(self):
        self.assertEqual(weekly.credits({"credit": "A; B", "parts": [{"credit": "B;  A; C"}, {"credit": None}, "x"]}),
                         ["A", "B", "C"])

    def test_pennsylvanias_are_mains_to_the_byte(self):
        self.site()
        pa = self.cat["packs"][0]
        self.assertEqual(weekly.release_notes(pa), self.MAIN_NOTES)
        self.assertEqual(weekly.release_notes(pa, with_comma=False), self.MAIN_NOTES.replace(
            "The comma parts (search-code.tar, roads.tar, mapd.tar) are read through comma.json of the same release.",
            "This build has no comma parts (its comma side failed)."))

    def test_another_state_leaves_out_only_the_sources_it_lacks(self):
        self.site()
        oh = clone(self.cat["packs"][0], "oh", "Ohio", 202611211859)

        def notes(credit):
            for part in oh["parts"]:
                if "TIGER" in part.get("credit", "") or part["name"] == "addresses":
                    part["credit"] = credit
            return weekly.release_notes(oh).split("\n\n")[2]
        osm = ("Map data © OpenStreetMap contributors, available under the Open Database License (ODbL 1.0): "
               "https://www.openstreetmap.org/copyright.")
        self.assertEqual(notes("© OpenStreetMap contributors; U.S. Census Bureau TIGER/Line"),
                         f"{osm} House numbers also from the U.S. Census Bureau TIGER/Line files (public domain). "
                         f"See ATTRIBUTION.md in this repository.\n")
        self.assertEqual(notes("© OpenStreetMap contributors; U.S. Census Bureau TIGER/Line; USDOT National Address "
                               "Database"),
                         f"{osm} House numbers also from the U.S. Census Bureau TIGER/Line files and the USDOT National "
                         f"Address Database (public domain). See ATTRIBUTION.md in this repository.\n")
        self.assertEqual(notes("© OpenStreetMap contributors"), f"{osm} See ATTRIBUTION.md in this repository.\n")
        self.assertIn("House numbers also from the City of Scranton GIS (PDDL 1.0), and Made-up County GIS.",
                      notes("© OpenStreetMap contributors; City of Scranton GIS; Made-up County GIS"))
        self.assertIn("This build has no comma parts", weekly.release_notes(oh, with_comma=False))


class GitHubTest(WeeklyTest):
    """gather --github and publish --github through a faked gh (no network, no GitHub). Each state's job left
    its result and its site in data/in/ as the workflow downloads them; Ohio and New York are made-up
    builds with Pennsylvania's files."""

    V = 202611211859

    def setUp(self):
        super().setUp()
        self.site()
        self.inn = weekly.DATA / "in"
        self.gh = FakeGitHub()
        self.patch(weekly, "subprocess", types.SimpleNamespace(
            run=self.gh.run, CompletedProcess=subprocess.CompletedProcess, CalledProcessError=subprocess.CalledProcessError,
            Popen=subprocess.Popen))
        for k in ("GITHUB_ACTIONS", "GITHUB_REF"):
            if k in os.environ:
                self.addCleanup(os.environ.__setitem__, k, os.environ.pop(k))

    NAMES = {"pa": "Pennsylvania", "oh": "Ohio", "ny": "New York"}

    def tag(self, st, version=None):
        return f"us-{st}-{version or self.V}"

    def hand_over(self, *sts, comma_ok=True):
        """data/in/results/result-<st>/ and data/in/packs/pack-<st>/ of each state's job. A state other than
        Pennsylvania has bytes of its own in every file: its JSON files name it, its gzip files carry another
        time in their header (the same content once unpacked), the last byte of the others (a tar's padding)
        is its own; its entries give their sizes and SHA-256."""
        for st in sts:
            e = clone(self.cat["packs"][0], st, self.NAMES[st], self.V)
            ce = clone(self.comma["packs"][0], st, self.NAMES[st], self.V)
            folder = self.inn / "packs" / f"pack-{st}" / self.tag(st)
            shutil.copytree(weekly.OUT / "site" / BUILD, folder)
            if st != "pa":
                own = sum(map(ord, st))
                for f in folder.iterdir():
                    data = f.read_bytes()
                    if f.suffix == ".json":
                        f.write_text(json.dumps({**json.loads(data), "made_up_for": st}, indent=1))
                    elif f.suffix == ".gz":
                        f.write_bytes(data[:4] + (1700000000 + own).to_bytes(4, "little") + data[8:])
                    else:
                        f.write_bytes(data[:-1] + bytes([own % 251 + 1]))
                for part in [p for x in (e, ce) for p in x["parts"]]:
                    if part["transfer"]["encoding"] == "identity":     # installed as it is sent
                        part["file_record"] = part["transfer"]
                for rec in [x.get("manifest") for x in (e, ce)] + [p["transfer"] for x in (e, ce) for p in x["parts"]]:
                    if rec:
                        data = (folder / Path(rec["path"]).name).read_bytes()
                        rec.update(bytes=len(data), sha256=hashlib.sha256(data).hexdigest())
                for part in [p for x in (e, ce) for p in x["parts"]]:
                    if "file_record" in part:
                        rec = part.pop("file_record")
                        part.update(bytes=rec["bytes"], sha256=rec["sha256"])
            r = {"format": weekly.RESULT_FORMAT, "state": st, "pack_id": f"us-{st}", "pack_version": self.V, "ok": True,
                 "failed_stage": None, "error": None, "checks": {st: {"ok": True, "first_publish": True}},
                 "first_publish": True, "catalog_entry": e, "comma_ok": comma_ok, "comma_entry": ce if comma_ok else None}
            (self.inn / "results" / f"result-{st}").mkdir(parents=True)
            (self.inn / "results" / f"result-{st}" / "result.json").write_text(json.dumps(r))

    def published_before(self, *sts, comma_version=OLD[6:], older=False):
        """GitHub as last week left it: each state's build OLD (and OLDER) public, catalog.json naming OLD,
        comma.json naming comma_version."""
        cat = {**self.cat, "serial": 20261108000000, "generated_utc": "2026-11-08T00:00:00Z", "packs": sorted(
            (clone(self.cat["packs"][0], st, self.NAMES[st], int(OLD[6:])) for st in sts), key=lambda e: e["state"])}
        comma = {**self.comma, "serial": 20261108000000, "generated_utc": "2026-11-08T00:00:00Z", "packs": [
            clone(self.comma["packs"][0], e["state"].lower(), e["name"], int(comma_version)) for e in cat["packs"]]}
        self.before_bytes = {"catalog.json": json.dumps(cat).encode(), "comma.json": json.dumps(comma).encode()}
        self.gh.releases["catalog"] = {"draft": False, "assets": dict(self.before_bytes)}
        for st in sts:
            for v in (OLD[6:], OLDER[6:]) if older else (OLD[6:],):
                self.gh.releases[self.tag(st, v)] = {"draft": False, "assets": {"manifest.json": b"{}"}}
        return cat, comma

    def fill_inputs(self, *sts):
        """data/in/inputs/inputs-<st>/ of each state's job (one made-up item) and data/in/shared/ (qrank.csv.gz)."""
        for folder, name, data in [(self.inn / "inputs" / f"inputs-{st}", f"addresses-{st}-download.tar",
                                    f"{st} inputs".encode()) for st in sts] + [(self.inn / "shared", "qrank.csv.gz", b"ranks")]:
            folder.mkdir(parents=True)
            (folder / name).write_bytes(data)
            rec = {name: {"path": "data/x", "kind": "file", "identity": "0" * 64, "bytes": len(data),
                          "asset_bytes": len(data)}}
            fname = "shared-inputs.json" if folder.name == "shared" else "inputs-out.json"
            (folder / fname).write_text(json.dumps({"ok": True, "assets": rec}))

    def run_publish(self, planned=("pa",), fails=False, **kw):
        self.gather(planned=planned, results=self.inn / "results", packs=self.inn / "packs", **kw)
        self.gh.log.clear()
        if fails:
            with self.assertRaises(SystemExit) as cm:
                self.publish(inputs=str(self.inn / "inputs"), shared=str(self.inn / "shared"), store_release="inputs")
            return str(cm.exception)
        self.publish(inputs=str(self.inn / "inputs"), shared=str(self.inn / "shared"), store_release="inputs")
        return ""

    def uploads_to_catalog(self):
        return [Path(x).name for a in self.gh.log if a[:3] == ["release", "upload", "catalog"] for x in a[3:]
                if not x.startswith("--")]

    def writes(self):
        return [a for a in self.gh.log if a[:2] in (["release", "create"], ["release", "upload"], ["release", "edit"],
                                                    ["release", "delete"])]

class PublishOnGitHub(GitHubTest):
    def test_comma_side_passed(self):
        self.published_before("pa", comma_version=OLD[6:], older=True)
        self.hand_over("pa")
        weekly.RUN_JSON.unlink()                      # the publish job has the results, not a run's run.json
        self.run_publish()
        self.assertEqual(self.uploads_to_catalog(), ["catalog.json", "comma.json"])      # comma.json after
        self.assertEqual(self.gh.releases["catalog"]["assets"]["comma.json"], self.comma_bytes)
        self.assertEqual(self.gh.releases["catalog"]["assets"]["catalog.json"],
                         (weekly.OUT / "site" / "catalog" / "catalog.json").read_bytes())
        self.assertFalse(self.gh.releases[BUILD]["draft"])
        self.assertTrue(set(self.gh.releases[BUILD]["assets"]) & COMMA_FILES)
        self.assertNotIn(OLDER, self.gh.releases)                                          # pruned, as before
        self.assertIn(OLD, self.gh.releases)
        self.assertTrue(self.report()["ok"])

    def test_comma_side_failed(self):
        _, comma = self.published_before("pa", comma_version=OLDER[6:], older=True)
        self.hand_over("pa", comma_ok=False)
        why = self.run_publish(fails=True)
        self.assertIn("the comma side of pa is not published", why)
        self.assertEqual(self.uploads_to_catalog(), ["catalog.json"])
        self.assertEqual(self.gh.releases["catalog"]["assets"]["comma.json"], self.before_bytes["comma.json"])  # untouched
        self.assertFalse(self.gh.releases[BUILD]["draft"])                                      # published ...
        self.assertFalse(set(self.gh.releases[BUILD]["assets"]) & COMMA_FILES)                  # ... without comma files
        self.assertIn(OLDER, self.gh.releases)                                                  # the comma.json's build

    def test_a_changed_phone_file_writes_nothing(self):
        self.published_before("pa")
        self.hand_over("pa")
        f = self.inn / "packs" / "pack-pa" / BUILD / "routing.json"
        raw = bytearray(f.read_bytes())
        raw[0] ^= 0x01
        f.write_bytes(bytes(raw))
        before = self.gh.state()
        why = self.run_publish(fails=True)
        self.assertIn("kept their published pack: pa", why)
        self.assertEqual(self.writes(), [])                                               # not one write
        self.assertEqual(self.gh.state(), before)

    def test_comma_json_upload_failed(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.fill_inputs("pa")
        self.gh.fault(["upload", "catalog", "comma.json"], "HTTP 502: Bad Gateway", times=4)
        why = self.run_publish(fails=True)
        self.assertIn("comma.json: its upload failed", why)
        self.assertEqual(self.waits, [15, 60, 240])                                       # four tries
        self.assertEqual(self.gh.releases["catalog"]["assets"]["catalog.json"],
                         (weekly.OUT / "site" / "catalog" / "catalog.json").read_bytes())
        # read back: the published comma.json is the one before, so the builds it names are known and kept
        self.assertEqual(self.gh.releases["catalog"]["assets"]["comma.json"], self.before_bytes["comma.json"])
        self.assertIn(OLD, self.gh.releases)                                              # named by comma.json
        self.assertEqual(self.report()["deleted"], [OLDER])                               # named by neither
        self.assertEqual(self.report()["states"]["pa"]["result"], "published")
        # the catalog was published, so the published build's inputs go to the store as after any publish
        self.assertEqual(self.report()["inputs_saved"], ["addresses-pa-download.tar", "qrank.csv.gz"])

    def test_the_second_of_three_uploads_fails_twice(self):
        self.published_before("pa", "oh", "ny")
        self.hand_over("pa", "oh", "ny")
        self.gh.fault(["upload", self.tag("oh")], "HTTP 502: Bad Gateway", times=2)
        why = self.run_publish(("pa", "oh", "ny"), fails=True)
        self.assertIn("kept their published pack: oh", why)
        self.assertIn(weekly.STATE_RETRY_PAUSE_S, self.waits)                             # tried once more
        self.assertNotIn(self.tag("oh"), self.gh.releases)                                # its drafts deleted
        cat = json.loads(self.gh.releases["catalog"]["assets"]["catalog.json"])
        self.assertEqual({e["id"]: e["pack_version"] for e in cat["packs"]},
                         {"us-ny": self.V, "us-oh": int(OLD[6:]), "us-pa": self.V})     # Ohio keeps last week's
        self.assertFalse(self.gh.releases[self.tag("pa")]["draft"] or self.gh.releases[self.tag("ny")]["draft"])
        comma = json.loads(self.gh.releases["catalog"]["assets"]["comma.json"])
        self.assertEqual({e["id"]: e["pack_version"] for e in comma["packs"]},
                         {"us-ny": self.V, "us-oh": int(OLD[6:]), "us-pa": self.V})
        self.assertIn(self.tag("oh", OLD[6:]), self.gh.releases)                          # named by both catalogs
        self.assertIn("upload failed", self.report()["states"]["oh"]["why"])

    def test_an_upload_that_fails_once_is_published_on_its_second_try(self):
        self.published_before("pa")
        self.hand_over("pa")
        self.gh.fault(["upload", BUILD], "HTTP 422: Validation Failed")       # not a gh retry: the state's own
        self.run_publish()
        self.assertEqual(self.waits.count(weekly.STATE_RETRY_PAUSE_S), 1)
        self.assertEqual(len([a for a in self.gh.log if a[:3] == ["release", "create", BUILD]]), 2)
        self.assertFalse(self.gh.releases[BUILD]["draft"])
        self.assertEqual(self.report()["states"]["pa"]["result"], "published")

    def test_a_failure_while_making_public(self):
        self.published_before("pa", "oh", "ny")
        self.hand_over("pa", "oh", "ny")
        self.gh.fault(["edit", self.tag("oh"), "--draft=false"], "HTTP 422: Validation Failed")
        why = self.run_publish(("pa", "oh", "ny"), fails=True)
        self.assertIn("the switch failed", why)
        for st in ("pa", "oh", "ny"):                                                    # all back to drafts
            self.assertTrue(self.gh.releases[self.tag(st)]["draft"], st)
        self.assertEqual(self.gh.releases["catalog"]["assets"], self.before_bytes)                # untouched
        self.assertEqual({s["result"] for s in self.report()["states"].values()}, {"kept"})
        self.assertEqual(self.report()["leftover_tags"], [])

    def test_a_failure_while_setting_back_leaves_reported_leftovers(self):
        self.published_before("pa", "oh")
        self.hand_over("pa", "oh")
        self.gh.fault(["edit", self.tag("oh"), "--draft=false"], "HTTP 422: Validation Failed")
        self.gh.fault(["edit", self.tag("pa"), "--draft=true"], "HTTP 401: Bad credentials")
        why = self.run_publish(("pa", "oh"), fails=True)
        self.assertIn(f"left-over releases: {self.tag('pa')} (public, named by no catalog", why)

    def test_the_job_dies_after_the_catalog_upload_and_is_run_again(self):
        self.published_before("pa", "oh")
        self.hand_over("pa", "oh")

        class Died(BaseException):
            pass

        real = self.gh.handle

        def dies(a):
            if a[:3] == ["release", "upload", "catalog"] and a[3].endswith("comma.json"):
                raise Died()
            return real(a)
        self.gh.handle = dies
        with self.assertRaises(Died):
            self.run_publish(("pa", "oh"))
        self.gh.handle = real
        self.run_publish(("pa", "oh"))                                                   # run again: all of it ends
        g = json.loads((weekly.OUT / "gather.json").read_text())
        self.assertEqual(g["already"], ["oh", "pa"])
        self.assertEqual([a[:3] for a in self.writes()], [["release", "upload", "catalog"]])
        self.assertEqual(self.uploads_to_catalog(), ["comma.json"])                       # only comma.json
        rep = self.report()
        self.assertEqual({st: s["result"] for st, s in rep["states"].items()},
                         {"pa": "already published", "oh": "already published"})
        self.assertEqual({st: s["comma"] for st, s in rep["states"].items()}, {"pa": "published", "oh": "published"})
        self.assertTrue(rep["ok"])

    def test_a_leftover_public_release_with_the_right_files_is_published(self):
        self.published_before("pa")
        self.hand_over("pa")
        files = {p.name: p.read_bytes() for p in (self.inn / "packs" / "pack-pa" / BUILD).iterdir()
                 if p.name not in ("transfer.json", "comma-transfer.json")}
        self.gh.releases[BUILD] = {"draft": False, "assets": files}     # every digest the SHA-256 expected
        self.run_publish()
        self.assertFalse([a for a in self.gh.log if a[:2] in (["release", "create"], ["release", "upload"]) and a[2] == BUILD])
        self.assertIn(["release", "edit", BUILD, "--draft=true"], self.gh.log)
        self.assertFalse(self.gh.releases[BUILD]["draft"])
        self.assertTrue(self.report()["ok"])

    def leftover(self, files=None):
        """A public release of this run's build that no catalog names, with these files (default: the right ones)."""
        right = {p.name: p.read_bytes() for p in (self.inn / "packs" / "pack-pa" / BUILD).iterdir()
                 if p.name not in ("transfer.json", "comma-transfer.json")}
        self.gh.releases[BUILD] = {"draft": False, "assets": dict(right) if files is None else files}
        return right

    def test_a_leftover_public_release_with_other_files_is_made_anew(self):
        self.published_before("pa")
        self.hand_over("pa")
        right = self.leftover({"manifest.json": b"{}"})
        self.run_publish()
        self.assertIn(["release", "delete", BUILD, "--yes", "--cleanup-tag"], self.gh.log)
        self.assertEqual(self.gh.releases[BUILD], {"draft": False, "assets": right})
        self.assertIn(f"{BUILD}: a public release with other files, named by no catalog, was made anew",
                      self.report()["notes"])
        self.assertTrue(self.report()["ok"])

    def test_a_leftover_without_digests_or_with_another_file_is_made_anew(self):
        self.published_before("pa")
        self.hand_over("pa")
        for case in ("no digest", "a file more", "another byte"):
            with self.subTest(case):
                self.gh.digests = case != "no digest"
                right = self.leftover()
                if case == "a file more":
                    self.gh.releases[BUILD]["assets"]["extra.bin"] = b"x"
                if case == "another byte":
                    name = "routing.json"
                    self.gh.releases[BUILD]["assets"][name] = bytes([right[name][0] ^ 1]) + right[name][1:]
                self.run_publish()
                self.assertIn(["release", "delete", BUILD, "--yes", "--cleanup-tag"], self.gh.log)
                self.assertEqual(self.gh.releases[BUILD]["assets"], right)
                del self.gh.releases[BUILD]
                self.gh.releases["catalog"]["assets"] = dict(self.before_bytes)

    def test_a_leftover_that_cannot_be_deleted_is_reported_and_keeps_the_state(self):
        self.published_before("pa")
        self.hand_over("pa")
        self.leftover({"manifest.json": b"{}"})
        self.gh.fault(["delete", BUILD], "HTTP 403: Resource not accessible by integration", times=2)
        why = self.run_publish(fails=True)                                # its delete fails, and so does prune's
        self.assertIn(f"left-over releases: {BUILD} (public, named by no catalog, other files", why)
        self.assertIn("kept their published pack: pa", why)
        self.assertEqual(self.report()["states"]["pa"]["why"],
                         f"a public release {BUILD} with other files exists and could not be deleted")
        self.assertEqual(self.gh.releases[BUILD], {"draft": False, "assets": {"manifest.json": b"{}"}})
        self.gh.log.clear()
        self.run_publish()                                                # once it can be deleted, made anew
        self.assertIn(["release", "delete", BUILD, "--yes", "--cleanup-tag"], self.gh.log)
        self.assertFalse(self.gh.releases[BUILD]["draft"])

    def test_a_public_release_a_catalog_names_is_never_deleted(self):
        self.published_before("pa")
        self.hand_over("pa")
        self.leftover({"manifest.json": b"{}"})
        comma = json.loads(self.gh.releases["catalog"]["assets"]["comma.json"])
        comma["packs"] = [clone(self.comma["packs"][0], "pa", "Pennsylvania", self.V)]   # comma.json names it
        self.gh.releases["catalog"]["assets"]["comma.json"] = json.dumps(comma).encode()
        why = self.run_publish(fails=True)
        self.assertIn("kept their published pack: pa", why)
        self.assertIn("a published catalog names it with other files", self.report()["states"]["pa"]["why"])
        self.assertEqual(self.gh.releases[BUILD], {"draft": False, "assets": {"manifest.json": b"{}"}})
        self.assertFalse([a for a in self.writes() if BUILD in a])

    def test_an_entry_that_is_not_this_runs_and_differs_stops_everything(self):
        self.published_before("pa", "oh", "ny")
        self.hand_over("pa", "oh")
        real = weekly.merged_packs

        def merged(before, entries):
            return [{**e, "name": "Made-up York"} if e["id"] == "us-ny" else e for e in real(before, entries)]
        self.patch(weekly, "merged_packs", merged)
        why = self.run_publish(("pa", "oh"), fails=True)
        self.assertIn("its entry of us-ny is not this run's and differs from the published one", why)
        self.assertNotIn(self.tag("pa"), self.gh.releases)                               # the drafts deleted
        self.assertNotIn(self.tag("oh"), self.gh.releases)
        self.assertEqual(self.gh.releases["catalog"]["assets"]["catalog.json"], self.before_bytes["catalog.json"])
        self.assertFalse([a for a in self.gh.log if a[:2] == ["release", "edit"]])
        # and a release the catalog names that is not public stops it the same way
        self.patch(weekly, "merged_packs", real)
        self.gh.releases[self.tag("ny", OLD[6:])]["draft"] = True
        why = self.run_publish(("pa", "oh"), fails=True)
        self.assertIn(f"the release {self.tag('ny', OLD[6:])} it names is not there", why)

    def test_nothing_differs_and_no_catalog_is_uploaded(self):
        self.published_before("pa")
        (self.inn / "missing.json").parent.mkdir(parents=True, exist_ok=True)
        (self.inn / "missing.json").write_text(json.dumps({"pa": "every machine was refused"}))
        why = self.run_publish(missing=str(self.inn / "missing.json"), fails=True)
        self.assertIn("kept their published pack: pa", why)
        self.assertEqual(self.writes(), [])
        self.assertEqual(self.report()["states"]["pa"]["why"], "not fetched: every machine was refused")

    def test_the_store_receives_only_the_inputs_of_published_states(self):
        self.published_before("pa", "oh")
        self.hand_over("pa", "oh")
        (self.inn / "results" / "result-oh" / "result.json").unlink()                     # Ohio is kept
        self.fill_inputs("pa", "oh")
        self.run_publish(("pa", "oh"), fails=True)
        assets = self.gh.releases["inputs"]["assets"]
        self.assertEqual(sorted(assets), ["addresses-pa-download.tar", "inputs.json", "qrank.csv.gz"])
        self.assertEqual(sorted(json.loads(assets["inputs.json"])["assets"]), ["addresses-pa-download.tar", "qrank.csv.gz"])
        self.assertEqual(len([a for a in self.gh.log if a[:3] == ["release", "upload", "inputs"]
                              and a[3].endswith("inputs.json")]), 1)                      # the index once
        self.assertEqual(self.report()["inputs_saved"], ["addresses-pa-download.tar", "qrank.csv.gz"])

    def test_the_request_count_and_both_rate_limit_reads_are_in_the_report(self):
        self.published_before("pa")
        self.hand_over("pa")
        summary = self.tmp / "step-summary.md"
        summary.write_text("an earlier step's summary\n")
        os.environ["GITHUB_STEP_SUMMARY"] = str(summary)
        self.run_publish()
        self.assertEqual(summary.read_text(), "an earlier step's summary\n" +
                         (weekly.OUT / "publish-report.md").read_text())           # added to, not replaced
        req = self.report()["requests"]
        self.assertEqual(req["count"], len(self.gh.log))
        self.assertEqual(len(req["rate_limit"]), 2)
        self.assertEqual([a for a in self.gh.log if a[0] == "api"], [["api", "rate_limit"]] * 2)
        self.assertIn("Requests: ", (weekly.OUT / "publish-report.md").read_text())

    def test_publish_and_cleanup_refuse_another_ref_in_github_actions(self):
        self.published_before("pa")
        self.hand_over("pa")
        self.gather(planned=("pa",), results=self.inn / "results", packs=self.inn / "packs")
        self.gh.log.clear()
        os.environ.update(GITHUB_ACTIONS="true", GITHUB_REF="refs/heads/trial-51")
        for fn, a in ((weekly.cmd_publish, argparse.Namespace(github=True, local=None, store=None, store_release="inputs",
                                                             inputs=None, shared_inputs=None)),
                      (weekly.cmd_cleanup_drafts, None)):
            with self.assertRaises(SystemExit) as cm:
                quiet(fn, a)
            self.assertIn("only from refs/heads/main, and this run is on refs/heads/trial-51", str(cm.exception))
            self.assertEqual(len(str(cm.exception).splitlines()), 1)
        self.assertEqual(self.gh.log, [])                                                # before any gh call
        os.environ["GITHUB_REF"] = "refs/heads/main"
        self.gh.releases["us-pa-202601010000"] = {"draft": True, "assets": {}}
        quiet(weekly.cmd_cleanup_drafts, None)
        self.assertNotIn("us-pa-202601010000", self.gh.releases)
        # a dry publish (into a folder seed-local made from what gather read) is no write to GitHub: no guard
        os.environ["GITHUB_REF"] = "refs/heads/trial-51"
        quiet(weekly.cmd_seed_local, argparse.Namespace(folder=str(weekly.DATA / "dry"), before=str(weekly.OUT / "before")))
        self.publish(weekly.DATA / "dry")


# ==================================================================== publish: an answer that was lost, read back
class PublishReadsBack(GitHubTest):
    """A failed upload or switch may have been applied, or (gh's --clobber deletes first) have stopped half
    way: the published file is read back before anything is set back."""

    def site_catalog(self):
        return (weekly.OUT / "site" / "catalog" / "catalog.json").read_bytes()

    def test_a_catalog_upload_whose_answers_were_lost_counts_as_uploaded(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.gh.fault(["upload", "catalog", "catalog.json"], "HTTP 502: Bad Gateway", times=4, done=True)
        self.run_publish()
        self.assertEqual(self.gh.releases["catalog"]["assets"]["catalog.json"], self.site_catalog())
        self.assertFalse(self.gh.releases[BUILD]["draft"])
        self.assertTrue(self.report()["ok"])

    def test_a_catalog_upload_that_changed_nothing_sets_the_drafts_back(self):
        self.published_before("pa", "oh", older=True)
        self.hand_over("pa", "oh")
        self.gh.fault(["upload", "catalog", "catalog.json"], "HTTP 502: Bad Gateway", times=4)
        why = self.run_publish(("pa", "oh"), fails=True)
        self.assertIn("the upload of catalog.json failed", why)
        self.assertEqual(self.gh.releases["catalog"]["assets"], self.before_bytes)
        for st in ("pa", "oh"):
            self.assertTrue(self.gh.releases[self.tag(st)]["draft"], st)
        self.assertFalse([a for a in self.gh.log if a[:2] == ["release", "delete"]])

    def test_a_catalog_upload_that_deleted_the_old_file_is_tried_again_after_a_pause(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.gh.fault(["upload", "catalog", "catalog.json"], "HTTP 502: Bad Gateway", times=4, gap=True)
        self.run_publish()
        self.assertEqual(self.waits, [15, 60, 240, weekly.UPLOAD_ROUNDS_S[0]])       # gh's tries, then a round
        self.assertEqual(self.gh.releases["catalog"]["assets"]["catalog.json"], self.site_catalog())
        self.assertFalse(self.gh.releases[BUILD]["draft"])
        self.assertTrue(self.report()["ok"])

    def test_a_catalog_upload_that_never_lands_leaves_the_releases_public(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.fill_inputs("pa")
        self.gh.fault(["upload", "catalog", "catalog.json"], "HTTP 502: Bad Gateway", times=99, gap=True)
        why = self.run_publish(fails=True)
        self.assertIn("catalog.json could not be uploaded, and the published catalog.json is now absent at the last "
                      "read, after a put-back of the catalog.json published before that failed (gh release upload "
                      "catalog failed: HTTP 502: Bad Gateway); the new releases stay public. Run the job again: "
                      "data/out/before/ of this run holds the catalog.json published before it", why)
        self.assertEqual([w for w in self.waits if w in (300, 600)], [300, 600])     # the rounds, bounded
        self.assertFalse(self.gh.releases[BUILD]["draft"])                            # not set back
        self.assertNotIn("catalog.json", self.gh.releases["catalog"]["assets"])
        self.assertEqual(self.gh.releases["catalog"]["assets"]["comma.json"], self.before_bytes["comma.json"])
        self.assertIn(OLDER, self.gh.releases)                                        # nothing pruned
        self.assertNotIn("inputs", self.gh.releases)                                  # nothing stored
        self.assertEqual(self.report()["states"]["pa"]["result"], "public, catalog not confirmed")
        self.assertEqual((weekly.OUT / "before" / "catalog.json").read_bytes(), self.before_bytes["catalog.json"])
        self.gh.faults.clear()                                                        # the next run stops, and says how
        with self.assertRaises(SystemExit) as cm:
            self.gather(planned=("pa",), results=self.inn / "results", packs=self.inn / "packs")
        self.assertIn("no catalog.json is published, but 3 pack release(s) are", str(cm.exception))
        self.assertIn("To put it back", str(cm.exception))

    def test_a_catalog_that_cannot_be_read_back_leaves_the_releases_public(self):
        self.published_before("pa")
        self.hand_over("pa")
        self.gh.fault(["upload", "catalog", "catalog.json"], "HTTP 502: Bad Gateway", times=99)
        real = self.gh.handle

        def handle(a):          # once an upload of the catalog was tried, its view fails too
            if a[:3] == ["release", "view", "catalog"] and ["release", "upload", "catalog"] in [x[:3] for x in self.gh.log]:
                return "", "HTTP 502: Bad Gateway", 1
            return real(a)
        self.gh.handle = handle
        why = self.run_publish(fails=True)
        self.assertIn("the published catalog.json is now unknown: it cannot be read", why)
        self.assertFalse(self.gh.releases[BUILD]["draft"])

    def test_a_release_whose_switch_answer_was_lost_is_set_back_too(self):
        self.published_before("pa", "oh", "ny")
        self.hand_over("pa", "oh", "ny")
        self.gh.fault(["edit", self.tag("oh"), "--draft=false"], "HTTP 422: Validation Failed", done=True)
        why = self.run_publish(("pa", "oh", "ny"), fails=True)
        self.assertIn("the switch failed", why)
        for st in ("pa", "oh", "ny"):
            self.assertTrue(self.gh.releases[self.tag(st)]["draft"], st)
        self.assertIn(["release", "edit", self.tag("oh"), "--draft=true"], self.gh.log)

    def test_a_comma_upload_whose_answers_were_lost_counts_as_uploaded(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.gh.fault(["upload", "catalog", "comma.json"], "HTTP 502: Bad Gateway", times=4, done=True)
        self.run_publish()
        self.assertEqual(self.gh.releases["catalog"]["assets"]["comma.json"], self.comma_bytes)
        self.assertTrue(self.report()["ok"])

    def test_a_comma_upload_that_never_lands_deletes_no_build(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.gh.fault(["upload", "catalog", "comma.json"], "HTTP 502: Bad Gateway", times=99, gap=True)
        why = self.run_publish(fails=True)
        self.assertIn("its upload failed, and the published comma.json is now absent at the last read, after a "
                      "put-back of the comma.json published before that failed (gh release upload catalog failed: "
                      "HTTP 502: Bad Gateway); no build is deleted", why)
        self.assertEqual(self.gh.releases["catalog"]["assets"]["catalog.json"], self.site_catalog())
        self.assertFalse(self.gh.releases[BUILD]["draft"])
        self.assertIn(OLDER, self.gh.releases)
        self.assertEqual(self.report()["deleted"], [])

    def spoil_the_first_upload(self, change):
        """The first upload of the build: done, but one file arrives otherwise (change(its bytes))."""
        self.published_before("pa")
        self.hand_over("pa")
        real, spoilt = self.gh.handle, []

        def handle(a):
            out = real(a)
            if a[:3] == ["release", "upload", BUILD] and not spoilt:
                spoilt.append(a)
                self.gh.releases[BUILD]["assets"]["routing.json"] = change(self.gh.releases[BUILD]["assets"]["routing.json"])
            return out
        self.gh.handle = handle
        self.run_publish()
        self.assertEqual(self.waits.count(weekly.STATE_RETRY_PAUSE_S), 1)
        self.assertEqual(len([a for a in self.gh.log if a[:3] == ["release", "create", BUILD]]), 2)
        self.assertEqual(self.gh.releases[BUILD]["assets"]["routing.json"],
                         (self.inn / "packs" / "pack-pa" / BUILD / "routing.json").read_bytes())

    def test_an_upload_read_back_at_another_size_is_made_again(self):
        self.spoil_the_first_upload(lambda b: b + b"x")

    def test_an_upload_read_back_with_another_sha256_is_made_again(self):
        self.spoil_the_first_upload(lambda b: bytes([b[0] ^ 1]) + b[1:])


# ==================================================================== cleanup-drafts
class CleanupDrafts(GitHubTest):
    def test_only_drafts_that_no_published_catalog_names(self):
        self.published_before("pa", "oh", older=True)
        comma = json.loads(self.gh.releases["catalog"]["assets"]["comma.json"])
        comma["packs"].append(clone(self.comma["packs"][0], "ny", "New York", self.V))
        self.gh.releases["catalog"]["assets"]["comma.json"] = json.dumps(comma).encode()
        self.gh.releases[self.tag("ny")] = {"draft": True, "assets": {}}             # comma.json names it
        self.gh.releases[self.tag("oh", OLD[6:])]["draft"] = True                      # catalog.json names it
        self.gh.releases[self.tag("pa")] = {"draft": True, "assets": {}}               # named by neither
        self.gh.releases[self.tag("oh")] = {"draft": False, "assets": {}}              # public
        self.gh.releases["made-up-notes"] = {"draft": True, "assets": {}}              # not a pack's
        quiet(weekly.cmd_cleanup_drafts, None)
        self.assertEqual([a[2] for a in self.gh.log if a[:2] == ["release", "delete"]], [self.tag("pa")])

    def test_nothing_is_deleted_when_the_catalogs_cannot_be_read(self):
        self.published_before("pa")
        self.gh.releases[self.tag("pa")] = {"draft": True, "assets": {}}
        for words, said in ((["download", "comma.json"], "HTTP 502: Bad Gateway"),
                            (["release", "list"], "HTTP 401: Bad credentials"),
                            (["release", "view", "catalog"], "HTTP 404: Not Found")):
            with self.subTest(said):
                self.gh.faults.clear()
                self.gh.fault(words, said, times=99)
                with self.assertRaises(SystemExit) as cm:
                    quiet(weekly.cmd_cleanup_drafts, None)
                self.assertIn("cleanup-drafts deletes nothing: the published releases could not be read", str(cm.exception))
        self.gh.faults.clear()
        del self.gh.releases["catalog"]["assets"]["catalog.json"]
        with self.assertRaises(SystemExit) as cm:
            quiet(weekly.cmd_cleanup_drafts, None)
        self.assertIn("cleanup-drafts deletes nothing: no catalog.json is published", str(cm.exception))
        self.assertFalse([a for a in self.gh.log if a[:2] == ["release", "delete"]])
        self.assertIn(self.tag("pa"), self.gh.releases)


# ==================================================================== a build the published catalog names already
class AlreadyPublished(GitHubTest):
    def published_once(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.run_publish()
        return dict(self.gh.releases["catalog"]["assets"]), dict(self.gh.releases[BUILD]["assets"])

    def test_its_release_a_draft_or_gone_is_made_anew_and_the_catalogs_stay(self):
        catalogs, files = self.published_once()
        for case in ("a draft", "gone"):
            with self.subTest(case):
                if case == "a draft":
                    self.gh.releases[BUILD]["draft"] = True
                else:
                    del self.gh.releases[BUILD]
                self.run_publish()
                self.assertEqual(self.gh.releases[BUILD], {"draft": False, "assets": files})
                self.assertEqual(self.gh.releases["catalog"]["assets"], catalogs)
                self.assertEqual(self.uploads_to_catalog(), [])
                rep = self.report()
                self.assertEqual((rep["states"]["pa"]["result"], rep["repaired"], rep["ok"]), ("repaired", [BUILD], True))

    def test_a_repaired_release_stays_public_when_a_failed_catalog_upload_sets_the_others_back(self):
        self.published_before("pa", "oh")
        self.hand_over("pa")
        self.run_publish()
        self.gh.releases[BUILD]["draft"] = True
        self.hand_over("oh")
        self.gh.fault(["upload", "catalog", "catalog.json"], "HTTP 502: Bad Gateway", times=4)
        why = self.run_publish(("pa", "oh"), fails=True)
        self.assertIn("the upload of catalog.json failed", why)
        self.assertFalse(self.gh.releases[BUILD]["draft"])                     # the published catalog names it
        self.assertTrue(self.gh.releases[self.tag("oh")]["draft"])             # set back

    def test_its_release_without_its_comma_files_holds_the_comma_side_back(self):
        catalogs, _ = self.published_once()
        del self.gh.releases[BUILD]["assets"]["roads.tar"]
        why = self.run_publish(fails=True)
        self.assertIn("the comma side of pa is not published (the published release lacks its comma files)", why)
        self.assertEqual(self.gh.releases["catalog"]["assets"], catalogs)              # the earlier entry stays
        self.assertEqual(self.writes(), [])

    def test_its_release_with_a_phone_file_wrong_is_reported_and_left_as_it_is(self):
        _, files = self.published_once()
        r = files["routing.json"]
        for case, change, said in (("missing", lambda a: a.pop("map.pmtiles"), "lacks map.pmtiles"),
                                   ("size", lambda a: a.update({"routing.json": r + b" "}),
                                    f"has routing.json at {len(r) + 1} bytes, not {len(r)}"),
                                   ("sha256", lambda a: a.update({"routing.json": bytes([r[0] ^ 1]) + r[1:]}),
                                    "has routing.json with another SHA-256")):
            with self.subTest(case):
                self.gh.releases[BUILD]["assets"] = dict(files)
                change(self.gh.releases[BUILD]["assets"])
                why = self.run_publish(fails=True)
                self.assertIn("kept their published pack: pa", why)
                self.assertEqual(self.report()["states"]["pa"]["why"], f"the published release {BUILD} {said}; the "
                                                                       f"catalog names it, so it is left as it is")
                self.assertEqual(self.writes(), [])


# ==================================================================== "nothing is published" only on evidence
class NothingPublishedNeedsEvidence(GitHubTest):
    def gather_stops(self):
        with self.assertRaises(SystemExit) as cm:
            self.gather(planned=("pa",), results=self.inn / "results", packs=self.inn / "packs")
        self.assertFalse((weekly.OUT / "gather.json").exists())
        return str(cm.exception)

    def test_no_catalog_and_no_public_pack_release_is_nothing_published(self):
        self.hand_over("pa")
        self.gh.releases[self.tag("pa", OLD[6:])] = {"draft": True, "assets": {}}       # a draft is no publish
        g = self.gather(planned=("pa",), results=self.inn / "results", packs=self.inn / "packs")
        self.assertIn("no catalog.json is published yet", g["notes"])
        self.assertEqual(list(g["candidates"]), ["pa"])

    def test_public_packs_without_a_catalog_stop_gather(self):
        self.published_before("pa")
        self.hand_over("pa")
        catalog = self.gh.releases.pop("catalog")
        self.assertIn(f"no catalog.json is published, but 1 pack release(s) are ({self.tag('pa', OLD[6:])}): nothing "
                      f"is decided. To put it back:", self.gather_stops())
        self.gh.releases["catalog"] = catalog
        del catalog["assets"]["catalog.json"]
        self.assertIn("no catalog.json is published, but 1 pack release(s) are", self.gather_stops())

    def test_a_catalog_without_comma_json_stops_gather(self):
        self.published_before("pa")
        self.hand_over("pa")
        del self.gh.releases["catalog"]["assets"]["comma.json"]
        self.assertIn("catalog.json is published but comma.json is not: nothing is decided", self.gather_stops())

    def test_a_failing_read_stops_gather(self):
        self.published_before("pa", "oh")
        self.hand_over("pa")
        for words, said in ((["release", "view", "catalog"], "HTTP 404: Not Found"),     # only "release not found"
                            (["release", "view", "catalog"], "release not found"),       # ... but the list names it
                            (["release", "list"], "HTTP 502: Bad Gateway"),
                            (["download", "catalog.json"], "HTTP 502: Bad Gateway")):
            with self.subTest(said=said, words=words):
                self.gh.faults.clear()
                self.gh.fault(words, said, times=99)
                why = self.gather_stops()
                self.assertIn("the published releases could not be read", why)
                self.assertIn("nothing is decided", why)

    def test_comma_json_is_published_with_catalog_json_also_when_its_entries_are_refused(self):
        self.hand_over("pa")
        real = weekly.comma_problem
        self.patch(weekly, "comma_problem", lambda cat, data, before, ours, fp: "made-up refusal" if ours
                   else real(cat, data, before, ours, fp))
        why = self.run_publish(fails=True)
        self.assertIn("comma.json: made-up refusal", why)
        self.assertEqual(json.loads(self.gh.releases["catalog"]["assets"]["comma.json"])["packs"], [])
        self.assertIn("catalog.json", self.gh.releases["catalog"]["assets"])

    def test_comma_json_is_published_with_catalog_json_also_without_comma_entries(self):
        self.hand_over("pa", comma_ok=False)
        why = self.run_publish(fails=True)
        self.assertIn("the comma side of pa is not published", why)
        self.assertEqual(json.loads(self.gh.releases["catalog"]["assets"]["comma.json"])["packs"], [])
        g = self.gather(planned=("pa",), results=self.inn / "results", packs=self.inn / "packs")
        self.assertEqual(g["already"], ["pa"])                                              # the next run goes on


# ==================================================================== the published catalog changed meanwhile
class CatalogChangedMeanwhile(GitHubTest):
    def publish_stops(self):
        self.gh.log.clear()
        with self.assertRaises(SystemExit) as cm:
            self.publish(inputs=str(self.inn / "inputs"), shared=str(self.inn / "shared"), store_release="inputs")
        self.assertNotIn(self.tag("pa"), self.gh.releases)                                  # its draft deleted
        self.assertFalse([a for a in self.gh.log if a[:2] == ["release", "edit"]])          # nothing switched
        self.assertEqual(self.uploads_to_catalog(), [])
        return str(cm.exception)

    def test_another_publish_between_gather_and_the_switch(self):
        self.published_before("pa", "oh")
        self.hand_over("pa")
        self.gather(planned=("pa",), results=self.inn / "results", packs=self.inn / "packs")
        other = {**json.loads(self.before_bytes["catalog.json"]), "serial": 20261109000000}
        self.gh.releases["catalog"]["assets"]["catalog.json"] = json.dumps(other).encode()
        self.assertIn("the published catalog changed since this job read it; run the job again", self.publish_stops())

    def test_a_read_that_fails_before_the_switch(self):
        self.published_before("pa")
        self.hand_over("pa")
        self.gather(planned=("pa",), results=self.inn / "results", packs=self.inn / "packs")
        self.gh.fault(["download", "comma.json"], "HTTP 502: Bad Gateway", times=99)
        self.assertIn("the published catalog changed since this job read it; run the job again (it could not be read "
                      "again", self.publish_stops())


# ==================================================================== what publish accepts
class PublishRefuses(GitHubTest):
    def test_github_after_a_folder_gather_and_the_store_release_from_a_folder(self):
        self.hand_over("pa")
        self.gather(self.tmp / "folder", planned=("pa",), results=self.inn / "results", packs=self.inn / "packs")
        self.gh.log.clear()
        with self.assertRaises(SystemExit) as cm:
            self.publish(store_release="inputs")
        self.assertIn("publish --github needs gather --github first; nothing is published", str(cm.exception))
        with self.assertRaises(SystemExit) as cm:
            self.publish(self.tmp / "folder", store_release="inputs")
        self.assertIn("give --store DIR (never the store release)", str(cm.exception))
        self.assertEqual(self.gh.log, [])
        self.assertFalse((weekly.OUT / "publish-report.json").exists())

    def test_the_before_files_on_disk_must_be_what_gather_read(self):
        self.published_before("pa")
        self.hand_over("pa")
        self.gather(planned=("pa",), results=self.inn / "results", packs=self.inn / "packs")
        (weekly.OUT / "before" / "comma.json").write_bytes(b"{}")
        self.gh.log.clear()
        with self.assertRaises(SystemExit) as cm:
            self.publish(store_release="inputs")
        self.assertIn("data/out/before/ is not what gather read: nothing is published", str(cm.exception))
        self.assertEqual(self.gh.log, [])


# ==================================================================== the store
class StoreOfInputs(GitHubTest):
    def test_a_store_that_cannot_be_read_is_not_rewritten_and_the_publish_stands(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.fill_inputs("pa")
        idx = {"format": "beamline-inputs/1", "assets": {"keep-me.tar": {"asset_bytes": 1}}}
        self.gh.releases["inputs"] = {"draft": False, "assets": {"inputs.json": json.dumps(idx).encode(), "keep-me.tar": b"x"}}
        self.gh.fault(["release", "view", "inputs"], "HTTP 502: Bad Gateway", times=99)
        why = self.run_publish(fails=True)
        self.assertIn("the store was not updated (gh release view inputs failed: HTTP 502: Bad Gateway", why)
        self.assertEqual(json.loads(self.gh.releases["inputs"]["assets"]["inputs.json"]), idx)
        self.assertFalse(self.gh.releases[BUILD]["draft"])                                   # the publish stands
        self.assertEqual(self.gh.releases["catalog"]["assets"]["catalog.json"],
                         (weekly.OUT / "site" / "catalog" / "catalog.json").read_bytes())
        self.assertEqual(self.report()["states"]["pa"]["result"], "published")
        self.gh.faults.clear()
        self.gh.fault(["release", "view", "inputs"], "HTTP 502: Bad Gateway", times=99)
        with self.assertRaises(weekly.ReleaseError):
            quiet(weekly.Store(release="inputs").names)
        self.gh.faults.clear()
        self.gh.fault(["release", "view", "inputs"], "HTTP 404: Not Found", times=99)       # not "release not found"
        with self.assertRaises(weekly.ReleaseError):
            quiet(weekly.Store(release="inputs").names)
        with self.assertRaises(weekly.ReleaseError):
            quiet(weekly.GitHubReleases().assets, "inputs")
        self.gh.faults.clear()
        del self.gh.releases["inputs"]                                                       # positively absent
        self.assertEqual(weekly.Store(release="inputs").names(), set())
        self.assertIsNone(weekly.GitHubReleases().assets("inputs"))

    def test_only_the_inputs_this_code_names_for_each_folder(self):
        self.fill_inputs("pa")
        folder = self.inn / "inputs" / "inputs-pa"
        rec = json.loads((folder / "inputs-out.json").read_text())
        good = dict(rec["assets"])
        own = {it["name"] for it in weekly.items(["pa"]) if it.get("per_state")} - set(good)
        (self.tmp / "secret.txt").write_text("made-up secret")
        os.environ["BEAMLINE_STATES"] = "pa,oh"                       # a build of both: oh's items are still not pa's
        a = argparse.Namespace(inputs=str(self.inn / "inputs"), shared_inputs=str(self.inn / "shared"))
        cases = [("../../../secret.txt", {"asset_bytes": 14}, "'../../../secret.txt' is not an input of this folder"),
                 ("addresses-oh-download.tar", {"asset_bytes": 3}, "'addresses-oh-download.tar' is not an input of this folder"),
                 ("qrank.csv.gz", {"asset_bytes": 3}, "'qrank.csv.gz' is not an input of this folder"),
                 (sorted(own)[0], "not an object", f"{sorted(own)[0]}: its record is not an object")]
        for name, r, said in cases + [("link", None, "addresses-pa-download.tar: not a file of the folder at the size its "
                                                     "record gives")]:
            with self.subTest(name):
                store = weekly.Store(folder=str(self.tmp / f"store-{len(name)}"))
                if name == "link":     # the state's own item, but a link to a file elsewhere
                    (folder / "addresses-pa-download.tar").unlink()
                    (folder / "addresses-pa-download.tar").symlink_to(self.tmp / "secret.txt")
                    assets = {"addresses-pa-download.tar": {"asset_bytes": 14}}
                else:
                    assets = {**good, name: r}
                    if isinstance(name, str) and "/" not in name:
                        (folder / name).write_bytes(b"abc")
                (folder / "inputs-out.json").write_text(json.dumps({"ok": True, "assets": assets}))
                sources, _ = weekly.inputs_of(a, ["pa"], {"format": "beamline-inputs/1", "assets": {}})
                saved, problems = weekly.put_inputs(store, sources, {"format": "beamline-inputs/1", "assets": {}})
                self.assertEqual(saved, ["qrank.csv.gz"])                       # the shared folder is still stored
                self.assertEqual(len(problems), 1)
                self.assertIn("inputs-pa refused, nothing of it is stored: " + said, problems[0])
                self.assertEqual(store.names(), {"qrank.csv.gz", "inputs.json"})

    def stored(self, sts, shared_ok=True):
        """inputs_of and put_inputs for the published states sts into a store folder: (saved, problems, store)."""
        if not shared_ok:
            p = self.inn / "shared" / "shared-inputs.json"
            p.write_text(json.dumps({**json.loads(p.read_text()), "ok": False}))
        os.environ["BEAMLINE_STATES"] = ",".join(sts)
        a = argparse.Namespace(inputs=str(self.inn / "inputs"), shared_inputs=str(self.inn / "shared"))
        idx = {"format": "beamline-inputs/1", "assets": {}}
        sources, notes = weekly.inputs_of(a, list(sts), idx)
        store = weekly.Store(folder=str(self.tmp / "store-folder"))
        saved, problems = weekly.put_inputs(store, sources, idx)
        return sorted(saved), problems + notes, store

    def test_each_state_from_its_own_folder_and_only_its_own_items(self):
        self.fill_inputs("pa", "oh")
        saved, problems, store = self.stored(("pa", "oh"))
        self.assertEqual((saved, problems), (["addresses-oh-download.tar", "addresses-pa-download.tar", "qrank.csv.gz"], []))
        for st in ("pa", "oh"):
            self.assertEqual((store.folder / f"addresses-{st}-download.tar").read_bytes(), f"{st} inputs".encode())
        folder = self.inn / "inputs" / "inputs-pa"          # pa's folder names oh's item: oh is published too
        (folder / "addresses-oh-download.tar").write_bytes(b"not oh's")
        rec = json.loads((folder / "inputs-out.json").read_text())
        rec["assets"]["addresses-oh-download.tar"] = {"asset_bytes": 8, "identity": "0" * 64}
        (folder / "inputs-out.json").write_text(json.dumps(rec))
        shutil.rmtree(store.folder)
        saved, problems, store = self.stored(("pa", "oh"))
        self.assertEqual(saved, ["addresses-oh-download.tar", "qrank.csv.gz"])
        self.assertIn("inputs-pa refused, nothing of it is stored: 'addresses-oh-download.tar' is not an input of this "
                      "folder", problems[0])
        self.assertEqual((store.folder / "addresses-oh-download.tar").read_bytes(), b"oh inputs")

    def test_a_file_of_another_size_than_its_record_is_refused(self):
        self.fill_inputs("pa")
        p = self.inn / "inputs" / "inputs-pa" / "inputs-out.json"
        rec = json.loads(p.read_text())
        rec["assets"]["addresses-pa-download.tar"]["asset_bytes"] += 1
        p.write_text(json.dumps(rec))
        saved, problems, _ = self.stored(("pa",))
        self.assertEqual(saved, ["qrank.csv.gz"])
        self.assertIn("addresses-pa-download.tar: not a file of the folder at the size its record gives", problems[0])

    def test_shared_inputs_of_a_failed_inputs_job_are_not_stored(self):
        self.fill_inputs("pa")
        saved, problems, _ = self.stored(("pa",), shared_ok=False)
        self.assertEqual(saved, ["addresses-pa-download.tar"])
        self.assertEqual(problems, ["the shared inputs are not saved: the inputs job failed"])

    def test_a_store_index_that_is_not_one_is_one_line_of_the_report(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.fill_inputs("pa")
        for text in ("[]", '{"assets": null}', '{"assets": []}', "{}", "garbage", '{"assets": {"qrank.csv.gz": 5}}'):
            with self.subTest(text):
                self.gh.releases["inputs"] = {"draft": False, "assets": {"inputs.json": text.encode()}}
                why = self.run_publish(fails=True)
                self.assertIn("the store was not updated (the store's index cannot be read as an index)", why)
                self.assertIn(self.report()["states"]["pa"]["result"], ("published", "already published"))
                self.assertEqual(self.gh.releases["inputs"]["assets"], {"inputs.json": text.encode()})
                with self.assertRaises(SystemExit):
                    quiet(weekly.Store(release="inputs").index)
        self.gh.releases["inputs"] = {"draft": False, "assets": {}}
        for error in (TypeError, AttributeError):                  # a shape no check foresaw: one line still
            with self.subTest(error.__name__):
                def put_inputs(store, sources, idx):
                    raise error("made up")
                self.patch(weekly, "put_inputs", put_inputs)
                why = self.run_publish(fails=True)
                self.assertIn(f"the store was not updated ({error.__name__}: made up)", why)

    def test_the_folder_store_links_and_copies_only_where_a_link_is_refused(self):
        src = self.tmp / "a.bin"
        src.write_bytes(b"abc")
        store = weekly.Store(folder=str(self.tmp / "store"))
        store.put("a.bin", src)
        self.assertEqual(os.stat(src).st_ino, os.stat(self.tmp / "store" / "a.bin").st_ino)
        with mock.patch.object(weekly.os, "link", side_effect=OSError(18, "Invalid cross-device link")):
            store.put("b.bin", src)
        self.assertNotEqual(os.stat(src).st_ino, os.stat(self.tmp / "store" / "b.bin").st_ino)
        self.assertEqual((self.tmp / "store" / "b.bin").read_bytes(), b"abc")


# ==================================================================== room in the token's hour
class RoomInRequests(GitHubTest):
    def test_room_before_each_states_draft_and_twice_the_switchs_calls(self):
        self.published_before("pa", "oh", "ny")
        self.hand_over("pa", "oh", "ny")
        asked = []
        self.patch(weekly, "wait_for_room", lambda need, why: asked.append((need, why)))
        self.patch(weekly, "RATE_FLOOR", 0)
        self.run_publish(("pa", "oh", "ny"))
        calls = weekly.REQUESTS_PER_CALL
        self.assertEqual(asked, [(calls * weekly.DRAFT_CALLS, f"the draft of {self.tag(st)}") for st in ("pa", "oh", "ny")]
                         + [(2 * calls * (3 + weekly.SWITCH_CALLS), "the switch")])

    def test_the_tokens_hour_is_waited_for_at_most_65_minutes_and_an_unknown_one_not_at_all(self):
        now = int(time.time())
        for reset, waited in ((now + 600, (600, 610)), (now + 3 * 3600, (3900, 3900)), (now - 60, None), (None, None),
                              ("soon", None)):
            with self.subTest(reset=reset):
                self.waits.clear()
                weekly.reset_waits()                                    # each a command of its own
                self.gh.remaining, self.gh.reset = 10, reset
                quiet(weekly.wait_for_room, 150, "the switch")
                if waited:
                    self.assertEqual(len(self.waits), 1)
                    self.assertTrue(waited[0] <= self.waits[0] <= waited[1], self.waits)
                else:
                    self.assertEqual(self.waits, [])
        self.waits.clear()
        self.gh.fault(["api", "rate_limit"], "HTTP 502: Bad Gateway", times=99)            # a read that fails
        quiet(weekly.wait_for_room, 150, "the switch")
        self.assertEqual(self.waits, [15, 60, 240])                                        # gh's own tries only
        self.assertIn("error", weekly.REQUESTS["rate_limit"][-1])
        self.assertIn("not read at", weekly.report_md({
            "mode": "github", "started_utc": "x", "uploaded": {}, "before": {}, "after": {}, "stopped": None, "states": {},
            "first_publish": {}, "repaired": [], "leftover_tags": [], "deleted": [], "inputs_saved": [], "notes": [],
            "requests": weekly.REQUESTS, "seconds": {}, "failed": []}))


# ==================================================================== gh(): retries, the create, the token's hour
class GhRetries(WeeklyTest):
    def setUp(self):
        super().setUp()
        self.gh = FakeGitHub({"t": {"draft": True, "assets": {}}})
        self.patch(weekly, "subprocess", types.SimpleNamespace(run=self.gh.run))
        self.file = self.tmp / "f.bin"
        self.file.write_bytes(b"x")

    CALLS = {"view": (["release", "view", "t", "--json", "assets"], True),
             "list": (["release", "list", "--limit", "500", "--json", "tagName,isDraft"], True),
             "download": (["release", "download", "t", "--pattern", "f.bin", "--dir", "{dir}", "--clobber"], True),
             "upload --clobber": (["release", "upload", "t", "{file}", "--clobber"], True),
             "edit --draft": (["release", "edit", "t", "--draft=false"], True),
             "delete": (["release", "delete", "t", "--yes"], True),
             "rate limit": (["api", "rate_limit"], True),
             "upload": (["release", "upload", "t", "{file}"], False),
             "create": (["release", "create", "u", "--draft", "--title", "u", "--notes-file", "{file}"], False)}
    FAILURES = {"server": ("HTTP 502: Bad Gateway", True), "network": ("dial tcp: lookup api.github.com: i/o timeout", True),
                "rate limit": ("HTTP 403: API rate limit exceeded for installation", True),
                "not found": ("HTTP 404: Not Found", False), "refused": ("HTTP 422: Validation Failed", False)}

    def test_the_failure_classes(self):
        for said, kind in (("HTTP 500", "server"), ("HTTP 503", "server"), ("gh: HTTP 504 (https://api.github.com/x)", "server"),
                           ("HTTP 5003: made up", None), ("HTTP 404: Not Found", None),
                           ("You have triggered an abuse detection mechanism", "rate limit"),
                           ("HTTP 403: API rate limit exceeded for installation", "rate limit")):
            with self.subTest(said):
                self.assertEqual(weekly.failure_class(said), kind)
        self.gh.fault(["release", "view"], "HTTP 503")
        weekly.gh("release", "view", "t", "--json", "assets")
        self.assertEqual((len(self.gh.log), self.waits), (2, [15]))

    def test_gh_repeats_only_what_is_safe_to_repeat(self):
        for call, (words, safe) in self.CALLS.items():
            for failure, (said, worth) in self.FAILURES.items():
                with self.subTest(call=call, failure=failure):
                    self.gh.releases["t"] = {"draft": True, "assets": {"f.bin": b"x"}}
                    self.gh.log.clear()
                    self.gh.faults.clear()
                    self.waits.clear()
                    args = [w.format(file=self.file, dir=self.tmp / "dl") for w in words]
                    self.gh.fault(args[:2], said)
                    if safe and worth:
                        weekly.gh(*args)
                        self.assertEqual([a for a in self.gh.log if a[:2] == args[:2]], [args, args])
                        self.assertEqual(len(self.waits), 1)
                    else:
                        with self.assertRaises(weekly.ReleaseError) as cm:
                            weekly.gh(*args)
                        self.assertIn(said, str(cm.exception))
                        self.assertEqual(self.gh.log, [args])                            # one try
                        self.assertEqual(self.waits, [])

    def test_every_network_failure_is_tried_again(self):
        for said in ("error connecting to api.github.com", "Could not resolve host: api.github.com",
                     "http2: server sent GOAWAY and closed the connection", "stream error: stream ID 5; INTERNAL_ERROR",
                     "write tcp 192.0.2.2:51234->140.82.112.6:443: write: broken pipe",
                     "connection closed before the answer", "unexpected EOF", "dial tcp: i/o timeout",
                     "Get \"https://api.github.com/repos\": context deadline exceeded"):
            with self.subTest(said):
                self.gh.log.clear()
                self.waits.clear()
                self.gh.fault(["release", "list"], said.upper() if "EOF" in said else said)
                weekly.gh("release", "list", "--limit", "500", "--json", "tagName,isDraft")
                self.assertEqual((len(self.gh.log), self.waits), (2, [15]))
                self.assertEqual(weekly.failure_class(said.lower()), "network")

    def test_four_tries_at_most_with_the_pauses(self):
        self.gh.fault(["release", "list"], "HTTP 503: Service Unavailable", times=4)
        with self.assertRaises(weekly.ReleaseError):
            weekly.gh("release", "list", "--limit", "500", "--json", "tagName,isDraft")
        self.assertEqual((len(self.gh.log), self.waits), (4, [15, 60, 240]))

    def test_a_rate_limit_waits_for_the_tokens_next_hour_when_it_is_used_up(self):
        self.gh.remaining = 0
        self.gh.fault(["release", "list"], "HTTP 403: API rate limit exceeded for installation")
        weekly.gh("release", "list", "--limit", "500", "--json", "tagName,isDraft")
        self.assertEqual([a[0] for a in self.gh.log], ["release", "api", "release"])
        self.assertGreater(self.waits[0], 500)                                             # until the reset

    def test_a_create_is_repeated_only_after_a_view_shows_the_tag_is_absent(self):
        rel = weekly.GitHubReleases()
        self.gh.fault(["release", "create", "u"], "HTTP 502: Bad Gateway")               # nothing made
        quiet(rel.create_draft, "u", "U", "notes")
        self.assertEqual([a[1] for a in self.gh.log], ["create", "view", "create"])
        self.gh.log.clear()
        self.gh.fault(["release", "create", "w"], "HTTP 502: Bad Gateway", done=True)     # made; the answer lost
        quiet(rel.create_draft, "w", "W", "notes")
        self.assertEqual([a[1] for a in self.gh.log], ["create", "view"])
        self.assertTrue(self.gh.releases["w"]["draft"])
        self.gh.log.clear()
        self.gh.fault(["release", "create", "x"], "HTTP 422: Validation Failed")          # not worth another try
        with self.assertRaises(weekly.ReleaseError):
            quiet(rel.create_draft, "x", "X", "notes")
        self.assertEqual([a[1] for a in self.gh.log], ["create"])

    def test_not_found_on_a_repeated_delete_is_success(self):
        self.gh.fault(["release", "delete", "t"], "HTTP 502: Bad Gateway", done=True)     # deleted; the answer lost
        weekly.gh("release", "delete", "t", "--yes")
        self.assertEqual(len(self.gh.log), 2)
        with self.assertRaises(weekly.ReleaseError) as cm:                                # on its first try: an error
            weekly.gh("release", "delete", "t", "--yes")
        self.assertTrue(cm.exception.not_found)

    def test_the_wait_under_150_requests_left(self):
        for remaining, waited in ((149, True), (150, False)):
            self.waits.clear()
            self.gh.remaining = remaining
            quiet(weekly.wait_for_room, weekly.RATE_FLOOR, "the drafts")
            self.assertEqual(bool(self.waits), waited, remaining)
        self.assertGreater(len(weekly.REQUESTS["rate_limit"]), 1)


# ==================================================================== gather: why a planned state keeps its pack
class GatherReasons(WeeklyTest):
    def setUp(self):
        super().setUp()
        self.site()
        self.inn = weekly.DATA / "in"
        self.results = self.inn / "results"
        shutil.copytree(weekly.OUT / "results" / "result-pa", self.results / "result-pa")
        shutil.copytree(weekly.OUT / "site" / BUILD, self.inn / "packs" / "pack-pa" / BUILD)

    def gathered(self, dest=None, **kw):
        g = self.gather(dest or self.tmp / "nothing-published", results=self.results, packs=self.inn / "packs", **kw)
        return g["kept"].get("pa"), g

    def result(self, drop=(), **changes):
        p = self.results / "result-pa" / "result.json"
        r = json.loads(p.read_text())
        r.update(changes)
        for k in drop:
            r.pop(k, None)
        p.write_text(json.dumps(r))

    def file(self, path, value):
        p = self.inn / path
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(value if isinstance(value, str) else json.dumps(value))
        return str(p)

    def test_a_candidate(self):
        why, g = self.gathered()
        self.assertIsNone(why)
        c = g["candidates"]["pa"]
        self.assertEqual((c["tag"], c["first_publish"], c["already"], c["comma"]), (BUILD, True, False, None))
        self.assertEqual([f["path"] for f in c["files"]], [f["path"] for f in weekly.release_files(c)])

    def test_not_fetched(self):
        why, _ = self.gathered(missing=self.file("missing.json", {"pa": "four machines were refused"}))
        self.assertEqual(why, "not fetched: four machines were refused")

    def test_left_out_of_the_graph_or_its_cut_failed(self):
        why, _ = self.gathered(routing_report=self.file("routing-report.json", {
            "left_out": {"pa": "its map time 2026-11-28T21:21:02Z is not the run's 2026-11-29T21:21:02Z"}}))
        self.assertEqual(why, "left out of the routing graph: its map time 2026-11-28T21:21:02Z is not the run's "
                              "2026-11-29T21:21:02Z")
        why, _ = self.gathered(routing_report=self.file("routing-report.json", {"failed_cuts": {"pa": "no pack folder"}}))
        self.assertEqual(why, "its routing cut failed: no pack folder")

    def test_failed_at_a_stage(self):
        for stage, error in (("options", "--created-utc 'x': expected YYYY-MM-DDThh:mm:ssZ"), ("routing", "made up")):
            self.result(ok=False, failed_stage=stage, error=error)
            self.assertEqual(self.gathered()[0], f"its job failed at stage {stage}: {error}")

    def test_a_check_failed(self):
        self.result(ok=False, failed_stage="checks", error="a check failed: nothing will be published", checks={"pa": {
            "ok": False, "first_publish": True, "read_pack_verify": False, "search_inputs": True,
            "search_inputs_derived": {"ok": False, "decides": False},
            "routes": {"ok": False, "why": "the state's first publish needs the generated trips"},
            "state": {"ok": False, "failed": ["bounds", "search_box"], "skipped": []},
            "not_much_smaller": {"ok": True}, "search city": {"ok": True}}})
        self.assertEqual(self.gathered()[0], "check read_pack_verify; routes (the state's first publish needs the "
                                             "generated trips); state (bounds, search_box) failed")

    def test_a_file_does_not_match(self):
        (self.inn / "packs" / "pack-pa" / BUILD / "routing.json").write_bytes(b"other")
        self.assertEqual(self.gathered()[0], f"a file does not match: {BUILD}/routing.json: its size or SHA-256 is not "
                                             "the one the catalog gives")
        shutil.rmtree(self.inn / "packs" / "pack-pa")
        self.assertIn(f"its release folder {BUILD}/ is not among the packs", self.gathered()[0])

    def test_no_result(self):
        shutil.rmtree(self.results / "result-pa")
        self.assertEqual(self.gathered()[0], "no result: its job left no result.json that can be read")
        self.file("results/result-pa/result.json", "not json")
        self.assertEqual(self.gathered()[0], "no result: its job left no result.json that can be read")

    def test_the_first_publish_checks(self):
        self.result(first_publish=False)               # its job read a catalog naming it, gather reads none
        self.assertIn("its first publish needs every check", self.gathered()[0])
        dest = self.tmp / "published"
        self.last_week(dest)                           # with a published entry, an update's checks are enough
        why, g = self.gathered(dest)
        self.assertIsNone(why)
        self.assertFalse(g["candidates"]["pa"]["first_publish"])

    def test_already(self):
        dest = self.tmp / "published"
        (dest / "catalog").mkdir(parents=True)
        (dest / "catalog" / "catalog.json").write_text(json.dumps(self.cat))
        (dest / "catalog" / "comma.json").write_bytes(self.comma_bytes)
        why, g = self.gathered(dest)
        self.assertEqual((why, g["already"]), (None, ["pa"]))
        self.cat["packs"][0]["name"] = "Made-up"
        (dest / "catalog" / "catalog.json").write_text(json.dumps(self.cat))
        self.assertEqual(self.gathered(dest)[0], f"the published catalog names {BUILD} with other files")

    def test_a_result_of_another_state_or_another_format(self):
        self.result(state="oh")
        self.assertEqual(self.gathered()[0], 'its result.json is the result of another state ("oh")')
        self.result(state="pa", format="beamline-state-result/0")
        self.assertEqual(self.gathered()[0], 'its result.json is not a state\'s result (format "beamline-state-result/0")')

    def test_ok_must_be_true(self):
        for value in ("missing", None, 1, "true"):
            with self.subTest(value):
                self.result(drop=("ok",)) if value == "missing" else self.result(ok=value)
                self.assertEqual(self.gathered()[0], "its job failed at stage ?: no error given")

    def test_the_entry_must_be_this_states_build(self):
        e = json.loads((self.results / "result-pa" / "result.json").read_text())["catalog_entry"]
        v = e["pack_version"]
        for case, changes, said in (
                ("another id", {"catalog_entry": {**e, "id": "us-oh"}}, "its result names no catalog entry of its own build"),
                ("another version", {"catalog_entry": {**e, "pack_version": v + 1}}, "its result names no catalog entry of its own build"),
                ("a version in words", {"pack_version": str(v), "catalog_entry": {**e, "pack_version": str(v)}},
                 'its result.json cannot be read as a result ("pack_version" is not a whole number)'),
                ("the entry's version in words", {"catalog_entry": {**e, "pack_version": str(v)}},
                 "its result names no catalog entry of its own build"),
                ("thirteen digits", {"pack_version": v * 10 + 1, "catalog_entry": {**e, "pack_version": v * 10 + 1}},
                 "its result names no catalog entry of its own build"),
                ("no manifest", {"catalog_entry": {**e, "manifest": None}}, "its catalog entry names no manifest")):
            with self.subTest(case):
                self.result(pack_version=v, catalog_entry=e)
                self.result(**changes)
                self.assertEqual(self.gathered()[0], said)

    def test_a_check_without_ok_is_a_failed_check(self):
        self.result(ok=False, failed_stage="checks", checks={"pa": {"first_publish": True, "made_up": {"why": "made up"}}})
        self.assertEqual(self.gathered()[0], "check made_up (made up) failed")

    def test_a_routing_report_that_is_no_object_cannot_be_read(self):
        why, g = self.gathered(routing_report=self.file("routing-report.json", [["pa", "made up"]]))
        self.assertIsNone(why)
        self.assertIn("the routing report (routing-report.json) cannot be read", g["notes"])

    def test_a_first_publish_flag_missing_or_null(self):
        for value in ("missing", None):
            with self.subTest(value):
                self.result(drop=("first_publish",)) if value == "missing" else self.result(first_publish=value)
                self.assertIn("its first publish needs every check", self.gathered()[0])

    def test_a_build_older_than_the_published_one_is_kept(self):
        dest = self.tmp / "published"
        self.last_week(dest)
        newer = 202612010000
        cat = json.loads((dest / "catalog" / "catalog.json").read_text())
        cat["packs"] = [clone(self.cat["packs"][0], "pa", "Pennsylvania", newer)]
        (dest / "catalog" / "catalog.json").write_text(json.dumps(cat))
        self.assertEqual(self.gathered(dest)[0], f"the published catalog already has a newer build ({newer})")

    def test_the_comma_side_its_result_failed_or_of_another_build_or_with_another_file(self):
        ce = json.loads((self.results / "result-pa" / "result.json").read_text())["comma_entry"]
        for case, changes, drop, said in (
                ("comma_ok false", {"comma_ok": False}, (), "its comma side failed (its result)"),
                ("comma_ok missing", {}, ("comma_ok",), "its comma side failed (its result)"),
                ("another build", {"comma_entry": {**ce, "pack_version": ce["pack_version"] - 1}}, (),
                 "its comma entry names another build")):
            with self.subTest(case):
                self.result(comma_ok=True, comma_entry=ce)
                self.result(drop=drop, **changes)
                why, g = self.gathered()
                self.assertIsNone(why)
                self.assertEqual((g["candidates"]["pa"]["comma"], g["candidates"]["pa"]["comma_entry"]), (said, None))
        self.result(comma_ok=True, comma_entry=ce)
        roads = self.inn / "packs" / "pack-pa" / BUILD / "roads.tar"
        roads.write_bytes(bytes([roads.read_bytes()[0] ^ 1]) + roads.read_bytes()[1:])
        why, g = self.gathered()
        self.assertEqual((why, g["candidates"]["pa"]["comma_entry"]), (None, None))
        self.assertEqual(g["candidates"]["pa"]["comma"], f"a comma file does not match: {BUILD}/roads.tar: its size or "
                                                         f"SHA-256 is not the one the catalog gives")

    def test_a_path_with_a_newline_is_outside_its_release(self):
        e = json.loads((self.results / "result-pa" / "result.json").read_text())["catalog_entry"]
        e["manifest"] = {**e["manifest"], "path": e["manifest"]["path"] + "\n"}
        self.result(catalog_entry=e)
        self.assertIn("is outside its release", self.gathered()[0])

    def test_a_file_nested_too_deep_is_a_reason_not_a_traceback(self):
        deep = "[" * 200000
        why, g = self.gathered(routing_report=self.file("routing-report.json", deep), missing=self.file("missing.json", deep))
        self.assertIsNone(why)
        self.assertEqual(len([n for n in g["notes"] if "cannot be read" in n]), 2)
        self.file("results/result-pa/result.json", deep)
        self.assertEqual(self.gathered()[0], "no result: its job left no result.json that can be read")

    def test_a_reason_on_several_lines_or_with_a_bar_keeps_the_report_table(self):
        self.result(ok=False, failed_stage="routing", error="one\ntwo | three")
        dest = self.tmp / "folder"
        self.gathered(dest)
        with self.assertRaises(SystemExit):
            self.publish(dest)
        rows = [line for line in (weekly.OUT / "publish-report.md").read_text().splitlines() if line.startswith("|")]
        self.assertEqual(rows[2:], ["| pa | kept  | its job failed at stage routing: one two \\| three |"])

    def test_absent_inputs_are_stated_cases(self):
        shutil.rmtree(self.inn)
        why, g = self.gathered(routing_report=str(self.inn / "routing-report" / "routing-report.json"))
        self.assertEqual(why, "no result: its job left no result.json that can be read")
        self.assertIn("there is no routing report (routing-report.json is absent)", g["notes"])
        self.assertIn("no list of the states that were not fetched was given", g["notes"])
        self.assertIn("no results were handed over (results/ is absent)", g["notes"])
        self.assertIn("no catalog.json is published yet", g["notes"])
        why, g = self.gathered(missing=self.file("missing.json", "[not an object"))
        self.assertIn("the list of the states that were not fetched (missing.json) cannot be read", g["notes"])

    def test_a_published_catalog_that_cannot_be_read_stops_gather(self):
        dest = self.tmp / "published"
        (dest / "catalog").mkdir(parents=True)
        (dest / "catalog" / "comma.json").write_bytes(self.comma_bytes)
        for name, text in (("catalog.json", "{\"packs\": "), ("catalog.json", "[" * 200000),
                           ("catalog.json", json.dumps({"packs": {}}))):
            with self.subTest(text[:12]):
                (dest / "catalog" / name).write_text(text)
                weekly.OUT.mkdir(parents=True, exist_ok=True)
                (weekly.OUT / "gather.json").write_text("{}")                     # a stale one, from an earlier run
                with self.assertRaises(SystemExit) as cm:
                    self.gathered(dest)
                self.assertIn(f"the published {name} cannot be read as a catalog: nothing is decided", str(cm.exception))
                self.assertFalse((weekly.OUT / "gather.json").exists())

    def test_planned_must_be_states_of_the_table(self):
        for bad, said in (('["pa","pa"]', '--planned: "pa" is listed twice'),
                          ('["pa","xx"]', '--planned: "xx" is not a state of the state table'),
                          ('["pa",7]', "--planned: 7 is not a state of the state table"),
                          ("pa", "--planned 'pa': not JSON"),
                          ("[" * 200000, "not JSON"),
                          ("[]", "--planned '[]': give a JSON list of states of the state table, not empty"),
                          ('{"pa": 1}', "give a JSON list of states of the state table, not empty")):
            with self.subTest(bad[:12]):
                with self.assertRaises(SystemExit) as cm:
                    quiet(weekly.cmd_gather, argparse.Namespace(results="x", packs="x", planned=bad, routing_report=None,
                                                                missing=None, github=False, local=str(self.tmp / "d")))
                self.assertIn(said, str(cm.exception))


# ==================================================================== the checks of a merged catalog
class CatalogChecks(GitHubTest):
    def test_an_own_entry_older_than_the_published_one_or_one_dropped_is_refused(self):
        old, older = (clone(self.cat["packs"][0], "pa", "Pennsylvania", int(t[6:])) for t in (OLD, OLDER))
        self.assertEqual(weekly.catalog_problem([older], {"packs": [old]}, {"us-pa"}, set()),
                         f"its entry of us-pa ({OLDER[6:]}) is older than the published one ({OLD[6:]})")
        self.assertIsNone(weekly.catalog_problem([self.cat["packs"][0]], {"packs": [old]}, {"us-pa"}, set()))
        oh = clone(self.cat["packs"][0], "oh", "Ohio", int(OLD[6:]))
        self.assertEqual(weekly.catalog_problem([old], {"packs": [old, oh]}, set(), {OLD}),
                         "it lacks us-oh, which the published catalog has")

    def test_a_catalog_the_reader_refuses_stops_the_publish(self):
        self.published_before("pa")
        self.hand_over("pa")
        self.patch(weekly.catalog_code().cf, "parse", lambda *a: (None, None, [("us-pa", "made up")]))
        why = self.run_publish(fails=True)
        self.assertIn("the new catalog.json: the reader refuses us-pa", why)
        self.assertNotIn(BUILD, self.gh.releases)                                     # its draft deleted
        self.assertEqual(self.gh.releases["catalog"]["assets"], self.before_bytes)

    def test_prune_never_deletes_a_draft(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.gh.releases[OLDER]["draft"] = True
        self.run_publish()
        self.assertTrue(self.gh.releases[OLDER]["draft"])                             # cleanup-drafts' to remove
        self.assertEqual(self.report()["deleted"], [])


# ==================================================================== the folder form of the releases
class FolderForm(WeeklyTest):
    def test_drafts_notes_create_switch_and_clobber(self):
        rel, tag = weekly.FolderReleases(self.tmp / "rel"), BUILD
        rel.create_draft(tag, "Pennsylvania", "made-up notes")
        self.assertEqual(rel.releases(), {tag: True})                                 # a draft is recognised
        self.assertEqual(rel.assets(tag), {})                                         # its notes are no asset
        self.assertEqual((self.tmp / "rel" / f".{tag}.draft" / weekly.RELEASE_NOTES).read_text(), "made-up notes")
        with self.assertRaises(weekly.ReleaseError):
            rel.create_draft(tag, "Pennsylvania", "again")                            # never over one that exists
        a, b = self.tmp / "a" / "f.bin", self.tmp / "b" / "f.bin"
        for f, data in ((a, b"abc"), (b, b"abcd")):
            f.parent.mkdir()
            f.write_bytes(data)
        rel.upload(tag, [a])
        self.assertEqual(rel.assets(tag), {"f.bin": (3, None)})
        with self.assertRaises(weekly.ReleaseError):
            rel.upload(tag, [b])                                                      # over a file: only with clobber
        rel.upload(tag, [b], clobber=True)
        self.assertEqual(rel.read(tag, "f.bin"), b"abcd")
        rel.set_draft(tag, False)
        self.assertEqual((rel.releases(), (self.tmp / "rel" / tag).is_dir()), ({tag: False}, True))
        rel.set_draft(tag, True)
        self.assertEqual(rel.releases(), {tag: True})
        with self.assertRaises(weekly.ReleaseError) as cm:
            rel.read(tag, "other.bin")
        self.assertIn("no assets match the file pattern", str(cm.exception))
        rel.delete(tag)
        self.assertEqual(rel.releases(), {})
        with self.assertRaises(weekly.ReleaseError) as cm:
            rel.delete(tag)
        self.assertTrue(cm.exception.not_found)

    def test_a_folder_publish_does_not_read_as_a_publish_to_github(self):
        self.site()
        self.publish_local(self.tmp / "folder")
        md = (weekly.OUT / "publish-report.md").read_text()
        self.assertTrue(md.startswith("## Publish into a folder: nothing was sent to GitHub ("))
        self.assertIn(f"| pa | written to the folder {BUILD} | comma: written to the folder |", md)
        head_and_table = [line for line in md.splitlines()[1:] if line.startswith(("|", "catalog.json", "comma.json"))]
        self.assertEqual(len(head_and_table), 5)
        self.assertTrue(all(line.endswith("(written).") for line in head_and_table[:2]))
        for word in ("publish", "upload"):
            self.assertNotIn(word, "\n".join(head_and_table).lower())


    def test_a_folder_publish_with_a_failed_comma_side_says_written(self):
        self.site(comma_ok=False)
        with self.assertRaises(SystemExit) as cm:
            self.publish_local(self.tmp / "folder")
        self.assertIn("the comma side of pa is not written (its comma side failed (its result))", str(cm.exception))
        md = (weekly.OUT / "publish-report.md").read_text()
        self.assertIn("**Ends as failed**: the comma side of pa is not written (", md)
        self.assertNotIn("is not published", md)
        self.assertRegex(md, r"\nCommands: [0-9]+\.\n")
        self.assertNotIn("Requests:", md)


# ==================================================================== a state's result: what it may claim
class ResultGates(WeeklyTest):
    def result(self):
        return json.loads((weekly.OUT / "results" / "result-pa" / "result.json").read_text())

    def test_ok_needs_the_checks_passed(self):
        run = self.site()
        self.assertIs(self.result()["ok"], True)
        run["checks_passed"] = False
        weekly.write_result(run, None, None, False)
        self.assertIs(self.result()["ok"], False)

    def test_a_comma_side_that_failed_names_no_comma_entry(self):
        self.site(comma_ok=False)                  # comma.json and its files are there; only "ok" says no
        self.assertEqual((self.result()["comma_ok"], self.result()["comma_entry"]), (False, None))


# ==================================================================== the dry publish's tools
class CompareCatalog(WeeklyTest):
    def setUp(self):
        super().setUp()
        self.site()

    def compare(self, old, new) -> tuple[int, str, str]:
        files = []
        for i, c in enumerate((old, new)):
            p = self.tmp / f"cat-{i}.json"
            p.write_text(c if isinstance(c, str) else json.dumps(c))
            files.append(str(p))
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            try:
                weekly.cmd_compare_catalog(argparse.Namespace(old=files[0], new=files[1]))
                code = 0
            except SystemExit as e:
                code = e.code
        return code, out.getvalue(), err.getvalue()

    def next_week(self, cat):
        c = json.loads(json.dumps(cat).replace(BUILD, "us-pa-202611281900"))
        c.update(serial=20261128190000, generated_utc="2026-11-28T19:00:00Z")
        for e in c["packs"]:
            e.update(pack_version=202611281900, osm_snapshot="2026-11-27")
            for q in [e.get("manifest")] + [p for p in e["parts"]] + [p["transfer"] for p in e["parts"]]:
                if q:
                    q.update(bytes=q["bytes"] + 7, sha256="1" * 64)
            for p in e["parts"]:
                if "mapd" in p:
                    p["mapd"]["source_date"] = "2026-11-27"
        return c

    def test_a_value_of_another_kind_is_a_difference(self):
        def entry(c):
            return c["packs"][0]
        for case, change in (("false to 0", lambda c: entry(c)["parts"][0].update(optional=0)),
                             ("3 to 3.0", lambda c: entry(c).update(manifest_version=3.0)),
                             ("42.0 to 42", lambda c: entry(c)["bounds"].__setitem__(1, 42)),
                             ("1 to true", lambda c: entry(c)["parts"][0].update(optional=True))):
            with self.subTest(case):
                old, new = json.loads(json.dumps(self.cat)), self.next_week(self.cat)
                if case == "1 to true":
                    old["packs"][0]["parts"][0]["optional"] = 1
                change(new)
                code, out, _ = self.compare(old, new)
                self.assertEqual(code, 1, out)
        self.assertEqual(weekly.shape_differences({"a": [1, False]}, {"a": [1.0, 0]}),
                         [".a[0]: 1 in OLD, 1.0 in NEW", ".a[1]: false in OLD, 0 in NEW"])

    def test_same_shape_with_other_versions_sizes_hashes_and_day(self):
        for cat in (self.cat, self.comma):
            code, out, err = self.compare(cat, self.next_week(cat))
            self.assertEqual((code, err), (0, ""))
            self.assertEqual(len(out.splitlines()), 1)
            self.assertIn("same shape", out)

    def test_a_moved_bound(self):
        c = self.next_week(self.cat)
        c["packs"][0]["bounds"][0] -= 0.000001
        code, out, _ = self.compare(self.cat, c)
        self.assertEqual(code, 1)
        self.assertEqual(out, f".packs[us-pa].bounds[0]: {self.cat['packs'][0]['bounds'][0]} in OLD, "
                              f"{c['packs'][0]['bounds'][0]} in NEW\n")

    def test_a_missing_part(self):
        c = self.next_week(self.cat)
        gone = c["packs"][0]["parts"].pop()
        code, out, _ = self.compare(self.cat, c)
        self.assertEqual((code, out), (1, f".packs[us-pa].parts: {gone['name']} only in OLD\n"))

    def test_another_order(self):
        c = self.next_week(self.cat)
        parts = c["packs"][0]["parts"]
        parts[0], parts[1] = parts[1], parts[0]
        code, out, _ = self.compare(self.cat, c)
        self.assertEqual(code, 1)
        self.assertEqual(out.splitlines(), [f".packs[us-pa].parts: another order ({parts[1]['name']}, {parts[0]['name']}, "
                                            f"{', '.join(p['name'] for p in parts[2:])} in OLD, "
                                            f"{', '.join(p['name'] for p in parts)} in NEW)"])

    def test_a_new_state_and_the_order_of_states(self):
        c = self.next_week(self.cat)
        c["packs"].insert(0, clone(c["packs"][0], "oh", "Ohio", 202611281900))
        code, out, _ = self.compare(self.cat, c)
        self.assertEqual((code, out), (1, ".packs: us-oh only in NEW\n"))
        old = json.loads(json.dumps(c))
        old["packs"].reverse()
        code, out, _ = self.compare(old, c)
        self.assertEqual((code, out), (1, ".packs: another order (us-pa, us-oh in OLD, us-oh, us-pa in NEW)\n"))

    def test_a_key_only_in_old_or_only_in_new(self):
        c = self.next_week(self.cat)
        c["packs"][0]["parts"][1]["made_up"] = 1
        del c["packs"][0]["credit"]
        code, out, _ = self.compare(self.cat, c)
        self.assertEqual(code, 1)
        self.assertEqual(sorted(out.splitlines()), [".packs[us-pa].credit: only in OLD",
                                                    f".packs[us-pa].parts[{c['packs'][0]['parts'][1]['name']}].made_up: "
                                                    f"only in NEW"])

    def test_a_difference_in_the_second_entry_and_the_second_part(self):
        old = json.loads(json.dumps(self.cat))
        old["packs"].append(clone(old["packs"][0], "oh", "Ohio", self.cat["packs"][0]["pack_version"]))
        new = self.next_week(old)
        new["packs"][1]["parts"][1]["optional"] = not new["packs"][1]["parts"][1]["optional"]
        name = new["packs"][1]["parts"][1]["name"]
        code, out, _ = self.compare(old, new)
        self.assertEqual((code, out.splitlines()), (1, [f".packs[us-oh].parts[{name}].optional: "
                                                        f"{json.dumps(old['packs'][1]['parts'][1]['optional'])} in OLD, "
                                                        f"{json.dumps(new['packs'][1]['parts'][1]['optional'])} in NEW"]))

    def test_a_weekly_value_of_another_kind_and_the_pinned_engines(self):
        for path, value in ((("packs", 0, "parts", 0, "bytes"), "12"), (("packs", 0, "parts", 0, "sha256"), "x" * 64),
                            (("packs", 0, "pack_version"), "202611281900"), (("packs", 0, "osm_snapshot"), "27 November"),
                            (("generated_utc",), 1764356400), (("serial",), "20261128190000")):
            with self.subTest(path):
                c = self.next_week(self.comma)
                node = c
                for k in path[:-1]:
                    node = node[k]
                node[path[-1]] = value
                code, out, _ = self.compare(self.comma, c)
                self.assertEqual(code, 1)
                self.assertIn(json.dumps(value), out)
        c = self.next_week(self.comma)
        c["engines"][0].update(bytes=c["engines"][0]["bytes"] + 1, sha256="f" * 64)        # pinned: compared as they are
        code, out, _ = self.compare(self.comma, c)
        self.assertEqual((code, sorted(line.split(":")[0] for line in out.splitlines())),
                         (1, [".engines[0].bytes", ".engines[0].sha256"]))

    def with_ohio(self, road_build):
        """This week's catalog.json with Ohio beside Pennsylvania, both naming the road build given (None: no key)."""
        c = json.loads(json.dumps(self.cat))
        c["packs"].append(clone(c["packs"][0], "oh", "Ohio", c["packs"][0]["pack_version"]))
        for e in c["packs"]:
            e.pop("graph_build", None)
            if road_build is not None:
                e["graph_build"] = road_build
        return c

    def test_another_weeks_road_build_is_the_same_shape(self):
        code, out, err = self.compare(self.with_ohio("261120-oh-pa-v3.9.1-b1"),
                                      self.next_week(self.with_ohio("261127-oh-pa-v3.9.1-b2")))
        self.assertEqual((code, err, len(out.splitlines())), (0, "", 1), out)
        self.assertIn("same shape", out)

    def test_a_road_build_only_in_new_is_one_line_per_pack(self):
        code, out, _ = self.compare(self.with_ohio(None), self.next_week(self.with_ohio("261127-oh-pa-v3.9.1-b2")))
        self.assertEqual((code, sorted(out.splitlines())), (1, [".packs[us-oh].graph_build: only in NEW",
                                                                ".packs[us-pa].graph_build: only in NEW"]))

    def test_a_road_build_of_another_kind_is_a_difference(self):
        for value in (261127, "", "   ", None):
            with self.subTest(value):
                new = self.next_week(self.with_ohio("261120-oh-pa-v3.9.1-b1"))
                new["packs"][0]["graph_build"] = value
                code, out, _ = self.compare(self.with_ohio("261120-oh-pa-v3.9.1-b1"), new)
                self.assertEqual((code, [line.split(":")[0] for line in out.splitlines()]), (1, [".packs[us-pa].graph_build"]))
                self.assertIn(f"{json.dumps(value)} in NEW", out)

    def test_a_serial_below_olds(self):
        c = self.next_week(self.cat)
        c["serial"] = self.cat["serial"] - 1
        code, out, _ = self.compare(self.cat, c)
        self.assertEqual((code, out), (1, f".serial: {c['serial']} in NEW is below {self.cat['serial']} in OLD\n"))

    def test_a_file_that_cannot_be_read(self):
        for text in ("{not json", "[" * 200000):
            code, out, err = self.compare(self.cat, text)
            self.assertEqual((code, out), (2, ""))
            self.assertEqual(len(err.splitlines()), 1)
            self.assertIn("cannot be read", err)


class SeedLocal(WeeklyTest):
    def seed(self, folder, before):
        return quiet(weekly.cmd_seed_local, argparse.Namespace(folder=str(folder), before=str(before)))

    def test_the_catalogs_and_an_empty_folder_per_build(self):
        self.site()
        before = weekly.OUT / "before"
        before.mkdir()
        shutil.copyfile(weekly.OUT / "site" / "catalog" / "catalog.json", before / "catalog.json")
        (before / "comma.json").write_bytes(old_comma_json(OLDER))
        dry = weekly.DATA / "out" / "dry"
        self.seed(dry, before)
        self.assertEqual(sorted(p.name for p in dry.iterdir()), sorted(["catalog", BUILD, OLDER]))
        self.assertEqual(sorted(p.name for p in (dry / "catalog").iterdir()), ["catalog.json", "comma.json"])
        self.assertEqual((dry / "catalog" / "comma.json").read_bytes(), old_comma_json(OLDER))
        self.assertEqual(list((dry / BUILD).iterdir()), [])

    def test_no_before_file_gives_an_empty_catalog_folder(self):
        dry = weekly.DATA / "out" / "dry"
        self.seed(dry, weekly.OUT / "before")
        self.assertEqual([p.name for p in dry.iterdir()], ["catalog"])
        self.assertEqual(list((dry / "catalog").iterdir()), [])

    def test_a_folder_outside_data_or_not_empty_is_refused(self):
        (weekly.DATA / "full").mkdir(parents=True)
        (weekly.DATA / "full" / "x").write_text("x")
        for bad, words in ((self.tmp / "elsewhere", "give a folder of its own inside data/"),
                           (weekly.DATA, "give a folder of its own inside data/"),
                           (weekly.DATA / "before", "give a folder of its own inside data/"),
                           (weekly.DATA / "full", "give an empty or absent folder")):
            with self.assertRaises(SystemExit) as cm:
                self.seed(bad, weekly.DATA / "before")
            self.assertIn(words, str(cm.exception))
        self.assertEqual([p.name for p in (weekly.DATA / "full").iterdir()], ["x"])


# ==================================================================== Pennsylvania alone: the proof
class PennsylvaniaAlone(GitHubTest):
    """The scheduled Pennsylvania week comes out the same through gather and the phased publish."""

    # gh's commands when the publish before gather (main's build/weekly.py) published Pennsylvania alone
    MAIN = [
        ["release", "list", "--limit", "500", "--json", "tagName,isDraft"],
        ["release", "create", BUILD, "--draft", "--title", f"Pennsylvania {BUILD[6:]}", "--notes-file",
         f"notes-{BUILD}.md", "--target", "main"],
        ["release", "upload", BUILD, "manifest.json", "routing.json", "search.sqlite.gz", "addresses.sqlite.gz",
         "routing.tar.gz", "map.pmtiles", "search-code.tar.gz", "roads.tar", "mapd.tar"],
        ["release", "view", BUILD, "--json", "assets"],
        ["release", "edit", BUILD, "--draft=false"],
        ["release", "view", "catalog"],
        ["release", "upload", "catalog", "catalog.json", "--clobber"],
        ["release", "upload", "catalog", "comma.json", "--clobber"],
        ["release", "list", "--limit", "500", "--json", "tagName,isDraft"],
        ["release", "delete", OLDER, "--yes", "--cleanup-tag"],
        ["release", "view", "inputs", "--json", "assets"],
        ["release", "view", "inputs", "--json", "assets"],
    ]

    def short(self, args):
        return [Path(a).name if "/" in a and Path(a).is_absolute() else a for a in args]

    def test_byte_equal_with_no_earlier_catalog(self):
        dest = self.tmp / "published"
        self.publish_local(dest)
        for name in ("catalog.json", "comma.json"):
            self.assertEqual((dest / "catalog" / name).read_bytes(), (weekly.OUT / "site" / "catalog" / name).read_bytes())
            self.assertEqual((weekly.OUT / "after" / name).read_bytes(), (weekly.OUT / "site" / "catalog" / name).read_bytes())

    def test_byte_equal_with_an_earlier_catalog_holding_an_older_pennsylvania(self):
        dest = self.tmp / "published"
        self.last_week(dest)
        self.publish_local(dest)
        for name in ("catalog.json", "comma.json"):
            self.assertEqual((dest / "catalog" / name).read_bytes(), (weekly.OUT / "site" / "catalog" / name).read_bytes())

    def test_the_gh_commands_are_mains_but_for_the_named_differences(self):
        """MAIN was recorded, not written: the publish before gather (main's build/weekly.py, from
        `git show main:packs-repo/build/weekly.py`) was loaded in place of weekly in this module and run as
        this test runs: self.site(), published_before("pa", older=True), then its own
        cmd_publish(Namespace(github=True, local=None, store=None, store_release="inputs")) against this
        FakeGitHub, the commands printed as [self.short(a) for a in self.gh.log] with the build and the older
        build written as BUILD and OLDER. Its catalog.json and comma.json were also compared with this
        path's, byte for byte, with no earlier catalog and with last_week's (equal both times)."""
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.gather(planned=("pa",), results=self.inn / "results", packs=self.inn / "packs")
        gathered = [self.short(a) for a in self.gh.log]
        self.gh.log.clear()
        self.publish(inputs=str(self.inn / "inputs"), shared=str(self.inn / "shared"), store_release="inputs")
        published = [self.short(a) for a in self.gh.log]
        tmp = "store-tmp"
        reads = [["release", "list", "--limit", "1000", "--json", "tagName,isDraft"],
                 ["release", "view", "catalog", "--json", "assets"],
                 ["release", "download", "catalog", "--pattern", "catalog.json", "--dir", tmp, "--clobber"],
                 ["release", "download", "catalog", "--pattern", "comma.json", "--dir", tmp, "--clobber"]]
        # 1. gather reads the releases and the published catalogs (main's run read catalog.json in its own job)
        self.assertEqual(gathered, reads)
        # 2. the release list's limit is 1000 (a list as long as its limit may be cut short: nothing is decided)
        expected = [["1000" if a[:2] == ["release", "list"] and x == "500" else x for x in a] for a in self.MAIN]
        # 3. the token's rate limit is read before the state's draft and before the switch
        expected.insert(1, ["api", "rate_limit"])
        switch = expected.index(["release", "edit", BUILD, "--draft=false"])
        # 4. before the switch the releases and both published catalogs are read again (they must be what
        #    gather read), and that list shows the catalog release: main's view of it is gone
        expected[switch:switch] = [["api", "rate_limit"]] + reads
        expected.remove(["release", "view", "catalog"])
        # 5. the extracts are no longer kept in the store: main's second look at the store's assets is gone
        expected.remove(["release", "view", "inputs", "--json", "assets"])
        self.assertEqual(published, expected)


# ==================================================================== the release list, cut at its limit
class ReleaseListLimit(GitHubTest):
    """gh lists the releases newest first and cuts the list at --limit: a list as long as its limit may have
    lost the catalog release (newer drafts push it off), so nothing is decided on it."""

    def drafts(self, n, first=200000000000):
        for i in range(n):
            self.gh.releases[f"us-zz-{first + i}"] = {"draft": True, "assets": {}}

    SAID = "rows, the limit of this command: it may be cut short; nothing is decided"

    def test_a_list_as_long_as_its_limit_decides_nothing(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.drafts(weekly.RELEASE_LIST_LIMIT)
        listed = json.loads(self.gh.handle(["release", "list", "--limit", str(weekly.RELEASE_LIST_LIMIT)])[0])
        self.assertNotIn("catalog", [r["tagName"] for r in listed])             # fallen off the list
        with self.assertRaises(SystemExit) as cm:
            self.gather(planned=("pa",), results=self.inn / "results", packs=self.inn / "packs")
        self.assertIn(f"the release list has {weekly.RELEASE_LIST_LIMIT} {self.SAID}", str(cm.exception))
        with self.assertRaises(SystemExit) as cm:
            quiet(weekly.cmd_cleanup_drafts, argparse.Namespace())
        self.assertIn("cleanup-drafts deletes nothing", str(cm.exception))
        self.assertEqual(self.writes(), [])

    def test_one_row_fewer_is_read_and_a_list_as_long_as_its_limit_stops_the_publish(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.drafts(weekly.RELEASE_LIST_LIMIT - 1 - len(self.gh.releases))
        g = self.gather(planned=("pa",), results=self.inn / "results", packs=self.inn / "packs")
        self.assertIn("pa", g["candidates"])
        self.drafts(1, first=300000000000)
        self.gh.log.clear()
        with self.assertRaises(SystemExit) as cm:
            self.publish(store_release="inputs")
        self.assertIn(f"the releases could not be read (the release list has {weekly.RELEASE_LIST_LIMIT} {self.SAID}",
                      str(cm.exception))
        self.assertEqual(self.report()["states"]["pa"]["result"], "kept")
        self.assertEqual(self.writes(), [])

    def test_a_list_as_long_as_its_limit_after_the_switch_stops_only_the_pruning(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        real = self.gh.handle

        def handle(a):
            if a[:2] == ["release", "list"] and self.uploads_to_catalog():
                return json.dumps([{"tagName": f"us-zz-{200000000000 + i}", "isDraft": True}
                                   for i in range(weekly.RELEASE_LIST_LIMIT)]), "", 0
            return real(a)
        self.gh.handle = handle
        why = self.run_publish(fails=True)
        self.assertIn(f"pruning stopped (the release list has {weekly.RELEASE_LIST_LIMIT} {self.SAID}", why)
        self.assertFalse(self.gh.releases[BUILD]["draft"])
        self.assertIn(OLDER, self.gh.releases)                                     # nothing pruned


# ==================================================================== the waits of one command
class WaitBudget(GitHubTest):
    """The pauses after failures of one command come out of WAIT_BUDGET_S (the switch gets its own), and the
    token's next hour is waited for twice at most: an outage ends the job by itself, red, with its report."""

    OUTAGE = "error connecting to api.github.com: dial tcp: i/o timeout"

    def mark_the_switch(self):
        real = weekly.reset_waits

        def reset(budget_only=False):
            if budget_only:
                self.waits.append("switch")
            real(budget_only)
        self.patch(weekly, "reset_waits", reset)

    def test_an_outage_from_the_first_create_ends_51_states_within_the_budget(self):
        table = weekly.state_table()
        sts = sorted(table)[:51]
        self.NAMES = {st: table[st]["name"] for st in sts}
        self.hand_over(*sts)
        self.gather(planned=sts, results=self.inn / "results", packs=self.inn / "packs")
        self.mark_the_switch()
        real = self.gh.handle

        def handle(a):          # from the first create on, every command fails
            return ("", self.OUTAGE, 1) if any(x[:2] == ["release", "create"] for x in self.gh.log) else real(a)
        self.gh.handle = handle
        with self.assertRaises(SystemExit):
            self.publish(store_release="inputs")
        before_switch = self.waits[:self.waits.index("switch")]
        self.assertLessEqual(sum(before_switch), weekly.WAIT_BUDGET_S)
        self.assertGreater(sum(before_switch), weekly.WAIT_BUDGET_S - 300)         # it was used, not skipped
        r = self.report()
        self.assertEqual({s["result"] for s in r["states"].values()}, {"kept"})
        self.assertIn("the waits of this run are used up", r["states"][sts[-1]]["why"])
        self.assertEqual((r["waits"]["budget_used_up"], r["waits"]["token_hours"]), (True, 0))
        self.assertEqual(r["waits"]["after_failures_s"], sum(w for w in self.waits if w != "switch"))
        self.assertIn("The waits after failures were used up", (weekly.OUT / "publish-report.md").read_text())

    def test_the_switch_has_a_budget_of_its_own(self):
        self.patch(weekly, "WAIT_BUDGET_S", 400)
        self.hand_over("oh", "pa")
        self.gather(planned=("oh", "pa"), results=self.inn / "results", packs=self.inn / "packs")
        self.mark_the_switch()
        self.gh.fault(["release", "create", self.tag("oh")], self.OUTAGE, times=99)    # uses the budget up
        self.gh.fault(["upload", "catalog", "catalog.json"], "HTTP 502: Bad Gateway")  # once: gh tries again
        with self.assertRaises(SystemExit):
            self.publish(store_release="inputs")
        r = self.report()
        self.assertIn("the waits of this run are used up", r["states"]["oh"]["why"])
        self.assertEqual(r["states"]["pa"]["result"], "published")
        self.assertLessEqual(sum(self.waits[:self.waits.index("switch")]), 400)
        self.assertEqual(self.waits[self.waits.index("switch") + 1:], [15])
        self.assertTrue(r["waits"]["budget_used_up"])

    def test_a_round_of_a_failed_catalog_upload_that_does_not_fit_is_skipped(self):
        self.patch(weekly, "WAIT_BUDGET_S", 400)
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.gather(planned=("pa",), results=self.inn / "results", packs=self.inn / "packs")
        self.mark_the_switch()
        self.gh.fault(["upload", "catalog", "merge/catalog/catalog.json"], "HTTP 403: Resource not accessible by "
                      "integration", times=99, gap=True)                                # gh does not try again
        with self.assertRaises(SystemExit):
            self.publish(store_release="inputs")
        self.assertEqual(self.waits[self.waits.index("switch") + 1:], [60, 300])         # 600 s more does not fit
        self.assertTrue(self.report()["waits"]["budget_used_up"])
        self.assertTrue(self.gh.releases[BUILD]["draft"])                                # the last read-back decided

    def flaky_edits(self):
        """Every release edit fails twice (before it took effect), then works: 75 s of pauses each."""
        real, tries = self.gh.handle, {}

        def handle(a):
            if a[:2] == ["release", "edit"]:
                tries[tuple(a)] = tries.get(tuple(a), 0) + 1
                if tries[tuple(a)] <= 2:
                    return "", "HTTP 502: Bad Gateway", 1
            return real(a)
        self.gh.handle = handle

    def test_a_switch_that_used_up_its_waits_still_sets_back_what_it_made_public(self):
        self.patch(weekly, "WAIT_BUDGET_S", 200)                  # two edits of 75 s fit, a third does not
        sts = ("pa", "oh", "ny")
        self.hand_over(*sts)
        self.gather(planned=sts, results=self.inn / "results", packs=self.inn / "packs")
        self.mark_the_switch()
        self.flaky_edits()
        with self.assertRaises(SystemExit):
            self.publish(store_release="inputs")
        r = self.report()
        self.assertIn("the switch failed (gh release edit", r["stopped"])
        self.assertEqual(r["set_back"], {"count": 3, "left_public": []})
        self.assertEqual({st: self.gh.releases[self.tag(st)]["draft"] for st in sts}, dict.fromkeys(sts, True))
        self.assertEqual(self.waits[self.waits.index("switch") + 1:], [15, 60, 15, 60, 15] + [15, 60] * 3)
        self.assertIn("Set back to drafts: 3. Left public, named by no catalog: 0.\n",
                      (weekly.OUT / "publish-report.md").read_text())

    def test_a_set_back_that_keeps_failing_ends_within_its_own_budget(self):
        self.published_before("pa", older=True)
        sts = ("pa", "oh", "ny")
        self.hand_over(*sts)
        self.gather(planned=sts, results=self.inn / "results", packs=self.inn / "packs")
        self.mark_the_switch()
        self.gh.fault(["upload", "catalog", "merge/catalog/catalog.json"], "HTTP 403: Resource not accessible by "
                      "integration", times=99)                             # never lands: the switch is undone
        self.gh.fault(["release", "edit", "--draft=true"], "HTTP 502: Bad Gateway", times=999)
        with self.assertRaises(SystemExit):
            self.publish(store_release="inputs")
        after = self.waits[self.waits.index("switch") + 1:]
        self.assertEqual(after, [15, 60, 240, 15, 60, 240, 15, 60])         # 240 s more does not fit in 15 minutes
        self.assertLessEqual(sum(after), weekly.SET_BACK_BUDGET_S)
        r = self.report()
        tags = [self.tag(st) for st in sts]
        self.assertEqual((r["set_back"]["count"], sorted(r["set_back"]["left_public"])), (0, sorted(tags)))
        md = (weekly.OUT / "publish-report.md").read_text()
        self.assertIn("Set back to drafts: 0. Left public, named by no catalog: 3 (", md)
        self.assertIn("; the next run handles them).", md)
        self.assertIn(", 15 to set releases back): what failed after that was not tried again.", md)

    def test_a_set_back_may_wait_once_more_for_the_tokens_hour(self):
        tags = [self.tag("pa"), self.tag("oh")]
        for t in tags:
            self.gh.releases[t] = {"draft": False, "assets": {}}
            self.gh.fault(["release", "edit", t], "HTTP 403: API rate limit exceeded for installation")
        self.gh.remaining = 0
        weekly.WAITS.update(token_hours=weekly.TOKEN_HOURS_MAX, left_s=0)     # the switch used up its waits
        rep = {"leftover_tags": []}
        quiet(weekly.set_back, weekly.GitHubReleases(), tags, rep)
        self.assertEqual(rep["set_back"], {"count": 1, "left_public": [tags[1]]})  # one more hour, not two
        self.assertEqual(len(self.waits), 1)
        self.assertGreater(self.waits[0], 500)
        self.assertEqual((self.gh.releases[tags[0]]["draft"], self.gh.releases[tags[1]]["draft"]), (True, False))

    def test_a_third_wait_for_the_tokens_hour_is_not_made(self):
        self.hand_over("pa", "oh", "ny")
        self.gather(planned=("pa", "oh", "ny"), results=self.inn / "results", packs=self.inn / "packs")
        self.gh.remaining = 0                       # a room asked before each draft and the switch: four hours
        self.publish(store_release="inputs")
        r = self.report()
        self.assertEqual((r["ok"], r["waits"]["token_hours"], r["waits"]["budget_used_up"]), (True, 2, False))
        self.assertEqual(len([w for w in self.waits if w > 300]), 2)
        weekly.WAITS["token_hours"] = weekly.TOKEN_HOURS_MAX        # gh's own wait for the hour is counted too
        self.waits.clear()
        self.gh.fault(["release", "view"], "HTTP 403: API rate limit exceeded for installation")
        with self.assertRaises(weekly.ReleaseError):
            quiet(weekly.gh, "release", "view", "catalog", "--json", "assets")
        self.assertEqual(self.waits, [])                            # the refused call fails as it is


# ==================================================================== a failed catalog upload, read back
class PutBack(GitHubTest):
    """A failed upload of catalog.json or comma.json is read back in every round; when at the end the file is
    absent while one was published before, that one is put back (once, never over other bytes)."""

    def after_an_upload(self):
        return any(a[:3] == ["release", "upload", "catalog"] for a in self.gh.log)

    def put_backs(self):
        return [a for a in self.gh.log if a[:3] == ["release", "upload", "catalog"] and "put-back" in " ".join(a)]

    def test_the_file_before_found_in_a_later_round_is_unchanged(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.gh.fault(["upload", "catalog", "catalog.json"], "HTTP 403: Resource not accessible by integration", times=99)
        real, failed = self.gh.handle, []

        def handle(a):          # the first read-back fails on every try of gh's, the later ones work
            if a[:3] == ["release", "view", "catalog"] and self.after_an_upload() and len(failed) < 4:
                failed.append(a)
                return "", "HTTP 502: Bad Gateway", 1
            return real(a)
        self.gh.handle = handle
        why = self.run_publish(fails=True)
        self.assertIn("the upload of catalog.json failed", why)
        self.assertEqual(len(failed), 4)
        self.assertTrue(self.gh.releases[BUILD]["draft"])                          # set back
        self.assertEqual(self.gh.releases["catalog"]["assets"], self.before_bytes)
        self.assertEqual(self.put_backs(), [])

    def test_an_upload_that_never_lands_gets_the_file_before_back_and_the_next_run_works(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.gh.fault(["upload", "catalog", "merge/catalog/catalog.json"], "HTTP 502: Bad Gateway", times=99, gap=True)
        why = self.run_publish(fails=True)
        self.assertIn("the catalog.json published before was put back): no catalog names a new build", why)
        self.assertEqual(len(self.put_backs()), 1)                                    # it worked at once
        self.assertEqual(self.gh.releases["catalog"]["assets"], self.before_bytes)
        self.assertTrue(self.gh.releases[BUILD]["draft"])
        self.assertIn(OLDER, self.gh.releases)
        self.gh.faults.clear()
        self.run_publish()
        self.assertTrue(self.report()["ok"])
        self.assertFalse(self.gh.releases[BUILD]["draft"])

    def test_a_put_back_that_fails_too_leaves_it_unknown(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.gh.fault(["upload", "catalog", "catalog.json"], "HTTP 502: Bad Gateway", times=99, gap=True)
        why = self.run_publish(fails=True)
        self.assertEqual(len({tuple(a) for a in self.put_backs()}), 1)                 # one put-back, gh's tries
        self.assertIn("the published catalog.json is now absent at the last read, after a put-back of the "
                      "catalog.json published before that failed (", why)
        self.assertFalse(self.gh.releases[BUILD]["draft"])
        self.gh.faults.clear()
        with self.assertRaises(SystemExit) as cm:
            self.gather(planned=("pa",), results=self.inn / "results", packs=self.inn / "packs")
        self.assertIn("If no catalog was ever published in this repository, delete those releases, then run the "
                      "job again", str(cm.exception))

    def test_the_file_before_is_never_put_back_over_other_bytes(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.gh.fault(["upload", "catalog", "merge/catalog/catalog.json"], "HTTP 502: Bad Gateway", times=99, gap=True)
        real = self.gh.handle

        def handle(a):          # another catalog.json appears meanwhile
            if a[:3] == ["release", "view", "catalog"] and self.after_an_upload():
                self.gh.releases["catalog"]["assets"]["catalog.json"] = b'{"packs": []}\n'
            return real(a)
        self.gh.handle = handle
        why = self.run_publish(fails=True)
        self.assertIn("the published catalog.json is now other bytes (14 bytes)", why)
        self.assertEqual(self.put_backs(), [])

    def test_comma_json_put_back_and_the_pruning_goes_on(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.gh.fault(["upload", "catalog", "merge/catalog/comma.json"], "HTTP 502: Bad Gateway", times=99, gap=True)
        why = self.run_publish(fails=True)
        self.assertIn("comma.json: its upload failed (", why)
        self.assertIn("the comma.json published before was put back", why)
        self.assertEqual(self.gh.releases["catalog"]["assets"]["comma.json"], self.before_bytes["comma.json"])
        self.assertFalse(self.gh.releases[BUILD]["draft"])
        self.assertNotIn(OLDER, self.gh.releases)                                  # comma.json is known: pruned

    def test_the_new_file_found_after_the_put_back_was_uploaded(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.gh.fault(["upload", "catalog", "merge/catalog/catalog.json"], "HTTP 502: Bad Gateway", times=99, done=True)
        self.gh.fault(["upload", "catalog", "put-back/catalog.json"], "HTTP 403: Resource not accessible by "
                      "integration")
        real, stale = self.gh.handle, []

        def handle(a):          # the read-backs of the rounds list no catalog.json; the one after the put-back is true
            if a[:3] == ["release", "view", "catalog"] and self.after_an_upload() and len(stale) < 4:
                stale.append(a)
                return json.dumps({"assets": []}), "", 0
            return real(a)
        self.gh.handle = handle
        self.run_publish()
        self.assertEqual((len(stale), len(self.put_backs())), (4, 1))
        self.assertTrue(self.report()["uploaded"]["catalog.json"])
        self.assertEqual(self.gh.releases["catalog"]["assets"]["catalog.json"],
                         (weekly.OUT / "after" / "catalog.json").read_bytes())
        self.assertNotEqual(self.gh.releases["catalog"]["assets"]["catalog.json"], self.before_bytes["catalog.json"])
        self.assertFalse(self.gh.releases[BUILD]["draft"])

    def test_comma_json_that_cannot_be_put_back_says_how_the_next_run_goes_on(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.gh.fault(["upload", "catalog", "comma.json"], "HTTP 502: Bad Gateway", times=99, gap=True)
        why = self.run_publish(fails=True)
        self.assertEqual(len({tuple(a) for a in self.put_backs()}), 1)
        self.assertIn("no build is deleted. While no comma.json is published the next run stops: put it back by "
                      "uploading data/out/before/comma.json of this job's report (the one published before it) to the "
                      "release 'catalog', then run the job again", why)
        self.gh.faults.clear()
        with self.assertRaises(SystemExit) as cm:
            self.gather(planned=("pa",), results=self.inn / "results", packs=self.inn / "packs")
        self.assertIn("catalog.json is published but comma.json is not", str(cm.exception))


# ==================================================================== gh answers that cannot be read
class UnreadableAnswers(GitHubTest):
    """gh that ends well with an empty or garbled answer: ReleaseError ("gh gave no readable answer"), and a
    publish ends with its report and a plain reason."""

    def garble(self, words, text, when=lambda: True):
        real, left = self.gh.handle, [1]

        def handle(a):
            if left[0] and a[:len(words)] == words and when():
                left[0] -= 1
                return text, "", 0
            return real(a)
        self.gh.handle = handle

    def test_each_reader_says_so(self):
        self.published_before("pa")
        self.gh.releases["inputs"] = {"draft": False, "assets": {}}
        readers = {"list": (["release", "list"], lambda: weekly.GitHubReleases().releases()),
                   "view": (["release", "view", "catalog"], lambda: weekly.GitHubReleases().assets("catalog")),
                   "store": (["release", "view", "inputs"], lambda: weekly.Store(release="inputs").names())}
        for name, (words, read) in readers.items():
            for text in ("", "{not json", "[1, 2]", '{"assets": 5}', "null"):
                with self.subTest(name=name, text=text):
                    self.garble(words, text)
                    with self.assertRaises(weekly.ReleaseError) as cm:
                        quiet(read)
                    self.assertIn("gh gave no readable answer", str(cm.exception))
        self.garble(["api", "rate_limit"], "")
        self.assertEqual(quiet(weekly.token_room), (None, None))
        self.assertIn("gh gave no readable answer", weekly.REQUESTS["rate_limit"][-1]["error"])

    def test_the_first_list_of_publish(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.gather(planned=("pa",), results=self.inn / "results", packs=self.inn / "packs")
        self.gh.log.clear()
        self.garble(["release", "list"], "")
        with self.assertRaises(SystemExit) as cm:
            self.publish(store_release="inputs")
        self.assertIn("the releases could not be read (gh release list --limit failed: gh gave no readable answer): nothing "
                      "is published", str(cm.exception))
        self.assertEqual(self.report()["states"]["pa"]["result"], "kept")
        self.assertEqual(self.writes(), [])

    def test_a_release_published_already(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.run_publish()
        catalogs = dict(self.gh.releases["catalog"]["assets"])
        self.garble(["release", "view", BUILD], "")
        why = self.run_publish(fails=True)
        self.assertIn("kept their published pack: pa", why)
        self.assertEqual(self.report()["states"]["pa"]["why"], f"its published release {BUILD} could not be read "
                         f"(gh release view {BUILD} failed: gh gave no readable answer)")
        self.assertEqual(self.gh.releases["catalog"]["assets"], catalogs)

    def test_the_list_after_the_switch(self):
        self.published_before("pa", older=True)
        self.hand_over("pa")
        self.garble(["release", "list"], "garbled", when=self.uploads_to_catalog)
        why = self.run_publish(fails=True)
        self.assertIn("pruning stopped (gh release list --limit failed: gh gave no readable answer)", why)
        self.assertFalse(self.gh.releases[BUILD]["draft"])
        self.assertEqual(self.report()["states"]["pa"]["result"], "published")


# ==================================================================== a result.json of the wrong shape
class MalformedResults(GitHubTest):
    def test_its_state_is_kept_and_the_others_go_on(self):
        self.hand_over("pa", "oh")
        p = self.inn / "results" / "result-oh" / "result.json"
        good = json.loads(p.read_text())
        no_version = {k: v for k, v in good["catalog_entry"].items() if k != "pack_version"}
        failed = {"ok": False, "failed_stage": "checks"}
        for case, change, drop, said in (
                ("checks a list", {**failed, "checks": [1]}, (), '"checks" is not an object'),
                ("checks a string", {"checks": "x"}, (), '"checks" is not an object'),
                ("the state's checks a list", {"checks": {"oh": [1]}}, (), '"checks.oh" is not an object'),
                ("its state check a list", {"checks": {"oh": {"state": [1]}}}, (), '"checks.oh.state" is not an object'),
                ("failed a number", {**failed, "checks": {"oh": {"x": {"ok": False, "failed": 5}}}}, (),
                 '"checks.oh.x.failed" is not a list'),
                ("no version anywhere", {"catalog_entry": no_version}, ("pack_version",),
                 '"pack_version" is not a whole number')):
            with self.subTest(case):
                r = {**good, **change}
                for k in drop:
                    r.pop(k)
                p.write_text(json.dumps(r))
                g = self.gather(planned=("pa", "oh"), results=self.inn / "results", packs=self.inn / "packs")
                self.assertEqual(g["kept"], {"oh": f"its result.json cannot be read as a result ({said})"})
                self.assertEqual(list(g["candidates"]), ["pa"])


# ==================================================================== one fault at every command
class FaultSweep(GitHubTest):
    """Each gh command of a clean gather and publish failing once, before it took effect or with its answer
    lost; then cleanup-drafts, gather and publish again. After every command: no published catalog names a
    release that is missing or a draft, no entry published before is missing or older, no release a
    catalog names was deleted or made a draft (FakeGitHub.unsafe); the last publish ends well."""

    def catalogs(self) -> dict:
        assets = self.gh.releases.get("catalog", {"assets": {}})["assets"]
        return {n: json.loads(assets[n]) if n in assets else None for n in weekly.CATALOGS}

    def checked(self, where, fn, *a):
        before = self.catalogs()
        try:
            quiet(fn, *a)
        except SystemExit:
            pass
        for name, cat in self.catalogs().items():
            for tag in weekly.named_builds(cat or {}):
                self.assertIn(tag, self.gh.releases, f"{where}: {name} names {tag}, which is missing")
                self.assertFalse(self.gh.releases[tag]["draft"], f"{where}: {name} names {tag}, a draft")
            new = {e["id"]: e for e in (cat or {}).get("packs", [])}
            for e in (before[name] or {}).get("packs", []):
                self.assertIn(e["id"], new, f"{where}: {e['id']} left {name}")
                self.assertGreaterEqual(new[e["id"]]["pack_version"], e["pack_version"], f"{where}: {e['id']} older")
        self.assertEqual(self.gh.unsafe, [], where)

    def run_both(self, planned, where):
        a = argparse.Namespace(results=str(self.inn / "results"), packs=str(self.inn / "packs"),
                               planned=json.dumps(list(planned)), routing_report=None, missing=None, github=True,
                               local=None)
        self.checked(f"{where}: gather", weekly.cmd_gather, a)
        if (weekly.OUT / "gather.json").is_file():
            self.checked(f"{where}: publish", weekly.cmd_publish, argparse.Namespace(
                github=True, local=None, store=None, store_release="inputs", inputs=None, shared_inputs=None))

    def sweep(self, planned, published):
        self.published_before(*published, older=True)
        self.hand_over(*planned)
        start = {t: {"draft": r["draft"], "assets": dict(r["assets"])} for t, r in self.gh.releases.items()}
        self.run_both(planned, "clean")
        self.assertTrue(self.report()["ok"])
        n = len(self.gh.log)
        for kind in ("before", "lost"):
            for k in range(1, n + 1):
                where = f"{kind} at {k}"
                self.gh.releases = {t: {"draft": r["draft"], "assets": dict(r["assets"])} for t, r in start.items()}
                self.gh.log, self.gh.unsafe, self.gh.faults = [], [], []
                (weekly.OUT / "gather.json").unlink(missing_ok=True)
                self.gh.fault_at(k, kind)
                self.run_both(planned, where)
                self.gh.at.clear()
                self.checked(f"{where}: cleanup-drafts", weekly.cmd_cleanup_drafts, argparse.Namespace())
                self.run_both(planned, f"{where}, again")
                self.assertTrue(self.report()["ok"], f"{where}, again: {self.report()['failed']}")
        return n

    def test_pennsylvania_alone_over_a_published_pennsylvania(self):
        self.assertGreater(self.sweep(("pa",), ("pa",)), 15)

    def test_three_states_one_published_before(self):
        self.assertGreater(self.sweep(("pa", "oh", "ny"), ("pa",)), 25)


# ==================================================================== a step's memory, and its private share
class StepMemory(WeeklyTest):
    """Sampler on a made-up /proc and cgroup tree: VmRSS and RssAnon summed over the step's processes (not
    over others), the anon of this run's memory group; and step()'s record and line."""

    def proc(self, pid, ppid, status, cgroup=None):
        d = self.tmp / "proc" / str(pid)
        d.mkdir(parents=True)
        (d / "stat").write_text(f"{pid} (made up (x)) S {ppid} {pid} {pid} 0 -1\n")
        (d / "status").write_text(f"Name:\tmade up\nPid:\t{pid}\n{status}Threads:\t1\n")
        if cgroup:
            (d / "cgroup").write_text(f"0::{cgroup}\n")

    def sampled(self, pid=4001):
        self.patch(weekly, "PROC", str(self.tmp / "proc"))
        self.patch(weekly, "CGROUPS", str(self.tmp / "cgroup"))
        s = weekly.Sampler(pid)
        s.done()
        return s

    def scope(self, unit, stat):
        d = self.tmp / "cgroup" / "system.slice" / f"{unit}.scope"
        d.mkdir(parents=True)
        if stat is not None:
            (d / "memory.stat").write_text(stat)
        return f"/system.slice/{unit}.scope"

    def test_rss_and_its_private_share_are_summed_over_the_steps_processes(self):
        self.proc(4001, 1, "VmRSS:\t    1000 kB\nRssAnon:\t     100 kB\nRssFile:\t     900 kB\n")
        self.proc(4002, 4001, "VmRSS:\t    2000 kB\nRssAnon:\t     300 kB\n")
        self.proc(4003, 4002, "VmRSS:\t    4000 kB\n")                   # no RssAnon line: counts 0
        self.proc(4100, 1, "VmRSS:\t   99999 kB\nRssAnon:\t   99999 kB\n")   # not of the step
        s = self.sampled()
        self.assertEqual((s.peak_rss, s.peak_anon, s.group_anon_peak), (7000 * 1024, 400 * 1024, None))

    def test_the_anon_of_this_runs_memory_group(self):
        mine = self.scope(f"{weekly.GROUP_UNIT}-{os.getpid()}-tiles", "anon 3145728\nfile 999999999\n")
        self.proc(4001, 1, "VmRSS:\t1000 kB\n", "/user.slice/made-up.scope")
        self.proc(4002, 4001, "VmRSS:\t1000 kB\n", mine)
        s = self.sampled()
        self.assertEqual(s.group_anon_peak, 3145728)
        stat = self.tmp / "cgroup" / mine.lstrip("/") / "memory.stat"
        for anon, peak in ((1048576, 3145728), (4194304, 4194304)):           # its peak is kept
            stat.write_text(f"anon {anon}\n")
            s.sample()
            self.assertEqual(s.group_anon_peak, peak)

    def test_no_group_anon_from_another_group_or_one_that_cannot_be_read(self):
        for case, unit, stat in (("another run's group", f"{weekly.GROUP_UNIT}-1-tiles", "anon 5\n"),
                                 ("another scope", "made-up", "anon 5\n"),
                                 ("no memory.stat", f"{weekly.GROUP_UNIT}-{os.getpid()}-tiles", None),
                                 ("no anon line", f"{weekly.GROUP_UNIT}-{os.getpid()}-packs", "file 5\n"),
                                 ("anon in words", f"{weekly.GROUP_UNIT}-{os.getpid()}-pairs", "anon many\n")):
            with self.subTest(case):
                shutil.rmtree(self.tmp / "proc", ignore_errors=True)
                self.proc(4001, 1, "VmRSS:\t1000 kB\n", self.scope(unit, stat))
                self.assertIsNone(self.sampled().group_anon_peak)

    def test_the_step_record_and_its_line(self):
        free = shutil.disk_usage(weekly.REPO).free
        for group, keys in ((8000, {"peak_rss_mb": 17755, "peak_anon_mb": 9000, "group_anon_peak_mb": 8000}),
                            (None, {"peak_rss_mb": 17755, "peak_anon_mb": 9000})):
            with self.subTest(group=group):
                class Fixed:
                    def __init__(self, pid):
                        self.peak_rss, self.peak_anon, self.min_free = 17755 * 2**20, 9000 * 2**20, free
                        self.group_anon_peak = None if group is None else group * 2**20

                    def done(self):
                        pass
                self.patch(weekly, "Sampler", Fixed)
                run, out = {}, io.StringIO()
                with contextlib.redirect_stdout(out):
                    weekly.step(run, "routing-tiles", [sys.executable, "-c", "pass"])
                rec = run["steps"]["routing-tiles"]
                self.assertEqual({k: rec[k] for k in rec if "peak" in k and "disk" not in k}, keys)
                self.assertEqual(json.loads(weekly.RUN_JSON.read_text())["steps"]["routing-tiles"], rec)
                self.assertIn("peak 17755 MiB (9000 MiB of it private), data/", out.getvalue())


# ==================================================================== a step's time limit (the real weekly.step)
class StepTimeLimit(WeeklyTest):
    def test_a_step_that_sleeps_is_killed_at_its_limit(self):
        run = {}
        t0 = time.time()
        rc = quiet(weekly.step, run, "comma-sleeps", SLEEPER, None, False, 2)
        self.assertLess(time.time() - t0, 60)
        self.assertEqual(rc, weekly.TIMED_OUT)
        rec = run["steps"]["comma-sleeps"]
        self.assertEqual((rec["returncode"], rec["timed_out"], rec["time_limit_s"]), (weekly.TIMED_OUT, True, 2))
        self.assertIn("ran past its time limit of 2 s", (weekly.LOGS / "comma-sleeps.log").read_text(encoding="utf-8"))
        with self.assertRaises(SystemExit):                                     # check=True: a failed step
            quiet(weekly.step, {}, "comma-sleeps", SLEEPER, None, True, 1)

    def test_a_step_within_its_limit_is_untouched(self):
        run = {}
        # it lives a second, so that its memory is read at least once (every half second, from another thread)
        lives_a_second = "import time; print('done', flush=True); time.sleep(1)"
        rc = quiet(weekly.step, run, "comma-quick", [sys.executable, "-c", lives_a_second], None, False, 60)
        self.assertEqual(rc, 0)
        self.assertNotIn("timed_out", run["steps"]["comma-quick"])
        self.assertIn("done", (weekly.LOGS / "comma-quick.log").read_text(encoding="utf-8"))
        rc = quiet(weekly.step, run, "phone-step", [sys.executable, "-c", "raise SystemExit(3)"], None, False)
        self.assertEqual(rc, 3)                                                  # no limit: as before
        rec = run["steps"]["comma-quick"]
        if os.path.isdir("/proc"):                                               # measured where there is a /proc
            self.assertGreater(rec["peak_rss_mb"], 0)
            self.assertLessEqual(rec["peak_anon_mb"], rec["peak_rss_mb"])
        self.assertNotIn("group_anon_peak_mb", rec)                              # no memory group

    def test_comma_step_says_why(self):
        self.patch(weekly, "CONFIG", json.loads(json.dumps(weekly.CONFIG)))
        weekly.CONFIG["comma"]["step_time_limit_s"] = 1
        run = {}
        why = quiet(weekly.comma_step, run, "comma-sleeps", SLEEPER)
        self.assertIn("comma-sleeps ran past its time limit of 1 s", why)
        why = quiet(weekly.comma_step, run, "comma-fails", [sys.executable, "-c", "raise SystemExit(5)"])
        self.assertIn("comma-fails failed (exit 5)", why)
        self.assertIsNone(quiet(weekly.comma_step, run, "comma-passes", [sys.executable, "-c", "pass"]))
        self.assertEqual(weekly.CONFIG["comma"]["step_time_limit_s"], 1)

    def test_the_limit_is_thirty_minutes(self):
        self.assertEqual(weekly.comma_time_limit(), 1800)

    @unittest.skipUnless(hasattr(os, "killpg"), "process groups: Linux (the weekly build's system)")
    def test_the_whole_process_group_is_killed(self):
        """What the step started (here a grandchild that sleeps, as git or go under mapd.py) is killed too."""
        pidfile = self.tmp / "grandchild.pid"
        code = ("import subprocess, sys, time; "
                "p = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(120)']); "
                "open(sys.argv[1], 'w').write(str(p.pid)); time.sleep(120)")
        run = {}
        rc = quiet(weekly.step, run, "comma-group", [sys.executable, "-c", code, str(pidfile)], None, False, 2)
        self.assertEqual(rc, weekly.TIMED_OUT)
        pid = int(pidfile.read_text())
        for _ in range(50):                       # reaped by init once its parent is gone
            try:
                os.kill(pid, 0)
            except ProcessLookupError:
                break
            try:
                with open(f"/proc/{pid}/stat") as f:  # a zombie waiting to be reaped is dead too
                    if f.read().rsplit(")", 1)[1].split()[0] == "Z":
                        break
            except FileNotFoundError:
                break
            time.sleep(0.1)
        else:
            os.kill(pid, 9)
            self.fail("the step's grandchild was left running")


# ==================================================================== the extract fetch and its fallback
FOLDER = "https://download.geofabrik.de/north-america/us/pennsylvania"
NOW = datetime(2026, 11, 22, 9, 17, tzinfo=timezone.utc)


class FakeGeofabrik:
    """Geofabrik's folder of Pennsylvania as files in memory, a listing page shaped like the real one
    (absolute links to each file), and pyosmium's header date of each made-up extract."""

    def __init__(self):
        self.files, self.ts, self.requests, self.listing = {}, {}, [], []
        self.files[f"{FOLDER}/pennsylvania.poly"] = b"pennsylvania\n1\n-80.5 42.3\nEND\nEND\n"

    def add(self, name, ts, md5_ok=True, md5=True, data=True):
        blob = f"made-up extract {name} {ts}".encode()
        if data:
            self.files[f"{FOLDER}/{name}"] = blob
        if md5:
            digest = hashlib.md5(blob).hexdigest() if md5_ok else "0" * 32
            self.files[f"{FOLDER}/{name}.md5"] = f"{digest}  {name}\n".encode()
        self.ts[blob] = ts
        if "latest" not in name:
            self.listing.append(name)

    def download(self, url, dest, tries=5):
        self.requests.append(url)
        if url not in self.files:
            raise SystemExit(f"download failed: {url}")
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(self.files[url])

    def fetch_text(self, url):
        self.requests.append(url)
        if url != FOLDER + "/":
            raise OSError("HTTP Error 404: Not Found")
        rows = "".join(f'<tr><td class="filename"><a href="{FOLDER}/{n}">{n}</a></td></tr>'
                       f'<tr><td><a href="{FOLDER}/{n}.md5">{n}.md5</a></td></tr>'
                       f'<tr><td><a href="{FOLDER}/{n[:-8]}-free.shp.zip">shp</a></td></tr>' for n in self.listing)
        return f'<html><a href="{FOLDER}/pennsylvania-latest.osm.pbf">latest</a><table>{rows}</table></html>'

    def url_exists(self, url):
        self.requests.append("HEAD " + url)
        return url in self.files

    def osm_timestamp(self, path):
        return self.ts[Path(path).read_bytes()]


class ExtractFallback(WeeklyTest):
    def setUp(self):
        super().setUp()
        self.g = FakeGeofabrik()
        for k in ("download", "fetch_text", "url_exists", "osm_timestamp"):
            self.patch(weekly, k, getattr(self.g, k))
        self.patch(weekly, "now_utc", lambda: NOW)
        self.patch(weekly, "CONFIG", json.loads(json.dumps(weekly.CONFIG)))
        weekly.CONFIG["states"] = ["pa"]
        self.patch(weekly, "GEOFABRIK_PAUSES_S", ())

    def fetch(self) -> tuple[dict, str]:
        run = {}
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            weekly.fetch_extracts(run)
        return run, buf.getvalue()

    def osm(self, name) -> Path:
        return weekly.DATA / "osm" / name

    def test_the_latest_extract_when_it_works(self):
        self.g.add("pennsylvania-latest.osm.pbf", "2026-11-21T20:21:46Z")
        self.g.add("pennsylvania-261121.osm.pbf", "2026-11-21T20:21:46Z")
        run, text = self.fetch()
        e = run["extracts"]["pa"]
        self.assertEqual((run["snapshot"], e["file"], e["source"]), ("261121", "pennsylvania-261121.osm.pbf", "latest"))
        self.assertNotIn(FOLDER + "/", self.g.requests)                 # the listing is not read
        self.assertNotIn("USING", text)

    def test_a_missing_latest_extract_uses_the_newest_dated_one(self):
        self.g.add("pennsylvania-latest.osm.pbf", "2026-11-21T20:21:46Z", data=False)   # its .md5 is there, the file 404s
        for day in ("261119", "261120", "261121"):
            self.g.add(f"pennsylvania-{day}.osm.pbf", f"2026-11-{day[4:]}T20:21:46Z")
        run, text = self.fetch()
        e = run["extracts"]["pa"]
        self.assertEqual((e["source"], e["source_file"]), ("dated", "pennsylvania-261121.osm.pbf"))
        self.assertIn("download failed", e["fallback_reason"])
        self.assertEqual((run["snapshot"], run["osm_snapshot"]), ("261121", "2026-11-21"))   # from its header
        self.assertIn("USING pennsylvania-261121.osm.pbf", text)
        # the file kept its own name (the snapshot's) and was not deleted on the way
        self.assertEqual(self.osm("pennsylvania-261121.osm.pbf").read_bytes(),
                         self.g.files[f"{FOLDER}/pennsylvania-261121.osm.pbf"])
        self.assertTrue(self.osm("pennsylvania-261121.osm.pbf.md5").read_text().startswith(e["md5"]))
        self.assertFalse(self.osm("pennsylvania-latest.osm.pbf").exists())
        self.assertNotIn(f"{FOLDER}/pennsylvania-261120.osm.pbf", self.g.requests)   # the newest one was enough
        for url in self.g.requests:                                     # only the state's own folder is asked
            self.assertTrue(url.removeprefix("HEAD ").startswith("https://download.geofabrik.de/north-america/us/"))

    def test_a_latest_extract_without_a_map_date_uses_the_newest_dated_one(self):
        self.g.add("pennsylvania-latest.osm.pbf", "")                   # matches its .md5; its header names no date
        self.g.add("pennsylvania-261121.osm.pbf", "2026-11-21T20:21:46Z")
        dates = self.g.osm_timestamp

        def osm_timestamp(path):
            ts = dates(path)
            if not ts:
                raise SystemExit(f"{Path(path).name}: no replication timestamp in its header ('')")
            return ts
        self.patch(weekly, "osm_timestamp", osm_timestamp)
        run, text = self.fetch()
        e = run["extracts"]["pa"]
        self.assertEqual((e["source"], e["source_file"], run["snapshot"]), ("dated", "pennsylvania-261121.osm.pbf", "261121"))
        self.assertIn("no replication timestamp", e["fallback_reason"])
        self.assertIn("USING pennsylvania-261121.osm.pbf", text)

    def test_a_server_that_does_not_answer_for_a_moment_is_asked_again(self):
        self.g.add("pennsylvania-latest.osm.pbf", "2026-11-21T20:21:46Z")
        self.g.add("pennsylvania-261121.osm.pbf", "2026-11-21T20:21:46Z")
        down, slept = [True, True], []
        exists, text = self.g.url_exists, self.g.fetch_text

        def url_exists(url):
            return False if down else exists(url)

        def fetch_text(url):
            if down:
                raise OSError("HTTP Error 503: Service Unavailable")
            return text(url)
        self.patch(weekly, "url_exists", url_exists)
        self.patch(weekly, "fetch_text", fetch_text)
        self.patch(weekly, "GEOFABRIK_PAUSES_S", (30, 90, 240))
        self.patch(weekly.time, "sleep", lambda s: (slept.append(s), down and down.pop()))
        run, out = self.fetch()
        self.assertEqual((slept, run["extracts"]["pa"]["source"]), ([30, 90], "latest"))
        self.assertIn("asking again in 30 s", out)

    def test_a_server_that_never_answers_ends_the_run_after_the_pauses(self):
        slept = []
        self.patch(weekly, "url_exists", lambda url: False)
        self.patch(weekly, "GEOFABRIK_PAUSES_S", (30, 90, 240))
        self.patch(weekly.time, "sleep", slept.append)
        with self.assertRaises(SystemExit) as e:
            self.fetch()
        self.assertEqual(slept, [30, 90, 240])
        self.assertIn("no dated extract", str(e.exception))

    def kept(self, day, ts, md5_ok=True):
        """A store folder keeping one extract of Pennsylvania, as earlier publishes kept one."""
        folder = weekly.DATA / "the-store"
        folder.mkdir(parents=True, exist_ok=True)
        blob = f"made-up extract kept {day} {ts}".encode()
        self.g.ts[blob] = ts
        (folder / f"extract-pennsylvania-{day}.osm.pbf").write_bytes(blob)
        digest = hashlib.md5(blob).hexdigest() if md5_ok else "0" * 32
        (folder / f"extract-pennsylvania-{day}.osm.pbf.md5").write_text(f"{digest}  pennsylvania-{day}.osm.pbf\n")
        (folder / "extract-pennsylvania.poly").write_bytes(b"kept poly")
        return weekly.Store(str(folder), None), blob

    def fetch_with(self, store):
        run = {}
        buf = io.StringIO()
        with contextlib.redirect_stdout(buf):
            weekly.fetch_extracts(run, store)
        return run, buf.getvalue()

    def test_an_unreachable_geofabrik_uses_the_extract_the_store_keeps(self):
        self.patch(weekly, "url_exists", lambda url: False)              # nothing answers, the listing is empty
        store, blob = self.kept("261120", "2026-11-20T21:21:00Z")
        run, text = self.fetch_with(store)
        e = run["extracts"]["pa"]
        self.assertEqual((e["source"], e["source_file"], e["file"], run["snapshot"]),
                         ("store", "extract-pennsylvania-261120.osm.pbf", "pennsylvania-261120.osm.pbf", "261120"))
        self.assertIn("no dated extract", e["fallback_reason"])
        self.assertIn("USING the extract kept in the store", text)
        self.assertEqual(self.osm("pennsylvania-261120.osm.pbf").read_bytes(), blob)
        self.assertEqual(self.osm("pennsylvania.poly").read_bytes(), b"kept poly")

    def test_a_kept_extract_that_is_too_old_or_damaged_is_not_used(self):
        self.patch(weekly, "url_exists", lambda url: False)
        for day, ts, ok, why in (("261101", "2026-11-01T21:21:00Z", True, "days old"),
                                 ("261120", "2026-11-20T21:21:00Z", False, "MD5 differs")):
            shutil.rmtree(weekly.DATA / "the-store", ignore_errors=True)
            store, _ = self.kept(day, ts, md5_ok=ok)
            with self.assertRaises(SystemExit) as e:
                self.fetch_with(store)
            self.assertIn(why, str(e.exception))
            self.assertFalse(self.osm(f"pennsylvania-{day}.osm.pbf").exists())

    def test_geofabrik_is_preferred_to_the_store(self):
        self.g.add("pennsylvania-latest.osm.pbf", "2026-11-21T20:21:46Z")
        store, _ = self.kept("261120", "2026-11-20T21:21:00Z")
        run, _ = self.fetch_with(store)
        self.assertEqual((run["extracts"]["pa"]["source"], run["snapshot"]), ("latest", "261121"))

    def test_md5_mismatches_are_skipped(self):
        self.g.add("pennsylvania-latest.osm.pbf", "2026-11-21T20:21:46Z", md5_ok=False)
        self.g.add("pennsylvania-261121.osm.pbf", "2026-11-21T20:21:46Z", md5_ok=False)
        self.g.add("pennsylvania-261120.osm.pbf", "2026-11-20T20:21:46Z")
        run, _ = self.fetch()
        e = run["extracts"]["pa"]
        self.assertIn("MD5", e["fallback_reason"])
        self.assertEqual((e["source_file"], run["snapshot"]), ("pennsylvania-261120.osm.pbf", "261120"))
        self.assertIn("pennsylvania-261121.osm.pbf", e["fallback_skipped"][0])
        self.assertFalse(self.osm("pennsylvania-261121.osm.pbf").exists())

    def test_the_map_date_in_the_header_decides_the_age(self):
        self.g.add("pennsylvania-latest.osm.pbf", "x", md5=False, data=False)  # no latest at all
        self.g.add("pennsylvania-261121.osm.pbf", "2026-11-05T20:21:46Z")       # named recent, 16.5 days old inside
        self.g.add("pennsylvania-261120.osm.pbf", "2026-11-20T20:21:46Z")
        run, _ = self.fetch()
        e = run["extracts"]["pa"]
        self.assertEqual(e["source_file"], "pennsylvania-261120.osm.pbf")
        self.assertIn("2026-11-05", e["fallback_skipped"][0])

    def test_too_old_is_refused_and_the_limit_is_the_config(self):
        self.g.add("pennsylvania-latest.osm.pbf", "x", md5=False, data=False)
        self.g.add("pennsylvania-261112.osm.pbf", "2026-11-11T23:00:00Z")       # 10.4 days old by its header
        self.g.add("pennsylvania-261101.osm.pbf", "2026-11-01T20:21:46Z")
        with self.assertRaises(SystemExit) as cm:
            quiet(weekly.fetch_extracts, {})
        msg = str(cm.exception)
        self.assertIn("latest extract cannot be used", msg)
        self.assertIn("over the limit of 10", msg)
        self.assertIn("pennsylvania-261101.osm.pbf and older", msg)
        self.assertNotIn(f"{FOLDER}/pennsylvania-261101.osm.pbf", self.g.requests)   # older by its name: not fetched
        self.assertFalse(self.osm("pennsylvania-261112.osm.pbf").exists())
        weekly.CONFIG["extract_fallback"] = {"max_age_days": 14}
        run, _ = self.fetch()
        self.assertEqual(run["extracts"]["pa"]["source_file"], "pennsylvania-261112.osm.pbf")
        self.assertEqual(run["snapshot"], "261111")                              # the header's date, not the name's

    def test_the_default_limit_is_ten_days(self):
        weekly.CONFIG.pop("extract_fallback", None)
        self.g.add("pennsylvania-latest.osm.pbf", "x", md5=False, data=False)
        self.g.add("pennsylvania-261112.osm.pbf", "2026-11-12T10:00:00Z")      # 9.97 days old
        run, _ = self.fetch()
        self.assertEqual(run["extracts"]["pa"]["source_file"], "pennsylvania-261112.osm.pbf")

    def test_nothing_listed(self):
        self.g.add("pennsylvania-latest.osm.pbf", "2026-11-21T20:21:46Z", data=False)
        with self.assertRaises(SystemExit) as cm:
            quiet(weekly.fetch_extracts, {})
        self.assertIn("none listed", str(cm.exception))


# ==================================================================== the state table
def made_up_table(path: Path, **states) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps({"format": "beamline-states/1", "states": {
        k: {"name": v, "slug": v.lower(), "usps": k.upper()} for k, v in states.items()}}))


class ChosenStates(WeeklyTest):
    """A test that sets BEAMLINE_STATES (the workflow's chosen states) gets the variable back as it was."""

    def setUp(self):
        super().setUp()
        self.old_states = os.environ.pop("BEAMLINE_STATES", None)

    def tearDown(self):
        os.environ.pop("BEAMLINE_STATES", None)
        if self.old_states is not None:
            os.environ["BEAMLINE_STATES"] = self.old_states
        super().tearDown()


class StateTable(ChosenStates):
    def test_the_first_layout_that_has_the_table(self):
        packs_repo = self.tmp / "packs" / "packbuilder" / "states" / "states.json"   # the packs repository's root
        app_repo = self.tmp / "packbuilder" / "states" / "states.json"               # one level above packs-repo/
        self.patch(weekly, "STATES_TABLE", (packs_repo, app_repo))
        with self.assertRaises(SystemExit):
            weekly.state_table()
        made_up_table(app_repo, aa="Alpha")
        self.assertEqual(list(weekly.state_table()), ["aa"])
        made_up_table(packs_repo, bb="Bravo")
        self.assertEqual((list(weekly.state_table()), weekly.state_table_file()), (["bb"], packs_repo))

    def test_the_app_repository_layout(self):
        """weekly.py loaded from packs-repo/build/ finds the table one level above packs-repo/."""
        self.assertFalse(weekly.STATES_TABLE[0].exists())
        self.assertEqual(weekly.state_table_file(), fixtures.REPO / "packbuilder" / "states" / "states.json")
        self.assertEqual(len(weekly.state_table()), 51)

    def test_any_state_of_the_table(self):
        os.environ["BEAMLINE_STATES"] = "dc,wy"
        self.assertEqual(weekly.states(), ["dc", "wy"])
        os.environ["BEAMLINE_STATES"] = "pa,xx"
        with self.assertRaises(SystemExit):
            weekly.states()
        os.environ.pop("BEAMLINE_STATES")
        self.assertEqual(weekly.states(), ["pa"])                # config "states"

    def test_state_info_from_the_table_and_the_config(self):
        pa, oh, de, dc = (weekly.state_info(s) for s in ("pa", "oh", "de", "dc"))
        self.assertEqual((pa["name"], pa["geofabrik"]), ("Pennsylvania", "pennsylvania"))
        self.assertEqual(pa["addresses_steps"], ["download", "nad", "extra", "osm", "tiger", "build"])
        self.assertEqual(pa["search_cases"], ["cases.json", "cases_holdout.json", "cases_review.json"])
        self.assertEqual(pa["search_points"], {"inside": [42.1292, -80.0851], "near": [41.4993, -81.6944]})
        self.assertEqual((oh["geofabrik"], oh["addresses_steps"], oh["search_cases"]),
                         ("ohio", ["download", "osm", "tiger", "build"], []))
        self.assertIn("search_points", oh)
        self.assertEqual((de["name"], de["geofabrik"], de["addresses_steps"]),
                         ("Delaware", "delaware", ["download", "osm", "tiger", "build"]))
        self.assertNotIn("search_points", de)
        self.assertEqual(dc["geofabrik"], "district-of-columbia")

    def test_the_input_items_follow_the_step_list(self):
        os.environ["BEAMLINE_STATES"] = "pa,oh"
        names = [it["name"] for it in weekly.items() if it.get("per_state")]
        self.assertEqual(names, ["addresses-pa-download.tar", "addresses-oh-download.tar", "addresses-pa-nad.tar.gz",
                                 "addresses-pa-extra.tar"])


# ==================================================================== the options of run and setup
HEADER_TIME = "2026-11-29T21:21:02Z"
LATER_TIME = "2026-11-29T22:40:00Z"


class HandedOver:
    """Extracts as the workflow's fetch job hands them over: DIR/extract-<st>/ with the dated file, its .md5
    and the state's .poly, and the map time in each made-up file's header."""

    def __init__(self, folder: Path):
        self.folder, self.ts = folder, {}

    def add(self, st, ts=HEADER_TIME, md5_ok=True):
        slug = weekly.state_table()[st]["slug"]
        d = self.folder / f"extract-{st}"
        d.mkdir(parents=True, exist_ok=True)
        blob = f"made-up extract {st} {ts}".encode()
        (d / f"{slug}-261129.osm.pbf").write_bytes(blob)
        digest = hashlib.md5(blob).hexdigest() if md5_ok else "0" * 32
        (d / f"{slug}-261129.osm.pbf.md5").write_text(f"{digest}  {slug}-261129.osm.pbf\n")
        (d / f"{slug}.poly").write_text(f"{slug}\n1\n-80.0 40.0\nEND\nEND\n")
        self.ts[blob] = ts
        return blob

    def osm_timestamp(self, path):
        return self.ts[Path(path).read_bytes()]


class RunOptions(WeeklyTest):
    """cmd_run's options for the workflow's job per state; the builders, Geofabrik and the store stood in for."""

    def setUp(self):
        super().setUp()
        self.patch(weekly, "REPO", self.tmp)
        self.seen = {}
        self.patch(weekly, "restore_inputs", lambda run, store, its=None: {"format": "beamline-inputs/1", "assets": {}})

        def fetch(run, store=None):
            self.seen["fetch"] = True
            run["snapshot"], run["osm_snapshot"] = "261120", "2026-11-20"
        self.patch(weekly, "fetch_extracts", fetch)
        self.patch(weekly, "refresh_inputs",
                   lambda run, idx, its=None: self.seen.update(refresh=None if its is None else [i["name"] for i in its]))
        self.hand = HandedOver(self.tmp / "in" / "extracts")
        self.patch(weekly, "osm_timestamp", self.hand.osm_timestamp)
        weekly.MAPD_TOOL.mkdir(parents=True)
        (weekly.MAPD_TOOL / "mapd").write_bytes(b"made up")
        weekly.COMMA_SETUP.write_text(json.dumps({"ok": True}))

    def run_build(self, steps=None, **opts) -> FakeSteps:
        steps = steps or FakeSteps()
        self.patch(weekly, "step", steps)
        a = argparse.Namespace(store=str(self.tmp / "store"), store_release=None, previous_catalog=None,
                               allow_smaller=False, keep_work=False, extracts_from=None, routing_from=None,
                               created_utc=None, shared_inputs=None)
        a.__dict__.update({k: str(v) for k, v in opts.items()})
        quiet(weekly.cmd_run, a)
        return steps

    def result(self) -> dict:
        return json.loads((weekly.OUT / "result.json").read_text(encoding="utf-8"))

    def routing_job_folder(self, entry=None, report=True) -> Path:
        """What the routing job's shard folder holds: the state's routing pack and the build's report, whose
        entry of the state is `entry` (default: its cut passed)."""
        folder = self.tmp / "in" / "routing"
        shutil.rmtree(folder, ignore_errors=True)
        (folder / "pa").mkdir(parents=True)
        (folder / "pa" / "manifest.json").write_text(json.dumps({"state": "pa", "graph_build": "test"}))
        (folder / "pa" / "routing-pa-261120.tar").write_bytes(b"made-up tiles")
        if report:
            states = {"pa": entry if entry is not None else {"cut": "ok", "tiles": 3}}
            (folder / "routing-report.json").write_text(json.dumps({"graph_build": "test", "states": states}))
        return folder

    def county_zip(self):
        """A state input the store lacks: data/addresses-pa/download/."""
        z = weekly.DATA / "addresses-pa" / "download" / "county.zip"
        z.parent.mkdir(parents=True, exist_ok=True)
        z.write_bytes(b"made-up census file")

    # ---------------------------------------------------------------- --extracts-from
    def test_extracts_from_the_fetch_job(self):
        blob = self.hand.add("pa")
        self.run_build(extracts_from=self.hand.folder)
        self.assertNotIn("fetch", self.seen)                     # Geofabrik is not asked
        run = self.run_json()
        e = run["extracts"]["pa"]
        self.assertEqual((e["source"], e["file"], e["replication_timestamp"], run["snapshot"], run["osm_snapshot"]),
                         ("fetch-job", "pennsylvania-261129.osm.pbf", HEADER_TIME, "261129", "2026-11-29"))
        osm = weekly.DATA / "osm"
        self.assertEqual((osm / "pennsylvania-261129.osm.pbf").read_bytes(), blob)
        self.assertEqual((osm / "pennsylvania-261129.osm.pbf.md5").read_text(),
                         f"{hashlib.md5(blob).hexdigest()}  pennsylvania-261129.osm.pbf\n")
        self.assertTrue((osm / "pennsylvania.poly").is_file())
        self.assertFalse((self.hand.folder / "extract-pa" / "pennsylvania-261129.osm.pbf").exists())   # moved

    def test_without_extracts_from_geofabrik_is_asked_as_before(self):
        self.run_build()
        self.assertTrue(self.seen["fetch"])
        self.assertEqual(self.seen["refresh"], None)             # every input item, as before

    def test_extracts_from_a_missing_folder_or_a_damaged_file_fails(self):
        with self.assertRaises(SystemExit) as cm:
            self.run_build(extracts_from=self.hand.folder)
        self.assertIn("no folder extract-pa", str(cm.exception))
        self.assertEqual((self.result()["failed_stage"], self.result()["ok"]), ("extracts", False))
        self.hand.add("pa", md5_ok=False)
        with self.assertRaises(SystemExit) as cm:
            self.run_build(extracts_from=self.hand.folder)
        self.assertIn("does not match its .md5", str(cm.exception))

    # ---------------------------------------------------------------- --routing-from
    def test_routing_from_the_routing_job(self):
        folder = self.routing_job_folder()
        steps = self.run_build(routing_from=folder)
        self.assertNotIn("routing", steps.calls)                 # the routing part is not built here
        self.assertIn("map-pa", steps.calls)
        self.assertEqual(json.loads((weekly.DATA / "routing" / "packs" / "pa" / "manifest.json").read_text())["state"], "pa")
        self.assertFalse((folder / "pa").exists())
        cmd = steps.cmds["check-state-pa"]                        # paths from the repository's root
        self.assertEqual(cmd[1:], ["build/check_state.py", "--table", weekly.repo_arg(weekly.state_table_file()),
                                   "--state", "pa", "--pack", "out/packs/us-pa", "--search-db",
                                   "out/packs/us-pa/search.sqlite", "--addresses-db", "out/packs/us-pa/addresses.sqlite",
                                   "--routing-report", "in/routing/routing-report.json", "--out",
                                   "out/checks/state-pa.json"])
        self.assertEqual(self.run_json()["routing_pack"], {"source": "routing-job", "folder": "in/routing",
                                                           "report": "in/routing/routing-report.json"})
        self.assertTrue(self.result()["ok"])
        # the routing builder's config step writes the build config the route check's engine config starts
        # from (the routing job does not hand it over): once, before any build and so before the route check
        self.assertEqual(steps.calls.count("routing-config"), 1)
        self.assertLess(steps.calls.index("routing-config"), steps.calls.index("map-sources"))
        self.assertLess(steps.calls.index("routing-config"), steps.calls.index("check-routes-pa"))
        self.assertEqual(steps.cmds["routing-config"], [str(weekly.py("routing")), "packbuilder/routing/build.py",
                                                        "config"])
        self.assertEqual(steps.envs["routing-config"], weekly.base_env(self.run_json()))   # the builder's own

    def test_a_failed_routing_config_fails_the_run_before_the_build(self):
        steps = FakeSteps(fail={"routing-config"})
        with self.assertRaises(SystemExit) as cm:
            self.run_build(steps, routing_from=self.routing_job_folder())
        self.assertIn("routing-config", str(cm.exception))
        self.assertEqual(steps.calls, ["routing-config"])             # no build time spent, no check run
        r = self.result()
        self.assertEqual((r["ok"], r["failed_stage"]), (False, "routing"))
        self.assertIn("step routing-config failed", r["error"])

    def test_without_routing_from_the_routing_part_is_built_here(self):
        steps = self.run_build()
        self.assertEqual(steps.calls.count("routing"), 1)
        self.assertNotIn("routing-config", steps.calls)            # the builder's "all" wrote its config
        self.assertEqual(steps.cmds["routing"][-2:], ["packbuilder/routing/build.py", "all"])
        self.assertNotIn("--routing-report", steps.cmds["check-state-pa"])   # the builder wrote no report here

    def test_routing_from_without_the_states_pack_fails_before_the_build(self):
        for make, why in ((lambda: self.routing_job_folder(report=False), "has no routing-report.json"),
                          (lambda: self.routing_job_folder({"cut": "failed", "error": "made up"}), "its cut is 'failed'"),
                          (lambda: self.routing_job_folder("not an object"), "does not name it"),
                          (lambda: self.tmp / "no-such-folder", "has no routing-report.json")):
            folder, steps = make(), FakeSteps()
            with self.assertRaises(SystemExit) as cm:
                self.run_build(steps, routing_from=folder)
            self.assertIn(why, str(cm.exception))
            self.assertEqual(steps.calls, [])                    # nothing was built
            self.assertEqual((self.result()["failed_stage"], self.result()["ok"]), ("routing", False))
            self.assertFalse((weekly.DATA / "routing" / "packs" / "pa").exists())   # nothing was moved
        folder = self.routing_job_folder()
        shutil.rmtree(folder / "pa")
        with self.assertRaises(SystemExit) as cm:
            self.run_build(routing_from=folder)
        self.assertIn("this run has no routing pack for pa: no pa/manifest.json", str(cm.exception))

    # ---------------------------------------------------------------- inputs-out, a stale report
    def test_inputs_out_only_in_a_job_of_one_state(self):
        self.county_zip()
        self.run_build()                                          # the one-job run: publish packs them itself
        self.assertEqual(self.result()["inputs_out"], [])
        self.assertFalse((weekly.OUT / "inputs-out").exists())
        self.run_build(routing_from=self.routing_job_folder())
        r = self.result()
        self.assertEqual(r["inputs_out"], ["addresses-pa-download.tar"])
        out = weekly.OUT / "inputs-out"
        with tarfile.open(out / "addresses-pa-download.tar") as t:
            self.assertEqual(t.getnames(), ["download/county.zip"])
        rec = json.loads((out / "inputs-out.json").read_text())["assets"]["addresses-pa-download.tar"]
        self.assertEqual((rec["path"], rec["kind"], rec["identity"]),
                         ("data/addresses-pa", "dir", weekly.item_identity(
                             next(it for it in weekly.items() if it["name"] == "addresses-pa-download.tar"))[0]))

    def test_no_inputs_out_for_a_failed_run(self):
        self.county_zip()
        with self.assertRaises(SystemExit):
            self.run_build(FakeSteps(fail={"check-read-pack-pa"}), routing_from=self.routing_job_folder())
        self.assertEqual((self.result()["ok"], self.result()["inputs_out"]), (False, []))
        self.assertFalse((weekly.OUT / "inputs-out").exists())

    def test_an_earlier_builds_report_is_removed_before_the_routing_step(self):
        stale = weekly.DATA / "routing" / "packs" / "report.json"
        stale.parent.mkdir(parents=True)
        stale.write_text(json.dumps({"graph_name": "zz", "graph_build": "201101-old"}))
        osm = weekly.DATA / "routing" / "osm"
        osm.mkdir(parents=True)
        for n in ("pa", "zz"):
            (osm / f"{n}-261120.osm.pbf").write_bytes(b"made up")
        steps = self.run_build()
        self.assertFalse(stale.exists())
        self.assertNotIn("--routing-report", steps.cmds["check-state-pa"])
        self.assertEqual(sorted(p.name for p in osm.iterdir()), ["zz-261120.osm.pbf"])   # this build's input removed

    # ---------------------------------------------------------------- failures before the build
    def test_a_bad_option_or_state_still_writes_the_result(self):
        (weekly.OUT).mkdir(parents=True, exist_ok=True)
        (weekly.OUT / "result.json").write_text('{"ok": true, "state": "pa"}')    # an earlier run's
        with self.assertRaises(SystemExit):
            self.run_build(created_utc="2026-12-07 09:17")
        r = self.result()
        self.assertEqual((r["state"], r["ok"], r["failed_stage"]), ("pa", False, "options"))
        self.assertIn("--created-utc", r["error"])
        with mock.patch.dict(os.environ, {"BEAMLINE_STATES": "xx"}):
            with self.assertRaises(SystemExit):
                self.run_build()
        r = self.result()
        self.assertEqual((r["state"], r["ok"], r["failed_stage"]), ("xx", False, "options"))
        self.assertIn("unknown ['xx']", r["error"])

    # ---------------------------------------------------------------- what an extract folder must hold
    def test_an_extract_folder_with_two_files_or_without_its_poly(self):
        self.hand.add("pa")
        d = self.hand.folder / "extract-pa"
        (d / "pennsylvania-261122.osm.pbf").write_bytes(b"made up")
        with self.assertRaises(SystemExit) as cm:
            weekly.handed_extract(self.hand.folder, "pa")
        self.assertIn("holds 2 .osm.pbf files", str(cm.exception))
        (d / "pennsylvania-261122.osm.pbf").unlink()
        (d / "pennsylvania.poly").unlink()
        with self.assertRaises(SystemExit) as cm:
            weekly.handed_extract(self.hand.folder, "pa")
        self.assertIn("has no pennsylvania.poly", str(cm.exception))

    def test_the_extracts_of_a_run_share_one_day(self):
        self.hand.add("pa", "2026-11-29T21:21:02Z")
        self.hand.add("oh", "2026-11-30T00:10:00Z")
        with mock.patch.dict(os.environ, {"BEAMLINE_STATES": "pa,oh"}):
            with self.assertRaises(SystemExit) as cm:
                quiet(weekly.take_extracts, {}, self.hand.folder)
            self.assertIn("different days ['2026-11-29', '2026-11-30']", str(cm.exception))
            shutil.rmtree(self.hand.folder)
            self.hand.add("pa", HEADER_TIME)
            self.hand.add("oh", LATER_TIME)                       # the same day, another time
            self.assertEqual(quiet(weekly.take_extracts, {}, self.hand.folder), "261129")

    # ---------------------------------------------------------------- --created-utc
    def test_created_utc(self):
        steps = self.run_build(created_utc="2026-12-07T09:17:00Z")
        cmd = steps.cmds["assemble-pa"]
        self.assertEqual(cmd[cmd.index("--created-utc") + 1], "2026-12-07T09:17:00Z")
        steps = self.run_build()                                 # without: this run's start, seconds zero
        cmd = steps.cmds["assemble-pa"]
        start = self.run_json()["started_utc"]
        self.assertEqual(cmd[cmd.index("--created-utc") + 1], start[:17] + "00Z")
        for bad in ("2026-12-07 09:17", "202612070917"):
            with self.assertRaises(SystemExit):
                self.run_build(created_utc=bad)

    # ---------------------------------------------------------------- setup --mapd-from
    def setup(self, **opts) -> FakeSteps:
        steps = FakeSteps()
        self.patch(weekly, "step", steps)
        self.patch(weekly, "java_major", lambda: 25)
        self.patch(weekly, "VENV", self.tmp / "venv")
        quiet(weekly.cmd_setup, argparse.Namespace(mapd_from=str(opts["mapd_from"]) if "mapd_from" in opts else None))
        return steps

    def test_setup_mapd_from(self):
        shutil.rmtree(weekly.MAPD_TOOL)
        shared = self.tmp / "in" / "shared" / "mapd-tool"
        shared.mkdir(parents=True)
        (shared / "mapd").write_bytes(b"made-up program")
        (shared / "mapd.json").write_text('{"starpilot_commit": "made up"}')
        steps = self.setup(mapd_from=shared)
        self.assertEqual((weekly.MAPD_TOOL / "mapd").read_bytes(), b"made-up program")
        self.assertEqual((weekly.MAPD_TOOL / "mapd.json").read_text(), '{"starpilot_commit": "made up"}')
        self.assertEqual((weekly.MAPD_TOOL / "mapd").stat().st_mode & 0o777, 0o755)
        self.assertEqual(steps.calls[-1], "setup-mapd")          # Mapd's setup still decides whether to build

    def test_setup_without_mapd_from_or_with_a_missing_folder(self):
        shutil.rmtree(weekly.MAPD_TOOL)
        for opts in ({}, {"mapd_from": self.tmp / "no-such-folder"}):
            steps = self.setup(**opts)
            self.assertFalse((weekly.MAPD_TOOL / "mapd").exists())   # built by Mapd's setup (here: faked)
            self.assertEqual(steps.calls[-1], "setup-mapd")


# ==================================================================== the checks for any state
class ChecksWiring(ChosenStates):
    def checks(self, steps: FakeSteps, st="pa", previous=False, run=None):
        os.environ["BEAMLINE_STATES"] = st
        man = fixtures.fake_pack(weekly.OUT / "packs" / f"us-{st}")
        run = run if run is not None else {}
        run.setdefault("packs", {})[st] = {"parts": {k: v["bytes"] for k, v in man["parts"].items()}}
        prev = None
        if previous:                                             # a published entry of the state, of the same size
            prev = self.tmp / "catalog.json"
            prev.write_text(json.dumps({"packs": [{"id": f"us-{st}", "pack_version": 202611140000, "parts": [
                {"name": k, "bytes": v["bytes"]} for k, v in man["parts"].items()]}]}))
        a = argparse.Namespace(previous_catalog=str(prev) if prev else None, store_release=None, allow_smaller=False)
        self.patch(weekly, "step", steps)
        quiet(weekly.checks, run, a)
        return run

    def test_typed_points_decide_and_the_derived_form_is_a_report(self):
        steps = FakeSteps(fail={"check-search-inputs-derived-pa"})
        run = self.checks(steps)
        self.assertTrue(run["checks_passed"])
        self.assertEqual(run["checks"]["pa"]["search_inputs_derived"], {"ok": False, "decides": False})
        typed, derived = steps.cmds["check-search-inputs-pa"], steps.cmds["check-search-inputs-derived-pa"]
        self.assertEqual(typed[typed.index("--inside"):], ["--inside", "42.1292,-80.0851", "--near", "41.4993,-81.6944"])
        self.assertEqual(derived[-1], "--derive")
        self.assertNotIn("--inside", derived)
        with self.assertRaises(SystemExit):                       # the typed check decides
            self.checks(FakeSteps(fail={"check-search-inputs-pa"}))

    def test_a_state_without_typed_points_gets_derived_ones(self):
        steps = FakeSteps()
        run = self.checks(steps, "de")
        cmd = steps.cmds["check-search-inputs-de"]
        self.assertEqual((cmd[-1], "--inside" in cmd), ("--derive", False))
        self.assertNotIn("check-search-inputs-derived-de", steps.calls)
        self.assertNotIn("search_inputs_derived", run["checks"]["de"])
        with self.assertRaises(SystemExit):
            self.checks(FakeSteps(fail={"check-search-inputs-de"}), "de")

    def test_routes_with_generated_trips_and_the_state_check(self):
        steps = FakeSteps()
        report = self.tmp / "routing-report.json"
        report.write_text('{"graph_build": "test"}')
        run = self.checks(steps, run={"routing_pack": {"report": weekly.repo_arg(report)}})
        pack, rp = weekly.OUT / "packs" / "us-pa", weekly.repo_arg
        self.assertEqual(steps.cmds["check-routes-pa"][1:], [
            "build/check_routes.py", str(pack), "pa", "--generated-from", str(pack / "search.sqlite"),
            "--out", str(weekly.OUT / "checks" / "routes-pa.json")])
        cmd = steps.cmds["check-state-pa"]                        # paths from the repository's root
        self.assertEqual(cmd[1:], [
            "build/check_state.py", "--table", "../packbuilder/states/states.json", "--state", "pa", "--pack", rp(pack),
            "--search-db", rp(pack / "search.sqlite"), "--addresses-db", rp(pack / "addresses.sqlite"),
            "--routing-report", rp(report), "--out", rp(weekly.OUT / "checks" / "state-pa.json")])
        self.assertFalse(any(os.path.isabs(c) for c in cmd[1:]))
        self.assertEqual(run["checks"]["pa"]["state"]["routing_tiles_by_level"], {"0": 1, "1": 4, "2": 60})
        steps = FakeSteps()
        self.checks(steps)                                        # no routing report: the option is left out
        self.assertNotIn("--routing-report", steps.cmds["check-state-pa"])

    def test_a_state_report_not_in_its_form_fails(self):
        for bad in ([1, 2], {"ok": True, "failed": [], "skipped": [], "checks": ["routing_levels"]},
                    {"ok": True, "failed": "none", "skipped": [], "checks": []}):
            class Odd(FakeSteps):
                def run(self, name, script, args):
                    if script.endswith("build/check_state.py"):
                        (Path(weekly.REPO) / args[args.index("--out") + 1]).write_text(json.dumps(bad))
                        return 0
                    return super().run(name, script, args)
            with self.assertRaises(SystemExit):
                self.checks(Odd(), previous=True)
            self.assertIn("not in its form", self.run_json()["checks"]["pa"]["state"]["why"])

    def test_a_skipped_check_fails_a_first_publish_only(self):
        with self.assertRaises(SystemExit):
            self.checks(FakeSteps(state_skipped=["routing_graph_build"]))
        r = self.run_json()["checks"]["pa"]
        self.assertTrue(r["first_publish"])
        self.assertFalse(r["state"]["ok"])
        self.assertIn("routing_graph_build was skipped", r["state"]["why"])
        run = self.checks(FakeSteps(state_skipped=["routing_graph_build"]), previous=True)
        self.assertTrue(run["checks_passed"])
        self.assertFalse(run["checks"]["pa"]["first_publish"])

    def test_a_first_publish_needs_the_generated_trips(self):
        class NoGenerated(FakeSteps):
            def run(self, name, script, args):
                if script.endswith("build/check_routes.py"):
                    Path(args[args.index("--out") + 1]).parent.mkdir(parents=True, exist_ok=True)
                    Path(args[args.index("--out") + 1]).write_text(json.dumps({"summary": {"ok": True}}))
                    return 0
                return super().run(name, script, args)
        with self.assertRaises(SystemExit):
            self.checks(NoGenerated())
        self.assertIn("generated trips", self.run_json()["checks"]["pa"]["routes"]["why"])
        self.assertTrue(self.checks(NoGenerated(), previous=True)["checks_passed"])

    def test_a_state_check_without_its_report_fails(self):
        with self.assertRaises(SystemExit):
            self.checks(FakeSteps(missing={"check-state-pa"}), previous=True)
        self.assertIn("left no report", self.run_json()["checks"]["pa"]["state"]["why"])


# ==================================================================== the routing job
class FakeRoutingBuilder:
    """packbuilder/routing/build.py one step at a time, as the routing job calls it through step(): the
    graph's input after "inputs", tiles after "tiles", per state a pack (or a failed cut) and the report
    after "packs", the pair check after "pairs". A step in `hang` is the real step running a command that
    sleeps, under the time limit it was given; one in `fail` exits 1. With packs_exit the packs step exits
    with it whatever was cut. Records which files data/osm/ holds as each step starts."""

    def __init__(self, fail_cut=(), hang=(), fail=(), packs_exit=None):
        self.calls, self.fail_cut, self.hang, self.fail, self.present = [], set(fail_cut), set(hang), set(fail), {}
        self.packs_exit = packs_exit

    @staticmethod
    def graph_name(sts):
        return "-".join(sts) if len(sts) <= 3 else f"us{len(sts)}"

    def __call__(self, run, name, cmd, env=None, check=True, time_limit_s=None, kill=None):
        self.calls.append({"name": name, "cmd": [str(c) for c in cmd], "env": dict(env or {}),
                           "time_limit_s": time_limit_s, "kill": kill})
        self.present[name] = sorted(p.name for p in (weekly.DATA / "osm").iterdir())
        if name in self.hang:
            return REAL_STEP(run, name, SLEEPER, env, check, time_limit_s, kill)
        sts, snap = env["BEAMLINE_ROUTING_STATES"].split(","), env["BEAMLINE_SNAPSHOT"]
        routing, rc = weekly.DATA / "routing", 0
        if name in self.fail:
            rc = 1
        elif name == "routing-inputs":
            (routing / "osm").mkdir(parents=True, exist_ok=True)
            (routing / "osm" / f"{self.graph_name(sts)}-{snap}.osm.pbf").write_bytes(b"made-up graph input")
        elif name == "routing-tiles":
            (routing / "build" / "valhalla_tiles" / "2").mkdir(parents=True, exist_ok=True)
            (routing / "build" / "valhalla_tiles" / "2" / "0.gph").write_bytes(b"tile")
            (routing / "build" / "valhalla_tiles.tar").write_bytes(b"tiles")
        elif name == "routing-packs":
            states = {}
            for st in sts:
                if st in self.fail_cut:
                    states[st] = {"cut": "failed", "seconds": 1.0, "error": f"made-up failure of {st}"}
                    continue
                (routing / "packs" / st).mkdir(parents=True, exist_ok=True)
                (routing / "packs" / st / "manifest.json").write_text(json.dumps({"state": st}))
                (routing / "packs" / st / f"routing-{st}-{snap}.tar").write_bytes(b"made-up pack")
                states[st] = {"cut": "ok", "seconds": 2.0, "tiles": 3, "tar_bytes": 12,
                              "levels": {"0": {"tiles": 1, "bytes": 4}}}
            graph = self.graph_name(sts)
            cut = any(s["cut"] == "ok" for s in states.values())
            (routing / "packs").mkdir(parents=True, exist_ok=True)
            (routing / "packs" / "report.json").write_text(json.dumps({
                "format": "beamline-routing-build-report/1", "snapshot": snap, "graph_name": graph,
                "graph_build": f"{snap}-{graph}-v3.9.1-b1" if cut else None, "states": states,
                "shared_tiles": [{"states": sts[:2], "tiles": 4, "bytes": 9, "identical": True}] if len(sts) > 1 else []}))
            rc = (0 if cut else 1) if self.packs_exit is None else self.packs_exit
        elif name == "routing-pairs" and len(sts) > 1:              # one state: nothing, no pair_check
            p = routing / "packs" / "report.json"
            rep = json.loads(p.read_text())
            rep["pair_check"] = [{"states": sts[:2], "result": "routed", "detail": "12.3 km, 11 min"}]
            p.write_text(json.dumps(rep))
        run.setdefault("steps", {})[name] = {"returncode": rc, "wall_s": 0.1, "peak_rss_mb": 5}
        return rc


class RoutingCommand(WeeklyTest):
    def setUp(self):
        super().setUp()
        self.patch(weekly, "REPO", self.tmp)
        self.patch(weekly, "CONFIG", json.loads(json.dumps(weekly.CONFIG)))
        # the routing settings these tests rest on, whatever config.json says (a test turns the group on)
        weekly.CONFIG["routing"].update(shards=8, threads=4, memory_max=None)
        self.hand = HandedOver(self.tmp / "in" / "extracts")
        self.patch(weekly, "osm_timestamp", self.hand.osm_timestamp)
        # the store keeps the timezone file the routing builder needs
        item = next(it for it in weekly.CONFIG["inputs"]["items"] if it["name"] == "routing-timezones.zip")
        self.tz = weekly.REPO / item["path"]
        self.tz.parent.mkdir(parents=True)
        self.tz.write_bytes(b"made-up time zones")
        self.qrank = weekly.REPO / "data/map/work/data/sources/qrank.csv.gz"   # a shared item of another builder
        self.qrank.parent.mkdir(parents=True)
        self.qrank.write_bytes(b"made-up ranks")
        self.store = self.tmp / "store"
        fill_store(weekly.Store(str(self.store), None))
        self.tz.unlink()
        self.qrank.unlink()
        self.out = self.tmp / "data" / "routing" / "out"

    def routing(self, states: str, builder: FakeRoutingBuilder | None = None, out=None) -> FakeRoutingBuilder:
        builder = builder or FakeRoutingBuilder()
        self.patch(weekly, "step", builder)
        quiet(weekly.cmd_routing, argparse.Namespace(extracts_from=str(self.hand.folder), states=states,
                                                     out=str(out or self.out), store=str(self.store), store_release=None))
        return builder

    def report(self) -> dict:
        return json.loads((weekly.OUT / "routing-report.json").read_text(encoding="utf-8"))

    def test_the_steps_their_order_and_environment(self):
        for st in ("pa", "oh", "ca"):
            self.hand.add(st)
        b = self.routing("pa,oh,ca")
        self.assertEqual([c["name"] for c in b.calls], [f"routing-{n}" for n in (
            "timezones", "config", "boundaries", "admins", "inputs", "tiles", "packs", "pairs")])  # downloads first
        for c in b.calls:
            self.assertEqual(c["cmd"], [weekly.py("routing"), "packbuilder/routing/build.py", c["name"][len("routing-"):]])
            self.assertEqual(c["env"], {"BEAMLINE_ROUTING_STATES": "pa,oh,ca", "BEAMLINE_SNAPSHOT": "261129",
                                        "BEAMLINE_THREADS": "4", "BEAMLINE_ROUTING_MAP_TIME": HEADER_TIME,
                                        "PYTHONUTF8": "1"})
            self.assertTrue(0 < c["time_limit_s"] <= weekly.ROUTING_DEADLINE_S)
            self.assertIsNone(c["kill"])                         # no memory group: "memory_max" null (setUp)
        self.assertEqual(self.tz.read_bytes(), b"made-up time zones")    # restored from the store
        self.assertFalse(self.qrank.exists())                    # the store's other items are not this job's
        r = self.report()
        self.assertEqual((r["ok"], r["map_time"], r["snapshot"], r["graph_build"], r["left_out"]),
                         (True, HEADER_TIME, "261129", "261129-pa-oh-ca-v3.9.1-b1", {}))
        self.assertEqual(r["pair_check"], [{"states": ["pa", "oh"], "result": "routed", "detail": "12.3 km, 11 min"}])
        self.assertEqual(sorted(r["steps"]), sorted(weekly.ROUTING_STEPS))
        self.assertIsInstance(r["min_free_disk_mb"], int)

    def test_several_states_their_extracts_are_deleted_after_the_inputs_step(self):
        for st in ("pa", "oh"):
            self.hand.add(st)
        b = self.routing("pa,oh")
        self.assertEqual(b.present["routing-inputs"], [
            "ohio-261129.osm.pbf", "ohio-261129.osm.pbf.md5", "ohio.poly", "pennsylvania-261129.osm.pbf",
            "pennsylvania-261129.osm.pbf.md5", "pennsylvania.poly"])  # the builder merges them in this step
        self.assertEqual(b.present["routing-tiles"], ["ohio.poly", "pennsylvania.poly"])       # the .poly files stay
        routing = weekly.DATA / "routing"                         # the usual work files are gone after the build
        for p in ("build/valhalla_tiles", "build/valhalla_tiles.tar", "osm/pa-oh-261129.osm.pbf"):
            self.assertFalse((routing / p).exists(), p)

    def test_one_state_keeps_its_extract(self):
        blob = self.hand.add("pa")
        b = self.routing("pa")
        self.assertEqual(b.calls[0]["env"]["BEAMLINE_ROUTING_STATES"], "pa")
        self.assertEqual((weekly.DATA / "osm" / "pennsylvania-261129.osm.pbf").read_bytes(), blob)
        self.assertEqual(b.present["routing-pairs"][0], "pennsylvania-261129.osm.pbf")
        r = self.report()
        self.assertEqual((r["graph_build"], r["pair_check"], r["shared_tiles"]), ("261129-pa-v3.9.1-b1", [], []))
        self.assertFalse((weekly.DATA / "routing" / "osm" / "pa-261129.osm.pbf").exists())

    def test_the_work_files_follow_the_builders_graph_name(self):
        sts = ["pa", "oh", "ca", "de"]
        self.assertEqual(weekly.routing_work_files("261129", sts[:2])[-1],
                         weekly.DATA / "routing" / "osm" / "pa-oh-261129.osm.pbf")     # no report: today's name
        rep = weekly.DATA / "routing" / "packs" / "report.json"
        rep.parent.mkdir(parents=True)
        rep.write_text(json.dumps({"graph_name": "us4"}))
        self.assertEqual(weekly.routing_work_files("261129", sts)[-1],
                         weekly.DATA / "routing" / "osm" / "us4-261129.osm.pbf")
        outside = self.tmp / "escape-261129.osm.pbf"                # data/routing/osm/../../../escape-...
        outside.write_bytes(b"not the build's")
        for name in ("../../../escape", "US4", "", 4, None):
            rep.write_text(json.dumps({"graph_name": name}))
            self.assertEqual(weekly.routing_work_files("261129", sts)[-1],
                             weekly.DATA / "routing" / "osm" / "pa-oh-ca-de-261129.osm.pbf", name)
        rep.write_text(json.dumps({"graph_name": "../../../escape"}))
        weekly.remove(*weekly.routing_work_files("261129", sts))
        self.assertTrue(outside.exists())

    def test_an_earlier_builds_report_is_never_read(self):
        old = weekly.DATA / "routing" / "packs" / "report.json"
        old.parent.mkdir(parents=True)
        old.write_text(json.dumps({"graph_build": "201101-old", "states": {"pa": {"cut": "ok"}}}))
        self.hand.add("pa")
        with self.assertRaises(SystemExit):
            self.routing("pa", FakeRoutingBuilder(fail={"routing-config"}))
        r = self.report()
        self.assertEqual((r["graph_build"], r["states"]), (None, {}))

    def test_the_shard_folders_and_both_reports(self):
        weekly.CONFIG["routing"]["shards"] = 2
        for st in ("pa", "oh", "ca"):
            self.hand.add(st)
        self.routing("pa,oh,ca")
        self.assertEqual(sorted(p.relative_to(self.out).as_posix() for p in self.out.rglob("*") if p.is_file()), [
            "0/ca/manifest.json", "0/ca/routing-ca-261129.tar", "0/pa/manifest.json", "0/pa/routing-pa-261129.tar",
            "0/routing-report.json", "1/oh/manifest.json", "1/oh/routing-oh-261129.tar", "1/routing-report.json"])
        text = (weekly.OUT / "routing-report.json").read_text(encoding="utf-8")
        for k in ("0", "1"):                                      # beside the packs, for the state jobs
            self.assertEqual((self.out / k / "routing-report.json").read_text(encoding="utf-8"), text)
        r = self.report()
        self.assertEqual(r["shards"], {"0": ["pa", "ca"], "1": ["oh"]})
        self.assertEqual({st: s["rshard"] for st, s in r["states"].items()}, {"pa": 0, "oh": 1, "ca": 0})
        self.assertEqual(r["states"]["pa"]["tiles"], 3)
        self.assertFalse((weekly.DATA / "routing" / "packs" / "pa").exists())   # moved

    def test_one_map_time(self):
        self.assertEqual(weekly.one_map_time({"pa": HEADER_TIME, "oh": HEADER_TIME}), HEADER_TIME)
        self.assertEqual(weekly.one_map_time({"pa": HEADER_TIME, "oh": LATER_TIME, "ca": HEADER_TIME}), HEADER_TIME)
        self.assertEqual(weekly.one_map_time({"pa": HEADER_TIME, "oh": LATER_TIME}), LATER_TIME)   # a tie: the latest
        self.assertEqual(weekly.one_map_time({"pa": LATER_TIME, "oh": HEADER_TIME}), LATER_TIME)

    def test_a_state_with_another_map_time_is_left_out_and_named(self):
        self.hand.add("pa")
        self.hand.add("oh", LATER_TIME)
        self.hand.add("ca")
        b = self.routing("pa,oh,ca")
        self.assertEqual(b.calls[0]["env"]["BEAMLINE_ROUTING_STATES"], "pa,ca")
        r = self.report()
        self.assertEqual((r["map_time"], r["states_built"], list(r["left_out"])), (HEADER_TIME, ["pa", "ca"], ["oh"]))
        self.assertIn(LATER_TIME, r["left_out"]["oh"])
        self.assertEqual(r["shards"], {"0": ["pa"], "2": ["ca"]})  # the place in --states as given: ca stays 2
        self.assertFalse(list(self.out.glob("*/oh")))
        self.assertTrue((self.hand.folder / "extract-oh").is_dir())   # never placed for the builder

    def test_a_tie_of_map_times_takes_the_latest(self):
        self.hand.add("pa")
        self.hand.add("oh", LATER_TIME)
        b = self.routing("pa,oh")
        self.assertEqual((b.calls[0]["env"]["BEAMLINE_ROUTING_STATES"], b.calls[0]["env"]["BEAMLINE_ROUTING_MAP_TIME"]),
                         ("oh", LATER_TIME))
        self.assertEqual(list(self.report()["left_out"]), ["pa"])

    def test_a_missing_or_damaged_extract_is_left_out(self):
        self.hand.add("pa")
        self.hand.add("ca", md5_ok=False)
        b = self.routing("pa,oh,ca")
        r = self.report()
        self.assertEqual((r["states_built"], sorted(r["left_out"])), (["pa"], ["ca", "oh"]))
        self.assertIn("no folder extract-oh", r["left_out"]["oh"])
        self.assertIn("does not match its .md5", r["left_out"]["ca"])
        self.assertEqual(b.calls[0]["env"]["BEAMLINE_ROUTING_STATES"], "pa")

    def test_no_usable_extract_builds_nothing(self):
        with self.assertRaises(SystemExit) as cm:
            self.routing("pa,oh")
        self.assertIn("no state has a usable extract", str(cm.exception))
        r = self.report()
        self.assertEqual((r["ok"], sorted(r["left_out"]), r["steps"]), (False, ["oh", "pa"], {}))

    def test_a_failed_cut_of_three(self):
        for st in ("pa", "oh", "ca"):
            self.hand.add(st)
        self.routing("pa,oh,ca", FakeRoutingBuilder(fail_cut={"oh"}))
        r = self.report()
        self.assertTrue(r["ok"])
        self.assertEqual(r["failed_cuts"], {"oh": "made-up failure of oh"})
        self.assertEqual(r["shards"], {"0": ["pa"], "2": ["ca"]})
        self.assertNotIn("rshard", r["states"]["oh"])
        self.assertFalse(list(self.out.glob("*/oh")))

    def test_a_failed_step_says_why_in_the_jobs_log_and_in_the_report(self):
        self.hand.add("pa")

        class Said(FakeRoutingBuilder):
            def __call__(self, run, name, *a, **kw):
                weekly.LOGS.mkdir(parents=True, exist_ok=True)
                (weekly.LOGS / f"{name}.log").write_text(          # as build.py writes it: the tool's log behind bars
                    "$ made up\nthe end of a/tool.log:\n   | HTTP Error 503: made up\n   | \nboundary fetch failed\n")
                return super().__call__(run, name, *a, **kw)
        printed = io.StringIO()
        with contextlib.redirect_stdout(printed), self.assertRaises(SystemExit):
            self.patch(weekly, "step", Said(fail={"routing-boundaries"}))
            weekly.cmd_routing(argparse.Namespace(extracts_from=str(self.hand.folder), states="pa", out=str(self.out),
                                                  store=str(self.store), store_release=None))
        self.assertIn("   |    | HTTP Error 503: made up\n   |    | \n   | boundary fetch failed\n", printed.getvalue())
        r = self.report()
        self.assertTrue(r["error"].endswith("log data/out/logs/routing-boundaries.log ends with: "
                                            "HTTP Error 503: made up | boundary fetch failed"), r["error"])
        self.assertNotIn("inputs", r["steps"])                    # the long preparation had not begun

    def test_a_failed_pair_check_keeps_the_packs(self):
        for st in ("pa", "oh"):
            self.hand.add(st)
        self.routing("pa,oh", FakeRoutingBuilder(fail={"routing-pairs"}))
        r = self.report()
        self.assertEqual((r["ok"], r["shards"], r["pair_check"], r["steps"]["pairs"]["returncode"]),
                         (True, {"0": ["pa"], "1": ["oh"]}, [], 1))

    def test_no_pack_cut_at_all(self):
        for st in ("pa", "oh", "ca"):
            self.hand.add(st)
        with self.assertRaises(SystemExit) as cm:
            self.routing("pa,oh,ca", FakeRoutingBuilder(fail_cut={"pa", "oh", "ca"}))
        self.assertIn("step packs failed", str(cm.exception))
        r = self.report()
        self.assertEqual((r["ok"], sorted(r["failed_cuts"]), r["shards"]), (False, ["ca", "oh", "pa"], {}))
        self.assertNotIn("pairs", r["steps"])
        self.assertFalse(self.out.exists())

    def test_the_deadline_stops_the_build_and_writes_the_report(self):
        self.patch(weekly, "ROUTING_DEADLINE_S", 2)
        for st in ("pa", "oh"):
            self.hand.add(st)
        shown = []
        self.patch(weekly, "show_log", shown.append)
        t0 = time.time()
        b = FakeRoutingBuilder(hang={"routing-tiles"})
        with self.assertRaises(SystemExit) as cm:
            self.routing("pa,oh", b)
        self.assertLess(time.time() - t0, 60)
        self.assertEqual(shown, ["routing-tiles"])                # how far it came, in the job's log
        self.assertIn("deadline", str(cm.exception))
        self.assertEqual(b.calls[-1]["name"], "routing-tiles")    # nothing after it was started
        r = self.report()
        self.assertEqual((r["ok"], r["stopped"]), (False, "deadline"))
        self.assertTrue(r["steps"]["tiles"]["timed_out"])
        self.patch(weekly, "ROUTING_DEADLINE_S", 0)              # passed before the first step
        shutil.rmtree(self.hand.folder)
        for st in ("pa", "oh"):
            self.hand.add(st)
        b = FakeRoutingBuilder()
        with self.assertRaises(SystemExit):
            self.routing("pa,oh", b)
        self.assertEqual((b.calls, self.report()["stopped"]), ([], "deadline"))

    class InGroup(FakeRoutingBuilder):
        """The routing builder in its memory group: each launcher recorded; a group starts (and writes its
        numbers, with oom_kill) unless its launcher carries a property in `refused` (then it ends without
        them, exit 1, after 0.2 s or the seconds refused gives for that property, its log written as
        step() writes it); a step in `fail` exits 1 in a group that started."""

        def __init__(self, refused=(), fail=(), oom_kill=0):
            super().__init__(fail=fail)
            self.groups, self.oom_kill = [], oom_kill
            self.refused = refused if isinstance(refused, dict) else {p: 0.2 for p in refused}

        def __call__(self, run, name, cmd, env=None, check=True, time_limit_s=None, kill=None):
            cmd = [str(c) for c in cmd]
            launcher = cmd[:cmd.index("sh")]
            inner = cmd[cmd.index("env") + 1:]
            pairs = dict(x.split("=", 1) for x in inner if "=" in x and not x.startswith("/"))
            self.groups.append((name, launcher, pairs, inner[-3:], kill))
            wall = next((w for p, w in self.refused.items() if p in launcher), None)
            if wall is not None:
                weekly.LOGS.mkdir(parents=True, exist_ok=True)
                (weekly.LOGS / f"{name}.log").write_text(f"made-up log of {' '.join(launcher[-4:])}\n")
                run.setdefault("steps", {})[name] = {"returncode": 1, "wall_s": wall, "peak_rss_mb": 5}
                return 1
            Path(cmd[cmd.index(weekly.GROUP_WRAPPER) + 2]).write_text(
                f"returncode 0\nmemory.peak 2147483648\nmemory.swap.peak 1048576\noom_kill {self.oom_kill}\n")
            return super().__call__(run, name, inner[-3:], {k: v for k, v in pairs.items() if k.startswith("BEAMLINE")},
                                    check, time_limit_s, kill)

    def test_a_memory_group_per_step_when_configured(self):
        weekly.CONFIG["routing"]["memory_max"] = "13G"
        self.hand.add("pa")
        b = self.routing("pa", self.InGroup())
        name, launcher, pairs, builder, kill = b.groups[0]
        self.assertEqual(launcher[:4], ["sudo", "-n", "systemd-run", "--scope"])
        self.assertEqual(launcher[-4:], ["-p", "MemoryMax=13G", "-p", "OOMPolicy=continue"])
        self.assertIn(f"--uid={os.getuid()}", launcher)                 # the step runs as this user, not root
        self.assertIn(f"--gid={os.getgid()}", launcher)
        self.assertIn(f"--unit={weekly.GROUP_UNIT}-{os.getpid()}-timezones", launcher)  # the name Sampler looks for
        self.assertEqual((pairs["BEAMLINE_ROUTING_STATES"], pairs["BEAMLINE_THREADS"]), ("pa", "4"))
        self.assertEqual(builder, [weekly.py("routing"), "packbuilder/routing/build.py", "timezones"])
        self.assertTrue(callable(kill))
        self.assertEqual(len(b.groups), len(weekly.ROUTING_STEPS))                  # each step once
        got = self.report()["steps"]["inputs"]
        self.assertEqual((got["group_peak_mb"], got["group_swap_peak_mb"], got["oom_kill"], got["memory_group"]),
                         (2048, 1, 0, "with OOMPolicy"))
        self.assertEqual(self.report()["memory_group"], "with OOMPolicy")

    def test_a_group_refused_with_oompolicy_runs_without_it(self):
        weekly.CONFIG["routing"]["memory_max"] = "13G"
        self.hand.add("pa")
        b = self.routing("pa", self.InGroup(refused={"OOMPolicy=continue"}))
        forms = [(name, "OOMPolicy=continue" in launcher) for name, launcher, *_ in b.groups]
        self.assertEqual(forms[:2], [("routing-timezones", True), ("routing-timezones", False)])  # once more, without
        self.assertEqual(forms[2:], [(f"routing-{n}", False) for n in weekly.ROUTING_STEPS[1:]])  # then without
        self.assertTrue(all("MemoryMax=13G" in launcher for _, launcher, *_ in b.groups))
        r = self.report()
        self.assertEqual((r["ok"], r["memory_group"]), (True, "without OOMPolicy"))
        self.assertEqual({s["memory_group"] for s in r["steps"].values()}, {"without OOMPolicy"})
        self.assertIn("OOMPolicy=continue", (weekly.LOGS / "routing-timezones.first.log").read_text())  # its log kept

    def test_a_group_that_ran_a_minute_is_not_tried_again(self):
        weekly.CONFIG["routing"]["memory_max"] = "13G"
        self.hand.add("pa")
        b = self.InGroup(refused={"MemoryMax=13G": weekly.GROUP_START_S})       # it started: no numbers, a minute
        with self.assertRaises(SystemExit) as cm:
            self.routing("pa", b)
        self.assertEqual(len(b.groups), 1)
        self.assertIn("the routing build's step timezones failed (exit 1): it ended without its memory group's numbers; "
                      "log", str(cm.exception))
        self.assertNotIn("did not start", str(cm.exception))

    def test_a_step_that_ran_without_oompolicy_and_left_no_numbers_likely_ran_out_of_memory(self):
        weekly.CONFIG["routing"]["memory_max"] = "13G"
        self.hand.add("pa")
        b = self.InGroup(refused={"OOMPolicy=continue": 0.2, "MemoryMax=13G": 75})
        with self.assertRaises(SystemExit) as cm:
            self.routing("pa", b)
        self.assertEqual(len(b.groups), 2)
        self.assertIn("it ended without its memory group's numbers; without OOMPolicy=continue a step that runs out "
                      "of memory is ended whole, so running out of memory is the likely reason", str(cm.exception))

    def test_a_builder_that_fails_at_once_in_a_group_that_started_runs_once(self):
        weekly.CONFIG["routing"]["memory_max"] = "13G"
        self.hand.add("pa")
        b = self.InGroup(fail={"routing-timezones"}, oom_kill=1)
        with self.assertRaises(SystemExit) as cm:
            self.routing("pa", b)
        self.assertEqual([n for n, *_ in b.groups], ["routing-timezones"])
        self.assertIn("the routing build's step timezones failed (exit 1, stopped for memory); log", str(cm.exception))
        self.assertEqual(self.report()["steps"]["timezones"]["oom_kill"], 1)

    def test_the_deadline_is_300_minutes(self):
        self.assertEqual(weekly.ROUTING_DEADLINE_S, 300 * 60)

    def test_an_out_folder_that_is_not_its_own_is_refused_before_anything_is_touched(self):
        data = weekly.DATA
        (data / "osm").mkdir(parents=True)
        build = self.tmp / "build"                                # e.g. the repository's build/ folder
        build.mkdir()
        (build / "config.json").write_text("{}")
        self.hand.add("pa")
        for bad in (build, self.tmp, data, data / "osm", self.hand.folder):
            with self.assertRaises(SystemExit) as cm:
                self.routing("pa", out=bad)
            self.assertIn("give a folder of its own inside data/", str(cm.exception))
        self.assertTrue((build / "config.json").is_file())
        self.assertTrue((self.hand.folder / "extract-pa").is_dir())
        self.assertFalse((weekly.OUT / "routing-report.json").exists())   # nothing was started
        inner = data / "in" / "extracts"                          # extracts and store kept inside data/
        for folder, out in ((inner, inner), (inner, data / "in"), (self.store, self.store)):
            with self.assertRaises(SystemExit):
                weekly.emptied_out(str(out), folder)
        self.assertEqual(weekly.emptied_out(str(self.out), self.hand.folder, self.store), self.out)

    def test_invalid_states_still_write_the_report(self):
        self.hand.add("pa")
        for states, why in (("pa,pa", "repeated"), ("pa,xx", "['xx']"), (" , ", "once")):
            self.out.mkdir(parents=True, exist_ok=True)
            with self.assertRaises(SystemExit) as cm:
                self.routing(states)
            self.assertIn(why, str(cm.exception))
            r = self.report()
            self.assertEqual((r["ok"], r["steps"]), (False, {}))
            self.assertIn("--states", r["error"])
            self.assertFalse(self.out.exists())                   # emptied, as by every run

    def test_an_error_text_leaves_out_the_repositorys_path(self):
        self.hand.add("pa")

        def broken(run, store, its=None):
            raise OSError(f"[Errno 5] cannot read {weekly.REPO / 'data' / 'store-tmp' / 'inputs.json'}")
        self.patch(weekly, "restore_inputs", broken)
        with self.assertRaises(OSError):
            self.routing("pa")
        err = self.report()["error"]
        self.assertNotIn(str(weekly.REPO), err)
        self.assertIn("cannot read data/store-tmp/inputs.json", err)

    def test_a_malformed_entry_of_the_builders_report(self):
        for st in ("pa", "oh"):
            self.hand.add(st)

        class Odd(FakeRoutingBuilder):
            def __call__(self, run, name, cmd, env=None, check=True, time_limit_s=None, kill=None):
                rc = super().__call__(run, name, cmd, env, check, time_limit_s, kill)
                if name == "routing-packs":
                    p = weekly.DATA / "routing" / "packs" / "report.json"
                    rep = json.loads(p.read_text())
                    rep["states"]["pa"] = "made up"
                    p.write_text(json.dumps(rep))
                return rc
        self.routing("pa,oh", Odd())
        r = self.report()
        self.assertEqual((r["ok"], r["shards"]), (True, {"1": ["oh"]}))
        self.assertIn("not an object", r["failed_cuts"]["pa"])
        self.assertEqual(r["states"]["pa"]["cut"], "failed")

    def test_no_state_cut_fails_also_when_the_packs_step_exits_0(self):
        for st in ("pa", "oh"):
            self.hand.add(st)
        with self.assertRaises(SystemExit) as cm:
            self.routing("pa,oh", FakeRoutingBuilder(fail_cut={"pa", "oh"}, packs_exit=0))
        self.assertIn("cut no state's pack", str(cm.exception))
        self.assertEqual((self.report()["ok"], self.report()["shards"]), (False, {}))

    def test_the_shard_reports_are_written_also_when_the_command_fails_after_the_cut(self):
        for st in ("pa", "oh"):
            self.hand.add(st)

        def broken(snap, graph_states):
            raise OSError("made-up failure of the clean-up")
        self.patch(weekly, "routing_work_files", broken)
        with self.assertRaises(OSError):
            self.routing("pa,oh")
        for k in ("0", "1"):
            r = json.loads((self.out / k / "routing-report.json").read_text())
            self.assertEqual((r["ok"], r["shards"]), (False, {"0": ["pa"], "1": ["oh"]}))
            self.assertIn("made-up failure of the clean-up", r["error"])

    # ---------------------------------------------------------------- the memory group
    def test_the_memory_group_gets_no_token(self):
        with mock.patch.dict(os.environ, {"GH_TOKEN": "made-up-token-1", "GITHUB_TOKEN": "made-up-token-2"}):
            cmd, _kill, _end = weekly.in_memory_group("inputs", ["python", "build.py", "inputs"],
                                                      {"BEAMLINE_SNAPSHOT": "261129"}, "13G")
        text = " ".join(cmd)
        for word in ("GH_TOKEN", "GITHUB_TOKEN", "made-up-token-1", "made-up-token-2"):
            self.assertNotIn(word, text)
        self.assertIn("BEAMLINE_SNAPSHOT=261129", cmd)

    def test_the_groups_kill_is_used_at_the_deadline(self):
        weekly.CONFIG["routing"]["memory_max"] = "13G"
        self.patch(weekly, "ROUTING_DEADLINE_S", 2)
        stopped = []
        self.patch(weekly, "stop_scope", stopped.append)          # sudo systemctl kill <unit>.scope
        self.hand.add("pa")
        with self.assertRaises(SystemExit) as cm:
            self.routing("pa", FakeRoutingBuilder(hang={"routing-inputs"}))
        self.assertIn("deadline", str(cm.exception))
        self.assertEqual(stopped, [f"beamline-routing-{os.getpid()}-inputs"])
        self.assertEqual(self.report()["stopped"], "deadline")

    def test_a_memory_group_that_did_not_start(self):
        weekly.CONFIG["routing"]["memory_max"] = "13G"
        self.hand.add("pa")
        b = self.InGroup(refused={"MemoryMax=13G"})                    # sudo or systemd refuses either form
        with self.assertRaises(SystemExit) as cm:
            self.routing("pa", b)
        self.assertIn("the routing build's step timezones failed (exit 1): its memory group did not start", str(cm.exception))
        self.assertIn("log data/out/logs/routing-timezones.log", str(cm.exception))
        self.assertEqual([("OOMPolicy=continue" in launcher, "MemoryMax=13G" in launcher) for _, launcher, *_ in b.groups],
                         [(True, True), (False, True)])               # never without a ceiling
        self.assertEqual(self.report()["steps"]["timezones"]["memory_group"], "without OOMPolicy")

# ==================================================================== the inputs job and --shared-inputs
class SharedInputs(WeeklyTest):
    """inputs: the shared items restored from a store folder, refreshed when the publisher has a newer file
    (a faked request and a faked fetch), the changed ones packed; then a state's run puts them in."""

    def setUp(self):
        super().setUp()
        self.patch(weekly, "REPO", self.tmp)
        self.patch(weekly, "now_utc", lambda: datetime(2026, 11, 30, 9, 17, tzinfo=timezone.utc))
        # the map sources only: the school list of the address check has its own tests (test_check_addresses.py)
        weekly.CONFIG["inputs"]["items"] = [it for it in weekly.CONFIG["inputs"]["items"] if it.get("fetch") != "school-list"]
        self.qrank = weekly.DATA / "map/work/data/sources/qrank.csv.gz"
        self.manifest = self.qrank.with_name("manifest.json")
        self.census = weekly.DATA / "map/work/data/census/states.zip"
        self.download = weekly.DATA / "addresses-pa/download/county.zip"
        for p, data in ((self.qrank, b"old ranks"), (self.census, b"made-up outlines"), (self.download, b"county")):
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_bytes(data)
        self.manifest.write_text(json.dumps({"qrank.csv.gz": {
            "url": "https://example.invalid/qrank.csv.gz", "downloaded_utc": "2026-10-01T00:00:00Z",
            "last_modified": "Thu, 01 Oct 2026 00:00:00 GMT"}}))
        self.store = weekly.Store(str(self.tmp / "store"), None)
        fill_store(self.store)
        shutil.rmtree(weekly.DATA)                               # a fresh machine
        self.last_modified = "Thu, 01 Oct 2026 00:00:00 GMT"
        self.patch(weekly, "head_last_modified", lambda url: self.last_modified)
        self.steps = []

        def step(run, name, cmd, env=None, check=True, time_limit_s=None, kill=None):
            self.steps.append(name)                              # fetch_sources.py --only qrank.csv.gz --force
            self.qrank.write_bytes(b"new ranks")
            m = json.loads(self.manifest.read_text())
            m["qrank.csv.gz"].update(downloaded_utc="2026-11-30T09:17:00Z", last_modified=self.last_modified)
            self.manifest.write_text(json.dumps(m))
            run.setdefault("steps", {})[name] = {"returncode": 0}
            return 0
        self.patch(weekly, "step", step)
        self.out = weekly.DATA / "out" / "shared"
        self.mapd(True)

    def mapd(self, ok: bool):
        weekly.MAPD_TOOL.mkdir(parents=True, exist_ok=True)
        (weekly.MAPD_TOOL / "mapd").write_bytes(b"made-up program")
        (weekly.MAPD_TOOL / "mapd.json").write_text("{}")
        weekly.COMMA_SETUP.write_text(json.dumps({"ok": ok} if ok else {"ok": False, "error": "go build failed"}))

    def inputs(self) -> dict:
        quiet(weekly.cmd_inputs, argparse.Namespace(store=str(self.tmp / "store"), store_release=None, out=str(self.out)))
        return json.loads((self.out / "shared-inputs.json").read_text())

    def test_something_refreshed(self):
        self.last_modified = "Sun, 29 Nov 2026 00:00:00 GMT"
        rec = self.inputs()
        self.assertEqual((rec["ok"], rec["refreshed"], self.steps), (True, ["qrank.csv.gz"], ["refresh-qrank.csv.gz"]))
        self.assertEqual(sorted(rec["assets"]), ["map-sources-manifest.json", "qrank.csv.gz"])
        self.assertEqual((self.out / "qrank.csv.gz").read_bytes(), b"new ranks")
        self.assertEqual(rec["assets"]["qrank.csv.gz"]["identity"], weekly.item_identity(
            next(it for it in weekly.shared_items() if it["name"] == "qrank.csv.gz"))[0])
        self.assertEqual(sorted(rec["restored"]), ["map-census.tar", "map-sources-manifest.json", "qrank.csv.gz"])
        self.assertFalse(self.download.exists())                 # a state's own inputs are not this job's
        self.assertEqual(rec["mapd"], {"ok": True, "files": ["mapd-tool/mapd", "mapd-tool/mapd.json"]})
        self.assertEqual((self.out / "mapd-tool" / "mapd").read_bytes(), b"made-up program")

    def test_nothing_refreshed(self):
        rec = self.inputs()
        self.assertEqual((rec["ok"], rec["refreshed"], rec["assets"], self.steps), (True, [], {}, []))
        self.assertEqual(sorted(p.name for p in self.out.iterdir()), ["mapd-tool", "shared-inputs.json"])

    def test_mapd_failed(self):
        self.mapd(False)
        rec = self.inputs()
        self.assertFalse(rec["mapd"]["ok"])
        self.assertIn("go build failed", rec["mapd"]["why"])
        self.assertFalse((self.out / "mapd-tool").exists())
        self.assertTrue(rec["ok"])                               # the inputs themselves are fine

    def test_the_record_is_written_when_the_store_fails(self):
        def broken(run, store, its=None):
            raise SystemExit("gh release view inputs failed")
        self.patch(weekly, "restore_inputs", broken)
        with self.assertRaises(SystemExit):
            self.inputs()
        rec = json.loads((self.out / "shared-inputs.json").read_text())
        self.assertEqual((rec["ok"], rec["error"]), (False, "gh release view inputs failed"))

    def state_job(self, folder):
        """restore_inputs, then the shared inputs, as a state's run does them on a fresh machine."""
        shutil.rmtree(weekly.DATA / "map", ignore_errors=True)
        run = {}
        quiet(weekly.restore_inputs, run, self.store)
        quiet(weekly.use_shared_inputs, run, folder)
        return run

    def test_run_puts_the_shared_inputs_over_the_stores(self):
        self.last_modified = "Sun, 29 Nov 2026 00:00:00 GMT"
        self.inputs()
        run = self.state_job(self.out)
        self.assertEqual(self.qrank.read_bytes(), b"new ranks")   # not the store's "old ranks"
        self.assertEqual(json.loads(self.manifest.read_text())["qrank.csv.gz"]["last_modified"], self.last_modified)
        self.assertEqual(run["shared_inputs"]["used"], ["map-sources-manifest.json", "qrank.csv.gz"])
        (self.out / "qrank.csv.gz").write_bytes(b"other bytes")   # not the item its record describes
        with self.assertRaises(SystemExit) as cm:
            self.state_job(self.out)
        self.assertIn("not the item its record describes", str(cm.exception))

    def test_a_failed_inputs_job_is_not_used(self):
        self.last_modified = "Sun, 29 Nov 2026 00:00:00 GMT"
        self.inputs()
        rec_p = self.out / "shared-inputs.json"
        rec = json.loads(rec_p.read_text())
        rec.update(ok=False, error="made-up failure")
        rec_p.write_text(json.dumps(rec))
        run = self.state_job(self.out)
        self.assertEqual(self.qrank.read_bytes(), b"old ranks")    # the store's copy
        self.assertEqual(run["shared_inputs"]["used"], [])
        self.assertIn("the inputs job failed (made-up failure)", run["shared_inputs"]["note"])

    def damage(self, name, data: bytes) -> None:
        """The store's copy of an item is another one than its index describes, on a fresh machine."""
        (self.tmp / "store" / name).write_bytes(data)
        shutil.rmtree(weekly.DATA / "map", ignore_errors=True)

    def test_a_kept_input_unlike_its_index_record_is_not_used(self):
        census = "map-census.tar"
        whole = (self.tmp / "store" / census).read_bytes()
        cases = (("qrank.csv.gz", b"cut short", self.qrank), (census, whole[:700], self.census),
                 (census, whole.replace(b"made-up", b"MADE-up"), self.census))
        for name, data, file in cases:
            with self.subTest(name):
                good = (self.tmp / "store" / name).read_bytes()
                self.damage(name, data)
                run = {}
                with contextlib.redirect_stdout(io.StringIO()) as said:
                    idx = weekly.restore_inputs(run, self.store)
                self.assertFalse(file.exists())
                self.assertEqual(run["inputs_damaged"], [name])
                self.assertNotIn(name, run["inputs_restored"])
                self.assertNotIn(name, idx["assets"])            # so a copy fetched again is saved over it
                self.assertIn(f"WARNING: the kept {name} is not the one its record describes", said.getvalue())
                (self.tmp / "store" / name).write_bytes(good)

    def test_the_inputs_job_fetches_a_damaged_map_source_again_and_hands_it_on(self):
        self.damage("qrank.csv.gz", b"cut short")
        rec = self.inputs()
        self.assertEqual(self.steps, ["refetch-map-sources"])
        self.assertEqual((rec["ok"], rec["refreshed"]), (True, ["qrank.csv.gz"]))
        self.assertEqual((self.out / "qrank.csv.gz").read_bytes(), b"new ranks")
        self.assertIn("qrank.csv.gz", rec["assets"])

    def test_a_damaged_map_source_that_cannot_be_fetched_is_said(self):
        self.damage("qrank.csv.gz", b"cut short")
        self.patch(weekly, "step", lambda *a, **k: 1)
        rec = self.inputs()
        self.assertEqual((rec["ok"], rec["refreshed"], rec["assets"]), (True, [], {}))
        self.assertIn("qrank.csv.gz (damaged in the store and not fetched", rec["kept"][0])

    def refuse(self, before=lambda: None):
        """The fetch of the map sources does before(), then ends with an error, its reason last in its log.
        The step is the real one with a stand-in program."""
        said = "qrank.csv.gz: download refused, not a gzip file: the file already there is kept"

        def step(run, name, cmd, env=None, check=True, time_limit_s=None, kill=None):
            before()
            return REAL_STEP(run, name, [sys.executable, "-c", f"print('download'); raise SystemExit({said!r})"],
                             check=check)
        self.patch(weekly, "step", step)
        return said

    def inputs_said(self) -> tuple[dict, str]:
        """The inputs command: (shared-inputs.json, what the job printed)."""
        with contextlib.redirect_stdout(io.StringIO()) as out:
            weekly.cmd_inputs(argparse.Namespace(store=str(self.tmp / "store"), store_release=None, out=str(self.out)))
        return json.loads((self.out / "shared-inputs.json").read_text()), out.getvalue()

    def test_a_refused_refresh_says_why(self):
        self.last_modified = "Sun, 29 Nov 2026 00:00:00 GMT"
        why = self.refuse()
        rec, said = self.inputs_said()
        self.assertEqual((rec["ok"], rec["refreshed"], rec["assets"]), (True, [], {}))
        self.assertEqual(rec["kept"], [f"qrank.csv.gz (refresh failed: {why})"])
        self.assertIn(f"\n::warning::input kept: {rec['kept'][0]}\n", said)      # seen on the run's page too
        self.assertEqual(self.qrank.read_bytes(), b"old ranks")

    def test_a_damaged_map_source_that_is_refused_says_why(self):
        self.damage("qrank.csv.gz", b"cut short")
        why = self.refuse()
        rec, said = self.inputs_said()
        self.assertEqual((rec["refreshed"], rec["damaged"], len(rec["kept"])), ([], ["qrank.csv.gz"], 1))
        self.assertIn(why, rec["kept"][0])
        self.assertIn(f"\n::warning::input kept: {rec['kept'][0]}\n", said)

    def test_only_whole_items_of_a_failed_fetch_are_handed_on(self):
        """Both damaged: the ranks arrive and one of the Census files, then the fetch fails."""
        self.damage("map-census.tar", b"cut short")
        self.damage("qrank.csv.gz", b"cut short")

        def before():
            for p in (self.qrank, self.census):
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_bytes(b"fetched")
        self.refuse(before)
        rec, _ = self.inputs_said()
        self.assertEqual((rec["refreshed"], sorted(rec["assets"])), (["qrank.csv.gz"], ["qrank.csv.gz"]))
        self.assertEqual([k.split(" ")[0] for k in rec["kept"]], ["map-census.tar"])

    def test_a_damaged_input_this_job_does_not_fetch_is_said(self):
        name = "routing-timezones.zip"
        item = next(it for it in weekly.shared_items() if it["name"] == name)
        file = weekly.REPO / item["path"]
        file.parent.mkdir(parents=True)
        file.write_bytes(b"made-up zones")
        fill_store(self.store)
        file.unlink()
        self.damage(name, b"cut short")
        rec, said = self.inputs_said()
        self.assertEqual((rec["ok"], self.steps, rec["damaged"], rec["assets"]), (True, [], [name], {}))
        self.assertEqual([k.split(" ")[0] for k in rec["kept"]], [name])
        self.assertIn(f"\n::warning::input kept: {name} (damaged in the store", said)

    def test_an_unreadable_list_of_downloads_is_made_anew(self):
        """The companion, the list of the map sources' downloads, cut short in the store."""
        name = "map-sources-manifest.json"
        self.damage(name, (self.tmp / "store" / name).read_bytes()[:20])

        def step(run, step_name, cmd, env=None, check=True, time_limit_s=None, kill=None):
            self.steps.append(step_name)
            self.assertFalse(self.manifest.exists())             # fetch_sources.py could not read it either
            self.qrank.write_bytes(b"new ranks")
            self.manifest.write_text(json.dumps({"qrank.csv.gz": {
                "url": "https://example.invalid/qrank.csv.gz", "downloaded_utc": "2026-11-30T09:17:00Z",
                "last_modified": self.last_modified}}))
            return 0
        self.patch(weekly, "step", step)
        rec, said = self.inputs_said()
        self.assertEqual((rec["ok"], self.steps, rec["damaged"]), (True, ["refetch-map-sources"], [name]))
        self.assertEqual(sorted(rec["assets"]), [name, "qrank.csv.gz"])
        self.assertIn(f"WARNING: the kept {name} cannot be read", said)

    def test_an_out_folder_that_is_not_its_own_is_refused(self):
        for bad in (self.tmp / "store", weekly.DATA, self.tmp / "elsewhere"):
            with self.assertRaises(SystemExit) as cm:
                quiet(weekly.cmd_inputs, argparse.Namespace(store=str(self.tmp / "store"), store_release=None,
                                                            out=str(bad)))
            self.assertIn("give a folder of its own inside data/", str(cm.exception))
        self.assertTrue((self.tmp / "store" / "inputs.json").is_file())   # the store is untouched

    def test_run_without_the_shared_folder_uses_the_stores_copies(self):
        run = self.state_job(self.tmp / "no-such-folder")
        self.assertEqual(self.qrank.read_bytes(), b"old ranks")
        self.assertEqual(run["shared_inputs"]["used"], [])

    def test_run_with_shared_inputs_refreshes_only_the_states_own(self):
        self.last_modified = "Sun, 29 Nov 2026 00:00:00 GMT"   # the publisher has a newer file
        seen, real = [], weekly.refresh_inputs
        self.patch(weekly, "refresh_inputs", lambda run, idx, its=None: (seen.append(its), real(run, idx, its)))
        self.patch(weekly, "fetch_extracts", lambda run, store=None: None)

        def stop(run, keep_work):
            raise SystemExit("made-up stop after the inputs")
        self.patch(weekly, "build_parts", stop)
        for shared in (str(self.tmp / "no-such-folder"), None):
            a = argparse.Namespace(store=str(self.tmp / "store"), store_release=None, previous_catalog=None,
                                   allow_smaller=False, keep_work=False, extracts_from=None, routing_from=None,
                                   created_utc=None, shared_inputs=shared)
            with self.assertRaises(SystemExit):
                quiet(weekly.cmd_run, a)
        per_state, every = seen
        self.assertEqual([it["name"] for it in per_state], [it["name"] for it in weekly.items() if it.get("per_state")])
        self.assertIsNone(every)                                  # without the option: every item, as before
        self.assertEqual(self.steps, ["refresh-qrank.csv.gz"])     # only the run without the option asked


class RefreshedPoints(WeeklyTest):
    """The address points of a state's own source, fetched again when the kept ones are old enough (a faked
    step): the new ones are used only when they hold most of the rows the kept ones have."""

    def setUp(self):
        super().setUp()
        self.patch(weekly, "REPO", self.tmp)
        self.patch(weekly, "now_utc", lambda: datetime(2026, 11, 30, 9, 17, tzinfo=timezone.utc))
        self.item = next(it for it in weekly.items() if it["name"] == "addresses-pa-extra.tar")
        self.db = weekly.DATA / "addresses-pa" / "work" / "extra_pa.sqlite"
        self.metrics = weekly.DATA / "addresses-pa" / "metrics" / "extra.json"
        self.points(town=100, city=1000)
        self.kept = self.db.read_bytes()
        (weekly.DATA / "store-tmp").mkdir()
        self.idx = {"assets": {self.item["name"]: {"fetched_utc": "2026-10-01T00:00:00Z"}}}

    def points(self, street="Made-up St", hn="1", lon=-80.0, lat=42.0, **rows):
        """The step's files, with this many rows of each source."""
        for p in (self.db, self.metrics):
            p.parent.mkdir(parents=True, exist_ok=True)
            p.unlink(missing_ok=True)
        with contextlib.closing(sqlite3.connect(self.db)) as con, con:
            con.execute("CREATE TABLE extra (source TEXT, hn TEXT, street TEXT, lon REAL, lat REAL)")
            for source, n in rows.items():
                con.executemany("INSERT INTO extra VALUES (?, ?, ?, ?, ?)", [(source, hn, street, lon, lat)] * n)
        self.metrics.write_text("{}")

    def refresh(self, returncode=0, **new):
        """refresh_inputs with a step that leaves these points: (refreshed, kept)."""
        def step(run, name, cmd, env=None, check=True, time_limit_s=None, kill=None):
            self.assertFalse(self.db.exists())                    # the builder starts without the old files
            self.points(**new)
            return returncode
        self.patch(weekly, "step", step)
        run = {}
        quiet(weekly.refresh_inputs, run, self.idx, [self.item])
        return run["inputs_refreshed"], run["inputs_kept_on_failure"]

    def test_a_little_fewer_rows_are_used(self):
        self.assertEqual(self.refresh(town=90, city=1100), ([self.item["name"]], []))
        self.assertNotEqual(self.db.read_bytes(), self.kept)

    def test_a_source_with_far_fewer_rows_keeps_the_old_points(self):
        for new, said in (({"town": 50, "city": 1100}, "town 50 of 100"), ({"city": 1100}, "town 0 of 100"),
                          ({}, "city 0 of 1000, town 0 of 100"),
                          *(({"town": 100, "city": 1000, column: None}, "city 0 of 1000, town 0 of 100")
                            for column in ("street", "hn", "lon", "lat"))):
            with self.subTest(new=new):
                refreshed, kept = self.refresh(**new)
                self.assertEqual((refreshed, len(kept)), ([], 1))
                self.assertIn(f"too few usable rows: {said}, the kept copy is used", kept[0])
                self.assertEqual(self.db.read_bytes(), self.kept)

    def test_a_failed_refresh_keeps_the_old_points(self):
        weekly.LOGS.mkdir(parents=True)
        (weekly.LOGS / f"refresh-{self.item['name']}.log").write_text(
            "$ run.py\nOSError: no answer\nstep extra failed with exit code 1\n")
        refreshed, kept = self.refresh(returncode=1, town=100, city=1000)
        self.assertEqual((refreshed, kept), ([], [
            f"{self.item['name']} (refresh failed: OSError: no answer | step extra failed with exit code 1, "
            f"the kept copy is used)"]))
        self.assertEqual(self.db.read_bytes(), self.kept)


# ==================================================================== the command line
class CommandLine(unittest.TestCase):
    def test_run_help_names_the_first_publish_rule(self):
        buf = io.StringIO()
        with mock.patch.object(sys, "argv", ["weekly.py", "run", "--help"]), contextlib.redirect_stdout(buf):
            with self.assertRaises(SystemExit) as cm:
                weekly.main()
        self.assertEqual(cm.exception.code, 0)
        self.assertIn("every state counts as a first publish", " ".join(buf.getvalue().split()))


# ==================================================================== the system packages
class SystemPackages(unittest.TestCase):
    def test_setup_script_installs_mapds_build_needs(self):
        text = (fixtures.REPO / "packs-repo" / "build" / "setup_ubuntu.sh").read_text(encoding="utf-8")
        m = re.search(r"apt-get install((?:[^\n]*\\\n)*[^\n]*)", text)
        pkgs = set(m.group(1).replace("\\\n", " ").split())
        self.assertLessEqual({"gcc", "libc6-dev", "pkg-config", "zlib1g-dev", "git", "python3.12-venv",
                              "openjdk-25-jdk-headless"}, pkgs)
        wf = (fixtures.REPO / "packs-repo" / ".github" / "workflows" / "weekly.yml").read_text(encoding="utf-8")
        self.assertIn("sudo sh build/setup_ubuntu.sh", wf)
        self.assertNotIn("apt-get install", wf)                 # one list of system packages: the script's
        self.assertIn("python3 build/weekly.py comma-status", wf)


if __name__ == "__main__":
    unittest.main()


class ReachTest(unittest.TestCase):
    """weekly.reach (2026-11-24): after a request failed without an HTTP answer, the log names what each
    address of the server answers. Local sockets only."""

    def setUp(self):
        weekly._REACH_LAST.clear()

    def test_an_address_that_listens_connects(self):
        import socket
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as srv:
            srv.bind(("127.0.0.1", 0))
            srv.listen(1)
            port = srv.getsockname()[1]
            r = weekly.reach(f"http://127.0.0.1:{port}/x.md5")
        self.assertRegex(r, rf"^127\.0\.0\.1 port {port}: IPv4 127\.0\.0\.1 connects \(\d+\.\d s\)$")

    def test_a_closed_port_names_the_errno_and_a_host_is_looked_at_once_per_round(self):
        import socket
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as srv:
            srv.bind(("127.0.0.1", 0))
            port = srv.getsockname()[1]   # bound, not listening: refused
            r = weekly.reach(f"https://127.0.0.1:{port}/")
            self.assertRegex(r, r"IPv4 127\.0\.0\.1 ConnectionRefusedError \[Errno \d+\]")
            self.assertIsNone(weekly.reach(f"https://127.0.0.1:{port}/other"), "the same host again within 20 s")

    def test_a_name_that_does_not_resolve(self):
        r = weekly.reach("https://no-such-host.invalid/x")
        self.assertIn("no-such-host.invalid: the name lookup failed", r)

    def test_an_http_answer_needs_no_look(self):
        import urllib.error
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            weekly.log_reach("https://127.0.0.1:9/x", urllib.error.HTTPError("https://127.0.0.1:9/x", 503, "busy", {}, None))
        self.assertEqual("", out.getvalue())

