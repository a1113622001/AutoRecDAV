package com.autorecdav.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.autorecdav.playback.RemoteRecordingEntry
import com.autorecdav.playback.TimelinePlanner
import com.autorecdav.util.AppLogger
import com.autorecdav.util.SecurePrefs
import com.autorecdav.webdav.WebDavClient
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class ChunkTranscribeState {
    PENDING,
    RUNNING,
    DONE,
    NO_SPEECH,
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
    val noSpeechCount: Int get() = items.count { it.state == ChunkTranscribeState.NO_SPEECH }
    val failedCount: Int get() = items.count { it.state == ChunkTranscribeState.FAILED }
    val pendingCount: Int get() = items.count { it.state == ChunkTranscribeState.PENDING }
    val completedCount: Int get() = doneCount + noSpeechCount
    val percent: Int get() = if (totalCount == 0) 0 else ((completedCount * 100) / totalCount).coerceIn(0, 100)
}

/**
 * 独立异步自动转文字管理器（纯加法，与 RecordingService 彻底解耦）：
 * - 按日合并本地与云端 transcript_YYYYMMDD.json（含 empty_files 无有效人声记录）
 * - 持久化 failed_files.json 保留失败原因，避免刷新后退回待转写误导用户
 * - 已判定无有效人声的切片标记为 NO_SPEECH，不再无限重复下载上传浪费流量（仍可手动点击强制重转）
 */
object AutoTranscribeManager {
    private const val FAILED_MAP_FILE = "failed_files.json"
    private const val STAGED_TMP_DIR = "asr_auto_tmp"
    private const val SYNC_EVERY_N_CHUNKS = 5
    private const val MAX_STAGED_AGE_MS = 6L * 60L * 60L * 1000L
    private const val MAX_STAGED_DIR_BYTES = 150L * 1024L * 1024L

    private val executor = Executors.newSingleThreadExecutor()
    private val runningFlag = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private val pendingAutoDates = ConcurrentHashMap.newKeySet<String>()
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
        pendingAutoDates.clear()
        publish(latestProgress.copy(statusText = "正在停止当前切片..."))
    }

    /**
     * 在本地切片刚上传并校验通过后暂存副本到 cache/asr_auto_tmp，供自动转写直接读取，
     * 消除「上传 WebDAV → 立刻重新下载回手机 → 再上传 ASR」的双倍无线电功耗。
     */
    fun stageLocalAudio(context: Context, sourceFile: File) {
        if (!sourceFile.exists() || !sourceFile.isFile || sourceFile.length() <= 0L) return
        val tmpDir = File(context.applicationContext.cacheDir, STAGED_TMP_DIR).apply { mkdirs() }
        cleanupStaleStagedFiles(tmpDir, protectName = sourceFile.name)
        val target = File(tmpDir, sourceFile.name)
        if (target.exists() && target.length() == sourceFile.length()) return
        val stage = File(tmpDir, "${sourceFile.name}.stage")
        try {
            sourceFile.inputStream().use { input ->
                stage.outputStream().use { output -> input.copyTo(output, 32 * 1024) }
            }
            if (stage.length() != sourceFile.length()) {
                stage.delete()
                return
            }
            if (target.exists()) target.delete()
            if (!stage.renameTo(target)) {
                stage.copyTo(target, overwrite = true)
                stage.delete()
            }
        } catch (e: Exception) {
            runCatching { stage.delete() }
            AppLogger.log("ASR", "暂存本地待转写音频失败 ${sourceFile.name}: ${e.message}")
        }
    }

    internal fun cleanupStaleStagedFiles(
        tmpDir: File,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = MAX_STAGED_AGE_MS,
        maxDirBytes: Long = MAX_STAGED_DIR_BYTES,
        protectName: String? = null
    ) {
        val files = tmpDir.listFiles { f -> f.isFile }?.toMutableList() ?: return
        val iter = files.iterator()
        while (iter.hasNext()) {
            val f = iter.next()
            if (f.name == protectName) continue
            val isStaleStage = f.name.endsWith(".stage") && nowMs - f.lastModified() >= 10 * 60_000L
            val isExpired = nowMs - f.lastModified() >= maxAgeMs
            if (isStaleStage || isExpired) {
                runCatching { f.delete() }
                iter.remove()
            }
        }
        var totalBytes = files.sumOf { it.length() }
        if (totalBytes <= maxDirBytes) return
        val evictable = files.filter { it.name != protectName && !it.name.endsWith(".stage") }
            .sortedBy { it.lastModified() }
        for (f in evictable) {
            if (totalBytes <= maxDirBytes) break
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) {
                totalBytes -= len
            }
        }
    }

    internal fun selectTargets(
        remoteFiles: List<RemoteRecordingEntry>,
        bundle: DayTranscriptBundle,
        failedMap: Map<String, String> = emptyMap(),
        onlySingleFile: String? = null,
        skipFailed: Boolean = false
    ): List<RemoteRecordingEntry> {
        val segsByFile = bundle.segments.groupBy { it.fileName }
        return remoteFiles.filter { entry ->
            if (onlySingleFile != null) {
                entry.fileName == onlySingleFile
            } else {
                segsByFile[entry.fileName].isNullOrEmpty() &&
                    entry.fileName !in bundle.emptyFiles &&
                    (!skipFailed || !failedMap.containsKey(entry.fileName))
            }
        }.sortedBy { it.fileName }
    }

    private fun isWifiConnected(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }.getOrDefault(false)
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
                entry.fileName in bundle.emptyFiles -> ChunkTranscribeState.NO_SPEECH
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

    private fun loadFailedMap(dir: File): MutableMap<String, String> {
        val f = File(dir, FAILED_MAP_FILE)
        if (!f.exists()) return mutableMapOf()
        return runCatching {
            val obj = JSONObject(f.readText())
            val out = mutableMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k, "")
                if (v.isNotBlank()) out[k] = v
            }
            out
        }.getOrDefault(mutableMapOf())
    }

    private fun saveFailedMap(dir: File, map: Map<String, String>) {
        val f = File(dir, FAILED_MAP_FILE)
        if (map.isEmpty()) {
            runCatching { if (f.exists()) f.delete() }
            return
        }
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        runCatching { f.writeText(obj.toString(2)) }
    }

    private fun loadMergedBundle(
        dav: WebDavClient,
        remoteDay: String,
        localJsonFile: File,
        compact: String,
        dateStr: String
    ): DayTranscriptBundle {
        val localBundle = if (localJsonFile.exists()) {
            runCatching { DayTranscriptBundle.fromJsonString(localJsonFile.readText(), dateStr) }.getOrNull()
        } else {
            null
        }
        val cloudJson = runCatching {
            dav.downloadText(WebDavClient.joinPaths(remoteDay, "transcript_$compact.json"))
        }.getOrNull()
        val cloudBundle = if (!cloudJson.isNullOrBlank()) {
            runCatching { DayTranscriptBundle.fromJsonString(cloudJson, dateStr) }.getOrNull()
        } else {
            null
        }
        val merged = when {
            localBundle != null && cloudBundle != null -> localBundle.mergeWith(cloudBundle)
            cloudBundle != null -> cloudBundle
            localBundle != null -> localBundle
            else -> DayTranscriptBundle(dateStr)
        }
        if (cloudBundle != null && merged != localBundle) {
            runCatching { localJsonFile.writeText(merged.toJsonString()) }
        }
        return merged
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

                val bundle = loadMergedBundle(dav, remoteDay, localJsonFile, compact, dateStr)
                val failedMap = loadFailedMap(dir)
                val items = buildStatusList(remoteEntries, bundle, failedMap)
                val done = items.count { it.state == ChunkTranscribeState.DONE }
                val noSpeech = items.count { it.state == ChunkTranscribeState.NO_SPEECH }
                val pending = items.count { it.state == ChunkTranscribeState.PENDING }
                val failed = items.count { it.state == ChunkTranscribeState.FAILED }
                val summary = "共 ${items.size} 片 · 已转 $done · 无声 $noSpeech · 待转 $pending" + if (failed > 0) " · 失败 $failed" else ""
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

    /**
     * 自动模式入口：支持跨午夜多日期排队，严格跳过 failedMap 与遵守 wifiOnly 开关。
     */
    fun startAutoForDates(context: Context, dates: Collection<String>) {
        val cleanDates = dates.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        if (cleanDates.isEmpty()) return
        val appCtx = context.applicationContext
        pendingAutoDates.addAll(cleanDates)
        if (!runningFlag.compareAndSet(false, true)) return
        cancelRequested.set(false)

        executor.execute {
            val processed = mutableSetOf<String>()
            try {
                while (!cancelRequested.get()) {
                    val nextDate = pendingAutoDates.filter { it !in processed }.minOrNull() ?: break
                    pendingAutoDates.remove(nextDate)
                    processed.add(nextDate)
                    runBatchForDate(appCtx, nextDate, onlySingleFile = null, autoMode = true)
                }
            } finally {
                // 移除本轮已处理日期，避免同一轮无限自激
                pendingAutoDates.removeAll(processed)
                runningFlag.set(false)
                cancelRequested.set(false)
            }
        }
    }

    fun startBatch(
        context: Context,
        dateStr: String,
        onlySingleFile: String? = null,
        autoMode: Boolean = false
    ) {
        if (autoMode && onlySingleFile == null) {
            startAutoForDates(context, listOf(dateStr))
            return
        }
        if (!runningFlag.compareAndSet(false, true)) return
        cancelRequested.set(false)
        val appCtx = context.applicationContext

        executor.execute {
            try {
                runBatchForDate(appCtx, dateStr, onlySingleFile = onlySingleFile, autoMode = autoMode)
            } finally {
                runningFlag.set(false)
                cancelRequested.set(false)
            }
        }
    }

    private fun runBatchForDate(
        appCtx: Context,
        dateStr: String,
        onlySingleFile: String?,
        autoMode: Boolean
    ) {
        val dir = File(appCtx.filesDir, "ai_cache/$dateStr").apply { mkdirs() }
        val failedMap = loadFailedMap(dir)
        var lastItems: List<ChunkTranscribeItem> = emptyList()
        try {
            val cfg = SecurePrefs(appCtx).loadConfig()
            if (!cfg.isWebDavConfigured) {
                throw IllegalStateException("请先在设置配置 WebDAV")
            }
            if (!cfg.isAsrConfigured) {
                throw IllegalStateException("请先配置独立转文字 API (ASR)")
            }
            if (autoMode && cfg.wifiOnly && !isWifiConnected(appCtx)) {
                AppLogger.log("ASR", "当前非 Wi-Fi 网络，按设置跳过自动转写 ($dateStr)")
                publish(latestProgress.copy(dateStr = dateStr, isRunning = false, statusText = "非 Wi-Fi 网络，已跳过自动转写"))
                return
            }

            val dav = WebDavClient(cfg.webDavUrl, cfg.username, cfg.password, 20_000, 120_000)
            val asr = AsrApiClient(cfg.asrApiBase, cfg.asrApiKey, cfg.asrModel, cfg.asrCallModel)
            val datePath = dateStr.replace('-', '/')
            val compact = dateStr.replace("-", "")
            val remoteDay = WebDavClient.joinPaths(cfg.remoteBaseDir, datePath)
            val localJsonFile = File(dir, "transcript_$compact.json")

            publish(TranscribeProgress(dateStr, true, "", "正在扫描云端切片与进度..."))
            val remoteEntries = dav.listRecordingsInDir(remoteDay)
            var bundle = loadMergedBundle(dav, remoteDay, localJsonFile, compact, dateStr)

            val segsByFile = bundle.segments.groupBy { it.fileName }.toMutableMap()
            val emptyFiles = bundle.emptyFiles.toMutableSet()
            val targets = selectTargets(
                remoteFiles = remoteEntries,
                bundle = bundle,
                failedMap = failedMap,
                onlySingleFile = onlySingleFile,
                skipFailed = autoMode && onlySingleFile == null
            )

            lastItems = buildStatusList(remoteEntries, bundle, failedMap)
            if (targets.isEmpty()) {
                val skippedFailed = if (autoMode) {
                    remoteEntries.count { segsByFile[it.fileName].isNullOrEmpty() && it.fileName !in emptyFiles && it.fileName in failedMap }
                } else {
                    0
                }
                val idleMsg = if (skippedFailed > 0) {
                    "无新增待转写切片（自动跳过已失败 $skippedFailed 片，可手动点击重试）"
                } else {
                    "当日无待转写切片"
                }
                if (autoMode) AppLogger.log("ASR", idleMsg)
                publish(TranscribeProgress(dateStr, false, "", idleMsg, lastItems))
                return
            }

            publish(TranscribeProgress(dateStr, true, "", "发现 ${targets.size} 个待转写切片", lastItems))

            val tmpDir = File(appCtx.cacheDir, STAGED_TMP_DIR).apply { mkdirs() }
            cleanupStaleStagedFiles(tmpDir)
            var completedThisRun = 0
            var noSpeechThisRun = 0
            var dirtySinceCloudSync = false
            var chunksSinceCloudSync = 0
            var abortedForAuth = false

            fun flushTranscriptToCloud() {
                if (!dirtySinceCloudSync || !cfg.aiAutoSyncSummary) return
                val payload = bundle.toJsonString()
                runCatching {
                    dav.uploadText(
                        payload,
                        WebDavClient.joinPaths(remoteDay, "transcript_$compact.json"),
                        "application/json; charset=utf-8"
                    )
                    dirtySinceCloudSync = false
                    chunksSinceCloudSync = 0
                }.onFailure {
                    AppLogger.log("ASR", "同步 transcript JSON 失败: ${it.message}")
                }
            }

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
                    val hasValidLocalCopy = tmpAudio.exists() && entry.sizeBytes > 0L && tmpAudio.length() == entry.sizeBytes
                    if (hasValidLocalCopy) {
                        AppLogger.log("ASR", "复用本地上传缓存，跳过重复下载: ${entry.fileName}")
                    } else {
                        if (tmpAudio.exists()) tmpAudio.delete()
                        dav.downloadFile(entry.remoteRelativePath, tmpAudio)
                    }
                    if (!tmpAudio.exists() || tmpAudio.length() == 0L) {
                        throw IllegalStateException("下载音频为空")
                    }
                    val startSec = TimelinePlanner.parseStartSecOfDay(entry.fileName) ?: 0.0
                    val isCall = entry.fileName.startsWith("call_")
                    val estDur = TimelinePlanner.estimateDurationSec(entry.sizeBytes, cfg.profile.bitRateBps)
                    val newSegs = asr.transcribeFile(
                        audioFile = tmpAudio,
                        dateStr = dateStr,
                        startSecOfDay = startSec,
                        isCall = isCall,
                        fallbackDurationSec = estDur,
                        shouldCancel = { cancelRequested.get() }
                    )

                    if (newSegs.isEmpty()) {
                        segsByFile.remove(entry.fileName)
                        emptyFiles.add(entry.fileName)
                        noSpeechThisRun++
                        AppLogger.log("ASR", "已识别无有效人声: ${entry.fileName}")
                    } else {
                        segsByFile[entry.fileName] = newSegs
                        emptyFiles.remove(entry.fileName)
                        completedThisRun++
                        AppLogger.log("ASR", "已完成转写: ${entry.fileName} (${newSegs.size} 条)")
                    }
                    failedMap.remove(entry.fileName)
                    saveFailedMap(dir, failedMap)

                    bundle = DayTranscriptBundle(
                        dateStr = dateStr,
                        asrModel = cfg.asrModel,
                        asrCallModel = cfg.asrCallModel,
                        llmModel = bundle.llmModel,
                        segments = segsByFile.values.flatten().sortedBy { it.startSecOfDay },
                        emptyFiles = emptyFiles.toSortedSet()
                    )
                    localJsonFile.writeText(bundle.toJsonString())
                    dirtySinceCloudSync = true
                    chunksSinceCloudSync++

                    if (chunksSinceCloudSync >= SYNC_EVERY_N_CHUNKS) {
                        flushTranscriptToCloud()
                    }
                } catch (_: AsrCancelledException) {
                    AppLogger.log("ASR", "用户已取消当前转写: ${entry.fileName}")
                    break
                } catch (e: Exception) {
                    val msg = e.message ?: e.javaClass.simpleName
                    failedMap[entry.fileName] = msg
                    saveFailedMap(dir, failedMap)
                    AppLogger.log("ASR", "转写失败 ${entry.fileName}: $msg")
                    // 余额不足或认证失败时立即中止，避免无意义刷屏
                    if (msg.contains("401") || msg.contains("402")) {
                        abortedForAuth = true
                        pendingAutoDates.clear()
                        flushTranscriptToCloud()
                        lastItems = buildStatusList(remoteEntries, bundle, failedMap)
                        publish(TranscribeProgress(dateStr, false, "", "已中止：$msg", lastItems))
                        return
                    }
                } finally {
                    tmpAudio.delete()
                }
            }

            if (!abortedForAuth) {
                flushTranscriptToCloud()
            }

            lastItems = buildStatusList(remoteEntries, bundle, failedMap)
            val doneTotal = lastItems.count { it.state == ChunkTranscribeState.DONE }
            val noSpeechTotal = lastItems.count { it.state == ChunkTranscribeState.NO_SPEECH }
            val finalMsg = if (cancelRequested.get()) {
                "已停止（本次有效 $completedThisRun · 无声 $noSpeechThisRun）"
            } else {
                "本轮完成：有效 $completedThisRun · 无声 $noSpeechThisRun | 合计已处理 ${doneTotal + noSpeechTotal}/${lastItems.size}"
            }
            publish(TranscribeProgress(dateStr, false, "", finalMsg, lastItems))
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            AppLogger.log("ASR", "自动转写任务异常: $msg")
            publish(TranscribeProgress(dateStr, false, "", "异常: $msg", lastItems))
        }
    }

    private fun publish(p: TranscribeProgress) {
        latestProgress = p
        listeners.forEach { runCatching { it.invoke(p) } }
    }
}
