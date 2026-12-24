# OpenSubsonic extension `dulcetLibrary`, versions 1 to 4

Dulcet Server advertises this extension in `getOpenSubsonicExtensions`:

```json
{ "name": "dulcetLibrary", "versions": [1, 2, 3, 4] }
```

It gives each user a personal **My Library**: the artists, albums and songs that user has added,
separate from everything the server holds (which the apps show as **Browse**). Membership belongs
to the user, like stars and ratings. Adding an album to one user's library changes nothing for
anyone else.

A client that does not see the extension advertised must not call these endpoints. On a server
without the extension, My Library has no server-side home. A client can then fall back to its own
convention, such as starred items, or hide the split. Everything below uses the ordinary
`/rest/<method>` transport, authentication, `f=` formats and error envelopes. The methods accept
GET and, under `formPost`, POST forms.

## Membership flag on ordinary responses

Every `child` (song), `album` and `artist` element the server returns carries
`"dulcetInLibrary": true` when that item is in the requesting user's library. Otherwise the
attribute is absent, never `false`. This covers getAlbum, getArtist, getSong, album lists, search3,
playlists, starred lists and the rest. It always means the item's own row: a song that is in only
through its album does not carry it, in any version. Clients that do not know the extension ignore the attribute,
as the OpenSubsonic spec requires of unknown fields.

An album whose files another release has replaced gets a new id, and its songs keep theirs. `getAlbum`
with the old id still answers error 70, with the album that took its place in the error's
`dulcetReplacedBy`, when there is exactly one and the caller may see it. People's favourites and My
Library entries have moved to it already.

## `addToDulcetLibrary`

| Parameter | Repeatable | Meaning |
|---|---|---|
| `id` | yes | A song, album or artist id. The server works out which. |
| `albumId` | yes | An album id. |
| `artistId` | yes | An artist id. |

Answers an empty `ok`. Adding an item that is already a member is not an error and keeps its
original added time.

Errors:
- `10` when no id is given.
- `70` when an id is not in the catalog. Then nothing is added: the call is all or nothing.

Membership is stored per item. Adding an album does not also add its songs one by one, and adding a
song does not add its album. The client decides how to present that, for example by showing an album
when any of its songs are members. From version 3 on a client can ask for the library the other way
round, where an added album's songs are in it: see `albumSongs` below.

## `removeFromDulcetLibrary`

Takes the same parameters as `addToDulcetLibrary`, and `albumSongs` from version 3 on. Answers an empty `ok`. Removing an item that
is not a member is not an error. Removing an id the catalog no longer has is also allowed, so a
member whose files were deleted can still be removed. An `id` that the catalog cannot resolve is
removed whatever its type.

`albumSongs=true` (version 3) removes what the person sees go, in one transaction:

- **A song leaves alone.** If its album is in the library, the album's row gives way to a row for each
  other song of it that the user may see, with the time the album was added; a song that already had a
  row of its own keeps that row's time. This holds as well for a song that is in by itself and through
  its album: removing only its own row would leave it in.
- **An album leaves with its songs**, those added by themselves included.
- **`removedAgo`** (optional, milliseconds) says how long ago the person removed it, for a removal that
  waited on an offline device. What was added after that moment, on another device say, stays. It is an
  age because the clocks of device and server need not agree. Without it everything named goes.

Without the parameter each call removes only the row it names, as in version 2: a song that is in
through its album stays in.

## `getDulcetLibrary`

| Parameter | Default | Meaning |
|---|---|---|
| `type` | all three | `artist`, `album` or `song`. Any other value returns error `0`. |
| `size` | 500 | Page size per type, at most 5000. |
| `offset` | 0 | Offset per type. |
| `albumSongs` | `false` | Version 3. `true` also lists and counts the songs of added albums. |
| `since` | none | Epoch milliseconds. Returns current members added after this time, including offline Dulcet API additions received after it. |

```json
{
  "subsonic-response": {
    "status": "ok", "version": "1.16.1", "type": "dulcet", "serverVersion": "0.1.0", "openSubsonic": true,
    "dulcetLibrary": {
      "artistCount": 1, "albumCount": 2, "songCount": 14,
      "shows": "added",
      "changed": "2026-10-12T18:04:11.532Z",
      "server": { "artistCount": 310, "albumCount": 1204, "songCount": 14980, "genreCount": 96, "playlistCount": 3 },
      "artist": [ { "id": "…", "name": "…", "dulcetInLibrary": true } ],
      "album":  [ { "id": "…", "name": "…", "dulcetInLibrary": true } ],
      "song":   [ { "id": "…", "title": "…", "dulcetInLibrary": true } ]
    }
  }
}
```

- The counts are whole-library totals for the user, whatever `type`, `size` and `offset` say.
- `server` says how much the server holds that this user may see, however much of it they have
  added: `artistCount`, `albumCount`, `songCount` and `genreCount` as of the last finished scan, and
  `playlistCount`, the playlists every user can see, as of now. A server that does not state it has
  no such object, and a client then shows no numbers.
- In version 2, `shows` is the calling user's Library preference: `"added"` (default, only what the
  user has added) or `"everything"` (all music on the server, new music included). Changing it adds
  no `library_item` rows and keeps what the user added intact; counts, lists and `dulcetInLibrary`
  continue to mean what was added, in both settings. Clients that know only version 1 ignore
  `shows` and behave unchanged.
- `artist`, `album` and `song` use the same element shapes as `getArtists`/`getArtist`,
  `getAlbumList2` and `getSong`. Each list is ordered newest addition first, with ties broken by id.
- `changed` is the user's library clock. It moves forward on every add, remove or `shows` change, and two
  writes in the same millisecond still give two different values. It is absent until the user's
  first write. Clients compare it for equality only. When it differs from the value they hold,
  they refresh the library. `since` only helps with additions: removals have no tombstones, so a
  client must establish completeness from the whole-library totals or perform a full re-read
  (§29.9). Dulcet API writes advance the same clock. An offline API addition keeps its original
  action time, but also has a persistent receipt time used by this endpoint's `since` filter;
  an equal-count replacement cannot disappear from the incremental read, even after journal pruning.
- Library writes never move the server's scan clock (`getScanStatus.lastScan`). A scan moves `changed`
  only for a person whose library rows it had to rewrite: an album or artist they added was merged, divided
  or lost a song to another album. Songs that a scan brings to an added album don't move it.

### `albumSongs=true` (version 3)

Without the parameter the answer is exactly version 2's. With it, `song` holds the songs that were added
and the songs of the albums that were added:

- Each song once, and only songs in folders the user may see. `songCount` counts them all.
- Ordered newest first by when the song was added, or its album where the song has no row of its own;
  ties by id. `since` lists a song when either time is after it.
- A song that is in only through its album carries `"dulcetInLibraryByAlbum": true` and no
  `dulcetInLibrary`.
- Every listed `artist`, `album` and `song` carries `dulcetAdded`, the time it is ordered by, so a client
  can order across the three lists.
- `songSet` says which songs these are, whatever `type`, `size`, `offset` and `since` say: the 64-bit FNV-1a hash
  of each song id's UTF-8 bytes, summed modulo 2^64, as 16 lowercase hexadecimal digits. The order of
  the songs does not matter, and an empty library is `0000000000000000`. For `foobar` alone it is
  `85944171f73967e8`.

Membership through an album is worked out on every read and stored nowhere. A song that a scan brings
to an added album is therefore in at once, and one whose file is gone is out, while `changed` stands
still. A client that holds the library compares `changed`, `songCount` and `songSet`; all three the same
means nothing changed. After a `since` read it can work out `songSet` over the songs it then holds: only
if that is the server's figure did it miss nothing, because a scan's changes are not additions `since`
would list.

## `setDulcetLibraryShows` (version 2)

| Parameter | Required | Meaning |
|---|---|---|
| `shows` | yes | `added` or `everything`. Sets the calling user's Library preference. |

Answers an empty `ok`. The setting belongs to the calling user only and shares one stored value
with Dulcet API `settings.libraryShows` (`GET`/`PATCH /dulcet/v1/me`). Changing the value moves
the user's library clock (`changed`), so other devices notice it on their next refresh. Setting it
to its current value is harmless.

The server's owner can set it for a person with `dulcet-server user library <name> everything`.

Errors:
- `10` when `shows` is missing or empty.
- `0` for any value other than `added` or `everything`.

## Playlists (version 4)

What the calling user may do with a playlist is part of every `playlist` element that `getPlaylists` and
`getPlaylist` return, beside `public`, `owner` and `readonly`. A field that is absent is false or unknown.

| Field | Meaning |
|---|---|
| `readonly` | `true` when the caller may not change the songs, otherwise `false`. |
| `dulcetOwnerName` | The display name of the playlist's maker. Absent when there is none. |
| `dulcetInLibrary` | `true` when it belongs in the caller's My Library: their own, shared with them by name, or kept with `addToDulcetLibrary`. |
| `dulcetFolder` | The caller's own folder it is in: see [playlist folders](dulcet-playlist-folders-extension.md). |
| `dulcetShared` | `true` when somebody else made it and shared it with the caller by name. |
| `dulcetPeople` | How many people are in it, the maker included. Only from 2 up, and only for the maker and those people. |
| `dulcetPeopleNames` | The first five of them as `{id, name, me}`, the maker first, then in the order they were added. Present when `dulcetPeople` is; `me` is `true` for the caller and otherwise absent. |
| `dulcetNew` | `true` for a person it is shared with who has not opened it yet: see `seenDulcetPlaylist`. |
| `dulcetMayRename` | `true` when the caller may change its name and description now. |
| `dulcetMayPublish` | `true` when the caller may flip `public` from what it is now: put a private playlist in for everyone, or take a public one out. |
| `dulcetMayDelete` | `true` when the caller may delete it. |
| `dulcetSmart`, `dulcetMayEditRules` | See [smart playlists](dulcet-smart-playlists-extension.md). |

The server remembers who added each song. Every `entry` of `getPlaylist` says so to the playlist's maker and the
people it is shared with, and to nobody else who may read it:

| Field | Meaning |
|---|---|
| `dulcetAddedBy` | The display name of the person who added this song, or their user name when they have none. |
| `dulcetAddedById` | That person's id, the one Dulcet API uses. |
| `dulcetAddedByMe` | `true` when that person is the caller. |

All are absent when nobody is known: for songs from before the server kept this, and once the person's account
is gone. A song keeps its person when the list is reordered or other songs come and go. Of two equal songs, the
one that is taken out goes with its person; `updatePlaylist` with `songIndexToRemove` says which one that is.

The same rule decides the writes, so an absent field means that the call answers error `50`:

- While a playlist is private, its maker and the people it is shared with change its songs, and its maker
  changes the name and description.
- While it is public, administrators change both, and so do its maker (both) and the people it is shared
  with (the songs) when their account may publish playlists.
- Its maker makes it public, with that same right. Its maker and administrators always take it back.
- Only its maker deletes it.

`updatePlaylist` with the `name`, `comment` or `public` that the playlist already has changes nothing and needs
no right. A playlist the caller cannot read answers `70`, as an unknown id does.

`addToDulcetLibrary` and `removeFromDulcetLibrary` also take `playlistId`, repeatable, alone or beside the
other ids:

- Adding takes a playlist the caller can read. Otherwise the call answers `70` and adds nothing.
- The caller's own playlists and those shared with them belong to their library already. Adding or removing one
  succeeds and changes nothing.
- Removing also works for a playlist the caller can no longer read, and says nothing about whether it exists.
- A kept playlist leaves the library by itself when its maker or an administrator takes it back from everyone,
  unless it is shared with the caller, and when it is deleted. It does not return by itself.

`getDulcetLibrary` does not list or count playlists, so a client of version 1 to 3 meets no type it does not
know; a client reads them from `getPlaylists` by `dulcetInLibrary`. The library clock (`changed`) moves for
everyone whose playlists in My Library change: kept or let go, made or deleted, shared with them or no longer,
or taken back from everyone.

`getDulcetLibrary` carries `playlistSet`, a figure over the playlists the caller can see as they are now. It is
another one after a playlist came, went, was changed or changed library, after the people in one or their names
changed, and after the caller's own rights did. A client reads `getPlaylists` again then, and not for every album
added. The figure says nothing else; compare it only with the last one.

Its `server` object carries `albumSet`, made the same way over every album the caller can see: which albums there
are, and for each its name, artist, year, genre, dates, number of songs and length. It is counted once for each
finished scan and says nothing of the caller's own plays, stars or library, so a client that holds the whole list
reads it again only when the figure is another one.

`getDulcetLibrary` carries `publishesPlaylists: true` when the calling account has the right to publish.
Administrators always have it. For everyone else it is off until an administrator turns it on, over Dulcet
API only (`permissions.publishPlaylists` on `PATCH /dulcet/v1/users/{userId}`). An account that already had a
public playlist, and may share, got it when the server was upgraded to this.

### The people in a playlist

| Call | Parameters | Answer |
|---|---|---|
| `getDulcetPlaylistPeople` | `id` | `dulcetPlaylistPeople`, below. |
| `updateDulcetPlaylistPeople` | `id`; `add` and `remove`, both repeatable, with account ids | The same, as it is after the change. |
| `seenDulcetPlaylist` | `id` | An empty `ok`. |

```json
"dulcetPlaylistPeople": {
  "people": [
    { "id": "u1", "name": "Robin", "maker": true, "me": true, "songs": 12 },
    { "id": "u2", "name": "Sam", "songs": 3 }
  ],
  "others": [ { "id": "u3", "name": "Kim (kim)" }, { "id": "u4", "name": "Kim (kim2)" } ]
}
```

- `people` has the maker first, then the others in the order they were added. `maker` and `me` are absent when
  they are not so. `songs` counts the songs that person added, of those the caller is shown.
- `others` has every other account on the server by name, for a maker whose account may share
  (`permissions.share` in Dulcet API). For everyone else it is absent. It is `[]` when nobody is left to add.
- `name` is the display name, or the account name when there is none. Where two people in one answer have the same
  name, the account name follows in brackets.
- Only the people in a playlist may ask. For everyone else, also while it is public, it answers `70`.
- Only its maker adds and removes people; adding also takes the right to share. A person it is shared with may
  `remove` their own id and nothing else: that is leaving, and `people` is then empty. Otherwise the call answers `50`.
- The call is all or nothing. An account to add that does not exist answers `70`; the same id in `add` and `remove`
  answers `0`. Adding somebody who is in it and removing somebody who is not change nothing.
- The songs a person added stay when they are no longer in the playlist, and so does who added them.
- `seenDulcetPlaylist` says that the caller has opened the playlist, which takes `dulcetNew` away on all their devices.
  A client sends it when the person opens the page, not when it reads ahead. For the maker and for other readers it
  changes nothing. Somebody who is removed and added again has it as new again.

## Why an extension, not stars or a playlist

Stars already mean "favourite" in every Subsonic client, and a user can favourite something without
collecting it, or collect something without favouriting it. A special playlist would hold only
songs, would be visible to other clients as clutter, and would carry the playlist edit semantics,
which exist for ordered lists. A named, advertised extension keeps the base API unchanged and lets
any OpenSubsonic client adopt My Library if it wants to.
