package io.uliss.note_service.eval.config

import io.uliss.note_service.eval.dto.ScenarioKind

data class EvalSelection(
    val scope: String = "full",
    val repeats: Int = 2,
    val parallelism: Int = 1,
    val description: String? = null,
    val temperature: Double? = null,
) {
    fun includes(kind: ScenarioKind): Boolean = when (scope) {
        "chat" -> kind != ScenarioKind.SUMMARY
        "summary" -> kind == ScenarioKind.SUMMARY
        else -> true
    }

    companion object {
        fun parse(args: List<String>): EvalSelection {
            val scope = args.firstOrNull()
            require(scope in setOf("chat", "summary", "responses")) {
                "Usage: promptEval [responses|web-search|chat|summary] [--repeats=N] [--parallelism=N] [--description=TEXT] [--temperature=N]"
            }
            val options = mutableMapOf<String, String>()
            for (arg in args.drop(1)) {
                val name = arg.substringBefore('=')
                require(name in setOf("--repeats", "--parallelism", "--description", "--temperature") && '=' in arg) {
                    "Invalid evaluation option: $name"
                }
                require(options.put(name, arg.substringAfter('=')) == null) { "Duplicate evaluation option: $name" }
            }
            val temperature = options["--temperature"]?.takeUnless { it == "unset" }?.let {
                require(scope == "chat") { "Temperature is available only in chat mode" }
                requireNotNull(it.toDoubleOrNull()?.takeIf { value -> value in 0.0..2.0 }) {
                    "Temperature must be a number from 0 to 2"
                }
            }
            return EvalSelection(
                scope = if (scope == "responses") "full" else requireNotNull(scope),
                repeats = positiveOption(options, "--repeats", 2),
                parallelism = positiveOption(options, "--parallelism", 1),
                description = options["--description"]?.trim()?.takeIf(String::isNotEmpty),
                temperature = temperature,
            )
        }

        private fun positiveOption(options: Map<String, String>, name: String, default: Int): Int {
            val value = options[name] ?: return default
            return requireNotNull(value.toIntOrNull()?.takeIf { it > 0 }) { "$name must be a positive integer" }
        }
    }
}
