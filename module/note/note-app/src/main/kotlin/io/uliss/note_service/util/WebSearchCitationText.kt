package io.uliss.note_service.util

import java.text.BreakIterator
import java.util.Locale

internal object WebSearchCitationText {
    private val citationLink = Regex("""\(?\[[^\]\r\n]*\]\(https?://[^)\r\n]+\)\)?""")

    fun isLinkOnly(text: String, url: String): Boolean =
        text == url || (text.isNotBlank() && citationLink.replace(text, "").isBlank())

    fun findPrecedingClaim(prefix: String): String? {
        val paragraph = prefix.trimEnd(' ', '\t').substringAfterLast('\n')
        var start = 0
        var end = paragraph.length
        for (marker in citationLink.findAll(paragraph).toList().asReversed()) {
            val afterMarker = marker.range.last + 1
            if (paragraph.substring(afterMarker, end).any(Char::isLetterOrDigit)) {
                start = afterMarker
                break
            }
            end = marker.range.first
        }
        val prose = paragraph.substring(start, end).trim()
        if (prose.none(Char::isLetterOrDigit)) return null
        val sentences = BreakIterator.getSentenceInstance(Locale.ROOT).apply { setText(prose) }
        sentences.last()
        return prose.substring(sentences.previous().coerceAtLeast(0)).trim()
    }

    fun findStoredClaim(text: String, links: String): String? {
        val storedMarkers = citationLink.findAll(links).map(MatchResult::value).toSet()
        val offsets = citationLink.findAll(text)
            .filter { it.value in storedMarkers || it.value.contains("($links)") }
            .map { it.range.first }
            .toList()
            .ifEmpty { listOf(text.indexOf(links)).filter { it >= 0 } }
        return offsets.mapNotNull { findPrecedingClaim(text.substring(0, it)) }.distinct()
            .joinToString(" ").takeIf(String::isNotEmpty)
    }
}
