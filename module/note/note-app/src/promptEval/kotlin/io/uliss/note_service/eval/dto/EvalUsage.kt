package io.uliss.note_service.eval.dto

import org.springframework.ai.chat.metadata.Usage

data class EvalUsage(val input: Int?, val output: Int?, val cachedInput: Long?) {
    companion object {
        fun from(usage: Usage?) = usage?.takeIf { it.nativeUsage != null }?.let {
            EvalUsage(it.promptTokens, it.completionTokens, it.cacheReadInputTokens)
        }
    }
}
