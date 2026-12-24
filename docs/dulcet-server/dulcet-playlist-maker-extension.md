# OpenSubsonic extension `dulcetPlaylistMaker`, version 1

Dulcet Server advertises `{"name":"dulcetPlaylistMaker","versions":[1]}`. It is the listener's side of
[playlists made on request](../dulcet-api/README.md#optional-playlist-maker-version-1): the same requests, states,
limits and answers as over Dulcet API, for a client that uses `/rest`. What a field means is said there. The
worker's side, its token and the tools of a job are Dulcet API's alone. Transport, auth, GET/form POST,
JSON/XML/JSONP and error envelopes follow [Discover](dulcet-discover-extension.md).

| Method | Parameters | Response child |
|---|---|---|
| `getDulcetPlaylistMaker` | none | `dulcetPlaylistMaker` with `makers[]`, `about`, `never[]`, `timeZone`, `listening[]` |
| `setDulcetPlaylistMaker` | any of `about`, repeated `never`, `timeZone` | the same |
| `getDulcetPlaylistRecipes` | none | `dulcetPlaylistRecipes` with `recipe[]` |
| `getDulcetPlaylistRecipe` | `id` | `dulcetPlaylistRecipe` |
| `getDulcetPlaylistIngredients` | `id`, a request, or both | `dulcetPlaylistIngredients` with `item[]` |
| `saveDulcetPlaylistRecipe` | optional `id`, a request | `dulcetPlaylistRecipe` |
| `makeDulcetPlaylist` | `id`, a request, or both | `dulcetPlaylistRecipe` |
| `askDulcetPlaylistQuestions` | `id` or a request | `dulcetPlaylistRecipe` |
| `cancelDulcetPlaylist`, `undoDulcetPlaylist` | `id` | `dulcetPlaylistRecipe` |
| `removeDulcetPlaylistRecipe` | `id` | none |

**A request** is `title`, `request`, up to twelve `seed`s and `maker`, each optional except that a new one has
`request`. A seed is `artist:`, `album:`, `track:` or `playlist:` and an id. Of a stored request, what a call
leaves out stays as it was. `never` and `seed` given once and empty mean none. Without `id`, a method that
takes a request stores a new one, except `getDulcetPlaylistIngredients`, which stores nothing: what goes to a
model can be read while the words are still being typed. `makeDulcetPlaylist` also takes a new request under an
`id` its client made, a UUID: asked for again with the same one, because the answer was lost on the way, it is
still one playlist.

A request has `covers[]`, up to eight ids for `getCoverArt`: of the albums on its playlist; while that is being made,
of the songs the maker looked at last, the latest first; and before that, of what the request starts from.

An artist with enough songs has an outline of their own at the id `artist:` and the artist's id; for others the
answer is `70`. Offer playlists only while `makers` is not empty; the first of them is the one to suggest. Read a request again every two seconds while a
person watches it being made; `progress` says what the maker is doing. The finished playlist is `playlistId` and
is in `getPlaylists` like any other.

Fields without a value are left out. A missing `id` is `10`, a request that isn't theirs `70`, and one that
can't be changed now, or has nothing to undo, `0` with the reason `conflict`. Once the account's playlists for
the day are used up, asking for another is `0` with the reason `rate-limited`.
