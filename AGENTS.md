# IPTV project guide

## Project overview

IPTV is a single-module Android application for playing user-provided M3U/M3U8 playlists. Users can import playlists from HTTP(S) URLs or local files, browse channel groups, search, mark favorites, refresh sources, and watch HLS, DASH, and progressive HTTP(S) streams. Playlists, channels, favorites, the last selected channel, per-playlist external EPG sources, and optional XMLTV programs persist across launches. When saving a playlist, users confirm EPG usage in a dialog shown only if the parsed playlist declares an EPG URL; enabled guides display current and next programs.

The application ID and Kotlin root package are `ru.alod.iptv`. `MainActivity` is the launcher activity. Navigation contains `Main` and `Player(channelId)` destinations. Playback is foreground-only; Android TV, Picture-in-Picture, background playback, DRM, Ace Stream, UDP multicast, scheduled background EPG updates, and provider-specific APIs are not implemented.

## Technology stack and configuration

- **UI:** Jetpack Compose Material 3, Compose BOM `2026.12.00`; Media3 `PlayerView` is embedded with `AndroidView`.
- **Architecture:** Compose UI, Android `ViewModel`, Kotlin `StateFlow`, repository interface, and manual dependency wiring through `AppContainer`/`IptvApplication`.
- **Navigation:** Navigation 3 `1.2.2` with serializable `NavKey` destinations.
- **Playlist loading:** OkHttp `5.5.1`, Storage Access Framework, and a custom line-oriented M3U parser.
- **Persistence:** Room `2.8.5` using KSP `2.3.16`; KSP is required because AGP 9 built-in Kotlin is incompatible with `kapt`.
- **Playback:** Media3 `1.11.2` ExoPlayer with HLS and DASH modules, with automatic fallback to libVLC `3.7.8` for unsupported audio/video tracks, stream formats, and decoder failures.
- **Images:** Coil 3 `3.7.0` with the OkHttp network module.
- **Build:** Gradle `9.9.4`, Android Gradle Plugin `9.5.3`, Kotlin `2.5.0`, Java 17.
- **Android:** `compileSdk = 37.1`, `targetSdk = 37`, `minSdk = 24`.
- **App version:** `versionCode = 1`, `versionName = "1.0"`.

Versions belong in `gradle/libs.versions.toml`. Repositories are centralized in `settings.gradle.kts`; module build files must not declare repositories.

## Source organization

Production code is under `app/src/main/kotlin/ru/alod/iptv/`:

- `AppContainer.kt` constructs OkHttp, Room, the source loader, parser, repository, stream media item factory, playback media source factory, and lazy libVLC player factory. Native playback uses `DefaultHttpDataSource` with cross-protocol redirects and shares its User-Agent with stream probing and libVLC. `IptvApplication.kt` exposes the container, configures Coil to share its OkHttp client, and allows instrumented tests to substitute an in-memory database.
- `domain/model/` contains playlist/channel models and typed import errors.
- `domain/repository/PlaylistRepository.kt` defines the data contract used by ViewModels and test fakes.
- `data/m3u/M3uParser.kt` parses `#EXTINF`, `tvg-id`, `tvg-name`, `tvg-logo`, `group-title`, `#EXTGRP`, HTTP(S) channel URLs, and EPG header attributes `url-tvg`, `x-tvg-url`, `tvg-url`. Unknown directives are ignored and malformed entries are counted rather than failing the whole import.
- `data/epg/` downloads XMLTV/XMLTV.gz with streaming size limits and parses programs using SAX with external entities disabled. Non-XMLTV root elements are rejected, and the first non-empty title and description are retained for multilingual programs.
- `data/source/` loads URL/file sources with limits and typed errors. URL loads retain the final response URL after redirects so relative embedded EPG addresses resolve against the delivered playlist location. `PlaylistDecoder` supports UTF-8/BOM and Windows-1251 fallback. Maximum playlist size is 10 MiB.
- `data/local/` contains Room entities, DAO, and database. Only the current schema (version 1, including EPG settings, source-owned `programs`, per-playlist `epg_sources` with load status, and explicit channel positions) is exported to `app/schemas/`. Channel positions preserve M3U order independently of retained row IDs. The `programs` primary key includes `sourceKey`, so equal channel/start slots from different sources remain independent. No migrations or destructive fallback are configured before the first publication; intermediate development builds with an older schema must be reinstalled or have their app data cleared.
- `data/DefaultPlaylistRepository.kt` imports and transactionally refreshes playlists. M3U parsing runs on `Dispatchers.Default`. Initial imports request EPG confirmation only when the parsed source declares EPG, without loading the playlist twice. Failed refreshes retain cached channels; matching channels retain their row IDs, stable duplicate-safe keys, favorites, and last selection, with the last selection read inside the refresh transaction and M3U order stored separately. Matching uses key indexes, token-insensitive URL identities retain stream-selecting query parameters, ambiguous normalized matches are deferred, stable-key fallback requires the same normalized stream identity, base-key fallback requires uniqueness across the full old and new lists, and channel deletions are batched below SQLite's bind-parameter limit. External HTTP(S) XMLTV/XMLTV.gz sources belong to individual playlists and are combined with the enabled embedded guide during import refreshes and source changes. Sources load independently: successful sources update their own programs, failed sources retain their cached programs, and each source exposes its failure status. A malformed new embedded EPG address on an enabled playlist is a source failure and retains the previous URL, consent, and cached programs. EPG failures do not cancel channel import. Programs map to channels by `tvg-id`; SQL selects only the current and next program per source for each channel, and these values refresh every minute and after program-table changes without loading the full guide, sampling the clock on every observation signal. Non-overlapping upcoming programs are ordered by start time. For overlapping slots, the embedded source is preferred, followed by external sources in insertion order.
- `ui/main/` contains the playlist/channel screen and its ViewModel. The UI supports multiple saved playlists, groups, search, favorites, import with an EPG confirmation dialog when EPG is present, per-playlist external EPG source management, refresh, deletion, and current/next program labels. New imports select their result; refreshing or changing EPG sources preserves a playlist selected by the user during the operation.
- `ui/player/` owns native and libVLC playback lifecycles and playback UI. Audio/video tracks unsupported by the device, unsupported container/manifest formats, and decoder errors automatically switch from ExoPlayer to `LibVlcPlayer`, whose `SimpleBasePlayer` adapter and embedded `VLCVideoLayout` keep the same Media3 `PlayerView`, controls, video sizing, and lifecycle handling. Network failures and malformed streams retain the native error path, and a libVLC failure does not trigger another fallback. The ViewModel retains the active player across configuration changes, keeps foreground state separate from the user's playback intent, pauses on stop, stops network loading after a five-second background grace period, and releases the player when cleared. Live streams return to the default live position on foreground and recover from `ERROR_CODE_BEHIND_LIVE_WINDOW`; VOD positions and explicit user pauses are preserved. Initialization failures produce a visible playback error with retry, and buffering that stalls for 30 seconds during foreground playback produces a timeout error instead of an endless spinner. Retrying recreates the player and repeats stream probing; restarting through the Media3 controller clears the error and restores lifecycle handling. HLS and DASH MIME types are inferred from URL extensions or extensionless responses before creating the media item; known progressive extensions bypass probing, text responses can be sniffed, and cancellation covers both waiting for a response and blocking body reads. The player offers audio track selection when multiple supported audio tracks are available, using Media3 track overrides for both playback engines. Adaptive audio groups retain every supported bitrate variant in one override, and libVLC reapplies the saved selection when a stopped stream is reopened. The player opens in immersive fullscreen; the application bar and dark system bars follow Media3 controller visibility, controller controls avoid system-bar insets, the screen is kept on only during requested playback, and every error state offers a back action.
- `Navigation.kt` registers both routes; `NavigationKeys.kt` defines their serializable keys.
- `ui/theme/` contains the Material 3 theme. Dynamic color remains available but disabled by default.

Visible strings are in `app/src/main/res/values/strings.xml`. There is no DI framework, background playback service, or separate analytics/network module.

## Build and run commands

Run from the repository root with Java 17 and Android SDK API 37.1. `local.properties` supplies the machine-local SDK path.

```bash
./gradlew :app:assembleDebug
./gradlew :app:installDebug
./gradlew :app:assembleRelease
```

Debug APK output: `app/build/outputs/apk/debug/app-debug.apk`. Devices must run API 24 or newer. Release shrinking is disabled, and release builds use the standard Android debug signing config. No publishing setup or custom Proguard rules file exists.

## Development conventions

- Match surrounding Kotlin style: two-space indentation in application code, trailing commas in multiline calls, and English identifiers/comments.
- Keep feature UI under `ui/<feature>/`, domain contracts under `domain/`, data implementations under `data/`, and theme code under `ui/theme/`.
- Expose UI state as `StateFlow` and collect it with `collectAsStateWithLifecycle()`.
- Pass repository dependencies through ViewModel constructors. Use `IptvApplication.container` only at the composition/factory boundary.
- Register every `NavKey` destination in `Navigation.kt` and keep navigation keys serializable.
- Use Material 3 and `IPTVTheme`; do not introduce another UI toolkit.
- Do not log playlist or stream URLs: they can contain credentials or access tokens.
- Preserve the old Room cache when a playlist refresh fails. Keep only the final Room schema in `app/schemas/`; do not add migrations unless project requirements change.

## Testing

Local JVM tests cover M3U/EPG metadata parsing, XMLTV dates, multilingual fields, invalid root elements and gzip loading, character decoding, ViewModel state, external EPG source actions, search/filtering, import errors, playlist selection during refresh, and libVLC fallback error classification. Instrumented tests use a custom test `Application` with an in-memory database instead of the production database. They cover Compose interactions and EPG choices, external EPG source management, per-playlist source merging and failure cache preservation, deterministic source priority with different start times, malformed and redirected embedded EPG addresses, current/next labels and the program-start boundary, limited SQL program selection, transactional playlist and EPG refresh with `MockWebServer`, stable channel identity and retained row IDs across duplicate/reorder/token changes, refresh races, real ExoPlayer lifecycle races, adaptive audio overrides, live/VOD background resume, stopped background traffic, playback-error recovery and retry, automatic libVLC fallback, and real libVLC video rendering and audio-selection recovery using a local HLS server with the fixtures in `app/src/androidTest/assets/hls/`.

```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebugAndroidTest
./gradlew :app:connectedDebugAndroidTest
./gradlew :app:lintDebug
```

`connectedDebugAndroidTest` requires a connected device or emulator. After a cold boot of a Play Store emulator, wait for Google app updates and the resulting CPU/memory load to settle before starting tests; the tests use local servers, so the guest network can be disabled temporarily to stop update activity. If a run reports `Starting 0 tests` and `Process crashed`, check `logcat` for `lowmemorykiller` before treating it as an application failure. Do not infer playback verification from JVM tests or successful test-APK compilation. There is no CI workflow, screenshot suite, or coverage configuration.

## Security and data handling

- The manifest requests `INTERNET` and `ACCESS_NETWORK_STATE`; local files use Storage Access Framework and persistable read grants, with no broad storage permission.
- `usesCleartextTraffic="true"` is intentional because many user-provided IPTV sources still use HTTP. HTTPS is preferred. No application credentials are collected.
- Playlist, stream, and enabled EPG URLs, including possible provider tokens, are stored locally in Room to support refresh and playback. `allowBackup` remains enabled, but `iptv.db` and its journal/WAL files are excluded from cloud backup and device-to-device transfer.
- Only user-provided playlists are supported; no channel list is bundled.
- Release obfuscation is not configured. Release APKs are signed with the standard debug key and are not suitable for production distribution.

## Verification status and limitations

- `./gradlew :app:testDebugUnitTest` passes: 29 tests, including conditional EPG confirmation state, external EPG source actions, preserved playlist selection during refresh, libVLC fallback error classification, multilingual XMLTV fields, and the favorites/group filter interaction.
- `ANDROID_SERIAL=<emulator-serial> ./gradlew :app:connectedDebugAndroidTest` passes on `Pixel_10_Pro` emulator: 74 tests, including real local and extensionless HLS playback, HTML and text stream types, avoided progressive probes, response closure when probing is cancelled, player lifecycle races and preserved user pause, stopped background traffic, live-edge and VOD-position resume, visible initialization errors and accessible back navigation, controller recovery, repeated probing on retry, double-retry protection, cancellable probe and stalled-buffering timeouts, synchronized player controls and dark system bars with automatic hiding, EPG confirmation choices and HTML-response cache preservation, external EPG source management, independent per-source updates and failure cache preservation, source statuses, embedded/external merging and deterministic source priority, overlapping source slots and source deletion, duplicate and invalid source URLs, duplicate channel identity across token rotation with preserved stream-selecting query parameters, guarded duplicate stable-key fallback, state isolation when one duplicate is replaced, batched deletion of more than 1,000 channels, earliest non-overlapping next-program selection, immediate EPG observation updates using fresh clock readings, last-channel selection during refresh, limited current/next SQL selection, navigation after returning from the player, preserved M3U channel order, automatic fallback and protection against repeated fallback, real libVLC playback after a native codec error, and real libVLC first-frame rendering with Media3 controls inside `PlayerView`, adaptive audio overrides, and restoration of a non-default libVLC audio track after stop/prepare.
- `./gradlew :app:lintDebug`, `assembleDebug`, and `assembleRelease` pass.
- Manual emulator verification covered URL import, Storage Access Framework file import, search, favorites, process-restart persistence, actual video rendering, landscape configuration change, and background/resume. Additional EPG verification used local M3U and XMLTV.gz files: enabled import displayed current/next programs, while ignored import made no EPG request. After the API 37.1, Compose BOM 2026.12.00, and Coil 3.7.0 update, manual verification also covered HTTP playlist import and refresh, XMLTV loading with current/next labels, and network logo rendering through Coil with the shared OkHttp client.
- Release output is `app/build/outputs/apk/release/app-release.apk`; debug output is `app/build/outputs/apk/debug/app-debug.apk`.
- The build and test commands complete without compiler or Gradle deprecation warnings when run with `--warning-mode all`; the debug lint SARIF report contains no findings.
