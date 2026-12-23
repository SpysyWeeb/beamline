"""The whole release tool, from its arguments to its last line, on a pretend PC (fake_pc.py).

    python -m unittest discover -s tools/release_tests
"""
import http.client
import json
import os
import sys
import unittest
import urllib.error
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
from fake_pc import CODE, HEAD, NAME, OTHER, FakePc, green_run, http_error, job  # noqa: E402

NOTHING = "This run published nothing"


class OnAPretendPc(unittest.TestCase):
    def setUp(self):
        self.pc = FakePc()
        self.addCleanup(self.pc.close)

    def refused(self, says: str, *args: str, built: bool = False):
        """The tool stops with exit code 1 and these words, and never reached GitHub's release."""
        code = self.pc.release(*args)
        self.assertEqual([], self.pc.called("gh", "release", "create"), "a release was made")
        self.assertEqual(built, bool(self.pc.called("sh")), "built or not")
        self.assertEqual(1, code, self.pc.printed)
        self.assertIn(says, self.pc.printed)
        self.assertIn(NOTHING, self.pc.printed)

    def built_before(self):
        """An earlier dry run of the same commit left its files."""
        self.assertEqual(0, self.pc.release(), self.pc.printed)
        self.pc.calls.clear()


class TheWholeWay(OnAPretendPc):
    def test_a_release_is_built_from_the_pushed_commit_and_published(self):
        self.assertEqual(0, self.pc.release("--publish"), self.pc.printed)
        [create] = self.pc.called("gh", "release", "create")
        self.assertEqual(HEAD, create[create.index("--target") + 1])
        self.assertEqual({"update.json", f"beamline-{NAME}.apk", f"beamline-{NAME}-arm64.apk"}, set(self.pc.release_files()))
        self.assertEqual(2, len(self.pc.called("sh")))

    def test_a_dry_run_builds_and_publishes_nothing(self):
        self.assertEqual(0, self.pc.release(), self.pc.printed)
        self.assertEqual([], self.pc.called("gh"))
        update = json.loads((self.pc.out / "update.json").read_text())
        self.assertEqual((CODE, NAME), (update["version_code"], update["version_name"]))

    def test_the_scans_come_first_then_the_checks_then_the_build(self):
        self.pc.release("--publish")
        order = [i for i, c in enumerate(self.pc.calls) if c[0] == sys.executable][-1], \
            self.pc.calls.index(self.pc.called("gh", "api")[0]), self.pc.calls.index(self.pc.called("sh")[0])
        self.assertEqual(sorted(order), list(order))

    def test_a_dry_run_says_how_to_go_on(self):
        self.pc.release()
        self.assertIn("publish with --publish --skip-build", self.pc.printed)
        self.pc.changed = [" M android/app/build.gradle.kts"]
        self.assertEqual(0, self.pc.release(), self.pc.printed)
        self.assertNotIn("--skip-build", self.pc.printed.splitlines()[-1])
        self.assertIn("commit and push first", self.pc.printed.splitlines()[-1])

    def test_the_output_says_that_nobody_started_the_app(self):
        self.pc.release()
        self.assertIn("was not started", self.pc.printed)


class RedChecks(OnAPretendPc):
    def test_a_red_scan_on_github_stops_the_release_before_the_build(self):
        self.pc.runs = [{"id": 1, "status": "completed", "jobs": [job("scans", "failure"), job("tests"), job("python-tests")]}]
        self.refused("GitHub check `scans` is red: https://example.org/job/scans", "--publish")

    def test_a_job_that_is_missing_stops_the_release(self):
        for name in ("scans", "tests", "python-tests"):
            with self.subTest(name):
                self.pc.runs = [{**green_run(), "jobs": [j for j in green_run()["jobs"] if j["name"] != name]}]
                self.refused(f"GitHub check `{name}` never ran on this commit", "--publish")

    def test_tests_that_never_ran_stop_the_release(self):
        self.pc.runs = [{"id": 1, "status": "completed", "jobs": [job("scans"), job("tests", "skipped"), job("python-tests")]}]
        self.refused("GitHub check `tests` never ran on this commit", "--publish")

    def test_a_green_tests_job_that_skipped_the_tests_does_not_count(self):
        self.pc.runs = [{"id": 1, "status": "completed", "jobs": [job("scans"), job("tests", steps=[("Unit tests", "skipped")]), job("python-tests")]}]
        self.refused("GitHub check `tests` never ran on this commit", "--publish")

    def test_green_tests_of_another_run_of_the_commit_count(self):
        self.pc.runs = [{"id": 1, "status": "completed", "jobs": [job("scans"), job("tests", "cancelled"), job("python-tests")]},
                        {"id": 2, "status": "completed", "jobs": [job("scans", "skipped"), job("tests")]}]
        self.assertEqual(0, self.pc.release("--publish"), self.pc.printed)

    def test_any_other_red_job_stops_the_release_too(self):
        self.pc.runs[0]["jobs"].append(job("python", "timed_out"))
        self.refused("GitHub check `python` is red", "--publish")

    def test_it_waits_for_a_run_that_has_not_begun_or_not_finished(self):
        states = [[], [{"id": 1, "status": "in_progress", "jobs": [job("scans", None)]}], [green_run()]]
        self.pc.runs = states.pop(0)
        self.pc.on_sleep = lambda: setattr(self.pc, "runs", states.pop(0)) if states else None
        self.assertEqual(0, self.pc.release("--publish"), self.pc.printed)
        self.assertEqual([], states)

    def test_it_does_not_wait_for_the_rest_when_one_job_is_red(self):
        self.pc.runs = [{"id": 1, "status": "in_progress", "jobs": [job("scans", "failure"), job("tests", None)]}]
        self.refused("GitHub check `scans` is red", "--publish")
        self.assertEqual(0, self.pc.slept)

    def test_a_skipped_job_is_waited_for_while_another_run_goes_on(self):
        self.pc.runs = [{"id": 1, "status": "completed", "jobs": [job("scans"), job("tests", "skipped")]},
                        {"id": 2, "status": "in_progress", "jobs": []}]
        self.pc.on_sleep = lambda: setattr(self.pc, "runs", [green_run()])
        self.assertEqual(0, self.pc.release("--publish"), self.pc.printed)
        self.assertGreater(self.pc.slept, 0)

    def test_a_short_network_fault_does_not_end_the_wait(self):
        self.pc.runs = [{"id": 1, "status": "in_progress", "jobs": [job("scans"), job("tests", None)]}]
        moments = [{"gh_down": True}, {"gh_down": False, "gh_nonsense": True}, {"gh_nonsense": False, "runs": [green_run()]}]
        self.pc.on_sleep = lambda: [setattr(self.pc, k, v) for k, v in moments.pop(0).items()] if moments else None
        self.assertEqual(0, self.pc.release("--publish"), self.pc.printed)
        self.assertEqual([], moments)

    def test_checks_that_stay_unreadable_are_refused_and_the_question_is_named(self):
        self.pc.gh_nonsense = True
        self.refused("actions/workflows/checks.yml/runs", "--publish")
        self.assertGreaterEqual(self.pc.slept, 30 * 60)
        self.pc.gh_nonsense = False
        self.pc.runs = [{"id": 1, "status": "in_progress", "jobs": [job("scans"), job("tests", None)]}]
        self.pc.on_sleep = lambda: setattr(self.pc, "gh_down", True)
        self.refused("actions/workflows/checks.yml/runs", "--publish")

    def test_a_written_reason_goes_on_when_the_checks_cannot_be_read(self):
        self.pc.gh_nonsense = True
        self.assertEqual(0, self.pc.release("--publish", "--despite-checks", "GitHub is out of order"), self.pc.printed)
        self.assertIn("could not be read", json.loads((self.pc.out / "checks.json").read_text())["not_green"][0])

    def test_it_does_not_wait_for_ever(self):
        self.pc.runs = [{"id": 1, "status": "in_progress", "jobs": [job("scans"), job("tests", None)]}]
        self.refused("GitHub check `tests` is not finished", "--publish")

    def test_a_push_without_any_run_is_refused(self):
        self.pc.runs = []
        self.refused("never ran on this commit", "--publish")

    def test_a_failing_local_scan_stops_a_dry_run_and_the_others_still_run(self):
        self.pc.failing_scan = "check_network_rule.py privacy"
        self.refused("local scan `python android/scripts/check_network_rule.py privacy` failed")
        self.assertEqual(5, len(self.pc.called(sys.executable)))

    def test_a_written_reason_goes_on_and_is_printed_and_kept(self):
        self.pc.runs = [{"id": 1, "status": "completed", "jobs": [job("scans", "failure"), job("tests"), job("python-tests")]}]
        self.assertEqual(0, self.pc.release("--publish", "--despite-checks", "a made-up address in a test"), self.pc.printed)
        self.assertIn("a made-up address in a test", self.pc.printed)
        kept = json.loads((self.pc.out / "checks.json").read_text())
        self.assertEqual((HEAD, "a made-up address in a test"), (kept["commit"], kept["reason_to_go_on"]))
        self.assertIn("`scans` is red", kept["not_green"][0])

    def test_an_empty_reason_is_none(self):
        self.assertEqual(2, self.pc.release("--publish", "--despite-checks", "  "))
        self.assertEqual([], self.pc.calls)


class WhichCode(OnAPretendPc):
    def test_unsaved_edits_and_new_source_files_stop_publishing(self):
        self.pc.changed = [" M docs/architecture.md"]
        self.refused("docs/architecture.md", "--publish")
        self.pc.changed, self.pc.new_files = [], ["android/app/src/main/kotlin/New.kt"]
        self.refused("android/app/src/main/kotlin/New.kt", "--publish")

    def test_an_unpushed_commit_is_not_published(self):
        self.pc.origin_main = OTHER
        self.refused("push main first", "--publish")

    def test_a_change_while_waiting_for_github_stops_before_the_build(self):
        for changed, head, says in (([" M docs/architecture.md"], HEAD, "docs/architecture.md"), ([], OTHER, "HEAD is now 2222222222")):
            self.pc.runs, self.pc.changed, self.pc.head = [], [], HEAD

            def meanwhile():
                self.pc.runs, self.pc.changed, self.pc.head = [green_run()], changed, head
            self.pc.on_sleep = meanwhile
            self.refused(says, "--publish")

    def test_a_file_edited_during_the_build_stops_publishing_and_is_named(self):
        self.pc.on_build = lambda: self.pc.changed.append(" M android/app/build.gradle.kts")
        self.refused("not built from the commit alone", "--publish", built=True)
        self.assertIn(" M android/app/build.gradle.kts", self.pc.printed)

    def test_a_commit_made_during_the_build_stops_publishing_and_is_named(self):
        self.pc.on_build = lambda: setattr(self.pc, "head", OTHER)
        self.refused("not built from the commit alone", "--publish", built=True)
        self.assertIn("HEAD moved to 2222222222", self.pc.printed)

    def test_files_of_an_earlier_run_of_this_commit_can_be_published(self):
        self.built_before()
        self.assertEqual(0, self.pc.release("--publish", "--skip-build"), self.pc.printed)
        self.assertEqual([], self.pc.called("sh"))
        record = json.loads((self.pc.out / "build.json").read_text())
        self.assertEqual((HEAD, []), (record["commit"], record["differed"]))

    def test_files_built_with_unsaved_edits_are_not_published(self):
        self.pc.changed = [" M android/app/build.gradle.kts"]
        self.built_before()
        self.pc.changed = []
        self.refused("not built from the commit alone", "--publish", "--skip-build")

    def test_an_edit_undone_during_the_build_still_counts(self):
        self.pc.changed = [" M android/app/build.gradle.kts"]
        self.pc.on_build = lambda: self.pc.changed.clear()
        self.built_before()
        self.refused("not built from the commit alone", "--publish", "--skip-build")

    def test_files_of_another_commit_are_not_published(self):
        self.pc.head = OTHER
        self.built_before()
        self.pc.head = HEAD
        self.refused("built from commit 2222222222, not from 1111111111", "--publish", "--skip-build")

    def test_a_replaced_file_is_not_published(self):
        self.built_before()
        with open(self.pc.out / f"beamline-{NAME}.apk", "ab") as f:
            f.write(b"x")
        self.refused("is not the file that was built", "--publish", "--skip-build")

    def test_files_without_a_record_are_not_used(self):
        self.built_before()
        (self.pc.out / "build.json").unlink(missing_ok=True)
        self.refused("no build.json", "--skip-build")


class TheBuildAndItsFiles(OnAPretendPc):
    def test_a_busy_pc_and_a_failed_build_are_said_in_words(self):
        self.pc.gradle_exit = 75
        self.refused("no build slot", "--publish", built=True)
        self.pc.gradle_exit = 1
        self.refused("the Gradle build failed (exit 1)", "--publish", built=True)

    def test_an_older_apk_is_never_taken_for_this_builds(self):
        self.built_before()
        self.pc.gradle_writes = False
        self.refused("wrote no app-release.apk", "--publish", built=True)

    def test_the_build_waits_an_hour_for_its_slot_unless_told_otherwise(self):
        with mock.patch.dict(os.environ):
            os.environ.pop("BL_SLOT_WAIT", None)
            self.pc.release()
            self.assertEqual("3600", self.pc.gradle_env["BL_SLOT_WAIT"])
            os.environ["BL_SLOT_WAIT"] = "5"
            self.pc.release()
            self.assertEqual("5", self.pc.gradle_env["BL_SLOT_WAIT"])

    def test_the_minimum_android_version_comes_from_the_apk(self):
        self.pc.apk_min_sdk = 29
        self.assertEqual(0, self.pc.release(), self.pc.printed)
        self.assertEqual(29, json.loads((self.pc.out / "update.json").read_text())["min_sdk"])

    def test_wrong_apks_are_refused(self):
        self.pc.apk_code = CODE + 1
        self.refused("build again", built=True)
        self.pc.apk_code, self.pc.apk_extra = CODE, "application-debuggable\n"
        self.refused("not a release build", built=True)
        self.pc.apk_extra, self.pc.signer = "", "0" * 64
        self.refused("not signed by the owner's certificate", built=True)

    def test_an_apk_of_another_app_is_refused(self):
        self.pc.apk_id = "org.example.other"
        self.refused("not a release build of io.github.spysyweeb.beamline", built=True)

    def test_two_apks_that_differ_in_what_they_say_are_refused(self):
        self.pc.arm64_min_sdk = 29
        self.refused("do not say the same", built=True)

    def test_an_apk_with_the_wrong_native_code_is_refused(self):
        self.pc.native["arm64-v8a"] = ["arm64-v8a", "x86_64"]
        self.refused("expected only arm64-v8a", built=True)
        self.pc.native = {"universal": ["x86_64"], "arm64-v8a": ["arm64-v8a"]}
        self.refused("the universal APK lacks arm64-v8a", built=True)

    def test_a_missing_version_line_is_named(self):
        self.pc.file("android/app/build.gradle.kts").write_text("nothing\n")
        self.refused("no line with versionCode found in android/app/build.gradle.kts")

    def test_notes_the_app_could_not_read_are_refused_before_the_build(self):
        code = self.pc.release(notes="x" * 70_000)
        self.assertEqual(1, code)
        self.assertIn("--notes", self.pc.printed)
        self.assertEqual([], self.pc.calls)


class BeforePublishing(OnAPretendPc):
    def test_a_version_not_above_the_latest_is_refused(self):
        self.pc.latest = [CODE]
        self.refused("is not above the latest release's")

    def test_a_latest_release_that_cannot_be_read_is_a_refusal(self):
        for trouble in (urllib.error.URLError("no network"), http_error(500)):
            self.pc.latest = [trouble]
            self.refused("could not read the latest release")

    def test_no_answer_about_the_release_is_not_read_as_free(self):
        self.pc.gh_down = True
        self.refused("GitHub did not say whether release", "--publish")

    def test_an_existing_release_draft_or_tag_is_refused_with_the_way_out(self):
        self.pc.tag_commit = OTHER
        self.refused("exists without a release", "--publish")
        self.pc.release_is(draft=True)
        self.refused(f"gh release delete v{NAME}", "--publish")
        self.pc.release_is(draft=False)
        self.refused("is published already", "--publish")


class AfterAFailure(OnAPretendPc):
    def publish(self) -> int:
        code = self.pc.release("--publish")
        self.assertEqual(1, len(self.pc.called("gh", "release", "create")), self.pc.printed)
        return code

    def test_nothing_arrived(self):
        self.pc.create = lambda paths: (1, "", "HTTP 502")
        self.assertEqual(1, self.publish())
        for words in ("HTTP 502", ": none", "files uploaded: 0 of 3", "Not published.", "--skip-build"):
            self.assertIn(words, self.pc.printed)

    def test_a_draft_was_left(self):
        def stop(paths):
            self.pc.put_release(paths[:1], draft=True)
            return 1, "", "upload failed"
        self.pc.create = stop
        self.assertEqual(3, self.publish())
        for words in (": draft", "files uploaded: 1 of 3", "Not published", f"gh release delete v{NAME}"):
            self.assertIn(words, self.pc.printed)

    def test_gh_reports_a_failure_but_the_release_is_out(self):
        def out_after_all(paths):
            self.pc.put_release(paths, draft=False)
            return 1, "", "connection reset"
        self.pc.create = out_after_all
        self.assertEqual(0, self.publish())
        for words in ("connection reset", ": published", "files uploaded: 3 of 3", "the latest address serves it"):
            self.assertIn(words, self.pc.printed)

    def test_an_interrupted_upload_is_looked_up_too(self):
        def interrupted(paths):
            self.pc.put_release(paths[:2], draft=True)
            raise KeyboardInterrupt
        self.pc.create = interrupted
        self.assertEqual(3, self.publish())
        self.assertIn("files uploaded: 2 of 3", self.pc.printed)

    def test_a_published_release_that_lacks_a_file(self):
        def incomplete(paths):
            self.pc.put_release(paths[:2], draft=False)
            return 0, "", ""
        self.pc.create = incomplete
        self.assertEqual(3, self.publish())
        self.assertIn("PUBLISHED, but not complete: gh release upload", self.pc.printed)

    def test_a_file_that_is_not_fully_uploaded_is_missing(self):
        self.pc.unfinished_upload = "update.json"
        self.assertEqual(3, self.publish())
        for words in ("files uploaded: 2 of 3", "missing: update.json", "PUBLISHED, but not complete", "--clobber"):
            self.assertIn(words, self.pc.printed)

    def test_gh_reports_success_but_github_does_not_show_the_release(self):
        def tag_only(paths):
            self.pc.tag_commit = HEAD
            return 0, "", ""

        def draft(paths):
            self.pc.put_release(paths, draft=True)
            return 0, "", ""
        for create in (lambda paths: (0, "", ""), tag_only, draft):
            self.pc.create = create
            self.assertEqual(3, self.publish(), self.pc.printed)
            self.assertIn(f"UNKNOWN whether v{NAME} was published", self.pc.printed)
            self.assertNotIn("Not published", self.pc.printed)
            self.assertNotIn("delete", self.pc.printed)
            self.pc.release_data, self.pc.tag_commit = None, ""
            self.pc.calls.clear()

    def test_a_published_release_whose_tag_is_not_visible_yet(self):
        def no_tag(paths):
            self.pc.put_release(paths, draft=False)
            self.pc.tag_commit = ""
            return 0, "", ""
        self.pc.create = no_tag
        self.assertEqual(3, self.publish())
        self.assertIn(f"PUBLISHED, but tag v{NAME} is not visible yet", self.pc.printed)
        self.assertNotIn("take it back", self.pc.printed)

    def test_an_error_or_a_stop_while_reporting_does_not_hide_the_release(self):
        def file_gone(paths):
            self.pc.put_release(paths, draft=False)
            paths[1].unlink()
            return 0, "", ""

        def stopped(paths):
            self.pc.put_release(paths, draft=False)
            self.pc.gh = mock.Mock(side_effect=KeyboardInterrupt)
            return 0, "", ""
        for create, why in ((file_gone, "FileNotFoundError"), (stopped, "interrupted")):
            self.pc.create = create
            self.assertEqual(3, self.publish(), self.pc.printed)
            for words in (f"UNKNOWN whether v{NAME} was published", why, "/releases before running this again"):
                self.assertIn(words, self.pc.printed)
            self.pc.release_data, self.pc.tag_commit, self.pc.latest = None, "", [CODE - 1]
            self.pc.calls.clear()

    def test_a_published_file_or_tag_that_is_not_ours(self):
        def other_file(paths):
            self.pc.put_release(paths, draft=False)
            self.pc.release_data["assets"]["update.json"] = "sha256:" + "0" * 64
            return 0, "", ""

        def other_tag(paths):
            self.pc.put_release(paths, draft=False)
            self.pc.tag_commit = OTHER
            return 0, "", ""
        for create in (other_file, other_tag):
            self.pc.create = create
            self.assertEqual(3, self.publish())
            self.assertIn("PUBLISHED, but not what was built", self.pc.printed)
            self.pc.release_data, self.pc.tag_commit, self.pc.latest = None, "", [CODE - 1]
            self.pc.calls.clear()

    def test_a_file_github_gave_no_checksum_for_is_said_not_to_be_compared(self):
        def no_checksum(paths):
            self.pc.put_release(paths, draft=False)
            self.pc.release_data["assets"]["update.json"] = None
            return 0, "", ""
        self.pc.create = no_checksum
        self.assertEqual(0, self.publish())
        self.assertIn("not compared, GitHub gave no checksum: update.json", self.pc.printed)

    def test_github_does_not_answer_after_the_upload(self):
        def gone(paths):
            self.pc.put_release(paths, draft=False)
            self.pc.gh_down = True
            return 1, "", "no network"
        self.pc.create = gone
        self.assertEqual(3, self.publish())
        self.assertIn(f"UNKNOWN whether v{NAME} was published", self.pc.printed)
        self.assertNotIn(NOTHING, self.pc.printed)

    def test_a_network_fault_while_waiting_does_not_hide_the_release(self):
        self.pc.serve_after_create = False
        self.pc.latest = [CODE - 1, urllib.error.URLError("away"), http_error(502), http.client.IncompleteRead(b""), CODE]
        self.assertEqual(0, self.publish())
        self.assertIn("the latest address serves it", self.pc.printed)

    def test_phones_that_never_see_it_are_not_a_success(self):
        self.pc.serve_after_create = False
        self.assertEqual(3, self.publish())
        self.assertIn("PUBLISHED", self.pc.printed)
        self.assertIn("phones are not offered it yet", self.pc.printed)


if __name__ == "__main__":
    unittest.main()
