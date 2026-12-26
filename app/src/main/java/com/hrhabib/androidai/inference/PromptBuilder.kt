package com.hrhabib.androidai.inference

/**
 * Builds the raw prompt string fed to the tokenizer.
 *
 * The recommended presets are Qwen2.5-Instruct, whose GGUF chat template
 * is ChatML — this builder reproduces it exactly for plain
 * system/user/assistant turns. Llama-3 GGUFs get the Llama-3 header
 * format. The native tokenizer is called with parse_special=true, so
 * the `<|im_start|>` markers become real special tokens.
 */
object PromptBuilder {

    private const val DEFAULT_SYSTEM = "You are a helpful assistant."

    fun buildChatPrompt(messages: List<ChatMessage>, modelFileName: String?): String {
        val system = messages.firstOrNull { it.role.equals("system", ignoreCase = true) }
            ?.content?.takeIf { it.isNotBlank() } ?: DEFAULT_SYSTEM
        val turns = messages.filterNot { it.role.equals("system", ignoreCase = true) }
        val name = modelFileName?.lowercase() ?: ""
        return if (name.contains("llama-3") || name.contains("llama3") || name.contains("llama_3")) {
            buildLlama3(system, turns)
        } else {
            buildChatMl(system, turns)
        }
    }

    private fun buildChatMl(system: String, turns: List<ChatMessage>): String {
        val sb = StringBuilder()
        sb.append("<|im_start|>system\n").append(system.trim()).append("<|im_end|>\n")
        for (turn in turns) {
            val role = when (turn.role.lowercase()) {
                "assistant" -> "assistant"
                "tool" -> "tool"
                else -> "user"
            }
            sb.append("<|im_start|>").append(role).append('\n')
                .append(turn.content.trim()).append("<|im_end|>\n")
        }
        sb.append("<|im_start|>assistant\n")
        return sb.toString()
    }

    private fun buildLlama3(system: String, turns: List<ChatMessage>): String {
        val sb = StringBuilder()
        sb.append("<|begin_of_text|>")
        sb.append("<|start_header_id|>system<|end_header_id|>\n\n")
            .append(system.trim()).append("<|eot_id|>")
        for (turn in turns) {
            val role = if (turn.role.equals("assistant", ignoreCase = true)) "assistant" else "user"
            sb.append("<|start_header_id|>").append(role).append("<|end_header_id|>\n\n")
                .append(turn.content.trim()).append("<|eot_id|>")
        }
        sb.append("<|start_header_id|>assistant<|end_header_id|>\n\n")
        return sb.toString()
    }
}
