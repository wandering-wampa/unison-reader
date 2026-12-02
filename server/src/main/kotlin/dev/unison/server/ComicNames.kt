package dev.unison.server

import java.text.Normalizer
import org.jsoup.Jsoup
import org.jsoup.parser.Parser

/** What a comic's file name says: the series it names, the issue number as a number and as written, and a title when the name has one. */
object ComicNames {
    class Parsed(val series: String, val number: Double?, val label: String, val title: String)

    val COMIC_EXTENSIONS = setOf("cbz", "cbr", "zip", "rar")

    private val BRACKETS = Regex("""\([^)]*\)|\[[^\]]*]|\{[^}]*}""")
    /** `#012`, `v03`, `Vol 3`, `Vol. 003`, `Volume 2`. */
    private val EXPLICIT = Regex("""(?:#\s*|(?<![A-Za-z])v(?:ol(?:ume)?\.?)?\s*)(\d+(?:\.\d+)?)(?![\w])""", RegexOption.IGNORE_CASE)
    /** A bare number standing alone: `012`, `103`, `12.5`. */
    private val BARE = Regex("""(?<![\w.#])(\d+(?:\.\d+)?)(?![\w])""")
    private val SEPARATOR = Regex("""\s+-\s+""")

    private fun edge(s: String) = s.trim().trim('-', '–', ':', ',', ' ').trim()

    /** The number as written without leading zeros: "012" is "12", "012.5" is "12.5", "000" is "0". */
    fun label(token: String): String {
        val whole = token.substringBefore('.').trimStart('0').ifEmpty { "0" }
        val fraction = token.substringAfter('.', "")
        return if (fraction.isEmpty()) whole else "$whole.$fraction"
    }

    private fun stem(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0 && fileName.substring(dot + 1).lowercase() in COMIC_EXTENSIONS) fileName.substring(0, dot) else fileName
    }

    /** The name without its extension and bracketed tags, spaces collapsed. */
    fun cleaned(fileName: String): String = BRACKETS.replace(stem(fileName), " ").replace(Regex("\\s+"), " ").trim()

    fun parse(fileName: String): Parsed {
        val text = cleaned(fileName)
        val explicit = EXPLICIT.find(text)
        val bare = if (explicit != null) null else BARE.findAll(text).filter { m -> !(m.value.length == 4 && m.value.toInt() in 1900..2100) }.lastOrNull()
        val hit = explicit ?: bare
        if (hit == null) {
            val parts = text.split(SEPARATOR).map(::edge).filter { it.isNotEmpty() }
            return Parsed(parts.firstOrNull() ?: text, null, "", parts.drop(1).joinToString(" - "))
        }
        val token = hit.groupValues[1]
        val before = text.substring(0, hit.range.first)
        val after = text.substring(hit.range.last + 1)
        val parts = before.split(SEPARATOR).map(::edge).filter { it.isNotEmpty() }
        val series = (if (explicit != null) parts.firstOrNull() else parts.lastOrNull()) ?: ""
        val title = edge(after).ifEmpty { if (explicit != null) parts.drop(1).joinToString(" - ") else "" }
        return Parsed(series.ifEmpty { text }, token.toDouble(), label(token), title)
    }

    /** Letters and digits only, lower case, accents folded: the form names are compared and hashed in. */
    fun norm(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFKD).lowercase().replace(Regex("[^a-z0-9]"), "")

    /** A series folder "Night Owl (2020)" or "Night Owl (2020-2023)" is the name and the years. */
    fun splitYear(folder: String): Pair<String, String> {
        val m = Regex("""^(.*?)\s*\((\d{4}(?:\s*-\s*\d{4})?)\)\s*$""").find(folder) ?: return folder.trim() to ""
        return m.groupValues[1].trim().ifEmpty { folder.trim() } to m.groupValues[2].replace(Regex("\\s+"), "")
    }

    /** The key of an issue inside its series and group: the number from the file name, or the cleaned name when it has none. */
    fun issueKey(parsed: Parsed, fileName: String) = if (parsed.number != null) "n" + parsed.label else "t" + norm(cleaned(fileName))

    /** What `ComicInfo.xml` says (the fields used here). */
    class Info(val number: String?, val title: String, val summary: String, val writers: String, val year: Int, val month: Int, val manga: Boolean)

    fun parseInfo(xml: ByteArray): Info? = runCatching {
        val doc = Jsoup.parse(String(xml, Charsets.UTF_8).removePrefix("﻿"), "", Parser.xmlParser())
        val root = doc.selectFirst("ComicInfo") ?: return null
        fun text(tag: String) = root.selectFirst("> $tag")?.text()?.trim().orEmpty()
        val number = text("Number").takeIf { Regex("""^\d+(\.\d+)?$""").matches(it) }
        Info(number, text("Title"), text("Summary"), text("Writer"), text("Year").toIntOrNull() ?: 0, text("Month").toIntOrNull()?.takeIf { it in 1..12 } ?: 0, text("Manga").equals("YesAndRightToLeft", true))
    }.getOrNull()
}
