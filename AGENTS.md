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
- **Playback:** Media3 `1.11.2` ExoPlayer with HLS and DASH modules, with automatic fallback to libVLC `3.7.8` for unsupported stream formats and decoder failures.
- **Images:** Coil 3 `3.7.0` with the OkHttp network module.
- **Build:** Gradle `9.8.1`, Android Gradle Plugin `9.4.1`, Kotlin `2.5.0`, Java 17.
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
- `data/source/` loads URL/file sources with limits and typed errors. `PlaylistDecoder` supports UTF-8/BOM and Windows-1251 fallback. Maximum playlist size is 10 MiB.
- `data/local/` contains Room entities, DAO, and database. Only the current schema (version 1, including EPG settings, source-owned `programs`, and per-playlist `epg_sources` with load status) is exported to `app/schemas/`. The `programs` primary key includes `sourceKey`, so equal channel/start slots from different sources remain independent. No migrations or destructive fallback are configured before the first publication; intermediate development builds with an older schema must be reinstalled or have their app data cleared.
- `data/DefaultPlaylistRepository.kt` imports and transactionally refreshes playlists. M3U parsing runs on `Dispatchers.Default`. Initial imports request EPG confirmation only when the parsed source declares EPG, without loading the playlist twice. Failed refreshes retain cached channels; favorites and last channel are restored by stable, duplicate-safe keys, with the last selection read inside the refresh transaction. External HTTP(S) XMLTV/XMLTV.gz sources belong to individual playlists and are combined with the enabled embedded guide during import refreshes and source changes. Sources load independently: successful sources update their own programs, failed sources retain their cached programs, and each source exposes its failure status. EPG failures do not cancel channel import. Programs map to channels by `tvg-id`; SQL selects only the current and next program for each channel, and these values refresh every minute without loading the full guide. For overlapping slots, the embedded source is preferred, followed by external sources in insertion order.
- `ui/main/` contains the playlist/channel screen and its ViewModel. The UI supports multiple saved playlists, groups, search, favorites, import with an EPG confirmation dialog when EPG is present, per-playlist external EPG source management, refresh, deletion, and current/next program labels.
- `ui/player/` owns native and libVLC playback lifecycles and playback UI. Unsupported container/manifest formats and decoder errors automatically switch from ExoPlayer to `LibVlcPlayer`, whose `SimpleBasePlayer` adapter and embedded `VLCVideoLayout` keep the same Media3 `PlayerView`, controls, video sizing, and lifecycle handling. Network failures and malformed streams retain the native error path, and a libVLC failure does not trigger another fallback. The ViewModel retains the active player across configuration changes, keeps foreground state separate from the user's playback intent, pauses on stop, stops network loading after a five-second background grace period, and releases the player when cleared. Live streams return to the default live position on foreground and recover from `ERROR_CODE_BEHIND_LIVE_WINDOW`; VOD positions and explicit user pauses are preserved. Initialization failures produce a visible playback error with retry, and buffering that stalls for 30 seconds during foreground playback produces a timeout error instead of an endless spinner. Retrying recreates the player and repeats stream probing; restarting through the Media3 controller clears the error and restores lifecycle handling. HLS and DASH MIME types are inferred from URL extensions or extensionless responses before creating the media item; known progressive extensions bypass probing, text responses can be sniffed, and cancellation covers both waiting for a response and blocking body reads. The player opens in immersive fullscreen; the application bar and dark system bars follow Media3 controller visibility, controller controls avoid system-bar insets, the screen is kept on only during requested playback, and every error state offers a back action.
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

Local JVM tests cover M3U/EPG metadata parsing, XMLTV dates, multilingual fields, invalid root elements and gzip loading, character decoding, ViewModel state, external EPG source actions, search/filtering, import errors, and libVLC fallback error classification. Instrumented tests use a custom test `Application` with an in-memory database instead of the production database. They cover Compose interactions and EPG choices, external EPG source management, per-playlist source merging and failure cache preservation, deterministic source priority, current/next labels and the program-start boundary, limited SQL program selection, transactional playlist and EPG refresh with `MockWebServer`, stable channel identity and refresh races, real ExoPlayer lifecycle races, live/VOD background resume, stopped background traffic, playback-error recovery and retry, automatic libVLC fallback, and real libVLC video rendering using a local HLS server and the small fixture `app/src/androidTest/assets/hls/segment.ts`.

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

- `./gradlew :app:testDebugUnitTest` passes: 28 tests, including conditional EPG confirmation state, external EPG source actions, libVLC fallback error classification, multilingual XMLTV fields, and the favorites/group filter interaction.
- `ANDROID_SERIAL=<emulator-serial> ./gradlew :app:connectedDebugAndroidTest` passes on `Pixel_10_Pro` emulator: 59 tests, including real local and extensionless HLS playback, HTML and text stream types, avoided progressive probes, response closure when probing is cancelled, player lifecycle races and preserved user pause, stopped background traffic, live-edge and VOD-position resume, visible initialization errors and accessible back navigation, controller recovery, repeated probing on retry, double-retry protection, cancellable probe and stalled-buffering timeouts, synchronized player controls and dark system bars with automatic hiding, EPG confirmation choices and HTML-response cache preservation, external EPG source management, independent per-source updates and failure cache preservation, source statuses, embedded/external merging and deterministic source priority, overlapping source slots and source deletion, duplicate and invalid source URLs, duplicate channel identity across token rotation, last-channel selection during refresh, limited current/next SQL selection, navigation after returning from the player, preserved M3U channel order, automatic fallback and protection against repeated fallback, real libVLC playback after a native codec error, and real libVLC first-frame rendering with Media3 controls inside `PlayerView`.
- `./gradlew :app:lintDebug`, `assembleDebug`, and `assembleRelease` pass.
- Manual emulator verification covered URL import, Storage Access Framework file import, search, favorites, process-restart persistence, actual video rendering, landscape configuration change, and background/resume. Additional EPG verification used local M3U and XMLTV.gz files: enabled import displayed current/next programs, while ignored import made no EPG request. After the API 37.1, Compose BOM 2026.12.00, and Coil 3.7.0 update, manual verification also covered HTTP playlist import and refresh, XMLTV loading with current/next labels, and network logo rendering through Coil with the shared OkHttp client.
- Release output is `app/build/outputs/apk/release/app-release.apk`; debug output is `app/build/outputs/apk/debug/app-debug.apk`.
- Kotlin 2.5.0 reports three non-fatal warnings about unused `runCatching` return values in `XmlTvParser.kt`, `MainScreen.kt`, and `MainScreenViewModel.kt`. Compose BOM 2026.12.00 also deprecates the `createAndroidComposeRule` overload used in `NavigationTest.kt` and `MainScreenTest.kt` in favor of the v2 API with `StandardTestDispatcher`, and Material 3 1.5.0 deprecates the `ListItem` overload used in `MainScreen.kt`. Dependency-update warnings reported by lint were left unchanged to avoid unrelated upgrades.
