package dev.unison.server.video

import java.io.File
import java.util.Locale
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Track identifiers always refer to this playback's probe result, never user-supplied paths. */
internal object PreviewSubtitles {
    private val text = setOf("subrip", "srt", "webvtt", "ass", "ssa", "mov_text", "text")
    private val bitmap = setOf("hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle")
    private val readers = Semaphore(2, true)
    private val languages = Locale.getISOLanguages().associateBy { Locale.forLanguageTag(it).isO3Language }
    private const val MAX_BYTES = 2 * 1024 * 1024

    fun embedded(stream: JSONObject): VideoStreamTrack? {
        val index = stream.optInt("index", -1)
        val codec = stream.optString("codec_name")
        if (index < 0 || (codec !in text && codec !in bitmap)) return null
        val tags = stream.optJSONObject("tags")
        val lang = tags?.optString("language").orEmpty().lowercase(Locale.ROOT)
        val code = languages[lang] ?: lang
        val language = if (code == "und" || code.isBlank()) "Unknown language" else
            Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH).ifBlank { code }
        val flags = stream.optJSONObject("disposition")
        val forced = flags?.optInt("forced") == 1
        val desc = tags?.optString("title").orEmpty().replace(Regex("[\\p{Cntrl}]"), " ").trim().take(80)
        val title = buildList {
            add(language)
            if (desc.isNotEmpty() && !desc.equals(language, true)) add(desc)
            if (forced && !desc.contains("forced", true)) add("Forced")
            if (flags?.optInt("hearing_impaired") == 1 && !desc.contains("SDH", true)) add("SDH")
            add(when (codec) {
                "hdmv_pgs_subtitle" -> "PGS"
                "dvd_subtitle" -> "DVD"
                "dvb_subtitle" -> "DVB"
                else -> "Embedded"
            } + " #$index")
        }.joinToString(" · ")
        return VideoStreamTrack("emb$index", "subtitle", if (codec in text) "webvtt" else codec,
            title, code, isDefault = flags?.optInt("default") == 1, isForced = forced,
            canDirectRenderWeb = codec in text)
    }

    fun link(sid: String, track: VideoStreamTrack): VideoStreamTrack {
        if (!track.canDirectRenderWeb) return track
        val file = if (track.id.startsWith("sc")) "full.vtt" else "window.vtt"
        return track.copy(externalUrl = "/api/video/sessions/$sid/subs/" + track.id + "/$file")
    }

    /** Read only the requested minute with overlap at either end. Retain the film's timeline. */
    fun window(file: File, index: Int, at: Int, cleanup: ScheduledExecutorService): ByteArray? {
        if (index < 0 || at !in 0..86400 || at % 60 != 0 || !readers.tryAcquire(2, TimeUnit.SECONDS)) return null
        try {
            val p = ProcessBuilder("ffmpeg", "-nostdin", "-loglevel", "error", "-protocol_whitelist", "file",
                "-copyts", "-start_at_zero", "-ss", maxOf(0, at - 15).toString(), "-i", file.absolutePath,
                "-map", "0:$index", "-t", (at + 75).toString(), "-c:s", "webvtt", "-f", "webvtt", "pipe:1")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            val timeout = cleanup.schedule({ p.destroyForcibly() }, 15, TimeUnit.SECONDS)
            try {
                val data = p.inputStream.use { it.readNBytes(MAX_BYTES + 1) }
                if (data.size > MAX_BYTES || !p.waitFor(1, TimeUnit.SECONDS) || p.exitValue() != 0) return null
                if (data.isEmpty()) return "WEBVTT\n\n".encodeToByteArray()
                return data.takeIf { String(it, 0, minOf(6, it.size), Charsets.US_ASCII) == "WEBVTT" }
            } finally {
                timeout.cancel(false)
                if (p.isAlive) p.destroyForcibly()
            }
        } catch (_: java.io.IOException) {
            return null
        } finally { readers.release() }
    }
}
