package com.example.heartbeat

import androidx.compose.ui.graphics.Color

/**
 * The classic five training zones as a share of maximum heart rate:
 * Z1 < 60 %, Z2 60–70 %, Z3 70–80 %, Z4 80–90 %, Z5 ≥ 90 %.
 * Anything below 60 % — warm-up and rest included — reads as Z1.
 */
data class HeartZone(
    val number: Int,
    val label: String,
    val color: Color,

    /** Share of maximum heart rate where the zone starts and ends, in percent. */
    val fromPercent: Int,
    val toPercent: Int
)

val HEART_ZONES = listOf(
    HeartZone(1, "MUITO LEVE", Color(0xFF448AFF), 50, 60),
    HeartZone(2, "LEVE", Color(0xFF00E676), 60, 70),
    HeartZone(3, "MODERADA", Color(0xFFFFEA00), 70, 80),
    HeartZone(4, "INTENSA", Color(0xFFFF9100), 80, 90),
    HeartZone(5, "MÁXIMA", Color(0xFFFF1744), 90, 100)
)

/** Zone the reading falls in, or null without a reading. */
fun heartZone(bpm: Int, maxHr: Int): HeartZone? {
    if (bpm <= 0 || maxHr <= 0) return null
    val percent = bpm * 100f / maxHr
    return HEART_ZONES.lastOrNull { percent >= it.fromPercent } ?: HEART_ZONES.first()
}

/** First BPM of [zone] for the given maximum, rounded the way the zone test rounds. */
fun zoneStartBpm(zone: HeartZone, maxHr: Int): Int =
    kotlin.math.ceil(maxHr * zone.fromPercent / 100f).toInt()
