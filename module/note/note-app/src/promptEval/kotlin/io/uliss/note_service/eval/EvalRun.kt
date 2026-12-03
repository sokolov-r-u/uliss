package io.uliss.note_service.eval

import java.security.MessageDigest
import java.util.HexFormat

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

data class EvalRun(
    val id: String,
    val startedAt: String,
    val corpus: String,
    val rubric: String,
    val judge: String,
    val series: String,
    val variants: List<EvalVariant>,
    val candidate: String,
    val expectedCases: Int,
    val finished: Boolean = false,
    val criteriaByScenario: Map<String, Set<String>> = emptyMap(),
)

data class EvalResult(
    val variant: String,
    val scenario: String,
    val kind: ScenarioKind,
    val repeat: Int,
    val answers: List<EvalAnswer>,
    val grades: List<EvalGrade> = emptyList(),
    val searchExpected: Boolean? = null,
    val searchMet: Boolean? = null,
    val error: String? = null,
)

data class EvalGrade(val criterion: String, val score: Int, val evidence: String)

fun fingerprint(text: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))
