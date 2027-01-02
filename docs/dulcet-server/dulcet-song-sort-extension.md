# List every song in another order

Check for `dulcetSongSort` in `getOpenSubsonicExtensions`. The server advertises versions 1 and 2.
The last two rows below need version 2. All the others work with version 1. Add `dulcetSort` to the
`search3` request that lists every song:
`/rest/search3?query=&artistCount=0&albumCount=0&songCount=100&songOffset=0&dulcetSort=artist&f=json`.

| `dulcetSort` | Order |
|---|---|
| `title`, `titleDescending` | title, as without the parameter |
| `time`, `timeDescending` | length in whole seconds |
| `artist`, `artistDescending` | the song's first artist |
| `album`, `albumDescending` | the album's sort name; its songs stay in disc and track order both ways |
| `genre`, `genreDescending` | genre; songs without one are last both ways |
| `mostPlayed`, `leastPlayed` | this account's number of plays, most first or fewest first, including songs never played |
| `lastPlayed`, `lastPlayedAscending` | when this account last played the song; `lastPlayed` starts with the newest, `lastPlayedAscending` with the songs never played |
| `recentlyAdded`, `recentlyAddedAscending` | when the song came into the library (`created`) |
| `releaseDate`, `releaseDateAscending` | the album's first release, as in the [albums' order](dulcet-album-sort-extension.md), shared by all its songs |

For both date orders, newest comes first unless the name ends in `Ascending`. Missing dates come
last either way. On the same date, albums follow by sort name and ID, their songs by disc, track
and ID. This keeps an album added in one scan together. A song added later has its own `created`.

Other ties follow by title, then by ID. Names sort with letters of any script first, without regard
to case or accents, then digits and signs. Artists and albums sort without a leading article.

`songCount`, `songOffset`, `X-Total-Count` and the songs themselves are the same as without the
parameter. An unknown value fails with error 0. So does `dulcetSort` with words in `query`, or without
`artistCount=0` and `albumCount=0`. `search2` takes it too.

## How long an order holds

The server works an order out once and cuts every page from it, so the pages of one order fit together.
A finished scan, or a change of the folders an account may see, takes effect on the next page, whichever
page that is. The orders by plays and last played are made anew for the page at offset 0, at most every
two seconds; later pages come from the same order. Orders by plays and last played expire after ten minutes.

At most 64 orders are kept, at four bytes a song each.
