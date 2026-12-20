# Find a song by a line you remember

Check for `dulcetLyricsSearch` version 1 in `getOpenSubsonicExtensions`. Send a normal
authenticated OpenSubsonic request to
`/rest/searchDulcetLyrics?query=cafe%20lantern&count=20&offset=0&f=json`.

The required `query` is plain text. The server ignores punctuation, case and accents.
It searches for a phrase first, then a close group of words in any order, then all the
words anywhere in a song. Finally, the server checks up to 256 visible candidates for approximate matches, including
misspellings and a forgotten word in a longer line. Common words alone can be ambiguous.
A missing or empty `query` returns error 10. Nonempty queries with no words, more than 1,024
raw characters, more than 32 words or more than 512 normalized characters return no matches.
`count` accepts 1–100 (default 20). `offset` skips 0–500 visible matches (default 0).
Invalid page parameters return an empty page. Query strings and form POST bodies are limited
to 64 KiB. Oversized forms return HTTP 413.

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


The standalone `scan` command waits for indexing. Catalog changes retire the old lyrics
in the same transaction. A changed sidecar can temporarily disappear from search until
its replacement is indexed. The first upgrade from the original lyric index rebuilds it.

For search, each sidecar and each embedded lyrics record is limited to 256 KiB.
Oversized sources are skipped. Search considers the first 4,096 lines per source and up
to 2,048 characters per line. A song stores at most 64 KiB of display lines and 128 KiB
of normalized words. Multiple timestamps sharing one body do not expand that body in the index.
