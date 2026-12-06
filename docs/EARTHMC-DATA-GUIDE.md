# Working with EarthMC data: squaremap and the EarthMC API

A practical reference for building tools against EarthMC. Everything here was verified against live
endpoints while building a Minecraft client mod; the "gotchas" are all mistakes that were actually
made and cost real debugging time.

There are **two independent data sources**. Choosing the right one for a given field is the single
biggest factor in whether your tool is fast or unusable.

| | squaremap | EarthMC API |
|---|---|---|
| Base | `https://map.earthmc.net` | `https://api.earthmc.net/v4` (keyed), `/map/v1` (keyless) |
| Auth | none | **`/v4` has needed a key since 2026-11-19**; `/map/v1` needs none |
| Shape | a few big files | per-entity queries, batched |
| Best for | geometry, bulk town facts, online players | balances, timestamps, active counts, exact limits |

**Rule of thumb: get everything you possibly can from squaremap. Touch the API only for fields
squaremap does not carry, and only for entities the user actually looked at.**

The key requirement only sharpened that. What is still keyless — all of squaremap, plus
`GET /map/v1/town` — covers every town's shape, its mayor, residents, founding date and flags, and
every visible player's position. That is enough to build a genuinely useful tool with no credential
at all; the key buys active counts, claim limits, balances and anything about nations or players.

### Where the API is documented

- **Prose guide:** <https://earthmc.net/docs/api> — `https://api.earthmc.net/` redirects here.
- **Interactive reference:** <https://api.earthmc.net/ui>
- **OpenAPI 3.1 spec:** <https://api.earthmc.net/docs> — plain JSON, ~56 KB, no auth. It is `/docs`
  that serves the machine-readable spec; `/openapi.json`, `/v4/openapi.json` and `/ui/openapi.json`
  all 404.

**The spec lags the server.** It was the authoritative source in early November 2026 and then missed
the key requirement completely — it still declares `BearerAuth` on `GET /v4/events` alone, lists no
`securitySchemes` and carries no `/v4/authtest`. Use it for field shapes. Do not use it to decide
who may call what; measure that.

---

## 1. squaremap — bulk data, one request

### Town polygons and bulk town facts

```
GET https://map.earthmc.net/tiles/minecraft_overworld/markers.json
```

One request returns **every town on the server** (~5,500). Structure:

```jsonc
[ { "markers": [ /* ~5,700 entries */ ] } ]   // top-level is a LIST; real data is [0].markers
```

Each marker has `points`, which is a list of **polygons**, each a list of **rings**, each a list of
`{x, z}`:

```
points -> [ polygon ][ ring ][ {x, z} ]
```

- **Ring 0 is the outer boundary. Rings 1+ are holes** — unclaimed pockets the town surrounds.
  Roughly 35–41 towns have genuine holes at any time.
- Fill them with an **even-odd** rule, or scanline all rings together and consume crossings in
  even-odd pairs, so enclosed rings subtract. Filling each ring separately paints holes solid and
  reports unclaimed chunks as claimed.
- **Chunk count** = polygon area / 256, with hole rings subtracted. Shoelace over all rings works.

Each marker also carries HTML you can parse for free:

- `popup` — mayor, resident count, founded date, pvp/public flags, and the **full resident list**
- `tooltip` — the nation, as `(Member of X)` or `(Capital of X)`

That popup roster is the cheapest way to build a `resident -> town` index, and since the key
requirement landed it is the **only keyless** one — `/map/v1` answers per town by name, so it cannot
answer "which town is this player in". If you need player affiliation in bulk, or for players who
opted out of the API (they still appear on their town's public roster), this is where it comes from.

It is also the single most expensive thing in the file, so treat it as a dependency worth stating
rather than one to lean on silently.

### Online players

```
GET https://map.earthmc.net/tiles/players.json
```

Live positions and names. Note this gives **position and name only** — no town, no nation. Join it
against markers data or the API if you need more.

**It is not a list of who is online.** Players hidden from the map — vanished staff, anyone with
map-hiding on — arrive carrying `hidden: true` or do not arrive at all. An "online now" roster built
from this feed alone silently omits them; ours did, and it surfaced as nation members who were
plainly in-game being listed as offline. Read it as "online *and visible on the map*", and if you
are a client mod, union it with the server's own tab list.

### Map imagery tiles

```
GET https://map.earthmc.net/tiles/{world}/{zoom}/{x}_{y}.png
```

256×256 PNGs. **A 404 is normal and expected** — squaremap simply has no tile for ungenerated or
empty regions, and every map edge produces them. Treat 404 as "nothing here", never as an error.
Only 403 / 429 / 5xx are real refusals worth logging or surfacing.

### World bounds

X from **−64512 to 64511**, Z from **−32256 to 32255**.

### Sensible refresh cadence

Claims change slowly, players move constantly — but do not hardcode the figures. **Both documents
publish their intent on every response**, so read `Cache-Control` and let the server set the floor:

- `markers.json` — says `max-age=120`
- `players.json` — says `max-age=1`
- tiles — on demand, cached by zoom

We polled markers every 60 s for months, twice as often as asked. The extra polls come back 304 so
they cost little, but they are requests nobody wanted, and a hardcoded interval means missing the
day EarthMC raises the figure to shed load. Send ETags too: markers.json is ~1.6 MB gzipped and
~10.7 MB expanded, so a 304 is well worth having.

**Only record a cache policy from a response that really is the document.** An error page is
entitled to its own caching rules, and a Cloudflare block or rate-limit page carrying
`max-age=86400` will pin your claims poll to once a day for the rest of the session — the failure
outliving whatever caused it, with nothing on screen to say why. Skip anything that is not 200
or 304.

---

## 2. EarthMC API — the part that trips everyone up

### Keys: required on `/v4`, and a key is not a short id

Every `/v4` endpoint has refused unkeyed requests since **2026-11-19**, GET and POST alike, with a
401. A *wrong* key now gets 401 from all of them too — which was not true in the 12th-to-19th
window, when the data endpoints answered a bogus key with a cheerful 200 and only `/v4/authtest`
could tell the difference.

```
Authorization: Bearer <key>
```

Headers only. The `key` field in a POST body stopped being read on the same date.

- Players mint one in game with **`/api key create`**, retrieve an existing one with
  **`/api key copy`**, and rotate with **`/api key delete`**. Only `create` is documented; the other
  two show up in the in-game command completion.
- **You cannot detect whether a player already has a key.** No endpoint answers it, and "my config
  is empty" is a different question — a fresh install, a new machine, a cleared config and a key
  minted for another tool all look identical. So always ask for `copy`, the one subcommand that is
  safe under every answer (cannot mint, cannot rotate, cannot disturb a working account), and let
  the absence of a reply be the answer. What `create` does to an account that already has a key is
  undocumented and not in public source.
- **`copy` delivers the key inside a `copy_to_clipboard` click event, not in the visible text.** A
  matcher built on the rendered string finds nothing. Walk the message's runs and read the click
  event and the insertion as well as the text.
- **A key is a signed token.** A live one measured **171 characters**. Never cap an input field at a
  guess of today's length: ours was capped at 128, the paste truncated in silence, EarthMC refused
  it correctly, and nothing on screen or in the log said why. Report the character count on a
  refusal — a cut-short key and a wrong key are otherwise indistinguishable.
- `GET /v4/authtest` is the validator. **Never infer validity from a 2xx on a data endpoint.**
- Never log it, at any level, and send it to `api.earthmc.net` and nowhere else. Check the host of
  every outbound URL and fail closed on anything unparseable — a tool that also talks to a map host,
  GitHub and a skin service has several ways to leak a credential by accident.

### Rate limits

**180 requests/minute**, then 429. Published as a flat figure with no key-based tier, so a key buys
access, not headroom.

Some endpoints carry their own cooldown on top, visible only in the OpenAPI spec: `/mcmmo` 1 h,
`/mcmmo-top` 2 min (data cached 15 min), `/pursuits` 60 s, `/shop` 1 h to load and 60 s for cached
reads. None of `/`, `/towns`, `/nations` or `/players` has one.

### The keyless half: `GET /map/v1/town/<name>`

Same host, no key, and it spends nothing from your 180/min. **Town only** — `/map/v1/nation/...`,
`/map/v1/player/...`, `/map/v1/towns` and a bulk POST form are all 404. Case-insensitive,
`cache-control: max-age=180`, and a plain-text `Not Found` with a 404 for a town that does not exist.

```
name, mayor
nation.name, nation.wiki
links.board, links.discord, links.wiki
residents[]        <- the FULL roll, not the 42-day-active one
councillors[]
stats.founded      <- epoch millis
stats.claims       <- authoritative chunk count
stats.balance
status.pvp, status.public
```

**Worth calling even with a key.** `stats.claims` is authoritative, and `residents` is the only
clean source of a town's *total* membership (see §3). Spend the key on what this lacks: active
counts, claim limits, the overclaim and outsider-spawn flags, and nations and players, which have no
keyless form at all.

One caution if you show a town card: do not render the keyless version and then top it up when the
keyed answer lands. The rows do not line up — PVP turns into Open, the resident figure jumps — and
it reshapes the panel under the reader. Pick a source order and stick to it.

### The index endpoints return names and UUIDs ONLY

```
GET https://api.earthmc.net/v4/players    -> [ { "name": "...", "uuid": "..." }, ... ]
GET https://api.earthmc.net/v4/nations    -> same shape
GET https://api.earthmc.net/v4/towns      -> same shape
```

**This is the mistake to avoid.** These are indexes. They contain no balance, no timestamps, no
counts. If you deserialise them into a model that *has* those fields, every one will be zero — and
a leaderboard sorted by them will look completely plausible while ranking nothing but zeros.

It cost three separate rounds of debugging in one project: "gold" ranked zeros, then "join date"
ranked zeros, then the same bug again on nations. **Read the parser, not the model.**

(These need a key as well, since 2026-11-19. Keyless they 401 like everything else under `/v4`.)

### The queried endpoints return everything

```
POST https://api.earthmc.net/v4/players
POST https://api.earthmc.net/v4/nations
POST https://api.earthmc.net/v4/towns
Content-Type: application/json

{ "query": ["Name1", "Name2", ...] }        // max 100 names per request
```

**The 100-name cap sets the cost of everything.** Ranking N entities costs `ceil(N/100)` requests:

| Entities | Requests | Verdict |
|---|---|---|
| ~390 nations | 4 | trivial, do it whenever |
| ~5,500 towns | ~56 | fine on demand, cache 30 min |
| ~60,000 players | ~600 | only with progressive loading + persistence |

There is no bulk "everything with details" endpoint. This is the floor.

### Useful fields (queried endpoints only)

**Player** — `balance`, `friendCount`, `registered` / registration timestamp, `lastOnline`,
`town`, `nation`, `isMayor`, `isKing`, `isNPC`

**Nation** — `townCount`, `residentCount`, `chunkCount`, `outlawCount`, `allyCount`, `enemyCount`,
`balance`, `timestamps.registered`, nation bonus

**Town** — `numTownBlocks`, **`maxTownBlocks`**, `residents`, `trusted`, `outlaws`,
`timestamps.registered`, `balance`, and **`coordinates`**

**`residents` and `stats.numResidents` are both the ACTIVE roll, not the whole membership.** This
changed under us; see §3. Fields are **omitted** rather than nulled when absent — a nationless town
simply has no `nation` key — and arrays keep in-game order for coordinates and permissions.

**`coordinates.townBlocks` is the claim geometry** — a list of `[chunkX, chunkZ]` pairs, one per
claimed chunk, exactly `numTownBlocks` long (verified October 2026: Etna, 181 blocks, chunk x
327..342 / z -393..-377). `coordinates.homeBlock` is the same shape for the home chunk and
`coordinates.spawn` is a block position with `world`/`x`/`y`/`z`/`pitch`/`yaw`. Multiply a chunk
coordinate by 16 for blocks.

This is the **live** claim shape, and it is the one thing markers.json cannot give you quickly:
squaremap regenerates on its own schedule, so a fresh claim or unclaim shows up here first. One
request covers up to 100 towns, so "re-read the claims for the towns I can see" is a single call.
Do not use it to build the whole map — 5,500 towns is ~56 requests and markers.json does that in
one — but for a handful of towns it beats the map by minutes.

Timestamps arrive as epoch millis under `timestamps`. **Keep the raw millis.** If you only store a
formatted date string you cannot sort chronologically — sorting the string sorts alphabetically and
silently produces a wrong "oldest first" list.

---

## 3. Towny rules worth knowing

**Claim limit.** A town's allowance is `residents × 12` plus a nation bonus banded by the
**nation's** resident count:

| Nation residents | Bonus |
|---|---|
| ≥20 | 10 |
| ≥40 | 30 |
| ≥60 | 50 |
| ≥80 | 60 |
| ≥120 | 80 |
| ≥200 | 100 |

**But prefer `maxTownBlocks` from the API.** It already includes the bonus and any server-side
override, so reconstructing the formula yourself will eventually disagree with what the game says.

**Activity window.** EarthMC considers a resident inactive after **42 days** without a login, and
purges them at that mark — anchored to a daily sweep around 12:00 Europe/Berlin, so a raw
`lastOnline + 42 days` is a few hours early.

**This reversed, and the old advice here was backwards.** `/v4` now applies the 42-day rule itself:
`stats.numResidents` *and* the `residents` roster both come back filtered to active members. The
field that used to mean "everyone" means "active" — so code written against the older behaviour
quietly under-reports every town, and the fix is not to filter harder but to stop filtering.

The consequence is that **no single source carries both numbers**:

| | total roll | active roll |
|---|---|---|
| `POST /v4/towns` | no | yes |
| `GET /map/v1/town/<name>` | yes | no |
| squaremap popup HTML | yes | no |

An "N residents, M inactive" figure therefore needs two sources by construction: active from `/v4`,
total from the map side. Never let one lower the other — if the markers are stale, or the town is
missing from them, let the API's figure stand rather than printing a smaller number than the truth.

The nation chunk bonus bands on the **active** count, so a nation can drop a tier with nobody
leaving.

---

## 4. Alliances and meganations

Neither squaremap nor the official API exposes an alliance layer, so this comes from community
registries — and both have caveats.

`breakthebot.sparked.network` has no bulk-details endpoint: `GET /alliances` returns a name→uuid
map, then one `POST /alliances` with `{"name": "..."}` per name returns that alliance's full record.
It is the only source carrying a **colour** per alliance, which is why this mod uses it — a map layer
that recolours towns by bloc needs one. Fan out off the render thread and cache the result; the
per-name requests add up.

**In August 2026 its data disagreed with the alternative**: it served the United Nations' 22-nation
roster for the African Union, and listed 5 blocs where the other dataset had 9. Verified then by
comparing both records directly — identical member sets, different uuids. Not re-measured since, so
check before trusting either.

`emcstats.bot.nu` is the dataset earthmc-dynmap uses and maps field-for-field
(`Abbreviation`→short name, `Full name`→name, `Nations`→member list). No colours.

---

## 5. Engineering rules that matter here

**One DNS answer is not one host.** Java's `HttpClient` resolves a name, connects to exactly **one**
of the addresses it gets back, and gives up — no Happy Eyeballs, no second family, no retry against
the other record. `map.earthmc.net` and `api.earthmc.net` are both dual-stack behind Cloudflare, so
a user whose IPv6 is broken, or whose IPv4 someone switched off at the router, gets `HTTP connect
timed out` forever while every browser on the same machine loads the site fine. We shipped a
diagnosis for exactly that. If the platform will not do it for you: probe both families, keep the
one that answers (`localAddress(0.0.0.0)` / `localAddress(::)` confines a client to one, Java 19+),
and make the switch **revertible** after a few consecutive failures — probing during an unrelated
stall will otherwise condemn a working family for the rest of the session.

**The default builder has no proxy.** `HttpClient.newBuilder()` leaves the proxy selector empty, so
a proxy every other application on the machine honours is invisible to yours. Pass
`ProxySelector.getDefault()` explicitly.

**Never let a guard arm only on success.** The shape to watch for is a "have we already asked?" flag
set *after* the request returns, with the failure path leaving it clear. One frame later the same
call site asks again — and at 60 fps that is a request flood or a heap climb, not a bug you notice.
Two of ours had it: one reached 209 requests in 18 seconds, the other a 5 GiB heap. **Set the guard
before the attempt, not after the result.** Putting requests behind a key makes this far likelier to
bite, because a refusal returns instantly with no network latency to mask a weak guard — so
re-audit every retry path whenever the gate moves.

**Throttle and back off properly.** Cap concurrency (a semaphore of ~4 worked well) and retry with
exponential backoff — roughly 0.4s, 0.8s, 1.6s, 3.2s over five attempts. Short retries (~120 ms)
do not outlast a rate limiter: batches quietly exhaust their attempts and vanish, and you end up
with a leaderboard missing thousands of entries and no error anywhere. **Count dropped batches and
log them** — silent partial data is the worst failure mode here.

**Never fail silently on non-200.** A refusal that returns without logging is indistinguishable
from "no data exists". Log it once per status code so a rate limit is visible.

**Publish long sweeps progressively.** If a 600-request sweep only returns when every batch is
done, the UI shows nothing for the entire duration and one stalled batch holds the whole result
hostage. Slice it (~2,000 names) and publish after each slice.

**Track success separately from attempts.** "When did a fetch last *start*" cannot answer "how old
is this data". Under a sustained outage a start-timestamp keeps advancing and everything looks
fresh. Record the last *successful* landing.

**Cache by cost.** Cheap indexes can refresh every few minutes; a 56-request sweep should be
on-demand and cached for tens of minutes, ideally persisted to disk. Never warm an expensive sweep
for a feature the user has not opened.

**Re-query only what can change.** After a full sweep you know everyone's last-online; subsequent
refreshes need only players active in the last 42 days. Merge results over the cached set rather
than replacing it.

---

## 6. Quick decision table

| You want | Source | Cost |
|---|---|---|
| Town shapes / chunk counts (all towns) | markers.json | 1 request |
| Town shape, live, ahead of the map | POST /towns -> `coordinates.townBlocks` | 1 per 100 towns |
| Town mayor / residents / founded / flags | markers.json popup HTML | free |
| One town's facts, no key, no budget | GET /map/v1/town/`<name>` | 1 request, keyless |
| A town's **total** resident roll | GET /map/v1/town, or the popup HTML | keyless / free |
| A town's **active** resident count | POST /towns → `stats.numResidents` | 1 per 100, keyed |
| Who is visible on the map, and where | players.json | 1 request, 1 s cadence |
| Who is actually online | players.json ∪ the server's tab list | — |
| Map imagery | tiles | on demand |
| Nation balances, outlaws, founded | POST /nations | ~4 requests, keyed |
| Town balances, outlaws, trusted | POST /towns | ~56 requests, keyed |
| Player balance, join date, friends | POST /players | ~600 requests, keyed |
| A town's real claim limit | POST /towns → `maxTownBlocks` | 1 per town, keyed |
| Alliances with colours | breakthebot.sparked.network | 1 + 1 per bloc |
| Alliances, members only | emcstats.bot.nu | 1 request |

Verified December 2026, on a live server, from a shipped client mod.

Two failure modes are worth re-reading this page for. If numeric fields come back as **zeros**,
check whether you are reading an index endpoint before assuming the data is missing. If a count
looks **too low**, check whether you are reading the 42-day-active roll (§3) — that one changed
after this guide was first written, and the advice it replaced is the kind that keeps circulating.
