# Dulcet Server

Dulcet's own music server serves OpenSubsonic and Dulcet API v1. The design is in spec §§29–30.
The authenticated HTTPS connection directory is described in [`connections.md`](connections.md).
The My Library extension is described in [`dulcet-library-extension.md`](dulcet-library-extension.md).
[Search by lyric](dulcet-lyrics-search-extension.md) describes the local index and its REST response.
[List every song in another order](dulcet-song-sort-extension.md) describes sorting all songs on the server.
[Playlist folders](dulcet-playlist-folders-extension.md) describes how a person sorts their playlists.
[Smart playlists](dulcet-smart-playlists-extension.md) describes playlists that keep themselves to rules.

## Run it

```sh
./gradlew :server:installDist
server/build/install/dulcet-server/bin/dulcet-server user add admin --admin --music=DIR --data=DIR
server/build/install/dulcet-server/bin/dulcet-server serve --music=DIR --data=DIR    # port 4533
```

### Docker

```sh
./gradlew :server:installDist
docker build -f server/Dockerfile -t dulcet-server server/build/install/dulcet-server
docker run --name dulcet -p 4533:4533 -v /path/to/music:/music:ro -v dulcet-data:/data \
  -e DULCET_ADMIN_USER=admin -e DULCET_ADMIN_PASSWORD=change-me dulcet-server
```

Write your own password in place of `change-me`: the server doesn't start with the example's.

Add a person while the server is running. It asks for their password:

```sh
docker exec -it dulcet dulcet-server user add anna
```

What changes daily on Home, New and Radio changes at midnight of the container's clock, which is UTC. Add `-e TZ=Europe/Berlin`, with your own zone, for midnight at home.

### Upgrading

A private playlist is private from administrators too since database schema 16 (December 2026). If you go back to
a version from before that, administrators see other people's private playlists again while it runs.

From this version on the server doesn't start while `DULCET_ADMIN_PASSWORD` is `change me` or `change-me`, as in our
examples. If yours is, write another in that line and start it again. The setting only makes the first account, so if
that account has the example's password, change it too: `dulcet-server user add NAME NEWPASSWORD` sets a new one.

### Settings

Each setting can be given as `--name=value` or in the environment as `DULCET_NAME`.

| Setting | Default | Meaning |
|---|---|---|
| `music` | `./music` | Library root. The server only reads it. |
| `atmos-folder` | unset | Optional read-only folder for Dolby Atmos mixes (`DULCET_ATMOS_FOLDER`). Keep it separate from `music`. Tag each mix with the song’s artist, title and album, then rescan. Compatible clients can request the mix on the existing song. |
| `data` | `./data` | Database, key, artwork and transcode caches. |
| `port`, `bind` | `4533`, `0.0.0.0` | Listening address. |
| `ffmpeg`, `ffprobe` | on `PATH` | Tools for reading tags, artwork and transcoding. |
| `lrclib` | `on` | `off` turns off LRCLIB lookups for tracks that have no lyrics of their own. |
| `lrclib-url` | `https://lrclib.net` | LRCLIB endpoint. |
| `rescan-interval` | `0` (off), `300` in the Docker image | Seconds between quiet checks for new and changed music. |
| `scan-on-start` | `true` | Scan once at start. |
| `covers-ahead` | `on` | Read covers before a page asks for them; `off` turns it off. |
| `flacs-ahead` | `on` | Make songs in formats the apps can't play (WavPack, AIFF, Monkey's Audio and others) into FLAC before somebody plays them, newest first, one at a time while nothing else needs the computer, up to a third of the 16 GB kept for converted songs; `off` turns it off. |
| `light-ahead` | `on` | While idle, prepare the first minute for weak connections. The server starts with each listener's 100 most recently played songs, then playlists and favorites, then the newest additions to their libraries. It prepares a start at 96 kbit/s first and adds 128, 192 and 256 only below the song's own rate. Unused starts take up to a third of the conversion cache and go first when space runs short. Below 2 GB free, work pauses. Use `--light-ahead=off` to turn it off. |
| `playlists-per-day` | `30` | How many playlists one account may have a model make in a day; `0` allows none. |
| `public-url` | request origin | Legacy single-route server origin for metadata behind a proxy; configured routes take precedence. |
| `routes` | empty | JSON array of exact client-facing HTTPS bases and publication policy; see [connections](connections.md). |
| `legacy-ownership-anchors` | empty | JSON array attesting exact historical ownership URLs for preserving HTTPS upgrades; never routable alternatives. |
| `trusted-proxies` | empty | Comma-separated literal proxy IP addresses or IPv4/IPv6 CIDRs allowed to assert client addresses. See reverse proxy setup below. |
| `webhook-allow-private-targets` | `false` | Allow private and loopback HTTPS webhook targets; link-local and metadata addresses remain refused. |
| `webhook-allow-other-ports` | `false` | Allow HTTPS webhook target ports other than 443. |
| `test-mode` | `false` | Enable the Testing profile on a disposable data directory. Data previously served without test mode refuse this setting. |

### Connections: artist images from tools you already run

Dulcet Server can take artist photos from media tools a self-hoster often runs beside it. Each
connection is optional and off until its URL and API key are both set. Connections are configured by
the server's administrator and serve every user, because their answers are shared and cached.

| Setting | Default | Meaning |
|---|---|---|
| `integration-lidarr-url`, `integration-lidarr-api-key` | absent | A Lidarr instance (v1 API), including any URL base, e.g. `http://lidarr.lan:8686`. |
| `integration-jellyfin-url`, `integration-jellyfin-api-key` | absent | A Jellyfin server. |
| `integration-emby-url`, `integration-emby-api-key` | absent | An Emby server (the same API shape as Jellyfin). |
| `integration-artist-images` | `lidarr,jellyfin,emby,lidarr-feed,deezer` | The artist-image sources in the order they are asked; `deezer` needs no connection, only `discover` and a ListenBrainz token (see below); `off` asks none. A configured connection left out of the list is not asked for images. Naming a source that isn't available stops the server at startup. |
| `integration-lidarr-image-hosts` | `images.lidarr.audio` | Comma-separated exact host names from which a poster that Lidarr's lookup names may be fetched directly. |

### Songs from streaming services

Radio can mix in songs the server doesn't have. A [Music Assistant](https://www.music-assistant.io) beside the
server plays them from streaming services; Dulcet Server signs on to it as eight UPnP players and passes each song on
while it plays. A song is held in memory only, belongs to the person it was found for and can't be downloaded. Off
until its address is set.

Each person connects their own services in the app, and puts the one to ask first on top. Dulcet Server makes a user
for them at Music Assistant, so nobody plays from somebody else's account. Apple Music has been tried, and SoundCloud
with a free account: its songs come whole. Spotify (needs Premium), TIDAL, Deezer and Qobuz can be connected too, but
nobody here has tried them yet: please say how it went. YouTube Music needs a token generator beside Music Assistant; connect it there as its administrator.

| Setting | Default | Meaning |
|---|---|---|
| `integration-music-assistant-url` | absent | Where Music Assistant runs. A new one is set up by Dulcet Server itself: start both together, and nobody has to open it. |
| `integration-music-assistant-api-key` | absent | An administrator's token, for a Music Assistant that is already in use. |
| `integration-music-assistant-player-url` | found out by itself | Only where the two reach each other through something that translates addresses: this server's own address as Music Assistant reaches it, best a fixed IP address: `http://192.0.2.10:4533`. |
| `integration-music-assistant-users` | nobody | Names of accounts, separated by commas, that may also use what was connected in Music Assistant itself and belongs to nobody there. With one name, what was played lately on such a service also counts for that person's stations, whoever played it. |
| `integration-music-assistant-youtube-helper-url` | absent | YouTube Music needs a helper beside Music Assistant. Its address as Music Assistant reaches it, for the container below `http://youtube-helper:4416`. People are offered YouTube Music once this is set. |

```sh
docker network create dulcet
docker run -d --name music-assistant --network dulcet -v music-assistant:/data ghcr.io/music-assistant/server:2.11.1
docker run -d --name dulcet --network dulcet -p 4533:4533 -v /path/to/music:/music:ro -v dulcet-data:/data \
  -e DULCET_INTEGRATION_MUSIC_ASSISTANT_URL=http://music-assistant:8095 dulcet-server
```

When connecting on a television, scan the code with a phone. A visible public HTTPS route lets the
phone open the page away from home. Otherwise the server uses `public-url` or the address the television
used. For a home address, put the phone on the same Wi-Fi. Leave the page open when following a link
to get a key, then return and paste it there. For Deezer, SoundCloud and YouTube Music, open Dulcet
on the phone and use the same account as on the television.

Two services need more than that:

- **Spotify** is connected by choosing "Music Assistant Pairing" in the Spotify app, which finds it only in its own network. Run
  Music Assistant with `--network host` instead, give Dulcet Server `--add-host host.docker.internal:host-gateway` and the
  address `http://host.docker.internal:8095`. Each person makes a key of their own on Spotify's page on the way.
- **YouTube Music**: `docker run -d --name youtube-helper --network dulcet brainicism/bgutil-ytdlp-pot-provider`, and its address
  in the setting above.

Dulcet Server turns off Music Assistant's copying of a connected account's library right after it is connected. A
deleted account's services are removed from Music Assistant. If another Music Assistant answers at the
address, say because its data folder is empty, people connect their services there; what they had at the one before is
used again when that one is back.

Music Assistant calls the players at an address with a secret in it. Calls from outside the home network or through
a proxy get a 404, and a song is fetched only from where Music Assistant itself says it serves them. Which artists
are alike is asked of Deezer's public catalogue: the names of artists somebody plays go there, but not who plays them.

### Requests: albums the server doesn't have

A person can ask for an album that isn't on the server. Where that goes is off until an administrator
chooses, in the app or at start: to a program of your own ([wish jobs](../dulcet-api/README.md#optional-wish-jobs-version-1)),
or to Lidarr, which the server can talk to itself.

| Setting | Default | Meaning |
|---|---|---|
| `wish-delivery` | absent | `off`, `worker` or `lidarr`. Absent leaves the choice to an administrator in the app; set, the app only shows it. |
| `wish-approval` | `off` | `on`: an administrator sees every request first. Read together with `wish-delivery`. |
| `deezer-url`, `deezer-images-url` | `https://api.deezer.com`, `https://cdn-images.dzcdn.net` | Where the list of albums the server doesn't have, and its covers, come from. |
| `charts-url`, `charts-country` | `https://rss.marketingtools.apple.com`, `us` | Where the charts in New come from, and which country's they are. |
| `wish-lidarr-root-folder`, `wish-lidarr-quality-profile`, `wish-lidarr-metadata-profile` | absent | Where Lidarr puts a new artist: a folder path and two profile numbers. |

Lidarr's address and key are `integration-lidarr-url` and `integration-lidarr-api-key`, or entered in the app.

**What leaves the server.** Once requests go somewhere, a search in the app also looks for albums the server
doesn't have. The server then sends **the words that were searched for** to Deezer's open catalogue
(`api.deezer.com`), and to MusicBrainz when Deezer doesn't answer. Covers in that list are fetched by the
server from Deezer (`cdn-images.dzcdn.net`), never by the app. The page of such an
album or its artist is asked for there too. Once someone asks for an album, the server looks it up at MusicBrainz
by its barcode, or its title and artist; a song by its ISRC, there and at Deezer. Lidarr gets the album's MusicBrainz id.
When someone opens an album whose track numbers skip some, the server asks Deezer for **that album's title and artist**
to find the complete one, and keeps the answer until the album's songs change. It asks Deezer the same about an
album somebody opens in New when MusicBrainz takes longer than a second to name the songs. Top Songs Today and
Top Albums Today in New are Apple Music's public charts: the server fetches two lists by **the country in
`charts-country`** from `rss.marketingtools.apple.com` every six hours, and asks Deezer for each entry by title and
artist. Popular Playlists and their songs are Deezer's own. For the pictures of the artists under Artists You Might Like, the server asks MusicBrainz for each artist's page at Deezer, and Deezer for the artist by name. Nothing
else goes with any of it: no account, no device, nothing else of the library. The server doesn't log the words.
It keeps the answers for a while so the same search isn't asked twice. With `wish-delivery=off` the words go to
MusicBrainz only; with `discover=off` they go nowhere.

**New songs in Radio.** With streaming services set up on the server, a station also looks for songs the library doesn't
have. The server asks Deezer (`api.deezer.com`) for **the names of artists like the ones somebody plays**, for the artists
near them and their best-known songs, also before that person has connected a service: the app shows them what one would
bring. Nothing says whose artists they are. A song somebody wants to play that the library lacks is looked
for there too, by its artist and title, and at the services that person connected.

**Which songs an artist is known for.** With a ListenBrainz token set up (`listenbrainz-token`) and `discover` on, the
server sends the names of the artists in the library to Deezer (`api.deezer.com`), each about once a month, to lead with
the songs most people know, on an artist's page and in Top Songs on Home. Where no other source has a photo of an artist, it takes the one Deezer has. Nothing about any account goes with it, and no words anybody typed.

An artist's image is chosen in this order: `artist.jpg`, `artist.jpeg` or `artist.png` in the
artist's folder (the parent of its album folders), in any letter case, which needs no setting (at
the library root itself only `artist.jpg` and `artist.png`, as before); then the configured sources in
the order above; then, on library pages, the artist's first album cover. Other names (`folder`,
`poster`, `thumb`) are not used: in a multi-disc layout (`Artist/Album/CD1/`) the folder above the
tracks is the album, and those are its pictures. Discover artists that no source can picture keep the
client's monogram. Lidarr, Jellyfin and Emby are matched by MusicBrainz artist id only, never by name. Deezer has no
such ids: there an artist of the same name counts only if songs held here are among theirs, and where
one song is all there is to go by, it must also be as long as the copy held. So library artists without a
MusicBrainz id can have a photo too. A library
artist has an id only when the file's MusicBrainz artist tag gives one id per credited artist, in
credit order, so a featured or collaborating artist never takes another artist's id or photo.

What each source receives:

- **Lidarr** (`lidarr`): the MusicBrainz id of an artist being shown (`/api/v1/artist?mbId=`), then
  the poster Lidarr already stores (`/api/v1/mediacover/artist/{id}/poster.jpg`).
- **Lidarr's lookup** (`lidarr-feed`, Discover artists only): `/api/v1/artist/lookup` with that id,
  which Lidarr answers from its own metadata service. The poster is fetched through Lidarr's image
  proxy first; only when that fails is the poster's own URL fetched, over HTTPS, from an allowed image
  host and a public address, carrying no key. Library pages never ask the lookup.
- **Jellyfin / Emby**: one request an hour for the album-artist list with provider ids
  (`/Artists/AlbumArtists`), then `/Items/{id}/Images/Primary` for an artist being shown.
- **Deezer** (`deezer`, library artists only): the artist's name, asked in the background for the songs
  they are known for, then the picture itself from Deezer's image host. Showing an artist never sends the name.

API keys travel only in a request header (`X-Api-Key` for Lidarr, `X-Emby-Token` for Jellyfin and
Emby), only to the configured origin, and never appear in a URL, log line, error or diagnostic. An
`http://` URL sends the key unencrypted across the network; use it only where that network is trusted.
Redirects from a connection are not followed. Images must pass the same signature, structure and
5 MiB checks as Discover covers. They are cached for 30 days, a missing image for a day, Lidarr's
library answers for an hour and lookups for a day. A connection that times out or refuses the key
is skipped for a minute. Catalog pages never wait on a connection: they show the last known photo, or
the album cover while a background fetch runs, and the artist is then marked changed so Dulcet API
clients re-read it. While connections are configured, `getCoverArt` lets Subsonic clients keep an
artist's stand-in for five minutes and a connection's photo for a day, rather than indefinitely.

### Commands

```
dulcet-server serve | scan
dulcet-server user add <name> [--admin] | user list | user token <name> [--scopes=...] | user library <name> [everything|added]
dulcet-server import navidrome --url=URL --user=NAME --into=LOCAL_USER [--dry-run]
```

The `user` commands work while the server runs. `user add` asks for the password, or reads it from
`DULCET_USER_PASSWORD`. A password after the name works too, but it stays in the shell's history. For
somebody who already has an account, `user add` sets a new password and signs out all their devices.

`scan` and `import` need the server stopped, and say so if it isn't. A running server looks for new music
by itself every `rescan-interval` seconds, or at once after `POST /dulcet/v1/admin/scans` or
`/rest/startScan`. Run both commands as the user the server runs as, because the files they make belong to
whoever ran them. Stop servers from before December 2026 yourself first: `scan` and `import` can't tell
that those are running.

The importer reads the remote server with an ordinary OpenSubsonic login (`DULCET_IMPORT_PASSWORD`,
or `--password=PW`). It copies that user's stars, ratings, play counts and playlists into the chosen
local user. Use `--dry-run` first: it prints how many songs matched by path, by MusicBrainz id and
by tags, and changes nothing.

Put the listener behind a TLS reverse proxy before exposing it to a network: OpenSubsonic sends
credentials in query parameters. Disable access logs containing query strings at the proxy too.
Failed authentication is limited to ten attempts per client IP per minute. Forwarded headers are
ignored unless the socket peer matches an explicitly configured trusted proxy.

The data folder must support POSIX owner-only file permissions for creating `secret.key`.

### Behind a reverse proxy or tunnel

Set `public-url` to the external origin and `trusted-proxies` to the proxy addresses **as seen by
Dulcet's socket listener**. For example, replacing the documentation address with your proxy:

```sh
export DULCET_PUBLIC_URL=https://music.example
export DULCET_TRUSTED_PROXIES=192.0.2.10/32,2001:db8:42::10/128
dulcet-server serve --music=DIR --data=DIR
```

The equivalent argument is `--trusted-proxies=192.0.2.10,2001:db8:42::10`. The empty default trusts
no forwarded headers and retains socket-peer limits. Hostnames, invalid addresses and invalid
CIDRs are refused at startup. With Cloudflare Tunnel, the socket peer is normally the connector
or a local network intermediary, rather than a Cloudflare edge address; check the actual peer.

For a trusted peer, the shared client-address policy used by OpenSubsonic failed-login limits,
Dulcet API IP limits and OAuth IP limits selects:

1. `CF-Connecting-IP`, if present.
2. Otherwise `X-Real-IP`, if present.
3. Otherwise the right-most untrusted address in `X-Forwarded-For`, walking past trusted proxy hops
   from right to left. Claims farther left cannot override that boundary.

Values must be literal IPs, without ports, brackets or IPv6 zone identifiers. Equivalent IPv6 and
IPv4-mapped forms share limiter keys. A malformed or repeated selected header, malformed chain,
more than 64 hops, a header over 8 KiB, or a chain containing only trusted hops falls back to the
socket peer. A malformed higher-priority header never enables a lower-priority fallback. Headers
from an untrusted socket peer are always ignored.

Only trust proxies you control, using the narrowest address list. They must overwrite or remove
client-supplied higher-priority headers: a plain reverse proxy that only appends `X-Forwarded-For`
must also strip incoming `CF-Connecting-IP` and overwrite or strip `X-Real-IP`. Cloudflare supplies
`CF-Connecting-IP` for its visitor; do not allow another route to the trusted proxy to supply an
unchecked value. Keep per-client edge limits too. Trusting all addresses would let direct clients
choose their own limiter keys. This setting does not change authentication or trust forwarded
host/scheme headers; `public-url` remains the canonical external origin.

## Dulcet API v1

The server serves `/dulcet/v1` alongside `/rest`, using the same catalog database and ids.
Discovery is at `/.well-known/dulcet`; the [API contract](../dulcet-api/README.md) defines the
resources, scopes and wire formats. Catalog and user-state reads and writes, the change feed,
shared queues and devices, SSE events, signed webhooks and the MCP endpoint are available.
MCP uses `/dulcet/v1/mcp` and the same scopes as the HTTP API.

Clients authenticate through OAuth with PKCE, the device flow, or personal tokens. Dulcet API
credentials go only in the `Authorization: Bearer` header. Signed media and artwork paths carry
short-lived grants so a player can request bytes directly, including ranges.

To mint a personal token for an existing user:

```sh
server/build/install/dulcet-server/bin/dulcet-server user token USER \
  --data=DIR --scopes=catalog:read,media:read,user:read
```

The command prints the secret once. Choose only the scopes the client needs; write and removal
scopes are separate. Back up the entire data folder, including its keys and API timeline files.

The [conformance instructions](../dulcet-api/CONFORMANCE.md) describe the profiles. Testing hooks
require `--test-mode=true` at startup and an admin token; they cannot enable test mode remotely.
Their overrides live in memory and reset on restart. Normal deployments leave test mode disabled.

## Bundled FFmpeg

Dulcet Server is Apache-2.0. The Docker image also distributes Alpine's FFmpeg executables as
separate programs. Alpine 3.20 lists that package as GPL-2.0-or-later AND LGPL-2.1-or-later; those
licenses apply to FFmpeg and its libraries, independently of Dulcet's license.
See the [Alpine package and exact build revision](https://pkgs.alpinelinux.org/package/v3.20/community/aarch64/ffmpeg),
the [Alpine build recipe and patches](https://gitlab.alpinelinux.org/alpine/aports/-/tree/3.20-stable/community/ffmpeg),
and [FFmpeg source releases](https://ffmpeg.org/releases/) for the corresponding sources.
A published image should retain its installed package versions and make the matching source,
patches and license notices available with that image.

## Conformance against the client's suites

Dulcet Server runs as a second target for `:core-conformance:jvmTest`. It uses the same corpus and
users as the disposable Navidrome, and the same environment (`docs/CONFORMANCE-ENVIRONMENT.md`)
with `DULCET_CONFORMANCE_BASE_URL` pointed at the server.

**Result (OBSERVED, 2026-10-12):**
- Dulcet Server: 66 of 71 JVM tests passed.
- Navidrome on `main` (CI run 38191212887): 71 of 71 passed.

| Suite | Tests | Dulcet Server failures |
|---|---|---|
| AccountConnect | 32 | 2 |
| LibrarySync | 3 | 0 |
| Lyrics | 2 | 0 |
| PlaybackScrobble | 13 | 0 |
| Playlist | 6 | 0 |
| Rating | 1 | 0 |
| ReaderServer | 8 | 2 |
| Search | 1 | 0 |
| StallDiagnostics | 4 | 1 |
| Star | 1 | 0 |

The five failures and why each stands:

| Test | Why |
|---|---|
| CONF-05 envelope fields | It expects `type: "navidrome"`. Dulcet Server reports `dulcet`, and every other envelope field matches. By design. |
| CONF-02 extension set | It records Navidrome's exact extension set, including `indexBasedQueue` and `playbackReport`. The client uses neither (it never calls `playbackReport`, TRAPS 7). Dulcet Server advertises only what it implements, plus `dulcetLibrary`. By design. |
| CONF-74 purge "always" | It expects a removed track's old id to stop resolving once the file is restored. Dulcet Server persists path identities and content fingerprints, so a restored file gets its old id back, and its stars, plays and playlist entries come back with it. By design. |
| CONF-74 server default | This test needs a second server instance (`DULCET_CONFORMANCE_PURGE_DEFAULT_BASE_URL`), and that was not provided. Environmental. |
| StallDiagnostics local auth failure | It checks that the base URL is on port 4533, the CI port. This run used port 4633. Environmental. |

Fixed during bring-up, each found by a suite:
- `lastScan` moved on quiet periodic checks.
- FLAC bitrate counted metadata.
- Decision bitrates were read as kbps instead of bits per second.
- Transcodes had no exact length or byte ranges.
- `getTranscodeStream` error shapes were wrong.
- songLyrics v2 was missing.
- `X-Total-Count` was missing.
- Playlist `readonly`, the admin view and empty-edit semantics were wrong. The admin view was made to match
  Navidrome then and differs on purpose since 2026-12-23: an admin does not see another user's private playlist
  (not listed, error 70), so CONF-91's record of the admin override is Navidrome's alone. While a playlist is
  public, an admin can change it (spec §29.4).
- Scrobbles of unknown ids were rejected.
- A 2400-entry playlist replace was cut to 999 entries by Ktor's 1000-parameter limit.

## Playlists made on request

A listener can ask for a playlist in their own words and have a language model make it from the music on this
server ([the contract](../dulcet-api/README.md#optional-playlist-maker-version-1)). The model runs outside the
server, in a small program that needs nothing but Python: `server/playlist-maker/playlist_maker.py`. It can run on
any machine that reaches the server, and starts whatever command line agent you give it, on your own account with
that agent's maker. The agent has to read an MCP server over HTTP and take its request from standard input.

1. Mint a token that fetches playlist jobs, each with what its model needs, and opens nothing else:
   `dulcet-server user token USER --data=DIR --scopes=playlist:make`
2. Write `CONFIG.json` as the program's own help describes: the server's address, the token and one command for
   each maker. Listeners choose between the makers by name; the first is the one they get if they don't choose.
3. Start `python3 playlist_maker.py CONFIG.json` and keep it running the way you keep other services running.

The apps offer playlists once a maker has been seen, and say so when it is away. What a model is told with a request
can be read in the app first: the artists on the server, what the listener plays and what they wrote about themselves.
Two things are told without that. The ideas it suggests once a day are made from the same, with the names of the
listener's playlists and of the ideas they passed on. And while it makes a playlist it looks up songs, and reads when
and how often the listener played them, their ratings and favorites, and the lyrics. Choose an agent you would tell
all that.

Titles, names and lyrics come from files and from other people, so a model may read words in them that are meant to
steer it. Give the agent the tools of the job and nothing else: no shell, no files, no web. The example in the
program's help does that for Claude Code. An app that uses `/rest` finds the same requests in
[dulcetPlaylistMaker](dulcet-playlist-maker-extension.md).

## DJ mode

[DJ changes](dulcet-dj-extension.md) let a worker with `dj:make` mix neighbouring songs for a `dulcetDj` client.

## Discover and Wishlist

Optional independent version 1 extensions: [dulcetDiscover](dulcet-discover-extension.md) and
[dulcetWishlist](dulcet-wishlist-extension.md). `dulcetRequests` version 1 has no methods: it is there while
requests go to a worker or to Lidarr, and tells an app that asking for an album leads somewhere. The contracts include methods, payloads, paging,
errors, settings and durable offline operation sequences for client implementations.

Server-only verification for these contracts is recorded in
[Discover and Wishlist evidence](../evidence/discover-wishlist-server.md). The seven feature rows
retain planned app cells until the later core and native lanes supply their own evidence.

### Scan identity and upgrade adoption

The scanner compares each audio file's path, size, precise mtime and Unix inode change time, in
addition to the existing sidecar and audio-fingerprint checks. This detects tag and
embedded-picture edits that preserve size and mtime. The file key is left out on purpose: it
contains the device number, which a network mount is given anew each time it is mounted, so after
every restart each file looked changed and a library of 40,000 songs was read in full again
(OBSERVED 2026-12-22). A file replaced by another has its own change time. The versioned
`track_file_identity_v2` table is separate from catalog rows so an older scanner cannot reset the
stronger baseline; an older server started on the same database adopts its own again.
Failed probes retain the previous identity. A file ffprobe cannot read is tried again as soon as
it changes; as it is, after an hour, then after a day, then once a week. The scan log counts the
files left alone this way as `unreadable`. A missing ffprobe, or a file that vanished meanwhile,
is not held against the file, and the next scan tries again.

On upgrade, an existing file that passes the old unchanged checks adopts its current identity
without a tag read or catalog event, and folder, embedded and artist pictures adopt theirs without
one too: a cover added or removed since the last scan is announced with its album, but one replaced
under the same name between that scan and the upgrade is not, until the album next changes. This intentionally cannot discover a same-size,
preserved-mtime edit made before that file's first baseline capture, including one racing that
capture. Reading every tag would be required to recover that information. Subsequent identity
changes are detected normally. Ordinary size/mtime changes and missing fingerprints still
require reads during adoption.

`chmod`, `chown` and hard-link changes can advance ctime without changing audio. Each affected
catalog path is conservatively re-probed once; the new identity then becomes its baseline.
Reads, atime updates and edits to a different sidecar do not change the audio inode's ctime.
A bulk permission/ownership operation can therefore require a library-wide re-read. When Unix ctime is unavailable, track detection falls back to the previous size, millisecond
mtime, sidecar and missing-fingerprint predicate. A metadata-only stamp is retained for artwork
source invalidation, but that untrusted identity never forces a tag probe or hashes audio during
scanning. Same-size, preserved-mtime edits can remain undetected on these providers. Gaining
ctime later adopts the stronger baseline without a library-wide probe. Standalone artwork files
keep their content-digest fallback; on-demand embedded artwork extraction also keeps its existing
cache identity behavior.

#### When the music folder goes away

Songs leave the catalog when their files are deleted, not when a network drive drops out during a
scan. A song the scan did not find is looked for once more, and if it is there the folder is walked
again. After three walks, or when the folder is on another drive than before or cannot be read, the
scan stops, says so in the log and changes nothing. If only part of your music is on a network drive
mounted below the music folder, and it is away for the whole scan, that part looks deleted. A
drive that is the music folder itself has no such gap: an empty music folder changes nothing.

#### Covers are read ahead

After a start and after a scan the server reads the covers it does not know yet, so that the first person
to open an album does not wait for them: every album's cover, then the pictures in all other songs, each
time those of the newest and the most played albums first. It reads one file at a time and stops while a
scan runs or somebody is being answered, so a large library takes hours the first time. It goes on after a
restart. A file it could not read is tried again after an hour.
The pictures are kept in the data folder, each different one once, and answer both the Dulcet API and
`getCoverArt` under `/rest`; that one still makes the size an app asks for the first time. A file that
changed is read anew. Below 2 GB of free space no more are read. `--covers-ahead=off` turns it off.

Songs carry their album's cover (`al-`), so a list opens no music file. Once two songs of an album are found
to hold different pictures, as in a collection of singles, all its songs carry their own (`mf-`).

#### What a scan holds up

Requests that only read have connections of their own, up to eight at a time, and see the last
committed state, so they do not wait for a write. Writes take turns, and so does a request that finds
it has something to store: signing in or renewing a sign-in, a playlist's entries after an OpenSubsonic app changed the list. A scan works out its changes on a
private copy of the catalog tables in memory first and then writes only the rows that differ, so
play counts, favourites and playlist edits wait for that short write alone. When the files one scan
could read the tags of and the ones it no longer finds are together more than 2,000, as in a first
import, it writes them directly: reading goes on, and other writes wait until it is done. Songs from a
separate Atmos folder are always written that way.

A file ffprobe cannot read is asked about twice in one scan. After that it is left out until it
changes or a time has passed: an hour, then a day, then a week. No scan is started for it; the next
one after that time tries it again.

A write that takes 250 ms or longer is logged as `slow database
write` with the part of the server that made it.

Java chooses its garbage collector by the size of the machine. If you set one in `JAVA_OPTS`, use
`-XX:+UseG1GC`. OBSERVED 2026-12-23 with 40,000 songs and a 1 GB heap: under `-XX:+UseSerialGC`
each scan stopped every request once for 1 to 2.5 seconds while memory was cleaned up; under G1 no
request during a scan took longer than 0.2 seconds.

#### A replaced file keeps the song's id

Playlists, My Library, plays, stars and ratings point at a song's id. A file with the same audio as
one that went has moved, or is back, and keeps its id. Other audio takes the id of a song that went
when title, artist, album, disc and track number are all equal and

- the new file is in the same folder, whatever the length (a bad copy can have a wrong one), or
- it is in another folder and the lengths are within 3 seconds.

The song's own folder is tried before any other, and there songs that went in this scan before those of
earlier scans. In its folder a file of the same length comes before one of another, and one of another
length only counts when no copy with the same tags stays in the folder. Each side must match exactly
one on the other, and an id that has a file is never taken. A file never matches without an artist, an
album or a track number, or when a name is one a ripper fills in ("Unknown Artist", "Various Artists"
as the song's artist, and the same in other languages; `PlaceholderTags.kt`). A numbered title ("Track
10") matches only in its own folder at the same length. In every other case the file is a new song.

Within one scan an album keeps its id when its files get new tags, are written over, or are replaced
in their folder, even when they then name another MusicBrainz release: an upgrade often does. A file
that comes in a later scan or to another folder brings the album's id only when it names the same
release as the old one, or neither names one. Either way the former release is another album when it
comes back, so two releases stay two albums.

`track_vanished_v1` remembers each song that went, so its replacement can arrive in a later scan. A
song whose file was overwritten by a different song is remembered too. One whose folder already has
another copy of the same length is not. An entry goes when the song is back, when a new file could
have been it but was not the only one, or after a year. The table is read and written only by a scan
that found a change. A song that is back has the date it was first added. For clients it returns as
an `upsert` after its `delete`, and playlists and queues that hold it are announced with it.

Scanner logs include aggregate `tracks`, `tags_read` and `identities_adopted` work counts.
Listen Now warms selected originals with four shared permits before serial resource rendering.
It retains content-addressed artwork IDs and current per-user source checks; repeated references
to one embedded source share extraction work.

### Discover upstream diagnostics

Logger `dulcet-discover-upstream` emits `discover_upstream` records with bounded per-origin
counters. Known providers have fixed labels; custom/redirect origins have opaque labels,
limited to 64 individual buckets plus overflow. Records contain no raw hostnames, paths,
queries, search text, user IDs, response bodies, credentials or exception messages.

`event` distinguishes HTTP completion, decode failure, refresh failure and stale serving.
`outcome` distinguishes HTTP status failure, timeout, transport/DNS failure, active backoff,
waiting-cap refusal, malformed body, parse failure, cancellation and local cache-write failure.
Each record includes status class and duration where available, cumulative status classes and
duration, applied/refused backoff counts, timeout counts, waiting-cap refusals, parse failures,
refresh failures and stale serves. `attempts` includes refusals/cancellations; `requests` counts
wire starts. HTTP timeouts and failed-refresh timeouts are separate counters, not additive.
Intentional cache-only misses are not refresh failures; any stale fallback they serve is
labeled `cache_only`. These process-local counters reset on restart. Cancellation propagates and never serves stale.

A freshness gate should save the response's `stale` boolean and the allowlisted upstream records
from the request's log window even on failure. `tools/server/discover_verification.py` supplies
that projection. It deliberately omits response items and raw log lines. Concurrent or adjacent requests in an overlapping log window can contribute to the same
origin's evidence, so it attributes an origin outcome, not a particular query. A log-read
failure records diagnostics as unavailable without masking the primary HTTP outcome. A missing stale flag is reported as unknown rather than false.
