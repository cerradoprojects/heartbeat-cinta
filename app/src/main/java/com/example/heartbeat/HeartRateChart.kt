package com.example.heartbeat

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.ceil
import kotlin.math.floor

/** Number of gaps between horizontal grid lines (so GRID_STEPS + 1 labels). */
private const val GRID_STEPS = 4

/**
 * Vertical span of the BPM axis, snapped to round numbers so the labels stay readable.
 * The span is forced to a multiple of 20 so every grid label lands on a whole number.
 */
internal fun bpmAxisRange(samples: List<HrSample>): Pair<Int, Int> {
    if (samples.isEmpty()) return 60 to 180
    val minBpm = samples.minOf { it.bpm }
    val maxBpm = samples.maxOf { it.bpm }
    val lo = (floor((minBpm - 5) / 10.0).toInt() * 10).coerceAtLeast(0)
    var hi = ceil((maxBpm + 5) / 10.0).toInt() * 10
    if (hi - lo < 20) hi = lo + 20
    val remainder = (hi - lo) % 20
    if (remainder != 0) hi += 20 - remainder
    return lo to hi
}

/**
 * Line chart of BPM over the elapsed time of a session.
 * One point per sample; the time axis always spans the whole session so far.
 */
@Composable
fun HeartRateChart(
    samples: List<HrSample>,
    lineColor: Color,
    gridColor: Color,
    labelColor: Color,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val labelPaint = remember(density, labelColor) {
        android.graphics.Paint().apply {
            isAntiAlias = true
            color = labelColor.toArgb()
            textSize = with(density) { 10.sp.toPx() }
        }
    }

    Canvas(modifier) {
        val leftPad = 36.dp.toPx()
        val rightPad = 12.dp.toPx()
        val topPad = 8.dp.toPx()
        val bottomPad = 20.dp.toPx()
        val plotLeft = leftPad
        val plotTop = topPad
        val plotWidth = size.width - leftPad - rightPad
        val plotHeight = size.height - topPad - bottomPad
        if (plotWidth <= 0f || plotHeight <= 0f) return@Canvas
        val plotBottom = plotTop + plotHeight
        val plotRight = plotLeft + plotWidth

        val (loBpm, hiBpm) = bpmAxisRange(samples)
        val bpmSpan = (hiBpm - loBpm).toFloat()
        val maxTime = maxOf(
            samples.lastOrNull()?.elapsedSeconds ?: 0,
            HeartMonitor.SAMPLE_INTERVAL_SECONDS
        )

        fun xOf(seconds: Int) = plotLeft + plotWidth * (seconds / maxTime.toFloat())
        fun yOf(bpm: Int) = plotTop + plotHeight * (1f - (bpm - loBpm) / bpmSpan)

        // Horizontal grid + BPM labels
        labelPaint.textAlign = android.graphics.Paint.Align.RIGHT
        for (i in 0..GRID_STEPS) {
            val bpm = loBpm + (hiBpm - loBpm) * i / GRID_STEPS
            val y = yOf(bpm)
            drawLine(
                color = gridColor,
                start = androidx.compose.ui.geometry.Offset(plotLeft, y),
                end = androidx.compose.ui.geometry.Offset(plotRight, y),
                strokeWidth = 1f
            )
            drawContext.canvas.nativeCanvas.drawText(
                bpm.toString(),
                plotLeft - 6.dp.toPx(),
                y + labelPaint.textSize * 0.35f,
                labelPaint
            )
        }

        if (samples.isEmpty()) return@Canvas

        val points = samples.map { androidx.compose.ui.geometry.Offset(xOf(it.elapsedSeconds), yOf(it.bpm)) }

        // Gradient area under the curve
        val fillPath = Path().apply {
            moveTo(points.first().x, plotBottom)
            points.forEach { lineTo(it.x, it.y) }
            lineTo(points.last().x, plotBottom)
            close()
        }
        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                colors = listOf(lineColor.copy(alpha = 0.35f), Color.Transparent),
                startY = plotTop,
                endY = plotBottom
            )
        )

        // The curve itself
        if (points.size > 1) {
            val linePath = Path().apply {
                moveTo(points.first().x, points.first().y)
                points.drop(1).forEach { lineTo(it.x, it.y) }
            }
            drawPath(
                path = linePath,
                color = lineColor,
                style = Stroke(width = 2.dp.toPx())
            )
        }

        // Highlight the latest reading
        drawCircle(color = lineColor, radius = 3.5f.dp.toPx(), center = points.last())

        // Time axis: start, middle, end
        labelPaint.textAlign = android.graphics.Paint.Align.LEFT
        val baseline = plotBottom + 14.dp.toPx()
        drawContext.canvas.nativeCanvas.drawText(formatAxisTime(0), plotLeft, baseline, labelPaint)

        labelPaint.textAlign = android.graphics.Paint.Align.CENTER
        drawContext.canvas.nativeCanvas.drawText(
            formatAxisTime(maxTime / 2),
            plotLeft + plotWidth / 2f,
            baseline,
            labelPaint
        )

        labelPaint.textAlign = android.graphics.Paint.Align.RIGHT
        drawContext.canvas.nativeCanvas.drawText(formatAxisTime(maxTime), plotRight, baseline, labelPaint)
    }
}
