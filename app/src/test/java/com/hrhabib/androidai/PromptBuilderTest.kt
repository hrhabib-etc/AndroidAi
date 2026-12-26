package com.hrhabib.androidai

import com.hrhabib.androidai.inference.ChatMessage
import com.hrhabib.androidai.inference.PromptBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptBuilderTest {

    @Test
    fun chatMlWithDefaultSystem() {
        val prompt = PromptBuilder.buildChatPrompt(
            listOf(ChatMessage("user", "Hi")),
            "qwen2.5-0.5b-instruct-q4_k_m.gguf",
        )
        assertTrue(prompt.startsWith("<|im_start|>system\nYou are a helpful assistant.<|im_end|>\n"))
        assertTrue(prompt.contains("<|im_start|>user\nHi<|im_end|>\n"))
        assertTrue(prompt.endsWith("<|im_start|>assistant\n"))
    }

    @Test
    fun chatMlUsesProvidedSystemAndHistory() {
        val prompt = PromptBuilder.buildChatPrompt(
            listOf(
                ChatMessage("system", "Be brief."),
                ChatMessage("user", "Q1"),
                ChatMessage("assistant", "A1"),
                ChatMessage("user", "Q2"),
            ),
            "qwen2.5-3b-instruct-q4_k_m.gguf",
        )
        assertTrue(prompt.contains("<|im_start|>system\nBe brief.<|im_end|>"))
        assertTrue(prompt.contains("<|im_start|>assistant\nA1<|im_end|>"))
        assertTrue(prompt.endsWith("<|im_start|>assistant\n"))
        // Only one system block.
        assertEquals(1, prompt.split("<|im_start|>system").size - 1)
    }

    @Test
    fun unknownRolesBecomeUser() {
        val prompt = PromptBuilder.buildChatPrompt(
            listOf(ChatMessage("whatever", "hey")),
            null,
        )
        assertTrue(prompt.contains("<|im_start|>user\nhey<|im_end|>"))
    }

    @Test
    fun llama3TemplateForLlama3Files() {
        val prompt = PromptBuilder.buildChatPrompt(
            listOf(ChatMessage("user", "Hi")),
            "Meta-Llama-3.1-8B-Instruct-Q4_K_M.gguf",
        )
        assertTrue(prompt.startsWith("<|begin_of_text|>"))
        assertTrue(prompt.contains("<|start_header_id|>assistant<|end_header_id|>\n\n"))
    }
}
