package com.autorecdav.ai

import android.content.Context
import com.autorecdav.model.AppConfig
import com.autorecdav.playback.TimelinePlanner
import com.autorecdav.util.AppLogger
import com.autorecdav.util.SecurePrefs
import com.autorecdav.webdav.WebDavClient
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class ChunkTranscribeState {
    PENDING,
    RUNNING,
    DONE,
    FAILED
}

data class ChunkTranscribeItem(
    val fileName: String,
    val isCall: Boolean,
    val sizeBytes: Long,
    val remoteRelativePath: String,
    val state: ChunkTranscribeState,
    val segmentCount: Int = 0,
    val charCount: Int = 0,
    val error: String = ""
)

data class TranscribeProgress(
    val dateStr: String = "",
    val isRunning: Boolean = false,
    val currentFile: String = "",
    val statusText: String = "空闲",
    val items: List<ChunkTranscribeItem> = emptyList()
) {
    val totalCount: Int get() = items.size
    val doneCount: Int get() = items.count { it.state == ChunkTranscribeState.DONE }
    val failedCount: Int get() = items.count { it.state == ChunkTranscribeState.FAILED }
    val pendingCount: Int get() = items.count { it.state == ChunkTranscribeState.PENDING }
    val percent: Int get() = if (totalCount == 0) 0 else ((doneCount * 100) / totalCount).coerceIn(0, 100)
}

/**
 * 独立异步自动转文字管理器（纯加法，与 RecordingService 彻底解耦）：
 * - 按日扫描 WebDAV 切片与已有 transcript_YYYYMMDD.json，精准区分「已转写 / 转写中 / 待转写 / 失败」
 * - 逐片增量调用独立 ASR 接口，每完成 1 片立即保存本地并可选回写云端 JSON（断点续跑零浪费）
 * - 支持一键启动、随时取消与单切片优先重转
 */
object AutoTranscribeManager {
    private val executor = Executors.newSingleThreadExecutor()
    private val runningFlag = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private val listeners = CopyOnWriteArrayList<(TranscribeProgress) -> Unit>()

    @Volatile
    var latestProgress: TranscribeProgress = TranscribeProgress()
        private set

    fun addListener(listener: (TranscribeProgress) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (TranscribeProgress) -> Unit) {
        listeners.remove(listener)
    }

    fun isRunning(): Boolean = runningFlag.get()

    fun stop() {
        cancelRequested.set(true)
        publish(latestProgress.copy(statusText = "正在停止当前切片..."))
    }

    fun buildStatusList(
        remoteFiles: List<com.autorecdav.playback.RemoteRecordingEntry>,
        bundle: DayTranscriptBundle,
        failedMap: Map<String, String> = emptyMap(),
        runningFile: String = ""
    ): List<ChunkTranscribeItem> {
        val segsByFile = bundle.segments.groupBy { it.fileName }
        return remoteFiles.sortedBy { it.fileName }.map { entry ->
            val segs = segsByFile[entry.fileName]
            val err = failedMap[entry.fileName].orEmpty()
            val state = when {
                entry.fileName == runningFile -> ChunkTranscribeState.RUNNING
                segs != null && segs.isNotEmpty() -> ChunkTranscribeState.DONE
                err.isNotEmpty() -> ChunkTranscribeState.FAILED
                else -> ChunkTranscribeState.PENDING
            }
            ChunkTranscribeItem(
                fileName = entry.fileName,
                isCall = entry.fileName.startsWith("call_"),
                sizeBytes = entry.sizeBytes,
                remoteRelativePath = entry.remoteRelativePath,
                state = state,
                segmentCount = segs?.size ?: 0,
                charCount = segs?.sumOf { it.text.length } ?: 0,
                error = err
            )
        }
    }

    fun refreshDayProgress(context: Context, dateStr: String) {
        val appCtx = context.applicationContext
        executor.execute {
            runCatching {
                val cfg = SecurePrefs(appCtx).loadConfig()
                if (!cfg.isWebDavConfigured) {
                    publish(TranscribeProgress(dateStr = dateStr, statusText = "尚未配置 WebDAV"))
                    return@execute
                }
                val dav = WebDavClient(cfg.webDavUrl, cfg.username, cfg.password, 15_000, 45_000)
                val datePath = dateStr.replace('-', '/')
                val compact = dateStr.replace("-", "")
                val remoteDay = WebDavClient.joinPaths(cfg.remoteBaseDir, datePath)
                val remoteEntries = dav.listRecordingsInDir(remoteDay)
                val dir = File(appCtx.filesDir, "ai_cache/$dateStr").apply { mkdirs() }
                val localJsonFile = File(dir, "transcript_$compact.json")

                // 若本地无缓存则尝试拉取云端 transcript JSON
                if (!localJsonFile.exists()) {
                    val cloudJson = runCatching { dav.downloadText(WebDavClient.joinPaths(remoteDay, "transcript_$compact.json")) }.getOrNull()
                    if (!cloudJson.isNullOrBlank()) {
                        localJsonFile.writeText(cloudJson)
                    }
                }
                val bundle = if (localJsonFile.exists()) {
                    runCatching { DayTranscriptBundle.fromJsonString(localJsonFile.readText(), dateStr) }.getOrNull()
                        ?: DayTranscriptBundle(dateStr)
                } else {
                    DayTranscriptBundle(dateStr)
                }

                val items = buildStatusList(remoteEntries, bundle)
                val summary = "共 ${items.size} 片 · 已转 ${items.count { it.state == ChunkTranscribeState.DONE }} · 待转 ${items.count { it.state == ChunkTranscribeState.PENDING }}"
                publish(
                    TranscribeProgress(
                        dateStr = dateStr,
                        isRunning = runningFlag.get(),
                        currentFile = "",
                        statusText = summary,
                        items = items
                    )
                )
            }.onFailure { e ->
                publish(latestProgress.copy(dateStr = dateStr, isRunning = runningFlag.get(), statusText = "刷新失败: ${e.message}"))
            }
        }
    }

    fun startBatch(context: Context, dateStr: String, onlySingleFile: String? = null) {
        if (!runningFlag.compareAndSet(false, true)) return
        cancelRequested.set(false)
        val appCtx = context.applicationContext

        executor.execute {
            val failedMap = mutableMapOf<String, String>()
            var lastItems: List<ChunkTranscribeItem> = emptyList()
            try {
                val cfg = SecurePrefs(appCtx).loadConfig()
                if (!cfg.isWebDavConfigured) {
                    throw IllegalStateException("请先在主页配置 WebDAV")
                }
                if (!cfg.isAsrConfigured) {
                    throw IllegalStateException("请先配置独立转文字 API (ASR)")
                }
                val dav = WebDavClient(cfg.webDavUrl, cfg.username, cfg.password, 20_000, 120_000)
                val asr = AsrApiClient(cfg.asrApiBase, cfg.asrApiKey, cfg.asrModel, cfg.asrCallModel)
                val datePath = dateStr.replace('-', '/')
                val compact = dateStr.replace("-", "")
                val remoteDay = WebDavClient.joinPaths(cfg.remoteBaseDir, datePath)
                val dir = File(appCtx.filesDir, "ai_cache/$dateStr").apply { mkdirs() }
                val localJsonFile = File(dir, "transcript_$compact.json")

                publish(TranscribeProgress(dateStr, true, "", "正在扫描云端切片与进度..."))
                val remoteEntries = dav.listRecordingsInDir(remoteDay)
                val cloudJson = runCatching { dav.downloadText(WebDavClient.joinPaths(remoteDay, "transcript_$compact.json")) }.getOrNull()
                if (!cloudJson.isNullOrBlank() && !localJsonFile.exists()) {
                    localJsonFile.writeText(cloudJson)
                }

                var bundle = if (localJsonFile.exists()) {
                    runCatching { DayTranscriptBundle.fromJsonString(localJsonFile.readText(), dateStr) }.getOrNull()
                        ?: DayTranscriptBundle(dateStr)
                } else {
                    DayTranscriptBundle(dateStr)
                }

                val segsByFile = bundle.segments.groupBy { it.fileName }.toMutableMap()
                val targets = remoteEntries.filter { entry ->
                    if (onlySingleFile != null) {
                        entry.fileName == onlySingleFile
                    } else {
                        segsByFile[entry.fileName].isNullOrEmpty()
                    }
                }.sortedBy { it.fileName }

                lastItems = buildStatusList(remoteEntries, bundle, failedMap)
                publish(TranscribeProgress(dateStr, true, "", "发现 ${targets.size} 个待转写切片", lastItems))

                val tmpDir = File(appCtx.cacheDir, "asr_auto_tmp").apply { mkdirs() }
                var completedThisRun = 0

                for (entry in targets) {
                    if (cancelRequested.get()) {
                        AppLogger.log("ASR", "用户已停止自动转写")
                        break
                    }
                    lastItems = buildStatusList(remoteEntries, bundle, failedMap, runningFile = entry.fileName)
                    publish(
                        TranscribeProgress(
                            dateStr = dateStr,
                            isRunning = true,
                            currentFile = entry.fileName,
                            statusText = "正在转写: ${entry.fileName}",
                            items = lastItems
                        )
                    )

                    val tmpAudio = File(tmpDir, entry.fileName)
                    try {
                        dav.downloadFile(entry.remoteRelativePath, tmpAudio)
                        val startSec = TimelinePlanner.parseStartSecOfDay(entry.fileName) ?: 0.0
                        val isCall = entry.fileName.startsWith("call_")
                        val estDur = TimelinePlanner.estimateDurationSec(entry.sizeBytes, cfg.profile.bitRateBps)
                        val newSegs = asr.transcribeFile(tmpAudio, dateStr, startSec, isCall, estDur)
                        segsByFile[entry.fileName] = newSegs
                        failedMap.remove(entry.fileName)

                        bundle = DayTranscriptBundle(
                            dateStr = dateStr,
                            asrModel = cfg.asrModel,
                            asrCallModel = cfg.asrCallModel,
                            llmModel = bundle.llmModel,
                            segments = segsByFile.values.flatten().sortedBy { it.startSecOfDay }
                        )
                        val jsonStr = bundle.toJsonString()
                        localJsonFile.writeText(jsonStr)
                        completedThisRun++

                        if (cfg.aiAutoSyncSummary) {
                            runCatching {
                                dav.uploadText(
                                    jsonStr,
                                    WebDavClient.joinPaths(remoteDay, "transcript_$compact.json"),
                                    "application/json; charset=utf-8"
                                )
                            }.onFailure {
                                AppLogger.log("ASR", "同步 transcript JSON 失败: ${it.message}")
                            }
                        }
                        AppLogger.log("ASR", "已完成转写: ${entry.fileName} (${newSegs.size} 条)")
                    } catch (e: Exception) {
                        val msg = e.message ?: e.javaClass.simpleName
                        failedMap[entry.fileName] = msg
                        AppLogger.log("ASR", "转写失败 ${entry.fileName}: $msg")
                        // 余额不足或认证失败时立即中止，避免无意义刷屏
                        if (msg.contains("401") || msg.contains("402")) {
                            lastItems = buildStatusList(remoteEntries, bundle, failedMap)
                            publish(TranscribeProgress(dateStr, false, "", "已中止：$msg", lastItems))
                            return@execute
                        }
                    } finally {
                        tmpAudio.delete()
                    }
                }

                lastItems = buildStatusList(remoteEntries, bundle, failedMap)
                val finalMsg = if (cancelRequested.get()) {
                    "已停止（本次完成 $completedThisRun 片）"
                } else {
                    "本轮完成 $completedThisRun 片 · 已转 ${lastItems.count { it.state == ChunkTranscribeState.DONE }}/${lastItems.size}"
                }
                publish(TranscribeProgress(dateStr, false, "", finalMsg, lastItems))
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                AppLogger.log("ASR", "自动转写任务异常: $msg")
                publish(TranscribeProgress(dateStr, false, "", "异常: $msg", lastItems))
            } finally {
                runningFlag.set(false)
                cancelRequested.set(false)
            }
        }
    }

    private fun publish(p: TranscribeProgress) {
        latestProgress = p
        listeners.forEach { runCatching { it.invoke(p) } }
    }
}
