package com.hrhabib.androidai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceProfileTest {

    private fun profile(ramGb: Double, cores: Int) = DeviceProfile(
        totalRamBytes = (ramGb * 1_073_741_824.0).toLong(),
        cpuCores = cores,
        abi = "arm64-v8a",
        androidVersion = "15 (API 35)",
        deviceModel = "Test Phone",
    )

    @Test
    fun lowRamGetsSmallestModel() {
        val rec = DeviceRecommender.recommend(profile(3.0, 4))
        assertTrue(rec.preset.id.contains("0.5b"))
        assertEquals(4096, rec.contextSize)
    }

    @Test
    fun midRamGetsBalancedModel() {
        val rec = DeviceRecommender.recommend(profile(5.0, 6))
        assertTrue(rec.preset.id.contains("1.5b"))
        assertEquals(2048, rec.contextSize)
    }

    @Test
    fun eightGbGets3B() {
        val rec = DeviceRecommender.recommend(profile(8.0, 8))
        assertTrue(rec.preset.id.contains("3b"))
        assertEquals(4096, rec.contextSize)
    }

    @Test
    fun largeRamGets7B() {
        val rec = DeviceRecommender.recommend(profile(12.0, 8))
        assertTrue(rec.preset.id.contains("7b"))
    }

    @Test
    fun threadsLeaveOneCoreFree() {
        assertEquals(1, DeviceRecommender.recommendThreads(1))
        assertEquals(3, DeviceRecommender.recommendThreads(4))
        assertEquals(7, DeviceRecommender.recommendThreads(8))
        assertEquals(8, DeviceRecommender.recommendThreads(16))
    }

    @Test
    fun catalogPresetsHaveSaneUrlsAndSizes() {
        for (preset in ModelCatalog.PRESETS) {
            assertTrue(preset.url.startsWith("https://"))
            assertTrue(preset.fileName.endsWith(".gguf"))
            assertTrue(preset.approxSizeMb > 100)
        }
        assertEquals(4, ModelCatalog.PRESETS.size)
    }

    @Test
    fun sanitizeKeepsSafeFileName() {
        assertEquals("evil_name_.gguf", sanitizeGgufFileName("../evil name!.gguf"))
        assertEquals("Qwen2.5-1.5B.gguf", sanitizeGgufFileName("Qwen2.5-1.5B.gguf"))
        assertEquals("model.gguf", sanitizeGgufFileName(""))
    }

    @Test
    fun formatBytesScales() {
        assertEquals("512 B", formatBytes(512))
        assertEquals("1.0 KB", formatBytes(1024))
        assertTrue(formatBytes(1_500_000).contains("MB"))
    }
}
