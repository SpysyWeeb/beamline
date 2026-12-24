"""The release on GitHub: making it, and finding out what is really there."""
from __future__ import annotations

import http.client
import json
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from pathlib import Path

from .apks import UNIVERSAL, apk_paths, sha256
from .outside import GH_REPO, Refused, ask, ask_github, run

LATEST_UPDATE = f"https://github.com/{GH_REPO}/releases/latest/download/update.json"
TRY_AGAIN_S = 10
STATE_TRIES = 6
SERVED_TRIES = 60


@dataclass(frozen=True)
class OnGitHub:
    """What GitHub holds for one version. release: "none", "draft" (phones do not see it) or "published"."""
    release: str
    files: dict[str, str]           # file name -> "sha256:..." as GitHub reports it
    tag_commit: str                 # "" without a tag


def read_state(tag: str) -> OnGitHub:
    line = ask(["git", "ls-remote", "--tags", "origin", f"refs/tags/{tag}"]).split()
    tag_commit = line[0] if line else ""
    res = run(["gh", "release", "view", tag, "--repo", GH_REPO, "--json", "isDraft,assets"])
    if res.returncode != 0:
        # Only this answer means that there is none; no login or no network must not be read as "free".
        if "release not found" in res.stderr:
            return OnGitHub("none", {}, tag_commit)
        raise Refused(f"GitHub did not say whether release {tag} exists: {res.stderr.strip() or 'no message'}")
    found = json.loads(res.stdout)
    files = {a["name"]: a.get("digest") or "" for a in found["assets"] if a["state"] == "uploaded"}
    return OnGitHub("draft" if found["isDraft"] else "published", files, tag_commit)


def read_state_patiently(tag: str) -> OnGitHub:
    """read_state for the moment after publishing: the network may be away, or GitHub not show it yet."""
    last: OnGitHub | Refused = Refused("not asked")
    for attempt in range(STATE_TRIES):
        if attempt:
            time.sleep(TRY_AGAIN_S)
        try:
            last = read_state(tag)
        except Refused as e:
            last = e
        else:
            if last.release == "published" and last.tag_commit:
                break
    if isinstance(last, Refused):
        raise last
    return last


def delete_draft(tag: str) -> str:
    return f"delete the draft (gh release delete {tag} --repo {GH_REPO} --yes)"


def refuse_used_tag(tag: str) -> None:
    state = read_state(tag)
    if state.release == "draft":
        raise Refused(f"an unfinished draft of {tag} is on GitHub; phones do not see it: {delete_draft(tag)}, then run this again")
    if state.release == "published":
        raise Refused(f"release {tag} is published already: raise the version in android/app/build.gradle.kts")
    if state.tag_commit:
        raise Refused(f"tag {tag} exists without a release, at {state.tag_commit[:10]}: raise the version in android/app/build.gradle.kts, "
                      f"or, if {tag} was never published, delete the tag (git push origin --delete {tag})")


def latest_code() -> int | None:
    """The version code phones are offered now; None before the first release."""
    try:
        with urllib.request.urlopen(urllib.request.Request(LATEST_UPDATE, headers={"User-Agent": "beamline-release"}), timeout=30) as r:
            return int(json.loads(r.read().decode("utf-8"))["version_code"])
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return None
        raise Refused(f"could not read the latest release: {e}") from None
    except (OSError, http.client.HTTPException, ValueError, KeyError) as e:
        raise Refused(f"could not read the latest release: {type(e).__name__}: {e}") from None


def download_latest_apk(folder: Path) -> Path:
    """The universal APK of the latest release, fetched into [folder] and compared with GitHub's checksum."""
    release = ask_github("releases/latest")
    tag = release["tag_name"]
    apk = apk_paths(folder, tag.removeprefix("v"))[UNIVERSAL]
    digest = next((a.get("digest") for a in release["assets"] if a["name"] == apk.name), None)
    if not digest:
        raise Refused(f"GitHub names no checksum of {apk.name} in release {tag}")
    ask(["gh", "release", "download", tag, "--repo", GH_REPO, "--pattern", apk.name, "--dir", str(folder)])
    if digest != f"sha256:{sha256(apk)}":
        raise Refused(f"the fetched {apk.name} is not the file GitHub names in release {tag}: run this again")
    return apk


def wait_until_served(code: int) -> bool:
    """GitHub's "latest" address switches to a new release a minute or two later (2026-11-24)."""
    for attempt in range(SERVED_TRIES):
        if attempt:
            time.sleep(TRY_AGAIN_S)
        try:
            if latest_code() == code:
                return True
        except Refused:
            pass
    return False


def create(tag: str, commit: str, title: str, notes: str, paths: list[str]) -> str:
    """Makes the release with its files. Returns gh's complaint, "" when it had none: only read_state
    says what is really there."""
    try:
        res = run(["gh", "release", "create", tag, "--repo", GH_REPO, "--target", commit, "--title", title, "--notes", notes, *paths])
    except KeyboardInterrupt:
        return "interrupted"
    return "" if res.returncode == 0 else res.stderr.strip() or f"exit {res.returncode}"
