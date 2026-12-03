package com.example.heartbeat

import android.content.Context
import android.util.Log
import java.io.File

/**
 * The session on disk, so neither the activity going away nor the system killing the process
 * costs the recording. Rewritten whole (temp file + rename) on every change — at one chart point
 * every 15 s that is a few kilobytes at most, and a half-written file can never be read back.
 */
class SessionStore(context: Context) {

    companion object {
        private const val TAG = "SessionStore"
        private const val FILE = "sessao.txt"
    }

    data class Saved(
        val state: SessionState,

        /** Wall-clock start, so the timer keeps counting across a process restart. */
        val startedAt: Long,

        /** Elapsed seconds frozen at the moment the session was stopped. */
        val finishedElapsed: Int,
        val bridgedPoints: Int,
        val samples: List<HrSample>
    )

    private val file = File(context.applicationContext.filesDir, FILE)

    fun load(): Saved? = runCatching {
        if (!file.exists()) return null
        val fields = file.readLines()
            .mapNotNull { line -> line.split("=", limit = 2).takeIf { it.size == 2 } }
            .associate { (key, value) -> key to value }
        val state = SessionState.valueOf(fields["estado"] ?: return null)
        if (state == SessionState.IDLE) return null
        val samples = fields["amostras"].orEmpty()
            .split(",")
            .mapNotNull { pair ->
                val parts = pair.split(":")
                if (parts.size != 2) return@mapNotNull null
                val at = parts[0].toIntOrNull() ?: return@mapNotNull null
                val bpm = parts[1].toIntOrNull() ?: return@mapNotNull null
                HrSample(at, bpm)
            }
        Saved(
            state = state,
            startedAt = fields["inicio"]?.toLongOrNull() ?: return null,
            finishedElapsed = fields["duracao"]?.toIntOrNull() ?: 0,
            bridgedPoints = fields["pontes"]?.toIntOrNull() ?: 0,
            samples = samples
        )
    }.onFailure { Log.e(TAG, "Could not read the saved session", it) }.getOrNull()

    fun save(saved: Saved) {
        runCatching {
            val text = buildString {
                append("estado=").append(saved.state.name).append('\n')
                append("inicio=").append(saved.startedAt).append('\n')
                append("duracao=").append(saved.finishedElapsed).append('\n')
                append("pontes=").append(saved.bridgedPoints).append('\n')
                append("amostras=")
                saved.samples.joinTo(this, ",") { "${it.elapsedSeconds}:${it.bpm}" }
                append('\n')
            }
            val temp = File(file.parentFile, "$FILE.tmp")
            temp.writeText(text)
            if (!temp.renameTo(file)) {
                file.delete()
                temp.renameTo(file)
            }
        }.onFailure { Log.e(TAG, "Could not save the session", it) }
    }

    fun clear() {
        runCatching { file.delete() }
    }
}
