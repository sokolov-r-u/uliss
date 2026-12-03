package io.uliss.note_service.eval.dto

data class EvalCorpus(val version: String, val scenarios: List<EvalScenario>) {
    init {
        require(scenarios.isNotEmpty() && scenarios.map { it.id }.distinct().size == scenarios.size)
        scenarios.forEach { scenario ->
            require(scenario.id.matches(Regex("[a-z0-9-]+")))
            when (scenario.kind) {
                ScenarioKind.CHAT -> require(scenario.turns.size == 1)
                ScenarioKind.DIALOGUE -> require(scenario.turns.size >= 2)
                ScenarioKind.SUMMARY -> require(scenario.history.isNotEmpty() && scenario.turns.isEmpty())
            }
            scenario.boundaryIndex?.let { require(it in scenario.history.indices && scenario.readyNote != null) }
        }
    }
}
