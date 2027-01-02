# OpenSubsonic extension `dulcetDj`, versions 1 and 2

Dulcet Server advertises `{"name":"dulcetDj","versions":[1,2]}`. Version 1 mixes neighbouring songs in
the order the app gives: a worker outside the server makes a FLAC for each change it can make, and the
server keeps that file and serves it in place of the incoming song. Version 2 lets the app ask that
worker to order a queue or pick songs that go well next. Transport, authentication, GET or form POST,
JSON/XML/JSONP and error envelopes follow [Discover](dulcet-discover-extension.md).

| Method | Parameters | Response child |
|---|---|---|
| `getDulcetDjChanges` | repeated `song`, optional `keep`, `show`, `from`, `gain`, `mix` | `dulcetDj` with `worker` and `change[]` |
| `stream` | `id` of the incoming song, `mix` of the ready change, usual stream parameters | audio |
| `getDulcetDjOrder` (v2) | repeated `song` (3 to 2000) | `dulcetDjOrder` with `worker`, `state` and `song[]` |
| `getDulcetDjNext` (v2) | `id`, optional `count` (1 to 20, default 6), repeated `not` (up to 2000) | `dulcetDjNext` with `worker`, `state` and `song[]` |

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

## Version 2: queue order and what goes next

`getDulcetDjOrder` takes 3 to 2000 `song` ids, the playing song first. `dulcetDjOrder` carries `worker`,
`state` (`ready` or `none`) and `song` entries with `id`. With `ready`, every asked place appears once
(the same id may stand several times), the first one first, then visible ids in the worker's order. Ids
the worker left out, extra repeated places and songs the listener may not see keep their asked order at
the end; made-up ids are dropped. With `none`, `song` is empty.

`getDulcetDjNext` takes `id` (the song before), optional `count` from 1 to 20 (default 6) and up to 2000
`not` ids to leave out. `dulcetDjNext` carries `worker`, `state` and full `song` entries as in
`getSimilarSongs2`, in the worker's order, limited to what the listener may see, without `id` or `not`,
at most `count`.

Both wait up to 4 seconds for the worker, then answer `none`. Without a worker for this account, with
fewer than 3 visible songs for `order`, or when the song of `next` is not visible, they answer `none` at
once. Streaming service songs count as not visible. Access is checked again before answering. At most 50
questions wait at once; the oldest gives way with `none`. Nothing is stored on disk or in the database.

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
4. `POST /dj/questions/claim` with `{"wait":0}`. Wait up to 30 seconds for the newest open question. A
   204 means none came. A 200 gives `question`, `kind` (`order` or `next`), visible `songs` (each once;
   one song for `next`), and for `next` also `count` and `not`. Each question is offered once. Claiming
   questions marks the worker present just like claiming rows.
5. `POST /dj/questions/{question}` with `{"songs":[...]}` (up to 2000 ids). An empty list answers `none`.
   `wanted` is true while the listener is still waiting, else false.

The server keeps files and their song ids in `cache/dj` under the data folder across restarts. Set
`DULCET_DJ_CACHE_GB` or `--dj-cache-gb` for the size in GiB (default 8). Each new file makes room by
evicting the least recently used first. Files added or played in the last six hours stay even over budget.
