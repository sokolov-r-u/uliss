package io.uliss.note_service.eval.dto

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
