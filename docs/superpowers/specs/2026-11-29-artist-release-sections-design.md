# Artist release sections design

## Outcome

An artist page keeps its existing artwork, Play and Shuffle header, then shows at most four Top Songs, a See All action, and releases ordered newest first. Albums appear near the top instead of below the complete Top Songs response. Album tiles expose the same Add to My Library action as Server Albums tiles.

## Approaches considered

1. **Shared core grouping plus shared Apple presentation (chosen).** Preserve one release-classification policy across platforms, use the existing Apple artist components for the compact list and membership action, and add focused core and Swift tests. This keeps iPhone, iPad and Mac behavior aligned without changing the wire contract.
2. **Apple-only release classification.** This would be a smaller diff but would let Android and Apple classify the same untyped release differently. Rejected.
3. **Server-side inference.** This would require each server implementation to adopt the same heuristic and would not help other OpenSubsonic servers consistently. Rejected.

## Presentation

The artist header and native track-row interactions remain unchanged. Top Songs initially renders `prefix(4)` in its existing order. When more songs exist, See All pushes a native Top Songs route backed by the same reader query. The full page renders the response's first 20 songs, which suppresses a Load More control that could not fetch beyond the existing bounded query. No additional latest-release shelf duplicates a release already present in the discography.

On this artist's own page, a Top Song's secondary line names its album, not the artist again. Other track-row contexts retain their existing artist/album metadata.

Release sections are Albums, Singles & EPs, Compilations and Appears On, preserving the existing cross-platform group vocabulary. Explicit live and other non-EP release types remain Albums rather than introducing an Apple-only group. Grids and rows keep the shared adaptive and accessibility-size behavior. At accessibility text sizes the iPhone hero grows to fit the stacked title and actions instead of clipping or fading them out at rest. Hero symbols cap at XXXL and offer the Large Content Viewer; page text colour is scoped below the hero, and enabled Play uses the registered `labelOnAccentFill` glyph pair, so native prominent controls keep their contrast in both schemes. Disabled Play retains the system glyph colour. The pre-iOS-26 fallback uses the shared `dulcetProminent` style. The tile membership button uses the existing Server Albums control, optimistic mutation state, accessibility labels, and minimum touch target.

## Classification and ordering

OpenSubsonic `releaseTypes` is authoritative whenever present. Existing explicit-type behavior remains unchanged. Only a release with no `releaseTypes` uses the fallback:

- one through six songs: Singles & EPs;
- seven or more songs: Albums;
- unknown or zero song count: Albums, because the release's size is not evidence for a small-release classification.

The fallback is a presentation classification, not a claim that the server supplied an EP or single type. Existing original-release-date, year, title, and undated-last ordering is unchanged.

## Data flow and compatibility

The reader already carries release types, original release dates, song counts, and ordered artist discographies. The change extends the existing grouping policy and consumes those values in the shared Apple artist presentation. It adds no endpoint, server request, dependency, persisted schema, or membership mutation. Add to My Library continues through the established reader mutation path.

## Verification

- Core regression: explicit types take precedence; the 1/6/7/zero-count boundaries group correctly; date ordering and guest credits remain unchanged.
- Apple regression: the compact Top Songs list contains four rows while See All exposes the rest; the artist prefix is omitted only in artist context.
- Native UI proof: a disposable local fixture supplies a 20-song Top Songs oracle; the test observes four compact rows, opens See All and scrolls to the oracle's unique final song, then exercises tile Add to My Library with server read-back. Core owns the grouping/order oracle; the paired artist/discography captures expose the release sections for visual review.
- Visual proof: shrunk JPEGs at default and largest text on iPhone, with before/after comparisons. iPad and Mac artist pages are exercised through their existing native paths and builds.
- The existing design-token, XCUITest type-check, Xcode project generation, required PR checks, and independent screenshot design review must pass.
