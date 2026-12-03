package com.example.heartbeat

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Everything the app measures and records, owned by the process instead of the screen.
 *
 * It used to live in a ViewModel, which dies with its activity: tapping the bubble or the
 * notification relaunched the activity, the old ViewModel was cleared, and that dropped the strap,
 * stopped the service and threw the session away. Now the activity only looks at this object.
 *
 * The session and the zone settings are also kept on disk ([SessionStore], [Prefs]); if the
 * system kills the process anyway, the next start — the app opening, or the sticky
 * [MonitorService] coming back — picks the session up where it was and reconnects to the strap.
 */
class HeartMonitor private constructor(context: Context) {

    companion object {
        private const val TAG = "HeartMonitor"

        /** One chart point every 15 s — averaged over the readings in the window. */
        const val SAMPLE_INTERVAL_SECONDS = 15

        /** ~24 h of samples; guards against an unbounded list on a forgotten session. */
        private const val MAX_SAMPLES = 5760

        /**
         * Chart points a dropout may leave pending before they are written off. The tolerance
         * window is the real bound; the two extra slots only absorb a late tick.
         */
        private val MAX_GAP_POINTS =
            BleHeartRateManager.RECONNECT_GRACE_SECONDS / SAMPLE_INTERVAL_SECONDS + 2

        const val MIN_MAX_HR = 120
        const val MAX_MAX_HR = 230

        @Volatile
        private var instance: HeartMonitor? = null

        /** Main thread only. Building the first instance restores whatever was saved. */
        fun get(context: Context): HeartMonitor =
            instance ?: synchronized(this) {
                instance ?: HeartMonitor(context.applicationContext).also {
                    instance = it
                    it.boot()
                }
            }
    }

    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = Prefs(app)
    private val store = SessionStore(app)

    val bleManager = BleHeartRateManager(app)

    private val _minBpm = MutableStateFlow(prefs.minBpm)
    val minBpm: StateFlow<Int> = _minBpm

    private val _maxBpm = MutableStateFlow(prefs.maxBpm)
    val maxBpm: StateFlow<Int> = _maxBpm

    /** Maximum heart rate the Z1–Z5 bands come from; see [heartZone]. */
    private val _maxHr = MutableStateFlow(prefs.maxHr)
    val maxHr: StateFlow<Int> = _maxHr

    private val _isInZone = MutableStateFlow(true)
    val isInZone: StateFlow<Boolean> = _isInZone

    private val _alertEnabled = MutableStateFlow(prefs.alertEnabled)
    val alertEnabled: StateFlow<Boolean> = _alertEnabled

    /**
     * Floating BPM bubble over other apps, drawn by [MonitorService] while the app is hidden.
     * On by default and remembered across restarts — see [Prefs].
     */
    private val _bubbleEnabled = MutableStateFlow(prefs.bubbleEnabled)
    val bubbleEnabled: StateFlow<Boolean> = _bubbleEnabled

    // --- Session ---
    private val _sessionState = MutableStateFlow(SessionState.IDLE)
    val sessionState: StateFlow<SessionState> = _sessionState

    private val _elapsedSeconds = MutableStateFlow(0)
    val elapsedSeconds: StateFlow<Int> = _elapsedSeconds

    private val _samples = MutableStateFlow<List<HrSample>>(emptyList())
    val samples: StateFlow<List<HrSample>> = _samples

    private val _stats = MutableStateFlow(SessionStats.EMPTY)
    val stats: StateFlow<SessionStats> = _stats

    /** Chart points bridged with the average across a dropout, for the session summary. */
    private val _bridgedPoints = MutableStateFlow(0)
    val bridgedPoints: StateFlow<Int> = _bridgedPoints

    private var sessionJob: Job? = null
    private var sessionStartedAt = 0L

    /** The automatic scan for a known strap runs once per process, not once per screen. */
    private var autoScanDone = false

    private fun boot() {
        // Read before anything below overwrites it with the fresh, disconnected state.
        val linkWasWanted = prefs.linkWanted

        // A running session must never lose its strap: past the tolerance window, keep looking.
        bleManager.holdLink = { _sessionState.value == SessionState.RUNNING }

        // The service reads the preference off the bus, so hand it the stored value at once.
        HeartRateBus.setBubbleEnabled(_bubbleEnabled.value)

        restoreSession()

        scope.launch {
            combine(bleManager.heartRate, _minBpm, _maxBpm) { hr, min, max ->
                hr to (hr in min..max)
            }.collect { (hr, inZone) ->
                if (hr > 0) _isInZone.value = inZone
            }
        }

        // Mirror everything MonitorService needs: it owns the alert vibration and the bubble.
        scope.launch {
            combine(
                bleManager.heartRate,
                _isInZone,
                bleManager.connectionState,
                bleManager.reconnectSecondsLeft,
                _alertEnabled
            ) { hr, inZone, state, secondsLeft, alertOn ->
                HeartRateBus.Snapshot(
                    bpm = hr,
                    inZone = inZone,
                    connected = state == BleHeartRateManager.ConnectionState.CONNECTED,
                    reconnecting = state == BleHeartRateManager.ConnectionState.RECONNECTING,
                    reconnectSecondsLeft = secondsLeft,
                    alertEnabled = alertOn
                )
            }.combine(bleManager.batteryPercent) { snapshot, battery ->
                snapshot.copy(batteryPercent = battery)
            }.combine(_sessionState) { snapshot, session ->
                snapshot.copy(sessionRunning = session == SessionState.RUNNING)
            }.collect { snapshot -> HeartRateBus.publish(snapshot) }
        }

        // The foreground service is what keeps the process — and therefore the BLE stream, the
        // session timer and the vibration alert — alive behind a locked screen.
        scope.launch {
            combine(bleManager.connectionState, _sessionState) { connection, session ->
                connection != BleHeartRateManager.ConnectionState.DISCONNECTED ||
                    session == SessionState.RUNNING
            }.distinctUntilChanged().collect { needed ->
                if (needed) MonitorService.start(app) else MonitorService.stop(app)
            }
        }

        // Remembered so a process the system killed mid-link knows to pick the strap back up.
        scope.launch {
            bleManager.connectionState.collect { state ->
                prefs.linkWanted = state != BleHeartRateManager.ConnectionState.DISCONNECTED
            }
        }

        // Same strap, picked back up by address — no scan, no tap.
        if (linkWasWanted || _sessionState.value == SessionState.RUNNING) {
            bleManager.knownDevices.value.firstOrNull()?.let { last ->
                bleManager.resume(last.address, last.name)
            }
        }
    }

    // --- Session ---

    private fun restoreSession() {
        val saved = store.load() ?: return
        Log.d(TAG, "Restoring a ${saved.state} session with ${saved.samples.size} points")
        sessionStartedAt = saved.startedAt
        _samples.value = saved.samples
        _stats.value = SessionStats.from(saved.samples)
        _bridgedPoints.value = saved.bridgedPoints
        when (saved.state) {
            SessionState.RUNNING -> {
                _sessionState.value = SessionState.RUNNING
                runSessionLoop(nextSampleAt = (saved.samples.lastOrNull()?.elapsedSeconds ?: 0) +
                    SAMPLE_INTERVAL_SECONDS)
            }
            SessionState.FINISHED -> {
                _elapsedSeconds.value = saved.finishedElapsed
                _sessionState.value = SessionState.FINISHED
            }
            SessionState.IDLE -> Unit
        }
    }

    fun startSession() {
        if (_sessionState.value == SessionState.RUNNING) return

        sessionJob?.cancel()
        _samples.value = emptyList()
        _stats.value = SessionStats.EMPTY
        _elapsedSeconds.value = 0
        _bridgedPoints.value = 0
        sessionStartedAt = System.currentTimeMillis()
        _sessionState.value = SessionState.RUNNING
        persist()
        runSessionLoop(nextSampleAt = SAMPLE_INTERVAL_SECONDS)
    }

    private fun runSessionLoop(nextSampleAt: Int) {
        sessionJob?.cancel()
        sessionJob = scope.launch {
            var nextAt = nextSampleAt
            var windowSum = 0L
            var windowCount = 0

            /** Last reading seen before the stream went quiet; one half of the bridge average. */
            var bpmBeforeGap = _samples.value.lastOrNull()?.bpm ?: 0

            /** Chart points that fell inside a dropout, waiting for the first reading back. */
            val pendingGap = mutableListOf<Int>()

            while (isActive) {
                _elapsedSeconds.value = elapsedNow()
                delay(1000)
                val elapsed = elapsedNow()
                _elapsedSeconds.value = elapsed

                val bpm = bleManager.heartRate.value
                if (bpm > 0) {
                    if (pendingGap.isNotEmpty()) {
                        // Bridge the dropout with the average of the last reading before it and
                        // the first one after it, so the chart keeps a continuous line.
                        val bridged = if (bpmBeforeGap > 0) (bpmBeforeGap + bpm) / 2 else bpm
                        pendingGap.forEach { at -> addSample(HrSample(at, bridged)) }
                        _bridgedPoints.value += pendingGap.size
                        pendingGap.clear()
                        persist()
                    }
                    windowSum += bpm
                    windowCount++
                    bpmBeforeGap = bpm
                }

                // Emit every window boundary crossed, so a late tick never skips a point.
                while (elapsed >= nextAt) {
                    if (windowCount > 0) {
                        addSample(HrSample(nextAt, (windowSum / windowCount).toInt()))
                        windowSum = 0
                        windowCount = 0
                        persist()
                    } else {
                        pendingGap += nextAt
                        while (pendingGap.size > MAX_GAP_POINTS) pendingGap.removeAt(0)
                    }
                    nextAt += SAMPLE_INTERVAL_SECONDS
                }
            }
        }
    }

    private fun elapsedNow(): Int =
        ((System.currentTimeMillis() - sessionStartedAt) / 1000).toInt().coerceAtLeast(0)

    fun stopSession() {
        sessionJob?.cancel()
        sessionJob = null
        if (_sessionState.value == SessionState.RUNNING) {
            _elapsedSeconds.value = elapsedNow()
            _sessionState.value = SessionState.FINISHED
            // A strap still being chased only for the session is let go within a second, by
            // the reconnect window itself, now that holdLink answers false.
            persist()
        }
    }

    /**
     * Para tudo de uma vez: encerra a sessão (o gráfico fica na tela), solta a cinta, e derruba
     * o serviço de segundo plano com a bolinha e a notificação.
     */
    fun stopAll() {
        stopSession()
        bleManager.stopScan()
        bleManager.disconnect()
        MonitorService.stop(app)
    }

    fun resetSession() {
        sessionJob?.cancel()
        sessionJob = null
        _samples.value = emptyList()
        _stats.value = SessionStats.EMPTY
        _elapsedSeconds.value = 0
        _bridgedPoints.value = 0
        _sessionState.value = SessionState.IDLE
        store.clear()
    }

    private fun addSample(sample: HrSample) {
        val current = _samples.value
        if (current.size >= MAX_SAMPLES) return
        val updated = current + sample
        _samples.value = updated
        _stats.value = SessionStats.from(updated)
    }

    private fun persist() {
        store.save(
            SessionStore.Saved(
                state = _sessionState.value,
                startedAt = sessionStartedAt,
                finishedElapsed = _elapsedSeconds.value,
                bridgedPoints = _bridgedPoints.value,
                samples = _samples.value
            )
        )
    }

    // --- Settings ---

    fun setBubbleEnabled(enabled: Boolean) {
        if (_bubbleEnabled.value == enabled) return
        _bubbleEnabled.value = enabled
        prefs.bubbleEnabled = enabled
        HeartRateBus.setBubbleEnabled(enabled)
    }

    fun setMinBpm(value: Int) {
        _minBpm.value = value.coerceIn(40, _maxBpm.value - 1)
        prefs.minBpm = _minBpm.value
    }

    fun setMaxBpm(value: Int) {
        _maxBpm.value = value.coerceIn(_minBpm.value + 1, 220)
        prefs.maxBpm = _maxBpm.value
    }

    /** Sets both ends of the target range at once (the preset buttons). */
    fun setRange(min: Int, max: Int) {
        val lo = min.coerceIn(40, 219)
        val hi = max.coerceIn(lo + 1, 220)
        _minBpm.value = lo
        _maxBpm.value = hi
        prefs.minBpm = lo
        prefs.maxBpm = hi
    }

    fun setMaxHr(value: Int) {
        _maxHr.value = value.coerceIn(MIN_MAX_HR, MAX_MAX_HR)
        prefs.maxHr = _maxHr.value
    }

    fun toggleAlert() {
        _alertEnabled.value = !_alertEnabled.value
        prefs.alertEnabled = _alertEnabled.value
    }

    /**
     * Starts the service again if it should be running but is not — e.g. the system brought the
     * process back but refused the background start. Called whenever the screen shows up.
     */
    fun ensureService() {
        val needed = bleManager.connectionState.value != BleHeartRateManager.ConnectionState.DISCONNECTED ||
            _sessionState.value == SessionState.RUNNING
        if (needed) MonitorService.start(app)
    }

    /** The one automatic scan for a known strap, done the first time the screen asks for it. */
    fun autoScanOnce() {
        if (autoScanDone) return
        autoScanDone = true
        if (bleManager.connectionState.value != BleHeartRateManager.ConnectionState.DISCONNECTED) return
        bleManager.startScan()
    }
}
