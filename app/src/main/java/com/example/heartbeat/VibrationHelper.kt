package com.example.heartbeat

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

object VibrationHelper {

    // Pattern: 0ms delay, 400ms buzz, 200ms pause, 400ms buzz, 200ms pause, 400ms buzz
    private val PATTERN = longArrayOf(0, 400, 200, 400, 200, 400)
    private val AMPLITUDES = intArrayOf(0, 255, 0, 255, 0, 255)

    private fun getVibrator(context: Context): Vibrator {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
            manager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }

    /**
     * Alarm-usage buzz.
     *
     * Without the usage attribute the platform silently drops vibrations coming from an app that
     * is not on screen, which is why the alert used to work only with the display awake. Alarm
     * usage also survives Doze and the default Do Not Disturb profile.
     */
    fun vibrateAlert(context: Context) {
        val vibrator = getVibrator(context)
        if (!vibrator.hasVibrator()) return

        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                vibrator.vibrate(
                    VibrationEffect.createWaveform(PATTERN, AMPLITUDES, -1),
                    VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM)
                )
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                @Suppress("DEPRECATION")
                vibrator.vibrate(
                    VibrationEffect.createWaveform(PATTERN, AMPLITUDES, -1),
                    alarmAudioAttributes()
                )
            }
            else -> {
                @Suppress("DEPRECATION")
                vibrator.vibrate(PATTERN, -1, alarmAudioAttributes())
            }
        }
    }

    private fun alarmAudioAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
}
