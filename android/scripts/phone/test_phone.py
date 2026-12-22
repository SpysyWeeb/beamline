"""Tests of the phone kit's first rule: no tap, picture or screen dump before the app has said that it
uses the made-up places (docs/architecture-saved-places.md PV7 items 1 and 6).

Standard library only, no phone: a stand-in answers in place of adb, and the clock is made up too.

    python3 -B -m unittest discover -s android/scripts/phone -v
"""
import argparse
import contextlib
import io
import json
import re
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import location_check  # noqa: E402
import phone  # noqa: E402
import run_sets  # noqa: E402

VIEW = ["--lat", "40.44", "--lon", "-80.0", "--zoom", "14"]
# Every command that starts the app, and those that touch it without a start of their own.
STARTING = {
    "settings": ["settings", "--style", "day"],
    "install": ["install", "a.tar"],
    "startup": ["startup", "--runs", "1", "--warmup", "0", *VIEW],
    "pan": ["pan", "--swipes", "2", *VIEW],
    "memory": ["memory", *VIEW],
    "shot": ["shot", "OUT/x.png", *VIEW],
    "shot --restart": ["shot", "OUT/x.png", "--restart", *VIEW],
    "gestures": ["gestures"],
}
JOINING = {"shot": ["shot", "OUT/x.png"], "pan": ["pan", "--swipes", "2"], "memory": ["memory"]}
TEST_SET, REFUSAL = "private data: test set", "private data: extra ignored, app already running"
LABELS = ("Day", "Back", "Frame rate", "Show my position", "Add a state from a pack file (.tar)")


class Clock:
    """Stands in for the time module: sleeping only moves the time on."""

    def __init__(self) -> None:
        self.now = 1000.0

    def time(self) -> float:
        return self.now

    def sleep(self, seconds: float) -> None:
        self.now += seconds


class StandIn:
    """A phone with the app on it. `answers_after`: seconds from a cold start with the test extra to
    the app's line, None for an app that never writes it (a release without test extras). `answer`:
    that line; REFUSAL when a service of the app had opened the owner's files before the first screen."""

    def __init__(self, clock: Clock, answers_after: float | None, answer: str = TEST_SET) -> None:
        self.clock, self.answers_after, self.answer = clock, answers_after, answer
        self.pid = 0  # 0: the app is not running
        self.last_pid = 4000
        self.log: list[tuple[float, str]] = []
        self.starts: list[str] = []
        self.stops = 0
        self.touches: list[tuple[str, bool]] = []  # (what, whether the app had answered by then)

    def cold_start(self, cmd: str = "") -> None:
        self.last_pid += 1
        self.pid = self.last_pid
        self.log = [(0, "Beamline: first map frame 300 ms"), (0, "Beamline: first fully rendered map frame 500 ms")]
        if "--es private_data test" in cmd and self.answers_after is not None:
            self.log.append((self.clock.now + self.answers_after, f"Beamline: {self.answer}"))

    def lines(self) -> list[str]:
        return [f"12-01 10:00:00.000 {self.pid} {self.pid} I {text}" for at, text in self.log if at <= self.clock.now]

    def touch(self, what: str) -> None:
        self.touches.append((what, any(TEST_SET in l for l in self.lines())))

    def adb(self, *args: str, binary: bool = False, timeout: float = 180) -> str | bytes:
        if args[0] == "logcat":
            return "\n".join(self.lines()) if f"--pid={self.pid}" in args else ""
        if "screencap" in args:
            self.touch("picture")
            return b"png"
        assert args[0] == "shell", args
        cmd = args[1]
        if cmd.startswith("am force-stop"):
            self.stops += 1
            self.pid = 0
        elif cmd.startswith("am start"):
            self.starts.append(cmd)
            if self.pid:
                self.log.append((0, f"Beamline: {REFUSAL}"))
            else:
                self.cold_start(cmd)
            return "TotalTime: 100"
        elif cmd.startswith("pidof"):
            return f"{self.pid}\n" if self.pid else ""
        elif "uiautomator dump" in cmd:
            self.touch("dump")
            nodes = "".join(f'<node text="{l}" bounds="[0,0][10,10]"/>' for l in LABELS)
            return f"<?xml version='1.0'?><hierarchy>{nodes}</hierarchy>"
        elif re.search(r"\binput (tap|swipe|keyevent)", cmd):
            self.touch("input")
            return "SENT"
        elif "mCurrentFocus" in cmd:
            return f"mCurrentFocus=Window{{1 u0 {phone.APP}/x}}"
        elif "SurfaceFlinger --list" in cmd:
            return f"SurfaceView[{phone.APP}/x](BLAST)#1"
        elif "SurfaceFlinger --latency" in cmd:
            return "8333333"
        return ""


class PhoneKit(unittest.TestCase):
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.out = Path(tmp.name)
        self.clock = Clock()
        for target, name, value in (
            (phone, "time", self.clock), (location_check, "time", self.clock),
            (phone, "OUT", self.out), (phone, "PRIVATE", self.out / "private"),
            (location_check, "PRIVATE", self.out / "private"),
            (phone, "adb_path", lambda: "no-adb"),
            (phone.Phone, "run", lambda _, *args, **kw: self.device.adb(*args, **kw)),
            (phone.subprocess, "run", mock.Mock(side_effect=AssertionError("a real process"))),
            (location_check.subprocess, "Popen", mock.Mock()),  # the streamed log of a location run
            (location_check, "puck_check", lambda png: {}),
        ):
            patch = mock.patch.object(target, name, value)
            patch.start()
            self.addCleanup(patch.stop)

    def kit(self, args: list[str], module=phone) -> str | None:
        """Runs one command of the kit as its own process would; the message it stopped with, or None."""
        argv = ["kit", "--serial", "stand-in", *(a.replace("OUT", str(self.out)) for a in args)]
        with mock.patch.object(sys, "argv", argv), contextlib.redirect_stdout(io.StringIO()):
            try:
                module.main()
            except SystemExit as e:
                return str(e.code)
        return None

    def memory_rows(self) -> list[str]:
        """The phases of the memory readings saved so far."""
        path = self.out / "results" / "memory.jsonl"
        return [json.loads(l)["phase"] for l in path.read_text(encoding="utf-8").splitlines()] if path.exists() else []

    def assert_all_after_the_answer(self) -> None:
        self.assertEqual([what for what, answered in self.device.touches if not answered], [])

    def test_a_phone_that_answers_is_measured_in_the_made_up_places(self):
        for name, args in STARTING.items():
            if name == "install":
                continue  # needs the system's file picker, which the stand-in does not play
            with self.subTest(name):
                self.device = StandIn(self.clock, answers_after=0)
                self.device.cold_start()  # the owner's own session is open
                self.assertIsNone(self.kit(args))
                self.assertGreaterEqual(self.device.stops, 1)
                self.assertIn("--es private_data test", self.device.starts[0])
                self.assert_all_after_the_answer()
                if name not in ("startup", "memory"):
                    self.assertTrue(self.device.touches)

    def test_a_phone_that_never_answers_is_not_touched(self):
        for answers_after in (None, 60):
            for name, args in STARTING.items():
                with self.subTest(name, answers_after=answers_after):
                    self.device = StandIn(self.clock, answers_after)
                    self.assertIn("private data: test set", self.kit(args) or "went on")
                    self.assertEqual(self.device.touches, [])

    def test_a_cold_start_that_the_app_refuses_is_not_touched(self):
        for name, args in STARTING.items():
            with self.subTest(name):
                self.device = StandIn(self.clock, answers_after=0, answer=REFUSAL)
                self.assertIn(TEST_SET, self.kit(args) or "went on")
                self.assertIn(REFUSAL, self.device.lines()[-1])
                self.assertEqual(self.device.touches, [])

    def test_a_late_answer_is_waited_for(self):
        for name in ("pan", "shot", "gestures", "settings"):
            with self.subTest(name):
                self.device = StandIn(self.clock, answers_after=8)
                self.assertIsNone(self.kit(STARTING[name]))
                self.assertTrue(self.device.touches)
                self.assert_all_after_the_answer()

    def test_the_owners_own_session_is_never_joined(self):
        for name, args in JOINING.items():
            with self.subTest(name):
                self.device = StandIn(self.clock, answers_after=0)
                self.device.cold_start()
                with mock.patch.object(phone, "LatencyPoller") as poller:
                    self.assertIn("private data: test set", self.kit(args) or "went on")
                poller.assert_not_called()
                self.assertEqual(self.device.touches, [])
                self.assertEqual(self.memory_rows(), [])

    def test_a_memory_reading_is_not_taken_from_an_app_opened_by_hand_during_the_idle_wait(self):
        self.device = StandIn(self.clock, answers_after=0)
        self.assertIsNone(self.kit(STARTING["memory"]))
        sleep = self.clock.sleep
        with mock.patch.object(self.clock, "sleep", lambda s: self.device.cold_start() if s == 180 else sleep(s)):
            self.assertIn(TEST_SET, self.kit(["memory", "--idle", "180", "--phase", "idle"]) or "went on")
        self.assertNotIn("idle", self.memory_rows())

    def test_a_long_idle_wait_may_push_the_line_out_of_the_phones_log(self):
        self.device = StandIn(self.clock, answers_after=0)
        self.assertIsNone(self.kit(STARTING["memory"]))
        sleep = self.clock.sleep
        with mock.patch.object(self.clock, "sleep", lambda s: self.device.log.clear() if s == 180 else sleep(s)):
            self.assertIsNone(self.kit(["memory", "--idle", "180", "--phase", "idle"]))
        self.assertIn("idle", self.memory_rows())

    def test_the_memory_sets_save_readings_of_the_made_up_places_only(self):
        for memory_set, rows in ((run_sets.memory_set, 5), (run_sets.memstart_set, 2)):
            for answers_after, saved in ((None, 0), (0, rows)):
                with self.subTest(memory_set.__name__, answers_after=answers_after):
                    (self.out / "results" / "memory.jsonl").unlink(missing_ok=True)
                    self.device = StandIn(self.clock, answers_after)
                    with mock.patch.object(run_sets, "call", lambda log, *args: self.kit(list(args))):
                        memory_set(argparse.Namespace(reps=1, tag="t"))
                    self.assertEqual(len(self.memory_rows()), saved)

    def test_a_later_command_joins_a_session_in_the_made_up_places(self):
        for name, args in JOINING.items():
            with self.subTest(name):
                self.device = StandIn(self.clock, answers_after=0)
                self.assertIsNone(self.kit(STARTING["memory"]))
                self.assertIsNone(self.kit(args))
                self.assertEqual(len(self.device.starts), 1)
                if name != "memory":
                    self.assertTrue(self.device.touches)
                self.assert_all_after_the_answer()

    def test_the_small_camera_move_before_a_pan_keeps_the_app_running(self):
        self.device = StandIn(self.clock, answers_after=0)
        self.assertIsNone(self.kit(STARTING["pan"]))
        self.assertEqual((len(self.device.starts), self.device.stops), (2, 1))

    def test_an_app_that_came_back_without_the_made_up_places_is_not_touched(self):
        self.device = StandIn(self.clock, answers_after=0)
        ph = phone.Phone("stand-in")
        ph.start()
        self.assertTrue(ph.guarded("input tap 1 1"))
        self.device.cold_start()  # it crashed and was opened by hand
        touched = list(self.device.touches)
        for act in (lambda: ph.guarded("input tap 1 1"), ph.nodes, ph.screenshot):
            with self.assertRaises(SystemExit):
                act()
        self.assertEqual(self.device.touches, touched)

    def test_location_runs_ask_for_the_position_lines_and_the_other_runs_do_not(self):
        self.device = StandIn(self.clock, answers_after=0)
        self.assertIsNone(self.kit(["--runs", "2"], location_check))
        self.assertEqual(len(self.device.starts), 2)
        for cmd in self.device.starts:
            self.assertIn("--es private_data test", cmd)
            self.assertIn("--ez location_log true", cmd)
        self.assertIn("picture", [what for what, _ in self.device.touches])
        self.assert_all_after_the_answer()

        self.device = StandIn(self.clock, answers_after=0)
        self.kit(STARTING["pan"])
        self.assertNotIn("location_log", " ".join(self.device.starts))

    def test_location_runs_stop_on_a_phone_that_never_answers(self):
        self.device = StandIn(self.clock, answers_after=None)
        self.assertIn("private data: test set", self.kit(["--runs", "2"], location_check) or "went on")
        self.assertEqual(self.device.touches, [])
        self.assertEqual(self.device.pid, 0)  # the app is stopped at the end all the same

    def test_a_location_run_whose_app_was_opened_by_hand_ends_and_leaves_no_log_reader_behind(self):
        self.device = StandIn(self.clock, answers_after=0)
        reader = location_check.subprocess.Popen
        reader.side_effect = lambda *args, **kw: self.device.cold_start() or reader.return_value
        self.assertIn("private data: test set", self.kit(["--runs", "1"], location_check) or "went on")
        self.assertEqual(self.device.touches, [])
        reader.return_value.terminate.assert_called_once()

    def test_pictures_and_dumps_are_taken_in_the_checked_functions_only(self):
        kit = [p for p in Path(phone.__file__).parent.glob("*.py") if p.name != Path(__file__).name]
        source = "".join(p.read_text(encoding="utf-8") for p in kit)
        for command in ('"screencap"', "uiautomator dump {"):
            self.assertEqual(source.count(command), 1, command)


if __name__ == "__main__":
    unittest.main()
