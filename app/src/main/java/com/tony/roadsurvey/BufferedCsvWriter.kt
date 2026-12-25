package com.tony.roadsurvey

import android.os.SystemClock
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter

/**
 * Thread-safe, crash-resilient buffered CSV writer that flushes periodically
 * so a sudden stop or power drop loses at most ~1 second of telemetry.
 */
class BufferedCsvWriter(
    file: File,
    header: String,
    private val flushIntervalMs: Long = 1000L
) {
    private val lock = Any()
    private val writer: BufferedWriter = BufferedWriter(
        OutputStreamWriter(FileOutputStream(file), Charsets.UTF_8),
        64 * 1024
    )
    private var lastFlushMs: Long = SystemClock.elapsedRealtime()
    @Volatile
    private var closed = false
    @Volatile
    var rowCount: Long = 0L
        private set

    init {
        writer.write(header)
        writer.newLine()
        writer.flush()
    }

    fun writeLine(line: String) {
        synchronized(lock) {
            if (closed) return
            writer.write(line)
            writer.newLine()
            rowCount++
            val now = SystemClock.elapsedRealtime()
            if (now - lastFlushMs >= flushIntervalMs) {
                writer.flush()
                lastFlushMs = now
            }
        }
    }

    fun flush() {
        synchronized(lock) {
            if (closed) return
            writer.flush()
            lastFlushMs = SystemClock.elapsedRealtime()
        }
    }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            try {
                writer.flush()
            } finally {
                writer.close()
            }
        }
    }
}
