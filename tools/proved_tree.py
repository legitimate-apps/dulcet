#!/usr/bin/env python3
"""Decide whether a push to main carries a tree its pull request already proved (spec §21.6).

`main` accepts only up-to-date branches, so a squash merge normally commits exactly the tree the pull
request's checks ran on. This finds that pull request and says so. It reads the GitHub API only, and
accepts nothing it could not establish: every doubt is a NotProved, and the caller runs everything.

  proved_tree.py CHECK [JOBS ...]      (each JOBS a space-separated list, possibly empty)
      Prints `reused=<pull request head sha>` as a step output when the pushed commit's tree was
      proved by CHECK's latest run on that head, with every named job green in the same run. Otherwise
      prints `reused=` and the reason on stderr. Exits 0 either way. Reads GITHUB_REPOSITORY,
      GITHUB_SHA, GITHUB_EVENT_NAME, GITHUB_REF and GITHUB_TOKEN; answers only for a push to main.

apple-ci names its planned legs because a green `apple-ci` alone is not enough: a dispatch
with conformance_only or discover_only is green on the same head without building any app.
"""

from __future__ import annotations

import json
import os
import re
import sys
import time
import urllib.request

GITHUB_ACTIONS_APP_ID = 15368
SHA = re.compile(r"[0-9a-f]{40}")


class NotProved(Exception):
    pass


def github(path: str) -> object:
    request = urllib.request.Request(f"https://api.github.com{path}", headers={
        "Authorization": f"Bearer {os.environ['GITHUB_TOKEN']}",
        "Accept": "application/vnd.github+json",
    })
    with urllib.request.urlopen(request, timeout=20) as response:
        return json.load(response)


def merged_head(repository: str, sha: str, get=github) -> str:
    """The head of the one pull request `sha` squash-merged into main, if their trees are identical."""
    try:
        pulls = [pull for pull in get(f"/repos/{repository}/commits/{sha}/pulls?per_page=100")
                 if pull["merged_at"] and pull["merge_commit_sha"] == sha and pull["base"]["ref"] == "main"
                 and pull["base"]["repo"]["full_name"] == repository]
        if len(pulls) != 1:
            raise NotProved(f"{len(pulls)} merged pull requests have this merge commit, not one")
        head = pulls[0]["head"]["sha"]
        if not SHA.fullmatch(head):
            raise NotProved("the pull request has no head sha")
        commit = get(f"/repos/{repository}/git/commits/{sha}")
        tree = commit["tree"]["sha"]
        if not SHA.fullmatch(tree) or tree != get(f"/repos/{repository}/git/commits/{head}")["tree"]["sha"]:
            raise NotProved(f"the tree differs from pull request head {head}")
        # A pull request's checks run on its head merged into main. That merge has the head's own
        # tree only when the head already contained main.
        if len(commit["parents"]) != 1:
            raise NotProved("the commit does not have exactly one parent")
        base = commit["parents"][0]["sha"]
        if get(f"/repos/{repository}/compare/{base}...{head}?per_page=1")["behind_by"] != 0:
            raise NotProved(f"pull request head {head} did not contain main's {base}")
        return head
    except NotProved:
        raise
    except Exception as error:  # noqa: BLE001 - no answer, or one of another shape, proves nothing
        raise NotProved(f"GitHub gave no usable answer ({type(error).__name__})") from None


def actions_checks(repository: str, sha: str, get=github) -> list[dict]:
    """Every check GitHub Actions itself reported on `sha`, latest attempt per run."""
    runs: list[dict] = []
    for page in range(1, 11):
        document = get(f"/repos/{repository}/commits/{sha}/check-runs?filter=latest&per_page=100&page={page}")
        runs += document["check_runs"]
        if len(runs) >= document["total_count"]:
            return [run for run in runs if run["app"]["id"] == GITHUB_ACTIONS_APP_ID]
        if not document["check_runs"]:
            break
    raise NotProved("the list of check runs is incomplete")


def proved_head(repository: str, sha: str, check: str, jobs: list[str], get=github) -> str:
    head = merged_head(repository, sha, get)
    try:
        runs = actions_checks(repository, head, get)
        latest = max((run for run in runs if run["name"] == check), key=lambda run: run["id"], default=None)
        if latest is None:
            raise NotProved(f"{check} did not run on {head}")
        suite = [run for run in runs if run["check_suite"]["id"] == latest["check_suite"]["id"]]
        for name in (check, *jobs):
            conclusions = [run["conclusion"] for run in suite if run["name"] == name]
            if conclusions != ["success"]:
                raise NotProved(f"{name} on {head} is {conclusions or 'missing'}, not success")
        return head
    except NotProved:
        raise
    except Exception as error:  # noqa: BLE001 - as above
        raise NotProved(f"GitHub gave no usable answer ({type(error).__name__})") from None


def main() -> int:
    check, jobs = sys.argv[1], " ".join(sys.argv[2:]).split()
    head = ""
    if (os.environ.get("GITHUB_EVENT_NAME"), os.environ.get("GITHUB_REF")) != ("push", "refs/heads/main"):
        reason = "only a push to main can reuse a pull request's checks"
    else:
        # The link from a commit to its pull request can appear a moment after the push does.
        for attempt in range(3):
            if attempt:
                time.sleep(5)
            try:
                head = proved_head(os.environ["GITHUB_REPOSITORY"], os.environ["GITHUB_SHA"], check, jobs)
                break
            except NotProved as error:
                reason = str(error)
    print(f"{check}: this tree was proved on pull request head {head}" if head
          else f"{check}: everything runs, because {reason}", file=sys.stderr)
    print(f"reused={head}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
