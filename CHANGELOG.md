# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow
[Semantic Versioning](https://semver.org/).

## [0.2.0] - not yet tagged

Library and Gradle plugin are both 0.2.0. The 0.1.0 library has no build-time entry points, so the
plugin does not work with it.

### Added

- VST ends at the pre-roll's first frame when there is a pre-roll, at the content's first frame otherwise.
  The VST event gains `vstFirstFrameSource`, `prerollDurationMs`, `adToContentDelayMs`, `prerollChunks`
  and `contentChunks`. `chunksToPlay` now counts content media chunks loaded after the VST end (it was
  the event count), and `ad_start` carries `preroll` and `totalAds`.
- Live streaming to the bridge: `ProfilerConfig.liveUrl` and the plugin's `liveUrl` stream each session
  over `ws://` while it is recorded (hello, ordered batches with acks, bye). Dependency-free.
- Entry points for build-time instrumentation, called by the new `com.exoplayerprofiler` Gradle plugin and
  never by app code: `ExoPlayerProfiler.onBuilderContext`, `onPlayerBuilt`, `observeAds`,
  `wrapAdEventListener`, `wrapAdErrorListener`. All are static, fail-safe, and do nothing while the
  profiler is disabled.
- Automatic install, with no app code, in debuggable builds and build types named in `enabledBuildTypes`. Defaults: redacted; the plugin uploads to
  `http://localhost:9091/api/v3/sessions` unless `uploadUrl` is empty;
  the plugin can write `assets/exoplayer_profiler.properties` (`redaction`, `uploadUrl`, `captureLevel`).
  A release build installs nothing unless opted in. An explicit `install` call always wins.
- IMA ad events (client-side and server-side ads) are recorded as `ad_break_start`, `ad_start`,
  `ad_complete`, `ad_skipped`, `ad_break_end` and `ad_error` custom events, and tag the ad break as
  `contentKind = AD`. The IMA SDK is a `compileOnly` dependency; apps without it are unaffected.
- When players are created by code the app does not own, a player is attached as soon as it is built
  if none is attached, so startup, the manifest load and pre-roll ad events are recorded. Another player
  takes over only when it wants to play and the attached one does not. A player that lost its session is
  attached again on the next build or prepare. Without a play click, VST is measured from prepare.
- `ExoPlayerProfiler.setEnabled(Boolean)`: a runtime on/off switch that keeps the installed configuration.
- All `ExoPlayer.Builder` constructors that take a Context supply the context for the automatic install.
- `com.exoplayerprofiler` Gradle plugin (`gradle-plugin/`, an included build). For debuggable variants only
  (or build types named in `enabledBuildTypes`) it weaves the entry points into `ExoPlayer.Builder`, the IMA
  `AdsManager`/`StreamManager`/`AdsLoader` listener registrations and the Media3 IMA builders, adds the
  profiler dependency at the plugin's own version, and writes the optional config asset. Library and plugin
  share one version (`profilerVersion` in `gradle.properties`); a test enforces it. DSL: `enabledBuildTypes`,
  `excludeCallers`, `redaction` (`REDACTED` by default, `RAW` only here), `uploadUrl`, `captureLevel`,
  `libraryNotation`.
- `consumer-rules.pro` keeps the woven entry points for minified variants that opt in.

### Fixed
- An ad that started after a second ads manager had closed the break (an app-prefetched pre-roll before the
  content's own ads) had no `ad_break_start` and was not tagged as ad. A linear ad start now opens a break.
- Crash on IMA CSAI playback: the plugin no longer appends a profiler listener after each app
  listener registration. An app that removes itself from inside IMA's dispatch callback (for
  example on `CONTENT_RESUME_REQUESTED`) threw `ConcurrentModificationException` when IMA's
  iterator reached the appended entry. The plugin now wraps the listener argument of
  `addAdEventListener`/`addAdErrorListener` and of the matching `remove...` calls in place, so
  IMA's listener list keeps exactly one entry per app registration, in the original order, and
  the same wrapper instance is returned for a registration and its removal.
- `removeAdEventListener`/`removeAdErrorListener` work after the profiler is disabled.
- An ad break left open by a switched or released player no longer tags the next events as ad.
- An `Error` raised while selecting a player is recorded instead of reaching playback.
- Lint: opt-in annotations on two `ChunkFormatResolver` functions (`UnsafeOptInUsageError`).
- Session retention: after each session, the oldest session files are deleted to honour
  `ProfilerConfig.retentionSessions` and `retentionBytes`. Open sessions are never deleted.
- Atomic session file writes: files are written to a `.tmp` file and renamed, so a crash or a full
  disk never leaves a truncated session file under its final name.
- Thread safety: public methods and ExoPlayer listener callbacks share one lock.
- Explicit API mode. Only `ExoPlayerProfiler`, `ProfilerConfig`, `CaptureLevel` and `ProfilerSink`
  are public; everything under `internal` is hidden from consumers.
- Public API: `setSessionAttribute`, `markPlayClick`, `markAuthStart`, `markAuthEnd`,
  `markPlaybackRequest`, `beginSession`, `addSink`, `removeSink`, `markAdBreakStart`,
  `markAdBreakEnd`, `reportCustomEvent`.
- Version catalog (`gradle/libs.versions.toml`), pinned Gradle wrapper checksum, and a GitHub
  Actions workflow that runs the unit tests and builds the demo.
- A `release` Maven publication with a sources jar. It is not yet published to a repository.

### Known gaps
- No JitPack release tag has been pushed yet; consumers can resolve the library after a tagged
  build succeeds on JitPack.
- The writer thread is not torn down on `detach()`; it lives for the process.
- In-memory event buffering per session is not capped.

## [0.1.0] - 2026-11-14

### Added
- First standalone release: ExoPlayer session capture to on-device JSON files (schema v3).
