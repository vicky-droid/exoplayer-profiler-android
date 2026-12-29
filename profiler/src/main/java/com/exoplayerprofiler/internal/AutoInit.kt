package com.exoplayerprofiler.internal

import android.content.Context
import android.content.pm.ApplicationInfo
import com.exoplayerprofiler.CaptureLevel
import com.exoplayerprofiler.ProfilerConfig
import java.util.Properties

/**
 * Configuration for the no-app-code path (a build-time plugin weaves the hooks, nothing calls
 * `install`). Debuggable builds, and build types the plugin's `enabledBuildTypes` names: any other build
 * never installs, so no listener, thread or file is created. Values come from the optional asset [ASSET_NAME], written by the Gradle plugin from its
 * DSL. Defaults are the safe ones: redacted, nothing uploaded.
 */
internal object AutoInit {

    const val ASSET_NAME = "exoplayer_profiler.properties"
    const val KEY_REDACTION = "redaction"
    const val KEY_UPLOAD_URL = "uploadUrl"
    const val KEY_LIVE_URL = "liveUrl"
    const val KEY_CAPTURE_LEVEL = "captureLevel"
    /** `true` when the plugin instrumented this variant because `enabledBuildTypes` names its build type. */
    const val KEY_OPTED_IN = "optedIn"

    fun isDebuggable(context: Context): Boolean =
        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    /** Reads the plugin-written asset; null when it is absent or unreadable. */
    fun loadProperties(context: Context): Properties? = try {
        context.assets.open(ASSET_NAME).use { Properties().apply { load(it) } }
    } catch (e: Exception) {
        null
    }

    /**
     * The configuration to install, or null when nothing must be installed (not debuggable and not opted in).
     * RAW is honoured only for the exact value `RAW` in a debuggable build; anything else stays redacted.
     */
    fun configFor(debuggable: Boolean, props: Properties?): ProfilerConfig? {
        if (!debuggable && props?.getProperty(KEY_OPTED_IN)?.trim() != "true") return null
        val raw = debuggable && props?.getProperty(KEY_REDACTION)?.trim() == "RAW"
        val upload = props?.getProperty(KEY_UPLOAD_URL)?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        val live = props?.getProperty(KEY_LIVE_URL)?.trim()?.takeIf { it.startsWith("ws://") }
        val level = props?.getProperty(KEY_CAPTURE_LEVEL)?.trim()
            ?.let { name -> CaptureLevel.entries.firstOrNull { it.name == name } }
            ?: CaptureLevel.FULL
        return ProfilerConfig(
            enabled = true,
            captureLevel = level,
            captureRawLocal = raw,
            uploadUrl = upload,
            liveUrl = live,
        )
    }
}
