#!/usr/bin/env python3
"""Resolve a release.yml dispatch into one fixed, validated release plan (spec §22).

Input comes from the environment (RELEASE_CHANNEL, RELEASE_PLATFORM, RELEASE_DRY_RUN,
RELEASE_REF) and the plan is printed as GitHub step outputs (key=value lines). No secret is read
here, so this runs before any signing material is decoded.

Every (channel, platform) pair maps to exactly one scheme, bundle identifier and provisioning
profile. A pair without an entry is refused with the reason, never approximated by a neighbour:
a DEV dispatch that silently resolved to the PROD identity would be the most permanent mistake
this workflow can make (a bundle identifier freezes on its first upload).
"""

from __future__ import annotations

from pathlib import Path
import json
import os
import re
import sys
import urllib.error
import urllib.request

sys.path.insert(0, str(Path(__file__).resolve().parent))
from proved_tree import NotProved, merged_head  # noqa: E402
from required_checks import load_required_checks  # noqa: E402


TEAM_ID = "3LTL47SJ8C"
PROJECT = Path("apple/project.yml")
# Universal purchase (spec §22.2): exactly two identifiers, one App Store Connect record each, and
# every platform of a channel ships under its channel's identifier. Build numbers are taken across
# the whole family so the two records never hand out overlapping numbers.
FAMILY = "com.legitimateapps.dulcet"

# target is the project.yml target the scheme archives; its PROVISIONING_PROFILE_SPECIFIER must
# equal profile_name (tools/test-release-channel holds the two together).
PLANS: dict[tuple[str, str], dict[str, str]] = {
    ("dev", "macos"): {
        "scheme": "DulcetMac",
        "target": "DulcetMac",
        "bundle_id": "com.legitimateapps.dulcet.dev",
        "profile_name": "Dulcet CI Mac Dev App Store",
        "destination": "generic/platform=macOS",
        "package_kind": "pkg",
    },
    ("dev", "ios"): {
        "scheme": "DulcetiOS",
        "target": "DulcetiOS",
        "bundle_id": "com.legitimateapps.dulcet.dev",
        "profile_name": "Dulcet CI Dev iOS App Store",
        "destination": "generic/platform=iOS",
        "package_kind": "ipa",
    },
    ("dev", "tvos"): {
        "scheme": "DulcetTV",
        "target": "DulcetTV",
        "bundle_id": "com.legitimateapps.dulcet.dev",
        "profile_name": "Dulcet CI Dev tvOS App Store",
        "destination": "generic/platform=tvOS",
        "package_kind": "ipa",
    },
    ("prod", "macos"): {
        "scheme": "DulcetMacRelease",
        "target": "DulcetMacRelease",
        "bundle_id": "com.legitimateapps.dulcet",
        "profile_name": "Dulcet CI Mac App Store",
        "destination": "generic/platform=macOS",
        "package_kind": "pkg",
    },
    # Same record as PROD macOS (universal purchase). The PROD cut gate applies as for macOS.
    ("prod", "ios"): {
        "scheme": "DulcetiOSRelease",
        "target": "DulcetiOSRelease",
        "bundle_id": "com.legitimateapps.dulcet",
        "profile_name": "Dulcet CI iOS App Store",
        "destination": "generic/platform=iOS",
        "package_kind": "ipa",
    },
}

REFUSALS: dict[tuple[str, str], str] = {
    ("prod", "tvos"): "there is no PROD tvOS target yet; tvOS ships to DEV only",
}


class PlanError(Exception):
    pass


def target_block(project_text: str, target: str) -> str:
    """Return the lines of one `targets:` entry of project.yml (indent 2 under `targets:`)."""
    lines = project_text.splitlines()
    try:
        start = lines.index("targets:")
    except ValueError as error:
        raise PlanError("apple/project.yml has no targets: mapping") from error
    body: list[str] = []
    inside = False
    for line in lines[start + 1:]:
        if line and not line.startswith(" "):
            break
        if re.fullmatch(r"  [A-Za-z0-9_]+:\s*", line):
            if inside:
                break
            inside = line.strip() == f"{target}:"
            continue
        if inside:
            body.append(line)
    if not body:
        raise PlanError(f"apple/project.yml has no target named {target}")
    return "\n".join(body)


def setting(block: str, name: str) -> list[str]:
    return re.findall(rf'(?m)^\s+{re.escape(name)}:\s*"?([^"\n]*?)"?\s*$', block)


def marketing_version(project_text: str) -> str:
    head = project_text.split("\ntargets:", 1)[0]
    values = setting(head, "MARKETING_VERSION")
    if len(values) != 1 or not re.fullmatch(r"\d+(\.\d+){0,2}", values[0]):
        raise PlanError("apple/project.yml must declare exactly one numeric project-level MARKETING_VERSION")
    return values[0]


def resolve(channel: str, platform: str, dry_run: str, ref: str, project_text: str) -> dict[str, str]:
    if ref != "refs/heads/main":
        raise PlanError(f"releases are cut from refs/heads/main only; this dispatch ran on {ref!r}")
    # Exact spellings only. A value that merely looks false must never be read as "upload".
    if dry_run not in ("true", "false"):
        raise PlanError(f"dry_run must be exactly 'true' or 'false', got {dry_run!r}")
    key = (channel, platform)
    if key in REFUSALS:
        raise PlanError(f"{channel}/{platform} refused: {REFUSALS[key]}")
    if key not in PLANS:
        raise PlanError(f"unknown channel/platform {channel!r}/{platform!r}")
    plan = dict(PLANS[key])
    profiles = setting(target_block(project_text, plan["target"]), "PROVISIONING_PROFILE_SPECIFIER")
    if profiles != [plan["profile_name"]]:
        raise PlanError(
            f"{plan['target']} signs with {profiles} in apple/project.yml, but this plan installs "
            f"{plan['profile_name']!r}; the archive would not find its profile"
        )
    plan.update(
        channel=channel,
        platform=platform,
        upload="true" if dry_run == "false" else "false",
        marketing_version=marketing_version(project_text),
        family_bundle_id=FAMILY,
        # DEV builds are marked internal-only at export, so no DEV binary can reach external
        # TestFlight or App Store review even if someone tried (spec §22.2).
        internal_only="true" if channel == "dev" else "false",
        application_identifier=f"{TEAM_ID}.{plan['bundle_id']}",
    )
    return plan


def prod_gate(marketing: str, tags_at_head: list[str], check_runs: list[dict[str, str]],
              required: set[str]) -> None:
    """Spec §22.1's PROD cut gate, as far as a workflow can check it.

    A hand-cut `v<MARKETING_VERSION>` tag must point at the dispatched commit, and every required
    status check must have concluded `success` on that exact commit. The conformance suite runs
    inside those checks. "FEATURES.yml shows no undeclared regression" is parity-gate's verdict,
    which is one of the required checks.
    """
    expected_tag = f"v{marketing}"
    if expected_tag not in tags_at_head:
        raise PlanError(
            f"PROD needs the tag {expected_tag} on the dispatched commit; found {sorted(tags_at_head)}"
        )
    require_green(check_runs, required, "PROD needs every required check green on this commit")


# spec §21.6: the merge gate (pull requests and pushes to main) runs apple-ci without its conformance
# legs, and skips the platform legs too when nothing Apple-affecting changed; a full dispatch runs
# every leg. So a green required check on main does not mean the live-server
# conformance ran. What a PROD build ships must (DEV needs only the merge gate, 2026-11-16): every required check AND every Apple leg --
# the platform legs and every conformance job -- green on the exact commit. A skipped leg reports
# `skipped`, never `success`, so a run that planned less than everything cannot satisfy this.
# All Apple checks must belong to the same check suite as the latest apple-ci aggregator;
# a PR's platform success cannot fill in for a conformance-only dispatch's skipped platform.
# The iPad/iPhone job is a matrix whose check runs carry its members' names, one per device.
# The three legs one planned platform run splits into (spec §28, 2026-12-08): iOS, macOS and tvOS.
# The merge gate needs all three, since a leg that was planned but did not succeed proves nothing.
PLATFORM_LEGS = ("apple-platform", "apple-platform-macos", "apple-platform-tvos")
FULL_RUN_JOBS = {*PLATFORM_LEGS, "apple-conformance-core", "apple-conformance-ipad",
                 "apple-conformance-iphone", "apple-conformance-connections",
                 "apple-conformance-connections-iphone", "apple-conformance-connections-ipad",
                 "apple-conformance-connections-tvos"}
# On a push to main these checks can be green because the pull request's run was (tools/proved_tree.py).
# PROD ships only what ran on its own commit, so it also needs the jobs such a run skips.
OWN_RUN_JOBS = {
    "core-ci": {"core-build", "conformance-env-linux", "android-emulator (phone)", "android-emulator (tv)"},
    "parity-gate": {"parity-checks"},
}


def latest_actions_checks(check_runs: list[dict]) -> dict[str, dict]:
    # The API can return several suites for the same commit. Use check IDs, not response order,
    # to select the latest attempt of each name; filter=latest applies within each check suite.
    latest = {}
    for run in sorted(check_runs, key=lambda run: run.get("id", 0)):
        if run.get("app") == "github-actions":
            latest[run["name"]] = run
    return latest


def require_green(check_runs: list[dict], names: set[str], reason: str) -> None:
    # Only GitHub Actions' own runs count: a third-party app can post a check run with any name.
    latest = {name: run.get("conclusion") for name, run in latest_actions_checks(check_runs).items()}
    missing = sorted(name for name in names if latest.get(name) != "success")
    if missing:
        raise PlanError(
            f"{reason}; not green: "
            + ", ".join(f"{name}={latest.get(name)}" for name in missing)
        )


def merge_gate_suite(check_runs: list[dict]) -> int | None:
    """The newest apple-ci check suite whose aggregator and platform legs all succeeded.

    That is the merge gate as a push to main runs it (spec §21.6): every Apple app built, the Kit
    tests and the UI smoke. Full-dispatch suites qualify too, since they run the platform legs. A
    failed full dispatch does not hide a green push suite on the same commit.
    """
    suites = {}
    for run in check_runs:
        if run.get("app") == "github-actions" and run.get("check_suite_id"):
            suite = suites.setdefault(run["check_suite_id"], {})
            if run.get("id", 0) >= suite.get(run["name"], {}).get("id", -1):
                suite[run["name"]] = run
    green = [suite_id for suite_id, runs in suites.items()
             if all(runs.get(name, {}).get("conclusion") == "success"
                    for name in ("apple-ci", *PLATFORM_LEGS))]
    return max(green, key=lambda suite_id: max(run.get("id", 0) for run in suites[suite_id].values()),
               default=None)


def reused_apple_run(check_runs: list[dict]) -> bool:
    """Whether an apple-ci suite here has the shape of a push that reused its pull request's run.

    It is green and ran nothing but its plan. A push that ran the legs and failed one is not that, and
    neither is a conformance-only or Discover-only dispatch.
    """
    suites = {}
    for run in check_runs:
        if run.get("app") == "github-actions" and run.get("check_suite_id") and run.get("conclusion") != "skipped":
            suites.setdefault(run["check_suite_id"], set()).add((run["name"], run.get("conclusion")))
    return {("apple-plan", "success"), ("apple-ci", "success")} in suites.values()


def full_run_gate(upload: str, waive: str, check_runs: list[dict] | None,
                  required: set[str], channel: str, pull_request_runs: list[dict] | None = None) -> str:
    """Refuse to archive a commit whose CI does not meet its channel's gate, unless a DRY run waives it.

    Maintainer decision 2026-11-16, "Full suite for PROD only": PROD needs the full run (every
    required check and every apple-ci leg green in one apple-ci check suite). DEV needs the merge
    gate: every required check green, with an apple-ci suite in which every platform leg succeeded,
    on this commit or -- when this commit's apple-ci reused it -- on the pull request head whose
    identical tree main_full_run_gate established. `pull_request_runs` holds that head's check runs;
    PROD never reads them.
    `upload` is the plan's upload decision and `waive` the dispatch's skip_full_run_gate input,
    both exact 'true'/'false' spellings; `channel` is the plan's exact 'dev' or 'prod'. Returns the
    line to print. `check_runs` is None only when the gate is waived, since a waived gate reads nothing.
    """
    if upload not in ("true", "false") or waive not in ("true", "false"):
        raise PlanError(f"upload and skip_full_run_gate must be exactly 'true' or 'false', got "
                        f"{upload!r} and {waive!r}")
    if channel not in ("dev", "prod"):
        raise PlanError(f"the release gate needs the channel exactly 'dev' or 'prod', got {channel!r}")
    if waive == "true":
        if upload != "false":
            raise PlanError("skip_full_run_gate is for dry runs only; an upload needs its channel's "
                            "CI gate green on this commit")
        return "RELEASE CI GATE WAIVED for this dry run: nothing will be uploaded"
    if channel == "dev":
        # apple-ci is judged per suite below, so a newer failed full run cannot hold DEV back.
        require_green(check_runs or [], required - {"apple-ci"},
                      "a DEV build needs every required check green on this commit (spec §21.6)")
        reused = reused_apple_run(check_runs or []) and merge_gate_suite(pull_request_runs or []) is not None
        if merge_gate_suite(check_runs or []) is None and not reused:
            raise PlanError("a DEV build needs an apple-ci run on this commit with every platform "
                            "leg green (the merge gate, spec §21.6); a run that skipped the platform "
                            "legs does not prove the apps build here")
        return ("MERGE GATE passed for DEV: " + ", ".join(sorted(required | set(PLATFORM_LEGS)))
                + " green on this commit" + (" or its pull request's identical tree" if reused else ""))
    require_green(check_runs or [], required | FULL_RUN_JOBS,
                  "a PROD build needs the full CI run green on this commit (spec §21.6)")
    suite = latest_actions_checks(check_runs or []).get("apple-ci", {}).get("check_suite_id")
    if not suite:
        raise PlanError("the latest apple-ci check has no check suite identity; cannot prove a full run")
    require_green([run for run in check_runs or [] if run.get("check_suite_id") == suite],
                  FULL_RUN_JOBS | {"apple-ci"},
                  "a PROD build needs every Apple leg green in the latest apple-ci check suite")
    for check, jobs in OWN_RUN_JOBS.items():
        suite = latest_actions_checks(check_runs or []).get(check, {}).get("check_suite_id")
        require_green([run for run in check_runs or [] if suite and run.get("check_suite_id") == suite],
                      jobs | {check}, f"a PROD build needs {check} to have run on this commit; dispatch {check}.yml")
    return ("FULL RUN GATE passed for PROD: " + ", ".join(sorted(required | FULL_RUN_JOBS))
            + " green on this commit")


def fetch_check_runs(repository: str, sha: str, token: str) -> list[dict]:
    # filter=latest drops superseded attempts within each suite. Keep IDs and suite identity so
    # the gate can select the latest checks and cannot combine legs from different workflow runs.
    url = f"https://api.github.com/repos/{repository}/commits/{sha}/check-runs?filter=latest&per_page=100"
    request = urllib.request.Request(url, headers={
        "Authorization": f"Bearer {token}",
        "Accept": "application/vnd.github+json",
    })
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            document = json.load(response)
    except (urllib.error.URLError, TimeoutError, ValueError) as error:
        raise PlanError(f"could not read this commit's check runs: {error}") from None
    return [{"name": run["name"], "conclusion": run.get("conclusion"), "id": run["id"],
             "check_suite_id": (run.get("check_suite") or {}).get("id"),
             "app": (run.get("app") or {}).get("slug")}
            for run in document.get("check_runs", [])]


def main_prod_gate() -> int:
    try:
        _, required = load_required_checks()
        prod_gate(
            marketing_version(PROJECT.read_text()),
            os.environ.get("RELEASE_TAGS_AT_HEAD", "").split(),
            fetch_check_runs(os.environ["GITHUB_REPOSITORY"], os.environ["GITHUB_SHA"],
                             os.environ["GITHUB_TOKEN"]),
            required,
        )
    except (PlanError, ValueError) as error:
        print(f"PROD GATE REFUSED: {error}", file=sys.stderr)
        return 1
    print("PROD gate passed: tag present and every required check green on this commit")
    return 0


def main_full_run_gate() -> int:
    try:
        _, required = load_required_checks()
        upload = os.environ.get("RELEASE_UPLOAD", "")
        waive = os.environ.get("RELEASE_SKIP_FULL_RUN_GATE", "")
        channel = os.environ.get("RELEASE_CHANNEL", "")
        runs = pull_request_runs = None
        if waive != "true":
            repository, sha, token = (os.environ[name] for name in
                                      ("GITHUB_REPOSITORY", "GITHUB_SHA", "GITHUB_TOKEN"))
            runs = fetch_check_runs(repository, sha, token)
            if channel == "dev" and merge_gate_suite(runs) is None and reused_apple_run(runs):
                try:
                    head = merged_head(repository, sha)
                except NotProved as error:
                    raise PlanError(f"this commit's apple-ci ran no leg, and {error}") from None
                print(f"This commit's apple-ci reused pull request head {head}, which has the same tree")
                pull_request_runs = fetch_check_runs(repository, head, token)
        print(full_run_gate(upload, waive, runs, required, channel, pull_request_runs))
    except (PlanError, ValueError, KeyError) as error:
        print(f"RELEASE CI GATE REFUSED: {error}", file=sys.stderr)
        return 1
    return 0


def main() -> int:
    if sys.argv[1:] == ["prod-gate"]:
        return main_prod_gate()
    if sys.argv[1:] == ["full-run-gate"]:
        return main_full_run_gate()
    try:
        plan = resolve(
            os.environ.get("RELEASE_CHANNEL", ""),
            os.environ.get("RELEASE_PLATFORM", ""),
            os.environ.get("RELEASE_DRY_RUN", ""),
            os.environ.get("RELEASE_REF", ""),
            PROJECT.read_text(),
        )
    except PlanError as error:
        print(f"RELEASE PLAN REFUSED: {error}", file=sys.stderr)
        return 1
    for key in sorted(plan):
        print(f"{key}={plan[key]}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
