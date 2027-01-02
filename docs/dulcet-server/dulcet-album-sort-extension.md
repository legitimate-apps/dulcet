# List every album in another order

Check for `dulcetAlbumSort` version 1 in `getOpenSubsonicExtensions`. Then add `dulcetSort` to
`getAlbumList2` with `type=alphabeticalByName`.
`/rest/getAlbumList2?type=alphabeticalByName&dulcetSort=lastPlayed&size=100&offset=0&f=json`

| `dulcetSort` | Order |
|---|---|
| `title`, `titleDescending` | album sort name, A to Z or Z to A |
| `artist`, `artistDescending` | album artist, A to Z or Z to A |
| `recentlyAdded`, `recentlyAddedAscending` | when the album came into the library (`created`), newest or oldest first |
| `releaseDate`, `releaseDateAscending` | the year the album first came out, and within a year the day, newest or oldest first |
| `mostPlayed`, `leastPlayed` | this account's number of plays, most or fewest first |
| `lastPlayed`, `lastPlayedAscending` | when this account last played the album, newest or oldest first |

The album's `year` gives its original release year here. The day comes from its songs' dates, as long as
they are of that year, since the `releaseDate` child can describe a later edition. Albums without a day
are last in their year. Albums without a date come last both ways. Plays and last play are the same as for
`type=frequent` and `type=recent`. Albums never played are included, last for `mostPlayed` and
`lastPlayed`, first for `leastPlayed` and `lastPlayedAscending`. Ties go by title, then ID.

Each request orders every album the account may see before taking `size` albums at `offset`.
`X-Total-Count` gives the full count. A change to the library or play history can change the next
page. An unknown order or `dulcetSort` with another type fails with error 0.

## Artists and playlists

On each artist, `getArtists` gives `dulcetNewest`, when the newest visible album crediting them as
an album artist was added, `dulcetPlayed`, when this account last played them, and `dulcetPlays`,
the account's number of plays. A guest credit on a song does not make the album theirs.
For accounts limited to some folders, only plays of songs in those folders count.

On each playlist, `getPlaylists` gives `dulcetPlayed` from the same listening history as the
`recentPlaylists` shelf on Home. Opening a playlist does not count as playing it. `created` and
`changed` still give the dates the playlist was made and last changed.

These dates are ISO instants. Missing dates and zero play counts are left out.
