# Song menus and playlist filling

## Outcome

Every playable song exposes the same applicable actions, including Add to Playlist, Rating and Create Station. An editable playlist can be filled from its own page, including while empty and while editing. Artist release counts agree, album shelves can use known track art, and iPhone playlist rows leave visible durations to VoiceOver as album and queue rows already do.

## Observed causes

- Search song rows replace `DulcetTrackMenuItems` with `DulcetSearchResultMenuItems`, whose song branch omits playlist and rating actions. Now Playing has a separate menu, although it already includes those two actions.
- Up Next applies a second queue-only context menu outside `DulcetPlayerQueueRow`, replacing the row's full song menu on a long press.
- The playlist page uses the generic empty-state component without an action; Edit contains only the positional song list and Done.
- Listen Now's similar-song source chooses a representative song from recent albums and has no input for an explicitly selected song or artist.
- `DulcetArtistDiscography.albumCountLabel` counts only the `albums` group, while artist list rows use the server's release count.
- Playlist track rows retain `DulcetReaderTrackRow.showsDuration == true`; the iOS album and queue changes did not alter that call site.
- A list album whose response has no `coverArt` publishes no artwork reference even when a cached track belonging to that album has one.

## Design

### One song-action vocabulary

`DulcetTrackMenuItems` remains the default for song rows and gains Create Station. Search's song case delegates to it with the search activation, queue addition, rating and download state; album and artist search behavior stays separate. Up Next keeps its queue commands in the row's shared menu, with no outer queue-only menu to replace them. All reader rows use the same vocabulary. Now Playing keeps its existing layout and uses the same builder without the redundant play/queue group; its specialized rating identifiers, download action and sleep timer remain intact.

An unavailable-offline song keeps only actions that can work. A song or artist from another account never starts a station in the current account.

### Stations seeded by the selected item

`DulcetLibraryQuery.listenNowStation(DulcetProviderItemID)` uses the existing facade request fields: kind `listenNow`, list type `artistStation`, and raw ID equal to the opaque song or artist seed. Core `LibraryQuery.ListenNow` carries an optional seed; its cache key includes that seed.

A seeded read reuses `ListenNowTransport` and `listenNowSpec`, calling `getSimilarSongs2(id:count:)` for the selected ID instead of choosing a recent-album representative. Existing OpenSubsonic error 70, HTTP 404 and HTTP 501 handling yields an empty station. Other failures retain the reader's normal cached/error behavior.

`DulcetCreateStationMenuItem` resolves the station when its menu appears and when activated. A live empty result marks it unavailable without starting playback; offline and failed reads do not revoke availability. Activation replaces playback with the returned songs in order, named after the selected song or artist. No ranking, protocol policy or external similarity service is added to the view.

### Add songs from the playlist

`DulcetPlaylistSongPicker` is a sheet with Search and Library choices. Search uses the existing `DulcetReaderSearchModel`; Library uses the existing `.songs` reader window. Song rows reuse the shared row presentation and hold an ordered pending selection across both sources. Activating a row toggles its check and Added value; Done appends every picked song in pick order through `DulcetPlaylistEditor.perform(.append(...))` and dismisses the picker. Nothing is appended before Done. This is the same optimistic, durable editing path as Add to Playlist elsewhere.

An editable playlist offers Add Songs from its empty state's prominent action, its More menu and Edit's toolbar. Read-only playlists expose none of these. The empty state uses `DulcetStateMessage` without a redundant helper caption, and Play and Shuffle stay hidden until the playlist has songs. On iPhone the resulting confirmation sits below the navigation bar rather than covering Edit. No new layout tokens or search/ranking behavior are introduced.

### Small presentation corrections

- Artist headers use `header.albumCount` when supplied and otherwise count all releases in the discography, rendered with `artistReleaseCount`. The hero's Shuffle glyph uses the registered white-on-artwork pair, and the redundant Library Artists caption is gone.
- Album-list reads select a cached, present track cover only for an album with no cover of its own. One batched fallback query per window preserves the existing per-kind read bound; explicit album art always wins.
- iPhone playlist rows pass `showsDuration: false`; their combined accessibility label and value still speak duration. Play and Shuffle both use the large iOS control size.
- Up Next merges the device's current download state. Reader, Search, Now Playing and queue rows share `DulcetPresentationStore.downloadAction`, which keeps existing downloads actionable offline without offering a new transfer that cannot start.
- A state with an action but no description gets a standard top gap before the action. The shared empty-list title is sentence case.

## Verification

Core tests pin song and artist seed requests, distinct cache keys, supported results and unsupported responses. Cache tests pin track-art fallback, explicit-art precedence and cross-account isolation. Swift tests pin request mapping and total release counts.

An iPhone UI proof against the disposable fixture opens Search, Library > Songs, a playlist and Up Next and requires Add to Playlist in each; creates and fills an empty playlist through Add Songs; starts song- and artist-seeded stations and inspects their queues; compares artist counts; and captures Most Played art and duration-free playlist rows. Captures cover light, dark and one XXXL empty-playlist state. Now Playing's existing layout is outside the change.

## Assumptions

- Create Station uses the existing `getSimilarSongs2` endpoint directly rather than adding a server or Dulcet API contract.
- A station action can appear while its candidate read is pending; a live empty or unsupported answer hides it, and activation still requires returned songs.
- Choosing songs keeps the sheet open; Done appends the pending picks in order, and a later pass may add the same song again.
