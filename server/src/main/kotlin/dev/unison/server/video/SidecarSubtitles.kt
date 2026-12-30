package dev.unison.server.video

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ
import java.util.Locale

/** Local subtitle discovery. IDs are resolved against a fresh directory listing on every read. */
internal object SidecarSubtitles {
    private const val MAX_BYTES = 4 * 1024 * 1024
    private val idPattern = Regex("sc[0-9a-f]{16}")
    private val videoExtensions = setOf("mkv", "mp4", "m4v", "avi", "mov", "webm", "ts", "m2ts", "mpg", "mpeg", "wmv")
    private val languages = buildMap {
        for (code in Locale.getISOLanguages()) {
            val locale = Locale.forLanguageTag(code)
            put(code, code)
            runCatching { put(locale.getISO3Language(), code) }
        }
        putAll(mapOf("eng" to "en", "fre" to "fr", "ger" to "de", "dut" to "nl", "chi" to "zh", "cze" to "cs", "gre" to "el", "rum" to "ro"))
    }

    fun languageCode(tag: String) = languages[tag.substringBefore('-').substringBefore('_').lowercase(Locale.ROOT)].orEmpty()

    fun tracks(video: File): List<VideoStreamTrack> = candidates(video).map { file ->
        val tokens = file.nameWithoutExtension.substring(video.nameWithoutExtension.length)
            .trimStart('.').split('.', '_').filter { it.isNotBlank() }
        val languageToken = tokens.firstOrNull()?.lowercase(Locale.ROOT)
        val language = languageCode(languageToken.orEmpty())
        val flags = tokens.drop(if (language.isNotEmpty()) 1 else 0).map { it.lowercase(Locale.ROOT) }
        val forced = "forced" in flags
        val sdh = flags.any { it in setOf("hi", "sdh", "cc") }
        val title = buildList {
            add(if (language.isEmpty()) "Subtitles" else Locale.forLanguageTag(language).getDisplayLanguage(Locale.ENGLISH))
            if (forced) add("Forced")
            if (sdh) add("SDH")
            if ("default" in flags) add("Default")
            addAll(tokens.drop(if (language.isNotEmpty()) 1 else 0).filter { it.lowercase(Locale.ROOT) !in setOf("forced", "hi", "sdh", "cc", "default") })
            add(file.extension.uppercase(Locale.ROOT))
        }.joinToString(" · ")
        VideoStreamTrack(
            id = identifier(video, file), kind = "subtitle", codec = "webvtt",
            title = title, language = language, isForced = forced, isDefault = "default" in flags,
            canDirectRenderWeb = true,
        )
    }

    fun read(video: File, id: String): ByteArray? {
        if (!idPattern.matches(id)) return null
        val file = candidates(video).firstOrNull { identifier(video, it) == id } ?: return null
        return runCatching {
            // NOFOLLOW_LINKS applies to the open too, closing the listing/open symlink race.
            val bytes = Files.newInputStream(file.toPath(), READ, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
            if (bytes.size > MAX_BYTES || !plainFile(file)) return null
            val text = decode(bytes).removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
            if ('\u0000' in text) return null
            val vtt = if (file.extension.equals("vtt", true)) {
                if (!Regex("^WEBVTT(?:[ \\t].*)?(?:\\n|$)").containsMatchIn(text)) return null
                text.trimEnd() + "\n"
            } else {
                if (!Regex("\\d{1,2}:\\d{2}:\\d{2},\\d{3}\\s*-->").containsMatchIn(text)) return null
                VideoHelpers.srtToVtt(text)
            }
            vtt.toByteArray(Charsets.UTF_8)
        }.getOrNull()
    }

    private fun candidates(video: File): List<File> = runCatching {
        val parent = video.absoluteFile.parentFile ?: return emptyList()
        val files = parent.listFiles()?.toList() ?: return emptyList()
        val stem = video.nameWithoutExtension
        val otherStems = files.filter { it.extension.lowercase(Locale.ROOT) in videoExtensions }
            .map { it.nameWithoutExtension }.filter { it.length > stem.length }
        files.filter { file ->
            val name = file.nameWithoutExtension
            file.extension.lowercase(Locale.ROOT) in setOf("srt", "vtt") &&
                (name.equals(stem, true) || name.startsWith("$stem.", true)) &&
                otherStems.none { name.equals(it, true) || name.startsWith("$it.", true) } &&
                plainFile(file)
        }.sortedBy { it.name.lowercase(Locale.ROOT) }
    }.getOrDefault(emptyList())

    private fun plainFile(file: File): Boolean =
        Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && Files.size(file.toPath()) <= MAX_BYTES

    private fun identifier(video: File, file: File): String =
        "sc" + VideoHelpers.shortHash(video.absolutePath + "\u0000" + file.name)

    private fun decode(bytes: ByteArray): String {
        val charset = when {
            bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() -> Charsets.UTF_16LE
            bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() -> Charsets.UTF_16BE
            else -> Charsets.UTF_8
        }
        return runCatching {
            charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrElse { String(bytes, Charset.forName("windows-1252")) }
    }
}
