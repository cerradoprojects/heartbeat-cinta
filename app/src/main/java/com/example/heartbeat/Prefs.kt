package com.example.heartbeat

import android.content.Context

/**
 * Small user switches that have to survive a restart.
 *
 * Device memory lives in [KnownDevices] and the session itself in [SessionStore]; this is for
 * everything else.
 */
class Prefs(context: Context) {

    companion object {
        private const val PREFS = "heartbeat_prefs"
        private const val KEY_BUBBLE = "bubble_enabled"
        private const val KEY_MIN = "zone_min"
        private const val KEY_MAX = "zone_max"
        private const val KEY_ALERT = "alert_enabled"
        private const val KEY_MAX_HR = "max_hr"
        private const val KEY_LINK = "link_wanted"

        const val DEFAULT_MIN = 120
        const val DEFAULT_MAX = 150
        const val DEFAULT_MAX_HR = 180
    }

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * Floating bubble is on out of the box — it is the whole point of leaving the app.
     * It still only draws once the overlay permission is granted.
     */
    var bubbleEnabled: Boolean
        get() = prefs.getBoolean(KEY_BUBBLE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_BUBBLE, value).apply()
        }

    var minBpm: Int
        get() = prefs.getInt(KEY_MIN, DEFAULT_MIN)
        set(value) {
            prefs.edit().putInt(KEY_MIN, value).apply()
        }

    var maxBpm: Int
        get() = prefs.getInt(KEY_MAX, DEFAULT_MAX)
        set(value) {
            prefs.edit().putInt(KEY_MAX, value).apply()
        }

    var alertEnabled: Boolean
        get() = prefs.getBoolean(KEY_ALERT, true)
        set(value) {
            prefs.edit().putBoolean(KEY_ALERT, value).apply()
        }

    /** Maximum heart rate the Z1–Z5 bands are computed from. */
    var maxHr: Int
        get() = prefs.getInt(KEY_MAX_HR, DEFAULT_MAX_HR)
        set(value) {
            prefs.edit().putInt(KEY_MAX_HR, value).apply()
        }

    /**
     * True while a strap is connected (or being reconnected) and the user did not ask to drop it.
     * Read once when the process starts: if the system killed the app mid-link, it reconnects.
     */
    var linkWanted: Boolean
        get() = prefs.getBoolean(KEY_LINK, false)
        set(value) {
            prefs.edit().putBoolean(KEY_LINK, value).apply()
        }
}
