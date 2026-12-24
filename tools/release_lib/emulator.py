"""Starting the finished app on an emulator of its own, before anything is published.

The build shrinks the published app, and no other test sees the shrunk one. A phone fetches its next
release with the app itself, so a release that crashes at its start could never be repaired.

Test builds are signed with another key and Android would not install a release over them, so this lane
of tools/round/ only ever holds builds signed for release. The app and its data stay on it from release to
release, as on a phone: install -r only, never an uninstall. What the app shows depends on that data: on a
new emulator it is the first page, not the map.

Every version that was tried stays on the emulator too. Tried again it would go over itself, and a crash
of its first start over an older version would not come back. So starts.json beside the APKs keeps every
start: a version that failed once is never started again, and a file is published only when it went over a
lower version code itself."""
from __future__ import annotations

import json
import os
import re
import tempfile
import time
from collections.abc import Iterator
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path

from .apks import APP_ID, Facts, sha256
from .outside import Refused, ask, run
from .publish import download_latest_apk

LANE = "r"
AVD = f"beamline_{LANE}"
ACTIVITY = f"{APP_ID}/{APP_ID}.app.MainActivity"
WATCH_S = 20
# Android logs "not responding" 5 seconds after an input that got no answer.
NOTICE_S = 7
# The longest wait for one answer; the longest one, an install, takes a few seconds.
ANSWER_S = 300
# Beyond the wait for a slot: emulator.sh gives the boot 5 minutes.
BOOT_S = 600
STARTS = "starts.json"


@contextmanager
def running() -> Iterator[None]:
    """The emulator is up inside this block, and stopped after it, whatever happened."""
    script = ["sh", "tools/round/emulator.sh", LANE]
    env = {"BL_SLOT_WAIT": "3600", **os.environ}
    try:
        code = run([*script, "start"], capture=False, env=env, timeout=int(env["BL_SLOT_WAIT"]) + BOOT_S).returncode
        if code == 75:
            raise Refused("no emulator slot became free, so the finished app was not started: run the same command again later with --skip-build")
        if code != 0:
            raise Refused(f"the emulator {AVD} did not start (exit {code}), so the finished app was not started; its messages are above")
        yield
    finally:
        # Only a note, so it never takes the place of what was seen of the app.
        try:
            stopped = run([*script, "stop"], capture=False, timeout=ANSWER_S).returncode == 0
        except Refused:
            stopped = False
        if not stopped:
            print(f"  note: the emulator {AVD} did not stop: {' '.join(script)} stop")


def adb(*words: str) -> str:
    return ask(["sh", "tools/round/adb.sh", LANE, *words], timeout=ANSWER_S)


def installed() -> tuple[int, str] | None:
    """The app's version code and name on the emulator; None when it is not there."""
    found = re.search(r"versionCode=(\d+).*?versionName=(\S+)", adb("shell", f"dumpsys package {APP_ID}"), re.S)
    return (int(found.group(1)), found.group(2)) if found else None


def process() -> str:
    """The app's process number, "" when it has none."""
    return adb("shell", f"pidof {APP_ID} || true").strip()


def read_starts(apk: Path) -> list[dict]:
    path = apk.with_name(STARTS)
    return json.loads(path.read_text(encoding="utf-8")) if path.is_file() else []


def refuse_a_failed_version(apk: Path, facts: Facts) -> None:
    """By its version code, not only by its file: another build of the version would go over the failed one."""
    for start in read_starts(apk):
        if start["version_code"] == facts.code and start["trouble"]:
            raise Refused(f"{facts.name} ({facts.code}) failed when it was started over {start['over']} at {start['utc']} "
                          f"({STARTS}), so it is not started again: {start['trouble']}\n{way_out(facts.code)}")


def keep_start(apk: Path, facts: Facts, over: tuple[int, str], trouble: str) -> None:
    start = {"utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"), "version_code": facts.code,
             "apk": apk.name, "sha256": sha256(apk), "over": in_words(over), "over_code": over[0], "trouble": trouble}
    apk.with_name(STARTS).write_text(json.dumps([*read_starts(apk), start], indent=1, ensure_ascii=False) + "\n", encoding="utf-8")


def step_up_was_seen(apk: Path, facts: Facts) -> bool:
    """This very file once went over a lower version code, and lived."""
    digest = sha256(apk)
    return any(s["sha256"] == digest and s["over_code"] < facts.code and not s["trouble"] for s in read_starts(apk))


def in_words(version: tuple[int, str]) -> str:
    return f"{version[1]} ({version[0]})"


def raise_code(code: int) -> str:
    return f"raise versionCode above {code} in android/app/build.gradle.kts"


def way_out(code: int) -> str:
    return f"mend it, {raise_code(code)} and build again"


def install_over_a_release(apk: Path, facts: Facts) -> tuple[int, str]:
    """Installs the finished [apk] over the version on the emulator, and says which one that was. An
    emulator without the app gets the last release first."""
    before = installed()
    if before is None:
        with tempfile.TemporaryDirectory() as folder:
            last = download_latest_apk(Path(folder))
            print(f"  no app on {AVD} yet: installing the last release first, {last.name}", flush=True)
            adb("install", "-r", str(last))
        before = installed()
        if before is None:
            raise Refused(f"the last release was installed on {AVD}, but Android does not list it")
    code = before[0]
    if code >= facts.code and before != (facts.code, facts.name):
        raise Refused(f"{AVD} holds {in_words(before)} from an earlier run, and a release only goes over a lower version code: {raise_code(code)}")
    if code == facts.code:
        print("  note: this version was on the emulator already, so this run does not show the step up from an older version")
    adb("install", "-r", str(apk))
    now = installed()
    if now != (facts.code, facts.name):
        found = f"{in_words(now)} is installed" if now else "no app is installed"
        raise Refused(f"after installing {apk.name}, {facts.name} ({facts.code}), {found}")
    return before


def start_and_watch(apk: Path) -> str:
    """Starts the app and watches it for WATCH_S seconds. Says what was wrong; "" when it opened its screen
    and its process lived, without a crash or a "not responding" in Android's log."""
    began = adb("shell", "date +%s").strip()
    opened = adb("shell", f"am start -S -W -n {ACTIVITY}")
    first = process()
    time.sleep(WATCH_S / 2)
    touch()
    time.sleep(WATCH_S / 2)
    touch()
    time.sleep(NOTICE_S)
    last = process()
    log = adb("shell", f"logcat -b events -d -T {began}.000 -s am_crash am_anr").splitlines()
    logged = [line for line in log if APP_ID in line]
    if logged:
        return f"{apk.name} crashed or stopped responding after its start. Android logged:\n  " + "\n  ".join(logged)
    if not first or last != first:
        return (f"{apk.name} did not stay alive: its process was {first or 'none'} after the start and "
                f"{last or 'none'} {WATCH_S + NOTICE_S} s later. Android logged no crash")
    if "Status: ok" not in opened:
        return f"{apk.name} runs, but did not open its screen. Android said:\n{opened.strip()}"
    return ""


def touch() -> None:
    """Android calls a frozen app "not responding" only when it leaves some input unanswered. This key does nothing."""
    adb("shell", "input keyevent SHIFT_LEFT")
