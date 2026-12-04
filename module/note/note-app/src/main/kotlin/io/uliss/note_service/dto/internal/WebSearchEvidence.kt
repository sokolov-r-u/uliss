package io.uliss.note_service.dto.internal

import java.time.Instant

data class WebSearchEvidence(val text: String, val sources: List<WebSearchSource>, val retrievedAt: Instant) {
    override fun toString(): String = "WebSearchEvidence(sourceCount=${sources.size}, retrievedAt=$retrievedAt)"
}
