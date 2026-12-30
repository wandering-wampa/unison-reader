package dev.unison.server.video

import kotlinx.serialization.Serializable

/** No paths, identifiers or details of other playback sessions leave the server. */
@Serializable
internal data class PreviewDiagnostics(
    val mode: String,
    val adaptive: Boolean,
    val engine: String,
    val rendition: String,
    val active: Boolean,
    val bitrateKbps: Int,
    val segmentMs: Long,
    val speedX: Double,
    val switches: Int,
    val fallbacks: Int,
    val gpuEncodePct: Int,
    val gpuDecodePct: Int,
    val gpuMemoryMiB: Int,
    val gpuTotalMiB: Int,
    val gpuTempC: Int,
)

internal class PreviewBusy : IllegalStateException("Preview stream capacity reached")

/** Derive the current encoding rate from frame deltas, independent of the seek offset. */
internal class PreviewProgress {
    private var time = 0L
    private var frames = 0
    @Volatile private var lastUpdate = 0L
    @Volatile private var speed = 0.0

    fun update(frame: Int, now: Long) {
        if (time > 0 && now > time && frame >= frames && now - time < 3_000_000_000L) {
            val ratio = (frame - frames) * 1e9 / (24.0 * (now - time))
            speed = kotlin.math.round(ratio * 100) / 100
            lastUpdate = now
        }
        frames = frame
        time = now
    }

    fun speedAt(now: Long) = if (now - lastUpdate < 3_000_000_000L) speed else 0.0
}
