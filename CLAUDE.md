# Working on Beamline (for Claude Code sessions)

Beamline is an offline-first, driving-first Android navigation app (Kotlin, Compose, MapLibre, Valhalla on
the phone) with a small OpenStreetMap editor. One owner uses it daily and decides what is built and when a
release goes out. This file is how work on it is done; read it before changing anything.

## Where things are

- `README.md`: what the app is and how it is put together. `ROADMAP.md` and the GitHub issues: what is done
  and what is left (keep both current, see "After a release").
- `docs/architecture.md` (+ `architecture-downloads.md`, `architecture-saved-places.md`): the contract. Its
  rule ids (A4, K8, S12, PV2, N1-N5 ...) are cited everywhere. Its `// FILE:` blocks must equal the code.
- `docs/next-round.md`: every owner request since the start, in the owner's words, with the decisions and
  "*Built in 0.1.NN*" lines. The source of truth for intent; read the item before working on it.
- `docs/online-design.md`: the online features and the OSM editor. `docs/audits/`: the app audit and the
  play test with every finding. `docs/experiments/`: older batch reports.
- `docs/dev-setup.md`: setting up a new PC (SDK, emulators, test data, tools).
- `android/README.md`: modules, build, run, checks. `packbuilder/`: the state-pack build (Python).

## Build, test, emulators (docs/architecture.md 5.2, 5.3)

- Build only with `BL_SLOT_WAIT=3600 sh tools/round/gradle.sh <key> <:project:task ...>` (keys
  `p n s d m a i g r 0b`; each key has its own build folder `data/gradle/<key>/build`; three build slots; exit
  75 = the slot wait ran out, run it again). Never `./gradlew` by hand in a round, never `--stop`, never
  edit `~/.gradle`. Per-task `--rerun` (`:m:test --rerun`) forces fresh test results.
- Emulators only through `sh tools/round/emulator.sh <key> start|stop|status` (AVD `beamline_<key>`, port
  fixed per key; created on first start) and `sh tools/round/adb.sh <key> ...`. `start` keeps running while
  the emulator is up: start it in the background and poll `getprop sys.boot_completed`. At most three
  emulators at once. Stop every emulator you start. `beamline_r` (key `r`, port 5576) only ever holds builds
  signed for release: `tools/release.py` starts the finished app there. Never install a test build on it.
- Never run bare `adb` (a real phone may be plugged in). Never `uninstall` the app or clear its data, on an
  emulator or a phone: `install -r` only (saved places live only on the device). Never use emulator `m`
  for tests (the owner views the app in it).
- The app's own screen tests run with `am instrument` after `install -r` of both APKs, never
  `:app:connectedDebugAndroidTest` (it uninstalls the app). Library modules: `:module:connectedDebugAndroidTest`.
- `tools/round/play.py <lane> <command>`: drive an emulator like a person (screenshots, taps, typing, GPS,
  links). Play testers use it.
- Data files under `packbuilder/` are copied into the app by scripts (`android/routing/scripts/sync_data.py`,
  `copy_search_rules.py`, ...): edit the source, run the sync, check with `--check`.

## Rules every change keeps

- Contracts: `:core:api`, `:ui:theme`, `core/units`, `core/settings`, `core/location` and the Gradle files
  are frozen. Any change to them or to a `// FILE:` block is applied once, deliberately; then
  `python tools/check_contracts.py` (with `--freeze` only when a frozen file changed) must say both
  "all the same" and "all unchanged". Prefer additive changes with defaults.
- Every fix has a test that fails on the code before the fix and passes after (JVM where possible).
- Privacy (PV1-PV8): no log line names a place, a position, a query, a tag value or an OSM id. Before every
  push: `python android/scripts/check_private_logs.py scan` (0 breaches),
  `python android/scripts/check_network_rule.py scan` (0 findings) and
  `python android/scripts/check_network_rule.py privacy` (0 private addresses in tracked files; a sample
  address in a test comes from a documentation range such as 192.0.2.x). These are steps of the `scans` job
  on GitHub (next point). No new network classes or dependencies without the owner.
- Checks on GitHub (`.github/workflows/checks.yml`): every push to `main` or `dev` runs all three jobs:
  `scans`, `tests` (the JVM unit tests) and `python-tests` (the Python tests). After a push, read that run.
- Python tests: before a push that touches Python, run `python tools/ci/run_python_tests.py` (0 problems)
  after `git add`: it looks for test files among the tracked ones. Files it names as not run for a missing
  package run on GitHub only. A new test file (`test_*.py`, written with `unittest`) gets its line in the
  list `TESTS` there, in the same commit, or the job on GitHub is red.
- Nothing personal of the owner goes into tracked files, tests, commit messages or the public issues: no
  home position, real destinations or addresses the owner searched, no identity, accounts, device serials,
  health or service details. Tests use made-up or public places. The repo is PUBLIC.
- OpenStreetMap: debug and test builds talk only to OSM's test server. Real OSM uploads happen only
  through `tools/osm_fix`, and only after the owner says yes to each specific proposal.
- Texts in the app: plain, short, the app's tone; units through `:core:units`. US only (miles, mph).

## How a batch is done

The owner asks in plain words; the request goes into `docs/next-round.md` (owner's words quoted) and an
issue. Big batches use multi-agent workflows; small ones one engineer agent plus one independent reviewer.
The pattern that has worked (0.1.40-0.1.43):

1. Re-check: Sonnet agents confirm each item against today's code (some are already fixed).
2. Design and plan (Opus): one plan with exact contract changes, decisions (state them; use safe defaults),
   tests, and tracks that each own disjoint paths (o = app/online, p = nav/routing, m = map, s = search,
   d = drive, g = states/downloads, i = the rest of the app, last).
3. Wave 0 applies contract changes; the tracks build in parallel; track i wires the app.
4. Verify (Opus): every test fresh, device suites, on-device checks, scans.
5. Review (Opus) by a few dimensions; a skeptic (Opus) tries to refute each medium/high finding; fixers per
   module. Repeat review rounds until the reviewer would ship.
6. Emulator replay (Sonnet play testers with `tools/round/play.py`), then fixes, then a final gate.
7. Report to the owner in plain words with screenshots; the owner says whether to publish.

Agents: Sonnet for light work (reading, mapping code, checking, play testing, drafting), Opus for coding,
design and review. Never use Fable subagents. Give agents explicit briefs (scope, owned paths, rules,
tests first, logs) and verify their claims before reporting them.

Usage: the owner is on a plan with 5-hour and weekly limits. Check usage before a big job and between
phases; stop at 90 % of either window and resume after the reset; tell the owner the numbers.

## Releases

- Version in `android/app/build.gradle.kts` (`versionCode`, `versionName`), bumped in its own commit
  ("0.1.NN: <summary>") after the work commit.
- Publish only after the owner says yes: push `main`, then
  `python tools/release.py --publish --notes "<plain words for the app's update note>"` (builds two APKs
  signed with the owner's key, checks them, starts the finished app on `beamline_r`, creates the GitHub
  release; phones update from it). Before the
  build it runs the local scans and waits for GitHub's checks of exactly that commit (about 30 minutes at
  most); it refuses while a job is red, missing or unfinished. Without `--publish` it is a dry run.
- `--despite-checks "<reason>"` goes on although scans or checks are not green, without waiting. The results
  and the reason are kept only on the owner's PC (`data/releases/v<name>/checks.json`).
- `build.json` beside the APKs records the commit they were built from, what differed from it, and their
  SHA-256. APKs that do not fit it, or were built while files differed, are not published, also not with
  `--skip-build` (which takes the APKs of an earlier run).
- Exit code 0: all is well. 1: this run published nothing. 3: something is, or may be, on GitHub: do what the
  last lines say before running it again.
- Before anything is published the tool installs the universal APK over the build on `beamline_r`, starts it
  and watches it for 20 seconds: a crash, a "not responding", a dead process or an emulator that does not
  start stops the release, also with `--despite-checks`. It proves that the app opens, not that a route
  works. The phone-only APK cannot be started on this PC.
- `starts.json` beside the APKs keeps every start. A version that failed is never started again, and
  `--publish` refuses a file that never went over a lower version code itself. In both cases raise
  `versionCode` and build again.
- The surest way: push the version commit, make a dry run of it, then run `--publish --skip-build` with the
  same files, and commit nothing in between. A dry run before the last change costs a version code, and the
  raised version then goes over that earlier build, not over the last release. Always release from the same
  working copy: `starts.json` lies in its `data/` folder.
- Commits: identity `SpysyWeeb <SpysyWeeb@users.noreply.github.com>`, line endings LF, message in plain
  words, ending with `Co-Authored-By: Claude <model> <noreply@anthropic.com>`. No session links in commits.
  `starpilot/` at the repo root is a separate side project: never commit it.

## After a release

Tick the fixed checklist boxes and close finished issues, add the release to `ROADMAP.md` ("Recent
releases") and move what changed, and add "*Built in 0.1.NN*" lines to the `docs/next-round.md` items.
New owner requests get an item there and an issue.

## Talking with the owner

Plain, short English; say what changed for the driver, not the code. Ask before anything that is hard to
undo or public (publishing, real OSM uploads, deleting). Report test results faithfully, including what
could not be checked. The owner's own private notes for Claude are in `CLAUDE.local.md` (git-ignored, on the
owner's PC only).
