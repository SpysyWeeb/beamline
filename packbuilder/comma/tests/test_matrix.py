"""packs-repo/build/matrix.py (the weekly workflow's plan and ready steps) and the workflow file itself,
packs-repo/.github/workflows/weekly.yml.

- plan: the OpenStreetMap day from a made-up Geofabrik on 127.0.0.1 (no request leaves the machine), a
  machine that only gets refusals or server errors, a given osm_date, the publishing flag for each ref,
  event and input, the rule that a publishing run builds the configured list on its own day and nothing
  else, stop_after, the shards and the packs' creation time;
- ready: the fetched states in the run's order with their routing shard, the missing ones with the reason
  per fetch level (capped), reports of another day, a run in which nothing was fetched, the routing shards
  the workflow can hand on;
- the workflow (PyYAML; skipped where it is not installed): each job's needs and condition evaluated by a
  small evaluator of GitHub's expressions over the outcomes that matter, which jobs run in each; the
  permissions, pinned actions, uploads, downloads, the values each script reads, commands and shell
  scripts, the catalog comparisons run against a stand-in for weekly.py.
Made-up values; standard library only besides PyYAML."""
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import fixtures  # noqa: E402
from test_fetch import BUILD, TABLE, FakeGeofabrik, Patched, closed_port_url, load_scripts, quiet  # noqa: E402

try:
    import yaml
except ImportError:   # PyYAML is not part of the standard library
    yaml = None

fetch, matrix = load_scripts()
weekly = matrix.weekly
WORKFLOW = fixtures.REPO / "packs-repo" / ".github" / "workflows" / "weekly.yml"

NOW = datetime(2026, 12, 7, 9, 17, 30, tzinfo=timezone.utc)      # a Monday, the schedule's minute
D1, D2, D3 = "261206", "261205", "261204"
OLD = NOW - timedelta(hours=3)
FIVE = "dc,de,oh,pa,wv"                                           # sorted: dc, de, oh, pa, wv -> asks dc, oh, wv
TRIAL = "refs/heads/trial-51"


# ==================================================================== plan
class PlanTest(Patched):
    def setUp(self):
        super().setUp()
        self.g = FakeGeofabrik()
        self.addCleanup(self.g.close)
        self.config(["pa"])
        self.sleeps = []
        self.patch(matrix, "sleep", self.sleeps.append)

    def config(self, states, base=None):
        self.patch(weekly, "CONFIG", {**weekly.CONFIG, "states": states, "geofabrik_base": base or self.g.base})

    def plan(self, event="workflow_dispatch", ref=TRIAL, publish="false", states="", osm_date="", stop_after=""):
        env = {"GITHUB_EVENT_NAME": event, "GITHUB_REF": ref, "DISPATCH_PUBLISH": publish, "DISPATCH_STATES": states,
               "DISPATCH_OSM_DATE": osm_date, "DISPATCH_STOP_AFTER": stop_after}
        return quiet(matrix.plan, env, NOW)

    def files(self, day, *states, modified=OLD):
        for st in states:
            self.g.add_state(st, day=day, modified=modified)

    def heads(self):
        return [r["path"].rsplit("/", 1)[1] for r in self.g.asked()]


class TheDay(PlanTest):
    def test_the_day_before_when_the_three_states_have_it(self):
        self.files(D1, "dc", "oh", "wv")
        out, lines = self.plan(states=FIVE)
        self.assertEqual(out["osm_date"], D1)
        self.assertEqual(self.heads(), [f"district-of-columbia-{D1}.osm.pbf.md5", f"ohio-{D1}.osm.pbf.md5",
                                        f"west-virginia-{D1}.osm.pbf.md5"])         # first, middle and last
        self.assertEqual({(r["method"], r["ua"]) for r in self.g.requests}, {("HEAD", weekly.UA["User-Agent"])})
        self.assertEqual(self.sleeps, [1, 1])                                    # one second apart
        self.assertIn(f"- the day is {D1}", "\n".join(lines))

    def test_one_missing_moves_to_the_day_before(self):
        self.files(D1, "dc", "oh")
        self.files(D2, "dc", "oh", "wv")
        out, _ = self.plan(states=FIVE)
        self.assertEqual(out["osm_date"], D2)
        self.assertEqual(len(self.g.requests), 6)

    def test_a_day_whose_newest_file_is_younger_than_20_minutes_is_not_taken(self):
        self.files(D1, "dc", "wv")
        self.files(D1, "oh", modified=NOW - timedelta(minutes=19))
        self.files(D2, "dc", "oh", "wv")
        self.assertEqual(self.plan(states=FIVE)[0]["osm_date"], D2)
        self.g.modified[f"ohio/ohio-{D1}.osm.pbf.md5"] = NOW - timedelta(minutes=20)
        self.g.requests.clear()
        self.assertEqual(self.plan(states=FIVE)[0]["osm_date"], D1)

    def test_no_day_in_three_builds_nothing(self):
        with self.assertRaises(SystemExit) as cm:
            self.plan(states=FIVE)
        self.assertIn("nothing is built", str(cm.exception))
        self.assertEqual(self.heads(), [f"district-of-columbia-{d}.osm.pbf.md5" for d in (D1, D2, D3)])

    def test_at_most_nine_requests(self):
        for d in (D1, D2, D3):
            self.files(d, "dc", "oh")                                            # wv never there
        with self.assertRaises(SystemExit):
            self.plan(states=FIVE)
        self.assertEqual(len(self.g.requests), 9)
        self.assertEqual(self.sleeps, [1] * 8)

    def test_a_host_that_cannot_be_reached_gives_two_days_before_by_the_clock(self):
        base, s = closed_port_url()
        self.addCleanup(s.close)
        self.config(["pa"], base)
        out, lines = self.plan(states=FIVE)
        self.assertEqual(out["osm_date"], D2)
        self.assertRegex("\n".join(lines), r"cannot be reached from this machine \(127\.0\.0\.1 port \d+: IPv4 127\.0\.0\.1 "
                                           r"ConnectionRefusedError: Connection refused \(\d+\.\d s\)\)")  # fetch's check

    def test_no_answer_to_any_request_is_taken_as_not_reached(self):
        for d in (D1, D2, D3):
            self.g.behave[f"district-of-columbia/district-of-columbia-{d}.osm.pbf.md5"] = ["drop"]
        out, lines = self.plan(states=FIVE)
        self.assertEqual(out["osm_date"], D2)
        self.assertIn("answered no request with 200 or 404 (no answer to 3 requests)", "\n".join(lines))
        self.assertEqual(len(self.g.requests), 3)

    def test_only_refusals_or_server_errors_are_taken_as_not_reached(self):
        for code in (503, 403):
            self.g.requests.clear()
            for d in (D1, D2, D3):
                self.g.behave[f"district-of-columbia/district-of-columbia-{d}.osm.pbf.md5"] = [code]
            out, lines = self.plan(states=FIVE)
            self.assertEqual(out["osm_date"], D2, code)
            self.assertIn(f"answered no request with 200 or 404 (HTTP {code} to 3 requests): this machine is taken as "
                          f"not able to reach it; the day is {D2}", "\n".join(lines))
            self.assertEqual(len(self.g.requests), 3)

    def test_a_404_among_server_errors_is_an_answer_and_no_day_builds_nothing(self):
        for d in (D2, D3):                                                      # D1: 404, not on the server
            self.g.behave[f"district-of-columbia/district-of-columbia-{d}.osm.pbf.md5"] = [503]
        with self.assertRaises(SystemExit) as cm:
            self.plan(states=FIVE)
        self.assertIn("nothing is built", str(cm.exception))

    def test_a_run_of_one_or_two_states_asks_for_those(self):
        self.files(D1, "pa", "oh")
        self.plan(states="pa")
        self.assertEqual(self.heads(), [f"pennsylvania-{D1}.osm.pbf.md5"])
        self.g.requests.clear()
        self.plan(states="pa,oh")
        self.assertEqual(self.heads(), [f"ohio-{D1}.osm.pbf.md5", f"pennsylvania-{D1}.osm.pbf.md5"])

    def test_a_given_osm_date_is_checked_for_its_form_only(self):
        base, s = closed_port_url()
        self.addCleanup(s.close)
        self.config(["pa"], base)
        for good in (D3, "261207", "261130"):                                  # today, and 7 days back
            out, lines = self.plan(osm_date=good)
            self.assertEqual(out["osm_date"], good)
            self.assertIn("was given", "\n".join(lines))
        for bad, why in (("2612", "six digits"), ("26120a", "six digits"), ("2612061", "six digits"),
                         ("261332", "not a real date"), ("261131", "not a real date"),
                         ("261129", "more than 7 days"), ("261208", "after today")):
            with self.assertRaises(SystemExit, msg=bad) as cm:
                self.plan(osm_date=bad)
            self.assertIn(why, str(cm.exception))
        self.assertEqual(self.g.requests, [])


class Publishing(PlanTest):
    def setUp(self):
        super().setUp()
        self.files(D1, "pa", "oh", "ca")

    def test_the_publishing_flag(self):
        cases = [("schedule", "refs/heads/main", "", "yes"),
                 ("workflow_dispatch", "refs/heads/main", "true", "yes"),
                 ("workflow_dispatch", "refs/heads/main", "false", "no"),
                 ("workflow_dispatch", "refs/heads/main", "", "no"),
                 ("schedule", TRIAL, "", "no"),
                 ("workflow_dispatch", TRIAL, "true", "no"),
                 ("workflow_dispatch", TRIAL, "false", "no"),
                 ("workflow_dispatch", "refs/heads/main-old", "true", "no"),
                 ("workflow_dispatch", "refs/tags/main", "true", "no"),
                 ("push", "refs/heads/main", "", "no")]
        for event, ref, publish, want in cases:
            out, _ = self.plan(event=event, ref=ref, publish=publish)
            self.assertEqual(out["publishing"], want, (event, ref, publish))

    def test_a_publishing_run_builds_the_configured_list_and_nothing_else(self):
        main = {"event": "workflow_dispatch", "ref": "refs/heads/main", "publish": "true"}
        self.assertEqual(self.plan(event="schedule", ref="refs/heads/main", publish="")[0]["states"], '["pa"]')
        self.assertEqual(self.plan(**main, states="pa")[0]["states"], '["pa"]')
        for other in ("pa,oh", "oh", "ca"):
            self.g.requests.clear()
            with self.assertRaises(SystemExit, msg=other) as cm:
                self.plan(**main, states=other)
            self.assertEqual(str(cm.exception), "a publishing run builds the configured states (pa) and nothing else; "
                                                f"run with publish off to build other states (the input names "
                                                f"{other.replace(',', ', ')})")
            self.assertEqual(self.g.requests, [])                    # refused before asking Geofabrik anything
        self.config(["pa", "oh"])
        self.assertEqual(self.plan(**main, states="pa,oh")[0]["states"], '["pa","oh"]')
        with self.assertRaises(SystemExit):
            self.plan(**main, states="oh,pa")                        # the configured list itself, in its order
        out, _ = self.plan(states="oh,ca")                           # publish off: any states of the table
        self.assertEqual((out["states"], out["publishing"]), ('["oh","ca"]', "no"))

    def test_a_publishing_run_chooses_its_own_day(self):
        with self.assertRaises(SystemExit) as cm:
            self.plan(ref="refs/heads/main", publish="true", osm_date=D2)
        self.assertEqual(str(cm.exception),
                         "a publishing run chooses its own OpenStreetMap day; osm_date is for runs with publish off")
        self.assertEqual(self.g.requests, [])
        for kw in ({"ref": "refs/heads/main", "publish": "false"}, {"publish": "true"}):   # not publishing: allowed
            self.assertEqual(self.plan(**kw, osm_date=D2)[0]["osm_date"], D2, kw)

    def test_publish_ticked_on_another_ref_says_nothing_will_be_published(self):
        line = "- nothing will be published: this is not the main branch"
        out, lines = self.plan(publish="true")
        self.assertEqual(out["publishing"], "no")
        self.assertEqual(lines[lines.index(line) - 1][:16], "- publishing: no")
        for kw in ({"publish": "false"}, {"ref": "refs/heads/main", "publish": "true"},
                   {"ref": "refs/heads/main", "publish": "false"}):
            self.assertNotIn(line, self.plan(**kw)[1], kw)

    def test_stop_after(self):
        self.assertEqual(self.plan(stop_after="routing")[0]["publishing"], "no")
        with self.assertRaises(SystemExit) as cm:
            self.plan(event="schedule", ref="refs/heads/main", publish="", stop_after="routing")
        self.assertIn("a publishing run builds the configured states (pa) and nothing else", str(cm.exception))
        self.assertIn("stop_after", str(cm.exception))
        for bad in ("map", "Routing ", "routing,state"):
            with self.assertRaises(SystemExit, msg=bad):
                self.plan(stop_after=bad)

    def test_unknown_or_repeated_states(self):
        for bad in ("pa,xx", "pa,pa", "PA"):
            with self.assertRaises(SystemExit, msg=bad):
                self.plan(states=bad)


class ShardsAndTime(PlanTest):
    def test_the_shards_and_the_creation_time(self):
        keys = sorted(TABLE)
        for n, shards in ((1, [0]), (8, [0]), (9, [0, 1]), (51, list(range(7)))):
            out, _ = self.plan(states=",".join(keys[:n]), osm_date=D2)
            self.assertEqual(out["fetch_shards"], json.dumps(shards, separators=(",", ":")))
            self.assertEqual(json.loads(out["states"]), keys[:n])
        out, _ = self.plan(states="wv,pa,de", osm_date=D2)
        self.assertEqual(out["states"], '["wv","pa","de"]')                    # the order given is kept
        self.assertEqual(out["created_utc"], "2026-12-07T09:17:00Z")           # this moment, seconds zero
        self.assertEqual(set(out), {"states", "fetch_shards", "osm_date", "created_utc", "publishing"})

    def test_the_command_writes_the_step_outputs_and_the_summary(self):
        env = {"GITHUB_EVENT_NAME": "workflow_dispatch", "GITHUB_REF": TRIAL, "DISPATCH_PUBLISH": "false",
               "DISPATCH_STATES": "pa,oh", "DISPATCH_OSM_DATE": D2, "DISPATCH_STOP_AFTER": ""}
        for k, v in env.items():
            old = os.environ.get(k)
            if old is None:
                self.addCleanup(os.environ.pop, k, None)
            else:
                self.addCleanup(os.environ.__setitem__, k, old)
            os.environ[k] = v
        self.patch(weekly, "now_utc", lambda: NOW)
        self.assertEqual(quiet(matrix.main, ["plan"]), 0)
        out = self.outputs()
        self.assertEqual(set(out), {"states", "fetch_shards", "osm_date", "created_utc", "publishing"})
        self.assertEqual((out["states"], out["fetch_shards"], out["osm_date"], out["publishing"]),
                         ('["pa","oh"]', "[0]", D2, "no"))
        self.assertIn("## What this run builds", Path(os.environ["GITHUB_STEP_SUMMARY"]).read_text(encoding="utf-8"))
        os.environ["DISPATCH_STATES"] = "pa,xx"
        with self.assertRaises(SystemExit):
            quiet(matrix.main, ["plan"])
        self.assertIn("plan refused", Path(os.environ["GITHUB_STEP_SUMMARY"]).read_text(encoding="utf-8"))


# ==================================================================== ready
def fetched_report(level, shard, fetched=(), absent=(), errors=None, refused=False, stopped=None):
    return {"level": level, "shard": shard, "osm_date": D2, "refused": refused,
            "fetched": {st: {"file": f"{TABLE[st]['slug']}-{D2}.osm.pbf", "artifact": f"extract-{st}"} for st in fetched},
            "absent": list(absent), "errors": dict(errors or {}), "stopped": stopped}


class Ready(Patched):
    def setUp(self):
        super().setUp()
        self.have = self.tmp / "have"
        self.have.mkdir()

    def put(self, rep):
        (self.have / f"fetched-{rep['level']}-{rep['shard']}.json").write_text(json.dumps(rep))

    def ready(self, states):
        return quiet(matrix.ready, states, self.have, D2)

    def test_the_fetched_states_in_the_runs_order_with_their_routing_shard(self):
        states = ["wv", "pa", "oh", "de", "dc", "md", "ny", "nj", "va", "ky"]     # 10 states: shards of 5
        shard = {st: i % 2 for i, st in enumerate(sorted(states))}
        for lvl in (1, 2):
            for s in (0, 1):
                self.put(fetched_report(lvl, s, fetched=[st for st in states if shard[st] == s and (st < "o") == (lvl == 1)]))
        out, _ = self.ready(states)
        self.assertEqual(json.loads(out["states"]), states)
        self.assertEqual(json.loads(out["include"]), [{"state": st, "rshard": i % 8} for i, st in enumerate(states)])
        self.assertEqual(json.loads(out["include"])[8:], [{"state": "va", "rshard": 0}, {"state": "ky", "rshard": 1}])
        self.assertEqual(out["missing"], "{}")

    def test_the_missing_states_with_the_reason_of_each_level(self):
        states = ["pa", "oh", "de", "dc", "md", "ny", "nj", "va", "wv"]    # sorted dc de md nj ny oh pa va wv; shard 0: dc md ny pa wv
        self.put(fetched_report(1, 0, refused=True))
        self.put(fetched_report(1, 1, fetched=["de", "nj", "oh", "va"]))
        self.put(fetched_report(2, 0, fetched=["pa"], absent=["md"], errors={"ny": "ny-x.osm.pbf.md5: HTTP Error 503"},
                                stopped="two errors in a row"))
        self.put(fetched_report(3, 0, fetched=["dc"], absent=["md"], errors={"ny": "again"}))
        self.put(fetched_report(4, 1))                                     # shard 0 left no report at level 4
        out, lines = self.ready(states)
        self.assertEqual(json.loads(out["states"]), ["pa", "oh", "de", "dc", "nj", "va"])
        self.assertEqual([i["rshard"] for i in json.loads(out["include"])], [0, 1, 2, 3, 4, 5])
        missing = json.loads(out["missing"])
        self.assertEqual(list(missing), ["md", "ny", "wv"])
        self.assertEqual(missing["md"], "level 1: the machine was refused by Geofabrik; level 2: the file is not on "
                                        "Geofabrik (404); level 3: the file is not on Geofabrik (404); level 4: no report")
        self.assertEqual(missing["ny"], "level 1: the machine was refused by Geofabrik; level 2: error: "
                                        "ny-x.osm.pbf.md5: HTTP Error 503; level 3: error: again; level 4: no report")
        self.assertEqual(missing["wv"], "level 1: the machine was refused by Geofabrik; level 2: not tried (two errors "
                                        "in a row); level 3: not tried; level 4: no report")
        text = "\n".join(lines)
        self.assertIn("6 of 9 states have an extract", text)
        self.assertIn("| wv | level 1: the machine was refused", text)

    def test_nothing_fetched_at_all(self):
        out, lines = self.ready(["pa", "oh"])
        self.assertEqual((out["states"], out["include"]), ("[]", "[]"))
        self.assertEqual(json.loads(out["missing"]), {"pa": "no fetch job left a report of this day",
                                                      "oh": "no fetch job left a report of this day"})
        self.assertIn("the routing and state jobs do not run", "\n".join(lines))
        for lvl in (1, 2, 3, 4):
            self.put(fetched_report(lvl, 0, absent=["oh", "pa"]))
        out, _ = self.ready(["pa", "oh"])
        self.assertEqual(out["states"], "[]")
        self.assertEqual(json.loads(out["missing"])["pa"], "; ".join(f"level {lvl}: the file is not on Geofabrik (404)"
                                                                     for lvl in (1, 2, 3, 4)))

    def test_a_report_of_another_day_does_not_count(self):
        other = fetched_report(1, 0, fetched=["pa", "oh"])
        other["osm_date"] = D1                                             # an earlier attempt of the run
        self.put(other)
        self.put(fetched_report(2, 0, fetched=["oh"]))
        out, _ = self.ready(["pa", "oh"])
        self.assertEqual(json.loads(out["states"]), ["oh"])
        self.assertEqual(json.loads(out["missing"]), {"pa": "level 2: not tried"})

    def test_a_reason_is_at_most_300_characters(self):
        for lvl in (1, 2, 3, 4):
            self.put(fetched_report(lvl, 0, errors={"pa": "x" * 300}))
        why = json.loads(self.ready(["pa"])[0]["missing"])["pa"]
        self.assertEqual(len(why), 300)
        self.assertTrue(why.startswith("level 1: error: xxx"))

    def test_no_more_routing_shards_than_the_workflow_hands_on(self):
        self.put(fetched_report(1, 0, fetched=["pa"]))
        for n in (9, 0):
            self.patch(weekly, "CONFIG", {**weekly.CONFIG, "routing": {**weekly.CONFIG["routing"], "shards": n}})
            with self.assertRaises(SystemExit) as cm:
                self.ready(["pa"])
            self.assertEqual(str(cm.exception), f'config "routing" "shards" {n}: 1 to 8 (the workflow has 8 routing '
                                                f'upload steps)')
        self.patch(weekly, "CONFIG", {**weekly.CONFIG, "routing": {**weekly.CONFIG["routing"], "shards": 8}})
        self.assertEqual(self.ready(["pa"])[0]["states"], '["pa"]')

    def test_the_command_writes_the_step_outputs(self):
        self.put(fetched_report(1, 0, fetched=["pa"], absent=["oh"]))
        args = ["ready", "--states", '["pa","oh"]', "--osm-date", D2, "--have", str(self.have)]
        self.assertEqual(quiet(matrix.main, args), 0)
        self.assertEqual(self.outputs(), {"states": '["pa"]', "include": '[{"state":"pa","rshard":0}]',
                                          "missing": '{"oh":"level 1: the file is not on Geofabrik (404)"}'})
        for bad in ("2612", ""):
            with self.assertRaises(SystemExit):
                quiet(matrix.main, args[:4] + [bad] + args[5:])


# ==================================================================== the workflow
STATUS = re.compile(r"\b(?:always|success|failure|cancelled)\(")
TOKEN = re.compile(r"\s*(?:(?P<str>'(?:[^']|'')*')|(?P<op>&&|\|\||==|!=|!|\(|\)|,)|(?P<num>\d+(?:\.\d+)?)"
                   r"|(?P<name>[A-Za-z_][\w-]*(?:\.[A-Za-z_][\w-]*)*))")


def unwrap(text: str) -> str:
    s = " ".join(str(text).split())
    return s[3:-2].strip() if s.startswith("${{") and s.endswith("}}") else s


def number(x) -> float:
    if x is None:
        return 0.0
    if isinstance(x, (bool, int, float)):
        return float(x)
    if isinstance(x, str):
        try:
            return float(x) if x.strip() else 0.0
        except ValueError:
            return float("nan")
    return float("nan")


def truthy(x) -> bool:
    if isinstance(x, float):
        return x == x and x != 0
    return bool(x)


def equal(a, b) -> bool:
    """GitHub's ==: strings ignore case; values of different types are compared as numbers."""
    if isinstance(a, str) and isinstance(b, str):
        return a.casefold() == b.casefold()
    if type(a) is type(b):
        return a == b
    return number(a) == number(b)


class Expression:
    """GitHub's expression language as far as the workflow's conditions use it: ! && || == != ( ), string
    and number literals, true/false/null, context paths and function calls."""

    def __init__(self, text: str, lookup, funcs: dict):
        s, self.tokens, pos = unwrap(text), [], 0
        while pos < len(s):
            m = TOKEN.match(s, pos)
            if not m or m.end() == pos:
                raise ValueError(f"cannot read {s[pos:]!r} in {s!r}")
            self.tokens.append((m.lastgroup, m.group(m.lastgroup)))
            pos = m.end()
            while pos < len(s) and s[pos] == " ":
                pos += 1
        self.i, self.lookup, self.funcs, self.text = 0, lookup, funcs, s

    def peek(self):
        return self.tokens[self.i][1] if self.i < len(self.tokens) else None

    def take(self, want=None):
        if self.i >= len(self.tokens) or (want is not None and self.tokens[self.i][1] != want):
            raise ValueError(f"expected {want!r} in {self.text!r}")
        self.i += 1
        return self.tokens[self.i - 1]

    def value(self):
        v = self.either()
        if self.i != len(self.tokens):
            raise ValueError(f"left over in {self.text!r}")
        return v

    def either(self):
        v = self.both()
        while self.peek() == "||":
            self.take()
            r = self.both()
            v = v if truthy(v) else r
        return v

    def both(self):
        v = self.compare()
        while self.peek() == "&&":
            self.take()
            r = self.compare()
            v = r if truthy(v) else v
        return v

    def compare(self):
        v = self.unary()
        if self.peek() in ("==", "!="):
            op = self.take()[1]
            same = equal(v, self.unary())
            return same if op == "==" else not same
        return v

    def unary(self):
        if self.peek() == "!":
            self.take()
            return not truthy(self.unary())
        return self.primary()

    def primary(self):
        kind, v = self.take()
        if v == "(":
            r = self.either()
            self.take(")")
            return r
        if kind == "str":
            return v[1:-1].replace("''", "'")
        if kind == "num":
            return float(v)
        if kind == "name":
            if v in ("true", "false", "null"):
                return {"true": True, "false": False, "null": None}[v]
            if self.peek() == "(":
                self.take("(")
                args = []
                if self.peek() != ")":
                    args.append(self.either())
                    while self.peek() == ",":
                        self.take()
                        args.append(self.either())
                self.take(")")
                return self.funcs[v](*args)
            return self.lookup(v)
        raise ValueError(f"unexpected {v!r} in {self.text!r}")


def needs_of(job: dict) -> list[str]:
    n = job.get("needs") or []
    return [n] if isinstance(n, str) else list(n)


def simulate(wf: dict, publishing=False, ref=None, results=None, ready_states='["pa"]', stop_after="",
             cancelled=False) -> dict:
    """Which jobs run, by GitHub's rules: a job runs when its condition holds (a condition without a status
    function is success() && it; success() = no job it depends on, directly or not, failed or was
    skipped, and the run was not cancelled); a job that runs ends with `results` (default success)."""
    jobs = wf["jobs"]
    ref = ref or ("refs/heads/main" if publishing else TRIAL)
    outputs = {"plan": {"publishing": "yes" if publishing else "no", "states": '["pa"]', "fetch_shards": "[0]",
                        "osm_date": D2, "created_utc": "2026-12-07T09:17:00Z"},
               "ready": {"states": ready_states, "include": "[]", "missing": "{}"}}
    github = {"ref": ref, "event_name": "schedule" if publishing else "workflow_dispatch"}
    inputs = {} if publishing else {"publish": False, "stop_after": stop_after, "states": "", "osm_date": ""}
    done = {}

    def ancestors(name):
        seen, todo = set(), needs_of(jobs[name])
        while todo:
            n = todo.pop()
            if n not in seen:
                seen.add(n)
                todo += needs_of(jobs[n])
        return seen

    order, left = [], list(jobs)
    while left:
        nxt = next(j for j in left if all(n in order for n in needs_of(jobs[j])))
        order.append(nxt)
        left.remove(nxt)
    for name in order:
        needs, anc = needs_of(jobs[name]), ancestors(name)

        def lookup(path, name=name, needs=needs):
            parts = path.split(".")
            if parts[0] == "needs":
                if parts[1] not in needs:
                    raise AssertionError(f"{name} reads needs.{parts[1]}, which is not one of its needs")
                node = {"result": done[parts[1]], "outputs": outputs.get(parts[1], {}) if done[parts[1]] != "skipped" else {}}
                rest = parts[2:]
            elif parts[0] in ("inputs", "github"):
                node, rest = (inputs if parts[0] == "inputs" else github), parts[1:]
            else:
                raise AssertionError(f"{name}: a context its condition cannot read: {path}")
            for p in rest:
                node = node.get(p) if isinstance(node, dict) else None
            return node

        funcs = {"always": lambda: True, "cancelled": lambda: cancelled,
                 "success": lambda anc=anc: not cancelled and all(done[a] == "success" for a in anc),
                 "failure": lambda anc=anc: any(done[a] == "failure" for a in anc)}
        cond = unwrap(jobs[name].get("if", "success()"))
        if not STATUS.search(cond):
            cond = f"success() && ({cond})"
        runs = name == "plan" or truthy(Expression(cond, lookup, funcs).value())   # plan, the first job, has run
        done[name] = (results or {}).get(name, "success") if runs else "skipped"
    return done


UPLOAD, DOWNLOAD = "actions/upload-artifact@", "actions/download-artifact@"
EVERY = {"plan", "fetch1", "fetch2", "fetch3", "fetch4", "ready", "inputs", "routing", "state", "publish", "dry-publish"}
SCENARIOS = [
    ("a dry run that passes", {}, EVERY - {"publish"}),
    ("a publishing run that passes", {"publishing": True}, EVERY - {"dry-publish"}),
    ("plan failed", {"results": {"plan": "failure"}}, {"plan"}),
    ("plan failed on a publishing run", {"publishing": True, "results": {"plan": "failure"}}, {"plan"}),
    ("a fetch level failed", {"results": {"fetch2": "failure"}}, EVERY - {"publish"}),
    ("every fetch level failed, nothing fetched",
     {"results": {f"fetch{i}": "failure" for i in (1, 2, 3, 4)}, "ready_states": "[]"},
     EVERY - {"publish", "routing", "state"}),
    ("nothing fetched", {"ready_states": "[]"}, EVERY - {"publish", "routing", "state"}),
    ("nothing fetched on a publishing run", {"publishing": True, "ready_states": "[]"},
     EVERY - {"dry-publish", "routing", "state"}),
    ("ready failed", {"publishing": True, "results": {"ready": "failure"}},
     EVERY - {"routing", "state", "publish", "dry-publish"}),
    ("routing failed", {"results": {"routing": "failure"}}, EVERY - {"state", "publish"}),
    ("routing failed on a publishing run", {"publishing": True, "results": {"routing": "failure"}},
     EVERY - {"state", "dry-publish"}),
    ("inputs failed", {"results": {"inputs": "failure"}}, EVERY - {"publish"}),
    ("inputs failed on a publishing run", {"publishing": True, "results": {"inputs": "failure"}}, EVERY - {"dry-publish"}),
    ("a state failed", {"results": {"state": "failure"}}, EVERY - {"publish"}),
    ("a state failed on a publishing run", {"publishing": True, "results": {"state": "failure"}}, EVERY - {"dry-publish"}),
    ("a run that stops after routing", {"stop_after": "routing"}, EVERY - {"inputs", "state", "publish", "dry-publish"}),
    ("publishing said yes on another branch", {"publishing": True, "ref": TRIAL}, EVERY - {"publish", "dry-publish"}),
    ("the run was cancelled after plan", {"cancelled": True}, {"plan"}),
]


@unittest.skipIf(yaml is None, "PyYAML is not installed for this Python")
class Workflow(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.text = WORKFLOW.read_text(encoding="utf-8")
        cls.wf = yaml.safe_load(cls.text)
        cls.jobs = cls.wf["jobs"]

    def steps(self, job=None):
        for name, j in self.jobs.items():
            if job in (None, name):
                for s in j.get("steps", []):
                    yield name, s

    def runs(self, job):
        return [s["run"] for _, s in self.steps(job) if "run" in s]

    def test_which_jobs_run_for_each_outcome(self):
        self.assertEqual(set(self.jobs), EVERY)
        for name, kw, want in SCENARIOS:
            done = simulate(self.wf, **kw)
            ran = {j for j, r in done.items() if r != "skipped"}
            self.assertEqual(ran, want, name)
            if "publish" in ran:                            # the one job with a write token
                self.assertTrue(kw.get("publishing") and kw.get("ref", "refs/heads/main") == "refs/heads/main", name)
        # the state job does not start with nothing fetched even when the routing job would run
        wf = json.loads(json.dumps(self.wf, default=str))
        wf["jobs"]["routing"].pop("if")
        done = simulate(wf, ready_states="[]")
        self.assertEqual((done["routing"], done["state"]), ("success", "skipped"))

    def test_each_job_waits_for_every_job_it_reads(self):
        for job in ("publish", "dry-publish"):
            self.assertEqual(needs_of(self.jobs[job]), ["plan", "ready", "inputs", "routing", "state"], job)
        self.assertEqual(needs_of(self.jobs["state"]), ["plan", "ready", "inputs", "routing"])
        self.assertEqual(needs_of(self.jobs["routing"]), ["plan", "ready"])
        self.assertEqual(needs_of(self.jobs["ready"]), ["plan", "fetch4"])
        self.assertEqual(needs_of(self.jobs["inputs"]), ["plan"])
        self.assertEqual(needs_of(self.jobs["fetch1"]), ["plan"])

    def test_every_value_a_script_reads_comes_from_where_it_should(self):
        plan = "${{{{ needs.plan.outputs.{} }}}}".format
        fetch_env = {"STATES": plan("states"), "OSM_DATE": plan("osm_date"), "SHARD": "${{ matrix.shard }}"}
        publish_env = {"MISSING": "${{ needs.ready.outputs.missing }}", "PLANNED": plan("states")}
        want = {
            "plan": {f"DISPATCH_{k.upper()}": f"${{{{ inputs.{k} }}}}" for k in ("publish", "states", "osm_date", "stop_after")},
            **{f"fetch{i}": fetch_env for i in (1, 2, 3, 4)},
            "ready": {"STATES": plan("states"), "OSM_DATE": plan("osm_date")},
            "inputs": {},
            "routing": {"STATES": "${{ join(fromJSON(needs.ready.outputs.states), ',') }}"},
            "state": {"CREATED_UTC": plan("created_utc"), "ALLOW_SMALLER": "${{ inputs.allow_smaller }}"},
            "publish": publish_env, "dry-publish": publish_env}
        self.assertEqual(set(want), EVERY)
        for job, env in want.items():
            got = {}
            for _, s in self.steps(job):
                for k, v in (s.get("env") or {}).items():
                    self.assertEqual(got.setdefault(k, v), v, (job, k))
            self.assertEqual(got, env, job)
        tools = {"GH_TOKEN": "${{ github.token }}", "PYTHONUNBUFFERED": "1"}
        self.assertEqual({job: self.jobs[job].get("env") for job in EVERY},
                         {**dict.fromkeys(EVERY), "inputs": tools, "routing": tools, "publish": tools, "dry-publish": tools,
                          "state": {**tools, "BEAMLINE_STATES": "${{ matrix.state }}"}})

    def test_every_step_condition_reads(self):
        for job, s in self.steps():
            if "if" in s:
                Expression(s["if"], lambda path: "", {"always": lambda: True, "success": lambda: True,
                                                      "failure": lambda: False, "cancelled": lambda: False}).value()

    def test_a_job_that_runs_after_a_failure_still_needs_plan_to_have_passed(self):
        for name, j in self.jobs.items():
            cond = unwrap(j.get("if", ""))
            if cond.startswith("!cancelled()"):
                self.assertIn("needs.plan.result == 'success'", cond, name)
                self.assertNotIn("||", cond, name)
                self.assertIn("plan", needs_of(j), name)

    def test_triggers_inputs_concurrency_and_machines(self):
        on = self.wf[True]                                    # YAML 1.1 reads the key "on" as true
        self.assertEqual(on["schedule"], [{"cron": "17 9 * * 1"}])
        inputs = on["workflow_dispatch"]["inputs"]
        self.assertEqual(set(inputs), {"publish", "allow_smaller", "states", "osm_date", "stop_after"})
        self.assertEqual((inputs["publish"]["type"], inputs["publish"]["default"]), ("boolean", False))
        self.assertEqual({k: inputs[k]["default"] for k in ("states", "osm_date", "stop_after")},
                         {"states": "", "osm_date": "", "stop_after": ""})
        self.assertEqual(self.wf["concurrency"], {
            "group": "${{ github.ref == 'refs/heads/main' && 'weekly-packs' || format('packs-trial-{0}', github.ref_name) }}",
            "cancel-in-progress": False})
        # GitHub's free machines only; the jobs that talk to Geofabrik on the ARM ones
        self.assertEqual({j["runs-on"] for j in self.jobs.values()}, {"ubuntu-24.04", "ubuntu-24.04-arm"})
        self.assertEqual({name for name, j in self.jobs.items() if j["runs-on"] == "ubuntu-24.04-arm"},
                         {"plan", "fetch1", "fetch2", "fetch3", "fetch4"})
        for name, j in self.jobs.items():
            self.assertIn("timeout-minutes", j, name)
            if "strategy" in j:
                self.assertIs(j["strategy"]["fail-fast"], False, name)
        for i in (1, 2, 3, 4):
            self.assertEqual(self.jobs[f"fetch{i}"]["strategy"]["max-parallel"], 4)
        self.assertEqual(self.jobs["state"]["strategy"]["max-parallel"], 8)
        self.assertEqual(self.jobs["state"]["strategy"]["matrix"], {"include": "${{ fromJSON(needs.ready.outputs.include) }}"})

    def test_a_fetch_job_has_time_left_for_its_uploads(self):
        longest = weekly.CONFIG["fetch"]["budget_s"] + fetch.GIVE_UP_AFTER_BUDGET_S      # its last download given up
        for i in (1, 2, 3, 4):
            self.assertGreaterEqual(self.jobs[f"fetch{i}"]["timeout-minutes"] * 60, longest + 25 * 60)

    def test_only_publish_can_write(self):
        self.assertEqual(self.wf["permissions"], {"contents": "read", "actions": "read"})
        for name, j in self.jobs.items():
            perms = j.get("permissions")
            if name == "publish":
                self.assertEqual(perms, {"contents": "write", "actions": "read"})
            else:
                self.assertNotIn("write", json.dumps(perms), name)
        cond = unwrap(self.jobs["publish"]["if"])
        self.assertIn("needs.plan.outputs.publishing == 'yes'", cond)
        self.assertIn("github.ref == 'refs/heads/main'", cond)

    def test_every_action_is_pinned_to_a_commit(self):
        pins = {"actions/checkout": "11d5960a326750d5838078e36cf38b85af677262",
                "actions/upload-artifact": "ea165f8d65b6e75b540449e92b4886f43607fa02",
                "actions/download-artifact": "d3f86a106a0bac45b974a628896c90dbdf5c8093",
                "actions/cache": "0057852bfaa89a56745cba8c7296529d2fc39830"}
        lines = [line for line in self.text.splitlines() if re.match(r"^\s*(-\s+)?uses:", line)]
        self.assertTrue(lines)
        for line in lines:
            m = re.fullmatch(r"\s*(?:-\s+)?uses: ([\w-]+/[\w-]+)@([0-9a-f]{40}) # v\d+\s*", line)
            self.assertIsNotNone(m, line)
            self.assertEqual(pins.get(m.group(1)), m.group(2), line)

    def test_every_upload_overwrites_and_the_downloads(self):
        kept = {}
        for job, s in self.steps():
            uses = s.get("uses", "")
            if uses.startswith(UPLOAD):
                self.assertIs(s["with"].get("overwrite"), True, (job, s.get("name")))
                kept[(job, s["with"]["name"])] = (s["with"]["retention-days"], s["with"].get("compression-level"))
        # the extracts and the routing packs outlive the last wave of state jobs, a day after the upload
        handed = {k: v for k, v in kept.items() if re.fullmatch(r"extract-.*|routing-\d", k[1])}
        self.assertEqual(len(handed), 4 * 8 + 8)
        self.assertEqual(set(handed.values()), {(2, 0), (2, 1)})
        self.assertEqual(kept[("inputs", "shared-inputs")], (2, 0))
        dry = next(s["with"] for _, s in self.steps("dry-publish") if s.get("with", {}).get("name") == "dry-publish")
        self.assertEqual(dry["path"].split(), ["data/out/gather.json", "data/out/before/", "data/out/dry/catalog/",
                                               "data/out/compare-catalog.txt", "data/out/compare-comma.txt",
                                               "data/out/publish-report.*"])
        # each fetch level after the first, and ready, read the reports of every level before them
        for job in ("fetch2", "fetch3", "fetch4", "ready"):
            got = [s["with"] for _, s in self.steps(job) if s.get("uses", "").startswith(DOWNLOAD)]
            self.assertEqual(got, [{"pattern": "fetched-*", "path": "data/in/fetched", "merge-multiple": True}], job)
        # a download that may rightly find nothing goes on; one the job cannot do without fails it
        for job, s in self.steps():
            if s.get("uses", "").startswith(DOWNLOAD):
                what = s["with"].get("name") or s["with"].get("pattern")
                may_be_absent = job in ("publish", "dry-publish") or what == "shared-inputs"
                self.assertEqual(s.get("continue-on-error", False), may_be_absent, (job, what))
        state = {s["with"].get("name"): s["with"]["path"] for _, s in self.steps("state")
                 if s.get("uses", "").startswith(DOWNLOAD)}
        self.assertEqual(state, {"extract-${{ matrix.state }}": "data/in/extracts/extract-${{ matrix.state }}",
                                 "routing-${{ matrix.rshard }}": "data/in/routing", "shared-inputs": "data/in/shared"})
        self.assertFalse([s for _, s in self.steps("fetch1") if s.get("uses", "").startswith(DOWNLOAD)])
        for job in ("publish", "dry-publish"):
            got = {s["with"].get("name") or s["with"]["pattern"]: s["with"]["path"] for _, s in self.steps(job)
                   if s.get("uses", "").startswith(DOWNLOAD)}
            self.assertEqual(got, {"result-*": "data/in/results", "pack-*": "data/in/packs", "routing-report":
                                   "data/in/routing-report", "inputs-*": "data/in/inputs", "shared-inputs": "data/in/shared"})

    def test_the_commands(self):
        GATHER = ('python3 build/weekly.py gather --results data/in/results --packs data/in/packs --planned "$PLANNED" '
                  '--routing-report data/in/routing-report/routing-report.json --missing data/in/missing.json --github')
        level = ('python3 build/fetch.py --level {} --shard "$SHARD" --states "$STATES" --osm-date "$OSM_DATE" '
                 '--have data/in/fetched --out data/osm/out')
        want = {
            "plan": ["python3 build/privacy_scan.py", "python3 build/matrix.py plan"],
            "ready": ['python3 build/matrix.py ready --states "$STATES" --osm-date "$OSM_DATE" --have data/in/fetched'],
            "inputs": ["python3 build/weekly.py setup", "python3 build/weekly.py inputs --store-release inputs --out data/out/shared"],
            "routing": ["python3 build/weekly.py setup", 'python3 build/weekly.py routing --extracts-from data/in/extracts '
                        '--states "$STATES" --out data/routing/out'],
            "state": ["python3 build/privacy_scan.py", "python3 build/weekly.py setup --mapd-from data/in/shared/mapd-tool",
                      'python3 build/weekly.py run --store-release inputs --extracts-from data/in/extracts \\\n'
                      '  --routing-from data/in/routing --shared-inputs data/in/shared --created-utc "$CREATED_UTC" "${args[@]}"',
                      "python3 build/weekly.py comma-status"],
            "publish": [GATHER, "python3 build/weekly.py publish --github --store-release inputs --inputs data/in/inputs "
                                "--shared-inputs data/in/shared",
                        "python3 build/weekly.py cleanup-drafts"],
            "dry-publish": [GATHER, "python3 build/weekly.py seed-local data/out/dry --before data/out/before",
                            "python3 build/weekly.py publish --local data/out/dry --store data/out/dry-store --inputs "
                            "data/in/inputs --shared-inputs data/in/shared",
                            "python3 build/weekly.py compare-catalog data/out/before/catalog.json data/out/dry/catalog/catalog.json",
                            "python3 build/weekly.py compare-catalog data/out/before/comma.json data/out/dry/catalog/comma.json"],
            **{f"fetch{i}": [level.format(i)] for i in (1, 2, 3, 4)}}
        for job, cmds in want.items():
            text = "\n".join(self.runs(job))
            for c in cmds:
                self.assertIn(c, text, job)
        for job in ("inputs", "routing", "state"):
            self.assertIn("sudo sh build/setup_ubuntu.sh", "\n".join(self.runs(job)), job)
        for job in ("publish", "dry-publish"):
            self.assertNotIn("comma-status", "\n".join(self.runs(job)), job)
        cleanup = [s for _, s in self.steps("publish") if "cleanup-drafts" in s.get("run", "")]
        self.assertEqual([s.get("if") for s in cleanup], ["failure() || cancelled()"])

    def test_the_kept_strings(self):
        self.assertIn("sudo sh build/setup_ubuntu.sh", self.text)
        self.assertIn("python3 build/weekly.py comma-status", self.text)
        self.assertNotIn("apt-get install", self.text)
        self.assertNotIn("named_builds", self.text)
        for name in list(self.jobs)[1:]:                         # a blank line before every job after the first
            self.assertTrue(f"\n\n  {name}:\n" in self.text, name)

    def test_every_shell_script_reads(self):
        with tempfile.TemporaryDirectory() as d:
            for i, (job, s) in enumerate((j, s) for j, s in self.steps() if "run" in s):
                self.assertNotIn("${{", s["run"], (job, s.get("name")))   # values reach a script through env only
                p = Path(d) / f"{i}.sh"
                p.write_text(s["run"], encoding="utf-8")
                r = subprocess.run(["bash", "-n", str(p)], capture_output=True, text=True)
                self.assertEqual(r.returncode, 0, (job, s.get("name"), r.stderr))

    def test_the_four_fetch_levels_are_one_job(self):
        def plain(i):
            j = json.loads(json.dumps(self.jobs[f"fetch{i}"]))
            del j["needs"]
            j.pop("if", None)
            j["steps"] = [s for s in j["steps"] if not s.get("uses", "").startswith(DOWNLOAD)]
            return json.dumps(j).replace(f"--level {i} ", "--level L ").replace(f"fetched-{i}-", "fetched-L-")
        for i in (2, 3, 4):
            self.assertEqual(plain(i), plain(1), f"fetch{i}")
            self.assertEqual(needs_of(self.jobs[f"fetch{i}"]), ["plan", f"fetch{i - 1}"])
        slots = [s for _, s in self.steps("fetch1") if s.get("uses", "").startswith(UPLOAD)]
        self.assertEqual([s["with"]["name"] for s in slots],
                         [f"extract-${{{{ steps.fetch.outputs.s{k} }}}}" for k in range(8)] + ["fetched-1-${{ matrix.shard }}"])
        self.assertEqual([s["with"]["path"] for s in slots[:-1]], [f"data/osm/out/{k}/" for k in range(8)])
        self.assertEqual([s["if"] for s in slots[:-1]],
                         [f"${{{{ always() && steps.fetch.outputs.s{k} != '' }}}}" for k in range(8)])
        routing = [s["with"] for _, s in self.steps("routing") if s.get("uses", "").startswith(UPLOAD)]
        self.assertEqual([(w["name"], w["path"]) for w in routing],
                         [(f"routing-{k}", f"data/routing/out/{k}/") for k in range(8)]
                         + [("routing-report", "data/out/routing-report.json"),
                            ("logs-routing", "data/out/logs\ndata/routing/logs\n")])  # the steps' and their tools' logs
        self.assertEqual((fetch.SLOTS, matrix.ROUTING_UPLOADS), (8, 8))

    def test_the_comparisons_tell_and_never_fail_the_job(self):
        """Both comparison steps, run by bash as GitHub runs them, against a stand-in for weekly.py that
        answers as told: same shape, three lines of differences, a crash, exit 1 with nothing printed."""
        stand_in = ("import os, sys\n"
                    "open('calls', 'a').write(' '.join(sys.argv[1:]) + '\\n')\n"
                    "how = os.environ['HOW']\n"
                    "if how == 'differ':\n    print('one\\ntwo\\nthree')\n    sys.exit(1)\n"
                    "sys.exit({'same': 0, 'crash': 2, 'silent': 1}[how])\n")
        for what in ("catalog", "comma"):
            script = next(s["run"] for _, s in self.steps("dry-publish") if s.get("name", "").startswith(f"Compare {what}.json"))
            cases = [("none", "", f"{what}: not compared, nothing is published yet"),
                     ("before", "", f"{what}: not compared, the dry run made no {what}.json"),
                     ("both", "same", f"{what}: same shape"),
                     ("both", "differ", f"{what}: 3 lines differ"),
                     ("both", "crash", f"{what}: the comparison failed (exit 2; see the log)"),
                     ("both", "silent", f"{what}: the comparison failed (exit 1; see the log)")]
            for files, how, line in cases:
                with tempfile.TemporaryDirectory() as d:
                    root = Path(d)
                    (root / "build").mkdir()
                    (root / "build" / "weekly.py").write_text(stand_in)
                    out = root / "data" / "out"
                    if files != "none":
                        (out / "before").mkdir(parents=True)
                        (out / "before" / f"{what}.json").write_text("{}")
                    if files == "both":
                        (out / "dry" / "catalog").mkdir(parents=True)
                        (out / "dry" / "catalog" / f"{what}.json").write_text("{}")
                    (root / "script.sh").write_text(script)
                    env = {**os.environ, "HOW": how, "GITHUB_STEP_SUMMARY": str(root / "summary")}
                    r = subprocess.run(["bash", "--noprofile", "--norc", "-eo", "pipefail", "script.sh"], cwd=root,
                                       env=env, capture_output=True, text=True)
                    self.assertEqual(r.returncode, 0, (what, how, r.stderr))
                    self.assertEqual((root / "summary").read_text(), line + "\n", (what, how))
                    calls = (root / "calls").read_text() if (root / "calls").exists() else ""
                    want = f"compare-catalog data/out/before/{what}.json data/out/dry/catalog/{what}.json\n"
                    self.assertEqual(calls, want if files == "both" else "", (what, how))
                    if how == "differ":
                        self.assertEqual((out / f"compare-{what}.txt").read_text(), "one\ntwo\nthree\n")


if __name__ == "__main__":
    unittest.main()
