# OpenSubsonic extension `dulcetPlaylistFolders`, version 1

Dulcet Server advertises `{"name":"dulcetPlaylistFolders","versions":[1]}`. A person sorts the playlists of their My
Library into folders, and folders into folders. The folders are theirs alone: nobody else sees them, an administrator
neither, and a playlist that several people have is in a folder of its own for each of them. What everybody finds in the
Server Library has none. Transport, auth and error envelopes follow [My Library](dulcet-library-extension.md).

`getPlaylists` says all there is. Beside the playlists stands `dulcetFolders[]`, sorted by name:

```json
"playlists": {
  "playlist": [{ "id": "p1", "name": "Long runs", "dulcetInLibrary": true, "dulcetFolder": "f2" }],
  "dulcetFolders": [{ "id": "f1", "name": "Sport" }, { "id": "f2", "name": "Running", "parent": "f1" }]
}
```

`getPlaylist` has `dulcetFolder` as well. A playlist without it, and a folder without `parent`, is at the top. The
`playlistSet` of [`getDulcetLibrary`](dulcet-library-extension.md) changes with every change of a folder.

| Method | Parameters | Response child |
|---|---|---|
| `createDulcetPlaylistFolder` | `id`, `name`, optional `parent` | `dulcetPlaylistFolder` with `id`, `name`, `parent` |
| `updateDulcetPlaylistFolder` | `id`, any of `name`, `parent` | the same |
| `deleteDulcetPlaylistFolder` | `id` | none |
| `moveDulcetPlaylists` | repeated `playlistId`, `folder` | none |

An empty `parent` or `folder` is the top; one that is left out in `updateDulcetPlaylistFolder` stays as it was.

**Without a connection.** The client chooses the id of a folder it makes, a UUID, so it can make one and fill it at once
and send both later. Every call may be sent again when its answer was lost: a folder that is there already is left as it
is, one that is gone is deleted, and a playlist is where it was put. A new folder whose `parent` was deleted meanwhile is
made at the top.

**Deleting** a folder deletes no playlist. What was in it, folders too, moves up to where it was.

**Leaving** a playlist, or no longer keeping one, takes it out of its folder. One that comes back later, shared again for
example, stands at the top like any other the person has yet to see.

**Errors.** A folder or parent that isn't there is `70`. A folder can't be moved into itself or into one below it: `0`
with the reason `conflict`. Two devices can each make a move without a connection that is fine by itself, and the second
one to arrive gets that answer; it reads `getPlaylists` again and tells the person. The reason is `conflict` for a
folder beyond the thousandth too. `moveDulcetPlaylists` passes over playlists that are not in the caller's library.
