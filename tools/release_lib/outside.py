"""The release tool's only way to other programs, and the refusal every step uses.

Every call to git, gh, Gradle, apksigner, aapt2, the emulator and the scans goes through run() here, so the tests
replace subprocess.run and nothing real is started."""
from __future__ import annotations

import json
import subprocess
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
GH_REPO = "SpysyWeeb/beamline"


class Refused(Exception):
    """The tool stops; the text says why and how to go on."""


def run(cmd: list[str], capture: bool = True, env: dict[str, str] | None = None,
        timeout: float | None = None) -> subprocess.CompletedProcess:
    """Runs a program from the repository root. A bad exit code is the caller's to judge; no answer within
    [timeout] seconds is a refusal."""
    try:
        return subprocess.run(cmd, cwd=REPO, capture_output=capture, text=True, encoding="utf-8", errors="replace", env=env, timeout=timeout)
    except FileNotFoundError:
        raise Refused(f"{cmd[0]} was not found on this PC") from None
    except subprocess.TimeoutExpired:
        raise Refused(f"`{' '.join(cmd[:4])}` gave no answer in {timeout} s") from None


def ask(cmd: list[str], timeout: float | None = None) -> str:
    """What a program printed; a bad exit code is a refusal with the program's own words."""
    res = run(cmd, timeout=timeout)
    if res.returncode != 0:
        raise Refused(f"`{' '.join(cmd[:3])}` failed (exit {res.returncode}): {res.stderr.strip() or 'no message'}")
    return res.stdout


def ask_github(path: str) -> dict:
    """One read of GitHub's API about the app's repository."""
    answer = ask(["gh", "api", f"repos/{GH_REPO}/{path}", "--method", "GET"])
    try:
        return json.loads(answer)
    except ValueError:
        raise Refused(f"GitHub's answer about {path} is not JSON: {answer[:80]!r}") from None
