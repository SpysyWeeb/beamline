"""GitHub's checks (.github/workflows/checks.yml) of one commit: green, red, still running or never run."""
from __future__ import annotations

import time
from dataclasses import dataclass

from .outside import GH_REPO, Refused, ask_github

WORKFLOW = "checks.yml"
REQUIRED = ("scans", "tests", "python-tests")
# A tests job that skipped this step is green on GitHub but has tested nothing.
TESTS_STEP = "Unit tests"
POLL_S = 20
WAIT_S = 30 * 60
# GitHub needs a moment after a push before the run can be seen.
FIRST_RUN_S = 2 * 60

GREEN, WAITING, RED, NOT_RUN = "green", "waiting", "red", "not run"
BEST_FIRST = (GREEN, WAITING, RED, NOT_RUN)


@dataclass(frozen=True)
class Job:
    state: str
    url: str


def job_state(job: dict) -> str:
    if job["status"] != "completed":
        return WAITING
    tests_skipped = any(s["name"] == TESTS_STEP and s["conclusion"] == "skipped" for s in job.get("steps") or [])
    if job["conclusion"] == "skipped" or (job["conclusion"] == "success" and tests_skipped):
        return NOT_RUN
    return GREEN if job["conclusion"] == "success" else RED


def read_jobs(commit: str, no_run_yet: str = NOT_RUN) -> dict[str, Job]:
    """The best result of each job over all runs of [commit], whatever started them (a push, the schedule,
    by hand). A required job nobody has seen is waiting while a run still goes on; with no run at all it
    is [no_run_yet]."""
    runs = ask_github(f"actions/workflows/{WORKFLOW}/runs?head_sha={commit}&per_page=100")["workflow_runs"]
    jobs: dict[str, Job] = {}
    for r in runs:
        for j in ask_github(f"actions/runs/{r['id']}/jobs?per_page=100")["jobs"]:
            job = Job(job_state(j), j["html_url"])
            if j["name"] not in jobs or BEST_FIRST.index(job.state) < BEST_FIRST.index(jobs[j["name"]].state):
                jobs[j["name"]] = job
    going_on = any(r["status"] != "completed" for r in runs)
    unseen = Job(WAITING if going_on else NOT_RUN if runs else no_run_yet, f"https://github.com/{GH_REPO}/actions/workflows/{WORKFLOW}")
    for name in REQUIRED:
        if name not in jobs or (going_on and jobs[name].state == NOT_RUN):
            jobs[name] = unseen
    return {n: j for n, j in jobs.items() if n in REQUIRED or j.state != NOT_RUN}


def wait_for_jobs(commit: str) -> dict[str, Job]:
    """read_jobs, asked again while something is still running and nothing is red yet, or while GitHub
    gives no readable answer."""
    waited = 0
    while True:
        try:
            jobs = read_jobs(commit, no_run_yet=WAITING if waited < FIRST_RUN_S else NOT_RUN)
        except Refused as e:
            if waited >= WAIT_S:
                raise
            print(f"  asking GitHub again: {e}", flush=True)
        else:
            states = {j.state for j in jobs.values()}
            if WAITING not in states or RED in states or waited >= WAIT_S:
                return jobs
            print(f"  waiting for GitHub: {', '.join(n for n, j in sorted(jobs.items()) if j.state == WAITING)}", flush=True)
        time.sleep(POLL_S)
        waited += POLL_S


def problems(jobs: dict[str, Job]) -> list[str]:
    """One line per job that is not green: which, why, and where to look."""
    words = {
        RED: "is red",
        WAITING: "is not finished",
        NOT_RUN: f"never ran on this commit (start it: gh workflow run {WORKFLOW} --repo {GH_REPO} --ref main)",
    }
    return [f"GitHub check `{name}` {words[job.state]}: {job.url}" for name, job in sorted(jobs.items()) if job.state != GREEN]
