package com.mhy.mobilecam

import android.content.Context

/**
 * Persists the publish target and whether the foreground service should keep streaming.
 *
 * [streamingDesired] uses commit() so a process restart cannot observe a stale flag.
 */
class StreamSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var host: String
        get() = prefs.getString(KEY_HOST, StreamEndpoint.DEFAULT_HOST) ?: StreamEndpoint.DEFAULT_HOST
        set(value) {
            prefs.edit().putString(KEY_HOST, value.trim()).apply()
        }

    var path: String
        get() = prefs.getString(KEY_PATH, StreamEndpoint.DEFAULT_PATH) ?: StreamEndpoint.DEFAULT_PATH
        set(value) {
            prefs.edit().putString(KEY_PATH, value.trim()).apply()
        }

    var user: String
        get() = prefs.getString(KEY_USER, StreamEndpoint.DEFAULT_USER) ?: StreamEndpoint.DEFAULT_USER
        set(value) {
            prefs.edit().putString(KEY_USER, value.trim()).apply()
        }

    var password: String
        get() = prefs.getString(KEY_PASSWORD, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_PASSWORD, value).apply()
        }

    var quality: Quality
        get() = if (prefs.getString(KEY_QUALITY, Quality.P720.name) == Quality.P1080.name) {
            Quality.P1080
        } else {
            Quality.P720
        }
        set(value) {
            prefs.edit().putString(KEY_QUALITY, value.name).apply()
        }

    var rotationDegrees: Int
        get() = prefs.getInt(KEY_ROTATION, 0)
        set(value) {
            prefs.edit().putInt(KEY_ROTATION, value).apply()
        }

    var streamingDesired: Boolean
        get() = prefs.getBoolean(KEY_DESIRED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_DESIRED, value).commit()
        }

    enum class Quality(val width: Int, val height: Int, val bitrateBps: Int) {
        P720(width = 1280, height = 720, bitrateBps = 2_000_000),
        P1080(width = 1920, height = 1080, bitrateBps = 4_000_000),
    }

    private companion object {
        const val PREFS = "mobilecam"
        const val KEY_HOST = "host"
        const val KEY_PATH = "path"
        const val KEY_USER = "user"
        const val KEY_PASSWORD = "password"
        const val KEY_QUALITY = "quality"
        const val KEY_ROTATION = "rotation"
        const val KEY_DESIRED = "streaming_desired"
    }
}
