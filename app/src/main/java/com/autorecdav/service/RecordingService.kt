package com.autorecdav.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.StatFs
import com.autorecdav.R
import com.autorecdav.ai.AutoTranscribeManager
import com.autorecdav.model.AppConfig
import com.autorecdav.model.AudioProfile
import com.autorecdav.model.ServiceSnapshot
import com.autorecdav.playback.CallRecordingImporter
import com.autorecdav.ui.MainActivity
import com.autorecdav.util.AppLogger
import com.autorecdav.util.FormatUtils
import com.autorecdav.util.SecurePrefs
import com.autorecdav.webdav.UploadEngine
import com.autorecdav.webdav.WebDavClient
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class RecordingService : Service() {

    private lateinit var prefs: SecurePrefs
    private lateinit var notifManager: NotificationManager
    private lateinit var audioManager: AudioManager
    private var wakeLock: PowerManager.WakeLock? = null

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private val uploadExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private val isUploading = AtomicBoolean(false)
    private var isServiceRunning = false
    private var isRecordingNow = false
    private var recorder: MediaRecorder? = null
    private var mixerRecorder: InternalAudioMixerRecorder? = null
    private var mediaProjection: MediaProjection? = null
    private var projectionActive = false
    private var currentFile: File? = null
    private var activeProfile: AudioProfile = AudioProfile.AAC_64_MONO
    private var chunkStartMs = 0L
    private var sessionCompletedSec = 0L
    private var lastUploadTriggerMs = 0L
    private var lastCallScanMs = 0L
    private var silencedDetected = false
    private var waitingCallEnd = false
    private var lastNotifUpdateMs = 0L
    private var lastNotifText = ""
    private var resumeAttemptCount = 0

    private lateinit var recordingDir: File
    private lateinit var queueDir: File

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isServiceRunning) return
            onWatchdogTick()
            // 长切片模式适当放宽看门狗周期，减少息屏唤醒次数
            val chunkMin = prefs.loadChunkMinutesFast()
            val delayMs = if (chunkMin >= 10) WATCHDOG_LONG_INTERVAL_MS else WATCHDOG_INTERVAL_MS
            workerHandler?.postDelayed(this, delayMs)
        }
    }

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            if (!isServiceRunning || !isRecordingNow) return
            val selfSilenced = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                configs.any { it.isClientSilenced }
            } else {
                false
            }
            if (selfSilenced && !silencedDetected) {
                silencedDetected = true
                AppLogger.log("REC", "检测到麦克风被其他应用/通话抢占 (silenced)")
            } else if (!selfSilenced && silencedDetected) {
                silencedDetected = false
                AppLogger.log("REC", "麦克风抢占已解除，将在下个巡检周期确认状态")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)
        prefs = SecurePrefs(this)
        notifManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        recordingDir = File(filesDir, "recording").apply { mkdirs() }
        queueDir = File(filesDir, "queue").apply { mkdirs() }

        createNotificationChannels()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AutoRecDAV:MicWakeLock").apply {
            setReferenceCounted(false)
        }

        workerThread = HandlerThread("AutoRecWorker").also {
            it.start()
            workerHandler = Handler(it.looper)
        }

        runCatching {
            audioManager.registerAudioRecordingCallback(recordingCallback, workerHandler)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                AppLogger.log("SYS", "收到停止指令")
                workerHandler?.post {
                    stopRecordingAndEnqueue(reason = "手动停止")
                    isServiceRunning = false
                    isRecordingNow = false
                    silencedDetected = false
                    releaseWakeLock()
                    publishSnapshot("已停止")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            ACTION_SYNC_NOW -> {
                if (!isServiceRunning) {
                    // 仅执行一次后台上传后退出，不抢占麦克风
                    uploadExecutor.execute {
                        runUploadOnce(manual = true)
                        if (!isServiceRunning) {
                            publishSnapshot("已停止")
                            stopSelf()
                        }
                    }
                    return START_NOT_STICKY
                }
                workerHandler?.post { triggerUploadAsync(manual = true) }
                return START_STICKY
            }

            else -> {
                val hasProjRequest = pendingProjectionData != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                startForegroundWithType(
                    buildNotification("正在初始化全天候录音..."),
                    includeMediaProjection = hasProjRequest
                )
                workerHandler?.post {
                    if (!isServiceRunning) {
                        isServiceRunning = true
                        sessionCompletedSec = 0L
                        acquireWakeLock()
                        if (hasProjRequest) {
                            initMediaProjectionIfPending()
                        }
                        sweepOrphanRecordings()
                        AppLogger.log("SYS", if (projectionActive) "全天候录音已启动（麦克风 + 手机内音混音）" else "全天候录音服务已启动")
                        startNewChunk()
                        scanCallRecordingsIfDue(force = true)
                        triggerUploadAsync(manual = false)
                        workerHandler?.removeCallbacks(tickRunnable)
                        workerHandler?.postDelayed(tickRunnable, WATCHDOG_INTERVAL_MS)
                    } else {
                        if (hasProjRequest && !projectionActive) {
                            initMediaProjectionIfPending()
                            stopRecordingAndEnqueue(reason = "切换为内音混音模式")
                            startNewChunk()
                        }
                        publishSnapshot(if (isRecordingNow) "录音中" else "等待恢复")
                    }
                }
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        isServiceRunning = false
        workerHandler?.removeCallbacks(tickRunnable)
        runCatching { audioManager.unregisterAudioRecordingCallback(recordingCallback) }
        stopRecordingAndEnqueue(reason = "服务销毁")
        releaseMediaProjection()
        releaseWakeLock()
        workerThread?.quitSafely()
        uploadExecutor.shutdownNow()
        publishSnapshot("已停止")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun onWatchdogTick() {
        // 超过 24 小时后自动续期 Partial WakeLock，确保 7x24 小时持续不断流
        if (wakeLock?.isHeld == false) {
            acquireWakeLock()
            AppLogger.log("SYS", "已自动续期 MicWakeLock")
        }

        val config = prefs.loadConfig()
        val now = System.currentTimeMillis()
        val targetMs = config.chunkMinutes.toLong().coerceAtLeast(1L) * 60_000L

        // 检测系统通话 / VoIP 通话状态：期间静默暂停，挂断后再恢复，避免产生 20s 静音碎片
        val inCall = isInActiveCall()
        if (inCall) {
            if (isRecordingNow) {
                AppLogger.log("REC", "检测到通话开始，封口当前切片并暂停等待挂断")
                stopRecordingAndEnqueue(reason = "来电/通话暂停")
                silencedDetected = false
                triggerUploadAsync(manual = false)
            }
            if (!waitingCallEnd) {
                waitingCallEnd = true
                updateNotification("通话中，挂断后自动恢复录音")
            }
            publishSnapshot("通话中（等待挂断恢复）")
            return
        } else if (waitingCallEnd) {
            waitingCallEnd = false
            AppLogger.log("REC", "检测到通话结束，自动恢复环境录音")
            if (config.autoResumeAfterInterrupt && !isRecordingNow) {
                startNewChunk()
            }
            // 延迟一拍主动扫描一次系统刚落盘的通话录音
            workerHandler?.postDelayed({ scanCallRecordingsIfDue(force = true) }, 18_000L)
            return
        }

        if (!isRecordingNow) {
            if (config.autoResumeAfterInterrupt) {
                resumeAttemptCount++
                AppLogger.log("REC", "看门狗尝试自动恢复录音 (第 $resumeAttemptCount 次)")
                startNewChunk()
            } else {
                publishSnapshot("已中断（未开启自动恢复）")
            }
            return
        }

        // 若持续被其他应用抢占（非通话），先封口当前片，等解锁或下轮恢复
        if (silencedDetected && now - chunkStartMs >= 15_000L) {
            AppLogger.log("REC", "麦克风持续静音被抢占，先封口已录制片段并等待恢复")
            stopRecordingAndEnqueue(reason = "抢麦静音中断")
            silencedDetected = false
            triggerUploadAsync(manual = false)
            if (config.autoResumeAfterInterrupt && !isInActiveCall()) {
                workerHandler?.postDelayed({
                    if (isServiceRunning && !isRecordingNow && !isInActiveCall()) {
                        startNewChunk()
                    }
                }, 3_000L)
            }
            return
        }

        // 到达切片时长：停录封口 -> 立即开启下一段 -> 异步上传
        val elapsedMs = now - chunkStartMs
        if (elapsedMs >= targetMs) {
            AppLogger.log("REC", "到达 ${config.chunkMinutes} 分钟切片阈值，执行无缝轮转")
            stopRecordingAndEnqueue(reason = "定时切片")
            startNewChunk()
            triggerUploadAsync(manual = false)
            return
        }

        // 周期性扫描系统自带通话录音目录（单次 SAF 持久化授权）
        scanCallRecordingsIfDue(force = false)

        // 周期性补偿重试（应对弱网断连后恢复）
        if (now - lastUploadTriggerMs >= UPLOAD_RETRY_INTERVAL_MS && listQueueFiles().isNotEmpty()) {
            triggerUploadAsync(manual = false)
        }

        val status = if (silencedDetected) "通话/抢麦静音中" else "录音中"
        publishSnapshot(status)
        val notifIntervalMs = if (config.chunkMinutes >= 10) NOTIF_LONG_INTERVAL_MS else NOTIF_SHORT_INTERVAL_MS
        if (now - lastNotifUpdateMs >= notifIntervalMs) {
            val elapsedSec = (elapsedMs / 1000L).coerceAtLeast(0L)
            val elapsedStr = FormatUtils.formatDuration(elapsedSec)
            val sessionStr = FormatUtils.formatDuration(sessionCompletedSec + elapsedSec)
            val qCount = listQueueFiles().size
            val suffix = if (qCount > 0) " · 待传 $qCount 片" else ""
            updateNotification("$status ($elapsedStr · 累计 $sessionStr)$suffix")
            lastNotifUpdateMs = now
        }
    }

    private fun startNewChunk() {
        val config = prefs.loadConfig()

        // 若持有有效 MediaProjection 且开启了内音混音，优先走双轨混音内录引擎
        if (config.captureInternalAudio && projectionActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (tryStartMixerRecorder(config.profile)) {
                resumeAttemptCount = 0
                publishSnapshot("内音+麦 混音中")
                return
            }
            AppLogger.log("MIX", "内音混音启动失败，自动回退纯麦克风录制")
        }

        var chosenProfile = config.profile

        // Opus 需要 Android 10+ (API 29)
        if (chosenProfile.isOpus && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            AppLogger.log("REC", "当前系统低于 Android 10，Opus 自动回退至 AAC 64kbps")
            chosenProfile = AudioProfile.AAC_64_MONO
        }

        val started = tryStartMediaRecorder(chosenProfile)
        if (!started && chosenProfile.isOpus) {
            AppLogger.log("REC", "本机编码器不支持 Opus 容器，自动回退至 AAC 64kbps")
            tryStartMediaRecorder(AudioProfile.AAC_64_MONO)
        }

        if (isRecordingNow) {
            resumeAttemptCount = 0
            publishSnapshot("录音中")
        } else {
            publishSnapshot("启动录音失败，稍后重试")
        }
    }

    private fun tryStartMixerRecorder(profile: AudioProfile): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val proj = mediaProjection ?: return false
        releaseRecorderOnly()
        val file = File(recordingDir, FormatUtils.buildRecordingFileName("m4a"))
        val safeRate = profile.sampleRate.coerceAtLeast(16_000)
        val safeBitRate = profile.bitRateBps.coerceAtLeast(48_000)
        return try {
            val mixer = InternalAudioMixerRecorder(
                mediaProjection = proj,
                outputFile = file,
                sampleRate = safeRate,
                bitRateBps = safeBitRate,
                onError = { err ->
                    AppLogger.log("MIX", "混音录制异常: $err")
                    workerHandler?.post {
                        if (isServiceRunning) stopRecordingAndEnqueue(reason = "混音器错误")
                    }
                }
            )
            mixer.start()
            mixerRecorder = mixer
            currentFile = file
            activeProfile = profile
            chunkStartMs = System.currentTimeMillis()
            isRecordingNow = true
            silencedDetected = false
            AppLogger.log("MIX", "开始内音+麦双轨切片: ${file.name} (M4A, ${safeBitRate / 1000}kbps)")
            updateNotification("内音+麦 混音中: ${file.name}")
            true
        } catch (e: Exception) {
            AppLogger.log("MIX", "启动混音失败: ${e.message}")
            runCatching { if (file.exists() && file.length() == 0L) file.delete() }
            mixerRecorder = null
            currentFile = null
            isRecordingNow = false
            false
        }
    }

    private fun initMediaProjectionIfPending() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val code = pendingProjectionResultCode
        val data = pendingProjectionData ?: return
        pendingProjectionData = null
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(code, data)
            if (proj != null) {
                proj.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        AppLogger.log("MIX", "系统内音授权已停止，后续切片回退为纯麦克风模式")
                        projectionActive = false
                        mediaProjection = null
                    }
                }, workerHandler)
                mediaProjection = proj
                projectionActive = true
                AppLogger.log("MIX", "已获取 MediaProjection 单次授权，内音混音就绪")
            }
        } catch (e: Exception) {
            projectionActive = false
            mediaProjection = null
            AppLogger.log("MIX", "初始化 MediaProjection 失败，回退纯麦克风: ${e.message}")
        }
    }

    private fun releaseMediaProjection() {
        projectionActive = false
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
    }

    private fun scanCallRecordingsIfDue(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastCallScanMs < CALL_SCAN_INTERVAL_MS) return
        lastCallScanMs = now
        val cfg = prefs.loadConfig()
        if (cfg.callRecTreeUri.isBlank()) return
        uploadExecutor.execute {
            val added = runCatching {
                CallRecordingImporter.scanAndEnqueue(applicationContext, prefs, queueDir)
            }.getOrDefault(0)
            if (added > 0) {
                runUploadOnce(manual = false)
            }
        }
    }

    private fun tryStartMediaRecorder(profile: AudioProfile): Boolean {
        releaseRecorderOnly()
        val file = File(recordingDir, FormatUtils.buildRecordingFileName(profile.extension))
        val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        return try {
            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            if (profile.isOpus && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                mr.setOutputFormat(MediaRecorder.OutputFormat.OGG)
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
            } else {
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            }
            mr.setAudioSamplingRate(profile.sampleRate)
            mr.setAudioEncodingBitRate(profile.bitRateBps)
            mr.setAudioChannels(profile.channels)
            mr.setOutputFile(file.absolutePath)
            mr.setOnErrorListener { _, what, extra ->
                AppLogger.log("REC", "MediaRecorder 错误 what=$what extra=$extra")
                workerHandler?.post {
                    if (isServiceRunning) {
                        stopRecordingAndEnqueue(reason = "编码器错误")
                    }
                }
            }
            mr.prepare()
            mr.start()

            recorder = mr
            currentFile = file
            activeProfile = profile
            chunkStartMs = System.currentTimeMillis()
            isRecordingNow = true
            silencedDetected = false

            AppLogger.log("REC", "开始新切片: ${file.name} (${profile.extension.uppercase()}, ${profile.bitRateBps / 1000}kbps)")
            updateNotification("录音中: ${file.name}")
            true
        } catch (e: Exception) {
            AppLogger.log("REC", "启动录音失败 (${profile.id}): ${e.message}")
            runCatching { mr.reset() }
            runCatching { mr.release() }
            runCatching { if (file.exists() && file.length() == 0L) file.delete() }
            recorder = null
            currentFile = null
            isRecordingNow = false
            false
        }
    }

    private fun stopRecordingAndEnqueue(reason: String) {
        val f = currentFile
        val mr = recorder
        val mix = mixerRecorder
        val chunkDurSec = if (chunkStartMs > 0L) {
            ((System.currentTimeMillis() - chunkStartMs) / 1000L).coerceAtLeast(0L)
        } else {
            0L
        }
        chunkStartMs = 0L
        recorder = null
        mixerRecorder = null
        currentFile = null
        isRecordingNow = false

        if (mix != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { mix.stopAndRelease() }
                .onFailure { AppLogger.log("MIX", "混音停录封口异常 ($reason): ${it.message}") }
        }

        if (mr != null) {
            runCatching { mr.stop() }
                .onFailure { AppLogger.log("REC", "停录封口异常 ($reason): ${it.message}") }
            runCatching { mr.reset() }
            runCatching { mr.release() }
        }

        if (f != null && f.exists()) {
            enqueueFile(f, reason, chunkDurSec)
        }
    }

    private fun releaseRecorderOnly() {
        val mix = mixerRecorder
        mixerRecorder = null
        if (mix != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { mix.stopAndRelease() }
        }
        val mr = recorder ?: return
        recorder = null
        runCatching { mr.reset() }
        runCatching { mr.release() }
    }

    private fun sweepOrphanRecordings() {
        val orphans = recordingDir.listFiles { f -> f.isFile && f.name.startsWith("rec_") } ?: return
        for (f in orphans) {
            enqueueFile(f, "启动回收残留切片")
        }
    }

    private fun enqueueFile(file: File, reason: String, durationSec: Long = 0L) {
        val size = file.length()
        if (size < MIN_VALID_BYTES) {
            runCatching { file.delete() }
            AppLogger.log("REC", "丢弃过小切片 (${size} B, 原因: $reason): ${file.name}")
            return
        }
        val target = File(queueDir, file.name)
        val moved = file.renameTo(target)
        if (!moved) {
            runCatching {
                file.copyTo(target, overwrite = true)
                file.delete()
            }
        }
        if (durationSec > 0L) {
            sessionCompletedSec += durationSec
            prefs.recordRecordedDuration(durationSec)
        }
        AppLogger.log("REC", "切片已封口入队 ($reason): ${target.name} (${FormatUtils.formatBytes(target.length())})")
    }

    private fun triggerUploadAsync(manual: Boolean) {
        lastUploadTriggerMs = System.currentTimeMillis()
        uploadExecutor.execute { runUploadOnce(manual) }
    }

    private fun runUploadOnce(manual: Boolean) {
        if (!isUploading.compareAndSet(false, true)) {
            if (manual) AppLogger.log("SYNC", "上传任务已在执行中，忽略重复触发")
            return
        }
        try {
            val config = prefs.loadConfig()
            val files = listQueueFiles()
            if (files.isEmpty()) {
                if (manual) AppLogger.log("SYNC", "待上传队列为空")
                return
            }
            if (!config.isWebDavConfigured) {
                if (manual) AppLogger.log("SYNC", "尚未配置 WebDAV 地址，切片暂存本地队列")
                return
            }
            if (config.wifiOnly && !isWifiConnected()) {
                AppLogger.log("SYNC", "当前非 Wi-Fi 网络，按设置跳过上传 (待传 ${files.size} 片)")
                return
            }

            publishSnapshot(if (isRecordingNow) "录音中 · 同步队列中" else "同步队列中")

            val client = WebDavClient(
                baseUrl = config.webDavUrl,
                username = config.username,
                password = config.password
            )
            val shouldAutoAsr = config.aiEnabled && config.asrAutoRun && config.isAsrConfigured &&
                (!config.wifiOnly || isWifiConnected())
            val uploadedDates = linkedSetOf<String>()
            val engine = UploadEngine(
                client = client,
                remoteBaseDir = config.remoteBaseDir,
                autoDeleteAfterUpload = config.autoDeleteAfterUpload,
                strictVerifySize = config.strictVerifySize,
                minValidBytes = MIN_VALID_BYTES,
                logger = { msg -> AppLogger.log("SYNC", msg) },
                onVerifiedLocalFile = if (shouldAutoAsr) {
                    { localFile -> AutoTranscribeManager.stageLocalAudio(applicationContext, localFile) }
                } else {
                    null
                },
                onFileSuccess = { res ->
                    prefs.recordUploadSuccess(res.bytes, res.deletedLocal)
                    val dateStr = FormatUtils.extractArchiveDatePath(res.fileName, System.currentTimeMillis()).replace('/', '-')
                    uploadedDates.add(dateStr)
                }
            )
            val result = engine.syncQueue(queueDir)
            if (result.failed > 0 && result.lastError.isNotEmpty()) {
                prefs.recordError(result.lastError)
            }
            if (result.succeeded > 0 && shouldAutoAsr && uploadedDates.isNotEmpty()) {
                AutoTranscribeManager.startAutoForDates(applicationContext, uploadedDates)
            }
            checkDiskAlert(config)
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            prefs.recordError(msg)
            AppLogger.log("SYNC", "同步任务异常: $msg")
        } finally {
            isUploading.set(false)
            publishSnapshot(
                when {
                    !isServiceRunning -> "已停止"
                    silencedDetected -> "通话/抢麦静音中"
                    isRecordingNow -> "录音中"
                    else -> "等待恢复"
                }
            )
        }
    }

    private fun checkDiskAlert(config: AppConfig) {
        val freeBytes = getFreeSpaceBytes()
        val freeMb = freeBytes / (1024L * 1024L)
        if (freeMb < config.minFreeMbAlert && listQueueFiles().isNotEmpty()) {
            val intent = Intent(this, MainActivity::class.java)
            val pi = PendingIntent.getActivity(
                this,
                201,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = Notification.Builder(this, CHANNEL_ALERT)
                .setSmallIcon(R.drawable.ic_stat_mic)
                .setContentTitle("AutoRecDAV 存储空间告警")
                .setContentText("剩余仅 ${freeMb} MB，队列有未上传录音，请检查 WebDAV！")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            notifManager.notify(NOTIF_ALERT_ID, notif)
            AppLogger.log("SYS", "存储告警：剩余 ${freeMb} MB")
        }
    }

    private fun isInActiveCall(): Boolean {
        return runCatching { shouldPauseForAudioMode(audioManager.mode) }.getOrDefault(false)
    }

    private fun isWifiConnected(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun listQueueFiles(): List<File> {
        return queueDir.listFiles { f -> f.isFile && FormatUtils.isManagedAudioFileName(f.name) }?.sortedBy { it.name } ?: emptyList()
    }

    private fun getFreeSpaceBytes(): Long {
        return runCatching {
            val sf = StatFs(filesDir.absolutePath)
            sf.availableBytes
        }.getOrDefault(0L)
    }

    private fun acquireWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(24 * 60 * 60 * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
    }

    private fun startForegroundWithType(notification: Notification, includeMediaProjection: Boolean = false) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (includeMediaProjection) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIF_ID, notification, type)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun createNotificationChannels() {
        val recChannel = NotificationChannel(
            CHANNEL_RECORDING,
            "全天候录音前台服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "用于保持后台持续录音与切片上传运行"
        }
        val alertChannel = NotificationChannel(
            CHANNEL_ALERT,
            "存储与异常告警",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "空间不足或重启后需要恢复录音时提醒"
        }
        notifManager.createNotificationChannel(recChannel)
        notifManager.createNotificationChannel(alertChannel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, RecordingService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(this, CHANNEL_RECORDING)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle("AutoRecDAV 全天候录音")
            .setContentText(text)
            .setContentIntent(openPi)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stopPi).build())
            .build()
    }

    private fun updateNotification(text: String) {
        if (text == lastNotifText) return
        lastNotifText = text
        runCatching { notifManager.notify(NOTIF_ID, buildNotification(text)) }
    }

    private fun publishSnapshot(statusText: String) {
        val chunkMinutes = prefs.loadChunkMinutesFast()
        val minFreeMb = prefs.loadMinFreeMbAlertFast()
        val qFiles = listQueueFiles()
        val qBytes = qFiles.sumOf { it.length() }
        val freeBytes = getFreeSpaceBytes()
        val activeStartMs = if (isRecordingNow && chunkStartMs > 0L) chunkStartMs else 0L
        val elapsedSec = FormatUtils.computeLiveElapsedSec(isRecordingNow, activeStartMs)
        val snap = ServiceSnapshot(
            isRunning = isServiceRunning,
            isRecordingNow = isRecordingNow,
            activeProfileLabel = activeProfile.label,
            currentChunkName = currentFile?.name ?: "",
            currentChunkStartMs = activeStartMs,
            currentChunkElapsedSec = elapsedSec,
            currentChunkTargetSec = chunkMinutes.toLong() * 60L,
            sessionCompletedSec = sessionCompletedSec,
            sessionRecordedSec = sessionCompletedSec + elapsedSec,
            isUploading = isUploading.get(),
            queueCount = qFiles.size,
            queueBytes = qBytes,
            freeSpaceBytes = freeBytes,
            diskAlert = (freeBytes / (1024L * 1024L)) < minFreeMb,
            statusText = statusText
        )
        latestSnapshot = snap
        listeners.forEach { runCatching { it.invoke(snap) } }
    }

    companion object {
        const val ACTION_START = "com.autorecdav.action.START"
        const val ACTION_STOP = "com.autorecdav.action.STOP"
        const val ACTION_SYNC_NOW = "com.autorecdav.action.SYNC_NOW"

        const val CHANNEL_RECORDING = "autorecdav_recording"
        const val CHANNEL_ALERT = "autorecdav_alert"
        const val NOTIF_ID = 1001
        const val NOTIF_ALERT_ID = 1002

        internal fun shouldPauseForAudioMode(mode: Int): Boolean {
            return mode == AudioManager.MODE_RINGTONE ||
                mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_IN_COMMUNICATION
        }

        private const val WATCHDOG_INTERVAL_MS = 10_000L
        private const val WATCHDOG_LONG_INTERVAL_MS = 20_000L
        private const val NOTIF_SHORT_INTERVAL_MS = 15_000L
        private const val NOTIF_LONG_INTERVAL_MS = 60_000L
        private const val UPLOAD_RETRY_INTERVAL_MS = 15 * 60_000L
        private const val CALL_SCAN_INTERVAL_MS = 30_000L
        private const val MIN_VALID_BYTES = 1024L

        @Volatile
        private var pendingProjectionResultCode: Int = 0
        @Volatile
        private var pendingProjectionData: Intent? = null

        fun setPendingProjection(resultCode: Int, data: Intent?) {
            pendingProjectionResultCode = resultCode
            pendingProjectionData = data
        }

        @Volatile
        var latestSnapshot: ServiceSnapshot = ServiceSnapshot()
            private set

        private val listeners = CopyOnWriteArrayList<(ServiceSnapshot) -> Unit>()

        fun addSnapshotListener(listener: (ServiceSnapshot) -> Unit) {
            listeners.addIfAbsent(listener)
        }

        fun removeSnapshotListener(listener: (ServiceSnapshot) -> Unit) {
            listeners.remove(listener)
        }

        fun start(context: Context) {
            val intent = Intent(context, RecordingService::class.java).apply { action = ACTION_START }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, RecordingService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }

        fun syncNow(context: Context) {
            val intent = Intent(context, RecordingService::class.java).apply { action = ACTION_SYNC_NOW }
            context.startService(intent)
        }
    }
}
