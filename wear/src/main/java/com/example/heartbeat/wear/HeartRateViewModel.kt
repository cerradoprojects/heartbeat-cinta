package com.example.heartbeat.wear

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class HeartRateViewModel(application: Application) : AndroidViewModel(application) {

    private val _minBpm = MutableStateFlow(120)
    val minBpm: StateFlow<Int> = _minBpm

    private val _maxBpm = MutableStateFlow(150)
    val maxBpm: StateFlow<Int> = _maxBpm

    private val _heartRate = MutableStateFlow(0)
    val heartRate: StateFlow<Int> = _heartRate

    private val _isInZone = MutableStateFlow(true)
    val isInZone: StateFlow<Boolean> = _isInZone

    private val _isMeasuring = MutableStateFlow(false)
    val isMeasuring: StateFlow<Boolean> = _isMeasuring

    // Debounce: only vibrate after 10 seconds continuously out of zone
    private var firstOutOfZoneTimestamp: Long = 0L
    private var hasVibratedForCurrentExit: Boolean = false
    private val debounceMs = 10_000L

    // Cooldown between vibrations
    private var lastVibrationTime = 0L
    private val vibrationCooldownMs = 5000L

    private var hrService: HeartRateService? = null
    private var bound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as HeartRateService.LocalBinder
            hrService = binder.getService()
            bound = true
            observeService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            hrService = null
            bound = false
        }
    }

    init {
        bindService()
    }

    private fun bindService() {
        val intent = Intent(getApplication(), HeartRateService::class.java)
        getApplication<Application>().bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun observeService() {
        val service = hrService ?: return

        viewModelScope.launch {
            service.heartRate.collect { hr ->
                _heartRate.value = hr
            }
        }

        viewModelScope.launch {
            service.isMeasuring.collect { measuring ->
                _isMeasuring.value = measuring
            }
        }

        viewModelScope.launch {
            combine(_heartRate, _minBpm, _maxBpm) { hr, min, max ->
                Pair(hr, hr in min..max)
            }.collect { (hr, inZone) ->
                if (hr > 0) {
                    _isInZone.value = inZone
                    handleZoneCheck(inZone)
                }
            }
        }
    }

    private fun handleZoneCheck(inZone: Boolean) {
        val now = System.currentTimeMillis()

        if (inZone) {
            // Back in zone — reset debounce
            firstOutOfZoneTimestamp = 0L
            hasVibratedForCurrentExit = false
        } else {
            // Out of zone
            if (firstOutOfZoneTimestamp == 0L) {
                // First reading out of zone
                firstOutOfZoneTimestamp = now
            }

            val outOfZoneDuration = now - firstOutOfZoneTimestamp

            if (outOfZoneDuration >= debounceMs) {
                if (!hasVibratedForCurrentExit || (now - lastVibrationTime > vibrationCooldownMs)) {
                    VibrationHelper.vibrateAlert(getApplication())
                    lastVibrationTime = now
                    hasVibratedForCurrentExit = true
                }
            }
        }
    }

    fun startMeasuring() {
        hrService?.startMeasuring()
    }

    fun stopMeasuring() {
        hrService?.stopMeasuring()
        firstOutOfZoneTimestamp = 0L
        hasVibratedForCurrentExit = false
    }

    fun setMinBpm(value: Int) {
        _minBpm.value = value.coerceIn(40, _maxBpm.value - 1)
    }

    fun setMaxBpm(value: Int) {
        _maxBpm.value = value.coerceIn(_minBpm.value + 1, 220)
    }

    override fun onCleared() {
        super.onCleared()
        if (bound) {
            getApplication<Application>().unbindService(serviceConnection)
            bound = false
        }
    }
}
