package com.example.heartbeat.wear

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.material.*

class MainActivity : ComponentActivity() {

    private var permissionsGranted = mutableStateOf(false)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissionsGranted.value = granted
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        permissionsGranted.value = ContextCompat.checkSelfPermission(
            this, Manifest.permission.BODY_SENSORS
        ) == PackageManager.PERMISSION_GRANTED

        setContent {
            WearHeartBeatApp(
                permissionsGranted = permissionsGranted.value,
                onRequestPermission = {
                    permissionLauncher.launch(Manifest.permission.BODY_SENSORS)
                }
            )
        }
    }
}

// --- Color Palette ---
private val DarkBg = Color(0xFF0D0D0F)
private val ZoneGreen = Color(0xFF00E676)
private val ZoneRed = Color(0xFFFF1744)
private val AccentBlue = Color(0xFF448AFF)
private val TextWhite = Color(0xFFF5F5F5)
private val TextGray = Color(0xFF9E9E9E)

@Composable
fun WearHeartBeatApp(
    permissionsGranted: Boolean,
    onRequestPermission: () -> Unit,
    viewModel: HeartRateViewModel = viewModel()
) {
    val heartRate by viewModel.heartRate.collectAsState()
    val minBpm by viewModel.minBpm.collectAsState()
    val maxBpm by viewModel.maxBpm.collectAsState()
    val isInZone by viewModel.isInZone.collectAsState()
    val isMeasuring by viewModel.isMeasuring.collectAsState()

    MaterialTheme {
        Scaffold(
            timeText = { TimeText() }
        ) {
            ScalingLazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .background(DarkBg),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                // Heart Rate Display
                item {
                    WearHeartRateDisplay(
                        heartRate = heartRate,
                        isInZone = isInZone,
                        isMeasuring = isMeasuring
                    )
                }

                // Zone display
                item {
                    Text(
                        text = "Zona: $minBpm – $maxBpm",
                        color = TextGray,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }

                // Min BPM control
                item {
                    ZoneControl(
                        label = "Min",
                        value = minBpm,
                        onDecrease = { viewModel.setMinBpm(minBpm - 5) },
                        onIncrease = { viewModel.setMinBpm(minBpm + 5) }
                    )
                }

                // Max BPM control
                item {
                    ZoneControl(
                        label = "Max",
                        value = maxBpm,
                        onDecrease = { viewModel.setMaxBpm(maxBpm - 5) },
                        onIncrease = { viewModel.setMaxBpm(maxBpm + 5) }
                    )
                }

                // Start/Stop button
                item {
                    Spacer(modifier = Modifier.height(8.dp))
                    if (!permissionsGranted) {
                        CompactChip(
                            onClick = onRequestPermission,
                            label = { Text("Permitir Sensor", fontSize = 12.sp) },
                            colors = ChipDefaults.chipColors(
                                backgroundColor = AccentBlue
                            )
                        )
                    } else {
                        CompactChip(
                            onClick = {
                                if (isMeasuring) viewModel.stopMeasuring()
                                else viewModel.startMeasuring()
                            },
                            label = {
                                Text(
                                    text = if (isMeasuring) "Parar" else "Iniciar",
                                    fontSize = 12.sp
                                )
                            },
                            colors = ChipDefaults.chipColors(
                                backgroundColor = if (isMeasuring) ZoneRed.copy(alpha = 0.8f) else ZoneGreen.copy(alpha = 0.8f)
                            )
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun WearHeartRateDisplay(heartRate: Int, isInZone: Boolean, isMeasuring: Boolean) {
    val zoneColor by animateColorAsState(
        targetValue = when {
            !isMeasuring || heartRate == 0 -> TextGray
            isInZone -> ZoneGreen
            else -> ZoneRed
        },
        animationSpec = tween(500),
        label = "zone_color"
    )

    // Pulse animation
    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = if (heartRate > 0) 1.06f else 1f,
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
            .size((90 * pulseScale).dp)
            .clip(CircleShape)
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        zoneColor.copy(alpha = 0.3f),
                        DarkBg
                    )
                )
            )
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = if (heartRate > 0) "$heartRate" else "--",
                fontSize = 36.sp,
                fontWeight = FontWeight.Black,
                color = zoneColor
            )
            Text(
                text = "BPM",
                fontSize = 10.sp,
                color = zoneColor.copy(alpha = 0.7f)
            )
        }
    }
}

@Composable
fun ZoneControl(
    label: String,
    value: Int,
    onDecrease: () -> Unit,
    onIncrease: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        CompactChip(
            onClick = onDecrease,
            label = { Text("−", fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            colors = ChipDefaults.chipColors(backgroundColor = Color(0xFF1A1A2E))
        )
        Text(
            text = "$label: $value",
            color = TextWhite,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium
        )
        CompactChip(
            onClick = onIncrease,
            label = { Text("+", fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            colors = ChipDefaults.chipColors(backgroundColor = Color(0xFF1A1A2E))
        )
    }
}
