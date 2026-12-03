package com.example.heartbeat

/** One heart rate reading plotted on the session chart. */
data class HrSample(val elapsedSeconds: Int, val bpm: Int)

enum class SessionState {
    /** No session recorded yet. */
    IDLE,

    /** Session running, samples being collected. */
    RUNNING,

    /** Session stopped, summary and chart still on screen. */
    FINISHED
}

data class SessionStats(val min: Int, val avg: Int, val max: Int) {
    companion object {
        val EMPTY = SessionStats(0, 0, 0)

        fun from(samples: List<HrSample>): SessionStats {
            if (samples.isEmpty()) return EMPTY
            val bpms = samples.map { it.bpm }
            return SessionStats(
                min = bpms.min(),
                avg = bpms.sum() / bpms.size,
                max = bpms.max()
            )
        }
    }
}

/** Formats seconds as H:MM:SS, matching the session timer readout. */
fun formatDuration(totalSeconds: Int): String {
    val safe = totalSeconds.coerceAtLeast(0)
    val hours = safe / 3600
    val minutes = (safe % 3600) / 60
    val seconds = safe % 60
    return "%d:%02d:%02d".format(hours, minutes, seconds)
}

/** Short form (M:SS or H:MM:SS) used for the chart's time axis. */
fun formatAxisTime(totalSeconds: Int): String {
    val safe = totalSeconds.coerceAtLeast(0)
    return if (safe >= 3600) formatDuration(safe)
    else "%d:%02d".format(safe / 60, safe % 60)
}
