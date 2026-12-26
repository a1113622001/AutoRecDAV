package com.autorecdav.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.regex.Pattern

object FormatUtils {
    private val FILE_DATE_PATTERN = Pattern.compile("^(?:rec|call)_(\\d{4})(\\d{2})(\\d{2})_\\d{6}.*")

    fun isManagedAudioFileName(fileName: String): Boolean {
        return (fileName.startsWith("rec_") || fileName.startsWith("call_")) && !fileName.endsWith(".tmp")
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = 1_000.0
        val mb = kb * 1_000.0
        val gb = mb * 1_000.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.2f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.1f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    fun formatDuration(totalSeconds: Long): String {
        val sec = totalSeconds.coerceAtLeast(0L)
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) {
            String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    /**
     * 基于当前切片起始时间戳实时计算已录秒数；未在录音或时间戳无效时回退至快照值。
     * 防止系统时间回拨出现负数。
     */
    fun computeLiveElapsedSec(
        isRecordingNow: Boolean,
        chunkStartMs: Long,
        fallbackElapsedSec: Long = 0L,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        if (!isRecordingNow) return 0L
        if (chunkStartMs > 0L) {
            return ((nowMs - chunkStartMs) / 1000L).coerceAtLeast(0L)
        }
        return fallbackElapsedSec.coerceAtLeast(0L)
    }

    /**
     * 计算累计录音时长显示值（已完成秒数 + 当前切片实时秒数）。
     */
    fun computeCumulativeRecordedSec(
        completedSec: Long,
        isRecordingNow: Boolean,
        chunkStartMs: Long,
        fallbackElapsedSec: Long = 0L,
        nowMs: Long = System.currentTimeMillis()
    ): Long {
        val base = completedSec.coerceAtLeast(0L)
        return base + computeLiveElapsedSec(isRecordingNow, chunkStartMs, fallbackElapsedSec, nowMs)
    }

    fun formatTimestamp(timeMs: Long): String {
        if (timeMs <= 0L) return "无"
        return SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(timeMs))
    }

    fun buildRecordingFileName(extension: String, nowMs: Long = System.currentTimeMillis()): String {
        val safeExt = extension.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "").ifEmpty { "m4a" }
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
        return "rec_${ts}.${safeExt}"
    }

    /**
     * 从文件名 rec_YYYYMMDD_HHMMSS.ext 或 call_YYYYMMDD_HHMMSS.ext 提取 YYYY/MM/DD 归档子路径。
     * 若文件名不符合格式，则回退使用 fallbackTimeMs 对应的日期。
     */
    fun extractArchiveDatePath(fileName: String, fallbackTimeMs: Long = System.currentTimeMillis()): String {
        val matcher = FILE_DATE_PATTERN.matcher(fileName)
        if (matcher.matches()) {
            val year = matcher.group(1)
            val month = matcher.group(2)
            val day = matcher.group(3)
            return "$year/$month/$day"
        }
        return SimpleDateFormat("yyyy/MM/dd", Locale.US).format(Date(fallbackTimeMs))
    }

    fun sanitizeSingleFileName(raw: String): String {
        val cleaned = raw.trim().replace('\\', '/')
        val last = cleaned.substringAfterLast('/')
        require(last.isNotEmpty() && last != "." && last != "..") {
            "非法文件名: $raw"
        }
        return last
    }
}
