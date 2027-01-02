# OpenSubsonic extension `dulcetDj`, version 1

Dulcet Server advertises `{"name":"dulcetDj","versions":[1]}`. The app gives the order. A worker outside
the server makes a FLAC for each change it can make. The server keeps that file and serves it in place of
the incoming song. Transport, authentication, GET or form POST, JSON/XML/JSONP and error envelopes follow
[Discover](dulcet-discover-extension.md).

| Method | Parameters | Response child |
|---|---|---|
| `getDulcetDjChanges` | repeated `song`, optional `keep`, `show`, `from`, `gain`, `mix` | `dulcetDj` with `worker` and `change[]` |
| `stream` | `id` of the incoming song, `mix` of the ready change, usual stream parameters | audio |

Give up to twelve song ids in order, the one playing first. `keep` and `show` are whole numbers from 0 to
100, by default 60 and 50. `from` is the earliest point in the first song at which the change may start,
in whole milliseconds from zero. `gain` is how loudly the app plays that song, in dB from −60 to 20.
`mix` is the change the first song came in with, while it still plays from that file. The next file can then
begin on exactly the sample the app leaves it at.

Ask again every few seconds for the latest answer. A different order or setting replaces the row for this
account, client name (`c`) and first song, so two devices of one account keep their own rows. The server
remembers up to 200 rows, each for three minutes after the last request. Without songs the call just checks
for a worker and returns an empty `change` list.
`worker` is true when a worker for this account has asked for work in the last 90 seconds.

Each pair of neighbours has one entry, in order, with song ids `from` and `to` and a `state`.

* `none` means play the songs as usual. This always holds for consecutive track numbers on the same
  album and disc, a song repeated, a streaming service song, a song outside the listener's access or
  a worker away.
* `making` means ask again. This includes a change whose file has yet to arrive.
* `ready` carries the worker's `id`, `exitAt`, `offset`, `showsAt`, `duration`, `gain` and `way`. Times are
  whole milliseconds and `offset` can be negative. Gain is in dB and `way` names the kind of change.

For a ready change use `stream?id=<to>&mix=<id>` with the usual authentication. The source is
`audio/flac`. HEAD, ranges, `format=raw` and conversion to MP3 work as for songs. A missing file, a
different incoming song or loss of access to either song gives HTTP 404 with Subsonic error 70.

## Worker

Use a Dulcet API bearer token with `dj:make`. An administrator's worker can serve all accounts and
sees paths relative to the music folder. Other workers serve only their own account and get null paths.
The [OpenAPI document](../dulcet-api/openapi.yaml) gives the fields. Under `/dulcet/v1` the worker calls

1. `POST /dj/rows/claim` with `{"wait":0}`. Wait up to 30 seconds for the newest unclaimed row. A
   204 means none came. A 200 gives the row id, songs in order and all five settings. Unavailable songs
   keep their place with only their id filled in. A claim unanswered for 60 seconds is offered again.
2. `POST /dj/rows/{row}` with `{"changes":[...]}`. Send the whole answer each time. Stop when `wanted`
   is false, including after a restart. `missing` lists the ready file ids still needed.
3. `PUT /dj/files/{id}?from=<song>&to=<song>` with the FLAC body, up to 400 MiB. The id must match
   `[a-z0-9]{12,64}` and always name the same file and pair. A new file gets 201 and a repeat gets 200.
   Files may also arrive before the answer.

The server keeps files and their song ids in `cache/dj` under the data folder across restarts. Set
`DULCET_DJ_CACHE_GB` or `--dj-cache-gb` for the size in GiB (default 8). Each new file makes room by
evicting the least recently used first. Files added or played in the last six hours stay even over budget.
