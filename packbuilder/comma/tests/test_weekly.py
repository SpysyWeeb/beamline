"""packs-repo/build/weekly.py with its comma side, without Linux, network or GitHub:

- the run: every comma step (Mapd's setup, the three parts, their check, comma.json) is kept apart, so
  a failed or missing comma part fails only the comma side; the phone's packs and catalog.json are
  built, checked and published as if there were no comma side (step() is faked: the comma scripts run
  in-process, Mapd's admission is left out, the Linux-only builders are stood in for by fixtures);
- publish (a folder, and GitHub through a faked gh): the comma files and comma.json only when run.json
  records the comma side as passed and every file is the one comma.json gives; otherwise the published
  comma.json stays, nothing it names is deleted, and publish ends as failed after publishing;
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
    recorded, with its time limit (self.limits)."""

    def __init__(self, fail=(), broken=(), missing=(), catalog_check_fails=False, hang=(), state_skipped=()):
        self.calls, self.fail, self.broken, self.missing = [], set(fail), set(broken), set(missing)
        self.catalog_check_fails, self.hang, self.limits = catalog_check_fails, set(hang), {}
        self.cmds, self.state_skipped = {}, list(state_skipped)

    def __call__(self, run, name, cmd, env=None, check=True, time_limit_s=None):
        self.calls.append(name)
        self.limits[name] = time_limit_s
        self.cmds[name] = [str(c) for c in cmd]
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
    """The gh commands weekly.py runs, on releases held in memory: {tag: {"draft", "assets": {name: bytes}}}."""

    def __init__(self, releases, fail_upload=()):
        self.releases, self.fail_upload, self.log = releases, set(fail_upload), []

    def run(self, cmd, capture_output=False, text=False, check=False, **_kw):
        if not cmd or cmd[0] != "gh":
            raise AssertionError(f"only gh is faked: {cmd}")
        args = [str(c) for c in cmd[1:]]
        self.log.append(args)
        out, err, rc = self.handle(args)
        if check and rc:
            raise subprocess.CalledProcessError(rc, cmd)
        return subprocess.CompletedProcess(cmd, rc, out if text else out.encode(), err if text else err.encode())

    def handle(self, a):
        verb, tag = a[1], a[2] if len(a) > 2 else None
        if verb == "list":
            return json.dumps([{"tagName": t, "isDraft": r["draft"]} for t, r in self.releases.items()]), "", 0
        if verb != "create" and tag not in self.releases:
            return "", "release not found", 1
        if verb == "view":
            return json.dumps({"assets": [{"name": n, "size": len(b)}
                                          for n, b in self.releases[tag]["assets"].items()]}), "", 0
        if verb == "create":
            self.releases[tag] = {"draft": "--draft" in a, "assets": {}}
            return "", "", 0
        if verb == "upload":
            for f in (x for x in a[3:] if not x.startswith("--")):
                if Path(f).name in self.fail_upload:
                    return "", "HTTP 502", 1
                self.releases[tag]["assets"][Path(f).name] = Path(f).read_bytes()
            return "", "", 0
        if verb == "edit":
            self.releases[tag]["draft"] = "--draft=true" in a
            return "", "", 0
        if verb == "delete":
            del self.releases[tag]
            return "", "", 0
        if verb == "download":
            name, folder = a[a.index("--pattern") + 1], Path(a[a.index("--dir") + 1])
            folder.mkdir(parents=True, exist_ok=True)
            (folder / name).write_bytes(self.releases[tag]["assets"][name])
            return "", "", 0
        raise AssertionError(f"gh {a} is not faked")


def old_comma_json(*tags) -> bytes:
    """A comma.json published before, naming these builds."""
    packs = [{"id": t[:5], "pack_version": int(t[6:]), "parts": [
        {"name": "roads", "file": "roads.tar", "transfer": {"path": f"../{t}/roads.tar"}}]} for t in tags]
    return json.dumps({"format": "beamline-comma-catalog/1", "serial": 20261101000000, "packs": packs}).encode()


class WeeklyTest(unittest.TestCase):
    def setUp(self):
        self.d = tempfile.TemporaryDirectory()
        self.tmp = Path(self.d.name)
        self.saved = []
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

    def fake_answers(self, tar, db, addresses, state, *a, **k):
        search_code.verify(tar, None, None)                  # what answers() checks before running anything
        if self.answer:
            raise common.Refused(self.answer)
        return {"probes": "known", "answered": [{"query": "Erie", "title": "Erie", "state": state}]}

    def tearDown(self):
        for obj, name, value in reversed(self.saved):
            setattr(obj, name, value)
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
        fixtures.fake_pack(out / "packs" / "us-pa")
        fixtures.fake_parts(out / "comma" / "us-pa", manifest_path=out / "packs" / "us-pa" / "manifest.json")
        steps = FakeSteps()
        self.patch(weekly, "step", steps)
        run = {"checks_passed": True, "comma": {"ok": None}}
        weekly.build_site(run)
        self.assertIsNone(quiet(weekly.build_comma_catalog, run))
        self.assertIs(run["comma"]["ok"], True)
        if not comma_ok:  # every comma file and comma.json's own record are right: only "ok" says no
            run["comma"].update(ok=False, failed={"stage": "check", "why": "made up"})
        weekly.save_run(run)
        self.cat = json.loads((out / "site" / "catalog" / "catalog.json").read_text(encoding="utf-8"))
        self.comma_bytes = (out / "site" / "catalog" / "comma.json").read_bytes()
        self.comma = json.loads(self.comma_bytes)
        return run

    def last_week(self, dest: Path) -> bytes:
        """A folder as last week's publish left it: two builds, catalog.json naming the newer, comma.json
        naming the older (its comma side had failed the week after)."""
        for t in (OLD, OLDER):
            (dest / t).mkdir(parents=True)
            (dest / t / "manifest.json").write_text("{}")
        (dest / "catalog").mkdir()
        (dest / "catalog" / "catalog.json").write_text(json.dumps({"packs": [{"id": "us-pa", "pack_version": 202611080000}]}))
        old = old_comma_json(OLDER)
        (dest / "catalog" / "comma.json").write_bytes(old)
        return old

    def publish_local(self, dest: Path):
        a = argparse.Namespace(github=False, local=str(dest), store=str(self.tmp / "store"), store_release=None)
        return quiet(weekly.cmd_publish, a)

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
        self.assertIn("COMMA SIDE FAILED", str(cm.exception))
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
        pub = self.run_json()["published"]
        self.assertEqual((pub["releases"], pub["comma_published"], pub["comma_serial"]), ([BUILD], False, None))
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
        self.assertTrue(self.run_json()["published"]["comma_published"])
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


# ==================================================================== publish: the comma gate
class PublishGate(WeeklyTest):
    def test_release_files(self):
        self.site()
        files = weekly.release_files(self.cat["packs"][0], self.comma)
        names = [f.name for f in files]
        self.assertEqual(names[0], "manifest.json")
        cp = {p["name"]: p["transfer"]["path"].split("/")[-1] for p in self.comma["packs"][0]["parts"]}
        for n in ("search_code", "roads", "mapd", "routing", "search", "addresses"):
            self.assertIn(cp[n], names)
        self.assertEqual(len(names), len(set(names)))                  # a shared file once
        self.assertTrue(all(f.parent.name == BUILD for f in files))
        phone_only = [f.name for f in weekly.release_files(self.cat["packs"][0], None)]
        self.assertFalse(set(phone_only) & COMMA_FILES)
        self.assertEqual(set(names) - set(phone_only), {cp["search_code"], cp["roads"], cp["mapd"]})

    def test_comma_problem(self):
        self.site()
        self.assertIsNone(weekly.comma_problem(self.cat, self.comma_bytes))

        def changed(fn):
            c = json.loads(self.comma_bytes)
            fn(c)
            return weekly.comma_problem(self.cat, json.dumps(c).encode())
        self.assertIn("names the builds", changed(lambda c: c.update(packs=[])))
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

    def test_a_comma_json_with_a_serial_ahead_of_the_clock_is_not_published(self):
        self.site()
        c = json.loads(self.comma_bytes)
        c["serial"] = int((datetime.now(timezone.utc) + timedelta(days=3)).strftime("%Y%m%d%H%M%S"))
        data = json.dumps(c).encode()
        (weekly.OUT / "site" / "catalog" / "comma.json").write_bytes(data)
        run = self.run_json()
        run["comma"]["comma_json"].update(bytes=len(data), sha256=hashlib.sha256(data).hexdigest())
        weekly.save_run(run)                                  # as if the run had recorded this very file
        dest = self.tmp / "published"
        with self.assertRaises(SystemExit) as cm:
            self.publish_local(dest)
        self.assertIn("two days ahead", str(cm.exception))
        self.assertFalse((dest / "catalog" / "comma.json").exists())
        self.assertTrue((dest / "catalog" / "catalog.json").is_file())  # the phone's side went on

    # ---------------------------------------------------------------- the phone's side: checked before anything
    def assert_nothing_published(self, dest: Path, words: str):
        with self.assertRaises(SystemExit) as cm:
            self.publish_local(dest)
        self.assertIn(words, str(cm.exception))
        self.assertIn("nothing is published", str(cm.exception))
        self.assertFalse(dest.exists() and any(dest.iterdir()))

    def test_a_changed_phone_file_is_refused_before_anything_is_published(self):
        self.site()
        f = weekly.OUT / "site" / BUILD / "map.pmtiles"
        raw = bytearray(f.read_bytes())
        raw[-1] ^= 0xFF                                       # same size, other bytes
        f.write_bytes(bytes(raw))
        self.assert_nothing_published(self.tmp / "published", "map.pmtiles")

    def test_a_missing_phone_file_is_refused(self):
        self.site()
        (weekly.OUT / "site" / BUILD / "manifest.json").unlink()
        self.assert_nothing_published(self.tmp / "published", "manifest.json is missing")

    def test_another_catalog_json_than_the_checked_one_is_refused(self):
        self.site()
        path = weekly.OUT / "site" / "catalog" / "catalog.json"
        cat = json.loads(path.read_bytes())
        cat["serial"] += 1                                    # valid, its files untouched: not what the run checked
        path.write_text(json.dumps(cat, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")
        self.assert_nothing_published(self.tmp / "published", "not the catalog.json the run checked")

    def test_a_run_json_without_a_checked_catalog_publishes_nothing(self):
        run = self.site()
        run.pop("catalog")
        weekly.save_run(run)
        self.assert_nothing_published(self.tmp / "published", "records no checked catalog.json")

    def test_the_phone_files_are_published_as_they_are(self):
        self.site()
        dest = self.tmp / "published"
        self.publish_local(dest)
        site = weekly.OUT / "site"
        self.assertEqual((dest / "catalog" / "catalog.json").read_bytes(), (site / "catalog" / "catalog.json").read_bytes())
        for q in [self.cat["packs"][0]["manifest"]] + [p["transfer"] for p in self.cat["packs"][0]["parts"]]:
            name = q["path"].split("/")[-1]
            self.assertEqual((dest / BUILD / name).read_bytes(), (site / BUILD / name).read_bytes(), name)
            self.assertEqual(hashlib.sha256((dest / BUILD / name).read_bytes()).hexdigest(), q["sha256"], name)

    def test_a_failed_comma_result_is_never_published(self):
        """Every comma file is fine, but run.json says the comma side failed: the decision is run.json's."""
        self.site(comma_ok=False)
        dest = self.tmp / "published"
        old = self.last_week(dest)
        with self.assertRaises(SystemExit):
            self.publish_local(dest)
        self.assertEqual((dest / "catalog" / "comma.json").read_bytes(), old)
        self.assertFalse({p.name for p in (dest / BUILD).iterdir()} & COMMA_FILES)
        self.assertTrue((dest / OLDER).is_dir())

    def test_a_run_json_without_a_comma_result_publishes_no_comma_files(self):
        run = self.site()
        weekly.save_run({"checks_passed": True, "catalog": run["catalog"]})   # e.g. a run without a comma side
        dest = self.tmp / "published"
        with self.assertRaises(SystemExit):
            self.publish_local(dest)
        self.assertFalse((dest / "catalog" / "comma.json").exists())
        self.assertTrue((dest / "catalog" / "catalog.json").is_file())

    def test_a_changed_comma_file_is_refused(self):
        self.site()
        roads = weekly.OUT / "site" / BUILD / "roads.tar"
        raw = bytearray(roads.read_bytes())
        raw[-1] ^= 0xFF                                                  # same size, other bytes
        roads.write_bytes(bytes(raw))
        dest = self.tmp / "published"
        old = self.last_week(dest)
        with self.assertRaises(SystemExit) as cm:
            self.publish_local(dest)
        self.assertIn("roads.tar", str(cm.exception))
        self.assertEqual((dest / "catalog" / "comma.json").read_bytes(), old)
        self.assertTrue((dest / BUILD / "manifest.json").is_file())     # the phone's side is published

    def test_another_comma_json_than_the_checked_one_is_refused(self):
        self.site()
        c = json.loads(self.comma_bytes)
        c["serial"] += 1                                                 # valid, but not what the run checked
        (weekly.OUT / "site" / "catalog" / "comma.json").write_text(json.dumps(c), encoding="utf-8")
        dest = self.tmp / "published"
        with self.assertRaises(SystemExit) as cm:
            self.publish_local(dest)
        self.assertIn("not the comma.json the run checked", str(cm.exception))
        self.assertFalse((dest / "catalog" / "comma.json").exists())

    def test_a_published_build_is_never_rebuilt(self):
        self.site()
        dest = self.tmp / "published"
        self.publish_local(dest)
        self.assertTrue(quiet(catalog.check_site, dest))                 # every file comma.json names, re-read
        self.assertTrue(quiet(build_catalog.check_site, dest, {3}))      # and catalog.json's
        with self.assertRaises(SystemExit):
            self.publish_local(dest)

    def test_prune_keeps_what_either_catalog_names(self):
        tags = [OLDER, OLD, BUILD, "us-pa-202610250000"]
        both = {"packs": [{"id": "us-pa", "pack_version": 202611211859}, {"id": "us-pa", "pack_version": 202611010000}]}
        self.assertEqual(weekly.prune_list(tags, 1, both), ["us-pa-202610250000", OLD])
        # a file named in another build's release folder keeps that build too
        files = {"packs": [{"id": "us-pa", "pack_version": 202611211859,
                            "parts": [{"transfer": {"path": f"../{OLD}/routing.tar.gz"}}]}]}
        self.assertEqual(weekly.prune_list(tags, 1, files), ["us-pa-202610250000", OLDER])
        self.assertEqual(quiet(weekly.prune, tags, 1, {"packs": []}, None), [])  # the published comma.json not known


class PublishOnGitHub(WeeklyTest):
    """cmd_publish --github through a faked gh (no network, no GitHub)."""

    def github(self, comma_ok: bool, fail_upload=()) -> FakeGitHub:
        self.site(comma_ok)
        self.old = old_comma_json(OLDER)
        gh = FakeGitHub({"catalog": {"draft": False, "assets": {"catalog.json": b"{}", "comma.json": self.old}},
                         OLD: {"draft": False, "assets": {"manifest.json": b"{}"}},
                         OLDER: {"draft": False, "assets": {"manifest.json": b"{}"}}}, fail_upload)
        self.patch(weekly, "subprocess", types.SimpleNamespace(run=gh.run, CompletedProcess=subprocess.CompletedProcess,
                                                               CalledProcessError=subprocess.CalledProcessError,
                                                               Popen=subprocess.Popen))
        return gh

    def publish(self):
        a = argparse.Namespace(github=True, local=None, store=str(self.tmp / "store"), store_release=None)
        return quiet(weekly.cmd_publish, a)

    def uploads_to_catalog(self, gh):
        return [Path(x).name for a in gh.log if a[:3] == ["release", "upload", "catalog"] for x in a[3:]
                if not x.startswith("--")]

    def test_comma_side_passed(self):
        gh = self.github(True)
        self.publish()
        self.assertEqual(self.uploads_to_catalog(gh), ["catalog.json", "comma.json"])      # comma.json after
        self.assertEqual(gh.releases["catalog"]["assets"]["comma.json"], self.comma_bytes)
        self.assertFalse(gh.releases[BUILD]["draft"])
        self.assertTrue(set(gh.releases[BUILD]["assets"]) & COMMA_FILES)
        self.assertNotIn(OLDER, gh.releases)                                               # pruned, as before
        self.assertIn(OLD, gh.releases)

    def test_comma_side_failed(self):
        gh = self.github(False)
        with self.assertRaises(SystemExit) as cm:
            self.publish()
        self.assertIn("COMMA SIDE FAILED", str(cm.exception))
        self.assertEqual(self.uploads_to_catalog(gh), ["catalog.json"])
        self.assertEqual(gh.releases["catalog"]["assets"]["comma.json"], self.old)        # untouched
        self.assertFalse(gh.releases[BUILD]["draft"])                                      # published ...
        self.assertFalse(set(gh.releases[BUILD]["assets"]) & COMMA_FILES)                  # ... without comma files
        self.assertIn(OLDER, gh.releases)                                                  # named by the published comma.json
        self.assertFalse(self.run_json()["published"]["comma_published"])

    def test_a_changed_phone_file_stops_publish_before_any_upload(self):
        gh = self.github(True)
        f = weekly.OUT / "site" / BUILD / "routing.json"
        raw = bytearray(f.read_bytes())
        raw[0] ^= 0x01
        f.write_bytes(bytes(raw))
        before = json.loads(json.dumps({t: {"draft": r["draft"], "assets": sorted(r["assets"])}
                                        for t, r in gh.releases.items()}))
        with self.assertRaises(SystemExit) as cm:
            self.publish()
        self.assertIn("routing.json", str(cm.exception))
        self.assertEqual(gh.log, [])                                                        # not one gh call
        self.assertEqual({t: {"draft": r["draft"], "assets": sorted(r["assets"])} for t, r in gh.releases.items()}, before)

    def test_comma_json_upload_failed(self):
        gh = self.github(True, fail_upload={"comma.json"})
        with self.assertRaises(SystemExit) as cm:
            self.publish()
        self.assertIn("upload of comma.json failed", str(cm.exception))
        self.assertEqual(gh.releases["catalog"]["assets"]["catalog.json"],
                         (weekly.OUT / "site" / "catalog" / "catalog.json").read_bytes())
        self.assertFalse([a for a in gh.log if a[:2] == ["release", "delete"]])            # nothing deleted
        self.assertEqual(self.run_json()["published"]["inputs_saved"], [])                 # the rest went on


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
        rc = quiet(weekly.step, run, "comma-quick", [sys.executable, "-c", "print('done')"], None, False, 60)
        self.assertEqual(rc, 0)
        self.assertNotIn("timed_out", run["steps"]["comma-quick"])
        self.assertIn("done", (weekly.LOGS / "comma-quick.log").read_text(encoding="utf-8"))
        rc = quiet(weekly.step, run, "phone-step", [sys.executable, "-c", "raise SystemExit(3)"], None, False)
        self.assertEqual(rc, 3)                                                  # no limit: as before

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
        """A store folder keeping one extract of Pennsylvania as save_extracts leaves it."""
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

    def test_a_published_run_keeps_its_extract_and_drops_the_older_one(self):
        store, _ = self.kept("261114", "2026-11-14T21:21:00Z")
        self.g.add("pennsylvania-latest.osm.pbf", "2026-11-21T20:21:46Z")
        run, _ = self.fetch_with(store)
        with contextlib.redirect_stdout(io.StringIO()):
            saved = weekly.save_extracts(store, run)
            again = weekly.save_extracts(store, run)
        self.assertEqual((saved, again), (["extract-pennsylvania-261121.osm.pbf"], []))
        self.assertEqual(sorted(store.names()), ["extract-pennsylvania-261121.osm.pbf",
                                                 "extract-pennsylvania-261121.osm.pbf.md5", "extract-pennsylvania.poly"])
        self.patch(weekly, "url_exists", lambda url: False)              # and next week it is what an outage falls back to
        shutil.rmtree(weekly.DATA / "osm")
        run2, _ = self.fetch_with(store)
        self.assertEqual((run2["extracts"]["pa"]["source"], run2["snapshot"]), ("store", "261121"))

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

    def test_without_routing_from_the_routing_part_is_built_here(self):
        steps = self.run_build()
        self.assertIn("routing", steps.calls)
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
        quiet(weekly.save_inputs, weekly.Store(str(self.store), None))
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
            "inputs", "timezones", "config", "boundaries", "admins", "tiles", "packs", "pairs")])
        for c in b.calls:
            self.assertEqual(c["cmd"], [weekly.py("routing"), "packbuilder/routing/build.py", c["name"][len("routing-"):]])
            self.assertEqual(c["env"], {"BEAMLINE_ROUTING_STATES": "pa,oh,ca", "BEAMLINE_SNAPSHOT": "261129",
                                        "BEAMLINE_THREADS": "4", "BEAMLINE_ROUTING_MAP_TIME": HEADER_TIME,
                                        "PYTHONUTF8": "1"})
            self.assertTrue(0 < c["time_limit_s"] <= weekly.ROUTING_DEADLINE_S)
            self.assertIsNone(c["kill"])                         # no memory group: config "memory_max" null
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
        self.assertEqual(b.present["routing-timezones"], ["ohio.poly", "pennsylvania.poly"])   # the .poly files stay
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
        t0 = time.time()
        b = FakeRoutingBuilder(hang={"routing-tiles"})
        with self.assertRaises(SystemExit) as cm:
            self.routing("pa,oh", b)
        self.assertLess(time.time() - t0, 60)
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

    def test_a_memory_group_per_step_when_configured(self):
        weekly.CONFIG["routing"]["memory_max"] = "13G"
        self.hand.add("pa")

        class InGroup(FakeRoutingBuilder):
            groups = []

            def __call__(self, run, name, cmd, env=None, check=True, time_limit_s=None, kill=None):
                cmd = [str(c) for c in cmd]
                Path(cmd[cmd.index(weekly.GROUP_WRAPPER) + 2]).write_text(
                    "returncode 0\nmemory.peak 2147483648\nmemory.swap.peak 1048576\noom_kill 0\n")
                inner = cmd[cmd.index("env") + 1:]
                pairs = dict(x.split("=", 1) for x in inner if "=" in x and not x.startswith("/"))
                self.groups.append((cmd[:cmd.index("sh")], pairs, inner[-3:], kill))
                return super().__call__(run, name, inner[-3:], {k: v for k, v in pairs.items()
                                                                if k.startswith("BEAMLINE")}, check, time_limit_s, kill)
        b = self.routing("pa", InGroup())
        launcher, pairs, builder, kill = b.groups[0]
        self.assertEqual(launcher[:4], ["sudo", "-n", "systemd-run", "--scope"])
        self.assertIn("MemoryMax=13G", launcher)
        self.assertEqual((pairs["BEAMLINE_ROUTING_STATES"], pairs["BEAMLINE_THREADS"]), ("pa", "4"))
        self.assertEqual(builder, [weekly.py("routing"), "packbuilder/routing/build.py", "inputs"])
        self.assertTrue(callable(kill))
        got = self.report()["steps"]["inputs"]
        self.assertEqual((got["group_peak_mb"], got["group_swap_peak_mb"], got["oom_kill"]), (2048, 1, 0))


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
        with self.assertRaises(SystemExit) as cm:                 # sudo refused: no numbers file, exit 1
            self.routing("pa", FakeRoutingBuilder(fail={"routing-inputs"}))
        self.assertIn("its memory group did not start", str(cm.exception))
        self.assertIn("log data/out/logs/routing-inputs.log", str(cm.exception))

# ==================================================================== the inputs job and --shared-inputs
class SharedInputs(WeeklyTest):
    """inputs: the shared items restored from a store folder, refreshed when the publisher has a newer file
    (a faked request and a faked fetch), the changed ones packed; then a state's run puts them in."""

    def setUp(self):
        super().setUp()
        self.patch(weekly, "REPO", self.tmp)
        self.patch(weekly, "now_utc", lambda: datetime(2026, 11, 30, 9, 17, tzinfo=timezone.utc))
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
        quiet(weekly.save_inputs, self.store)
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

