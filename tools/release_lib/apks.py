"""The two APKs of a release: building them, the record of what they were built from, and what is in them."""
from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import zipfile
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path

from .outside import REPO, Refused, ask, run
from .source import find_line, listed, local_path, read_tree

# The owner's release certificate (CN=Beamline): its SHA-256 is public, printed by any APK signed with it.
OWNER_CERT_SHA256 = "d11c6247e6d28c8293fdb61dc10ef62198667327fa83c2e3bb969d6fee818d5f"
APP_ID = "io.github.spysyweeb.beamline"
BUILT_APK = REPO / "data/gradle/i/build/app/outputs/apk/release/app-release.apk"
UNIVERSAL = "universal"
ARM64 = "arm64-v8a"
RECORD = "build.json"


@dataclass(frozen=True)
class Facts:
    """What the finished APK says about itself."""
    code: int
    name: str
    min_sdk: int


def apk_paths(out: Path, name: str) -> dict[str, Path]:
    return {UNIVERSAL: out / f"beamline-{name}.apk", ARM64: out / f"beamline-{name}-arm64.apk"}


def sha256(p: Path) -> str:
    with open(p, "rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def build(files: dict[str, Path]) -> None:
    """Builds both APKs and writes the record: the commit, what differed from it before or after the
    build, and the checksum of each APK."""
    before = read_tree()
    for abi, path in files.items():
        print(f"  building {path.name} ...", flush=True)
        build_one(abi)
        shutil.copyfile(BUILT_APK, path)
    after = read_tree()
    moved = [f"HEAD moved to {after.commit[:10]}"] if after.commit != before.commit else []
    record = {
        "commit": before.commit,
        "differed": list(dict.fromkeys([*before.changes, *after.changes, *moved])),
        "built_utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "apks": {p.name: sha256(p) for p in files.values()},
    }
    (files[UNIVERSAL].parent / RECORD).write_text(json.dumps(record, indent=1) + "\n", encoding="utf-8")


def build_one(abi: str) -> None:
    BUILT_APK.unlink(missing_ok=True)  # so an older file is never taken for this build's
    cmd = ["sh", "tools/round/gradle.sh", "i", ":app:assembleRelease", "-q"] + ([f"-Pbeamline.abi={abi}"] if abi != UNIVERSAL else [])
    code = run(cmd, capture=False, env={"BL_SLOT_WAIT": "3600", **os.environ}).returncode
    if code == 75:
        raise Refused("no build slot became free: other builds are running; run the same command again later")
    if code != 0:
        raise Refused(f"the Gradle build failed (exit {code}); its messages are above")
    if not BUILT_APK.is_file():
        raise Refused(f"the Gradle build ended well but wrote no {BUILT_APK.name} in {BUILT_APK.parent}")


def check_record(files: dict[str, Path], commit: str, publish: bool) -> bool:
    """Refuses APKs that are not the ones the record names, or were built from another commit. True when
    they were built from [commit] alone; when not, only a dry run may go on."""
    again = "build again (leave out --skip-build)"
    path = files[UNIVERSAL].parent / RECORD
    if not path.is_file():
        raise Refused(f"no {RECORD} beside the APKs, so nothing says which code they are: {again}")
    record = json.loads(path.read_text(encoding="utf-8"))
    for p in files.values():
        if not p.is_file() or sha256(p) != record["apks"].get(p.name):
            raise Refused(f"{p.name} is missing or is not the file that was built: {again}")
    if record["commit"] != commit:
        raise Refused(f"the APKs were built from commit {record['commit'][:10]}, not from {commit[:10]}: {again}")
    if record["differed"]:
        text = f"the APKs were not built from the commit alone; before or after the build this differed:{listed(record['differed'])}\n"
        if publish:
            raise Refused(f"{text}commit and push what belongs to the release, then {again}")
        print(f"  note: {text}  they cannot be published")
    return not record["differed"]


def check_apks(files: dict[str, Path], code: int, name: str) -> Facts:
    """The facts both APKs agree on, after checking signer, native code, version and kind of build."""
    tools = local_path("sdk.dir") / "build-tools" / find_line("android/gradle/libs.versions.toml", r'^android-buildTools = "([^"]+)"', "android-buildTools")
    facts = set()
    for abi, path in files.items():
        check_signer(path, tools)
        check_native_code(path, abi)
        facts.add(read_facts(path, tools))
    if len(facts) != 1:
        raise Refused(f"the two APKs do not say the same about themselves: {facts}")
    found = facts.pop()
    if (found.code, found.name) != (code, name):
        raise Refused(f"the APKs are version {found.name} ({found.code}), but build.gradle.kts says {name} ({code}): build again")
    return found


def tool(folder: Path, *names: str) -> str:
    for name in names:
        if (folder / name).is_file():
            return str(folder / name)
    raise Refused(f"{names[0]} not found in {folder}: install these build-tools with the SDK manager")


def check_signer(path: Path, tools: Path) -> None:
    res = run([tool(tools, "apksigner", "apksigner.bat"), "verify", "--print-certs", str(path)], env=java_env())
    if res.returncode != 0 or f"certificate SHA-256 digest: {OWNER_CERT_SHA256}" not in res.stdout:
        raise Refused(f"{path.name}: not signed by the owner's certificate (is android/local.properties' key set?) {res.stderr.strip()}")


def java_env() -> dict[str, str]:
    """The environment for apksigner, which starts `java` from PATH: on a PC without one, the JDK of
    JAVA_HOME or of beamline.jdk in android/local.properties (as tools/round/env.sh does) is put on PATH."""
    env = dict(os.environ)
    if shutil.which("java"):
        return env
    jdk = Path(env["JAVA_HOME"]) if env.get("JAVA_HOME") else local_path("beamline.jdk")
    if not (jdk / "bin").is_dir():
        raise Refused("no java on PATH: install a JDK 17+, or set JAVA_HOME or beamline.jdk in android/local.properties")
    env["PATH"] = str(jdk / "bin") + os.pathsep + env.get("PATH", "")
    return env


def check_native_code(path: Path, abi: str) -> None:
    with zipfile.ZipFile(path) as z:
        abis = {n.split("/")[1] for n in z.namelist() if n.startswith("lib/") and n.count("/") >= 2}
    if abi != UNIVERSAL and abis != {abi}:
        raise Refused(f"{path.name}: native code for {sorted(abis)}, expected only {abi}")
    if abi == UNIVERSAL and ARM64 not in abis:
        raise Refused(f"{path.name}: the universal APK lacks {ARM64}")


def read_facts(path: Path, tools: Path) -> Facts:
    text = ask([tool(tools, "aapt2", "aapt2.exe"), "dump", "badging", str(path)])
    package = re.search(r"^package: name='([^']*)' versionCode='(\d+)' versionName='([^']*)'", text, re.M)
    min_sdk = re.search(r"^(?:minSdkVersion|sdkVersion):'(\d+)'", text, re.M)
    if not package or not min_sdk:
        raise Refused(f"{path.name}: aapt2 names no package, version or minimum Android version")
    if package.group(1) != APP_ID or re.search(r"^application-debuggable", text, re.M):
        raise Refused(f"{path.name}: not a release build of {APP_ID}")
    return Facts(int(package.group(2)), package.group(3), int(min_sdk.group(1)))
