package io.uliss.note_service.util

import io.uliss.note_service.dto.internal.WebSearchEvidence
import java.text.BreakIterator
import java.util.Locale

internal object WebSearchCitationText {
    private val citationLink = Regex("""\(?\[[^\]\r\n]*\]\(https?://[^)\r\n]+\)\)?""")
    private val inlineReference = Regex("""(?<!\\)\[\d{1,9}\]\(<https?://[^>\r\n]+>\)""", RegexOption.IGNORE_CASE)
    private val webLink = Regex("""\[([^\]\r\n]*)\]\((?:<https?://[^>\r\n]+>|https?://[^)\r\n]+)\)""", RegexOption.IGNORE_CASE)
    private val webUrl = Regex("""<?https?://[^\s<>\])]+>?""", RegexOption.IGNORE_CASE)

    fun withoutReplyLinks(text: String): String = inlineReference.replace(text, "")

    fun forHistory(evidence: WebSearchEvidence): WebSearchEvidence = evidence.copy(
        text = withoutWebUrls(evidence.text),
        sources = evidence.sources.map { source ->
            source.copy(
                title = withoutWebUrls(source.title),
                url = null,
                excerpt = excerpt(evidence, source.excerpt, source.url)?.let(::withoutWebUrls)?.takeIf(String::isNotBlank),
            )
        },
    )

    fun excerpt(evidence: WebSearchEvidence, excerpt: String?, url: String?): String? = when {
        excerpt == null -> evidence.text.takeIf { evidence.sources.size == 1 }
        url != null && isLinkOnly(excerpt, url) -> findStoredClaim(evidence.text, excerpt)
        else -> excerpt
    }

    private fun withoutWebUrls(text: String): String = webUrl.replace(webLink.replace(text) { match ->
        match.groupValues[1].takeUnless { label -> label.all(Char::isDigit) }.orEmpty()
    }, "").trim()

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
