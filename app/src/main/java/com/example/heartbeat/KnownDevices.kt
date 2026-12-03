package com.example.heartbeat

import android.content.Context

/**
 * MRU list of the straps this phone has already connected to, most recent first.
 *
 * Only [MAX] entries are kept — enough to reconnect to whichever known device is in range without
 * turning the preference file into a device history.
 */
class KnownDevices(context: Context) {

    companion object {
        /** How many devices are remembered for auto-connect. */
        const val MAX = 3

        private const val PREFS = "heartbeat_known_devices"
        private const val KEY_LIST = "mru"
        private const val KEY_AUTO = "auto_connect"
        private const val RECORD_SEP = "\n"

        /** A MAC address never contains it, so the name can keep whatever it wants. */
        private const val FIELD_SEP = "|"
    }

    data class Entry(val address: String, val name: String)

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var autoConnectEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO, value).apply()
        }

    fun all(): List<Entry> = prefs.getString(KEY_LIST, "")
        .orEmpty()
        .split(RECORD_SEP)
        .mapNotNull { record ->
            val parts = record.split(FIELD_SEP, limit = 2)
            if (parts.size == 2 && parts[0].isNotBlank()) Entry(parts[0], parts[1]) else null
        }
        .take(MAX)

    /** Moves [address] to the front of the list, dropping whatever falls past [MAX]. */
    fun remember(address: String, name: String) {
        val head = Entry(address, name.replace(RECORD_SEP, " "))
        save((listOf(head) + all().filterNot { it.address == address }).take(MAX))
    }

    fun forget(address: String) = save(all().filterNot { it.address == address })

    /** Position in the MRU list (0 = most recent), or -1 when the device is unknown. */
    fun rankOf(address: String): Int = all().indexOfFirst { it.address == address }

    private fun save(entries: List<Entry>) {
        val encoded = entries.joinToString(RECORD_SEP) { "${it.address}$FIELD_SEP${it.name}" }
        prefs.edit().putString(KEY_LIST, encoded).apply()
    }
}
