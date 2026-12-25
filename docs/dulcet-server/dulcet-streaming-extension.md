# OpenSubsonic extension `dulcetStreaming`, version 1

Dulcet Server advertises `{"name":"dulcetStreaming","versions":[1]}` where a Music Assistant is
[set up](README.md#songs-from-streaming-services). With it a person connects the streaming services Radio may play
new songs from. A connection is theirs alone. Transport, auth, GET/form POST, JSON/XML/JSONP and error envelopes
follow [Discover](dulcet-discover-extension.md).

| Method | Parameters | Response child |
|---|---|---|
| `getDulcetStreaming` | none | `dulcetStreaming` |
| `getDulcetStreamingFinds` | `station` | `dulcetStreamingFinds` |
| `orderDulcetStreaming` | repeated `id`, the first one asked first | the same |
| `disconnectDulcetStreaming` | `id` | the same |
| `connectDulcetStreaming` | `service` | `dulcetStreamingStep` |
| `getDulcetStreamingStep` | `id` | the same |
| `answerDulcetStreamingStep` | `id`, `values` | the same |
| `cancelDulcetStreamingStep` | `id` | none |
| `setDulcetStreamingTaste` | `artists` | none |

`dulcetStreaming` has `service[]`, what the person can play from in the order it is asked, and `available[]`, what
can be connected: `apple_music`, `spotify`, `tidal`, `deezer`, `qobuz`, `soundcloud`. A service has `id`,
`service`, `account` where it says whose it is, `own`, and `working`. One with `own` false is shared with the person
and not theirs to end.

**Connecting** goes in steps. Each has the connection's `id`, `service` and a `type`; `title` and `text` are the
service's own words.

| `type` | What it is |
|---|---|
| `form` | `fields[]` to fill in. A field has `key`, `label`, `type` (`text`, `secret`, `switch`, `choice` with `options[]`, `note`), `required`, `advanced`, and may have `help`, `link`, `value` and `error`. `error` on the step is about all of it. Where the form has a `url`, nobody types: the person signs in on that page, and a field's `cookie` names the cookie that holds its value then. |
| `open` | A page to open in a browser at `url`, with a `code` to enter where there is one. |
| `wait` | Something is happening elsewhere; `progress` says what, `image` may be a picture to scan. |
| `done` | Connected. |
| `failed` | It ended; `error` says why. |

Read the step again every two seconds during `open` and `wait`. `until` is when the step runs out. Answers go in
`values`, a JSON object of field keys; send them as a form POST, never in an address. At Apple Music's `open` step
there is also a `developerToken`: an app that can sign in with it on the device answers with
`{"music-user-token": "…"}` and needs no page.

**What a service would bring.** `getDulcetStreamingFinds` answers for a `station` of [Radio](dulcet-radio-extension.md) with
`brings`, whether that station plays songs of streaming services at all, and up to three `song[]`, each with `id`, `title`,
`artist`, `playable` and a `coverArt` for `getCoverArt`. To somebody without a service they are
songs the library lacks that this station would play beside its own, found in the open catalogue; they can be shown and
not played. Once a service is connected the same songs are looked for there first, and the call answers as soon as one can play,
within eight seconds. A new `session` of that station then opens with it.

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
