# Up Next row-body flick design

## Outcome

On iPhone, a quick left flick beginning on an Up Next row's artwork, title, or empty row body removes
exactly that entry and plays the existing removal haptic. This applies to every user-queued row,
including the lone queued row, and to AutoPlay rows. The existing native trailing Remove action,
reorder handles, Edit controls, accessibility actions, row activation, More menu, and vertical list
scrolling keep their current behavior. macOS and tvOS do not change.

## Approaches considered

1. **Add passive row-body markers to the existing list-owned recognizer (chosen).** Reuse its moving
   touch velocity, direction lock, distance thresholds, and single-completion path. Existing
   interactive handle markers retain priority; a passive row marker supplies flick-only callbacks
   everywhere else on the row.
2. **Enable native full swipe.** This is a smaller API change, but native `allowsFullSwipe: true` did
   not reliably commit phone-speed gestures in the existing implementation. It also replaces the
   deliberate partial-reveal behavior rather than adding a velocity-specific completion beside it.
3. **Add a second list-wide pan recognizer.** A new recognizer would duplicate the existing touch
   tracking and require fresh arbitration with the scroll view and native swipe recognizers. That
   adds risk without improving the known velocity logic.

## Gesture architecture

A row gets a clear, accessibility-hidden `UIViewRepresentable` marker behind its content on iOS when
flick removal is offered. The marker fills the row, does not intercept touches, and carries
`DulcetQueueHandleCallbacks.flickOnly` for that entry. Its `updateUIView` replaces the callback so
cell reuse cannot remove a stale entry. Attaching the marker installs the existing recognizer on the
nearest list scroll view.

At touch start, `DulcetQueueCarryRecognizer` first searches only interactive markers. A reorder
handle therefore keeps its reorder callbacks, and the existing trailing flick-only areas keep their
current behavior. If none contains the point, it searches passive row markers and takes the row's
flick-only callbacks. No match fails the custom recognizer as before.

Horizontal movement is tracked without beginning the custom recognizer, leaving the native partial
swipe free to reveal Remove. On release, the existing `removesOnRelease` predicate commits a quick
left flick or a release past the distance threshold. It then clears callbacks and ends, so one touch
can remove only one row. A slow short swipe fails the custom path and remains revealed. A mostly
vertical movement invokes `began`; flick-only callbacks refuse it and the recognizer fails, yielding
to list scrolling. A vertical movement on an interactive reorder handle begins the unchanged carry
path, including edge scrolling.

The marker has no accessibility element or label. Remove remains available through the native swipe
action and its accessibility action. No marker is added in Edit mode or at accessibility text sizes,
matching the existing trailing gesture-area policy.

## Verification

Add focused iPhone XCUITest cases using the paused editable-queue layout fixture:

- a title-start phone-speed flick removes an ordinary queued row and advances the next queued row;
- the same gesture removes the lone queued row after setup reduces the queue through native Remove;
- the same gesture removes an AutoPlay row and advances the next AutoPlay row;
- a fresh-launch row tap jumps to that song and advances the following queued row;
- slow partial swipe reveals Remove without removal, More opens and dismisses, and vertical and mostly
  vertical drags leave the row present.

Run each new flick case against the unchanged `fbfe4c0d3` production code and record its failure
before implementing the marker. After implementation, run those cases, the existing trailing-flick
proof, and the existing handle landing/reorder proof through `anybuild` with parallel testing
disabled. Leave `testUpNextHandleDragCarriesTheRowPastTheLowerEdge` unchanged as required by the
brief. Capture a title-start flick sequence and compressed frames for visual evidence. Update spec
§14.1 and add the dated §28 observation only after the passing runs.
