# Any Player Android

Any Player combines Spotify, Jellyfin and Plex in one Android music player. Spotify
playback controls a Spotify Connect device; Jellyfin and Plex audio streams locally
through Media3 ExoPlayer. Mixed queues, shuffle/repeat, custom STANDARD/UNION playlists,
distinct playback, search, sync, state/config import/export, and AI DJ breaks generated
by the sync server share the same playback engine. Background playback exposes notification
controls and Android Auto media browsing.

The integrated v2 app uses Kotlin, Jetpack Compose, Media3, Hilt, Room and Coroutines/Flow.
See [ARCHITECTURE.md](docs/ARCHITECTURE.md) for implementation and compatibility contracts.

With a sync server set, the songs you play on any device are saved there and shown in
**Your Year** (Settings, General): minutes, top songs, artists and genres, and listening
habits. History can be paused or cleared in the same place. Plays made in other apps, such
as Spotify's own, are not included.

## Paired songs

In one of your own or combined playlists, open a song's menu and choose **Play right
after this…**, then pick the song that should follow it. You can link more songs into
a chain. Choose **Unpair** on a linked song to remove its links. Provider playlists
cannot be paired directly; add their songs to a combined playlist instead. Pairing
changes that playlist, not other playlists containing the same songs, and takes effect
the next time you play it.

A pair or chain plays as a block in order. Starting at either song starts the block
from the beginning; shuffle moves whole blocks, skip moves to the next block, and
previous returns to the beginning of the current block from a later song. Repeat one
repeats the whole block. Add to Queue inserts after the current block, and AI DJ breaks
do not interrupt it. Jellyfin and Plex songs in a pair are skipped while that provider is
not connected; if no song of the pair can play, playback pauses as it does for a single
song. Spotify and Jellyfin/Plex use different players, so a mixed pair
may have a short gap.

Desktop plays, shows and syncs pairs, but create and remove them on Android.

Playlists synced from another device or read from a config file carry no stream addresses.
Their Jellyfin and Plex songs play once that provider is connected: the app asks the server
for each song by its id shortly before it plays. A song the server no longer has is skipped.

## What leaves the device

Sync, portable exports and config files hold addresses without tokens or passwords; each device
uses its own connection to play the songs and show their pictures. If Plex is behind a proxy with a
login, enter the address as `https://name:password@host`; the login goes only to that server. If a Plex or Jellyfin server
address arrives this way and is not the server you are signed in to, the app keeps your server; to
use the other one, connect to it in Settings. A private export also holds
the tokens of your music servers, encrypted with your passphrase. Portable files exported by
earlier versions may contain a Plex token: do not share those.

While the AI DJ is on, the app sends the stream addresses of the songs that play, together with their Plex
token or your Jellyfin sign-in, to your own sync server, which fetches them to find where the
vocals start. Switching the AI DJ off also stops a request that is under way. With the AI DJ off, nothing sent to the sync server contains these credentials.

## Module layout

| Module | Responsibility |
|---|---|
| `:core:model` | Pure Kotlin/JVM models, queue operations, run planning, DJ schedule, dedupe and normalization |
| `:core:data` | Repository/store contracts and implementations, Room, provider clients, auth, transfer; sync/startup contracts |
| `:playback` | Playback contract/engine, ExoPlayer and Spotify Connect backends, persistence, media service/session |
| `:dj` | DJ controller/coordinator, passages, sync-server voice catalog and break generation |
| `:app` | Application/Activity, Compose screens and ViewModels, sync/startup implementations and cross-module Hilt wiring |

Dependency versions live in `gradle/libs.versions.toml`; Room schemas in `core/data/schemas`.

## Prerequisites

- JDK 21 (the Gradle daemon toolchain is pinned to 21).
- Android SDK: API 35 platform, build tools 35.0.0 and platform-tools.
- Android 8.0/API 26 or newer to run the app.
- Internet access for initial dependency downloads.

**No Rust toolchain, Cargo, Android NDK or sibling Rust checkout is required.** The app
bundles no native LLM/TTS runtimes: the sync server writes and voices every AI DJ break.

## Local configuration

Create `local.properties` at the repository root (do not commit it):

```properties
sdk.dir=/path/to/Android/Sdk
spotifyClientId=your_spotify_client_id
```

`spotifyClientId` is optional for compilation but required for Spotify sign-in. A Gradle
property overrides it: `-PspotifyClientId=...`. Register the Spotify redirect URI
`anyplayer://spotify-callback` for your client. Spotify playback requires a suitable
Spotify Connect device/account; the app does not decode Spotify audio locally.

## Build and run

```bash
./gradlew :app:assembleDebug
./gradlew :app:installDebug
adb shell am start -n com.anyplayer.android/.MainActivity
```

Select the intended target with `ANDROID_SERIAL` when multiple devices are attached
(and use `adb -s <serial>` for direct adb commands).

APK: `app/build/outputs/apk/debug/app-debug.apk`. `./gradlew :app:assembleRelease` builds an
unsigned, R8-minified and resource-shrunk release APK; app keep rules live in
`app/proguard-rules.pro`.

## Tests and lint

All module unit tests (no device needed):

```bash
./gradlew :core:model:test :core:data:testDebugUnitTest :playback:testDebugUnitTest :dj:testDebugUnitTest :app:testDebugUnitTest
./gradlew --console=plain -q :app:lintDebug
```

Instrumented tests (selected device/emulator required): Room migrations/repositories in
`:core:data`, and end-to-end app tests in `:app` covering playback, Android Auto session,
providers, Spotify, playlists, settings and sync against in-process fake servers:

```bash
./gradlew :core:data:connectedDebugAndroidTest :app:connectedDebugAndroidTest
```

CI runs all five unit-test tasks, assembles debug, uploads the APK, runs app lint, and runs
`:app:connectedDebugAndroidTest` on API 35 emulators across 4 parallel shards.
See [CONTRIBUTING.md](CONTRIBUTING.md) for layering, threading and review conventions.

## Android Auto

The Media3 library service retains its legacy fully qualified name:
`com.anyplayer.android.feature.playback.service.AnyPlayerMediaLibraryService`.
Browse root id is `root`; its playable children are the current queue in play order,
identified by queue-entry uid. It is not a provider/library catalog tree. Validate
projection behavior with Android Auto Desktop Head Unit (DHU) or compatible hardware;
Spotify-only playback also keeps the media playback foreground service alive.

## Existing installs

V2 upgrades in place (`com.anyplayer.android`, versionCode 2), preserving playlists,
provider credentials, sync settings, DJ files and export formats. Room migrates
`any_player.db` to v5 without destructive fallback; the encrypted legacy
queue is migrated once into Room plus plain non-secret playback settings. Restored
playback is paused and does not take over a Spotify device until Play.

Install with the same signing key as the existing app. Do not uninstall or clear app
data to upgrade: those actions remove local data. A signature mismatch requires the
original signing key, not a database reset.
