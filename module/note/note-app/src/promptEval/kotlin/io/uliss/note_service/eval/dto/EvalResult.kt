package io.uliss.note_service.eval.dto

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
