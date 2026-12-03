package io.uliss.note_service.eval.dto

import io.uliss.note_service.eval.config.EvalApi

data class EvalVariant(
    val id: String,
    val api: EvalApi,
    val model: String,
    val chatEffort: String,
    val chatVerbosity: String,
    val summaryEffort: String,
    val summaryVerbosity: String,
    val commit: String,
    val promptFingerprint: String,
    val pullRequest: String? = null,
    val controlReference: String? = null,
    val uncommittedSource: Boolean = false,
    val settings: Map<String, String?> = emptyMap(),
)
