#!/usr/bin/env python3
"""Controls for apple_test_by_hand.py, with stand-ins for xcodebuild and xcresulttool."""

from __future__ import annotations

import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
TOOL = HERE / "apple_test_by_hand.py"
sys.path.insert(0, str(HERE))
import apple_test_by_hand as tool  # noqa: E402

# Writes the next planned result as a bundle: FAKE_RUNS is a list of {exit, cases, sleep}, where
# cases maps "Target/Class/method()" to an xcresult result word.
XCODEBUILD = r'''
import json, os, pathlib, sys, time
state = pathlib.Path(os.environ["FAKE_STATE"])
with open(state / "calls.jsonl", "a") as calls:
    calls.write(json.dumps({"argv": sys.argv[1:], "cwd": os.getcwd(),
                            "server": os.environ.get("TEST_RUNNER_DULCET_UI_TEST_SERVER_URL"),
                            "discover": {k: v for k, v in os.environ.items()
                                         if k.startswith("TEST_RUNNER_DULCET_DISCOVER_")}}) + "\n")
photographs = os.environ.get("TEST_RUNNER_DULCET_DISCOVER_CAPTURE_UPLOAD_URL")
if photographs:
    import urllib.request
    with urllib.request.urlopen(photographs, data=b'{"name":"one","jpeg":""}', timeout=10) as answer:
        assert json.load(answer) == {"stored": True}
if sys.argv[1] == "build-for-testing":
    print("Thing.swift:3:1: error: cannot find 'x' in scope")
    raise SystemExit(int(os.environ.get("FAKE_BUILD_EXIT", "0")))
runs = json.loads(os.environ["FAKE_RUNS"])
count = sum(1 for _ in state.glob("ran-*"))
(state / f"ran-{count}").touch()
run = runs[count]
time.sleep(run.get("sleep", 0))
if "cases" in run:
    bundle = pathlib.Path(sys.argv[sys.argv.index("-resultBundlePath") + 1])
    bundle.mkdir()
    (bundle / "cases.json").write_text(json.dumps(run["cases"]))
raise SystemExit(run["exit"])
'''
XCRUN = r'''
import json, pathlib, sys
argv = sys.argv[1:]
bundle = pathlib.Path(argv[argv.index("--path") + 1])
cases = json.loads((bundle / "cases.json").read_text())
if "export" in argv:
    out = pathlib.Path(argv[argv.index("--output-path") + 1]); out.mkdir(parents=True)
    for file, text in (("A.png", "later"), ("B.png", "first"), ("C", "noise")):
        (out / file).write_text(text)
    name = "shot: one_0_2696F9D5-9404-4922-AEE0-4DDB36F30F5F.png"
    (out / "manifest.json").write_text(json.dumps([{"testIdentifier": "Suite/testA()", "attachments": [
        {"exportedFileName": "C", "suggestedHumanReadableName": "UI Snapshot 2026-12-23 at 03.28.31 AM", "timestamp": 0},
        {"exportedFileName": "A.png", "suggestedHumanReadableName": "two.png", "timestamp": 2},
        {"exportedFileName": "B.png", "suggestedHumanReadableName": name, "timestamp": 1}]}]))
elif "summary" in argv:
    count = lambda *words: sum(value in words for value in cases.values())
    print(json.dumps({"totalTestCount": len(cases), "passedTests": count("Passed"),
        "failedTests": count("Failed"), "skippedTests": count("Skipped"),
        "expectedFailures": count("Expected Failure"),
        "testFailures": [{"testIdentifierString": key.split("/", 1)[1], "failureText": "it broke"}
                         for key, value in cases.items() if value == "Failed"]}))
else:
    print(json.dumps({"testNodes": [
        {"nodeType": "UI test bundle", "name": key.split("/")[0], "children": [
            {"nodeType": "Test Suite", "name": key.split("/")[1], "children": [
                {"nodeType": "Test Case", "name": key.split("/")[2],
                 "nodeIdentifier": key.split("/", 1)[1], "result": value, "children": [
                     {"nodeType": "Failure Message", "name": words}
                     for words in ("it broke", "and so did this") if value == "Failed"]}]}]}
        for key, value in cases.items()]}))
'''
SWIFT = '''
final class Suite: XCTestCase { func testA() {} }
class Other: XCTestCase { func testB() throws {} }
@Suite struct Quick {
    @Test("in words") @MainActor func quick() async {}
    func helper() {}
    @Test(arguments: [1, 2]) func many(value: Int) {}
}
class Mixed: XCTestCase {
    func testAlone() {}
    func testServed() throws { _ = try XCTUnwrap(env["DULCET_UI_TEST_SERVER_URL"]) }
    func testAfter() {}
    func testExact() {
        XCTAssertEqual(env["DULCET_UI_TEST_SERVER_URL"], "http://127.0.0.1:4533")
    }
}
/// A class that only runs by name, as the hosted Mac proofs are written.
@MainActor
final class Named: XCTestCase {
    func aRowDownloads() async throws {
        func local() {}
        let server = try disposable()
    }
    @available(macOS 14, *) func aCountedRowPlays() throws {}
    private func disposable() throws -> URL { try XCTUnwrap(env["DULCET_CONFORMANCE_BASE_URL"]) }
    static func shared() {}
    func wait(seconds: Int) {}
}
class Base: XCTestCase { func relaunch() {} }
final class Partly: Base {
    func testFound() {}
    func onlyWhenNamed() {}
}
extension Partly {
    func testInAnExtension() {}
}
struct Helper { func testNothing() {} }
'''
# The full run gives this test the fault proxy's address as its server.
PROOFS = '''xcodebuild test-without-building "${mac[@]}" \\
    -only-testing:DulcetMacTests/Named/aRowDownloads
xcodebuild test-without-building "${mac[@]}" \\
    DULCET_TEST_CONFORMANCE_BASE_URL="$proxy_url" \\
    -only-testing:DulcetMacTests/Named/aCountedRowPlays 2>&1 |
    tee log
'''
MY_LIBRARY = '''
final class Shelf: XCTestCase {
    let base = "http://127.0.0.1:4784"
    func testShelf() {}
}
'''
DISCOVER = '''
class Wishes: XCTestCase {
    func at(_ name: String) -> String? { env["DULCET_DISCOVER_" + name] }
    func testWish() {}
}
'''
UI = "DulcetiOSUITests/Suite"


class ByHand(unittest.TestCase):
    def setUp(self) -> None:
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        (self.root / "apple/DulcetKit").mkdir(parents=True)
        for name, text in (("Tests", SWIFT), ("Shelf", MY_LIBRARY), ("Wishes", DISCOVER)):
            (self.root / f"apple/{name}.swift").write_text(text)
        (self.root / "tools/ci").mkdir(parents=True)
        (self.root / "tools/ci/run-proofs").write_text(PROOFS)
        (self.root / "state").mkdir()
        for name, body in (("xcodebuild", XCODEBUILD), ("xcrun", XCRUN)):
            stand_in = self.root / "bin" / name
            stand_in.parent.mkdir(exist_ok=True)
            stand_in.write_text(f"#!{sys.executable}\n{body}")
            stand_in.chmod(stand_in.stat().st_mode | stat.S_IXUSR)

    def go(self, action: str, runs: list | None = None, **request: str) -> tuple[int, str]:
        values = {"REF": "some/branch", "DEVICE": "iphone", "TESTS": UI, "REPEAT": "1",
                  "SERVER": "none", "WORK": str(self.root / "work"), "UDID": "SIM",
                  **{key: value for key, value in request.items() if key.isupper()}}
        environment = {**os.environ, "PATH": f"{self.root / 'bin'}:{os.environ['PATH']}",
                       "FAKE_STATE": str(self.root / "state"), "FAKE_RUNS": json.dumps(runs or []),
                       "FAKE_BUILD_EXIT": request.get("build_exit", "0"),
                       "GITHUB_STEP_SUMMARY": str(self.root / "summary.md"),
                       "GITHUB_OUTPUT": str(self.root / "output.txt"),
                       **{f"BY_HAND_{key}": value for key, value in values.items()}}
        result = subprocess.run([sys.executable, str(TOOL), action, "--source", "."], cwd=self.root,
                                env=environment, capture_output=True, text=True, timeout=120)
        self.assertNotIn("Traceback", result.stderr)
        return result.returncode, result.stdout

    def calls(self) -> list[dict]:
        return [json.loads(line) for line in (self.root / "state/calls.jsonl").read_text().splitlines()]

    def test_the_table_is_what_the_shared_schemes_build(self) -> None:
        listed = {(scheme, target) for targets in tool.TARGETS.values()
                  for target, scheme in targets.items() if scheme != tool.PACKAGE}
        built = set()
        for path in (ROOT / "apple/Dulcet.xcodeproj/xcshareddata/xcschemes").glob("*.xcscheme"):
            if "Signed" in path.stem:
                continue  # these run on signed hosts only
            for testable in ET.parse(path).getroot().iter("TestableReference"):
                built.add((path.stem, testable.find("BuildableReference").get("BlueprintName")))
        self.assertGreater(len(built), 8)
        self.assertEqual(listed | {("DulcetMac", "DulcetPlaybackIntegrationTests")}, built)

    def test_requests_that_cannot_run_are_refused_in_words(self) -> None:
        for words, request in {
            "tests is empty": {"TESTS": " , "},
            "is not Target/Class": {"TESTS": "DulcetiOSUITests"},
            "'' is not Target/Class": {"TESTS": f"{UI},"},
            "is not a test target for tv": {"DEVICE": "tv"},
            "choose from DulcetiOSUITests": {"TESTS": "Nonsense/Suite"},
            "device must be one of": {"DEVICE": "watch"},
            "repeat must be": {"REPEAT": "0"},
            "from 1 to 20, not '21'": {"REPEAT": "21"},
            "not 'two'": {"REPEAT": "two"},
            "ref must be": {"REF": "$(id)"},
            "all 40 characters": {"REF": "58f0bbe5d"},
            "no test class named Gone": {"TESTS": "DulcetiOSUITests/Gone"},
            "no test method named testGone": {"TESTS": f"{UI}/testGone"},
            "many takes arguments": {"TESTS": "DulcetKitIOSTests/Quick/many"},
            "server must be one of": {"SERVER": "true"},
            "Shelf needs server=my-library, not navidrome": {"TESTS": "DulcetiOSUITests/Shelf", "SERVER": "navidrome"},
            "Wishes/testWish needs server=discover, not none": {"TESTS": "DulcetiOSUITests/Wishes/testWish"},
            "Mixed/testServed needs server=navidrome or my-library, not none":
                {"TESTS": "DulcetiOSUITests/Mixed/testServed"},
            "Mixed/testExact needs server=navidrome, not my-library":
                {"TESTS": "DulcetiOSUITests/Mixed/testExact", "SERVER": "my-library"},
            "Named/aRowDownloads needs server=navidrome or my-library, not none":
                {"DEVICE": "mac", "TESTS": "DulcetMacTests/Named/aRowDownloads"},
            "name the methods to run: DulcetMacTests/Named/aRowDownloads,DulcetMacTests/Named/aCountedRowPlays":
                {"DEVICE": "mac", "TESTS": "DulcetMacTests/Named", "SERVER": "navidrome"},
            "no test method named disposable exists in Named": {"TESTS": "DulcetiOSUITests/Named/disposable"},
            "no test method named testB exists in Suite": {"TESTS": f"{UI}/testB"},
            "Helper is not a test class": {"TESTS": "DulcetiOSUITests/Helper"},
            "Named/aCountedRowPlays needs server=navidrome, not my-library":
                {"DEVICE": "mac", "TESTS": "DulcetMacTests/Named/aCountedRowPlays", "SERVER": "my-library"},
            "the others do not; start one run for each":
                {"DEVICE": "mac", "TESTS": "DulcetMacTests/Named/aCountedRowPlays,DulcetMacTests/Suite",
                 "SERVER": "navidrome"},
            "package tests use no server": {"DEVICE": "mac", "TESTS": "DulcetKitTests/Quick", "SERVER": "navidrome"},
            "need different builds": {"DEVICE": "mac", "TESTS": "DulcetKitTests/Quick,DulcetMacTests/Suite"},
        }.items():
            with self.subTest(words):
                code, output = self.go("check", **request)
                self.assertEqual(code, 2, output)
                self.assertRegex(output, rf"APPLE TEST REFUSED .*{re.escape(words)}")

    def test_selectors_are_written_as_xcode_wants_them(self) -> None:
        code, output = self.go("check", TESTS=f"{UI}/testA, DulcetKitIOSTests/Quick/quick,"
                                              "DulcetKitIOSTests/Quick/many(value:)")
        self.assertEqual(code, 0, output)
        self.assertIn(f"tests={UI}/testA,DulcetKitIOSTests/Quick/quick(),"
                      "DulcetKitIOSTests/Quick/many(value:)", output)
        self.assertIn("scheme=DulcetiOS\ncore=true", (self.root / "output.txt").read_text())

    def test_a_class_with_some_undiscovered_methods_runs_and_says_which(self) -> None:
        partly = "DulcetiOSUITests/Partly"
        note = "Partly also has methods that run only when they are named: onlyWhenNamed"
        code, output = self.go("check", TESTS=partly)
        self.assertEqual(code, 0, output)
        self.assertIn(f"::{note}\n", output)
        run = {"exit": 0, "cases": {f"{partly}/testFound()": "Passed"}}
        code, output = self.go("test", [run], TESTS=partly)
        self.assertEqual(code, 0, output)
        self.assertIn(f"APPLE TEST NOTE {note}\n", (self.root / "work/report/result.txt").read_text())
        for method in ("testInAnExtension", "onlyWhenNamed", "relaunch"):
            self.assertEqual(self.go("check", TESTS=f"{partly}/{method}")[0], 0)

    def test_a_counting_proof_gets_the_proxy_as_its_server(self) -> None:
        for method, port in (("aRowDownloads", 4533), ("aCountedRowPlays", 4544)):
            self.go("build", DEVICE="mac", TESTS=f"DulcetMacTests/Named/{method}", SERVER="navidrome")
            self.assertIn(f"DULCET_TEST_CONFORMANCE_BASE_URL=http://127.0.0.1:{port}", self.calls()[-1]["argv"])

    def test_the_mac_reads_the_same_sources_the_check_did(self) -> None:
        workflow = (ROOT / ".github/workflows/apple-test-by-hand.yml").read_text()
        for action in ("build", "test"):
            self.assertIn(f"apple_test_by_hand.py {action} --source .", workflow)
            result = subprocess.run([sys.executable, str(TOOL), action], capture_output=True, text=True)
            self.assertIn("give --source", result.stderr)

    def test_every_repetition_passing_is_a_pass_with_its_pictures(self) -> None:
        run = {"exit": 0, "cases": {f"{UI}/testA()": "Passed", f"{UI}/testC()": "Skipped"}}
        code, output = self.go("test", [run, run], REPEAT="2")
        self.assertEqual(code, 0, output)
        self.assertIn("APPLE TEST RESULT passed=2 failed=0 repetitions=2/2 pictures=4", output)
        self.assertIn("APPLE TEST RESULT passed=2", (self.root / "summary.md").read_text())
        shots = self.root / "work/report/pictures/run-01/Suite-testA"
        self.assertEqual(sorted(path.name for path in shots.iterdir()), ["01-shot-one.png", "02-two.png"])
        self.assertIn(f"-only-testing:{UI}", self.calls()[0]["argv"])
        self.assertIsNone(self.calls()[0]["server"])

    def test_a_failure_is_reported_with_its_words_and_the_rest_still_runs(self) -> None:
        bad = {"exit": 65, "cases": {f"{UI}/testA()": "Failed", f"{UI}/testC()": "Passed"}}
        good = {"exit": 0, "cases": {f"{UI}/testA()": "Passed"}}
        code, output = self.go("test", [bad, good], REPEAT="2")
        self.assertEqual(code, 1, output)
        self.assertIn("APPLE TEST FAILURE run 1: Suite/testA(): it broke\n"
                      "APPLE TEST FAILURE run 1: Suite/testA(): and so did this\n"
                      "APPLE TEST RESULT", output)
        self.assertIn("APPLE TEST RESULT passed=2 failed=1 repetitions=2/2", output)

    def test_running_nothing_is_never_a_pass(self) -> None:
        for name, words, runs, request in (
            ("empty bundle", "no usable result", [{"exit": 0, "cases": {}}], {}),
            ("no bundle", "no usable result", [{"exit": 70}], {}),
            ("only skipped", "skipped: Suite/testA()", [{"exit": 0, "cases": {f"{UI}/testA()": "Skipped"}}], {}),
            ("one class of two", "ran no test of DulcetiOSUITests/Other",
             [{"exit": 0, "cases": {f"{UI}/testA()": "Passed"}}], {"TESTS": f"{UI},DulcetiOSUITests/Other"}),
            ("another method", "ran no test of DulcetiOSUITests/Suite/testA",
             [{"exit": 0, "cases": {f"{UI}/testZ()": "Passed"}}], {"TESTS": f"{UI}/testA"}),
            ("xcodebuild broke", "exited 65 although no test failed",
             [{"exit": 65, "cases": {f"{UI}/testA()": "Passed"}}], {}),
            ("too slow", "ran out of time", [{"exit": 0, "sleep": 30}], {"BUDGET_SECONDS": "1"}),
        ):
            with self.subTest(name):
                for old in (self.root / "state").iterdir():
                    old.unlink()
                code, output = self.go("test", runs, WORK=str(self.root / name), **request)
                self.assertEqual(code, 2, output)
                self.assertRegex(output, rf"APPLE TEST ERROR .*{re.escape(words)}")
                self.assertRegex(output, r"APPLE TEST RESULT .* repetitions=0/1")

    def test_a_failed_build_says_so(self) -> None:
        code, output = self.go("build", build_exit="65")
        self.assertEqual(code, 2, output)
        self.assertIn("APPLE TEST ERROR the build failed, xcodebuild exited 65", output)
        self.assertIn("cannot find 'x' in scope", (self.root / "work/report/result.txt").read_text())

    def test_the_server_reaches_the_tests_on_every_device(self) -> None:
        run = {"exit": 0, "cases": {f"{UI}/testA()": "Passed"}}
        for server, port in (("navidrome", 4533), ("my-library", 4783)):
            for old in (self.root / "state").glob("ran-*"):
                old.unlink()
            self.go("test", [run], SERVER=server, WORK=str(self.root / server))
            self.assertEqual(self.calls()[-1]["server"], f"http://127.0.0.1:{port}")
            self.go("build", DEVICE="mac", TESTS="DulcetPlaybackIntegrationTests/Suite", SERVER=server)
            argv = self.calls()[-1]["argv"]
            self.assertEqual(argv[argv.index("-scheme") + 1], "DulcetMac")
            self.assertIn(f"DULCET_TEST_CONFORMANCE_BASE_URL=http://127.0.0.1:{port}", argv)

    def test_the_discover_fixture_reaches_the_tests_and_their_photographs_are_received(self) -> None:
        os.environ["DULCET_DISCOVER_SERVER_URL"] = "http://127.0.0.1:9"
        self.addCleanup(os.environ.pop, "DULCET_DISCOVER_SERVER_URL")
        wishes = "DulcetiOSUITests/Wishes"
        run = {"exit": 0, "cases": {f"{wishes}/testWish()": "Passed"}}
        code, output = self.go("test", [run], TESTS=wishes, SERVER="discover", DEVICE="ipad")
        self.assertEqual(code, 0, output)
        self.assertEqual(self.calls()[-1]["discover"]["TEST_RUNNER_DULCET_DISCOVER_SERVER_URL"], "http://127.0.0.1:9")
        self.assertEqual(self.calls()[-1]["discover"]["TEST_RUNNER_DULCET_DISCOVER_EXPECTED_IDIOM"], "pad")
        self.go("build", TESTS="DulcetMacTests/Wishes", SERVER="discover", DEVICE="mac")
        self.assertIn("DULCET_TEST_DISCOVER_SERVER_URL=http://127.0.0.1:9", self.calls()[-1]["argv"])

    def test_the_package_tests_build_without_the_app(self) -> None:
        code, output = self.go("build", DEVICE="mac", TESTS="DulcetKitTests/Quick")
        self.assertEqual(code, 0, output)
        self.assertEqual(Path(self.calls()[0]["cwd"]).name, "DulcetKit")
        self.assertNotIn("-project", self.calls()[0]["argv"])

    def test_no_expression_reaches_shell_text(self) -> None:
        workflow = (ROOT / ".github/workflows/apple-test-by-hand.yml").read_text()
        mapping = re.compile(r"\s*(?:- )?(?!run:)[\w-]+: ")
        expressions = [line for line in workflow.splitlines() if "${{" in line]
        self.assertGreater(len(expressions), 10)
        self.assertEqual([line for line in expressions if not mapping.match(line)], [])


if __name__ == "__main__":
    unittest.main()
