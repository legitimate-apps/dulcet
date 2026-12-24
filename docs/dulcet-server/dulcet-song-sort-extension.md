# List every song in another order

Check for `dulcetSongSort` version 1 in `getOpenSubsonicExtensions`. Then add `dulcetSort` to the
`search3` request that lists every song:
`/rest/search3?query=&artistCount=0&albumCount=0&songCount=100&songOffset=0&dulcetSort=artist&f=json`.

| `dulcetSort` | Order |
|---|---|
| `title`, `titleDescending` | title, as without the parameter |
| `time`, `timeDescending` | length in whole seconds |
| `artist`, `artistDescending` | the song's first artist |
| `album`, `albumDescending` | the album's sort name; its songs stay in disc and track order both ways |
| `genre`, `genreDescending` | genre; songs without one are last both ways |
| `mostPlayed`, `leastPlayed` | this account's number of plays |
| `lastPlayed`, `lastPlayedAscending` | when this account last played the song; `lastPlayed` starts with the newest, `lastPlayedAscending` with the songs never played |

Equal songs follow by title, then by ID. Names sort the way titles do: letters of any script first,
without regard to case or accents, then digits and signs. Artists and albums sort without a leading
article.

`songCount`, `songOffset`, `X-Total-Count` and the songs themselves are the same as without the
parameter. An unknown value fails with error 0. So does `dulcetSort` with words in `query`, or without
`artistCount=0` and `albumCount=0`. `search2` takes it too.

## How long an order holds

The server works an order out once and cuts every page from it, so the pages of one order fit together.
A finished scan, or a change of the folders an account may see, takes effect on the next page, whichever
page that is. The orders by plays and last played are made anew for the page at offset 0, at most every
two seconds; later pages come from the same order. Any order is dropped ten minutes after it was made.

At most 64 orders are kept, at four bytes a song each.
