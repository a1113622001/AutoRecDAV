package com.autorecdav.playback

import java.util.regex.Pattern

enum class RecordingSource {
    REMOTE,
    LOCAL_QUEUE
}

data class RemoteRecordingEntry(
    val fileName: String,
    val sizeBytes: Long,
    val remoteRelativePath: String,
    val remoteUrl: String
)

data class TimelineSegment(
    val fileName: String,
    val uri: String,
    val source: RecordingSource,
    val sizeBytes: Long,
    val startSecOfDay: Double,
    val durationSec: Double,
    val exactDuration: Boolean = false,
    val isCallRecording: Boolean = fileName.startsWith("call_")
) {
    val endSecOfDay: Double
        get() = (startSecOfDay + durationSec).coerceAtMost(SECONDS_IN_DAY)

    companion object {
        const val SECONDS_IN_DAY = 86_400.0
    }
}

data class SeekTarget(
    val segmentIndex: Int,
    val offsetMs: Long,
    val jumpedGap: Boolean,
    val targetSecOfDay: Double
)

/**
 * 纯 JVM 24 小时时间轴规划与无缝定位引擎：
 * - 解析文件名 rec_YYYYMMDD_HHMMSS.ext 获取当天精确起始秒数
 * - 合并云端 + 本地待传切片并按文件名去重（优先云端）
 * - 基于文件大小与码率估算初始时长，并与下一切片起点对齐防重叠
 * - 支持任意秒数拖动定位，落在空档时自动吸附到下一段切片开头
 */
object TimelinePlanner {
    private val NAME_TIME_PATTERN = Pattern.compile("^(?:rec|call)_(\\d{4})(\\d{2})(\\d{2})_(\\d{2})(\\d{2})(\\d{2})(?:_\\d+)?\\.[a-zA-Z0-9]+$")
    private const val CONTAINER_OVERHEAD_RATIO = 0.96

    fun parseStartSecOfDay(fileName: String): Double? {
        val m = NAME_TIME_PATTERN.matcher(fileName)
        if (!m.matches()) return null
        val h = m.group(4)?.toIntOrNull() ?: return null
        val min = m.group(5)?.toIntOrNull() ?: return null
        val sec = m.group(6)?.toIntOrNull() ?: return null
        if (h !in 0..23 || min !in 0..59 || sec !in 0..59) return null
        return (h * 3600 + min * 60 + sec).toDouble()
    }

    fun matchesDate(fileName: String, datePath: String): Boolean {
        val m = NAME_TIME_PATTERN.matcher(fileName)
        if (!m.matches()) return false
        val y = m.group(1)
        val mo = m.group(2)
        val d = m.group(3)
        return "$y/$mo/$d" == datePath.trim('/')
    }

    fun estimateDurationSec(sizeBytes: Long, bitRateBps: Int): Double {
        val safeRate = bitRateBps.coerceAtLeast(16_000)
        val bytesPerSec = safeRate / 8.0
        val estimated = (sizeBytes * CONTAINER_OVERHEAD_RATIO) / bytesPerSec
        return estimated.coerceIn(1.0, 4 * 3600.0)
    }

    fun buildDaySegments(
        remoteEntries: List<RemoteRecordingEntry>,
        localEntries: List<TimelineSegment>,
        datePath: String,
        defaultBitRateBps: Int = 64_000
    ): List<TimelineSegment> {
        val mergedByName = LinkedHashMap<String, TimelineSegment>()

        for (entry in remoteEntries) {
            if (!matchesDate(entry.fileName, datePath)) continue
            val startSec = parseStartSecOfDay(entry.fileName) ?: continue
            val dur = estimateDurationSec(entry.sizeBytes, defaultBitRateBps)
            mergedByName[entry.fileName] = TimelineSegment(
                fileName = entry.fileName,
                uri = entry.remoteUrl,
                source = RecordingSource.REMOTE,
                sizeBytes = entry.sizeBytes,
                startSecOfDay = startSec,
                durationSec = dur,
                exactDuration = false
            )
        }

        for (local in localEntries) {
            if (!matchesDate(local.fileName, datePath)) continue
            // 同名文件优先云端
            if (!mergedByName.containsKey(local.fileName)) {
                mergedByName[local.fileName] = local
            }
        }

        val sorted = mergedByName.values.sortedBy { it.startSecOfDay }
        return clampOverlaps(sorted)
    }

    fun clampOverlaps(sortedSegments: List<TimelineSegment>): List<TimelineSegment> {
        if (sortedSegments.size <= 1) return sortedSegments
        val result = ArrayList<TimelineSegment>(sortedSegments.size)
        for (i in sortedSegments.indices) {
            val cur = sortedSegments[i]
            val maxEnd = if (i + 1 < sortedSegments.size) {
                sortedSegments[i + 1].startSecOfDay
            } else {
                TimelineSegment.SECONDS_IN_DAY
            }
            val clampedDur = (cur.startSecOfDay + cur.durationSec).coerceAtMost(maxEnd) - cur.startSecOfDay
            result.add(
                cur.copy(durationSec = clampedDur.coerceAtLeast(1.0))
            )
        }
        return result
    }

    fun updateSegmentDuration(
        segments: List<TimelineSegment>,
        index: Int,
        exactDurationSec: Double
    ): List<TimelineSegment> {
        if (index !in segments.indices || exactDurationSec <= 0.0) return segments
        val mutable = segments.toMutableList()
        val old = mutable[index]
        mutable[index] = old.copy(durationSec = exactDurationSec, exactDuration = true)
        return clampOverlaps(mutable)
    }

    fun resolveSeekTarget(segments: List<TimelineSegment>, secOfDay: Double): SeekTarget? {
        if (segments.isEmpty()) return null
        val target = secOfDay.coerceIn(0.0, TimelineSegment.SECONDS_IN_DAY)

        // 1) 精确命中某切片
        for (i in segments.indices) {
            val seg = segments[i]
            if (target >= seg.startSecOfDay && target <= seg.endSecOfDay) {
                val offsetMs = ((target - seg.startSecOfDay) * 1000.0).toLong()
                    .coerceIn(0L, (seg.durationSec * 1000.0).toLong())
                return SeekTarget(i, offsetMs, jumpedGap = false, targetSecOfDay = target)
            }
        }

        // 2) 落在空档：自动吸附到后面最近一片的开头
        for (i in segments.indices) {
            if (segments[i].startSecOfDay > target) {
                return SeekTarget(i, 0L, jumpedGap = true, targetSecOfDay = segments[i].startSecOfDay)
            }
        }

        // 3) 拖到了当天最后一片之后：停在最后一片末尾前 3 秒
        val lastIdx = segments.lastIndex
        val last = segments[lastIdx]
        val tailOffset = ((last.durationSec - 3.0).coerceAtLeast(0.0) * 1000.0).toLong()
        return SeekTarget(lastIdx, tailOffset, jumpedGap = true, targetSecOfDay = last.startSecOfDay + tailOffset / 1000.0)
    }

    fun totalCoveredSeconds(segments: List<TimelineSegment>): Double {
        return segments.sumOf { it.durationSec }
    }

    fun formatSecOfDay(secOfDay: Double, includeSeconds: Boolean = true): String {
        val clamped = secOfDay.coerceIn(0.0, TimelineSegment.SECONDS_IN_DAY - 0.001).toLong()
        val h = clamped / 3600
        val m = (clamped % 3600) / 60
        val s = clamped % 60
        return if (includeSeconds) {
            String.format(java.util.Locale.US, "%02d:%02d:%02d", h, m, s)
        } else {
            String.format(java.util.Locale.US, "%02d:%02d", h, m)
        }
    }
}
