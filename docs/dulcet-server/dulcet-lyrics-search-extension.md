# Find a song by a line you remember

Check for `dulcetLyricsSearch` version 1 in `getOpenSubsonicExtensions`. Send a normal
authenticated OpenSubsonic request to
`/rest/searchDulcetLyrics?query=cafe%20lantern&count=20&offset=0&f=json`.

The required `query` is plain text. The server ignores punctuation, case and accents.
The server compares words in order across adjacent lyric lines. A passage may span
up to the number of query words plus one line, allowing one word per line and
one omitted lyric word. Line breaks do not reset the edit allowance. The server ranks
an exact phrase first, then a single character insertion, deletion, substitution or
adjacent transposition in one word, then a missing word inside a query of at least
three words, then an extra word in a query of at least four words. All remaining
words must match exactly. A two-word query can also match two one-edit variants
when both query words have at least four characters and share their first three
characters with the respective lyric words. A single word must match exactly.
Repeated words count separately. Within a quality tier, more occurrences of the
best match win. Listener count breaks remaining ties, followed by stable index order.

The returned `line` joins matching adjacent lines with a space. Excerpts over 100
characters are trimmed around the match at word boundaries with an ellipsis at
each cut. A longer match can exceed that length to keep the phrase intact.

Search considers up to 600 visible exact candidates and 600 additional visible
candidates found by matching intact phrase fragments. When that second pool
fills, each possible edit position gets a share before unused slots are filled
in index order. Very common phrases may have more candidates than this.
Ranking precedes paging.

The one-word allowance keeps at least three exact words when the query contains
an extra word. Requiring order and limiting gaps to one word helps distinguish
a remembered line from words scattered through a song. In a local comparison,
20 of 20 invented phrases absent from the index returned results under the old
rules. Four returned results with this threshold, each matching five consecutive
words out of six. Requiring the sixth would also reject an extra word at the end.
Very short phrases can occur in many different songs.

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
