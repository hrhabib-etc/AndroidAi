package com.hrhabib.androidai

/**
 * Pure-Kotlin device description + model recommendation logic.
 *
 * No Android imports here on purpose: this file (and the whole `server/`
 * and `inference/` packages) compiles and is unit-tested on a plain JVM.
 * The Android glue that fills in real values lives in
 * `util/AndroidDeviceInfo.kt`.
 */
data class DeviceProfile(
    val totalRamBytes: Long,
    val cpuCores: Int,
    val abi: String,
    val androidVersion: String,
    val deviceModel: String,
) {
    val totalRamGb: Double get() = totalRamBytes / 1_073_741_824.0
}

/** One downloadable GGUF preset (hosted on Hugging Face, official Qwen GGUF repos). */
data class ModelPreset(
    val id: String,
    val displayName: String,
    val fileName: String,
    val url: String,
    val approxSizeMb: Int,
    /** Smallest total RAM (GB) this preset is a sensible default for. */
    val minRamGb: Double,
)

object ModelCatalog {
    val PRESETS: List<ModelPreset> = listOf(
        ModelPreset(
            id = "qwen2.5-0.5b-q4_k_m",
            displayName = "Qwen2.5 0.5B Instruct · Q4_K_M (tiny, fast)",
            fileName = "qwen2.5-0.5b-instruct-q4_k_m.gguf",
            url = "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf",
            approxSizeMb = 397,
            minRamGb = 2.0,
        ),
        ModelPreset(
            id = "qwen2.5-1.5b-q4_k_m",
            displayName = "Qwen2.5 1.5B Instruct · Q4_K_M (balanced)",
            fileName = "qwen2.5-1.5b-instruct-q4_k_m.gguf",
            url = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
            approxSizeMb = 986,
            minRamGb = 4.0,
        ),
        ModelPreset(
            id = "qwen2.5-3b-q4_k_m",
            displayName = "Qwen2.5 3B Instruct · Q4_K_M (smart, needs RAM)",
            fileName = "qwen2.5-3b-instruct-q4_k_m.gguf",
            url = "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf",
            approxSizeMb = 1930,
            minRamGb = 6.0,
        ),
        ModelPreset(
            id = "qwen2.5-7b-q4_k_m",
            displayName = "Qwen2.5 7B Instruct · Q4_K_M (best quality, heavy)",
            fileName = "qwen2.5-7b-instruct-q4_k_m.gguf",
            url = "https://huggingface.co/Qwen/Qwen2.5-7B-Instruct-GGUF/resolve/main/qwen2.5-7b-instruct-q4_k_m.gguf",
            approxSizeMb = 4685,
            minRamGb = 10.0,
        ),
    )

    fun byId(id: String): ModelPreset? = PRESETS.firstOrNull { it.id == id }
    fun byFileName(fileName: String): ModelPreset? = PRESETS.firstOrNull { it.fileName == fileName }
}

data class Recommendation(
    val preset: ModelPreset,
    val contextSize: Int,
    val threads: Int,
    val note: String,
)

/**
 * Rule-based recommendation from the phone's real configuration.
 *
 * Reasoning baked in:
 *  - GGUF weights are mmap'd, so file size is not the whole RAM story, but
 *    the KV cache + activations + Android's per-app budget still grow with
 *    model size and context. We stay conservative: a model that OOM-kills
 *    is useless, a slightly smaller model that always runs is not.
 *  - CPU inference (NEON on arm64) is the reliable path on phones; mobile
 *    GPU offload (Vulkan/OpenCL) is inconsistent across chipsets.
 *  - Threads: all-but-one core (max 8) leaves headroom for the server/UI
 *    threads and avoids thermal meltdown from oversubscription.
 */
object DeviceRecommender {

    fun recommendThreads(cpuCores: Int): Int =
        if (cpuCores <= 1) 1 else (cpuCores - 1).coerceIn(1, 8)

    fun recommend(profile: DeviceProfile): Recommendation {
        val ram = profile.totalRamGb
        val threads = recommendThreads(profile.cpuCores)
        val presets = ModelCatalog.PRESETS

        return when {
            ram < 4.5 -> Recommendation(
                preset = presets[0], // 0.5B
                contextSize = 4096,
                threads = threads,
                note = "Less than ~4.5 GB RAM: the 0.5B Q4 model is the safe choice. " +
                    "It is small and fast; larger models risk being killed by Android.",
            )

            ram < 7.0 -> Recommendation(
                preset = presets[1], // 1.5B
                contextSize = if (ram >= 5.5) 4096 else 2048,
                threads = threads,
                note = "Mid-range RAM: 1.5B Q4 fits comfortably and is noticeably " +
                    "smarter than 0.5B. Context is sized to leave headroom.",
            )

            ram < 10.0 -> Recommendation(
                preset = presets[2], // 3B
                contextSize = if (ram >= 8.0) 4096 else 2048,
                threads = threads,
                note = "8 GB-class phone: 3B Q4 gives good quality and speed on " +
                    "phone CPUs. Keep the charger plugged in for long generations.",
            )

            else -> Recommendation(
                preset = presets[3], // 7B
                contextSize = 4096,
                threads = threads,
                note = "10 GB+ RAM: 7B Q4 fits and produces the best on-device " +
                    "answers. Expect slower tokens/sec than the smaller models.",
            )
        }
    }
}
