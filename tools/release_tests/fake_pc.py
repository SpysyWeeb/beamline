"""A pretend PC and a pretend GitHub for the release tool's tests.

The tool is copied into a temporary folder with the few project files it reads, and every way out of it
(subprocess.run, urllib.request.urlopen, time.sleep) is replaced: a call this file does not know is an
error, so no test can build, sign, tag, push or publish anything."""
from __future__ import annotations

import contextlib
import hashlib
import importlib
import io
import json
import shutil
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request
import zipfile
from pathlib import Path
from unittest import mock

TOOLS = Path(__file__).resolve().parents[1]
HEAD = "1" * 40
OTHER = "2" * 40
CERT = "d11c6247e6d28c8293fdb61dc10ef62198667327fa83c2e3bb969d6fee818d5f"
NAME, CODE = "0.2.0", 60
LAST = (59, "0.1.9")        # the release before this one


def job(name: str, conclusion: str | None = "success", steps: list[tuple[str, str]] = ()) -> dict:
    return {"name": name, "status": "completed" if conclusion else "in_progress", "conclusion": conclusion,
            "html_url": f"https://example.org/job/{name}", "steps": [{"name": n, "conclusion": c} for n, c in steps]}


def green_run() -> dict:
    return {"id": 1, "status": "completed", "jobs": [job("scans"), job("tests", steps=[("Unit tests", "success")]), job("python-tests")]}


class FakePc:
    """Set the fields to what a test needs, call release(...), then read calls, out and the release."""

    def __init__(self):
        self.root = Path(tempfile.mkdtemp(prefix="release-test-")).resolve()
        shutil.copyfile(TOOLS / "release.py", self.file("tools/release.py"))
        if (TOOLS / "release_lib").is_dir():
            shutil.copytree(TOOLS / "release_lib", self.root / "tools/release_lib", ignore=shutil.ignore_patterns("__pycache__"))
        self.file("android/app/build.gradle.kts").write_text(f'    versionCode = {CODE}\n    versionName = "{NAME}"\n')
        self.file("android/gradle/libs.versions.toml").write_text('android-minSdk = "26"\nandroid-buildTools = "36.0.0"\n')
        self.file("android/local.properties").write_text(f"sdk.dir={self.root}/sdk\nbeamline.jdk={self.root}/jdk\n")
        for tool in ("apksigner", "aapt2"):
            self.file(f"sdk/build-tools/36.0.0/{tool}").touch()
        self.file("jdk/bin/java").touch()
        self.out = self.root / "data/releases" / f"v{NAME}"

        self.head = self.origin_main = HEAD
        self.changed: list[str] = []        # `git status` lines of tracked files
        self.new_files: list[str] = []      # files git does not know, under android/
        self.on_build = lambda: None        # what happens to the working copy during a build
        self.gradle_exit = 0
        self.gradle_writes = True           # False: it ends well but leaves no APK
        self.gradle_env: dict[str, str] = {}
        self.app_code = "one"               # another text here makes another file, as changed code does
        self.failing_scan = ""
        self.apk_min_sdk, self.apk_code, self.apk_extra, self.signer = 26, CODE, "", CERT
        self.apk_id = "io.github.spysyweeb.beamline"
        self.arm64_min_sdk = 0              # 0: the same as the other APK
        self.native = {"universal": ["arm64-v8a", "x86_64"], "arm64-v8a": ["arm64-v8a"]}
        self.runs = [green_run()]
        self.on_sleep = lambda: None
        self.gh_down = False
        self.gh_nonsense = False            # `gh api` ends well, but its answer is no JSON
        self.tag_commit = ""
        self.release_data: dict | None = None    # {"isDraft": bool, "assets": {name: digest}}
        self.unfinished_upload = ""         # a file GitHub lists before it has all of it
        self.create = self.create_all       # what `gh release create` does
        self.last_apk = b"the last release" # what `gh release download` brings
        self.last_digest: str | None = "sha256:" + hashlib.sha256(self.last_apk).hexdigest()
        self.latest: list = [CODE - 1]      # answers of the latest address, the last one repeated
        self.serve_after_create = True

        self.on_emulator: tuple[int, str] | None = LAST     # the app's version there; None: no app
        self.emulator_exit = 0
        self.emulator_stop_exit: int | None = 0     # None: it goes off, but the script gives no answer
        self.emulator_up = False
        self.emulator_env: dict[str, str] = {}
        self.adb_hangs = False
        self.adb_refuses = ""               # what adb says when it refuses the install
        self.adb_forgets = False            # it says Success, but the old version stays
        self.app_opens = "Status: ok"       # what `am start -W` says
        self.app_dies_after = None          # seconds after its start, without a word in the log
        self.app_comes_back = False         # as a new process, after it died
        self.app_freezes_after = None       # seconds after its start; Android notices only when the app is given something to do
        self.app_thaws_after = 1_000_000    # seconds after its start; it answers again
        self.crashes_after = None           # seconds after its start; its process stays (the dialog is open)
        self.crashes_on_step_up = False     # only at its first start over an older version
        self.stepped_up = False
        self.logged: list[tuple[int, str]] = []     # Android's log: (second, line)
        self.started_at = 0

        self.calls: list[list[str]] = []
        self.slept = 0
        self.printed = ""

    def file(self, path: str) -> Path:
        p = self.root / path
        p.parent.mkdir(parents=True, exist_ok=True)
        return p

    def close(self):
        shutil.rmtree(self.root)

    # -- running the tool ---------------------------------------------------------------------------

    def release(self, *args: str, notes: str = "What changed") -> int:
        """main() with these arguments; the exit code is the one Python would end with."""
        self.printed = ""
        out = io.StringIO()
        with self.replaced(), contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
            with mock.patch.object(sys, "argv", ["release.py", "--notes", notes, *args]):
                try:
                    code = self.module("release").main()
                except SystemExit as e:
                    code = e.code
                    if isinstance(code, str):
                        print(code)
                        code = 1
                except KeyboardInterrupt:
                    code = 130
        self.printed = out.getvalue()
        return code

    def module(self, name: str):
        for loaded in [m for m in sys.modules if m.split(".")[0] in ("release", "release_lib")]:
            del sys.modules[loaded]
        with mock.patch.object(sys, "path", [str(self.root / "tools"), *sys.path]), mock.patch.object(sys, "dont_write_bytecode", True):
            return importlib.import_module(name)

    @contextlib.contextmanager
    def replaced(self):
        with mock.patch("subprocess.run", self.run), mock.patch("urllib.request.urlopen", self.urlopen), \
                mock.patch("time.sleep", self.sleep), mock.patch("shutil.which", lambda _: None):
            yield

    def called(self, *words: str) -> list[list[str]]:
        """The calls that begin with these words."""
        return [c for c in self.calls if c[:len(words)] == list(words)]

    # -- the stand-ins ------------------------------------------------------------------------------

    def sleep(self, seconds):
        self.slept += seconds
        self.on_sleep()

    def urlopen(self, request, timeout=None):
        answer = self.latest.pop(0) if len(self.latest) > 1 else self.latest[0]
        if isinstance(answer, Exception):
            raise answer
        return contextlib.closing(io.BytesIO(json.dumps({"version_code": answer}).encode()))

    def run(self, cmd, check=False, **kw):
        cmd = [str(c) for c in cmd]
        self.calls.append(cmd)
        code, out, err = self.answer(cmd, kw.get("env"), kw.get("timeout"))
        if check and code:
            raise subprocess.CalledProcessError(code, cmd, out, err)
        return subprocess.CompletedProcess(cmd, code, out, err)

    def answer(self, cmd, env, timeout) -> tuple[int, str, str]:
        program, words = Path(cmd[0]).name, cmd[1:]
        if program == "git":
            return self.git(words)
        if program == "gh":
            return (4, "", "error connecting to api.github.com") if self.gh_down else self.gh(words)
        if cmd[:2] == ["sh", "tools/round/gradle.sh"]:
            self.gradle_env = env or {}
            return self.gradle(words)
        if cmd[:3] == ["sh", "tools/round/emulator.sh", "r"]:
            self.emulator_env = env or self.emulator_env
            assert timeout, "without a time limit an emulator that hangs would hold the tool for ever"
            if cmd[3] == "stop" and self.emulator_stop_exit is None:
                self.emulator_up = False
                raise subprocess.TimeoutExpired(cmd, timeout)
            return self.emulator(*cmd[3:])
        if cmd[:3] == ["sh", "tools/round/adb.sh", "r"]:
            assert timeout, "without a time limit an emulator that hangs would hold the tool for ever"
            if self.adb_hangs:
                raise subprocess.TimeoutExpired(cmd, timeout)
            return self.adb(*cmd[3:]) if self.emulator_up else (1, "", "adb: device 'emulator-5576' not found")
        if cmd[0] == sys.executable:
            bad = self.failing_scan and self.failing_scan in " ".join(words)
            return (1, "one breach\n", "") if bad else (0, "0 breaches\n", "")
        if program == "apksigner":
            return 0, f"Signer #1 certificate SHA-256 digest: {self.signer}\n", ""
        if program == "aapt2":
            min_sdk = self.arm64_min_sdk if self.arm64_min_sdk and cmd[-1].endswith("-arm64.apk") else self.apk_min_sdk
            return 0, (f"package: name='{self.apk_id}' versionCode='{self.apk_code}' versionName='{NAME}'\n"
                       f"minSdkVersion:'{min_sdk}'\n{self.apk_extra}"), ""
        raise AssertionError(f"the tests know no stand-in for {cmd}")

    def git(self, words):
        if words[0] == "status":
            return 0, "".join(f"{c}\n" for c in self.changed), ""
        if words[0] == "ls-files":
            return 0, "".join(f"{f}\n" for f in self.new_files), ""
        if words[0] == "fetch":
            return 0, "", ""
        if words[0] == "rev-parse":
            return 0, {"HEAD": self.head, "origin/main": self.origin_main}[words[1]] + "\n", ""
        if words[0] == "ls-remote":
            return 0, f"{self.tag_commit}\trefs/tags/v{NAME}\n" if self.tag_commit else "", ""
        raise AssertionError(f"the tests know no stand-in for git {words}")

    def gradle(self, words):
        self.on_build()
        if self.gradle_exit:
            return self.gradle_exit, "", ""
        if not self.gradle_writes:
            return 0, "", ""
        abis = self.native["arm64-v8a" if "-Pbeamline.abi=arm64-v8a" in words else "universal"]
        with zipfile.ZipFile(self.file("data/gradle/i/build/app/outputs/apk/release/app-release.apk"), "w") as z:
            # ZipInfo has a fixed date, so the same code always makes the same file
            z.writestr(zipfile.ZipInfo("classes.dex"), self.app_code)
            for abi in abis:
                z.writestr(zipfile.ZipInfo(f"lib/{abi}/libroutes.so"), abi)
        return 0, "", ""

    def emulator(self, what):
        self.emulator_up = what == "start" and not self.emulator_exit
        return self.emulator_exit if what == "start" else self.emulator_stop_exit, "", ""

    def adb(self, *words) -> tuple[int, str, str]:
        """The answers are shortened copies of what Android 16 says."""
        if words[:2] == ("install", "-r"):
            if self.adb_refuses:
                return 1, "", self.adb_refuses
            if not self.adb_forgets:
                self.stepped_up = bool(self.on_emulator) and self.on_emulator[0] < self.apk_code
                self.on_emulator = (self.apk_code, NAME) if words[2] == str(self.out / f"beamline-{NAME}.apk") else LAST
            return 0, "Success\n", ""
        assert words[0] == "shell" and len(words) == 2, f"the tests know no stand-in for adb {words}"
        line = words[1]
        if line.startswith("dumpsys package "):
            if not self.on_emulator:
                return 0, f"Unable to find package: {self.apk_id}\n", ""
            return 0, "    versionCode={} minSdk=26 targetSdk=36\n    versionName={}\n".format(*self.on_emulator), ""
        if line == "date +%s":
            return 0, f"{int(self.slept)}\n", ""
        if line.startswith("am start "):
            self.started_at = self.slept
            if self.crashes_on_step_up and self.stepped_up:
                self.logged.append((self.slept + 2, self.crash()))
            self.stepped_up = False
            return 0, f"Stopping: {self.apk_id}\n{self.app_opens}\n", ""
        if line.startswith("pidof "):
            gone = self.app_dies_after is not None and self.slept - self.started_at >= self.app_dies_after
            return 0, "4343\n" if gone and self.app_comes_back else "" if gone else "4242\n", ""
        if line.startswith("input keyevent "):
            since_start = self.slept - self.started_at
            if self.app_freezes_after is not None and self.app_freezes_after <= since_start < self.app_thaws_after - 5:
                self.logged.append((self.slept + 5, f"I am_anr  : [0,4242,{self.apk_id},552091204,Input dispatching timed out"))
            return 0, "", ""
        if line.startswith("logcat ") and " am_crash am_anr" in line:
            log = list(self.logged)
            if self.crashes_after is not None:
                log.append((self.started_at + self.crashes_after, self.crash()))
            since = float(line.split(" -T ")[1].split()[0])
            return 0, "--------- beginning of events\n" + "".join(f"{text}\n" for second, text in log if since <= second <= self.slept), ""
        raise AssertionError(f"the tests know no stand-in for adb {words}")

    def crash(self) -> str:
        return f"I am_crash: [4242,0,{self.apk_id},552091204,java.lang.NoSuchMethodError,no a(),b.java,1,0]"

    def gh(self, words):
        if words[:2] == ["release", "view"]:
            if self.release_data is None:
                return 1, "", "release not found"
            assets = [{"name": n, "digest": d, "state": "starter" if n == self.unfinished_upload else "uploaded"}
                      for n, d in self.release_data["assets"].items()]
            return 0, json.dumps({"isDraft": self.release_data["isDraft"], "assets": assets}), ""
        if words[:2] == ["release", "create"]:
            return self.create([Path(w) for w in words if w.startswith(str(self.root))])
        if words[:2] == ["release", "download"]:
            assert words[2] == f"v{LAST[1]}", "another release was fetched"
            (Path(words[words.index("--dir") + 1]) / words[words.index("--pattern") + 1]).write_bytes(self.last_apk)
            return 0, "", ""
        if words[0] == "api":
            assert words[2:] == ["--method", "GET"], "only reading is allowed"
            if self.gh_nonsense:
                return 0, "<html>", ""
            path = words[1].split("?")[0].split("/")
            if path[-2:] == ["releases", "latest"]:
                names = f"beamline-{LAST[1]}.apk", f"beamline-{LAST[1]}-arm64.apk", "update.json"
                return 0, json.dumps({"tag_name": f"v{LAST[1]}", "assets": [{"name": n, "digest": self.last_digest} for n in names]}), ""
            if path[-1] == "runs":
                assert words[1].split("head_sha=")[1].split("&")[0] == HEAD, "the checks of another commit were asked for"
                return 0, json.dumps({"workflow_runs": [{"id": r["id"], "status": r["status"]} for r in self.runs]}), ""
            if path[-1] == "jobs":
                return 0, json.dumps({"jobs": next(r for r in self.runs if r["id"] == int(path[-2]))["jobs"]}), ""
        raise AssertionError(f"the tests know no stand-in for gh {words}")

    def create_all(self, paths):
        self.put_release(paths, draft=False)
        return 0, "", ""

    def release_is(self, draft: bool):
        self.release_data = {"isDraft": draft, "assets": {}}

    def release_files(self) -> list[str]:
        return list(self.release_data["assets"])

    def put_release(self, paths, draft: bool):
        self.release_data = {"isDraft": draft, "assets": {p.name: "sha256:" + hashlib.sha256(p.read_bytes()).hexdigest() for p in paths}}
        if not draft:
            self.tag_commit = self.head
            if self.serve_after_create:
                self.latest = [CODE]


def http_error(code: int) -> urllib.error.HTTPError:
    return urllib.error.HTTPError("https://example.org", code, "no", {}, None)
