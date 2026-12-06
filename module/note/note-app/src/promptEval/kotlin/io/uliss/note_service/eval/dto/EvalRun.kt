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
    val description: String? = null,
    val scope: String? = null,
    val repeats: Int? = null,
    val parallelism: Int? = null,
    val finished: Boolean = false,
    val criteriaByScenario: Map<String, Set<String>> = emptyMap(),
)
