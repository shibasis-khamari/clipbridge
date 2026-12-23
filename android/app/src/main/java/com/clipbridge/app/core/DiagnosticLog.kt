package com.clipbridge.app.core

import java.io.File
import java.io.IOException
import java.time.Instant

/**
 * Thread-safe bounded diagnostic ring-buffer logger with optional file persistence.
 */
class DiagnosticLog(
    private val file: File? = null,
    private val maxLines: Int = 500
) {
    private val gate = Any()
    private val lines = ArrayDeque<String>(minOf(maxLines, 128))
    private var fileLineCount = 0
    private var directoryEnsured = false

    init {
        require(maxLines > 0) { "maxLines must be positive." }
    }

    fun info(message: String) = write("INFO", message)
    fun warn(message: String) = write("WARN", message)
    fun error(message: String) = write("ERROR", message)

    /**
     * Returns up to [count] of the most recent log lines in chronological order.
     */
    fun getRecentLines(count: Int = 100): List<String> {
        if (count <= 0) {
            return emptyList()
        }
        synchronized(gate) {
            if (lines.isEmpty()) {
                return emptyList()
            }
            val start = maxOf(0, lines.size - count)
            return lines.subList(start, lines.size).toList()
        }
    }

    private fun write(level: String, message: String) {
        val entry = "${Instant.now()} [$level] $message"
        synchronized(gate) {
            if (lines.size >= maxLines) {
                lines.removeFirst()
            }
            lines.addLast(entry)
            if (file != null) {
                persistLineLocked(entry)
            }
        }
    }

    private fun persistLineLocked(entry: String) {
        val target = file ?: return
        try {
            if (!directoryEnsured) {
                target.parentFile?.mkdirs()
                directoryEnsured = true
            }
            if (fileLineCount >= maxLines * 2) {
                target.writeText(lines.joinToString(separator = "\n", postfix = "\n"), Charsets.UTF_8)
                fileLineCount = lines.size
            } else {
                target.appendText(entry + "\n", Charsets.UTF_8)
                fileLineCount++
            }
        } catch (_: IOException) {
            // Logging failures must never interrupt clipboard syncing.
        } catch (_: SecurityException) {
            // Logging failures must never interrupt clipboard syncing.
        }
    }
}
