# Find a song by a line you remember

Check for `dulcetLyricsSearch` version 1 in `getOpenSubsonicExtensions`. Send a normal
authenticated OpenSubsonic request to
`/rest/searchDulcetLyrics?query=cafe%20lantern&count=20&offset=0&f=json`.

The required `query` is plain text. The server ignores punctuation, case and accents.
It searches for a phrase first, then a close group of words in any order, then all the
words anywhere in a song. Finally, the server checks up to 256 visible candidates for approximate matches, including
misspellings and a forgotten word in a longer line. Common words alone can be ambiguous.
Queries with no words, more than 32 words or more than 512 normalized characters return no matches.
`count` defaults to 20 and is capped at 500. `offset` skips that many visible matches.

Read `dulcetLyricsSearch.song` in the usual response envelope. Each item has the same
fields as a `search3` song plus a plain `line` for display under its title. For example,
with the other song fields omitted for brevity, the response contains

```json
{
  "dulcetLyricsSearch": {
    "song": [
      { "id": "t1", "title": "Night Shift", "line": "Café lantern, keep the bakery bright" }
    ]
  }
}
```

Each song appears once. A search with no matches returns an empty song list.
Use the song ID with `getLyricsBySongId` for the full lyrics. Ordinary `search3` is unchanged.

The SQLite FTS5 index builds in batches at startup and refreshes after scans, including
edits to a sidecar beside an unchanged audio file. Searches can return partial results
while it builds. Only local sidecars and embedded lyrics are indexed. The search works
with LRCLIB disabled and never requests remote lyrics.
