# Up Next Row-Body Flick Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make a phone-speed left flick beginning anywhere on an iPhone Up Next row remove exactly that row while preserving all existing row controls and gestures.

**Architecture:** Add a noninteractive, accessibility-hidden, full-row UIKit marker carrying the existing flick-only callbacks. The list-owned `DulcetQueueCarryRecognizer` retains priority for interactive handle markers and falls back to the passive row marker, reusing its existing direction, velocity, and one-completion logic.

**Tech Stack:** Swift 6, SwiftUI, UIKit gesture recognizers, XCTest/XCUITest, the existing editable-queue layout fixture.

## Global Constraints

- iOS 17 / macOS 14 / tvOS 17 floors stay unchanged; add no dependencies.
- Only iOS changes behavior; macOS and tvOS remain unchanged.
- IDs stay opaque and removals use the existing queue-entry intent and haptic paths.
- Keep `.swipeActions(edge: .trailing, allowsFullSwipe: false)` and the existing Edit and accessibility actions.
- Do not edit `testUpNextHandleDragCarriesTheRowPastTheLowerEdge`.
- Run Apple builds/tests through `anybuild -- xcodebuild` with `-parallel-testing-enabled NO`; confirm executed test counts from result bundles.
- Keep generated results and captures outside the repository. Public committed content uses project-relative paths.
- Commit with the repository's per-command `legitimate-apps` identity. Push and open the PR, watch required CI, but do not merge.

---

### Task 1: Prove title-start gestures fail before the fix

**Files:**
- Modify: `apple/DulcetiOSUITests/DulcetiOSUITests.swift:8506-8708`
- Modify: `apple/DulcetKit/Sources/DulcetKit/DeterministicFixture.swift:449-470`

**Interfaces:**
- Consumes: `presentationLaunchArguments`, `settledWindowWidth`, `openDestination`, `scrollIntoView`, `withoutIdleWaits`, `proofMarkers`, `waitForLabelContaining`, and `attachScreenshot` already in `DulcetiOSUITests`.
- Produces: `testUpNextTitleFlickRemovesQueuedRow`, `testUpNextTitleFlickRemovesLoneQueuedRow`, `testUpNextTitleFlickRemovesAutoPlayRow`, `testUpNextRowTapPlays`, and `testUpNextRowBodyGestureControls`, plus private helpers local to `DulcetiOSUITests`.

- [x] **Step 1: Add the paused queue fixture driver**

Add a private `@MainActor` helper that launches with the editable queue and optional AutoPlay fixtures, opens Library > Double Lines, plays Disc 1 Track 1, pauses it, opens Now Playing > Up Next, and returns the app only after `dulcet.upNext` and Disc 1 Track 2 exist. Use these exact launch arguments:

```swift
app.launchArguments = presentationLaunchArguments([
    "-dulcet-account-connect-layout-fixture", "-dulcet-layout-fixture-editable-queue",
    "-dulcet-layout-fixture-autoplay", "-dulcet-debug-ui-markers",
])
```

The driver must fail rather than silently pass when the destination is not compact or any fixture control is absent.

- [x] **Step 2: Add one shared title-start flick helper and three independent failing cases**

The helper starts at the row button's horizontal midpoint (the title column, before More and the handle), moves left 220 pt at 1500 pt/s with a 0.05 s press and no held lift, and disables idle waits around the real gesture:

```swift
let start = target.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
let more = app.buttons[moreIdentifier].firstMatch
XCTAssertLessThan(target.frame.midX, more.frame.minX)
withoutIdleWaits(app) {
    start.press(forDuration: 0.05, thenDragTo: start.withOffset(CGVector(dx: -220, dy: 0)),
                withVelocity: XCUIGestureVelocity(1500), thenHoldForDuration: 0)
}
```

For each case, snapshot proof markers before the gesture and require the target to disappear, exactly one new `haptic:remove`, new `queue-carry:touch` and `queue-carry:horizontal` markers, no visible Remove button, and no `dulcet.queue.edit-refused`. Require these advances:

```swift
// Ordinary queued row: Disc 1 Track 2 -> Disc 2 Track 1 in dulcet.upNext.row.0.
XCTAssertTrue(waitForLabelContaining("Disc 2 Track 1", of: leadingQueuedRow, timeout: 3))

// AutoPlay: Low Orbit -> Soft Relay in dulcet.upNext.autoplay.row.0.
XCTAssertTrue(waitForLabelContaining("Soft Relay", of: leadingAutoPlayRow, timeout: 3))
```

For the lone case, use slow native partial swipes and their Remove buttons to remove Disc 1 Track 2 and Disc 2 Track 1 before the measured flick. Require no reorder handle, flick Disc 2 Track 2 from its title, require its disappearance, and require the leading AutoPlay row's `frame.minY` to move up after the lone row leaves.

- [x] **Step 3: Add the non-removal controls**

In `testUpNextRowBodyGestureControls`, use the same fixture and prove the controls below. Add `.jump` handling to the fixture's `applyQueueEdit`: select the named entry, preserve entry IDs and AutoPlay state, reset elapsed to zero, and start it playing. The fixture previously ignored Jump, which made the required tap control unobservable.

```swift
let beforeSlow = proofMarkers(in: app).count
let slowStart = target.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
slowStart.press(forDuration: 0.05,
                thenDragTo: target.coordinate(withNormalizedOffset: CGVector(dx: 0.3, dy: 0.5)),
                withVelocity: XCUIGestureVelocity(400), thenHoldForDuration: 0.1)
XCTAssertTrue(remove.waitForExistence(timeout: 3))
XCTAssertTrue(target.exists)
XCTAssertEqual(proofMarkers(in: app).dropFirst(beforeSlow).filter { $0 == "haptic:remove" }.count, 0)
target.swipeRight(velocity: .fast)
XCTAssertTrue(remove.waitForNonExistence(timeout: 3))

let more = app.buttons["dulcet.upNext.more.0"].firstMatch
more.tap()
let menuRemove = app.buttons["Remove"].firstMatch
XCTAssertTrue(menuRemove.waitForExistence(timeout: 3))
app.navigationBars.firstMatch.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
XCTAssertTrue(menuRemove.waitForNonExistence(timeout: 3))

let verticalTarget = upNextGestureRow("Low Orbit", autoplay: true, in: app)
let beforeVertical = proofMarkers(in: app).count
let oldY = verticalTarget.frame.minY
let verticalStart = verticalTarget.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
verticalStart.press(forDuration: 0.05,
                    thenDragTo: verticalStart.withOffset(CGVector(dx: 0, dy: -100)),
                    withVelocity: XCUIGestureVelocity(400), thenHoldForDuration: 0.25)
XCTAssertLessThan(verticalTarget.frame.minY, oldY - 20)
XCTAssertEqual(proofMarkers(in: app).dropFirst(beforeVertical).filter { $0 == "haptic:remove" }.count, 0)
let queue = app.descendants(matching: .any)["dulcet.upNext"].firstMatch
let scrollBackStart = queue.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.25))
scrollBackStart.press(forDuration: 0.05,
                      thenDragTo: scrollBackStart.withOffset(CGVector(dx: 0, dy: 320)),
                      withVelocity: XCUIGestureVelocity(600), thenHoldForDuration: 0.1)
XCTAssertTrue(target.waitForExistence(timeout: 5))

let beforeDiagonal = proofMarkers(in: app).count
let diagonalStart = target.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
diagonalStart.press(forDuration: 0.05,
                    thenDragTo: diagonalStart.withOffset(CGVector(dx: -100, dy: 160)),
                    withVelocity: XCUIGestureVelocity(1200), thenHoldForDuration: 0)
XCTAssertTrue(target.exists)
XCTAssertEqual(proofMarkers(in: app).dropFirst(beforeDiagonal).filter { $0 == "haptic:remove" }.count, 0)
```

Add the independent clean-launch tap case, querying fresh elements after activation:

```swift
target.tap()
XCTAssertTrue(app.staticTexts["Disc 1 Track 2"].waitForExistence(timeout: 5))
XCTAssertTrue(upNextGestureRow("Disc 2 Track 1", in: app).waitForExistence(timeout: 5))
```

Attach rest, release, and settled-after-removal screenshots in the ordinary queued-row case for later visual evidence.

- [x] **Step 4: Type-check and run all five cases on the unchanged recognizer**

Use a leased DerivedData path and an external `RESULTS_DIR`. Run:

```bash
dd=$(dd-lease path --project dulcet-r17-flick --purpose tests)
anybuild -- xcodebuild test -project apple/Dulcet.xcodeproj -scheme DulcetiOS -configuration Debug \
  -destination 'platform=iOS Simulator,name=iPhone 18 Pro,OS=latest' \
  -derivedDataPath "$dd" -parallel-testing-enabled NO \
  -test-timeouts-enabled YES -default-test-execution-time-allowance 900 \
  -maximum-test-execution-time-allowance 900 \
  -resultBundlePath "$RESULTS_DIR/base-row-flicks.xcresult" \
  -only-testing:DulcetiOSUITests/DulcetiOSUITests/testUpNextTitleFlickRemovesQueuedRow \
  -only-testing:DulcetiOSUITests/DulcetiOSUITests/testUpNextTitleFlickRemovesLoneQueuedRow \
  -only-testing:DulcetiOSUITests/DulcetiOSUITests/testUpNextTitleFlickRemovesAutoPlayRow \
  -only-testing:DulcetiOSUITests/DulcetiOSUITests/testUpNextRowTapPlays \
  -only-testing:DulcetiOSUITests/DulcetiOSUITests/testUpNextRowBodyGestureControls
```

Expected: all three flick cases FAIL because no removal haptic is recorded and the next row does not advance; the controls and clean tap PASS. Inspect result bundles to confirm every case actually executed. If a control fails or a flick fails only in setup, correct the test and repeat the base run before changing the recognizer.

- [x] **Step 5: Commit the failing-first proofs and base evidence summary**

```bash
git add apple/DulcetiOSUITests/DulcetiOSUITests.swift apple/DulcetKit/Sources/DulcetKit/DeterministicFixture.swift docs/superpowers/plans/2026-12-08-up-next-row-body-flick.md
git -c user.name='legitimate-apps' -c user.email='309192374+legitimate-apps@users.noreply.github.com' commit -m "Prove Up Next title flicks need row-body tracking"
```

### Task 2: Route row-body touches through the existing flick recognizer

**Files:**
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetQueueHandleDrag.swift:255-313,350-373,499-509`
- Modify: `apple/DulcetKit/Sources/DulcetKit/DulcetUpNextList.swift:131-171,259-319,568-608`
- Test: `apple/DulcetiOSUITests/DulcetiOSUITests.swift` (cases from Task 1)

**Interfaces:**
- Consumes: `DulcetQueueHandleCallbacks.flickOnly(remove:)`, `DulcetQueueHandleMarkerView`, and `DulcetQueueCarryRecognizer.install(on:)`.
- Produces: an internal `DulcetQueueRowFlickMarker` view and `marker(at:in:includingPassive:)` lookup inside the recognizer. Existing handle callback signatures remain unchanged.

- [ ] **Step 1: Add the passive full-row marker**

Implement a `UIViewRepresentable` whose view is a clear `DulcetQueueHandleMarkerView` with fresh `.flickOnly` callbacks in both `makeUIView` and `updateUIView`. Set `isUserInteractionEnabled = false`, `isAccessibilityElement = false`, and `accessibilityElementsHidden = true`. Fill the proposed row size:

```swift
func sizeThatFits(
    _ proposal: ProposedViewSize,
    uiView: DulcetQueueHandleMarkerView,
    context: Context
) -> CGSize? {
    CGSize(width: proposal.width ?? 0, height: proposal.height ?? 0)
}
```

The existing `didMoveToWindow` on the marker view installs the list recognizer; do not add another recognizer.

- [ ] **Step 2: Prefer handles, then fall back to the row body**

Keep the current interactive-only search as the first pass. Add an `includingPassive` pass that may return a noninteractive marker and may traverse noninteractive hosting views. At touch start:

```swift
let point = first.location(in: scrollView)
let marker = Self.marker(at: point, in: scrollView)
    ?? Self.marker(at: point, in: scrollView, includingPassive: true)
```

Guard on the resulting callbacks exactly as before. This preserves reorder/trailing behavior and gives only otherwise-unmarked row-body touches the flick-only callback.

- [ ] **Step 3: Mark queued and AutoPlay row backgrounds**

On iOS, behind each existing `DulcetPlayerQueueRow`, add `DulcetQueueRowFlickMarker` only when that row currently offers its trailing gesture area. Use `remove(entry.id)` for queued rows and `removeAutoplay(offset: offset)` for AutoPlay rows. Keep the existing trailing `DulcetQueueFlickArea`, native non-full swipe, accessibility actions, and Edit conditions unchanged. Add no marker to the lifted reorder preview.

- [ ] **Step 4: Run the new cases and gesture unit tests**

Repeat the Task 1 UI command into `fixed-row-flicks.xcresult`; expected: four executed, four passed. Run `DulcetKitIOSTests/QueueHandleDirectionTests` through `anybuild -- xcodebuild test` with the `DulcetiOS` scheme, an iPhone 18 Pro destination, and parallel testing disabled; expected: all existing direction, velocity, threshold, cancellation, and flick-only callback tests pass.

- [ ] **Step 5: Run the existing adjacent UI proofs**

Run `testUpNextPhoneSpeedFlicksRemoveRowsAndASlowSwipeOnlyRevealsRemove` and `testUpNextHandleDragLandsTheRowWhereTheFingerLifts` with the same build and destination. Expected: both execute and pass, proving trailing flicks, native reveal, AutoPlay/lone trailing behavior, and vertical handle reordering still work. Do not run or edit the separately owned lower-edge tolerance proof.

- [ ] **Step 6: Commit the implementation**

```bash
git add apple/DulcetKit/Sources/DulcetKit/DulcetQueueHandleDrag.swift apple/DulcetKit/Sources/DulcetKit/DulcetUpNextList.swift
git -c user.name='legitimate-apps' -c user.email='309192374+legitimate-apps@users.noreply.github.com' commit -m "Let Up Next row-body flicks remove their rows"
```

### Task 3: Evidence, contract, and pull request

**Files:**
- Modify: `docs/superpowers/specs/2026-08-18-dulcet-design.md:3004-3017,8220`
- External state/report: paths supplied by the task brief
- External captures: directory supplied by the task brief

**Interfaces:**
- Consumes: passing result bundles and screenshot attachments from Tasks 1 and 2.
- Produces: the updated public queue contract, compressed visual evidence, the requested report, and an unmerged pull request.

- [ ] **Step 1: Export and inspect visual evidence**

Extract the ordinary queued-row case's rest, release, and settled screenshots, convert them to JPEG about 800 px on the long side at quality 50, and save them in the requested capture directory. Inspect the compressed images and confirm that the named row is present at rest and absent after the title-start gesture, with the next row in its place. Record the capture source and any limitation; do not claim a video if only frames were captured.

- [ ] **Step 2: Update the queue contract**

In §14.1, state that the existing recognizer accepts row-body touches on iOS while interactive handles retain reorder behavior. Keep the existing moving-sample velocity, 120 pt / 1000 pt/s and 75% thresholds, native partial Remove, vertical scrolling, one-removal, lone-row, and AutoPlay rules accurate.

Add at the top of §28, newest first:

```markdown
**2026-12-08 — A quick flick anywhere on an Up Next row removes it (§14.1).**
```

Follow it with only the observed test evidence: the three title-start cases, one haptic each, next-row advancement, controls, and adjacent trailing/reorder proofs. Name the simulator and actual test methods. Do not claim physical-device or VoiceOver execution unless it occurred.

- [ ] **Step 3: Run public gates and inspect the final diff**

Run `python3 tools/verify_design_tokens.py`, `git diff --check`, and the repository's relevant generated/type checks that can run in the current environment. Read `git status --short` and remove only artifacts created by this task that do not belong in the deliverable. Confirm `testUpNextHandleDragCarriesTheRowPastTheLowerEdge` has no diff.

- [ ] **Step 4: Commit and open the pull request**

```bash
git add docs/superpowers/specs/2026-08-18-dulcet-design.md
git -c user.name='legitimate-apps' -c user.email='309192374+legitimate-apps@users.noreply.github.com' commit -m "Document row-body Up Next flick removal"
git push -u origin r17-flick
ghx pr create --base main --head r17-flick --title "Let Up Next row-body flicks remove rows" \
  --body $'## Summary\n- route passive row-body touches through the existing Up Next flick recognizer\n- preserve native Remove, taps, More, scrolling, and handle reordering\n\n## Tests\n- three title-start queued/lone/AutoPlay flick cases, failed on base and passed after the fix\n- row-body controls, existing trailing-flick proof, and handle-landing proof\n- QueueHandleDirectionTests'
```

Use a concrete PR body naming the approach, tests, and evidence. Record the PR number and exact head SHA in the external report.

- [ ] **Step 5: Watch required CI and finish the report**

Watch the PR head until `core-ci`, `parity-gate`, and `apple-ci` are green. If a runner or download failure is demonstrated, re-run that failed infrastructure job once and record both runs. Do not merge. Finish the external report with the chosen approach and alternatives, every new test's observed base result and fixed result, adjacent tests, capture paths, PR/head, CI runs, and remaining uncertainty. Keep the external state file current throughout.
