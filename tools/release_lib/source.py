"""The code a release is made from: its version, its commit, and the local scans."""
from __future__ import annotations

import re
import sys
from collections.abc import Sequence
from dataclasses import dataclass
from pathlib import Path

from .outside import REPO, Refused, ask, run

# The scans of the `scans` job in .github/workflows/checks.yml (a test compares the two lists).
SCANS = (
    "android/scripts/check_network_rule.py scan",
    "android/scripts/check_network_rule.py privacy",
    "android/scripts/check_private_logs.py selftest",
    "android/scripts/check_private_logs.py scan",
    "tools/check_contracts.py",
)


@dataclass(frozen=True)
class Tree:
    """The working copy at one moment: its commit, and the files that differ from it."""
    commit: str
    changes: tuple[str, ...]


def read_tree() -> Tree:
    """New files count only under android/, where the build picks them up; elsewhere they may lie about."""
    changed = ask(["git", "status", "--porcelain", "--untracked-files=no"]).splitlines()
    new = ask(["git", "ls-files", "--others", "--exclude-standard", "--", "android"]).splitlines()
    return Tree(ask(["git", "rev-parse", "HEAD"]).strip(), tuple(changed + [f"?? {p}" for p in new]))


def listed(changes: Sequence[str]) -> str:
    return "".join(f"\n  {c}" for c in changes[:20])


def clean_commit() -> str:
    """HEAD, when no file differs from it; otherwise a refusal."""
    tree = read_tree()
    if tree.changes:
        raise Refused(f"files differ from the last commit:{listed(tree.changes)}\ncommit and push first, so the release is the public code")
    return tree.commit


def pushed_commit() -> str:
    """HEAD, when it is exactly the public code; otherwise a refusal."""
    commit = clean_commit()
    ask(["git", "fetch", "-q", "origin"])
    if commit != ask(["git", "rev-parse", "origin/main"]).strip():
        raise Refused("HEAD is not origin/main: push main first")
    return commit


def refuse_if_moved(commit: str) -> None:
    """Asked again after the wait for GitHub, so an edit made meanwhile does not cost two builds."""
    now = clean_commit()
    if now != commit:
        raise Refused(f"HEAD is now {now[:10]}, but the checks were read for {commit[:10]}: run this again")


def find_line(path: str, pattern: str, what: str) -> str:
    m = re.search(pattern, (REPO / path).read_text(encoding="utf-8"), re.M)
    if not m:
        raise Refused(f"no line with {what} found in {path}")
    return m.group(1)


def declared_version() -> tuple[int, str]:
    """versionCode and versionName as the code says them (the finished APK must say the same)."""
    path = "android/app/build.gradle.kts"
    return int(find_line(path, r"^\s*versionCode = (\d+)\s*$", "versionCode")), find_line(path, r'^\s*versionName = "([^"]+)"\s*$', "versionName")


def local_path(key: str) -> Path:
    """A folder named in android/local.properties (written as Gradle and tools/round/env.sh read it)."""
    value = find_line("android/local.properties", rf"^{re.escape(key)}=(.+)$", key)
    return Path(value.strip().replace("\\:", ":").replace("\\\\", "/"))


def failed_scans() -> list[str]:
    """Runs every local scan, also after a failed one, and says which failed, with the end of their output."""
    failed = []
    for scan in SCANS:
        res = run([sys.executable, *scan.split()])
        if res.returncode != 0:
            failed.append(f"local scan `python {scan}` failed:\n    " + "\n    ".join((res.stdout + res.stderr).strip().splitlines()[-8:]))
    return failed
