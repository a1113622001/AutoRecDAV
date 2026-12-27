package com.autorecdav.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import android.text.InputType
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.autorecdav.R
import com.autorecdav.model.AppConfig
import com.autorecdav.model.AudioProfile
import com.autorecdav.model.ServiceSnapshot
import com.autorecdav.service.RecordingService
import com.autorecdav.util.AppLogger
import com.autorecdav.util.FormatUtils
import com.autorecdav.util.PrivacyScreenHelper
import com.autorecdav.util.SecurePrefs
import com.autorecdav.webdav.WebDavClient
import java.io.File
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var prefs: SecurePrefs
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var activeTab = TAB_HOME
    private var showDavPwd = false

    private lateinit var tvHeaderTitle: TextView
    private lateinit var tvBadge: TextView
    private lateinit var tvChunkMeta: TextView
    private lateinit var tvTimer: TextView
    private lateinit var tvChunkTarget: TextView
    private lateinit var tvQueue: TextView
    private lateinit var tvFreeSpace: TextView
    private lateinit var tvSessionDuration: TextView
    private lateinit var tvTotalDuration: TextView
    private lateinit var tvStats: TextView
    private lateinit var tvCurrentFile: TextView
    private lateinit var tvHomeAiBadge: TextView
    private lateinit var tvSettingsAiBadge: TextView
    private lateinit var tvKeepAliveStatus: TextView
    private lateinit var tvKeepAliveBanner: TextView
    private lateinit var tvCallRecStatus: TextView
    private lateinit var tvLog: TextView

    private lateinit var cardKeepAliveAlert: LinearLayout
    private lateinit var panelHome: ScrollView
    private lateinit var panelLogs: LinearLayout
    private lateinit var panelSettings: ScrollView

    private lateinit var navHome: TextView
    private lateinit var navLogs: TextView
    private lateinit var navSettings: TextView

    private lateinit var btnToggleRecord: Button
    private lateinit var btnSyncNow: Button
    private lateinit var btnOpenPlayback: View
    private lateinit var btnOpenAi: View
    private lateinit var rowAiConfig: View
    private lateinit var btnSaveConfig: Button
    private lateinit var btnTestConnection: Button
    private lateinit var btnToggleDavPwd: Button
    private lateinit var btnPickCallRecDir: Button
    private lateinit var btnBattery: Button
    private lateinit var btnAppSettings: Button
    private lateinit var btnClearLog: Button

    private lateinit var etUrl: EditText
    private lateinit var etUser: EditText
    private lateinit var etPassword: EditText
    private lateinit var etRemoteDir: EditText

    private lateinit var spProfile: Spinner
    private lateinit var spChunk: Spinner

    private lateinit var swAutoDelete: Switch
    private lateinit var swStrictVerify: Switch
    private lateinit var swWifiOnly: Switch
    private lateinit var swAutoResume: Switch
    private lateinit var swAutoBoot: Switch
    private lateinit var swCaptureInternal: Switch
    private lateinit var swDeleteOrigCall: Switch
    private lateinit var swPrivacyScreen: Switch

    private val chunkOptions = listOf(1, 5, 15, 30, 60)
    private val profileOptions = AudioProfile.entries

    private val snapshotListener: (ServiceSnapshot) -> Unit = { snap ->
        mainHandler.post { renderSnapshot(snap) }
    }

    private val logListener: () -> Unit = {
        mainHandler.post { renderLogs() }
    }

    private val uiTicker = object : Runnable {
        override fun run() {
            renderSnapshot(RecordingService.latestSnapshot)
            renderKeepAliveStatus()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.init(this)
        prefs = SecurePrefs(this)
        setContentView(R.layout.activity_main)
        PrivacyScreenHelper.apply(this, prefs.loadPrivacyScreenEnabledFast())

        applySystemBarInsets()
        bindViews()
        setupSpinners()
        loadConfigIntoUi()
        bindActions()

        switchTab(TAB_HOME)
        renderLogs()
        renderAiBadges()
        renderSnapshot(RecordingService.latestSnapshot)
        renderKeepAliveStatus()

        if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) == true) {
            requestPermissionsAndStart()
        }
    }

    override fun onResume() {
        super.onResume()
        val privacyOn = prefs.loadPrivacyScreenEnabledFast()
        PrivacyScreenHelper.apply(this, privacyOn)
        PrivacyScreenHelper.clearBlur(this)
        RecordingService.addSnapshotListener(snapshotListener)
        AppLogger.addListener(logListener)
        renderAiBadges()
        renderKeepAliveStatus()
        mainHandler.post(uiTicker)
    }

    override fun onPause() {
        super.onPause()
        PrivacyScreenHelper.applyBlurOnPause(this, prefs.loadPrivacyScreenEnabledFast())
        RecordingService.removeSnapshotListener(snapshotListener)
        AppLogger.removeListener(logListener)
        mainHandler.removeCallbacks(uiTicker)
    }

    override fun onDestroy() {
        super.onDestroy()
        ioExecutor.shutdownNow()
    }

    private fun bindViews() {
        tvHeaderTitle = findViewById(R.id.tvHeaderTitle)
        tvBadge = findViewById(R.id.tvBadge)
        tvChunkMeta = findViewById(R.id.tvChunkMeta)
        tvTimer = findViewById(R.id.tvTimer)
        tvChunkTarget = findViewById(R.id.tvChunkTarget)
        tvQueue = findViewById(R.id.tvQueue)
        tvFreeSpace = findViewById(R.id.tvFreeSpace)
        tvSessionDuration = findViewById(R.id.tvSessionDuration)
        tvTotalDuration = findViewById(R.id.tvTotalDuration)
        tvStats = findViewById(R.id.tvStats)
        tvCurrentFile = findViewById(R.id.tvCurrentFile)
        tvHomeAiBadge = findViewById(R.id.tvHomeAiBadge)
        tvSettingsAiBadge = findViewById(R.id.tvSettingsAiBadge)
        tvKeepAliveStatus = findViewById(R.id.tvKeepAliveStatus)
        tvKeepAliveBanner = findViewById(R.id.tvKeepAliveBanner)
        tvCallRecStatus = findViewById(R.id.tvCallRecStatus)
        tvLog = findViewById(R.id.tvLog)
        tvLog.movementMethod = ScrollingMovementMethod()

        cardKeepAliveAlert = findViewById(R.id.cardKeepAliveAlert)
        panelHome = findViewById(R.id.panelHome)
        panelLogs = findViewById(R.id.panelLogs)
        panelSettings = findViewById(R.id.panelSettings)

        navHome = findViewById(R.id.navHome)
        navLogs = findViewById(R.id.navLogs)
        navSettings = findViewById(R.id.navSettings)

        btnToggleRecord = findViewById(R.id.btnToggleRecord)
        btnSyncNow = findViewById(R.id.btnSyncNow)
        btnOpenPlayback = findViewById(R.id.btnOpenPlayback)
        btnOpenAi = findViewById(R.id.btnOpenAi)
        rowAiConfig = findViewById(R.id.rowAiConfig)
        btnSaveConfig = findViewById(R.id.btnSaveConfig)
        btnTestConnection = findViewById(R.id.btnTestConnection)
        btnToggleDavPwd = findViewById(R.id.btnToggleDavPwd)
        btnPickCallRecDir = findViewById(R.id.btnPickCallRecDir)
        btnBattery = findViewById(R.id.btnBattery)
        btnAppSettings = findViewById(R.id.btnAppSettings)
        btnClearLog = findViewById(R.id.btnClearLog)

        etUrl = findViewById(R.id.etUrl)
        etUser = findViewById(R.id.etUser)
        etPassword = findViewById(R.id.etPassword)
        etRemoteDir = findViewById(R.id.etRemoteDir)

        spProfile = findViewById(R.id.spProfile)
        spChunk = findViewById(R.id.spChunk)

        swAutoDelete = findViewById(R.id.swAutoDelete)
        swStrictVerify = findViewById(R.id.swStrictVerify)
        swWifiOnly = findViewById(R.id.swWifiOnly)
        swAutoResume = findViewById(R.id.swAutoResume)
        swAutoBoot = findViewById(R.id.swAutoBoot)
        swCaptureInternal = findViewById(R.id.swCaptureInternal)
        swDeleteOrigCall = findViewById(R.id.swDeleteOrigCall)
        swPrivacyScreen = findViewById(R.id.swPrivacyScreen)
    }

    private fun setupSpinners() {
        val profileLabels = profileOptions.map { it.label }
        spProfile.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, profileLabels)

        val chunkLabels = chunkOptions.map {
            "$it 分钟 / 片" + when (it) {
                1 -> " (测试)"
                30 -> " (默认)"
                else -> ""
            }
        }
        spChunk.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, chunkLabels)
    }

    private fun loadConfigIntoUi() {
        val cfg = prefs.loadConfig()
        etUrl.setText(cfg.webDavUrl)
        etUser.setText(cfg.username)
        etPassword.setText(cfg.password)
        etRemoteDir.setText(cfg.remoteBaseDir)

        val pIdx = profileOptions.indexOf(cfg.profile).coerceAtLeast(0)
        spProfile.setSelection(pIdx)

        val cIdx = chunkOptions.indexOf(cfg.chunkMinutes).takeIf { it >= 0 } ?: 3
        spChunk.setSelection(cIdx)

        swAutoDelete.isChecked = cfg.autoDeleteAfterUpload
        swStrictVerify.isChecked = cfg.strictVerifySize
        swWifiOnly.isChecked = cfg.wifiOnly
        swAutoResume.isChecked = cfg.autoResumeAfterInterrupt
        swAutoBoot.isChecked = cfg.autoStartOnBoot
        swCaptureInternal.isChecked = cfg.captureInternalAudio
        swDeleteOrigCall.isChecked = cfg.deleteOriginalCallRec
        swPrivacyScreen.isChecked = cfg.privacyScreenEnabled
        renderCallRecStatus(cfg.callRecTreeUri)
    }

    private fun readConfigFromUi(): AppConfig {
        val old = prefs.loadConfig()
        val profile = profileOptions.getOrElse(spProfile.selectedItemPosition) { AudioProfile.AAC_64_MONO }
        val chunkMin = chunkOptions.getOrElse(spChunk.selectedItemPosition) { 30 }
        return old.withMainUiSettings(
            webDavUrl = etUrl.text.toString().trim(),
            username = etUser.text.toString().trim(),
            password = etPassword.text.toString(),
            remoteBaseDir = etRemoteDir.text.toString().trim().ifEmpty { "/phone-rec" },
            profile = profile,
            chunkMinutes = chunkMin,
            autoDeleteAfterUpload = swAutoDelete.isChecked,
            strictVerifySize = swStrictVerify.isChecked,
            wifiOnly = swWifiOnly.isChecked,
            autoResumeAfterInterrupt = swAutoResume.isChecked,
            autoStartOnBoot = swAutoBoot.isChecked,
            captureInternalAudio = swCaptureInternal.isChecked,
            deleteOriginalCallRec = swDeleteOrigCall.isChecked,
            privacyScreenEnabled = swPrivacyScreen.isChecked
        )
    }

    private fun switchTab(tab: Int) {
        activeTab = tab
        panelHome.visibility = if (tab == TAB_HOME) View.VISIBLE else View.GONE
        panelLogs.visibility = if (tab == TAB_LOGS) View.VISIBLE else View.GONE
        panelSettings.visibility = if (tab == TAB_SETTINGS) View.VISIBLE else View.GONE

        tvHeaderTitle.text = when (tab) {
            TAB_LOGS -> "运行日志"
            TAB_SETTINGS -> "设置"
            else -> "AutoRecDAV"
        }

        fun styleNav(tv: TextView, selected: Boolean) {
            if (selected) {
                tv.setBackgroundResource(R.drawable.bg_nav_active)
                tv.setTextColor(getColor(R.color.accent_primary))
                tv.setTypeface(null, Typeface.BOLD)
            } else {
                tv.background = null
                tv.setTextColor(getColor(R.color.text_muted))
                tv.setTypeface(null, Typeface.NORMAL)
            }
        }
        styleNav(navHome, tab == TAB_HOME)
        styleNav(navLogs, tab == TAB_LOGS)
        styleNav(navSettings, tab == TAB_SETTINGS)
    }

    private fun bindActions() {
        navHome.setOnClickListener { switchTab(TAB_HOME) }
        navLogs.setOnClickListener {
            renderLogs()
            switchTab(TAB_LOGS)
        }
        navSettings.setOnClickListener {
            renderAiBadges()
            renderKeepAliveStatus()
            switchTab(TAB_SETTINGS)
        }

        cardKeepAliveAlert.setOnClickListener { switchTab(TAB_SETTINGS) }

        btnToggleRecord.setOnClickListener {
            saveConfigQuietly()
            if (RecordingService.latestSnapshot.isRunning) {
                RecordingService.stop(this)
                toast("正在停止并封口最后一段录音...")
            } else {
                requestPermissionsAndStart()
            }
        }

        btnSyncNow.setOnClickListener {
            saveConfigQuietly()
            val cfg = prefs.loadConfig()
            if (!cfg.isWebDavConfigured) {
                toast("请先在「设置」填写 WebDAV 地址")
                switchTab(TAB_SETTINGS)
                return@setOnClickListener
            }
            RecordingService.syncNow(this)
            toast("已触发同步队列")
        }

        btnOpenPlayback.setOnClickListener {
            saveConfigQuietly()
            startActivity(Intent(this, PlaybackActivity::class.java))
        }

        btnOpenAi.setOnClickListener {
            saveConfigQuietly()
            startActivity(Intent(this, AiAssistantActivity::class.java))
        }

        rowAiConfig.setOnClickListener {
            saveConfigQuietly()
            val intent = Intent(this, AiAssistantActivity::class.java).apply {
                putExtra(AiAssistantActivity.EXTRA_INITIAL_TAB, 3)
            }
            startActivity(intent)
        }

        btnToggleDavPwd.setOnClickListener {
            showDavPwd = !showDavPwd
            val pos = etPassword.selectionStart
            etPassword.inputType = if (showDavPwd) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            etPassword.setSelection(pos.coerceIn(0, etPassword.text.length))
            btnToggleDavPwd.text = if (showDavPwd) "隐藏" else "显示"
        }

        btnSaveConfig.setOnClickListener {
            val cfg = readConfigFromUi()
            if (cfg.webDavUrl.isNotEmpty() &&
                !cfg.webDavUrl.startsWith("http://", true) &&
                !cfg.webDavUrl.startsWith("https://", true)
            ) {
                toast("WebDAV 地址必须以 http:// 或 https:// 开头")
                return@setOnClickListener
            }
            prefs.saveConfig(cfg)
            AppLogger.log("CFG", "配置已保存 (加密凭证已更新)")
            toast("配置已保存")
        }

        btnTestConnection.setOnClickListener {
            val cfg = readConfigFromUi()
            if (!cfg.isWebDavConfigured) {
                toast("请先填写 WebDAV 地址")
                return@setOnClickListener
            }
            prefs.saveConfig(cfg)
            btnTestConnection.isEnabled = false
            btnTestConnection.text = "测试中..."
            ioExecutor.execute {
                val resultMsg = try {
                    val client = WebDavClient(cfg.webDavUrl, cfg.username, cfg.password, 15_000, 30_000)
                    client.runSelfTest(cfg.remoteBaseDir)
                } catch (e: Exception) {
                    "失败: ${e.message ?: e.javaClass.simpleName}"
                }
                mainHandler.post {
                    btnTestConnection.isEnabled = true
                    btnTestConnection.text = "测试连接"
                    AppLogger.log("TEST", resultMsg)
                    AlertDialog.Builder(this)
                        .setTitle(if (resultMsg.startsWith("闭环自检通过")) "连接测试成功" else "连接测试失败")
                        .setMessage(resultMsg)
                        .setPositiveButton("知道了", null)
                        .show()
                }
            }
        }

        btnPickCallRecDir.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                )
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_CALL_REC_TREE)
        }

        btnBattery.setOnClickListener { openBatteryOptimizationSettings() }
        btnAppSettings.setOnClickListener { openAppDetailsSettings() }

        btnClearLog.setOnClickListener {
            AppLogger.clear()
            toast("日志已清空")
        }

        // 切换策略开关立即生效并持久化
        listOf(swAutoDelete, swStrictVerify, swWifiOnly, swAutoResume, swAutoBoot, swCaptureInternal, swDeleteOrigCall).forEach { sw ->
            sw.setOnCheckedChangeListener { _, _ -> saveConfigQuietly() }
        }
        swPrivacyScreen.setOnCheckedChangeListener { _, isChecked ->
            saveConfigQuietly()
            PrivacyScreenHelper.apply(this, isChecked)
            toast(if (isChecked) "已开启隐私屏" else "已关闭隐私屏")
        }
    }

    private fun saveConfigQuietly() {
        runCatching { prefs.saveConfig(readConfigFromUi()) }
    }

    private fun requestPermissionsAndStart() {
        val missing = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_PERMISSIONS)
            return
        }
        startRecordingNow()
    }

    private fun startRecordingNow() {
        val cfg = prefs.loadConfig()
        if (cfg.captureInternalAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
            return
        }
        launchRecordingService()
    }

    private fun launchRecordingService() {
        try {
            RecordingService.start(this)
            toast("录音已启动")
        } catch (e: Exception) {
            val msg = "启动服务失败: ${e.message}"
            AppLogger.log("SYS", msg)
            toast(msg)
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_MEDIA_PROJECTION -> {
                if (resultCode == RESULT_OK && data != null) {
                    RecordingService.setPendingProjection(resultCode, data)
                    AppLogger.log("MIX", "用户已授权单次手机内部声音录制")
                    launchRecordingService()
                } else {
                    RecordingService.setPendingProjection(0, null)
                    toast("未授权内音录制，已改为纯麦克风模式")
                    launchRecordingService()
                }
            }
            REQ_CALL_REC_TREE -> {
                val treeUri = data?.data
                if (resultCode == RESULT_OK && treeUri != null) {
                    val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    runCatching { contentResolver.takePersistableUriPermission(treeUri, flags) }
                    val updated = prefs.loadConfig().copy(callRecTreeUri = treeUri.toString())
                    prefs.saveConfig(updated)
                    renderCallRecStatus(treeUri.toString())
                    AppLogger.log("CALL", "已永久关联系统通话录音目录: ${treeUri.lastPathSegment}")
                    toast("已关联通话录音目录")
                }
            }
        }
    }

    private fun renderCallRecStatus(uriStr: String) {
        tvCallRecStatus.text = if (uriStr.isNotBlank()) {
            val seg = runCatching { Uri.parse(uriStr).lastPathSegment }.getOrNull() ?: uriStr
            "系统通话录音目录：已关联 ($seg)"
        } else {
            "系统通话录音目录：未关联（小米请选 MIUI/sound_recorder/call_rec）"
        }
    }

    private fun renderAiBadges() {
        val enabled = prefs.loadAiEnabledFast()
        val label = if (enabled) "已启用" else "已关闭"
        val color = getColor(if (enabled) R.color.accent_success else R.color.text_muted)
        tvHomeAiBadge.text = label
        tvHomeAiBadge.setTextColor(color)
        tvSettingsAiBadge.text = label
        tvSettingsAiBadge.setTextColor(color)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            val micGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (micGranted) {
                startRecordingNow()
            } else {
                toast("必须授予麦克风权限才能开始录音")
            }
            renderKeepAliveStatus()
        }
    }

    private fun renderSnapshot(snap: ServiceSnapshot) {
        val cfg = prefs.loadConfig()
        val chunkMinutes = prefs.loadChunkMinutesFast()
        val stats = prefs.loadStats()

        val qDir = File(filesDir, "queue")
        val qFiles = if (qDir.exists()) qDir.listFiles { f -> f.isFile && FormatUtils.isManagedAudioFileName(f.name) } ?: emptyArray() else emptyArray()
        val qCount = if (snap.isRunning) snap.queueCount else qFiles.size
        val qBytes = if (snap.isRunning) snap.queueBytes else qFiles.sumOf { it.length() }
        val freeBytes = if (snap.freeSpaceBytes > 0L) snap.freeSpaceBytes else runCatching { StatFs(filesDir.absolutePath).availableBytes }.getOrDefault(0L)

        tvBadge.text = snap.statusText
        tvBadge.setTextColor(
            when {
                snap.diskAlert -> getColor(R.color.accent_danger)
                snap.isRecordingNow -> getColor(R.color.accent_success)
                snap.isRunning -> getColor(R.color.accent_warning)
                else -> getColor(R.color.accent_primary)
            }
        )

        val profileShort = cfg.profile.label.substringBefore(" (")
        tvChunkMeta.text = "$profileShort · $chunkMinutes 分钟切片"

        val targetSec = if (snap.isRunning) snap.currentChunkTargetSec else chunkMinutes.toLong() * 60L
        val liveChunkElapsedSec = FormatUtils.computeLiveElapsedSec(
            isRecordingNow = snap.isRecordingNow,
            chunkStartMs = snap.currentChunkStartMs,
            fallbackElapsedSec = snap.currentChunkElapsedSec
        )
        val liveSessionSec = FormatUtils.computeCumulativeRecordedSec(
            completedSec = snap.sessionCompletedSec,
            isRecordingNow = snap.isRecordingNow,
            chunkStartMs = snap.currentChunkStartMs,
            fallbackElapsedSec = snap.currentChunkElapsedSec
        )
        val liveTotalSec = FormatUtils.computeCumulativeRecordedSec(
            completedSec = stats.totalRecordedSec,
            isRecordingNow = snap.isRecordingNow,
            chunkStartMs = snap.currentChunkStartMs,
            fallbackElapsedSec = snap.currentChunkElapsedSec
        )

        tvTimer.text = FormatUtils.formatDuration(liveChunkElapsedSec)
        tvChunkTarget.text = "/ ${FormatUtils.formatDuration(targetSec)}"

        tvSessionDuration.text = FormatUtils.formatDuration(liveSessionSec)
        tvSessionDuration.setTextColor(
            if (snap.isRecordingNow) getColor(R.color.accent_success) else getColor(R.color.text_primary)
        )
        tvTotalDuration.text = if (liveTotalSec == 0L && stats.uploadedBytes > 0L) {
            "00:00 (本版起)"
        } else {
            FormatUtils.formatDuration(liveTotalSec)
        }
        tvQueue.text = "$qCount 片 · ${FormatUtils.formatBytes(qBytes)}"
        tvFreeSpace.text = FormatUtils.formatBytes(freeBytes)

        val errLine = if (stats.lastError.isNotEmpty()) "\n最近错误: ${stats.lastError}" else ""
        tvStats.text =
            "已上传 ${stats.uploadedCount} 片 (${FormatUtils.formatBytes(stats.uploadedBytes)}) · 自动删除 ${stats.deletedCount} 片 · 上次同步 ${FormatUtils.formatTimestamp(stats.lastUploadTimeMs)}$errLine"

        tvCurrentFile.text = if (snap.currentChunkName.isNotEmpty()) {
            snap.currentChunkName
        } else {
            "未开始录音"
        }

        if (snap.isRunning) {
            btnToggleRecord.text = "停止录音"
            btnToggleRecord.setBackgroundResource(R.drawable.bg_btn_pill_danger)
        } else {
            btnToggleRecord.text = "开始录音"
            btnToggleRecord.setBackgroundResource(R.drawable.bg_btn_pill_primary)
        }

        btnSyncNow.isEnabled = !snap.isUploading
        btnSyncNow.text = if (snap.isUploading) "同步中..." else "立即同步"
    }

    private fun renderKeepAliveStatus() {
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val batOk = pm.isIgnoringBatteryOptimizations(packageName)
        tvKeepAliveStatus.text =
            "麦克风权限: ${if (micOk) "已授予" else "未授予"}  ·  忽略电池优化: ${if (batOk) "已开启" else "未开启"}"

        if (!micOk || !batOk) {
            cardKeepAliveAlert.visibility = View.VISIBLE
            tvKeepAliveBanner.text = when {
                !micOk -> "未授予麦克风权限，无法开始录音"
                else -> "建议开启忽略电池优化，避免后台中断"
            }
        } else {
            cardKeepAliveAlert.visibility = View.GONE
        }
    }

    private fun renderLogs() {
        val txt = AppLogger.getFormattedText()
        tvLog.text = if (txt.isEmpty()) "暂无日志" else txt
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryOptimizationSettings() {
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(i)
            } else {
                toast("已处于忽略电池优化白名单")
            }
        } catch (_: Exception) {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun openAppDetailsSettings() {
        val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
        }
        startActivity(i)
    }

    private fun applySystemBarInsets() {
        val root = findViewById<LinearLayout>(R.id.mainRoot)
        val bottomNav = findViewById<LinearLayout>(R.id.bottomNav)
        val baseNavBottom = bottomNav.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, 0)
            bottomNav.setPadding(
                bottomNav.paddingLeft,
                bottomNav.paddingTop,
                bottomNav.paddingRight,
                baseNavBottom + bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAB_HOME = 0
        private const val TAB_LOGS = 1
        private const val TAB_SETTINGS = 2

        private const val REQ_PERMISSIONS = 100
        private const val REQ_MEDIA_PROJECTION = 101
        private const val REQ_CALL_REC_TREE = 102
        const val EXTRA_AUTO_START = "extra_auto_start"
    }
}
