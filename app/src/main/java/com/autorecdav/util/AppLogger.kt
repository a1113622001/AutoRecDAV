package com.autorecdav.util

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

object AppLogger {
    private const val MAX_MEMORY_LINES = 150
    private const val MAX_LOG_FILE_BYTES = 512L * 1024L
    private const val LOG_FILE_NAME = "autorecdav.log"

    private val memoryLines = ArrayDeque<String>(MAX_MEMORY_LINES + 10)
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val lock = Any()
    @Volatile
    private var logFile: File? = null

    fun init(context: Context) {
        val dir = File(context.applicationContext.filesDir, "logs")
        if (!dir.exists()) dir.mkdirs()
        val f = File(dir, LOG_FILE_NAME)
        logFile = f
        synchronized(lock) {
            if (memoryLines.isEmpty() && f.exists()) {
                runCatching {
                    val lines = f.readLines()
                    lines.takeLast(MAX_MEMORY_LINES).forEach { memoryLines.addLast(it) }
                }
            }
        }
    }

    fun log(tag: String, message: String) {
        val sanitized = redactSecrets(message)
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "[$ts][$tag] $sanitized"
        synchronized(lock) {
            if (memoryLines.size >= MAX_MEMORY_LINES) {
                memoryLines.removeFirst()
            }
            memoryLines.addLast(line)
            val f = logFile
            if (f != null) {
                runCatching {
                    if (f.exists() && f.length() > MAX_LOG_FILE_BYTES) {
                        val keep = f.readLines().takeLast(200)
                        f.writeText(keep.joinToString("\n", postfix = "\n"))
                    }
                    f.appendText("$line\n")
                }
            }
        }
        listeners.forEach { runCatching { it.invoke() } }
    }

    fun getLines(): List<String> = synchronized(lock) { memoryLines.toList() }

    fun getFormattedText(): String = getLines().joinToString("\n")

    fun clear() {
        synchronized(lock) {
            memoryLines.clear()
            runCatching { logFile?.writeText("") }
        }
        listeners.forEach { runCatching { it.invoke() } }
    }

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    internal fun redactSecrets(input: String): String {
        return input
            .replace(Regex("(?i)(authorization\\s*[:=]\\s*(?:basic|bearer)\\s+)\\S+"), "$1***")
            .replace(Regex("(?i)(password\\s*[:=]\\s*)\\S+"), "$1***")
            .replace(Regex("\\b(?:sk|pk|ghp)-[A-Za-z0-9_]{12,}"), "***")
    }
}
