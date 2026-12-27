package com.hrhabib.androidai

import com.hrhabib.androidai.inference.BackendKind
import com.hrhabib.androidai.inference.ChatMessage
import com.hrhabib.androidai.inference.StreamDelta
import com.hrhabib.androidai.inference.backendKindForModelFile
import com.hrhabib.androidai.inference.trimMessagesForNano
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for the Google on-device stack glue: backend routing
 * by file extension, model file-name sanitizing for the new formats,
 * streaming-delta normalization, and the Gemini Nano history trimmer.
 * (The engines themselves need a phone/AICore and are covered by the
 * graceful-failure paths in CI builds.)
 */
class GoogleStackTest {

    @Test
    fun kindFromFileName() {
        assertEquals(BackendKind.LLAMA, backendKindForModelFile("qwen2.5-1.5b-q4_k_m.gguf"))
        assertEquals(BackendKind.LITERTLM, backendKindForModelFile("gemma3-1b-it-int4.litertlm"))
        assertEquals(BackendKind.LITERTLM, backendKindForModelFile("MODEL.LITERTLM"))
        assertEquals(BackendKind.MEDIAPIPE, backendKindForModelFile("gemma3-1b-it-int4.task"))
        assertEquals(BackendKind.GEMINI_NANO, backendKindForModelFile("gemini-nano"))
        assertEquals(BackendKind.LLAMA, backendKindForModelFile("something.bin"))
        assertEquals(BackendKind.LLAMA, backendKindForModelFile("no-extension"))
    }

    @Test
    fun sanitizeKeepsGoogleExtensions() {
        assertEquals(
            "gemma3-1b-it-int4.litertlm",
            sanitizeModelFileName("gemma3-1b-it-int4.litertlm"),
        )
        assertEquals(
            "gemma3-1b-it-int4.task",
            sanitizeModelFileName("/tmp/gemma3-1b-it-int4.task"),
        )
        assertEquals("model.gguf", sanitizeModelFileName(""))
        // GGUF helper keeps its historical behavior.
        assertEquals("evil_name_.gguf", sanitizeGgufFileName("../evil name!.gguf"))
    }

    @Test
    fun googlePresetsMatchTheirBackend() {
        assertTrue(GoogleModelCatalog.PRESETS.isNotEmpty())
        for (preset in GoogleModelCatalog.PRESETS) {
            when (backendKindForModelFile(preset.fileName)) {
                BackendKind.LITERTLM -> assertTrue(preset.fileName.endsWith(".litertlm"))
                BackendKind.MEDIAPIPE -> assertTrue(preset.fileName.endsWith(".task"))
                else -> throw AssertionError("unexpected backend for ${preset.fileName}")
            }
            assertTrue(preset.url.startsWith("https://"))
        }
    }

    @Test
    fun streamDeltaHandlesIncrementalChunks() {
        val emitted = StringBuilder()
        assertEquals("Hel", StreamDelta.delta("Hel", emitted))
        assertEquals("lo", StreamDelta.delta("lo", emitted))
        assertEquals("Hello", emitted.toString())
    }

    @Test
    fun streamDeltaHandlesCumulativeChunks() {
        val emitted = StringBuilder()
        assertEquals("Hel", StreamDelta.delta("Hel", emitted))
        assertEquals("lo", StreamDelta.delta("Hello", emitted))
        assertEquals("", StreamDelta.delta("Hello", emitted))
        assertEquals("Hello", emitted.toString())
    }

    @Test
    fun nanoTrimMergesSystemIntoFirstUserTurn() {
        val msgs = listOf(
            ChatMessage("system", "Be brief."),
            ChatMessage("user", "hi"),
            ChatMessage("assistant", "hello"),
            ChatMessage("user", "again"),
        )
        val trimmed = trimMessagesForNano(msgs)
        assertEquals(3, trimmed.size)
        assertEquals("user", trimmed[0].role)
        assertTrue(trimmed[0].content.startsWith("Be brief."))
        assertEquals("assistant", trimmed[1].role)
        assertEquals("user", trimmed[2].role)
    }

    @Test
    fun nanoTrimDropsOldestTurnsUnderTightBudget() {
        val msgs = listOf(
            ChatMessage("system", "Be brief."),
            ChatMessage("user", "hi there this is long"),
            ChatMessage("assistant", "a fairly long reply here"),
            ChatMessage("user", "again"),
        )
        val tiny = trimMessagesForNano(msgs, maxChars = 5)
        assertEquals(1, tiny.size)
        assertEquals("user", tiny[0].role)
    }

    @Test
    fun nanoTrimHandlesEmptyAndSystemOnly() {
        assertEquals(listOf(ChatMessage("user", "")), trimMessagesForNano(emptyList()))
        val sysOnly = trimMessagesForNano(listOf(ChatMessage("system", "Only instructions")))
        assertEquals(1, sysOnly.size)
        assertEquals("user", sysOnly[0].role)
        assertEquals("Only instructions", sysOnly[0].content)
    }
}
