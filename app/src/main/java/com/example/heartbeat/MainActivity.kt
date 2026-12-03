package com.example.heartbeat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    /** Permissions the app cannot work without. */
    private val requiredPermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    /** Adds the notification permission, needed only for the background-service notice. */
    private val permissionsToRequest: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requiredPermissions + Manifest.permission.POST_NOTIFICATIONS
        } else {
            requiredPermissions
        }

    private var permissionsGranted = mutableStateOf(false)
    private var overlayGranted = mutableStateOf(false)
    private var batteryExempt = mutableStateOf(true)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permissionsGranted.value = hasRequiredPermissions()
    }

    private val overlayLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        overlayGranted.value = MonitorService.canDrawOverlay(this)
    }

    private fun hasRequiredPermissions() = requiredPermissions.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        permissionsGranted.value = hasRequiredPermissions()
        overlayGranted.value = MonitorService.canDrawOverlay(this)
        batteryExempt.value = isBatteryExempt()

        // Process-wide: the screen coming and going no longer touches the session.
        val monitor = HeartMonitor.get(this)

        enableEdgeToEdge()
        setContent {
            HeartBeatApp(
                monitor = monitor,
                permissionsGranted = permissionsGranted.value,
                onRequestPermissions = {
                    permissionLauncher.launch(permissionsToRequest)
                },
                overlayGranted = overlayGranted.value,
                onRequestOverlay = { requestOverlayPermission() },
                batteryExempt = batteryExempt.value,
                onRequestBatteryExemption = { requestBatteryExemption() }
            )
        }
    }

    private fun isBatteryExempt(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    /**
     * Without this the system (Samsung above all) is free to put the app to sleep in the
     * background — that is what kept cutting sessions short. It also lets the service come back
     * on its own if the process is ever killed.
     */
    private fun requestBatteryExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        runCatching {
            @Suppress("BatteryLife")
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun requestOverlayPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        overlayLauncher.launch(
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
        )
    }

    override fun onStart() {
        super.onStart()
        overlayGranted.value = MonitorService.canDrawOverlay(this)
        batteryExempt.value = isBatteryExempt()
        HeartRateBus.setAppForeground(true)
        HeartMonitor.get(this).ensureService()
        Atualizador.procurar(manual = false)
    }

    override fun onStop() {
        super.onStop()
        HeartRateBus.setAppForeground(false)
    }
}

// --- Color Palette ---
private val DarkBg = Color(0xFF0D0D0F)
private val CardBg = Color(0xFF1A1A2E)
private val ZoneGreen = Color(0xFF00E676)
private val ZoneRed = Color(0xFFFF1744)
private val WarnAmber = Color(0xFFFFAB00)
private val AccentBlue = Color(0xFF448AFF)
private val TextWhite = Color(0xFFF5F5F5)
private val TextGray = Color(0xFF9E9E9E)
private val SurfaceDark = Color(0xFF16213E)

@Composable
fun HeartBeatApp(
    monitor: HeartMonitor,
    permissionsGranted: Boolean,
    onRequestPermissions: () -> Unit,
    overlayGranted: Boolean = false,
    onRequestOverlay: () -> Unit = {},
    batteryExempt: Boolean = true,
    onRequestBatteryExemption: () -> Unit = {}
) {
    val context = LocalContext.current
    val heartRate by monitor.bleManager.heartRate.collectAsState()
    val connectionState by monitor.bleManager.connectionState.collectAsState()
    val devices by monitor.bleManager.discoveredDevices.collectAsState()
    val isScanning by monitor.bleManager.isScanning.collectAsState()
    val minBpm by monitor.minBpm.collectAsState()
    val maxBpm by monitor.maxBpm.collectAsState()
    val isInZone by monitor.isInZone.collectAsState()
    val alertEnabled by monitor.alertEnabled.collectAsState()
    val sessionState by monitor.sessionState.collectAsState()
    val elapsedSeconds by monitor.elapsedSeconds.collectAsState()
    val samples by monitor.samples.collectAsState()
    val stats by monitor.stats.collectAsState()
    val bubbleEnabled by monitor.bubbleEnabled.collectAsState()
    val bridgedPoints by monitor.bridgedPoints.collectAsState()
    val knownDevices by monitor.bleManager.knownDevices.collectAsState()
    val autoConnect by monitor.bleManager.autoConnectEnabled.collectAsState()
    val reconnectSecondsLeft by monitor.bleManager.reconnectSecondsLeft.collectAsState()
    val batteryPercent by monitor.bleManager.batteryPercent.collectAsState()
    val maxHr by monitor.maxHr.collectAsState()
    val updateState by Atualizador.estado.collectAsState()

    val isConnected = connectionState == BleHeartRateManager.ConnectionState.CONNECTED
    val isConnecting = connectionState == BleHeartRateManager.ConnectionState.CONNECTING
    val isReconnecting = connectionState == BleHeartRateManager.ConnectionState.RECONNECTING
    val batteryKnown = (isConnected || isReconnecting) && batteryPercent in 0..100
    val batteryLow = batteryKnown && batteryPercent < BleHeartRateManager.LOW_BATTERY_PERCENT

    // Screen must not sleep while a device is streaming or a session is being recorded.
    KeepScreenOn(isConnected || isReconnecting || sessionState == SessionState.RUNNING)

    // A known strap in range is picked up without the user having to tap anything.
    LaunchedEffect(permissionsGranted, autoConnect, knownDevices.isEmpty()) {
        if (permissionsGranted && autoConnect && knownDevices.isNotEmpty()) {
            monitor.autoScanOnce()
        }
    }

    // Turn the bubble on as soon as the user comes back from the overlay settings screen.
    var pendingBubble by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(overlayGranted, pendingBubble) {
        if (pendingBubble && overlayGranted) {
            pendingBubble = false
            monitor.setBubbleEnabled(true)
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = DarkBg
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp),
            contentPadding = PaddingValues(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Title + strap battery
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp, bottom = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "♥ HeartBeat",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = AccentBlue
                    )
                    if (batteryKnown) {
                        BatteryChip(
                            percent = batteryPercent,
                            modifier = Modifier.align(Alignment.CenterEnd)
                        )
                    }
                }
            }

            // New version published on the server.
            if (updateBannerVersion(updateState) != null) {
                item {
                    UpdateBanner(
                        state = updateState,
                        sessionRunning = sessionState == SessionState.RUNNING,
                        onInstall = { versao -> Atualizador.instalar(context, versao) }
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                }
            }

            // Low strap battery — the warning goes at the very top of the screen.
            if (batteryLow) {
                item {
                    LowBatteryBanner(percent = batteryPercent)
                    Spacer(modifier = Modifier.height(16.dp))
                }
            }

            // Heart Rate Display
            item {
                HeartRateDisplay(
                    heartRate = heartRate,
                    isInZone = isInZone,
                    isConnected = isConnected
                )
                val zone = if (isConnected) heartZone(heartRate, maxHr) else null
                if (zone != null) {
                    Spacer(modifier = Modifier.height(10.dp))
                    ZoneIndicator(zone = zone)
                }
                if (isReconnecting) {
                    Spacer(modifier = Modifier.height(12.dp))
                    ReconnectBanner(secondsLeft = reconnectSecondsLeft)
                }
                Spacer(modifier = Modifier.height(20.dp))
            }

            // Background-sleep exemption, until granted.
            if (!batteryExempt) {
                item {
                    BatteryExemptionCard(onAllow = onRequestBatteryExemption)
                    Spacer(modifier = Modifier.height(16.dp))
                }
            }

            // Session + chart
            item {
                SessionCard(
                    state = sessionState,
                    elapsedSeconds = elapsedSeconds,
                    samples = samples,
                    stats = stats,
                    bridgedPoints = bridgedPoints,
                    isConnected = isConnected,
                    onStart = { monitor.startSession() },
                    onStop = { monitor.stopSession() },
                    onReset = { monitor.resetSession() }
                )
                Spacer(modifier = Modifier.height(16.dp))
            }

            // Zone Configuration
            item {
                ZoneConfig(
                    minBpm = minBpm,
                    maxBpm = maxBpm,
                    onMinChange = { monitor.setMinBpm(it) },
                    onMaxChange = { monitor.setMaxBpm(it) },
                    onPreset = { min, max -> monitor.setRange(min, max) },
                    alertEnabled = alertEnabled,
                    onToggleAlert = { monitor.toggleAlert() },
                    maxHr = maxHr,
                    onMaxHrChange = { monitor.setMaxHr(it) }
                )
                Spacer(modifier = Modifier.height(16.dp))
            }

            // Floating bubble
            item {
                BubbleConfig(
                    enabled = bubbleEnabled,
                    overlayGranted = overlayGranted,
                    onToggle = { wanted ->
                        if (wanted && !overlayGranted) {
                            pendingBubble = true
                            onRequestOverlay()
                        } else {
                            monitor.setBubbleEnabled(wanted)
                        }
                    }
                )
                Spacer(modifier = Modifier.height(16.dp))
            }

            // Parar tudo (sessão, cinta, bolinha e segundo plano)
            if (isConnected || isReconnecting || isConnecting || sessionState == SessionState.RUNNING) {
                item {
                    Button(
                        onClick = { monitor.stopAll() },
                        colors = ButtonDefaults.buttonColors(containerColor = ZoneRed),
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("■ Parar tudo", fontWeight = FontWeight.Bold)
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                }
            }

            // Known devices / auto-connect
            if (knownDevices.isNotEmpty()) {
                item {
                    KnownDevicesCard(
                        entries = knownDevices,
                        autoConnect = autoConnect,
                        onToggleAutoConnect = { monitor.bleManager.setAutoConnectEnabled(it) },
                        onForget = { monitor.bleManager.forgetDevice(it) }
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                }
            }

            // Connection controls
            item {
                if (!permissionsGranted) {
                    Button(
                        onClick = onRequestPermissions,
                        colors = ButtonDefaults.buttonColors(containerColor = AccentBlue),
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Conceder Permissões", fontWeight = FontWeight.SemiBold)
                    }
                } else if (isConnected) {
                    Button(
                        onClick = { monitor.bleManager.disconnect() },
                        colors = ButtonDefaults.buttonColors(containerColor = ZoneRed.copy(alpha = 0.8f)),
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Desconectar", fontWeight = FontWeight.SemiBold)
                    }
                } else if (isReconnecting) {
                    Button(
                        onClick = { monitor.bleManager.disconnect() },
                        colors = ButtonDefaults.buttonColors(containerColor = CardBg),
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Encerrar reconexão", color = TextGray, fontWeight = FontWeight.SemiBold)
                    }
                } else if (isConnecting) {
                    Button(
                        onClick = { },
                        colors = ButtonDefaults.buttonColors(containerColor = CardBg),
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        shape = RoundedCornerShape(12.dp),
                        enabled = false
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            color = AccentBlue,
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Conectando...", color = TextGray)
                    }
                } else {
                    Button(
                        onClick = { monitor.bleManager.startScan() },
                        colors = ButtonDefaults.buttonColors(containerColor = AccentBlue),
                        modifier = Modifier.fillMaxWidth().height(50.dp),
                        shape = RoundedCornerShape(12.dp),
                        enabled = !isScanning
                    ) {
                        if (isScanning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                color = TextWhite,
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Buscando...", fontWeight = FontWeight.SemiBold)
                        } else {
                            Text("Buscar Dispositivos", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            // Device list
            if (!isConnected && !isReconnecting && devices.isNotEmpty()) {
                item {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Dispositivos encontrados:",
                        color = TextGray,
                        fontSize = 14.sp,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }
                items(devices) { device ->
                    DeviceItem(device) {
                        monitor.bleManager.connect(device)
                    }
                }
            }

            // Installed version + manual update check
            item {
                Spacer(modifier = Modifier.height(24.dp))
                UpdateFooter(
                    state = updateState,
                    onCheck = { Atualizador.procurar(manual = true) }
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}

/** Strap battery next to the title; turns red once it drops under the low mark. */
@Composable
fun BatteryChip(percent: Int, modifier: Modifier = Modifier) {
    val low = percent < BleHeartRateManager.LOW_BATTERY_PERCENT
    val color = if (low) ZoneRed else TextGray
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(color.copy(alpha = 0.15f))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = "🔋", fontSize = 12.sp)
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = "$percent%",
            color = color,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

/** Strap battery under [BleHeartRateManager.LOW_BATTERY_PERCENT]: said out loud, at the top. */
@Composable
fun LowBatteryBanner(percent: Int) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = ZoneRed.copy(alpha = 0.15f)),
        shape = RoundedCornerShape(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = "🔋", fontSize = 22.sp)
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Bateria do monitor em $percent%",
                    color = ZoneRed,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Troque ou recarregue a cinta antes que o sinal caia no meio da sessão.",
                    color = TextGray,
                    fontSize = 12.sp
                )
            }
        }
    }
}

/** Countdown shown while the BLE link is down but still inside the tolerance window. */
@Composable
fun ReconnectBanner(secondsLeft: Int) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = WarnAmber.copy(alpha = 0.15f)),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = WarnAmber,
                    strokeWidth = 2.dp
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (secondsLeft > 0) {
                        "Reconectando… ${formatAxisTime(secondsLeft)}"
                    } else {
                        "Procurando a cinta…"
                    },
                    color = WarnAmber,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "A sessão continua. O trecho sem sinal recebe a média entre a última e a próxima leitura.",
                color = TextGray,
                fontSize = 11.sp,
                textAlign = TextAlign.Center
            )
        }
    }
}

/** The MRU straps that get picked up on their own, with a way to drop one. */
@Composable
fun KnownDevicesCard(
    entries: List<KnownDevices.Entry>,
    autoConnect: Boolean,
    onToggleAutoConnect: (Boolean) -> Unit,
    onForget: (String) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Conexão Automática",
                        color = TextWhite,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp
                    )
                    Text(
                        text = if (autoConnect) {
                            "Conecta sozinho ao conhecido mais recente no alcance"
                        } else {
                            "Desligada — conecte manualmente"
                        },
                        color = if (autoConnect) ZoneGreen else TextGray,
                        fontSize = 12.sp
                    )
                }
                Switch(
                    checked = autoConnect,
                    onCheckedChange = onToggleAutoConnect,
                    colors = SwitchDefaults.colors(
                        checkedTrackColor = ZoneGreen.copy(alpha = 0.5f),
                        checkedThumbColor = ZoneGreen
                    )
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            entries.forEachIndexed { index, entry ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${index + 1}.",
                        color = if (index == 0) AccentBlue else TextGray,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = entry.name, color = TextWhite, fontSize = 14.sp)
                        Text(text = entry.address, color = TextGray, fontSize = 11.sp)
                    }
                    Text(
                        text = "ESQUECER",
                        color = ZoneRed.copy(alpha = 0.85f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clickable { onForget(entry.address) }
                            .padding(8.dp)
                    )
                }
            }
        }
    }
}

/** Holds the display awake while [enabled]; released as soon as it flips back to false. */
@Composable
private fun KeepScreenOn(enabled: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, enabled) {
        view.keepScreenOn = enabled
        onDispose { view.keepScreenOn = false }
    }
}

@Composable
fun BubbleConfig(
    enabled: Boolean,
    overlayGranted: Boolean,
    onToggle: (Boolean) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Bolinha Flutuante",
                        color = TextWhite,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp
                    )
                    Text(
                        text = when {
                            enabled && !overlayGranted -> "Ligada, mas falta a permissão de sobreposição"
                            enabled -> "Mostra o BPM sobre outros apps"
                            else -> "Desligada"
                        },
                        color = when {
                            enabled && !overlayGranted -> WarnAmber
                            enabled -> ZoneGreen
                            else -> TextGray
                        },
                        fontSize = 12.sp
                    )
                }
                Switch(
                    checked = enabled,
                    onCheckedChange = onToggle,
                    colors = SwitchDefaults.colors(
                        checkedTrackColor = ZoneGreen.copy(alpha = 0.5f),
                        checkedThumbColor = ZoneGreen
                    )
                )
            }

            if (enabled && !overlayGranted) {
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = { onToggle(true) },
                    colors = ButtonDefaults.buttonColors(containerColor = WarnAmber),
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        text = "Permitir sobreposição",
                        color = DarkBg,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            } else if (enabled) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Aparece enquanto houver um dispositivo conectado e o app estiver fora da tela. Arraste para mover, toque para voltar ao app.",
                    color = TextGray,
                    fontSize = 11.sp
                )
            }
        }
    }
}

@Composable
fun SessionCard(
    state: SessionState,
    elapsedSeconds: Int,
    samples: List<HrSample>,
    stats: SessionStats,
    bridgedPoints: Int,
    isConnected: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onReset: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            // Timer header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Tempo Total",
                    color = TextGray,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = formatDuration(elapsedSeconds),
                    color = if (state == SessionState.RUNNING) TextWhite else TextGray,
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Chart
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(170.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(SurfaceDark),
                contentAlignment = Alignment.Center
            ) {
                if (samples.isEmpty()) {
                    Text(
                        text = when (state) {
                            SessionState.RUNNING -> "Coletando… primeiro ponto em até 15 s"
                            SessionState.FINISHED -> "Nenhuma leitura registrada"
                            SessionState.IDLE -> "Inicie uma sessão para ver o gráfico"
                        },
                        color = TextGray,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 24.dp)
                    )
                } else {
                    HeartRateChart(
                        samples = samples,
                        lineColor = AccentBlue,
                        gridColor = Color(0xFF2A3A5C),
                        labelColor = TextGray,
                        modifier = Modifier.fillMaxSize().padding(8.dp)
                    )
                }
            }

            // Summary
            if (samples.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    SessionStat("MÍN", stats.min)
                    SessionStat("MÉD", stats.avg)
                    SessionStat("MÁX", stats.max)
                }
                if (bridgedPoints > 0) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "$bridgedPoints ponto(s) estimados por média durante queda de sinal",
                        color = WarnAmber,
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Controls
            when (state) {
                SessionState.RUNNING -> {
                    Button(
                        onClick = onStop,
                        colors = ButtonDefaults.buttonColors(containerColor = ZoneRed.copy(alpha = 0.8f)),
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Encerrar Sessão", fontWeight = FontWeight.SemiBold)
                    }
                }
                SessionState.FINISHED -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = onStart,
                            enabled = isConnected,
                            colors = ButtonDefaults.buttonColors(containerColor = ZoneGreen.copy(alpha = 0.85f)),
                            modifier = Modifier.weight(1f).height(46.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("Nova Sessão", fontWeight = FontWeight.SemiBold)
                        }
                        OutlinedButton(
                            onClick = onReset,
                            modifier = Modifier.weight(1f).height(46.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("Descartar", color = TextGray)
                        }
                    }
                }
                SessionState.IDLE -> {
                    Button(
                        onClick = onStart,
                        enabled = isConnected,
                        colors = ButtonDefaults.buttonColors(containerColor = ZoneGreen.copy(alpha = 0.85f)),
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Iniciar Sessão", fontWeight = FontWeight.SemiBold)
                    }
                    if (!isConnected) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Conecte um dispositivo para iniciar",
                            color = TextGray,
                            fontSize = 11.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionStat(label: String, value: Int) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            color = TextGray,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp
        )
        Text(
            text = "$value",
            color = TextWhite,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
fun HeartRateDisplay(heartRate: Int, isInZone: Boolean, isConnected: Boolean) {
    val zoneColor by animateColorAsState(
        targetValue = when {
            !isConnected || heartRate == 0 -> TextGray
            isInZone -> ZoneGreen
            else -> ZoneRed
        },
        animationSpec = tween(500),
        label = "zone_color"
    )

    // Pulsating animation
    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = if (heartRate > 0) 1.08f else 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (heartRate > 0) (60000 / heartRate.coerceAtLeast(40)) else 1000,
                easing = FastOutSlowInEasing
            ),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_scale"
    )

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size((180 * pulseScale).dp)
            .shadow(16.dp, CircleShape)
            .clip(CircleShape)
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        zoneColor.copy(alpha = 0.3f),
                        CardBg
                    )
                )
            )
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = if (heartRate > 0) "$heartRate" else "--",
                fontSize = 64.sp,
                fontWeight = FontWeight.Black,
                color = zoneColor
            )
            Text(
                text = "BPM",
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                color = zoneColor.copy(alpha = 0.7f)
            )
            if (isConnected && heartRate > 0) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (isInZone) "NA ZONA" else "FORA DA ZONA",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = zoneColor,
                    letterSpacing = 2.sp
                )
            }
        }
    }
}

@Composable
fun ZoneConfig(
    minBpm: Int,
    maxBpm: Int,
    onMinChange: (Int) -> Unit,
    onMaxChange: (Int) -> Unit,
    onPreset: (Int, Int) -> Unit,
    alertEnabled: Boolean,
    onToggleAlert: () -> Unit,
    maxHr: Int,
    onMaxHrChange: (Int) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Zona Cardíaca",
                    color = TextWhite,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (alertEnabled) "Alerta ON" else "Alerta OFF",
                        color = if (alertEnabled) ZoneGreen else TextGray,
                        fontSize = 12.sp
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Switch(
                        checked = alertEnabled,
                        onCheckedChange = { onToggleAlert() },
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = ZoneGreen.copy(alpha = 0.5f),
                            checkedThumbColor = ZoneGreen
                        )
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // One-tap target ranges
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "Atalhos", color = TextGray, fontSize = 12.sp)
                RANGE_PRESETS.forEach { (lo, hi) ->
                    PresetChip(
                        text = "$lo–$hi",
                        selected = minBpm == lo && maxBpm == hi,
                        onClick = { onPreset(lo, hi) }
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Min BPM
            Text(text = "Mínimo: $minBpm BPM", color = TextGray, fontSize = 13.sp)
            Slider(
                value = minBpm.toFloat(),
                onValueChange = { onMinChange(it.toInt()) },
                valueRange = 40f..220f,
                colors = SliderDefaults.colors(
                    thumbColor = AccentBlue,
                    activeTrackColor = AccentBlue
                )
            )

            // Max BPM
            Text(text = "Máximo: $maxBpm BPM", color = TextGray, fontSize = 13.sp)
            Slider(
                value = maxBpm.toFloat(),
                onValueChange = { onMaxChange(it.toInt()) },
                valueRange = 40f..220f,
                colors = SliderDefaults.colors(
                    thumbColor = AccentBlue,
                    activeTrackColor = AccentBlue
                )
            )

            Spacer(modifier = Modifier.height(8.dp))
            MaxHrConfig(maxHr = maxHr, onChange = onMaxHrChange)
        }
    }
}

/** Target ranges one tap away, common target ranges. */
private val RANGE_PRESETS = listOf(120 to 125, 125 to 162)

@Composable
private fun PresetChip(text: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text = text,
        color = if (selected) DarkBg else AccentBlue,
        fontSize = 13.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) AccentBlue else AccentBlue.copy(alpha = 0.15f))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp)
    )
}

/** Maximum heart rate the Z1–Z5 bands come from, with where each band starts. */
@Composable
private fun MaxHrConfig(maxHr: Int, onChange: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = "FC máxima: $maxHr BPM", color = TextGray, fontSize = 13.sp)
            Text(
                text = "Base das zonas 1 a 5",
                color = TextGray.copy(alpha = 0.7f),
                fontSize = 11.sp
            )
        }
        StepButton("−") { onChange(maxHr - 1) }
        Spacer(modifier = Modifier.width(8.dp))
        StepButton("+") { onChange(maxHr + 1) }
    }
    Spacer(modifier = Modifier.height(8.dp))
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        HEART_ZONES.forEach { zone ->
            Text(
                text = if (zone.number == 1) {
                    "Z1 <${zoneStartBpm(HEART_ZONES[1], maxHr)}"
                } else {
                    "Z${zone.number} ${zoneStartBpm(zone, maxHr)}+"
                },
                color = zone.color,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun StepButton(label: String, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(SurfaceDark)
            .clickable(onClick = onClick)
    ) {
        Text(text = label, color = TextWhite, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    }
}

/** Small strip under the BPM: the five zone colours, the current one lit, and its name. */
@Composable
fun ZoneIndicator(zone: HeartZone) {
    val color by animateColorAsState(
        targetValue = zone.color,
        animationSpec = tween(400),
        label = "hr_zone"
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HEART_ZONES.forEach { band ->
                val active = band.number == zone.number
                Box(
                    modifier = Modifier
                        .width(18.dp)
                        .height(if (active) 6.dp else 4.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(if (active) band.color else band.color.copy(alpha = 0.25f))
                )
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "ZONA ${zone.number} · ${zone.label}",
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp
        )
    }
}

/** Asks for the battery-optimization exemption that keeps background sessions alive. */
@Composable
fun BatteryExemptionCard(onAllow: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = WarnAmber.copy(alpha = 0.15f)),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
            Text(
                text = "Liberar uso em segundo plano",
                color = WarnAmber,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Sem isso o Android pode fechar o HeartBeat com a tela apagada e cortar a " +
                    "sessão. Toque em Liberar e escolha Permitir.",
                color = TextGray,
                fontSize = 12.sp
            )
            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = onAllow,
                colors = ButtonDefaults.buttonColors(containerColor = WarnAmber),
                modifier = Modifier.fillMaxWidth().height(44.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(text = "Liberar", color = DarkBg, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

/** The version the banner is about, or null when there is nothing to offer. */
private fun updateBannerVersion(state: Atualizador.Estado): Atualizador.Versao? = when (state) {
    is Atualizador.Estado.Disponivel -> state.versao
    is Atualizador.Estado.Baixando -> state.versao
    is Atualizador.Estado.Instalando -> state.versao
    is Atualizador.Estado.Erro -> state.versao
    else -> null
}

/** Top-of-screen offer of the version published on the server, with its progress. */
@Composable
fun UpdateBanner(
    state: Atualizador.Estado,
    sessionRunning: Boolean,
    onInstall: (Atualizador.Versao) -> Unit
) {
    val versao = updateBannerVersion(state) ?: return
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = AccentBlue.copy(alpha = 0.15f)),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
            Text(
                text = "Atualização disponível · versão ${versao.nome}",
                color = AccentBlue,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold
            )
            if (versao.novidades.isNotBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(text = versao.novidades, color = TextGray, fontSize = 12.sp)
            }
            Spacer(modifier = Modifier.height(10.dp))
            when (state) {
                is Atualizador.Estado.Baixando -> {
                    Text(text = "Baixando… ${state.porcento}%", color = TextWhite, fontSize = 13.sp)
                    Spacer(modifier = Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { state.porcento / 100f },
                        color = AccentBlue,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                is Atualizador.Estado.Instalando -> {
                    Text(
                        text = "Instalando… se o Android perguntar, toque em Atualizar.",
                        color = TextWhite,
                        fontSize = 13.sp
                    )
                }
                else -> {
                    if (state is Atualizador.Estado.Erro) {
                        Text(text = state.mensagem, color = WarnAmber, fontSize = 12.sp)
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    Button(
                        onClick = { onInstall(versao) },
                        enabled = !sessionRunning,
                        colors = ButtonDefaults.buttonColors(containerColor = AccentBlue),
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(text = "Atualizar agora", fontWeight = FontWeight.SemiBold)
                    }
                    if (sessionRunning) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Encerre a sessão para atualizar — a atualização fecha o app por alguns segundos.",
                            color = TextGray,
                            fontSize = 11.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
}

/** Installed version and the manual "look for an update" button, at the bottom of the screen. */
@Composable
fun UpdateFooter(state: Atualizador.Estado, onCheck: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "HeartBeat versão ${Atualizador.versaoInstalada}",
            color = TextGray,
            fontSize = 12.sp
        )
        TextButton(
            onClick = onCheck,
            enabled = state !is Atualizador.Estado.Procurando &&
                state !is Atualizador.Estado.Baixando &&
                state !is Atualizador.Estado.Instalando
        ) {
            Text(
                text = if (state is Atualizador.Estado.Procurando) "Procurando…" else "Procurar atualização",
                color = AccentBlue,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
        val note = when {
            state is Atualizador.Estado.EmDia -> "Você já está na versão mais recente."
            state is Atualizador.Estado.Erro && state.versao == null -> state.mensagem
            else -> null
        }
        if (note != null) {
            Text(
                text = note,
                color = if (state is Atualizador.Estado.Erro) WarnAmber else ZoneGreen,
                fontSize = 11.sp,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
fun DeviceItem(device: BleHeartRateManager.BleDevice, onClick: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clickable { onClick() },
        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
        shape = RoundedCornerShape(12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = device.name,
                    color = TextWhite,
                    fontWeight = FontWeight.Medium,
                    fontSize = 15.sp
                )
                Text(
                    text = device.address,
                    color = TextGray,
                    fontSize = 12.sp
                )
            }
            Text(
                text = "CONECTAR",
                color = AccentBlue,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp
            )
        }
    }
}
