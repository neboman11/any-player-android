# Any Player Android — Architecture (integrated v2)

This document describes the built Kotlin multi-module system. The legacy behavior
specifications informed the rewrite; wire formats, persisted data and Android entry
points remain compatible. Sections 1–11 describe the implementation. Section 12
preserves the design-review amendments as a review record, not a second API reference;
its accepted decisions are incorporated below. Code is authoritative for exact signatures.

## 1. Goals and non-goals

- Spotify Connect remote control and local Media3 streaming for Jellyfin/Plex share
  mixed queues, shuffle/repeat, STANDARD/UNION custom playlists, distinct playback and search.
- State/config import/export, sync snapshot/push/WebSocket, sync-server AI DJ,
  MediaSession, Android Auto browsing and notification controls remain supported.
- Existing installs upgrade in place: application id `com.anyplayer.android`, versionCode
  2, Room `any_player.db` v5 with migrations from earlier versions, encrypted preference files/keys,
  DJ files and `anyplayer://spotify-callback` are preserved.
- Disk/crypto/network stay off Main. Playback state is event-driven; position widgets
  extrapolate anchors. Spotify alone polls its remote device while holding a run.
- New product features, a richer Auto catalog tree and server protocol changes are not
  part of this rewrite.

## 2. Key decisions

| # | Decision | Result |
|---|---|---|
| D1 | Five Gradle modules | Pure JVM model logic with Android integration in separate modules |
| D2 | Kotlin provider clients and normalization replace Rust FFI | No Rust/NDK build or sibling checkout; DJ native runtimes are prebuilt dependencies |
| D3 | One app-owned queue for all source mixes | Shared shuffle/repeat/previous semantics |
| D4 | Backends play bounded runs of one backend kind | Native Exo/Spotify advance with app-owned order; upcoming runs reconcile as playback advances |
| D5 | Stable queue-entry `uid` | Duplicate track ids identify distinct occurrences |
| D6 | Queue content, cursor and anchored player state are separate | `contentVersion` changes only for entries/order; position does not republish whole state |
| D7 | `SessionPlayer : SimpleBasePlayer` projects engine state | Media3 owns media notifications and controller events |
| D8 | Room queue content/cursor; plain non-secret playback settings | No recurring encrypted whole-queue writes |
| D9 | Lazy IO secure-store loading with in-memory flows | Existing encrypted files remain compatible |
| D10 | Normalized Room provider/union caches | Legacy blob rows import once; legacy tables remain for compatibility |
| D11 | Pure DJ reducer plus event-driven coordinator | Breaks are first-class plan items with explicit delivery lifetimes |
| D12 | Navigation Compose and per-screen ViewModels | Immutable screen state, stable occurrence keys, off-main list transforms |
| D13 | Paused local restore | No audible Spotify takeover until Play; saved position accompanies first load |

## 3. Modules and dependency rules

```mermaid
graph TD
  app --> dj
  app --> playback
  app --> data[core:data]
  app --> model[core:model]
  dj --> playback
  dj --> data
  dj --> model
  playback --> data
  playback --> model
  data --> model
```

### Module map

| Module / package root | Main classes and contracts |
|---|---|
| `:core:model` — `com.anyplayer.android.core.model` | `Track`, `Playlist`, `QueueState`, `QueueOps`, `Run`, `PendingBreak`, `BreakSchedule`, `Dedupe`, `VolumeNormalization`, `AppJson`; `planRun`/`reduce` pure functions |
| `:core:data` — `com.anyplayer.android.data` | `AppDatabase`, `CustomPlaylistDao`, `QueueDao`, `CatalogCacheDao`, `LegacyCacheImporter`; `SecureConnectionStore`, `SecurePrefs`; `DefaultAuthRepository`, `DefaultSpotifyTokenProvider`; `JellyfinClient`, `PlexClient`, `SpotifyClient`, `ProviderRegistry`; `RoomCatalogRepository`, `RoomPlaylistRepository`, `PlaylistImporter`, `LegacyStateTransfer`, `LegacyConfigFiles`; settings/store, `SyncEngine` and `AppStartup` contracts |
| `:playback` — `com.anyplayer.android.playback` | `PlaybackEngine`, `DefaultPlaybackEngine`, `PlaybackBackend`, `ExoBackend`, `SpotifyBackend`, `SpotifyPlayerApi`, `SpotifyDeviceResolver`, `AudioCache`, `RoomPlaybackPersistence`, `LegacyPlaybackStateMigrator`, `SessionPlayer`; `AnyPlayerMediaLibraryService` retains `com.anyplayer.android.feature.playback.service` |
| `:dj` — `com.anyplayer.android.dj` | `DjController`, `DefaultDjController`, `DjCoordinator`, `DjAudioFiles`, `PassageRepository`, `RemoteBreakGenerator`, `VoiceCatalog`, `Wav`, `VoiceProcessor`, `DjDiagnostics` |
| `:app` — `com.anyplayer.android` | `AnyPlayerApplication`, `MainActivity`, `DefaultAppStartup`, `ProcessStartupGate`, `DefaultSyncEngine`, `SyncClient`, `SyncImports`, `AppModule`; `ShellViewModel` and screen ViewModels under `ui` |

`:core:model` is pure Kotlin/JVM with no Android imports. The other four modules use
Android. UI consumes repository/controller/engine contracts, never DAOs, OkHttp or
ExoPlayer. Mutable flows stay private. Sync/startup **interfaces** live in
`core/data/.../sync/SyncContracts.kt`; implementations live in `app/.../sync` and
`app/.../startup` to compose data, playback and DJ without reverse dependencies.

Hilt singleton bindings supply repositories, stores and engines. `AppModule` provides
`@Named("spotifyClientId") String`, `@Named("appVersionCode") Int` and
`@Named("appVersionName") String` from BuildConfig, plus the legacy-cache startup adapter.
`DefaultAppStartup` resolves the singleton `DjController` after the startup gate;
constructing its `DjCoordinator` starts scheduling even before the DJ screen is opened.

## 4. Domain model (`:core:model`)

Serializable domain models retain legacy JSON names, lowercase source/repeat/state
serial names and STANDARD/UNION playlist semantics. `PlaybackStatus` remains a legacy
wire/transfer shape, not the live UI state. `AppJson` ignores unknown keys, omits explicit
nulls and leaves defaults unencoded; transfer integrity depends on that encoding.

### 4.1 Queue model

`QueueEntry(uid: Long, track: Track, linkedToNext: Boolean, lookUpStream: Boolean)` gives each
occurrence a unique identity. `lookUpStream` marks a Jellyfin/Plex song without a URL whose
provider is connected (§5.3); it is neither saved nor synced. A maximal run linked to the next entry is a block: its entries stay
adjacent and in order in both insertion and play order. Playlist links use source and
track id, match duplicate occurrences in order, and arrange blocks without changing
the saved playlist order. Starts and jumps select the block's first song; shuffle moves
blocks, skip advances to the next block, and repeat one repeats the block. Previous
from a later song returns to the block start. Play-next additions stack after the
current block. DJ breaks fall at block boundaries; run windows do not split a block.
`QueueState` contains insertion-order `entries`, play-order `order` (entry indices),
play-order `cursor` (-1 when nothing is current), shuffle/repeat flags, `playNextOffset`,
`contentVersion` and `nextUid`. Accessors include `current`, `entryAt`, `upcoming`,
`history` and `orderPosOfUid`.

`QueueOps` is pure and accepts `Random` where needed:
- `replace(s, tracks, startIndex, random, randomStart=false)` starts the block of
  `startIndex`. A random start needs a user play request at index 0 with shuffle on and more
  than one block. An arranged index 0 is ambiguous when songs are paired, so tapping a song
  in a playlist with pairs passes `randomStart=false` and only Play All starts at random.
  Without pairs, a tap on the first song still starts at random. Sync/restore never randomize.
- `playNext` inserts after current+offset in **both** insertion and play order, stacking
  calls in call order. Empty queues become one current entry.
- `advance`, `back` and `jumpToUid` move the cursor. They reset the play-next offset, except
  for moves inside a block of two or more songs, where additions keep stacking after it.
  Only entries/order changes bump `contentVersion`; cursor and repeat changes do not.
- `setShuffle` preserves current identity (and history when enabling), while disabling
  restores insertion order. There is no `jumpToEntry` or queue `remove` API.
- Repeat ALL wraps manual/automatic next; ONE repeats a whole block. Engine previous
  seeks to 0 above 3000 ms at the block start, otherwise moves back; at the start it seeks to 0.

### 4.2 Run planning

`backendFor` recognizes valid normalized 22-character alphanumeric Spotify ids as
SPOTIFY. Other sources with http/https/file/content/android.resource URLs use EXO;
everything else is UNPLAYABLE. An entry with `lookUpStream` is EXO.

`planRun(state, fromOrderPos, pendingBreak, maxItems=50): Run?` skips UNPLAYABLE entries
inside runs and returns null if no playable entry remains. Runs are EXO or SPOTIFY,
never UNPLAYABLE; they do not wrap and end at the next different playable backend.
`PlanItem.Song` carries entry/order position; `PlanItem.Break` carries break id/audio URI.
`PendingBreak(beforeUid, breakId, audioUri)` splices before the target in EXO runs;
Spotify stops before it and the engine uses a single-item EXO `breakRun` at the boundary.
The engine additionally enforces advance-only delivery (§8.2).

### 4.3 Other pure logic

- `Dedupe` uses normalized title/artist keys and the `dedup_spec.json` fixture.
- `VolumeNormalization` ports Rust output math with **Float** parity over 0..100 for
  every source; Spotify uses the 85 target and other sources the clamped attenuation.
- Playlist/Spotify id normalization and `trackIdsMatch` preserve provider identifiers.
- `BreakSchedule`/`reduce` implement §8.1 independently of Android.

## 5. Data layer (`:core:data`)

### 5.1 Room `any_player.db`

`AppDatabase` is version 5 with exported schemas in `core/data/schemas`.
`MIGRATION_4_5` adds `playlist_song_links`, keyed by playlist and song keys, and
`queue_entries.linkedToNext`, which persists queue blocks.
`MIGRATION_1_2` retains the legacy distinct-playlist changes. `MIGRATION_2_3` only adds:
- `queue_entries(uid INTEGER PK, seq INTEGER, trackJson TEXT)`.
- `queue_meta(id=0 PK, orderUids TEXT, cursorUid INTEGER, contentVersion INTEGER)`;
  `orderUids` is comma-separated uid order. Cursor updates are content-version-qualified.
- `cached_playlists` keyed by `(source,id)`, with display/order/freshness fields.
- `cached_tracks(ownerKey,position,trackJson)` and
  `cached_track_owners(ownerKey,updatedAtMs,trackCount)`, using provider `p:<source>:<id>`
  and union `u:<id>` owners.

`MIGRATION_3_4` adds `play_outbox`, the listening-history rows not yet accepted by the sync
server (§7.1).

Legacy `custom_playlists`, `playlist_tracks`, `union_playlist_sources`,
`provider_playlist_preferences`, `column_preferences` and `app_cache_entries` remain.
Column preferences still round-trip through transfer. `LegacyCacheImporter` converts
legacy provider/union cache rows in the background, then deletes converted rows; migration
SQL never parses JSON. Catalog refresh removes vanished playlists' cached tracks in the
same transaction.

DAO transactions preserve count/timestamp/children consistency. Custom playlist upsert
uses INSERT OR IGNORE + UPDATE, not REPLACE; appends use `COALESCE(MAX(position)+1,0)`
to tolerate legacy gaps. Room opens lazily on its first off-main query; there is no
destructive migration fallback.

### 5.2 Stores and compatibility

| Contract / implementation | Backing and behavior |
|---|---|
| `SecurePrefs` | Lazy IO EncryptedSharedPreferences, shared default MasterKey AES256_GCM; key AES256_SIV/value AES256_GCM |
| `ConnectionStore` / `SecureConnectionStore` | `provider_connections`, uppercase source keys, `StoredConnection` JSON; mutex-protected writes and in-memory connections |
| `SpotifyAuthSessionStore` | `spotify_auth_session`: state, codeVerifier, clientId, redirectUri |
| `SyncSettingsStore` | Encrypted `sync_preferences`: `sync_preferences_json`, `sync_client_id`; in-memory `preferences` flow |
| `DjSettingsStore` | Same encrypted file: selected server voice id and voice level (default 1.0). Legacy on-device flags and model selection are ignored but preserved for rollback. |
| `PlayerSettingsStore` | Plain `player_settings`: shuffle/repeat/volume/position, normalization enabled/strict, DJ enabled/queue-display flags; no cursor |
| `LegacyPlaybackStateMigrator` (`:playback`) | Reads encrypted `playback_state`/`status` once, maps occurrence-aware legacy ordered queue and insertion-space cursor, commits Room and flags before removing legacy key; a plain `player_settings` flag then skips opening the encrypted file on later starts |

Secure stores load on IO and expose in-memory flows plus `awaitLoaded`; an initial empty
connection snapshot is not proof of disconnection. New `jellyfinUserId` is resolved lazily
for legacy connections on the first provider call, then persisted; legacy refresh-token
data is not interpreted as a Jellyfin user id.

### 5.3 Networking and providers

The provider/data HTTP helpers use OkHttp asynchronous `Call.await` with cancellation.
`executeRetrying` closes rejected responses before suspending: retry 429 for any method,
5xx only for GET/HEAD, up to five retries, numeric Retry-After capped at 60 s or exponential
0.5 s backoff capped at 10 s. `DefaultSpotifyTokenProvider` single-flights refresh and is
used by catalog/search/player calls; 401 gets one forced refresh/retry.

`ProviderClient` exposes source, validate, playlists, playlistTracks and typed search.
`ProviderRegistry` maps sources to `JellyfinClient`, `PlexClient`, `SpotifyClient`:
- Jellyfin uses legacy Emby token/authorization headers, resolves `/Users` when needed
  and generates `/Audio/{id}/universal` stream URLs; page size defaults to 300.
- Plex uses `X-Plex-Token`, JSON responses and the media Part stream path. A user name and password in
  the server address are for a proxy in front of it: they stay in the connection, and API, picture and
  stream requests to that server carry them as HTTP Basic (`loginFor`), never the addresses themselves.
- Spotify uses Web API playlists/tracks/search and PKCE auth, not a native audio decoder.
  `DefaultAuthRepository.profiles` is UI-facing; `ConnectionStore.connections` holds
  persisted credentials. Restore is local for Jellyfin/Plex; Spotify refreshes when needed.
  Network failures do not erase credentials.

`StreamLookup` finds the stream URL of Jellyfin/Plex songs known only by id, as from sync or
config files, through `ProviderClient.tracksById`. Results stay in `cached_tracks` under
`s:<source>:<connection hash>:<id>` and are used for six hours, after which the server is asked
again; clearing the provider cache removes them. The URL never enters the queue, so sync,
exports and saved queues do not carry it. A song the server does not return counts as missing,
but only if the connection is still the one that was asked; a URL is only handed out for the
connection that is current then, and is asked for again if that changed.

**Credentials in addresses.** Plex stream and picture addresses need `X-Plex-Token`. They are
stored with it in the local database only. `UrlCredentials.kt` in `:core:model` cleans addresses
wherever they leave the device: queue and playlist sync, play history (again at upload), config and
portable files, everything outside `connections` in private files, and the media session other apps
read. It reads them with the parser that makes the requests (OkHttp `HttpUrl`), removes user info,
fragments and every query parameter not on a short list of harmless ones, and leaves out an address
it cannot read. Received files and queues are cleaned the same way, since older versions still send
tokens. An address that differs from the stored one of the same entry only because it was cleaned
never replaces it (`keptAddress`), and neither does one of another host for a song or picture of the
connected server. A custom song follows its file to a new web address, without the login of the old one. A Plex address without a token, one of the connected server with an old token, and
a Jellyfin address of another host count as unknown (`needsLookup`) and are looked up by id.
`PlexArtwork` signs only Plex picture paths below the base path of the connected server; Coil and the
media notification use its client. Jellyfin headers need the same origin and base path. Requests are
not logged, also not in debug builds, because their addresses can hold tokens.

A sign-in belongs to the server it was made with. A server address that arrives by sync or from a
file and names another server is ignored while this device is signed in, with a warning in the
summary (`StoredConnection.withServer`); a private file that brings its own token replaces both.

The one deliberate exception is the AI DJ's `POST /v1/dj-intros/lookup`: the user's own sync
server fetches the song itself to find where the vocals start. The request holds the stream
address, with the Plex token in it, or the Jellyfin headers. It is sent only while the AI DJ is
switched on and only to the configured sync server; both are checked again right before it is sent,
and switching the AI DJ off or changing the account cancels a lookup under way. Without it there are no breaks spoken over an
intro. `SyncCredentialsTest` checks that no other request to that server holds a credential.

Data HTTP URL/token normalization lives in `data.net.Http.kt`; DJ currently keeps
equivalent internal `normalizeBase`/`normalizeToken` and `awaitDj` helpers in `DjHttp.kt`.
DJ uses the committed sync target/token; it does not use an uncommitted Settings draft.

### 5.4 Catalog and playlists

`RoomCatalogRepository` observes normalized playlist rows. Provider list refresh is
parallel with per-provider failures and retained offline cache. Tracks are cache-first,
with background revalidation after six hours; forced refresh replaces a whole owner
transactionally. `refreshAll` limits concurrent track fetches to four. Typed search
queries connected providers in Jellyfin/Plex/Spotify order and cancels with its caller;
results from providers that succeed are kept, and it throws (Search shows "Search failed")
only when every searched provider failed.

`RoomPlaylistRepository` implements `PlaylistRepository`; playback callers receive tracks
and hand them to `PlaybackEngine`. STANDARD and UNION CRUD, occurrence positions,
provider/custom distinct flags and union materialization preserve legacy semantics.
`PlaylistSourceEditor` adds incremental source editing without duplicating the repository
contract. Bounded parallel source fetches preserve source order; nested CUSTOM union
sources expand one level, identities dedupe by `(source,id)`, and cache/count/source edits
commit together. Observing UI data never initiates a provider fetch.
A removal the user is asked to confirm names a `PlaylistEntry` (song, second added and row id),
because a sync can move rows meanwhile. A row that got another id is recognised by song and second
only if no equal one existed: equal copies get new row ids with every import, and nobody can tell
them apart then. In that case, or when the entry is gone, the dialog closes, nothing is removed and
a message says so.

### 5.5 Sync contracts; implementation in `:app`

`SyncEngine` exposes state, start/connect/pull and conflict resolution. `DefaultSyncEngine`,
`SyncClient` and `SyncImports` compose playback and data using the legacy
`/v1/snapshot`, `/v1/state/{namespace}` and `/v1/ws` protocol.

- UI commits target/token on IME done/focus loss and tab/navigation departure; bounded
  writes finish even when that ViewModel is cleared. Only Connect changes the realtime
  account; automatic pushes retain the last start/Connect account.
- App-state pushes require a non-empty post-restore queue, ignore SYNC/RESTORE-origin changes
  and retain a 3.5 s post-apply echo guard. Discrete changes (including exact seek/pause
  position) coalesce with a 2 s minimum interval. There are **no periodic position pushes**.
  A full `PUT` carries the queue; while the server still holds the exact queue this client last
  stored (same entries, account and document version), later pushes `PATCH` only transport
  fields and the current track with that version as `expected_version`. A `409` (another write
  landed) falls back to a full `PUT`; a server without `PATCH` (`405`) gets full pushes only.
  Explicit Connect and WebSocket disconnect discard the cached queue agreement; the next write
  sends the full queue so a restored server cannot reuse a version for different content.
- Startup pull applies playback only if local playback did not change during fetch.
  Snapshot versions advance. The last seen version is also kept per namespace, so an event for
  one namespace does not hide an earlier change to another; if the server's version goes backwards (reset/restore), the
  merge bases, the realtime version cursor, and the cached queue agreement are cleared. The version
  of a playlist upload or import is stored together with its agreement, so a server restored to the
  state right before it is noticed too, and the next merge asks.
- Sync is confirmed (realtime and automatic pushes enabled) only after a successful snapshot
  from start/Connect; an unreachable server or unreadable snapshot confirms nothing. A failed
  startup snapshot keeps the target pending and retries with backoff when the network is
  available; a failed Connect falls back to the previously confirmed target.
- Playlists and settings: while sync is confirmed and the domain is selected, local
  custom-playlist edits (playlist, track and union-source tables are observed) and
  normalization changes push their namespace (≥2 s coalescing) whenever the local export
  differs from that domain's local base; applied remote data is never echoed back. Failed
  pushes retry with backoff, and on socket open; both first fetch a full snapshot and run the
  merge. Playlists merge three-way: only one side changed → that side wins silently; both
  changed → the app always asks.
- `decidePlaylists` (`PlaylistDecision.kt`) is the only place that decides about playlists, for
  start, Connect, Force Pull, notices, uploads and retries. Its comment lists the rules in order:
  equal copies never ask, and copies that differ only in the song counts of combined playlists are
  equal (`samePlaylists`; each device counts those itself, and the agreement keeps each side's own
  signature); an answer counts only for the exact two copies it was given for; a server
  copy equal to the last upload is that upload, even if its confirmation was lost; one changed side
  wins, except that nothing replaces playlists here while a question is unsettled (next point); if both
  changed, the user decides, whatever the occasion and also without pairs. Without an
  agreement, only the first Connect to a server without playlists uploads them unasked.
- A question about playlists, also the one on Connect if it includes them, stays in force until it is
  settled by the next agreement: the user chose the server for exactly the present copies, this device's
  playlists arrived there, or both sides are the same or as agreed before. An open question, Cancel, an
  answer for copies that have changed since and an unconfirmed upload settle nothing. Until then a server
  copy that would replace playlists on this device raises a new question, also if only the server
  changed. The question is saved per account in `sync_app_state_base` as `answer_<target>`: `OPEN` from
  when it comes up, then the answer. So this holds after a restart. A value that cannot be read counts as
  `OPEN`. A reset or restored server clears it with the agreement.
- The decision is made inside the import's Room transaction, but the agreement and the used-up
  answer are written after it has committed. If the app dies in between, the next merge finds equal
  copies or asks; it never takes the old library for an edit. A receipt in Room tells which account the
  last import came from; there is only one, and it is used up by the next sync, also with another account. The one-time pair restore below notes
  its signatures before it commits, for the same reason.
- Every playlist push, also after an explicit choice, first fetches a snapshot and sends its
  version as `expected_version`; without a readable snapshot nothing is sent. On `409` it fetches
  and decides again. If only another namespace changed, an answer stays valid. On Connect to
  an account without data, playlists go first, because every namespace moves the version: after a
  `409` the other namespaces wait too. After any other failure they are sent and synced as usual, and
  only the playlists are tried again. Domains switched off meanwhile are left out; this is checked
  again after the playlists were sent.
- Connect asks when the server has data and any selected domain differs. If the queue, settings and
  server addresses it has are this device's own, that is recorded as the agreement and nothing is
  sent. Domains that are switched off are not compared. A custom song in the queue with another web
  address counts as a difference. Playlist data carries no stream addresses, so none are compared there.
- An answer that could not be carried out yet is retried with backoff until the server confirms
  it, under the status "Sync server unavailable. Your choice will be applied when it can be
  reached." The playlists answer and the last unconfirmed upload are saved per account and survive
  a restart. A Connect answer covers all domains and holds back their automatic uploads until it is
  carried out; each domain is ticked off on its own, and playlists that changed since the question get
  one of their own. After a restart the other domains go through the normal startup merge.
- A received copy that Room refuses to store does not count as seen; it is read and applied again
  with backoff. A Force Pull that could not read, store or send everything is repeated too, until it
  worked or the user presses Connect or changes the server. Playback started meanwhile stays.
- An open question pauses playlist sync with the status "Playlist sync paused: confirm in
  Settings". Settings shows its dialog on every tab whenever it is or gets opened, one at a time and a
  question about all domains first; elsewhere the shell's snackbar announces each question once
  (`SyncNotices`). Cancelling saves that too: the same conflict is not raised again, also not after a
  restart, until either copy changes or the user presses Connect or Force Pull. An edit on this device
  while a question is open or dismissed reads the server and decides again; it never uploads by itself
  then.
- Every question has an id, used up once it is answered, cancelled or replaced. `resolveConflict` and
  `dismissConflict` ignore any other id, so a late or second click does nothing. A dialog keeps the id
  it was opened with; if the data changed meanwhile, its answer is dropped and the current question
  is shown with a note. "Which playlists do you want to keep?" touches
  playlists only. An emptied server copy always asks. Settings merge the same way,
  without a dialog.
- Cancelling the Connect conflict dialog stops realtime and automatic pushes until the next
  Connect or app start.
- Merge bases (`sync_app_state_base`) are keyed by the server URL plus a SHA-256 of the auth
  token (never the token itself), so a different account or reset server starts without a
  base; a legacy URL-only base is adopted once if the first snapshot still matches it, and
  dropped otherwise. Each domain stores a remote signature (last applied/pushed server payload) and a local
  signature (local export after import or push); the import and base capture share one Room
  transaction. App-state merge base: the queue-content signature (current track, queue,
  shuffle, repeat). Startup
  and realtime pulls push local state instead of applying when the server still holds that
  base but local content differs (playback moved on while the server was unreachable or
  before sync started, e.g. Android Auto). The startup pull never replaces playback that is
  already playing. Content another client changed still applies; explicit pulls and conflict
  resolution always apply the server.
- WebSocket reconnect backs off 1–60 s with jitter and network availability gating; the
  backoff resets only after a socket stays open for 30 s. App-state events first fetch
  `/v1/state/app-state`, with snapshot fallback; an event whose version is lower than the
  cursor (server rollback) fetches the full snapshot. Other namespace events never apply
  snapshot playback; playlist events use the decision above. A notice whose read fails is read
  again after 2 s, doubling to 60 s, and its version counts as seen only after a successful read.
- Imported normalization is persisted and applied; provider URL changes revalidate/refresh
  only the affected provider. Config summaries/errors reach Settings without rerunning startup.

Playlist sync and config exports carry optional `pairs` inside each playlist entry, omitted
when empty; state backups carry one top-level `playlistLinks` list instead.
Queue payloads carry `queue_links` whenever they carry `queue`, including an empty list;
each link includes its index and both song keys, so mismatches are ignored. Song ids must be
JSON strings and indices whole numbers written without fraction, exponent or leading zeros;
other links are dropped. When the current song occurs more than once in the queue (same source
and id), `current_queue_index` gives its position in `queue`. It is part of the queue signature
only then; a `PATCH` sends null otherwise, so that no old value stays on the server. A receiver
uses it only if that entry is the current song, else takes the first match, and changes to
another copy of the playing song with `PlaybackEngine.moveToCopy`, without interrupting it. The
index and the links count entries the receiver cannot read. The backend refuses the move unless it
knows that it plays that song; nothing is changed then, and the received position is ignored too. A
queue with the same songs, links and current copy is never loaded again, only its details are updated
(`updateTracks`). A missing
list from an older sender can preserve links when the queue matches. Older app versions
dropped pairs on import, so once per sync target, before the normal merge or a playlist
upload, the app copies each server pair that is missing locally. Own playlists only get
pairs whose songs they still contain, combined playlists get all; a pair that conflicts
with a local one (second link for a song, or a loop) is skipped. It commits the playlist
transaction before writing the restore mark; unsynced edits remain for merge. Until this has
worked once, no playlist is uploaded, also not for "Keep this device's playlists". The mark
uses the same key as the merge bases, which includes the credential: a new token runs the
restore again and can bring back a pair that was removed locally but not yet uploaded.

### 5.6 State transfer and config import

`LegacyStateTransfer` and `LegacyConfigFiles` share `PlaylistImporter`, preserving
legacy formats, `_import_`/`_cfg_` deterministic remaps (numbered when the file itself has a
playlist with that id, or when the library's copy was edited since its import; importing the same file again updates an unedited copy), canonical integrity encoding,
PBKDF2-HMAC-SHA256 (150,000 iterations, 16-byte salt), AES-256-GCM (12-byte nonce)
and standard Base64. Streams, large JSON and crypto run on IO.

Imports replace children only for imported destination playlists, preserving retained
local children. A song that was already in the destination playlist keeps its local stream
URL and picture address, matched entry by entry, because sync and config files carry no usable ones;
a different public picture in the file replaces the local one. Other Jellyfin/Plex songs
from such a file have no URL and are looked up when they play (§5.3). Connection imports merge without clearing tokens; dry runs write nothing;
REPLACE_ALL and MERGE_PREFER_IMPORT also apply the exported volume/shuffle/repeat through
the playback engine (MERGE_KEEP_LOCAL keeps local playback settings);
empty unions are allowed. Occurrence-aware deterministic ids preserve repeated tracks
and sources. Config export keeps its legacy Json defaults (`explicitNulls=true`,
`encodeDefaults=false`), distinct from AppJson's explicit-null omission.

### 5.7 Startup

`AnyPlayerApplication.onCreate` starts singleton `AppStartup`. `DefaultAppStartup` runs
on IO, awaits engine restore (including legacy queue migration), then restores provider
sessions. `ProcessStartupGate` waits for `ProcessLifecycleOwner` STARTED or actual playback
before constructing `DjController`, importing legacy caches, refreshing provider lists
and starting sync's startup pull/realtime. Thus media-only cold browsing restores locally
without starting DJ/catalog/sync network work. Restore runs every process start; failures
become `StartupStatus` warnings with Retry instead of a second startup path.

## 6. Playback (`:playback`)

### 6.1 Engine contract and reconciliation

`PlaybackEngine` exposes `queue`, `player`, `events`, `changes`, `positionMs` and
`awaitRestored`, plus queue/transport/volume/shuffle/repeat/normalization/pending-break
commands. Relevant mutations accept `ChangeOrigin.USER/SYNC/RESTORE`;
`EngineChange(origin,contentChanged)` carries origin on `changes`, not in `PlayerState`.

`PlayerState` holds status, `playRequested`, current uid, duration, position/time anchor,
volume, normalization, error, disabled reason and `activeBreak: ActiveBreak?`.
`DefaultPlaybackEngine` confines intents to Main.immediate and wakes one conflated
level-triggered reconcile loop. Desired run/play/seek/volume/repeat are compared with
applied backend state; in-flight backend commands are not cancelled. Backend switches
stop the old backend before loading the new one. Player-originated pauses become intent.

Every load/event has a generation `loadId`; `ItemKey.Song(uid)`/`Break(breakId)` identify
items independently of old indices. Stale events are ignored. Each ItemStarted reconciles
again. EXO keeps the current item and at most one upcoming item in its native timeline. When
it leaves a block for a song that a queue change has just moved, the engine loads the song
that comes next now; on Spotify, a song picked on the device is followed. When a pair starts
although an edit had just put other songs in front of it, it plays and those songs follow it.
Songs added while a DJ break plays follow the announced block, in the order added; a song added
just before the break starts drops the break and plays.

While playing, once one of the next 5 songs has an unknown stream, those among the next 25 are
looked up together. `AudioCache` resolves the address on the player's loading thread.

Seeks and repeat one name the song they are for; a backend that has moved on ignores them, and a
seek that was still waiting when its song ended loads the song again at that position. Switching
shuffle on or off during a DJ break leaves the announced block and the songs added after it next, and
the rest of the pass behind them. When Spotify's songs end by themselves, the next player starts only
once Spotify is known to be silent; a command of the user does not wait for that.

Auth gating is inside the engine for UI/session/notification/sync alike; it exposes
`disabledReason` and still allows Next/Previous. Inside a block, Jellyfin/Plex songs whose
provider is not connected are skipped like unplayable ones instead; a block in which no song
can play pauses with the reason, like a single song, also when its songs have no address yet. Restore reads local stores and stays
paused without loading a backend; first Play carries the saved position. Queue content
writes debounce 500 ms by `contentVersion` (an order-only change such as a shuffle toggle
rewrites just `queue_meta`), cursor writes are version-qualified Room
updates, flags/position use player settings (15 s playing checkpoint).

### 6.2 Backends

`PlaybackBackend` exposes events, `load(loadId,run,startIndex,positionMs,playWhenReady)`,
`updateUpcoming(loadId,run,currentKey)`, `seekToItem`, transport, volume, repeat-one,
stop and position/duration accessors. Events identify their load and item key, including
position discontinuities, player-originated play changes, run end and errors.

- `ExoBackend` lazily creates one Main-confined ExoPlayer with audio focus/noisy handling.
  Upcoming timeline edits retain the current item. Song ids use uid, breaks
  `dj-filler:<id>`. Playback/prefetch share cache keys made of source, connection (or the address's
  own sign-in), host and track id, so another server or account never plays the kept bytes; an
  attempt whose connection changed while it was opened fails and is repeated with a new key, and the
  next item is replaced when its address changed. Next-track
  prefetch is bounded. `AudioCache` uses `cacheDir/audio_cache`, LRU 500 MiB and
  StandaloneDatabaseProvider; Jellyfin headers are request-origin-matched.
- `SpotifyBackend` serializes commands/polls with a mutex on
  `Default.limitedParallelism(1)`. It loads native URI runs with offset/position,
  adopts already-correct playing state within 3 s unless the run contains pairs, disables remote shuffle and uses
  repeat track only for ONE. It never appends through Spotify's queue endpoint.
  Polling only runs while a started run is held (adaptive playing/near-end/paused rates).
  Raw progress detects stalls; recovery attempts are bounded. Re-anchors require drift
  >750 ms or state/track change. Relinked ids, settle windows and repeated unknown-id
  observations protect run-end detection.
- Spotify upcoming edits shorten a stop point or debounce a URI-run reload (300 ms).
  The end timer never ends a run itself. It runs to the calculated end and asks the device; 300 ms
  earlier only when a known song that must not play follows in the loaded list. The run ends once the
  device has stopped within 250 ms of the end, was reset from it, has moved past the last song, or
  accepted a pause there; a song that still plays is never ended for having little left. A device
  paused with more left is paused, also in the middle of a run. Without a report a run that was
  shortened is paused at its calculated end, any other 1 s later. A due pause that fails, or a
  status check that fails, is repeated after 1 s, doubling to 30 s, until it works or a user command
  replaces it.
- Seeks and repeat one are kept as requested and sent only after a status check has shown the song
  they are for; when the same song comes twice in a row, only if it is known which copy plays. Else
  they wait for the next report.
  A song past the stop point counts as picked on the device only if it starts earlier than the
  songs in between, each shortened by at most Spotify's longest crossfade (12 s), explain; equal ids
  in a row advance copy by copy the same way. A jump back within one of several equal songs is shown as
  the next copy, since Spotify does not tell them apart, but nothing is paused or moved because of
  it until a later report settles it. A pair that Spotify has begun is finished before a song added
  in front of it. With crossfade, a song that an edit has replaced can
  be heard until the next poll. Foreground-only
  Spotify-app launch fallback and pre-resolution before Spotify boundaries live in
  `SpotifyDeviceResolver`/`BackendPreparer`. Normalized source volume is applied to each
  backend; Spotify volume writes debounce 300 ms.

### 6.3 Session and service

`com.anyplayer.android.feature.playback.service.AnyPlayerMediaLibraryService` keeps
legacy intent filters and mediaPlayback foreground type. `SessionPlayer` projects queue/
player flows into SimpleBasePlayer; no decoder or position poll lives in the session.
The session window includes the current track, up to 10 previous tracks and up to 50
upcoming tracks, and slides with the playback cursor. Active DJ audio is its own media
item (`dj-filler:<id>`) with a separate duration. Engine play intent across loading/boundaries
maps to BUFFERING, errors to IDLE + playerError.

Transport, item seeking, shuffle/repeat and set/change-media-items route to the engine;
legacy track-id resolution and same-id-set no-reload behavior remain. Playback resumption
awaits restore up to five seconds. Browse root `root` exposes paged current play-order
queue entries by uid (not a full provider catalog).

Media3's DefaultMediaNotificationProvider uses channel `any_player_playback`, notification
1001 and `ic_notification`. Spotify-only playback retains the foreground service.
Foreground-start denial posts a tap-to-resume notification. Projection clients retain
the 1.5 s last-disconnect auto-pause; a service receiver handles Spotify noisy-audio pause.

## 7. App/UI (`:app`)

Navigation Compose provides Now Playing, Playlists, Search, Settings plus provider/custom
playlist detail routes; Settings contains General, Providers and AI DJ tabs.

| Scope | ViewModel | Main inputs |
|---|---|---|
| Shell | `ShellViewModel` | Startup warnings and Spotify redirects |
| Now Playing | `NowPlayingViewModel` | Engine queue/player, DJ status and songs-away |
| Playlists | `PlaylistsViewModel` | Catalog and custom playlists |
| Provider detail | `ProviderPlaylistViewModel` | Saved source/id, tracks, distinct preference |
| Custom detail | `CustomPlaylistViewModel` | Custom tracks and union source editing |
| Search | `SearchViewModel` | Saved query/source/type and cancellable catalog searches |
| Settings tabs | `GeneralSettingsViewModel`, `ProvidersSettingsViewModel`, `AiDjSettingsViewModel` | Stores, sync/transfer, auth and DJ controller |

Route composables obtain ViewModels and collect with `collectAsStateWithLifecycle`.
Screen components receive state/actions. Queue/track-table models build off-main using
the compute dispatcher; occurrence keys avoid duplicate-track collisions. Search uses
collectLatest for cancellation. Slider drags stay local until completion; a position
belongs to the song or break its drag began on and is dropped when another one plays by then. Only visible
playing position widgets tick; the rest observes event-driven state. Settings document
I/O goes through `SettingsDocuments`, not composable-side stream/crypto work.

### 7.1 Listening history and Your Year

The sync server stores listening history for all devices; the app only keeps an outbox.
`PlayHistory` starts with the application and samples engine state. `PlayTracker` adds up
time spent PLAYING one song (no pauses, seeks, buffering, DJ breaks or filler) and counts
the play at `min(30 s, duration / 2)`. A repeat is the same song going from its end back to
its start: Spotify Connect sends no item event for repeat-one, and sync can replace the
queue (new uids) under a playing song, so neither events nor uids identify a play.

Rows are saved when they count, completed when the song ends, uploaded to `POST /v1/plays`
and deleted once accepted. Only the server's own `bad_request` answer discards a play; other
failures back off and keep it. Artwork URLs are sent for Spotify only, since Plex and
Jellyfin ones can carry tokens; rows saved by older versions are cleaned at upload. `YourYearViewModel` loads `GET /v1/plays/review`, whose
full-screen route hides the shell's bars.

## 8. AI DJ (`:dj`)

### 8.1 Schedule reducer (`:core:model`)

`BreakSchedule` tracks enabled, songsUntilBreak, anchorOrderPos, orderVersion,
failedOnCurrent and targetUid. Events are Enabled, QueueReplaced, CursorMoved,
BreakStarted and GenerationFailed. Queue content version and cursor are separate inputs.
Intervals randomize in [3,5], resetting to three after failure/mismatch. Forward moves
count real songs; order changes/backward jumps re-anchor. A one-song backward bounce
keeps the furthest anchor and ready target.

**songsAway counts intervening real songs**, not index distance: 0 means the next
advance; interval 3 at cursor 0 targets cursor 4. Break plays before targetUid.

### 8.2 Coordinator, delivery and lifecycle

`DefaultDjController` is the nonblocking UI facade; `DjCoordinator` is a singleton
single-thread scheduling actor observing cursor/contentVersion and engine events.
It prepares unique `dj_filler/<breakId>.wav` deliveries. Finished audio is keyed by track
id and passage chunk ids (at most three cached entries); target flip-back can reuse it.
Target changes do not cancel inference; disable/queue replacement do.

The engine plays a pending delivery only on advance into its target, not direct jumps.
During a break the cursor stays on the preceding song; Previous cancels and restarts
that song, Next skips the break. BreakStarted makes delivery active, records passages
asynchronously and schedules ahead. Clearing the pending slot never interrupts active
audio. Active files live until BreakEnded (also skip/previous/replacement); only
never-started files may be deleted on BreakDropped. `DjAudioFiles` enforces ownership
even if a spurious drop follows start. Startup sweeps orphan/legacy ready/staging files.

### 8.3 Generation, voices and passages

- `PassageRepository` uses `/v1/dj-passages` and `/v1/dj-passages/played`, a 30-day
  exclusion and 2500-token budget. Preference state in `dj_passage_repository` uses
  `state_<sha256(base\0token)>` (NUL-separated). Pending receipts cap at **512**, dropping oldest at
  overflow; asynchronous `apply()` on IO can lose the latest receipts on process kill
  (accepted durability tradeoff). Receipt flush never delays lookup.
- `RemoteBreakGenerator` accepts WAV/204 responses from `/v1/dj-breaks` (sending the selected
  `voice_id`), decodes the WAV in memory (integer or float PCM, downmixed to mono), levels it
  with `VoiceProcessor` on Default and writes 16-bit PCM once. There is no on-device generation.
- `VoiceCatalog` lists `/v1/dj-voice-models` ids/names for voice selection; voices are never
  downloaded. Startup deletes `files/dj_models` and `files/dj_tts` left by the removed
  on-device generator.
- `DjDiagnostics` exposes a 200-entry in-memory ring for AI DJ Logs (enable, clear, copy).

## 9. Threading summary

| Work | Execution context |
|---|---|
| Engine intents, ExoPlayer, SessionPlayer, lightweight UI state | Main.immediate/Main |
| Room, preferences/Keystore, files, large JSON/crypto, startup orchestration | IO / Room suspend query executors |
| Network | Asynchronous OkHttp with suspend cancellation; coroutine delay for backoff |
| Dedupe and large UI list transforms | Default / injected compute dispatcher |
| Spotify commands/polls | Default.limitedParallelism(1), serialized by command mutex |
| DJ scheduling | Dedicated single-thread scheduling dispatcher |
| DJ voice DSP | Default; file work switches to IO |

## 10. Legacy problems addressed (traceability)

| Legacy problem | Built replacement |
|---|---|
| Main polling and whole-screen recomposition | Anchored player state, widget-local position ticks (§6–7) |
| Giant shared ViewModel | Screen/tab ViewModels (§7) |
| Divergent source engines / duplicate-id queue bugs | Shared queue, uid occurrences and run planning (§4, §6) |
| Main-thread crypto and encrypted whole-queue rewrites | IO secure stores and Room content/cursor persistence (§5–6) |
| Rust paging/NDK coupling and missing catalog token refresh | Kotlin providers/shared token provider (§5.3) |
| Blob size cap and cache-key mismatch | Normalized caches and shared playback/prefetch keys (§5.1, §6.2) |
| Spotify restore takeover | Local paused restore (§6.1) |
| Sync restart per keystroke and periodic queue pushes | Commit/Connect separation and origin-tagged discrete pushes (§5.5) |
| Import child loss and collapsed duplicates | Shared transactional occurrence-aware importer (§5.6) |
| DJ polling/single-slot file race | Reducer and explicit delivery ownership (§8) |

## 11. Verification

All module JVM suites: `:core:model:test`, `:core:data:testDebugUnitTest`,
`:playback:testDebugUnitTest`, `:dj:testDebugUnitTest`, `:app:testDebugUnitTest`.
They cover queue/planning/schedule/wire parity, provider paging/auth/transfer, backend and
engine reconciliation, DJ lifecycle/voices/passages, sync/startup and ViewModel state.
Instrumented `:core:data:connectedDebugAndroidTest` covers migration 1→2→3, legacy DB
opening, normalized caches and repository/transfer transactions. Instrumented
`:app:connectedDebugAndroidTest` runs on a Hilt test app with the orchestrator (fresh
process and cleared data per test) against real Room, EncryptedSharedPreferences,
ExoPlayer, the Media3 session and Compose UI. All network traffic goes to an in-process
`TestServer` (`app/src/androidTest/.../testing/`): fakes for sync, DJ, Jellyfin, Plex and
Spotify (the hard-coded Spotify hosts are redirected by `TestNetworkModule`), plus silent
WAV audio. Packages: `playback` (session/browser as Android Auto, ExoPlayer advance,
repeat, retry/skip, persistence, legacy migration, startup gate, notification), `sync`
(Android Auto vs sync merge base), `providers` (Jellyfin/Plex connect, playlists, auth
headers on audio, gate, search, credential restore), `spotify` (PKCE linking, token
refresh, catalog, devices, Spotify/Exo run hand-off), `library` (custom/union playlists,
Now Playing, navigation) and `settings` (sync UI flows, realtime, transfer, AI DJ with
remote breaks). CI assembles the debug APK, runs all module unit tests and
`:app:lintDebug`, uploads the APK, and runs `:app:connectedDebugAndroidTest` on API 35
`google_apis` x86_64 emulators split across 4 parallel shards; the `instrumented` job
aggregates the shards into the single required check.

Device validation includes same-signature in-place upgrade, local mock-provider streaming,
queue/transport/notification/session controls, paused process restore and Auto projection.
These are verification procedures, not a claim that every device flow ran in every build.
See README/CONTRIBUTING for exact commands and target selection.

## 12. Design-review amendments (review record)

Accepted design-review decisions are preserved below for traceability (Media3 1.5.1
behavior was reviewed against the jars). Their outcomes are incorporated in §§1–11;
historical pseudocode/wording here is not an exact implementation signature. In
particular, origin travels on EngineChange rather than PlayerState, backend commands
are serialized without requiring a literal channel per backend, and startup resolves
DjController lazily through DefaultAppStartup after the visibility/playback gate.

### 12.1 Queue and planning (§4)
- `QueueState.version` is split: `contentVersion` bumps only when `entries`/`order` change;
  cursor moves do not bump it. Persistence, `QueueUi` rebuilds and sync queue pushes key on
  `contentVersion`; cursor changes are handled separately.
- `QueueOps.replace(s, tracks, startIndex, randomStart, random)`: a random start happens only when
  `randomStart` is true (user-initiated play, `startIndex == 0`, shuffle on, >1 track). Restore and
  sync never randomize.
- `playNext` inserts into **both** `entries` (after the current entry + offset) and `order`
  (after cursor + offset). Only `jumpToUid` is kept (no `jumpToEntry`/`remove`).
- UNPLAYABLE entries are skipped **inside** a run; runs are EXO or SPOTIFY only. Spotify tracks
  whose normalized id is not `[A-Za-z0-9]{22}` are UNPLAYABLE.
- The engine reconciles again on every `ItemStarted`, so EXO runs slide forward (append upcoming
  items, trim history to ≤3 items) — no rebuild gap every 50 tracks.

### 12.2 Engine (§6.1) — level-triggered reconciler
- Every backend `load` carries a monotonically increasing `loadId`; every `BackendEvent` carries
  its `loadId` and identifies items by `uid`/`breakId` (never by index). Events from stale loads
  are dropped; the engine resolves order positions from the current `QueueState`.
- No cancellation of in-flight backend commands. The engine holds
  `desired: Desired(plan, playWhenReady, seekRequest)`; one reconcile loop applies the latest
  desired state; each backend has a serialized command channel and reports `applied` state;
  reconcile compares desired vs applied. Stale results are discarded, not cancelled mid-request.
- Pauses originating from the player (audio-focus loss, becoming noisy) or an external Spotify
  pause are **adopted into intent**, never overridden.
- Switching backends: pause/stop the old one before starting the new one.
- Public engine methods may be called from any thread; they hop to `Dispatchers.Main.immediate`.
  ExoPlayer is created lazily on the first EXO load.
- `PlaybackGate` (legacy "playback disabled" guard): when the current track's provider is not
  connected the engine blocks play/toggle (from UI, session, notification, sync), auto-pauses once
  per track and exposes `PlayerState.disabledReason` ("Playback disabled: … Next/Previous still
  works."). `isSourceConnected` fails open as in legacy.
- `PlayerState` gets an `origin` on mutations exposed via `engine.changes: SharedFlow<Change>`
  (`USER | SYNC | RESTORE`) so sync never pushes SYNC/RESTORE-originated changes.

### 12.3 Spotify backend (§6.2)
- Load is idempotent: if a poll already shows the target track playing within ±3 s, adopt it,
  unless the run contains linked songs (the playing context may continue differently).
- On every load force `PUT shuffle?state=false` when the polled `shuffle_state` is true, and set
  repeat (`track` for ONE, else `off`).
- `updateUpcoming` semantics: if only the run end moved earlier (break inserted / next item is
  EXO), set `stopAfterUid` and pause at the end of that item (end-of-item timer at
  `remaining − 300 ms` if a known later song must not play, which only asks the device) then emit `RunEnded` once it is confirmed (§6.2); if the next item within the loaded
  prefix changed (playNext, shuffle), reload with `{uris, offset: current, position_ms}` debounced
  300 ms; edits beyond the loaded window need nothing. The end-of-item pause is only for a
  boundary with a later song in the loaded list; the list's last song ends by itself, and
  Autoplay that follows is paused before `RunEnded`. Never use `POST me/player/queue`.
- End detection: run index is monotonic during natural playback; a backward mapping is honoured
  only inside the settle window (≤3 s) after an explicit seek/previous/load; polls that don't show
  the expected track are ignored during the settle window; `RunEnded` arms only after
  `is_playing=true` was observed for the current item; match `item.id` or `item.linked_from.id`;
  an unknown id must appear on 2 consecutive polls to count as "outside the run".
- `PlayerState` is re-anchored from polls only on drift > 750 ms, play-state or track change.
- Device launch fallback only while the app is in the foreground; otherwise fail with the legacy
  "No active Spotify Connect device…" message. Pre-resolve the device ~20 s before an EXO→SPOTIFY
  boundary.

### 12.4 Session / service (§6.3)
- `SessionPlayer` reports `STATE_BUFFERING` + `playWhenReady=true` whenever the engine intends to
  play but no backend is producing audio (run boundary, loading), so Media3 keeps the service in
  the foreground. ERROR maps to `STATE_IDLE` + `playerError`; empty queue → `STATE_IDLE`.
- Spotify-only playback intentionally keeps the mediaPlayback foreground service (the poller must
  survive screen-off). `onForegroundServiceStartNotAllowedException` posts a "tap to resume"
  notification. The service is started from `MainActivity.onCreate` and on the first play while in
  the foreground.
- Paged window: playlist window recomputed only when the cursor leaves the middle band or
  `contentVersion` changes; `MediaItemData`/`MediaItem` cached per uid. `handleSeek` dispatches on
  the seek command (NEXT/PREVIOUS → engine.next/previous; SEEK_TO_MEDIA_ITEM → playEntry(uid)).
- A DJ break is exposed as its **own** `MediaItemData(uid = "dj-filler:<id>")` with its own
  duration, inserted before the target song.
- Advertise `COMMAND_SET_MEDIA_ITEM` and `COMMAND_CHANGE_MEDIA_ITEMS`; `handleSetMediaItems`
  resolves uids or legacy track ids (legacy "same id-set → don't reload" rule).
- Implement `onPlaybackResumption` (await restore ≤5 s, return restored queue).
- `DefaultMediaNotificationProvider` configured with channel `any_player_playback`
  ("Any Player Playback"), notification id 1001, small icon `ic_notification`.
- Manifest contracts kept: `<queries>` for `com.spotify.music` and `market` VIEW,
  `networkSecurityConfig`, `allowBackup="false"`, `singleTask`, Auto meta-data + `uses-feature`,
  `versionCode` 2 (legacy is 1). Audio cache stays `cacheDir/audio_cache`, LRU 500 MiB,
  `StandaloneDatabaseProvider`. `ProjectionControllerGuard` is deleted (it was log-only); the
  projection connect/disconnect auto-pause behaviour is kept.

### 12.5 Persistence (§5.1, §5.2, §6.1)
- Room v3 **adds** tables only; `app_cache_entries` and `column_preferences` stay as entities
  (column prefs are written by state import and read by export). A one-shot background
  `LegacyCacheImporter` converts `provider_playlists`, `provider_playlist_tracks_*` and
  `union_playlist_tracks_*` rows into the new cache tables and then deletes those rows (no JSON
  parsing inside `Migration.migrate`).
- Queue tables: `queue_entries(uid INTEGER PK, seq INTEGER, trackJson TEXT)` +
  `queue_meta(id=0 PK, orderUids TEXT, cursorUid INTEGER, contentVersion INTEGER)`. Content is
  written on `contentVersion` change; cursor uid on cursor change; both in Room (cursor never
  points into a different queue). Position/flags stay in `player_settings`.
- Appends use `COALESCE(MAX(position)+1, 0)` (legacy data can have gaps).
- First DB open runs off-main; no destructive fallback.
- `ConnectionStore` writes are single-writer (mutex). Jellyfin user id: legacy installs never
  stored it, so it is resolved lazily on the first Jellyfin call (`/Users`: stored id else first
  user) and persisted as `jellyfinUserId`.
- `LegacyPlaybackStateMigrator`: legacy `currentQueueIndex` is in insertion space; `orderedQueue`
  is mapped to `order` with occurrence-aware matching; the legacy key is removed only after the
  Room commit.

### 12.6 Sync (§5.5)
- Field edits persist on commit (IME done / focus loss, debounced) — DJ features read the persisted
  target/token; the WebSocket restarts only on Connect.
- Commit drafts also when switching settings tabs or leaving Settings; complete an already-started
  preferences write even if the destination's ViewModel is cleared. Persisting a target/token alone
  never redirects automatic pushes or realtime; they retain the last start/Connect account.
- App-state pushes happen only after a non-empty queue has been observed post-restore; never push
  SYNC/RESTORE-origin changes; keep the 3.5 s post-apply suppression as a backstop; keep "apply
  startup pull only if local playback didn't change during the fetch"; never rewind local content
  to a server copy that still equals the persisted merge base.
- Push on discrete events only (track/content/state/shuffle/repeat/volume change, pause and seek
  with exact position) — never periodically. WS events fetch `GET /v1/state/app-state` when only
  `app_state` changed, falling back to `/v1/snapshot?since_version`.
- Local custom-playlist edits (playlist, track and union-source tables) and normalization
  changes push the `playlists` / `settings` namespaces (≥2 s coalescing) while sync is
  confirmed, only when the local export differs from that domain's local base; applied remote
  data is never echoed back. Retries and socket-open checks fetch a full snapshot and merge
  before pushing. Playlists merge three-way (see §5.5): with no base, identical payloads
  establish one and differing payloads ask; an empty remote asks only if it changed since the
  base; a realtime conflict pauses playlist sync with a persistent status and asks in
  Settings (§5.5). Whether local playlists exist is read from the export inside the merge transaction.
- Realtime applies only the event's namespace and never snapshot playback for
  playlist/settings/provider events; an event older than the version cursor, and every socket
  open, fetches the full snapshot so a server rollback is detected. Synced normalization is
  persisted as well as applied to playback. Config import summaries/errors reach Settings'
  transfer status; changed provider URLs are revalidated and catalog refreshed without
  restarting startup.
- Cancelling the Connect conflict dialog stops realtime and automatic pushes until the next
  Connect or app start.
- Startup network work (catalog refresh, sync pull) is gated on the UI reaching STARTED
  (`ProcessLifecycleOwner`) or playback starting; restore steps run for every process start.
- Construct the DJ coordinator only after this gate, because enabled DJ generation performs network
  work immediately.

### 12.7 AI DJ (§8)
- A pending break plays only when the cursor reaches `targetUid` by advance (auto or manual Next)
  from the preceding song; jumps skip it. During a break the cursor stays on the pre-break song;
  `previous()` during a break cancels it and restarts the pre-break song; `next()` skips the break.
- The engine validates `PendingBreak.beforeUid` against `upcoming()`; dropped breaks (target passed,
  queue replaced, disabled) are reported via `EngineEvent.BreakDropped(id)` so the coordinator
  deletes the file.
- After `BreakStarted(id)`, the break is active rather than pending. Clearing/replacing the
  pending slot must not interrupt that audio (the coordinator prepares its next target while
  it plays). An active break releases its delivery with `BreakEnded(id)`, including skip,
  previous and queue replacement; only never-started deliveries use `BreakDropped(id)`.
- Coordinator retains every started delivery until `BreakEnded`, ignoring any spurious `BreakDropped`
  for it. Only never-started deliveries may be deleted on drop.
- Finished audio is kept keyed by track id (+passage chunk ids) so a target flip-back reuses it;
  in-flight generation is cancelled only on disable or queue replace.
- A one-song backward bounce retains the furthest scheduling anchor and ready target. Finished-audio
  cache keeps at most three entries and evicts the matching source copy on `BreakStarted`.
- Breaks are generated only by the sync server; nothing native is loaded or released on device.
- `DjDiagnostics` in-memory ring buffer (200) backs the "AI DJ Logs" panel ("Enable debug
  logging", Clear, Copy).
- Named legacy cleanup: delete `dj_fact_repository` prefs and the on-device `dj_models`/`dj_tts`
  trees; sweep `ready.wav`, `ready-track-id`, `ready-passages.json`, `ready-fact.json`.

### 12.8 Misc
- Normalization uses `Float` math exactly as Rust; parity test over 0..100 for each source.
- Keep legacy import remap suffixes (`_import_`/`_cfg_` + `nameUUIDFromBytes`).
- On cached playlist refresh, delete cached tracks of playlists that disappeared upstream in the
  same transaction; `cached_track_owners` holds owner metadata for both provider and union owners.
