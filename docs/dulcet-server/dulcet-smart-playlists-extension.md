# OpenSubsonic extension `dulcetSmartPlaylists`, version 1

Dulcet Server advertises `{"name":"dulcetSmartPlaylists","versions":[1]}`. A smart playlist has rules, and the server
keeps its songs to them. To every other client it is a playlist like any other, `readonly`, with the songs that fit the
rules now. Transport, auth and error envelopes follow [My Library](dulcet-library-extension.md).

In `getPlaylists` and `getPlaylist` it has `dulcetSmart: true`, and for the person who may change its rules
`dulcetMayEditRules: true`. Its songs are nobody's to change: `createPlaylist` and `updatePlaylist` answer `50` for them.
Renaming, sharing, publishing, keeping and deleting it are as with any playlist.

| Method | Parameters | Response child |
|---|---|---|
| `createDulcetSmartPlaylist` | `key`, `name`, `rules` | `playlist` as in `getPlaylists`, without its songs |
| `updateDulcetSmartPlaylist` | `playlistId`, `rules`, optional `name` | the same |
| `getDulcetSmartPlaylist` | `playlistId` | `dulcetSmartPlaylist` with `rules` as JSON text |
| `previewDulcetSmartPlaylist` | `rules`, optional `playlistId` | `dulcetSmartPlaylist` with `songCount`, `duration` in seconds and `covers`, the cover art ids of up to four albums |

`key` is any text the client chooses for the playlist it is about to make. Sent again with the same one, after an answer
that was lost, the call makes nothing new and answers with the playlist. Only the maker reads and changes the rules.
`previewDulcetSmartPlaylist` keeps nothing.

## Rules

```json
{
  "from": "library",
  "match": "all",
  "rules": [
    { "field": "year", "operator": "between", "value": 1990, "to": 1999 },
    { "field": "lastPlayed", "operator": "notInLast", "value": 3, "unit": "months" },
    { "match": "any", "rules": [
      { "field": "genre", "operator": "contains", "value": "rock" },
      { "field": "favorite", "operator": "is", "value": true }
    ] }
  ],
  "limit": { "count": 25, "unit": "songs", "by": "mostPlayed" },
  "live": true,
  "zone": "America/New_York"
}
```

- `from`: `library` (the default) for the songs of the maker's My Library, `server` for all they can see.
- `match`: `all` (the default) or `any`. A rule may be a group with a `match` and `rules` of its own, five deep at most.
  There are 100 rules at most, and at least one or a limit.
- `limit`: `unit` is `songs`, `minutes`, `hours`, `megabytes` or `gigabytes`. `by` says which songs are taken first and
  the order they stand in: `random`, `title`, `artist`, `album`, `genre`, `highestRating`, `lowestRating`, `mostPlayed`,
  `leastPlayed`, `mostRecentlyPlayed`, `leastRecentlyPlayed`, `mostRecentlyAdded`, `leastRecentlyAdded`, `mostPopular`
  (listeners worldwide). Without a limit the songs stand by artist, year, album and number. No playlist holds more than
  10,000.
- `live`: `true` by default. With `false` the songs are chosen when the rules are saved and stay.
- `zone`: where the maker's days begin and end; UTC when left out.

| Fields | Operators | Value |
|---|---|---|
| `title`, `artist`, `album`, `albumArtist`, `composer`, `genre`, `comment`, `kind` (FLAC, MP3, AAC …) | `contains`, `notContains`, `is`, `isNot`, `startsWith`, `endsWith` | text; with `is` and `isNot` it may be empty |
| `year`, `duration` (seconds), `plays`, `rating` (0 to 5), `bpm`, `bitRate` (kbit/s), `sampleRate` (Hz), `track`, `disc` | `is`, `isNot`, `greaterThan`, `lessThan`, `between` | a whole number, and `to` with `between` |
| `added`, `lastPlayed` | `is`, `isNot`, `after`, `before`, `between` | a day, `2026-12-24`, and `to` with `between` |
| | `inLast`, `notInLast` | a whole number and `unit`: `days`, `weeks`, `months` |
| `favorite`, `compilation`, `lossless`, `atmos` | `is` | `true` or `false` |
| `playlist` | `is`, `isNot` | the id of a playlist |

Text is compared without regard to case and accents. Of several artists or genres one is enough for `is`, and `isNot`
means none of them. `year` is when the song first came out. Plays, ratings and favorites are the maker's own, whoever
listens to the playlist. What isn't known about a song fits only `isNot`; a song that was never played counts as not
played lately, with 0 plays. `added` is when a song came into My Library, or onto the server with `from: server`.

A rule about a playlist that was deleted, or that the maker may not read, fits no song, with `isNot` as well.

## When the songs change

A few seconds after a favorite, a rating, a change of My Library, of the catalog or of a playlist the rules name; about a
minute after a play, together with all others until then; as days pass; and at once when somebody opens the playlist.
Nothing is written when the songs are the same. A list by `random` keeps the songs that still fit and fills only the
gaps, so a device that keeps it offline doesn't load it all again. A song that stays keeps its entry.

## Errors

Rules the server doesn't understand are `0` with the reason `invalid-request`, and what is wrong with them in the
message; nothing is left out in silence. A playlist can't be made from itself, directly or through others: `0` with
`conflict`. A playlist that isn't there, or has no rules, is `70`; somebody else's rules are `50`.
