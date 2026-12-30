# ExoPlayer Playback Profiler

Records one JSON file per playback session from an ExoPlayer instance. The files show startup
time (VST), network chunks, ABR switches, rebuffers, dropped frames, seeks, decoder init, and
ad-break tags, with aggregates. Sessions are written on the device and go elsewhere only through an
upload or live URL (the Gradle plugin sets a `localhost` upload URL by default). Its only runtime
dependency is Media3 ExoPlayer.

## Modules

- `profiler/`: the library (`com.exoplayerprofiler`).
- `demo/`: an app that plays a DASH stream with the profiler attached and has an "Ad break 5 s"
  button for testing ad tags.

## Use from another Gradle project

This Android library is available through JitPack after a Git tag is pushed. Add JitPack to the
consumer project's `settings.gradle.kts` repositories:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}
```

Then add the `profiler` module to the consumer app's `build.gradle.kts`. The dependency version
must match a Git tag in this repository (for example, `v0.2.0`):

```kotlin
dependencies {
    implementation("com.github.vicky-droid.exoplayer-profiler-android:profiler:v0.2.0")
}
```

JitPack builds the tagged source on the first request. See the [JitPack build page](https://jitpack.io/#vicky-droid/exoplayer-profiler-android).

## Zero app code: the Gradle plugin

For debug builds the `com.exoplayerprofiler` plugin installs and attaches the profiler at build time, with
no app code. The app applies the plugin; the plugin adds the library (debuggable and opted-in variants only)
at its own version.

```kotlin
// app/build.gradle.kts
plugins {
    id("com.android.application")
    id("com.exoplayerprofiler") version "<tag>"
}

exoPlayerProfiler {                       // every line optional
    excludeCallers.add("com.acme.player.Thumbnails")   // class, package.* or Class#method: players the profiler skips
    redaction.set(Redaction.RAW)          // default REDACTED; RAW is honoured in debuggable builds only
    enabledBuildTypes.add("staging")      // opt a non-debuggable build type in; release stays untouched
    uploadUrl.set("http://localhost:9091/api/v3/sessions")  // this is the default; "" uploads nothing
    liveUrl.set("ws://localhost:9090/ingest")               // off by default; streams while playing
}
```

**Upload and live streaming.** Each completed session is POSTed to `uploadUrl`. Live events are sent only when
`liveUrl` is set. To reach a server on your computer through the `localhost` URLs, run
`adb reverse tcp:9090 tcp:9090` and `adb reverse tcp:9091 tcp:9091`. The upload is plain HTTP, so the app's
network security configuration must allow cleartext traffic to `localhost`.

One-time `settings.gradle.kts` snippet when the plugin comes from JitPack (it has no plugin-portal marker):

```kotlin
pluginManagement {
    repositories {
        maven { url = uri("https://jitpack.io") }
        google(); mavenCentral(); gradlePluginPortal()
    }
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "com.exoplayerprofiler") {
                useModule("com.github.vicky-droid.exoplayer-profiler-android:gradle-plugin:${requested.version}")
            }
        }
    }
}
```

On JitPack the library coordinate differs from the default, so also set
`exoPlayerProfiler { libraryNotation.set("com.github.vicky-droid.exoplayer-profiler-android:profiler:<tag>") }`.
From a local checkout use `pluginManagement { includeBuild("<path>/gradle-plugin") }` instead (the JitPack
route is not verified yet).

Limits: only players built with `ExoPlayer.Builder.build()` in code that is part of the build are seen
(not dynamic features, prebuilt binaries or reflection; players that `DefaultPreloadManager` builds are seen, because Media3 itself calls `ExoPlayer.Builder.build()` there, but `excludeCallers` cannot tell their caller apart); IMA registrations made
before the first `ExoPlayer.Builder` is constructed are not observed, and neither are ad events that
arrive before the first player is built.

Which player is profiled: the first one built, so that startup is recorded. Another player takes over when it
wants to play (playing, or prepared with `playWhenReady`) and the profiled one does not; its events are
recorded from then on, in a new session. A thumbnail player built first leaves a short session of its own.

Ad listeners: every listener passed to a woven IMA registration is wrapped, including ones that third-party
libraries in the app add (for example an analytics or player library around IMA). Their events are recorded too.
The wrapper calls the original listener first, and each event instance is recorded once.

## Usage

```kotlin
ExoPlayerProfiler.install(context, ProfilerConfig(enabled = BuildConfig.DEBUG))
ExoPlayerProfiler.attach(player)          // when the ExoPlayer is created
ExoPlayerProfiler.markAdBreakStart()      // when an ad break starts (ads not played by this ExoPlayer)
ExoPlayerProfiler.markAdBreakEnd()        // when the ad break ends
ExoPlayerProfiler.reportCustomEvent("button_play")
ExoPlayerProfiler.setSessionAttribute("userTier", "gold") // written to the session header; null removes it
ExoPlayerProfiler.markPlayClick()         // user pressed play: start of the VST measurement
ExoPlayerProfiler.markAuthStart()         // optional: auth timing, part of the VST breakdown
ExoPlayerProfiler.markAuthEnd(durationMs = 120)
ExoPlayerProfiler.markPlaybackRequest("content-42", mapOf("quality" to "hd")) // starts a session; id is hashed by the library
ExoPlayerProfiler.beginSession()          // ends the running session (file written) and starts a new one
ExoPlayerProfiler.addSink(mySink)         // ProfilerSink: onEvent(json), onSessionEnded(id, json); writer thread
ExoPlayerProfiler.removeSink(mySink)
ExoPlayerProfiler.detach()                // before player.release()
ExoPlayerProfiler.setEnabled(false)       // runtime on/off switch; keeps the installed (or plugin) configuration
```

## Output

Files are written to `filesDir/playback_profiler/`:

- `session_<yyyyMMdd_HHmmss>_<id8>.json`: final file, written when the session ends. Keys: `schemaVersion`
  (3), `session` (header with `eventCount`, duration, device, Media3 version, config),
  `events` (sorted by `tMs`), `aggregates`, `hash`. The header also has `attributes`
  (the values from `setSessionAttribute`, `{}` when none).
- `session_<...>.ndjson`: the same header and events, one per line.

Each event has `tMs` (ms since session start), `wallMs`, `thread`, `category`, `event`,
`contentKind` (`CONTENT`, `AD`, or `UNKNOWN`) and `details`.

Old sessions are removed by `ProfilerConfig.retentionSessions` and `retentionBytes`.

## Configuration

See `ProfilerConfig`. The defaults are safe for production. Raw chunk URIs and logcat mirroring
are only enabled with `captureRawLocal = true` in a debuggable build.

`liveUrl` (plugin: `liveUrl = "ws://localhost:9090/ingest"`) streams each session to the local
bridge while it is recorded. It is `ws://` only, uses no extra dependency, and drops events
(counted, never thrown) when the bridge is unreachable. The file and upload output are unaffected.

## Running the tests

```bash
./gradlew :profiler:testDebugUnitTest
./gradlew :demo:installDebug
```

## Production status

- Retention: enforced after every session end (`retentionSessions`, `retentionBytes`).
- Files: written atomically (temporary file, then rename).
- Threading: public methods and player callbacks share one lock.
- Public API: explicit API mode; only four types are public.
- Build: version catalog in `gradle/libs.versions.toml`, pinned Gradle wrapper checksum, CI in
  `.github/workflows/ci.yml`.

Open items are listed in `CHANGELOG.md` under "Known gaps". A public JitPack release requires a
Git tag and a successful JitPack build for that tag.
# exoplayer-profiler
