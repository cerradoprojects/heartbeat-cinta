package com.example.heartbeat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Process-wide snapshot of the current reading.
 *
 * [HeartMonitor] mirrors what it receives from BLE here and [MonitorService] just observes it.
 * The service owns the vibration alert, which is why the zone verdict and the alert switch travel
 * on the bus too.
 */
object HeartRateBus {

    data class Snapshot(
        val bpm: Int = 0,
        val inZone: Boolean = true,
        val connected: Boolean = false,
        val reconnecting: Boolean = false,
        val reconnectSecondsLeft: Int = 0,
        val alertEnabled: Boolean = true,

        /** Strap battery in percent, or [BleHeartRateManager.BATTERY_UNKNOWN] when not known. */
        val batteryPercent: Int = BleHeartRateManager.BATTERY_UNKNOWN,

        /** A session is recording — past the tolerance window the strap is still chased. */
        val sessionRunning: Boolean = false
    )

    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state

    /** User's floating-bubble preference; the service only draws it while monitoring. */
    private val _bubbleEnabled = MutableStateFlow(false)
    val bubbleEnabled: StateFlow<Boolean> = _bubbleEnabled

    /** True while MainActivity is on screen — the bubble only shows when it is not. */
    private val _appForeground = MutableStateFlow(true)
    val appForeground: StateFlow<Boolean> = _appForeground

    fun publish(snapshot: Snapshot) {
        _state.value = snapshot
    }

    fun setBubbleEnabled(enabled: Boolean) {
        _bubbleEnabled.value = enabled
    }

    fun setAppForeground(foreground: Boolean) {
        _appForeground.value = foreground
    }
}
