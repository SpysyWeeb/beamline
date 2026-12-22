"""update.json, the file phones read to find an update (format beamline-update/1, docs/app-updates-design.md 2).

The limits are those of the reader (AppUpdate.kt and AppUpdater.kt; a test compares them): a file beyond
them would make every phone say that it cannot read the update information."""
from __future__ import annotations

import json
import re
from pathlib import Path

from .apks import Facts, sha256
from .outside import Refused

MAX_FILE_BYTES = 64 * 1024
MAX_APK_BYTES = 300 * 1024 * 1024
MAX_NAME_CHARS = 40
APK_FILE = r"[A-Za-z0-9._-]{1,120}\.apk"
# What the notes may take of the file; the rest of it stays far below the difference.
MAX_NOTES_BYTES = MAX_FILE_BYTES - 4 * 1024


def check_notes(notes: str) -> None:
    """Asked before the build, so a long text does not cost two builds."""
    size = len(json.dumps(notes, ensure_ascii=False).encode("utf-8"))
    if not notes.strip() or size > MAX_NOTES_BYTES:
        raise Refused(f"--notes must be some text of at most {MAX_NOTES_BYTES} bytes (this is {size})")


def describe_apks(files: dict[str, Path]) -> dict[str, dict]:
    return {abi: {"file": p.name, "size": p.stat().st_size, "sha256": sha256(p)} for abi, p in sorted(files.items())}


def update_text(facts: Facts, notes: str, published_utc: str, apks: dict[str, dict]) -> str:
    check_notes(notes)
    if len(facts.name) > MAX_NAME_CHARS:
        raise Refused(f"the version name is longer than {MAX_NAME_CHARS} characters, the most the app reads")
    for apk in apks.values():
        if not re.fullmatch(APK_FILE, apk["file"]) or not 0 < apk["size"] <= MAX_APK_BYTES:
            raise Refused(f"{apk['file']} ({apk['size']} bytes): the app would refuse this file name or size")
    update = {
        "format": "beamline-update/1",
        "version_code": facts.code,
        "version_name": facts.name,
        "min_sdk": facts.min_sdk,
        "published_utc": published_utc,
        "notes": notes,
        "apks": apks,
    }
    return json.dumps(update, indent=1, ensure_ascii=False) + "\n"
