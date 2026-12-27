package com.hrhabib.androidai.inference

/**
 * Normalizes streaming-engine output into deltas.
 *
 * LiteRT-LM's `MessageCallback` and MediaPipe's `ProgressListener`
 * report token streaming in one of two shapes depending on version
 * and model: either each callback carries only the newly decoded
 * chunk, or it carries the full text generated so far. This helper
 * handles both: given the newest [chunk] and everything already
 * forwarded ([emitted]), it returns the piece that is new to the
 * client right now and updates [emitted] accordingly.
 *
 * Pure Kotlin — unit-tested on the JVM.
 */
object StreamDelta {

    fun delta(chunk: String, emitted: StringBuilder): String {
        if (chunk.isEmpty()) return ""
        val soFar = emitted.toString()
        return if (chunk.startsWith(soFar)) {
            // Cumulative style: chunk contains everything already sent.
            emitted.setLength(0)
            emitted.append(chunk)
            chunk.substring(soFar.length)
        } else {
            // Incremental style: chunk is itself the new piece.
            emitted.append(chunk)
            chunk
        }
    }
}
