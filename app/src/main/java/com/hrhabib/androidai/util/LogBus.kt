package com.hrhabib.androidai.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/** Tiny process-wide log: a bounded ring buffer plus live listeners (the UI). */
object LogBus {

    private const val MAX_LINES = 200

    private val buffer = ArrayDeque<String>()
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val formatter = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun log(message: String) {
        val line = synchronized(formatter) { formatter.format(Date()) } + "  " + message
        buffer.addLast(line)
        while (buffer.size > MAX_LINES) buffer.removeFirst()
        for (listener in listeners) {
            try {
                listener(line)
            } catch (_: Exception) {
            }
        }
    }

    fun addListener(listener: (String) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (String) -> Unit) {
        listeners.remove(listener)
    }

    @Synchronized
    fun recent(): List<String> = buffer.toList()
}
