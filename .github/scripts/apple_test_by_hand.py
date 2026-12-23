#!/usr/bin/env python3
"""Run chosen Apple tests for .github/workflows/apple-test-by-hand.yml and say what ran.

  check   refuse a request that cannot run, in words, before a Mac is asked for
  build   build the one scheme the chosen target needs
  test    run the chosen tests BY_HAND_REPEAT times, export their pictures, print the result

The request arrives in the environment, never in shell text: BY_HAND_REF, BY_HAND_DEVICE,
BY_HAND_TESTS, BY_HAND_REPEAT and BY_HAND_SERVER. `build` and `test` also read BY_HAND_WORK (where
everything is written) and, for a simulator, BY_HAND_UDID.

Exit 0 only when every repetition ran at least one test of every class or method asked for and all
of them passed; 1 when a test failed; 2 when the request, the build or the run itself broke, which
includes a run that executed no test.
"""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import signal
import socketserver
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tools"))
import xcresult_test_evidence as evidence  # noqa: E402

PACKAGE = "DulcetKit-Package"
IOS = {
    "DulcetiOSUITests": "DulcetiOS",
    "DulcetKitIOSTests": "DulcetiOS",
    "DulcetKeychainIOSTests": "DulcetiOS",
    "DulcetiOSDownloadIntegrationTests": "DulcetiOSDownloadIntegration",
}
# Each device's test targets and the scheme that builds them. The control beside this file holds
# the table to apple/project.yml.
TARGETS = {
    "iphone": IOS,
    "ipad": IOS,
    "mac": {
        "DulcetKitTests": PACKAGE,
        "DulcetMacTests": "DulcetMac",
        "DulcetMacUITests": "DulcetMac",
        "DulcetPlaybackIntegrationTests": "DulcetPlaybackIntegration",
    },
    "tv": {
        "DulcetTVUITests": "DulcetTV",
        "DulcetKitTVOSTests": "DulcetTV",
        "DulcetKeychainTVOSTests": "DulcetTV",
        "DulcetTVConnectionIntegrationTests": "DulcetTVConnectionIntegration",
    },
}
MAX_REPEAT = 20
SELECTION = re.compile(r"([A-Za-z_]\w*)/([A-Za-z_]\w*)(?:/([A-Za-z_]\w*)(\([\w:]*\))?)?")
REF = re.compile(r"[A-Za-z0-9][A-Za-z0-9._/-]*")
# A test that hangs is failed by Xcode after this long (docs/TRAPS.md 56), and no repetition starts
# or continues past the budget, so a slow class still uploads what it has.
TEST_ALLOWANCE_SECONDS = 900
BUDGET_SECONDS = 60 * 60
BUILD_SECONDS = 30 * 60

# What apple-ci starts for each kind of test: the pinned Navidrome behind the lyrics fault proxy; that
# plus a disposable Dulcet Server and its proxies (tools/ci/with-my-library-fixture); or the finite
# Discover and Wishlist fixture (tools/ci/with-discover-wishlist-fixture).
NAVIDROME, MY_LIBRARY, DISCOVER = "navidrome", "my-library", "discover"
SERVERS = ("none", NAVIDROME, MY_LIBRARY, DISCOVER)
# Tests that take an address are given the server the request is about, as apple-ci's playlist
# proofs do inside the My Library fixture.
SERVER_URLS = {NAVIDROME: "http://127.0.0.1:4533", MY_LIBRARY: "http://127.0.0.1:4783"}
FAULT_PROXY_URL = "http://127.0.0.1:4544"


class Refused(Exception):
    pass


def request(source: Path | None) -> dict:
    """The validated request. With `source`, every named class and method must exist there."""
    ref = os.environ.get("BY_HAND_REF", "").strip()
    device = os.environ.get("BY_HAND_DEVICE", "")
    repeat = os.environ.get("BY_HAND_REPEAT", "").strip()
    server = os.environ.get("BY_HAND_SERVER", "")
    if not REF.fullmatch(ref) or ".." in ref:
        raise Refused(f"ref must be a branch name or a full commit id, not {ref!r}")
    if re.fullmatch(r"[0-9a-f]{7,39}", ref):
        raise Refused(f"{ref} looks like a shortened commit id; give all 40 characters")
    if device not in TARGETS:
        raise Refused(f"device must be one of {', '.join(TARGETS)}, not {device!r}")
    if not re.fullmatch(r"[0-9]{1,3}", repeat) or not 1 <= int(repeat) <= MAX_REPEAT:
        raise Refused(f"repeat must be a whole number from 1 to {MAX_REPEAT}, not {repeat!r}")
    if server not in SERVERS:
        raise Refused(f"server must be one of {', '.join(SERVERS)}, not {server!r}")
    wanted = [part.strip() for part in os.environ.get("BY_HAND_TESTS", "").split(",")]
    if not any(wanted):
        raise Refused("tests is empty; name at least one Target/Class or Target/Class/method")
    files = [path.read_text(errors="replace")
             for path in sorted((source / "apple").rglob("*.swift"))] if source else []
    schemes, tests, selectors, notes = set(), [], [], []
    for part in wanted:
        match = SELECTION.fullmatch(part)
        if not match:
            raise Refused(f"{part!r} is not Target/Class or Target/Class/method")
        target, suite, method, arguments = match.groups()
        if target not in TARGETS[device]:
            raise Refused(f"{target} is not a test target for {device}; "
                          f"choose from {', '.join(TARGETS[device])}")
        schemes.add(TARGETS[device][target])
        if source:
            declared = re.compile(rf"\b(?:class|struct|enum|actor)\s+{suite}\b")
            homes = [text for text in files if declared.search(text)]
            if not homes:
                raise Refused(f"no test class named {suite} exists under apple/ at {ref}")
            notes += require_tests(files, target, suite, method, ref)
            bodies = declarations(files, suite)[0]
            swift = "\n".join(bodies or files)
            if method and "@Test" in swift:
                arguments = arguments or swift_testing_arguments(swift, method, ref)
            needed = servers_needed("\n".join(homes), bodies, method)
            if server not in needed:
                raise Refused(f"{'/'.join(filter(None, (suite, method)))} needs server="
                              f"{' or '.join(needed)}, not {server}")
        tests.append((target, suite, method))
        selectors.append("/".join(filter(None, (target, suite, method))) + (arguments or ""))
    if len(schemes) > 1:
        raise Refused(f"these tests need different builds ({', '.join(sorted(schemes))}); "
                      "start one run for each")
    scheme = schemes.pop()
    if scheme == PACKAGE and server != "none":
        raise Refused("the package tests use no server; choose server=none")
    if scheme == "DulcetPlaybackIntegration" and server != "none":
        # Only this scheme hands a Mac test process the server's address.
        scheme = "DulcetMac"
    url = SERVER_URLS.get(server)
    if source and (behind_proxy := proxied_tests(source) & set(selectors)):
        if server != NAVIDROME:
            raise Refused(f"{', '.join(sorted(behind_proxy))} needs server={NAVIDROME}, not {server}")
        if behind_proxy != set(selectors):
            raise Refused(f"{', '.join(sorted(behind_proxy))} talks to the server through the fault proxy and "
                          "the others do not; start one run for each")
        url = FAULT_PROXY_URL
    return dict(device=device, repeat=int(repeat), server=server, url=url, scheme=scheme,
                tests=tests, selectors=selectors, notes=notes)


def declarations(files: list[str], suite: str) -> tuple[list[str], str]:
    """The bodies of a type and its extensions, and its superclass as written ('' for none)."""
    bodies, parent = [], ""
    for text in files:
        if suite not in text:
            continue
        for found in re.finditer(rf"^([ \t]*)[^\n/]*?\b(class|struct|enum|actor|extension)\s+{suite}\b"
                                 r"([^{]*)\{([^\n]*)", text, re.M):
            indent, kind, inherits, line = found.groups()
            if line.count("}") <= line.count("{"):
                end = re.search(rf"^{indent}\}}", text[found.end():], re.M)
                line = text[found.end():found.end() + end.start()] if end else text[found.end():]
            bodies.append(line)
            if kind == "class" and (named := re.match(r"\s*:\s*(?:\w+\.)*(\w+)", inherits)):
                parent = named.group(1)
    return bodies, parent


def methods(bodies: list[str]) -> list[tuple[str, bool, str]]:
    """Each method's name, whether XCTest can run it (not private or static, no parameters, no
    result) and its own text."""
    found = []
    for body in bodies:
        here = list(re.finditer(r"(?:^|;)([ \t]*)((?:@?\w+(?:\([^)\n]*\))?[ \t]+)*)func (\w+)\(([^)]*)\)"
                                r"([^{\n]*)([^\n]*)", body, re.M))
        outer = min((len(one.group(1)) for one in here), default=0)
        for one in here:
            indent, before, name, parameters, after, text = one.groups()
            if len(indent) != outer:
                continue  # a function inside a method
            if text.count("{") > text.count("}") and (end := re.search(rf"^{indent}\}}", body[one.end():], re.M)):
                text += body[one.end():one.end() + end.start()]
            found.append((name, not parameters.strip() and "->" not in after and not re.search(
                r"\b(?:private|fileprivate|static|class|override)\b", before), text))
    return found


def require_tests(files: list[str], target: str, suite: str, method: str | None, ref: str) -> list[str]:
    """Refuse a type that has nothing to run. The lines to print about tests a class leaves out."""
    own, parent = declarations(files, suite)
    inherited, seen = [], {suite}
    while parent and parent != "XCTestCase" and parent not in seen:
        seen.add(parent)
        bodies, parent = declarations(files, parent)
        inherited += bodies
    if parent != "XCTestCase":
        if own and "@Test" not in "\n".join(own + inherited):
            raise Refused(f"{suite} is not a test class at {ref}")
        return []
    names = [name for name, runs, _ in methods(own) if runs]
    everything = names + [name for name, runs, _ in methods(inherited) if runs]
    # XCTest finds only the methods whose names start with "test"; the others run when named.
    unfound = [name for name in names if not name.startswith("test")]
    if method:
        if method not in everything:
            raise Refused(f"no test method named {method} exists in {suite} at {ref}; "
                          f"it has {', '.join(names) or 'none'}")
        return []
    if not any(name.startswith("test") for name in everything):
        raise Refused(f"XCTest finds no test in {suite}, because no method name starts with \"test\"; name the "
                      f"methods to run: {','.join(f'{target}/{suite}/{name}' for name in unfound) or 'it has none'}")
    if unfound:
        return [f"{suite} also has methods that run only when they are named: {', '.join(unfound)}"]
    return []


def proxied_tests(source: Path) -> set[str]:
    """The Mac tests apple-ci gives the fault proxy's address as their server's, to count requests."""
    found: set[str] = set()
    for script in sorted((source / "tools/ci").glob("run-*")):
        for line in script.read_text(errors="replace").replace("\\\n", " ").splitlines():
            if 'DULCET_TEST_CONFORMANCE_BASE_URL="$proxy_url"' in line:
                found.update(re.findall(r"-only-testing:(\S+)", line))
    return found


def servers_needed(text: str, bodies: list[str], method: str | None) -> tuple[str, ...]:
    """The choices of `server` the named tests can use, as far as their source says so outright."""
    if '"DULCET_DISCOVER_" +' in text:
        return (DISCOVER,)
    if re.search(r"http://127\.0\.0\.1:478[3-8]\b", text):
        return (MY_LIBRARY,)
    # The method itself, or a helper beside it that the method calls, reads the server's address.
    pieces = {name: body for name, _, body in methods(bodies)}
    readers = [name for name, body in pieces.items()
               if re.search(r"DULCET_(?:UI_TEST_SERVER_URL|CONFORMANCE_BASE_URL)\b", body)]
    if method and (method in readers or re.search(rf"\b(?:{'|'.join(readers) or '(?!)'})\(",
                                                  pieces.get(method, ""))):
        # Some insist on Navidrome's address.
        exact = f'"{SERVER_URLS[NAVIDROME]}"' in pieces.get(method, "")
        return (NAVIDROME,) if exact else (NAVIDROME, MY_LIBRARY)
    return SERVERS


def swift_testing_arguments(swift: str, method: str, ref: str) -> str:
    """`()` for a Swift Testing method, whose selector matches nothing without it; '' for XCTest."""
    if not re.search(rf"\bfunc\s+{method}\b", swift):
        raise Refused(f"no test method named {method} exists under apple/ at {ref}")
    found = re.search(rf"@Test\b(?:(?!\bfunc\b).)*?\bfunc\s+{method}\s*\(\s*(\)?)", swift, re.S)
    if found and not found.group(1):
        raise Refused(f"{method} takes arguments; write it with their labels, "
                      f"as in {method}(first:second:), or name its whole class")
    return "()" if found else ""


def command(action: str, plan: dict, work: Path) -> tuple[list[str], str]:
    """The xcodebuild command and the directory it runs in."""
    mac = plan["device"] == "mac"
    destination = "platform=macOS" if mac else "id=" + os.environ["BY_HAND_UDID"]
    line = ["xcodebuild", action, "-scheme", plan["scheme"], "-destination", destination,
            "-derivedDataPath", str(work / "DerivedData"), "-parallel-testing-enabled", "NO"]
    if plan["scheme"] == PACKAGE:
        return line, "apple/DulcetKit"
    line += ["-project", "apple/Dulcet.xcodeproj", "-configuration", "Debug"]
    if mac:
        line += ["CODE_SIGN_STYLE=Manual", "CODE_SIGN_IDENTITY=-", "CODE_SIGN_ENTITLEMENTS=",
                 "DEVELOPMENT_TEAM=", "PROVISIONING_PROFILE_SPECIFIER="]
        if url := plan["url"]:
            line += [f"DULCET_TEST_CONFORMANCE_BASE_URL={url}",
                     "DULCET_TEST_CONFORMANCE_DISPOSABLE=true",
                     f"DULCET_TEST_LYRICS_FAULT_PROXY_URL={FAULT_PROXY_URL}",
                     f"DULCET_TEST_SERVER_LOG={os.environ.get('BY_HAND_SERVER_LOG', '')}"]
        # with-discover-wishlist-fixture hands these to its command; the scheme's test process
        # receives them only as build settings.
        line += [f"DULCET_TEST_{name.removeprefix('DULCET_')}={value}"
                 for name, value in discover_environment().items()]
    return line, "."


def discover_environment() -> dict[str, str]:
    return {name: value for name, value in sorted(os.environ.items()) if name.startswith("DULCET_DISCOVER_")
            and name not in ("DULCET_DISCOVER_NAVIDROME_BIN", "DULCET_DISCOVER_FFMPEG")}


class PhotographReceipt(BaseHTTPRequestHandler):
    """Acknowledge the Discover tests' photographs, which they also attach to the result bundle."""

    def log_message(self, *_arguments) -> None:
        pass

    def do_POST(self) -> None:
        self.rfile.read(int(self.headers.get("Content-Length", "0")))
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(b'{"stored":true}')


def receive_photographs() -> str:
    # A plain TCP server: HTTPServer looks its own host name up when it binds, which can stall.
    server = socketserver.ThreadingTCPServer(("127.0.0.1", 0), PhotographReceipt)
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return f"http://127.0.0.1:{server.server_address[1]}"


def server_environment(plan: dict) -> dict[str, str]:
    """The disposable server as the UI and simulator tests read it; Xcode strips the prefix."""
    if plan["server"] == DISCOVER:
        return {**{f"TEST_RUNNER_{name}": value for name, value in discover_environment().items()},
                "TEST_RUNNER_DULCET_DISCOVER_EXPECTED_IDIOM":
                    "pad" if plan["device"] == "ipad" else "phone"}
    if not (url := plan["url"]):
        return {}
    return {f"TEST_RUNNER_DULCET_{name}": value for name, value in {
        "UI_TEST_SERVER_URL": url,
        "UI_TEST_USERNAME": "dulcet-admin",
        "UI_TEST_PASSWORD": "dulcet-ci-canary-password",
        "UI_TEST_LYRICS_FAULT_PROXY_URL": FAULT_PROXY_URL,
        "UI_TEST_SERVER_LOG": os.environ.get("BY_HAND_SERVER_LOG", ""),
        "CONFORMANCE_BASE_URL": url,
        "CONFORMANCE_DISPOSABLE": "true",
        "LYRICS_FAULT_PROXY_URL": FAULT_PROXY_URL,
    }.items()}


def run(line: list[str], cwd: str, log: Path, seconds: float, echo: bool,
        environment: dict[str, str] | None = None) -> int | None:
    """Run into `log`. None when it was stopped for running past `seconds`."""
    with log.open("w") as output:
        process = subprocess.Popen(line, cwd=cwd, env={**os.environ, **(environment or {})}, text=True,
                                   errors="replace", stdout=subprocess.PIPE,
                                   stderr=subprocess.STDOUT, start_new_session=True)

        def copy() -> None:
            for text in process.stdout:
                output.write(text)
                if echo:
                    print(text, end="", flush=True)

        reader = threading.Thread(target=copy, daemon=True)
        reader.start()
        expired = False
        try:
            process.wait(timeout=max(seconds, 1))
        except subprocess.TimeoutExpired:
            expired = True
            for stop, grace in ((signal.SIGINT, 60), (signal.SIGKILL, 10)):
                try:
                    os.killpg(process.pid, stop)
                    process.wait(timeout=grace)
                    break
                except (ProcessLookupError, subprocess.TimeoutExpired):
                    continue
        reader.join(timeout=10)
    return None if expired else process.returncode


def failure_words(nodes: list[dict], case: str = "") -> list[str]:
    """Every assertion that failed, under its test; the summary keeps only each test's first."""
    words = []
    for node in nodes:
        name = node.get("name", "").strip()
        if node.get("nodeType") == "Failure Message":
            words.append(f"{case}: {name}")
        words += failure_words(node.get("children", []), node.get("nodeIdentifier", name)
                               if node.get("nodeType") == "Test Case" else case)
    return words


def read_result(bundle: Path) -> tuple[list, list[str], str | None]:
    """Every executed case, each failure's words, and why the bundle could not be trusted if so."""
    failures: list[str] = []
    try:
        failures += failure_words(evidence._read_xcresult_json(bundle, "tests").get("testNodes", []))
        for item in evidence._read_xcresult_json(bundle, "summary").get("testFailures") or []:
            words = item.get("failureText", "").strip()
            if not any(words in known for known in failures):
                failures.append(f"{item.get('testIdentifierString') or item.get('testName')}: {words}")
        return evidence.read_xcresult(bundle), failures, None
    except evidence.EvidenceError as error:
        return [], failures, str(error)


def unmatched(plan: dict, executed: list) -> list[str]:
    """The requested classes and methods that no executed case belongs to."""
    missing = []
    for (target, suite, method), selector in zip(plan["tests"], plan["selectors"]):
        if not any(case.bundle_name == target and case.identifier.split("/")[0] == suite
                   and (not method or case.identifier.split("/")[-1].split("(")[0] == method)
                   for case in executed):
            missing.append(selector)
    return missing


def export_pictures(bundle: Path, folder: Path) -> int:
    """Export what the tests attached, under each test's name and in the order it was taken."""
    raw = folder.parent / (folder.name + ".export")
    result = subprocess.run(["xcrun", "xcresulttool", "export", "attachments", "--path", str(bundle),
                             "--output-path", str(raw)], capture_output=True, text=True, check=False)
    manifest = raw / "manifest.json"
    if result.returncode or not manifest.is_file():
        print(f"APPLE TEST WARNING the pictures could not be exported: {result.stderr.strip()[-300:]}")
        return 0
    count = 0
    for test in json.loads(manifest.read_text()):
        name = re.sub(r"[^\w.-]+", "-", test.get("testIdentifier", "unknown").removesuffix("()"))
        attachments = sorted(test.get("attachments", []), key=lambda item: item.get("timestamp") or 0)
        index = 0
        for item in attachments:
            exported = raw / Path(item["exportedFileName"]).name
            if not exported.is_file():
                continue
            shown = re.sub(r"_\d+_[0-9A-Fa-f-]{36}(?=\.|$)", "",
                           item.get("suggestedHumanReadableName") or exported.name)
            # Xcode adds a hundred of these to a failed test. The bundle keeps them.
            if shown.startswith(("UI Snapshot ", "Synthesized Event ", "Debug description ", "App UI hierarchy ")):
                continue
            shown = re.sub(r"[^\w.-]+", "-", Path(shown).name)[-120:]
            index += 1
            (folder / name).mkdir(parents=True, exist_ok=True)
            exported.rename(folder / name / f"{index:02d}-{shown}")
            count += 1
    for leftover in raw.iterdir():
        leftover.unlink()
    raw.rmdir()
    return count


def finish(report: Path | None, code: int, lines: list[str]) -> int:
    """Print the closing lines and put the same ones in the report and the job summary."""
    text = "\n".join(lines)
    print(text, flush=True)
    if report:
        report.mkdir(parents=True, exist_ok=True)
        (report / "result.txt").write_text(text + "\n")
    if summary := os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(summary, "a") as output:
            output.write("### Apple test by hand\n````text\n" + text.replace("````", "'''") + "\n````\n")
    return code


def build(plan: dict, work: Path) -> int:
    report = work / "report"
    report.mkdir(parents=True, exist_ok=True)
    log = report / "build.log"
    line, cwd = command("build-for-testing", plan, work)
    started = time.monotonic()
    code = run(line, cwd, log, BUILD_SECONDS, echo=False)
    seconds = time.monotonic() - started
    if code == 0:
        print(f"APPLE TEST BUILD scheme={plan['scheme']} seconds={seconds:.0f}")
        return 0
    written = log.read_text(errors="replace").splitlines()
    print("\n".join(written[-60:]))
    errors = list(dict.fromkeys(text for text in written if re.search(r"\berror:", text)))[:40]
    why = "ran out of time" if code is None else f"failed, xcodebuild exited {code}"
    return finish(report, 2, [f"APPLE TEST ERROR the build {why} after {seconds:.0f} s, so no test ran",
                              *errors, "APPLE TEST RESULT passed=0 failed=0"])


def test(plan: dict, work: Path) -> int:
    report, results = work / "report", work / "results"
    report.mkdir(parents=True, exist_ok=True)
    results.mkdir(parents=True, exist_ok=True)
    if plan["server"] == DISCOVER:
        os.environ["DULCET_DISCOVER_CAPTURE_UPLOAD_URL"] = receive_photographs()
    line, cwd = command("test-without-building", plan, work)
    line += ["-test-timeouts-enabled", "YES",
             "-default-test-execution-time-allowance", str(TEST_ALLOWANCE_SECONDS),
             "-maximum-test-execution-time-allowance", str(TEST_ALLOWANCE_SECONDS),
             *(f"-only-testing:{selector}" for selector in plan["selectors"])]
    environment = server_environment(plan)
    budget = float(os.environ.get("BY_HAND_BUDGET_SECONDS", BUDGET_SECONDS))
    started = time.monotonic()
    passed = failed = pictures = completed = 0
    problems: list[str] = []
    messages: list[str] = []
    for number in range(1, plan["repeat"] + 1):
        remaining = budget - (time.monotonic() - started)
        if remaining <= 0:
            problems.append(f"only {number - 1} of {plan['repeat']} repetitions fitted in the time allowed")
            break
        bundle = results / f"run-{number:02d}.xcresult"
        begun = time.monotonic()
        code = run([*line, "-resultBundlePath", str(bundle.resolve())], cwd,
                   report / f"test-{number:02d}.log", remaining, echo=True, environment=environment)
        cases, words, broken = read_result(bundle)
        executed = [case for case in cases if case.result != "Skipped"]
        bad = [case for case in executed if case.result in ("Failed", "unknown")]
        passed += len(executed) - len(bad)
        failed += len(bad)
        messages += [f"APPLE TEST FAILURE run {number}: {text}" for text in words]
        print(f"APPLE TEST ITERATION {number}/{plan['repeat']} exit={code} "
              f"passed={len(executed) - len(bad)} failed={len(bad)} "
              f"skipped={len(cases) - len(executed)} seconds={time.monotonic() - begun:.0f}", flush=True)
        if bundle.is_dir():
            pictures += export_pictures(bundle, report / "pictures" / f"run-{number:02d}")
        if code is None:
            problems.append(f"run {number} was stopped because it ran out of time")
        elif broken:
            problems.append(f"run {number} left no usable result (xcodebuild exited {code}): {broken}")
        elif missing := unmatched(plan, executed):
            skipped = ", ".join(case.identifier for case in cases if case.result == "Skipped")
            problems.append(f"run {number} ran no test of {', '.join(missing)}"
                            + (f"; skipped: {skipped}" if skipped else ""))
        elif code and not bad:
            problems.append(f"run {number}: xcodebuild exited {code} although no test failed")
        else:
            completed += 1
            continue
        # The same request would break the same way again.
        break
    return finish(report, 2 if problems else 1 if failed else 0, [
        *messages, *(f"APPLE TEST NOTE {note}" for note in plan["notes"]), *(f"APPLE TEST ERROR {problem}" for problem in problems),
        f"APPLE TEST RESULT passed={passed} failed={failed} "
        f"repetitions={completed}/{plan['repeat']} pictures={pictures}"])


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("check", "build", "test"))
    parser.add_argument("--source", type=Path, help="a checkout of the commit under test")
    arguments = parser.parse_args()
    if arguments.action != "check" and not arguments.source:
        parser.error("build and test read how each test is written; give --source")
    try:
        plan = request(arguments.source)
    except Refused as error:
        print(f"::error title=Request refused::{error}")
        return finish(None, 2, [f"APPLE TEST REFUSED {error}"])
    if arguments.action == "check":
        print(f"APPLE TEST PLAN device={plan['device']} scheme={plan['scheme']} "
              f"repeat={plan['repeat']} server={plan['server']} tests={','.join(plan['selectors'])}")
        for note in plan["notes"]:
            print(f"::notice title=Not every method runs::{note}")
        if output := os.environ.get("GITHUB_OUTPUT"):
            with open(output, "a") as stream:
                stream.write(f"scheme={plan['scheme']}\ncore={str(plan['scheme'] != PACKAGE).lower()}\n")
        return 0
    work = Path(os.environ["BY_HAND_WORK"])
    return (build if arguments.action == "build" else test)(plan, work)


if __name__ == "__main__":
    raise SystemExit(main())
