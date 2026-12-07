package io.uliss.note_service.eval.config

import io.uliss.note_service.eval.dto.ScenarioKind

data class EvalSelection(
    val scope: String = "full",
    val repeats: Int = defaultRepeats,
    val parallelism: Int = defaultParallelism,
    val description: String? = null,
) {
    fun includes(kind: ScenarioKind): Boolean = when (scope) {
        "chat" -> kind != ScenarioKind.SUMMARY
        "summary" -> kind == ScenarioKind.SUMMARY
        else -> true
    }

    companion object {
        private const val defaultRepeats = 3
        private const val defaultParallelism = 2

        fun parse(args: List<String>): EvalSelection {
            val scope = args.firstOrNull()
            require(scope in setOf("chat", "summary", "responses")) {
                "Usage: promptEval [responses|web-search|chat|summary] [--repeats=N] [--parallelism=N] [--description=TEXT]"
            }
            val options = mutableMapOf<String, String>()
            for (arg in args.drop(1)) {
                val name = arg.substringBefore('=')
                require(name in setOf("--repeats", "--parallelism", "--description") && '=' in arg) {
                    "Invalid evaluation option: $name"
                }
                require(options.put(name, arg.substringAfter('=')) == null) { "Duplicate evaluation option: $name" }
            }
            return EvalSelection(
                scope = if (scope == "responses") "full" else requireNotNull(scope),
                repeats = positiveOption(options, "--repeats", defaultRepeats),
                parallelism = positiveOption(options, "--parallelism", defaultParallelism),
                description = options["--description"]?.trim()?.takeIf(String::isNotEmpty),
            )
        }

        private fun positiveOption(options: Map<String, String>, name: String, default: Int): Int {
            val value = options[name] ?: return default
            return requireNotNull(value.toIntOrNull()?.takeIf { it > 0 }) { "$name must be a positive integer" }
        }
    }
}
