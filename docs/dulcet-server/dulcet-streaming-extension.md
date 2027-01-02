# OpenSubsonic extension `dulcetStreaming`, version 1

Dulcet Server advertises `{"name":"dulcetStreaming","versions":[1]}` where a Music Assistant is
[set up](README.md#songs-from-streaming-services). With it a person connects the streaming services Radio may play
new songs from. A connection is theirs alone. Transport, auth, GET/form POST, JSON/XML/JSONP and error envelopes
follow [Discover](dulcet-discover-extension.md).

| Method | Parameters | Response child |
|---|---|---|
| `getDulcetStreaming` | none | `dulcetStreaming` |
| `getDulcetStreamingFinds` | `station` | `dulcetStreamingFinds` |
| `findDulcetStreamingSongs` | `songs`; `album` | `dulcetStreamingSongs` |
| `orderDulcetStreaming` | repeated `id`, the first one asked first | the same |
| `disconnectDulcetStreaming` | `id` | the same |
| `connectDulcetStreaming` | `service`, optional `app` | `dulcetStreamingStep` |
| `getDulcetStreamingStep` | `id` | the same |
| `answerDulcetStreamingStep` | `id`, `values` | the same |
| `cancelDulcetStreamingStep` | `id` | none |
| `setDulcetStreamingTaste` | `artists` | none |

Both `dulcetStreaming` and every `dulcetStreamingStep` include `person` (the signed-in account ID, a string) and
`personName` (its display name or username, with the username in parentheses if the name is shared). Both fields are optional when reading older servers.
Use the ID to compare accounts on the same server.

`dulcetStreaming` has `service[]`, what the person can play from in the order it is asked, and `available[]`, what
can be connected: `apple_music`, `spotify`, `tidal`, `deezer`, `qobuz`, `soundcloud`. A service has `id`,
`service`, `account` where it says whose it is, `own`, and `working`. One with `own` false is shared with the person
and not theirs to end. The optional string `label` names the connection. Only `sharedBy` (an optional string)
identifies a known person who shared it. An ownerless service has no such person. Older servers may put
a label in `account`, so never infer who shared a service from that field.

`more[]` is what can be connected beyond those, which nobody has tried yet. `about[]` says how each service is shown, so that
one a server learns needs no new app: `service`, `name`, `color` (`#RRGGBB`), `needs`, a few words on what a person must
have there, `tried`, false until a song of it was heard, and an optional `symbol`, a white picture on nothing for `getCoverArt`.
Optional `needsApp: true` marks services that need Dulcet on a phone to return sign-in cookies.
A new music catalogue in `more[]` uses the manifest name and `tried: false`. When `symbol` is absent, show the first letter.
Step names and field keys are local to a service. New services keep their own sign-in instructions.
A catalogue must offer tracks and separate accounts. Where it advertises search capabilities, it must support search.
Personal libraries, folders, other servers, built-in and test providers stay out of this list.

**Connecting** goes in steps. Each has the connection's `id`, `service` and a `type`; `title` and `text` say
what to do, and are left out where the page or the form does.

| `type` | What it is |
|---|---|
| `form` | `fields[]` to fill in. A field has `key`, `label`, `type` (`text`, `secret`, `switch`, `choice` with `options[]`, `note`), `required`, `advanced`, and may have `help`, `link` with a `linkTitle`, `value` and `error`. `error` on the step is about all of it. Where the form has a `url`, nobody types: the person signs in on that page, and a field's `cookie` names the cookie that holds its value then; with `whole` it is all of that site's cookies, once that one is there. |
| `open` | A page to open in a browser at `url`, with a `code` to enter where there is one. |
| `wait` | Something is happening elsewhere. `progress` says what. Older servers may include an `image` to scan. |
| `done` | Connected. |
| `failed` | It ended; `error` says why. |

On a cookie sign-in the original `form`, `url` and cookie fields remain for phones. The ticket page
opens `dulcet://services/#s=<server ID>&person=<account ID>&personName=<name>` or offers installation.
Fragment values are percent-encoded. The name is omitted if the link would exceed 600 bytes.
Pass `app=dulcet-dev` on connect to use that scheme. The default for every other value is `dulcet`.

A `form` with a single required paste field also gets a ticket when the field has a web link or
asks for the address of a page that failed to load. The page opens the service in a new tab where
there is a link. It posts `answer=<pasted text>` as `application/x-www-form-urlencoded` to
`POST /streaming/open/{ticket}`. The ticket identifies the question and account. The page shows
a rejected answer’s error and lets the person try again. Forms asking for a name or password stay in the app.

Every `open` step, cookie sign-in and paste form has `shortUrl` (an absolute URL string, optional on older servers). Use it for the
television's QR code. It points to `GET /streaming/open/{ticket}` on the first public HTTPS route visible to this account
(lowest priority number, then route ID), then the configured `public-url`, then the receiving
address. The ticket, Continue destination and return address use the same base, including its prefix.
For a receiving address or a home HTTP address `homeOnly: true` beside `shortUrl` tells the television to say “Your phone needs
to be on the same Wi-Fi.” A retained HTTP address accepts these browser pages at its exact prefix
from home only. No sign-in is needed. The page names the service and person, shows any code
and instructions, and offers Continue to open the sign-in address. The original `url` still works directly.
A picture to scan comes as `open` with the same page in `url` and `shortUrl`. It displays the PNG, JPEG, WebP
or SVG data image (up to 512 KiB encoded) and needs no button when there is no further address.

The random ticket belongs to one step. Browsers can load it repeatedly. It returns 404 once the step
changes, setup ends, or ten minutes pass, whichever comes first. When polled after five
minutes the server gives out a new ticket without shortening or extending the old one. Redraw the
code when `shortUrl` changes and keep focus in place. An expired page asks for a fresh scan.

Read the step again every two seconds during `open`, `wait` and while showing a ticket. `until` is when the step runs out. Answers go in
`values`, a JSON object of field keys; send them as a form POST, never in an address. At Apple Music's `open` step
there is also a `developerToken`: an app that can sign in with it on the device answers with
`{"music-user-token": "…"}` and needs no page.

**What a service would bring.** `getDulcetStreamingFinds` answers for a `station` of [Radio](dulcet-radio-extension.md) with
`brings`, whether that station plays songs of streaming services at all, and up to three `song[]`, each with `id`, `title`,
`artist`, `playable` and a `coverArt` for `getCoverArt`. To somebody without a service they are
songs the library lacks that this station would play beside its own, found in the open catalogue; they can be shown and
not played. Once a service is connected the same songs are looked for there first, and the call answers as soon as one can play,
within eight seconds. A new `session` of that station then opens with it.

**One particular song.** `findDulcetStreamingSongs` takes `songs`, in the body of a POST, a JSON array of up to 25 the library
lacks, in the order they would play: `key`, the app's own to know the song again, `artist`, `title`, and where known `isrc`, `disc` and
`track` (positive integers, starting at 1), and `duration` in seconds (also accepted as `seconds`).
Album matches use each recording once. An exact ISRC wins. Otherwise the track artist must match
unless one recording of that title and version on the album matches both disc and track numbers
and the two known lengths agree within four seconds. It answers as soon as the first of them is settled, within eight seconds: `found[]` with `key` and the `song`, which plays
like one of Radio's; `waiting[]`, the keys still being looked for, to be asked for again; and `missing[]`, those no connected
service has. With `album` beside them, a JSON object with `title`, `artist` and
optionally `tracks`, the album is looked for and the songs on it, which asks a service twice instead of once for each song.
`albumFound` says whether a service has it; without it nothing is said of the songs, and each can be asked for by itself. What was found is remembered until the person's services change, what wasn't for an hour. The artist and title of
such a song go to Deezer's open catalogue and to the person's own service.

**What somebody plays elsewhere.** `setDulcetStreamingTaste` takes `artists`, a JSON object of up to 200 artist names
with a weight above 0, as an app counted them in the music library on the device; `{}` forgets them. They decide whom
the person's own station starts from. `songs`, optional and only in the body of a POST, is a JSON array of up to 300
`{"artist", "title", "weight"}`: the server matches them to its own songs at once and keeps only the matches, as song ids
with their weight; the station plays those between the new ones. What the library doesn't have is not kept. Each call replaces the one before, no other account and no administrator can read
them, and disconnecting Apple Music deletes them.

**Safely.** `answerDulcetStreamingStep` takes `values` only in the body of a POST. Connecting works from the home
network, and from elsewhere once the server knows its https address (`public-url` or `routes`); until then the
first step is `failed` with the `reason` `https-required`. A proxy at home has to name itself with
`X-Forwarded-For`, or a call through it counts as one from home. A browser that comes back from a service is asked whether to connect it to the named
account, so a sign-in link sent to somebody else can't take their service unnoticed.

Somebody else's connection or service is `70`. When Music Assistant doesn't answer, the error is `0` with the reason
`upstream-unavailable`.
