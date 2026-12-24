"""Publish an app release on GitHub (docs/app-updates-design.md 5, item 41).

    python tools/release.py --notes "What changed"              # dry run: scan, build, check, write data/releases/v<name>/
    python tools/release.py --notes "What changed" --publish    # the same, then create the GitHub release
    python tools/release.py --notes "..." --skip-build          # reuse the APKs of an earlier run of the same commit

The owner decided (2026-11-24) that a release follows every batch they approve; this script is the
only way one is made. Its steps, each a function below or in tools/release_lib/:

 1. the version must be above the latest release. With --publish: no release or tag of it may exist, no
    tracked file and no new file under android/ may differ from the commit, and HEAD must be origin/main;
 2. the local scans run; with --publish GitHub's checks of exactly this commit must be green (it waits
    while they run). --despite-checks "<reason>" goes on although some are not; the results and the
    reason are kept in checks.json;
 3. two APKs are built, signed with the owner's key: the universal one, and an arm64-v8a one with
    -Pbeamline.abi. build.json keeps the commit, the files that differed from it before or after the
    build, and the SHA-256 of both APKs. APKs that do not fit this record are refused, so the record,
    and after publishing the tag and update.json, prove which commit an APK was built from. What git
    ignores is not covered: the overview map, the settings in local.properties, and any new source file
    that an ignore rule hides (as in a folder named build);
 4. both APKs must be signed by the owner's certificate, hold the right native code and carry the version;
 5. the universal APK is installed over the version on the emulator beamline_r (the last release, or one
    of an earlier run) and started: it must live for 20 seconds, without a crash or a "not responding" in
    Android's log. starts.json keeps the result, and a version that failed is refused from then on: a
    repaired one needs a higher versionCode. With --publish this very file must have gone over a lower
    version code, in this run or an earlier one: another build of a version that is on the emulator
    already needs a higher versionCode too. Only then update.json (format beamline-update/1, read by the
    app's AppUpdate.parse) is written from what the APKs say;
 6. with --publish the release is created at the commit, and the tool then asks GitHub what is there.

Exit code: 0 all is well, 1 this run published nothing, 3 something is, or may be, on GitHub and needs
a look (the last lines say what and how to go on). The build reads the key and its password from
android/local.properties; this script takes only two folder names (sdk.dir, beamline.jdk) from that
file. Standard library only. Tests: python -m unittest discover -s tools/release_tests
"""
from __future__ import annotations

import argparse
import json
import sys
import traceback
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path

from release_lib import apks, checks, emulator, publish, source, update
from release_lib.outside import GH_REPO, REPO, Refused


@dataclass(frozen=True)
class Ready:
    """A version that is built and checked."""
    name: str
    code: int
    commit: str
    notes: str
    files: list[Path]
    from_commit_alone: bool
    step_up_seen: bool

    @property
    def tag(self) -> str:
        return f"v{self.name}"


def written_reason(text: str) -> str:
    if not text.strip():
        raise argparse.ArgumentTypeError("write the reason")
    return text.strip()


def parse_args() -> argparse.Namespace:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--notes", required=True, help="what changed, for the release page and the app's note")
    ap.add_argument("--publish", action="store_true", help="create the GitHub release (otherwise a dry run)")
    ap.add_argument("--skip-build", action="store_true", help="use the APKs already in data/releases/v<name>/")
    ap.add_argument("--despite-checks", type=written_reason, metavar="REASON", help="go on although scans or checks are not green, and why")
    return ap.parse_args()


def main() -> int:
    a = parse_args()
    try:
        ready = prepare(a)
    except (Exception, KeyboardInterrupt) as e:
        print(f"stopped: {what_stopped(e)}\nThis run published nothing: it made no release and no tag and uploaded no file.")
        return 1
    if not a.publish:
        print(f"dry run: files in {ready.files[0].parent}; {how_to_go_on(ready)}")
        return 0
    return publish_release(ready)


def how_to_go_on(ready: Ready) -> str:
    if ready.from_commit_alone and ready.step_up_seen:
        return "publish with --publish --skip-build once this commit is pushed and its checks are green"
    # The files of this run stay on the emulator, so a changed build of the same version would go over them.
    return f"these files cannot be published. To publish: commit, push, {emulator.raise_code(ready.code)}, then build again with --publish"


def what_stopped(e: BaseException) -> str:
    """In words; an error nobody foresaw is also printed whole."""
    if isinstance(e, KeyboardInterrupt):
        return "interrupted"
    if isinstance(e, Refused):
        return str(e)
    traceback.print_exception(e)
    return f"{type(e).__name__}: {e}"


def prepare(a: argparse.Namespace) -> Ready:
    """Steps 1 to 5. Nothing here changes anything outside this PC."""
    update.check_notes(a.notes)
    code, name = source.declared_version()
    print(f"version {name} ({code})")
    check_version_is_free(code, f"v{name}", a.publish)
    commit = source.pushed_commit() if a.publish else source.read_tree().commit
    out = REPO / "data" / "releases" / f"v{name}"
    out.mkdir(parents=True, exist_ok=True)
    require_checks(out, commit, a.publish, a.despite_checks)
    files = apks.apk_paths(out, name)
    if not a.skip_build:
        if a.publish:
            source.refuse_if_moved(commit)
        apks.build(files)
    from_commit_alone = apks.check_record(files, commit, a.publish)
    facts = apks.check_apks(files, code, name)
    step_up_seen = start_finished_app(files, facts, a.publish)
    update_json = write_update(out, facts, a.notes, files)
    return Ready(name, code, commit, a.notes, [update_json, *files.values()], from_commit_alone, step_up_seen)


def check_version_is_free(code: int, tag: str, to_publish: bool) -> None:
    last = publish.latest_code()
    print(f"  latest published: {last}")
    if last is not None and code <= last:
        raise Refused(f"version code {code} is not above the latest release's {last}: raise it in android/app/build.gradle.kts")
    if to_publish:
        publish.refuse_used_tag(tag)


def require_checks(out: Path, commit: str, to_publish: bool, reason: str | None) -> None:
    """The local scans, then GitHub's checks of [commit]; what is not green stops the release, or is
    printed and kept beside a written [reason]."""
    print("local scans ...", flush=True)
    wrong = source.failed_scans()
    jobs: dict[str, checks.Job] = {}
    if to_publish and (reason or not wrong):
        print(f"GitHub's checks of {commit[:10]} ...", flush=True)
        try:
            jobs = checks.read_jobs(commit) if reason else checks.wait_for_jobs(commit)
            wrong += checks.problems(jobs)
        except Refused as e:
            wrong.append(f"GitHub's checks could not be read: {e}")
    if wrong and not reason:
        raise Refused("\n".join(wrong) + '\nmend it, or go on with --despite-checks "<reason>"')
    if wrong:
        print("NOT GREEN:\n" + "\n".join(wrong) + f"\ngoing on despite this. Reason given: {reason}")
    kept = {"commit": commit, "github": {n: [j.state, j.url] for n, j in sorted(jobs.items())}, "not_green": wrong, "reason_to_go_on": reason}
    (out / "checks.json").write_text(json.dumps(kept, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")


def start_finished_app(files: dict[str, Path], facts: apks.Facts, to_publish: bool) -> bool:
    """Refused unless the finished app, installed over the one on the emulator, starts and lives; refused too
    when its version failed at this before. True when this very file went over a lower version code, now or in
    an earlier run; when not, only a dry run may go on. The emulator has a PC's processor, so only the
    universal APK runs there."""
    apk = files[apks.UNIVERSAL]
    emulator.refuse_a_failed_version(apk, facts)
    print(f"starting {apk.name} on the emulator {emulator.AVD} ...", flush=True)
    with emulator.running():
        before = emulator.install_over_a_release(apk, facts)
        trouble = emulator.start_and_watch(apk)
        emulator.keep_start(apk, facts, before, trouble)
    if trouble:
        raise Refused(f"{trouble}\n{emulator.way_out(facts.code)}")
    step_up_seen = emulator.step_up_was_seen(apk, facts)
    if to_publish and not step_up_seen:
        raise Refused(f"this {apk.name} never went over an older version: {emulator.AVD} already held {emulator.in_words(before)}, from another build "
                      f"or from a run that broke off. So nobody saw what a phone does with it: {emulator.raise_code(facts.code)} and build again")
    print(f"  {apk.name} was installed over {emulator.in_words(before)} and started: after {emulator.WATCH_S} s it still ran, and Android logged no crash and no \"not responding\"\n"
          f"  note: {files[apks.ARM64].name} was not started: it is for phones only and does not run on this PC. The same build step shrinks both")
    return step_up_seen


def write_update(out: Path, facts: apks.Facts, notes: str, files: dict[str, Path]) -> Path:
    now = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    path = out / "update.json"
    path.write_text(update.update_text(facts, notes, now, update.describe_apks(files)), encoding="utf-8")
    for p in (path, *files.values()):
        print(f"  {p.name}  {p.stat().st_size / 1048576:.1f} MB")
    return path


def publish_release(ready: Ready) -> int:
    """Step 6. From here on only GitHub's own answer says what was done; whatever goes wrong before that
    answer is read and compared ends as "unknown", never as "nothing published"."""
    print(f"publishing {ready.tag} ...", flush=True)
    try:
        complaint = publish.create(ready.tag, ready.commit, f"Beamline {ready.name}", ready.notes, [str(p) for p in ready.files])
        if complaint:
            print(f"gh reported a failure: {complaint}\nasking GitHub what is there ...", flush=True)
        return report(ready, publish.read_state_patiently(ready.tag), gh_succeeded=not complaint)
    except (Exception, KeyboardInterrupt) as e:
        return unknown(ready.tag, what_stopped(e))


def unknown(tag: str, why: str) -> int:
    print(f"UNKNOWN whether {tag} was published: {why}\nlook at https://github.com/{GH_REPO}/releases before running this again")
    return 3


def report(ready: Ready, state: publish.OnGitHub, gh_succeeded: bool) -> int:
    """Says what is on GitHub, compared with what was built, and how to go on."""
    tag = ready.tag
    missing = [p for p in ready.files if p.name not in state.files]
    unproven = [p.name for p in ready.files if state.files.get(p.name) == ""]
    differing = [p.name for p in ready.files if state.files.get(p.name) not in (None, "", f"sha256:{apks.sha256(p)}")]
    print(f"on GitHub now:\n  release {tag}: {state.release}\n  tag {tag}: {state.tag_commit or 'none'}\n"
          f"  files uploaded: {len(ready.files) - len(missing)} of {len(ready.files)}"
          + "".join(f"\n  missing: {p.name}" for p in missing)
          + "".join(f"\n  not compared, GitHub gave no checksum: {n}" for n in unproven)
          + "".join(f"\n  NOT the file built here: {n}" for n in differing))
    if gh_succeeded and state.release != "published":
        return unknown(tag, f"gh reported success, but GitHub shows the release as \"{state.release}\"; it may only be late")
    if state.release == "none":
        if state.tag_commit:
            print(f"Not published, but the tag was made: delete it (git push origin --delete {tag}), then run the same command with --skip-build")
            return 3
        print("Not published. The built files are still good: run the same command again with --skip-build")
        return 1
    if state.release == "draft":
        print(f"Not published; phones do not see a draft: {publish.delete_draft(tag)}, then run the same command with --skip-build")
        return 3
    if differing or state.tag_commit not in ("", ready.commit):
        print(f"PUBLISHED, but not what was built from {ready.commit}: take it back from phones "
              f"(gh release edit {tag} --repo {GH_REPO} --draft), then publish a higher version")
        return 3
    if missing:
        print(f"PUBLISHED, but not complete: gh release upload {tag} --repo {GH_REPO} --clobber " + " ".join(str(p) for p in missing))
        return 3
    if not state.tag_commit:
        print(f"PUBLISHED, but tag {tag} is not visible yet. Do not publish again; look in a while with "
              f"git ls-remote --tags origin {tag}: it must name {ready.commit}")
        return 3
    return report_served(ready)


def report_served(ready: Ready) -> int:
    page = f"https://github.com/{GH_REPO}/releases/tag/{ready.tag}"
    print("waiting until the address phones read serves it ...", flush=True)
    try:
        served = publish.wait_until_served(ready.code)
    except KeyboardInterrupt:
        served = False
    if served:
        print(f"published {page} (the latest address serves it)")
        return 0
    print(f"PUBLISHED {page}, but phones are not offered it yet. Do not publish again; look in a while at {publish.LATEST_UPDATE}")
    return 3


if __name__ == "__main__":
    sys.exit(main())
