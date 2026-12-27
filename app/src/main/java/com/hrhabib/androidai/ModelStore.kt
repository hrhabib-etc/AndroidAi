package com.hrhabib.androidai

import com.hrhabib.androidai.inference.BackendKind
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** Small pure helpers (no Android APIs) so they are JVM-testable. */
fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB")
    var value = bytes / 1024.0
    var unit = 0
    while (value >= 1024.0 && unit < units.size - 1) {
        value /= 1024.0
        unit++
    }
    return String.format(java.util.Locale.US, "%.1f %s", value, units[unit])
}

/**
 * Sanitize a user-supplied model file name, keeping a recognized
 * model extension (.gguf / .litertlm / .task) and appending
 * [fallbackExtension] when the name carries none of them.
 */
fun sanitizeModelFileName(rawName: String, fallbackExtension: String = ".gguf"): String {
    var name = rawName.substringAfterLast('/').substringAfterLast('\\').trim()
    if (name.isEmpty()) name = "model$fallbackExtension"
    name = name.map { c ->
        if (c.isLetterOrDigit() || c == '.' || c == '-' || c == '_') c else '_'
    }.joinToString("")
    val known = listOf(".gguf", ".litertlm", ".task")
    if (known.none { name.lowercase().endsWith(it) }) name += fallbackExtension
    return name
}

fun sanitizeGgufFileName(rawName: String): String =
    sanitizeModelFileName(rawName, ".gguf")

/**
 * Owns the on-phone model directory (app-private storage).
 * Models are large (0.4–5 GB), so they are never bundled in the APK:
 * the user downloads a preset or imports a model file via the picker.
 * Supported formats: GGUF (llama.cpp), .litertlm (LiteRT-LM) and
 * .task (MediaPipe). Gemini Nano needs no file — AICore hosts it.
 */
class ModelStore(private val modelsDir: File) {

    fun ensureDir() {
        if (!modelsDir.exists()) modelsDir.mkdirs()
    }

    fun listModels(): List<File> = listModelsByExtension(".gguf")

    fun listLitertLmModels(): List<File> = listModelsByExtension(".litertlm")

    fun listMediaPipeModels(): List<File> = listModelsByExtension(".task")

    /** Models usable by [kind] (Gemini Nano has no files — AICore owns it). */
    fun listModelsForKind(kind: BackendKind): List<File> = when (kind) {
        BackendKind.LLAMA -> listModels()
        BackendKind.LITERTLM -> listLitertLmModels()
        BackendKind.MEDIAPIPE -> listMediaPipeModels()
        BackendKind.GEMINI_NANO -> emptyList()
    }

    fun listModelsByExtension(extension: String): List<File> {
        ensureDir()
        val ext = extension.lowercase()
        val files = modelsDir.listFiles() ?: return emptyList()
        return files
            .filter { it.isFile && it.name.lowercase().endsWith(ext) }
            .sortedBy { it.name.lowercase() }
    }

    fun fileFor(preset: ModelPreset): File = File(modelsDir, preset.fileName)

    fun isDownloaded(preset: ModelPreset): Boolean = fileFor(preset).exists()

    fun delete(file: File) {
        try {
            if (file.exists()) file.delete()
        } catch (_: Exception) {
        }
    }

    /**
     * Download a preset over HTTPS with redirect following (Hugging Face
     * resolve URLs redirect to a CDN). Writes to a `.part` file first so
     * a cancelled/failed download never looks like a complete model.
     * [onProgress] receives (bytesDone, bytesTotalOr-1).
     */
    fun download(
        preset: ModelPreset,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit,
        isCancelled: () -> Boolean,
    ): File {
        ensureDir()
        val connection = (URL(preset.url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 30_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "AndroidAi-Gateway/1.1 (Android on-device AI gateway)")
            setRequestProperty("Accept", "*/*")
        }
        val code = connection.responseCode
        if (code != HttpURLConnection.HTTP_OK) {
            connection.disconnect()
            throw IOException("Download failed: HTTP $code from ${preset.url}")
        }
        val total = connection.contentLengthLong // -1 if unknown
        val partFile = File(modelsDir, preset.fileName + ".part")
        if (partFile.exists()) partFile.delete()
        var done = 0L
        try {
            connection.inputStream.use { input ->
                partFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (isCancelled()) throw InterruptedIOException("Download cancelled")
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        onProgress(done, total)
                    }
                }
            }
        } catch (e: Exception) {
            partFile.delete()
            connection.disconnect()
            throw e
        }
        connection.disconnect()
        val destination = fileFor(preset)
        if (destination.exists()) destination.delete()
        if (!partFile.renameTo(destination)) {
            // Cross-device rename should not happen (same dir), but be safe.
            partFile.inputStream().use { input ->
                destination.outputStream().use { output -> input.copyTo(output) }
            }
            partFile.delete()
        }
        return destination
    }

    /** Copy an imported .gguf (from the SAF picker) into the models dir. */
    fun importStream(rawName: String, input: InputStream): File {
        ensureDir()
        val destination = File(modelsDir, sanitizeGgufFileName(rawName))
        input.use { source ->
            destination.outputStream().use { output -> source.copyTo(output) }
        }
        return destination
    }
}

class InterruptedIOException(message: String) : IOException(message)
