package io.uliss.note_service.dto.internal

import com.fasterxml.jackson.annotation.JsonInclude

data class WebSearchSource(
    val title: String,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val url: String? = null,
    val excerpt: String? = null,
)
