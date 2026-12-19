package com.celpoint.core.common.logging

import com.celpoint.core.common.model.LogEntry
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

class RingBufferLogger(private val capacity: Int = 500) {
    private val lock = Any()
    private val buffer = ArrayDeque<LogEntry>(capacity)
    private val _stream = MutableSharedFlow<LogEntry>(extraBufferCapacity = 128)
    val stream: SharedFlow<LogEntry> = _stream.asSharedFlow()

    fun info(tag: String, message: String) = log("INFO", tag, message)
    fun warn(tag: String, message: String) = log("WARN", tag, message)
    fun error(tag: String, message: String) = log("ERROR", tag, message)

    fun log(level: String, tag: String, message: String) {
        val entry = LogEntry(
            timestampMs = System.currentTimeMillis(),
            level = level,
            tag = tag,
            message = message
        )
        synchronized(lock) {
            if (buffer.size >= capacity) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
        }
        _stream.tryEmit(entry)
    }

    fun recent(limit: Int = 100): List<LogEntry> {
        val safeLimit = limit.coerceIn(1, capacity)
        synchronized(lock) {
            return buffer.toList().takeLast(safeLimit).asReversed()
        }
    }
}
