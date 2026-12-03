package com.example.heartbeat

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Foreground service that owns everything which has to keep working while the app is not on
 * screen:
 *
 * - keeps the process out of the app freezer (and holds a partial wake lock) so the BLE stream
 *   and the session timer survive a locked screen;
 * - fires the out-of-zone vibration alert — the screen used to do it, which is why the buzz
 *   only landed with the display awake;
 * - shows the ongoing notification with the live reading;
 * - draws the optional floating bubble whenever the activity is off screen.
 *
 * It runs for as long as a device is connected (or reconnecting) or a session is recording.
 * When the system kills the process anyway, START_STICKY brings the service back, and building
 * [HeartMonitor] in [onCreate] restores the saved session and reconnects to the strap.
 */
class MonitorService : Service() {

    companion object {
        private const val TAG = "MonitorService"
        private const val CHANNEL_ID = "heartbeat_bubble"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.example.heartbeat.MONITOR_START"
        const val ACTION_STOP = "com.example.heartbeat.MONITOR_STOP"

        /** Minimum gap between two alert buzzes, so a sustained overshoot does not rattle. */
        private const val VIBRATION_COOLDOWN_MS = 3_000L

        private val WAKE_LOCK_TIMEOUT_MS = TimeUnit.HOURS.toMillis(24)

        fun canDrawOverlay(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

        /**
         * Works from the foreground, or from the background once the app is exempt from battery
         * optimization. Anywhere else the platform refuses; that is swallowed, never a crash.
         */
        fun start(context: Context) {
            val intent = Intent(context, MonitorService::class.java).setAction(ACTION_START)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { Log.w(TAG, "Service start refused", it) }
        }

        /** Brings the existing screen forward instead of building a new one. */
        fun openAppIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        fun stop(context: Context) {
            context.stopService(Intent(context, MonitorService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var windowManager: WindowManager? = null
    private var bubble: TextView? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var started = false

    private var lastVibrationAt = 0L
    private var lastNotificationText: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        // On a system restart this is the first thing to run in the new process.
        HeartMonitor.get(this)

        scope.launch {
            HeartRateBus.state.collect { snapshot ->
                render(snapshot)
                updateNotification(snapshot)
            }
        }

        // Bubble only while the activity is off screen and the user asked for it.
        scope.launch {
            combine(HeartRateBus.bubbleEnabled, HeartRateBus.appForeground) { enabled, foreground ->
                enabled && !foreground
            }.collect { show ->
                if (show) addBubble() else removeBubble()
            }
        }

        // Polled rather than driven by the state flow: a reading that stays out of zone at the
        // exact same BPM emits nothing, and the alert still has to repeat after the cooldown.
        scope.launch {
            while (isActive) {
                maybeVibrate(HeartRateBus.state.value)
                delay(1000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Botão "Parar" da notificação: encerra tudo e não volta sozinho.
        if (intent?.action == ACTION_STOP) {
            removeBubble()
            HeartMonitor.get(this).stopAll()
            stopSelf()
            return START_NOT_STICKY
        }
        // Every delivery (including a system restart) must reach startForeground quickly.
        if (!started) {
            val ok = runCatching { goForeground() }
                .onFailure { Log.w(TAG, "startForeground refused", it) }
                .isSuccess
            if (!ok) {
                // Session and settings are on disk; opening the app picks them back up.
                stopSelf()
                return START_NOT_STICKY
            }
            acquireWakeLock()
            started = true
        }
        return START_STICKY
    }

    override fun onDestroy() {
        removeBubble()
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    // --- Alerting ---

    private fun maybeVibrate(snapshot: HeartRateBus.Snapshot) {
        if (!snapshot.alertEnabled) return
        if (!snapshot.connected || snapshot.bpm <= 0 || snapshot.inZone) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastVibrationAt < VIBRATION_COOLDOWN_MS) return
        lastVibrationAt = now
        VibrationHelper.vibrateAlert(this)
    }

    // --- Wake lock ---

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val manager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HeartBeat:monitor").apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock -> if (lock.isHeld) runCatching { lock.release() } }
        wakeLock = null
    }

    // --- Foreground notification ---

    private fun goForeground() {
        createChannel()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(statusText(HeartRateBus.state.value)),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                0
            }
        )
    }

    private fun statusText(snapshot: HeartRateBus.Snapshot): String {
        val status = when {
            snapshot.reconnecting && snapshot.reconnectSecondsLeft > 0 ->
                "Reconectando… ${formatAxisTime(snapshot.reconnectSecondsLeft)} restantes"
            snapshot.reconnecting -> "Procurando a cinta… a sessão continua"
            snapshot.connected && snapshot.bpm > 0 ->
                "${snapshot.bpm} BPM · ${if (snapshot.inZone) "na zona" else "fora da zona"}"
            snapshot.connected -> "Aguardando leitura…"
            else -> "Sem dispositivo conectado"
        }
        // A strap that is about to die is worth saying even with the app off screen.
        val battery = snapshot.batteryPercent
        return if (battery in 0 until BleHeartRateManager.LOW_BATTERY_PERCENT) {
            "$status · bateria $battery%"
        } else {
            status
        }
    }

    private fun updateNotification(snapshot: HeartRateBus.Snapshot) {
        if (!started) return
        val text = statusText(snapshot)
        if (text == lastNotificationText) return
        lastNotificationText = text
        runCatching {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    private fun buildNotification(text: String) = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_heart_notification)
        .setContentTitle("HeartBeat medindo")
        .setContentText(text)
        .setOngoing(true)
        .setSilent(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setContentIntent(
            PendingIntent.getActivity(
                this,
                0,
                openAppIntent(this),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        )
        .addAction(
            0,
            "Parar",
            PendingIntent.getService(
                this,
                1,
                Intent(this, MonitorService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        )
        .build()

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Monitoramento cardíaco",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Mantém a medição ativa em segundo plano"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    // --- Overlay bubble ---

    private fun addBubble() {
        if (bubble != null || !canDrawOverlay(this)) return

        val size = dp(60f)
        val view = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#F21A1A2E"))
                setStroke(dp(2f), Color.parseColor("#9E9E9E"))
            }
            elevation = dp(8f).toFloat()
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            size,
            size,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12f)
            y = dp(140f)
        }

        view.setOnTouchListener(BubbleTouchListener(params))

        runCatching { windowManager?.addView(view, params) }
            .onSuccess {
                bubble = view
                render(HeartRateBus.state.value)
            }
    }

    private fun removeBubble() {
        hideCloseTarget()
        bubble?.let { view -> runCatching { windowManager?.removeView(view) } }
        bubble = null
    }

    // --- Alvo "X" (arraste a bolinha até ele para parar tudo) ---

    private var closeTarget: TextView? = null

    private fun showCloseTarget() {
        if (closeTarget != null) return
        val size = dp(64f)
        val view = TextView(this).apply {
            text = "✕"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#CCFF1744"))
            }
        }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            size, size, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(48f)
        }
        runCatching { windowManager?.addView(view, params) }.onSuccess { closeTarget = view }
    }

    private fun hideCloseTarget() {
        closeTarget?.let { view -> runCatching { windowManager?.removeView(view) } }
        closeTarget = null
    }

    /** A bolinha está em cima do X? (centro da bolinha perto do centro do X) */
    private fun overCloseTarget(params: WindowManager.LayoutParams, bubbleSize: Int): Boolean {
        val metrics = resources.displayMetrics
        val targetX = metrics.widthPixels / 2
        val targetY = metrics.heightPixels - dp(48f) - dp(32f)
        val cx = params.x + bubbleSize / 2
        val cy = params.y + bubbleSize / 2
        val dx = cx - targetX
        val dy = cy - targetY
        return dx * dx + dy * dy < dp(70f) * dp(70f)
    }

    private fun render(snapshot: HeartRateBus.Snapshot) {
        val view = bubble ?: return
        val live = snapshot.connected && snapshot.bpm > 0
        view.text = if (live) "${snapshot.bpm}" else "--"
        val accent = when {
            snapshot.reconnecting -> Color.parseColor("#FFAB00")
            !live -> Color.parseColor("#9E9E9E")
            snapshot.inZone -> Color.parseColor("#00E676")
            else -> Color.parseColor("#FF1744")
        }
        view.setTextColor(accent)
        (view.background as? GradientDrawable)?.setStroke(dp(2f), accent)
    }

    /** Drag to move; a tap (no real movement) brings the app back to the front. */
    private inner class BubbleTouchListener(
        private val params: WindowManager.LayoutParams
    ) : android.view.View.OnTouchListener {

        private var startX = 0
        private var startY = 0
        private var touchX = 0f
        private var touchY = 0f
        private var dragged = false

        override fun onTouch(v: android.view.View, event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    dragged = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > dp(6f) || abs(dy) > dp(6f)) {
                        dragged = true
                        showCloseTarget()
                    }
                    val metrics = resources.displayMetrics
                    params.x = (startX + dx).coerceIn(0, (metrics.widthPixels - v.width).coerceAtLeast(0))
                    params.y = (startY + dy).coerceIn(0, (metrics.heightPixels - v.height).coerceAtLeast(0))
                    runCatching { windowManager?.updateViewLayout(v, params) }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val soltouNoX = dragged && overCloseTarget(params, v.width)
                    hideCloseTarget()
                    if (soltouNoX) {
                        HeartMonitor.get(this@MonitorService).stopAll()
                        return true
                    }
                    if (!dragged) {
                        v.performClick()
                        runCatching { startActivity(openAppIntent(this@MonitorService)) }
                    }
                    return true
                }
            }
            return false
        }
    }

    private fun dp(value: Float): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            resources.displayMetrics
        ).toInt()
}
