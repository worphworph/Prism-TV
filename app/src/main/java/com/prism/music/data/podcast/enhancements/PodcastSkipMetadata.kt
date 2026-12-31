package com.prism.music.data.podcast.enhancements

import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

internal enum class PodcastSkipKind { AD, INTRO, OUTRO }
internal data class PodcastSkipRange(
    val start: Long, val end: Long, val kind: PodcastSkipKind, val source: String,
    /** Apply only to the copy whose known duration matches the observed player. */
    val length: Long,
) {
    fun validFor(duration: Long): Boolean =
        length > 0 && duration > 0 && abs(length - duration) <= 3_000L &&
            start >= 0 && end <= duration + 500L && end - start in 4_000L..180_000L
}
internal data class PodcastChapter(val start: Long, val title: String)
internal data class PodcastCue(val start: Long, val end: Long, val text: String)

/**
 * Conservative rules inspired by GlassCast's AdFinder (GPLv3), project:
 * https://github.com/theglassmaker/GlassCast-for-Android/blob/f34c218f85e509e7bef74173492bb5c73aea30b9/app/src/main/java/com/glasscast/app/data/AdFinder.kt
 * Published, timed evidence only. Never skip a sponsor mention or unbounded transcript guess.
 */
internal object PodcastSkipMetadata {
    private val ads = Regex("""^(?:ad(?:vert(?:isement)?)?(?: break)?|advertisements|commercials?(?: break)?|sponsor(?:ed)?(?: message| break| segment)?|a word from (?:our )?sponsor|pre-?roll|mid-?roll|post-?roll|reklam(?:a|y)|(?:blok|przerwa) reklamow(?:y|a)|(?:komunikat|ogłoszenie) sponsorski)(?:\s*[:–—-].*)?$""", RegexOption.IGNORE_CASE)
    private val intro = Regex("""^(?:intro|opening (?:theme|music)|theme music|czołówka|muzyczne intro)$""", RegexOption.IGNORE_CASE)
    private val outro = Regex("""^(?:outro|closing (?:theme|music)|end credits|napisy końcowe|muzyczne outro)$""", RegexOption.IGNORE_CASE)

    private fun chapterKind(title: String): PodcastSkipKind? = when {
        ads.matches(title.trim()) -> PodcastSkipKind.AD
        intro.matches(title.trim()) -> PodcastSkipKind.INTRO
        outro.matches(title.trim()) -> PodcastSkipKind.OUTRO
        else -> null
    }

    fun chapters(rows: List<PodcastChapter>, length: Long): List<PodcastSkipRange> {
        if (length <= 0) return emptyList()
        val sorted = rows.filter { it.start in 0 until length }.sortedBy { it.start }.distinctBy { it.start }
        return sorted.mapIndexedNotNull { i, ch ->
            val kind = chapterKind(ch.title) ?: return@mapIndexedNotNull null
            val end = sorted.getOrNull(i + 1)?.start ?: length
            if (kind == PodcastSkipKind.INTRO && ch.start > 120_000L) return@mapIndexedNotNull null
            if (kind == PodcastSkipKind.OUTRO && end < length - 120_000L) return@mapIndexedNotNull null
            PodcastSkipRange(ch.start, end, kind, "chapter", length).takeIf { it.validFor(length) }
        }
    }

    private val opener = Regex("""^(?:(?:and |now |a )?(?:this |today['’]?s? )?(?:episode|podcast|show) (?:is |was )?)?(?:brought to you by|sponsored by|support for (?:this|our) (?:podcast|show)|a word from our sponsor|our sponsor is|partnerem (?:tego |dzisiejszego )?odcinka jest|(?:ten |dzisiejszy )?odcinek sponsoruje|sponsorem (?:tego |dzisiejszego )?odcinka jest|przerwa reklamowa|blok reklamowy)\b""", RegexOption.IGNORE_CASE)
    private val promo = Regex("""(?:\b(?:promo code|use code|offer code|at checkout|free trial|percent off|terms apply|kod rabatowy|kod promocyjny|użyj kodu|wpisz kod|zniżk[aię]|rabat|promocj[aię]|darmowy okres próbny)\b|\d+\s*%\s*(?:off|zniżki|rabatu))""", RegexOption.IGNORE_CASE)
    private val closer = Regex("""^(?:and now |now |okay[, ]+|anyway[, ]+)?(?:back to (?:the |our )?(?:show|episode|interview|conversation)|(?:let's|lets) get back to|wracamy do (?:odcinka|rozmowy|programu|audycji|podcastu)|koniec przerwy reklamowej)\b""", RegexOption.IGNORE_CASE)

    fun transcript(cues: List<PodcastCue>, length: Long): List<PodcastSkipRange> {
        if (length <= 0) return emptyList()
        val sorted = cues.filter { it.start in 0 until length && it.end > it.start && it.end <= length + 1000 }.sortedBy { it.start }
        val out = ArrayList<PodcastSkipRange>()
        var i = 0
        while (i < sorted.size) {
            val cue = sorted[i]
            val text = cue.text.trim()
            if (!opener.containsMatchIn(text)) { i++; continue }
            var hasPromo = promo.containsMatchIn(text)
            var j = i + 1
            while (j < sorted.size && sorted[j].start - cue.start <= 180_000L) {
                val next = sorted[j]
                if (closer.containsMatchIn(next.text.trim())) {
                    if (hasPromo && next.start - cue.start >= 10_000L) {
                        out += PodcastSkipRange(cue.start, next.start, PodcastSkipKind.AD, "transcript", length)
                    }
                    break
                }
                hasPromo = hasPromo || promo.containsMatchIn(next.text)
                j++
            }
            // Explicit return and sales evidence required; a general sponsorship acknowledgement is never enough.
            i = if (j < sorted.size && closer.containsMatchIn(sorted[j].text.trim())) j + 1 else i + 1
        }
        return out
    }

    fun parseChapters(text: String): List<PodcastChapter> {
        val rows = JSONObject(text).optJSONArray("chapters") ?: return emptyList()
        return (0 until minOf(rows.length(), 1000)).mapNotNull { i ->
            val item = rows.optJSONObject(i) ?: return@mapNotNull null
            val start = item.optDouble("startTime", -1.0)
            val title = item.optString("title").trim().take(300)
            if (!start.isFinite() || start < 0 || start > 86_400) null
            else PodcastChapter((start * 1000).toLong(), title)
        }
    }
    private val tags = Regex("<[^>]{1,200}>")
    fun parseTranscript(text: String): List<PodcastCue> {
        if (text.trimStart().startsWith("{")) {
            val rows = JSONObject(text).optJSONArray("segments") ?: return emptyList()
            return (0 until minOf(rows.length(), 8000)).mapNotNull { i ->
                val row = rows.optJSONObject(i) ?: return@mapNotNull null
                val start = row.optDouble("startTime", -1.0)
                val end = row.optDouble("endTime", -1.0)
                val body = row.optString("body").ifBlank { row.optString("text") }.take(800)
                if (!start.isFinite() || !end.isFinite() || start < 0 || end <= start || end > 86_400 || body.isBlank()) null
                else PodcastCue((start * 1000).toLong(), (end * 1000).toLong(), tags.replace(body, " "))
            }
        }
        val out = ArrayList<PodcastCue>()
        var start: Long? = null
        var end: Long? = null
        val body = StringBuilder()
        fun flush() {
            val a = start; val b = end
            if (a != null && b != null && b > a && body.isNotBlank() && out.size < 8000)
                out += PodcastCue(a, b, tags.replace(body.toString(), " ").trim())
            start = null; end = null; body.setLength(0)
        }
        text.lineSequence().forEach { raw ->
            if (out.size >= 8000) return@forEach
            val row = raw.trim()
            when {
                "-->" in row -> {
                    flush()
                    start = timestamp(row.substringBefore("-->").trim())
                    end = timestamp(row.substringAfter("-->").trim().substringBefore(' '))
                }
                row.isBlank() -> flush()
                start != null && body.length < 800 -> body.append(' ').append(row.take(800 - body.length))
            }
        }
        flush()
        return out
    }
    private fun timestamp(text: String): Long? {
        val parts = text.replace(',', '.').split(':')
        if (parts.size !in 2..3) return null
        val sec = parts.last().toDoubleOrNull() ?: return null
        val min = parts[parts.lastIndex - 1].toLongOrNull() ?: return null
        val hour = if (parts.size == 3) parts.first().toLongOrNull() ?: return null else 0
        if (!sec.isFinite() || sec < 0 || sec >= 60 || min !in 0..59 || hour !in 0..24) return null
        return (hour * 3_600_000 + min * 60_000 + sec * 1000).toLong()
    }
}

/** Episode-scoped decisions; protects manual seeks into a break and supports one real undo. */
internal class PodcastSkipLedger {
    private var episode: String? = null
    private val allowed = mutableSetOf<Pair<PodcastSkipKind, Long>>()
    private var last: PodcastSkipRange? = null
    fun episode(id: String?) {
        if (episode == id) return
        episode = id; allowed.clear(); last = null
    }
    fun manualSeek(position: Long, ranges: List<PodcastSkipRange>) {
        ranges.filter { position in it.start until it.end }.forEach { allowed += it.kind to it.start }
    }
    fun next(position: Long, duration: Long, ranges: List<PodcastSkipRange>, ads: Boolean, edges: Boolean): PodcastSkipRange? =
        ranges.filter {
            (if (it.kind == PodcastSkipKind.AD) ads else edges) &&
                it.validFor(duration) && position >= it.start && position < minOf(it.end, duration - 1000) - 1_000 &&
                (it.kind to it.start) !in allowed
        }.sortedBy { it.end }.lastOrNull()
    fun skipped(range: PodcastSkipRange, ranges: List<PodcastSkipRange> = listOf(range)) {
        ranges.filter { it.start < range.end && it.end > range.start }.forEach { allowed += it.kind to it.start }
        allowed += range.kind to range.start; last = range
    }
    fun undo(): Long? = last?.let { last = null; it.start }
}
