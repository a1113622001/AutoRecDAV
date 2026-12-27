package com.autorecdav.ui

import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.autorecdav.R
import com.autorecdav.ai.AiSearchEngine
import com.autorecdav.ai.AiSummaryBuilder
import com.autorecdav.ai.AutoTranscribeManager
import com.autorecdav.ai.ChunkTranscribeItem
import com.autorecdav.ai.ChunkTranscribeState
import com.autorecdav.ai.DayTranscriptBundle
import com.autorecdav.ai.LlmApiClient
import com.autorecdav.ai.ModelDiscoveryClient
import com.autorecdav.ai.SearchHit
import com.autorecdav.ai.TranscribeProgress
import com.autorecdav.playback.TimelinePlanner
import com.autorecdav.util.AppLogger
import com.autorecdav.util.FormatUtils
import com.autorecdav.util.PrivacyScreenHelper
import com.autorecdav.util.SecurePrefs
import com.autorecdav.webdav.WebDavClient
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 独立 AI 转写 / 纪要 / 明文检索界面（4 Tab）：
 * 0. 转写进度：直观展示已完成 / 转写中 / 待转写 / 失败，支持点击查看单段明文或单段优先转写
 * 1. 每日纪要：区分【总索引 / 通话纪要 / 24h环境】，一键拉取或生成并校验上传云端
 * 2. 明文检索：支持一键浏览当日全部明文、手工关键词秒查、AI 语义问答，点击结果直跳 24h 时间轴
 * 3. 接口开关：独立 ASR + LLM 接口配置，均支持一键拉取远端模型列表并点选
 */
class AiAssistantActivity : Activity() {

    private lateinit var prefs: SecurePrefs
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerExecutor = Executors.newSingleThreadExecutor()

    private val selectedDay: Calendar = Calendar.getInstance()
    private var currentTab = 0 // 0=progress, 1=summary, 2=search, 3=config
    private var summaryMode = 0 // 0=overview, 1=calls, 2=ambient

    private var overviewMd = ""
    private var callsMd = ""
    private var ambientMd = ""
    private var loadedBundle: DayTranscriptBundle = DayTranscriptBundle("")
    private var searchHits: List<SearchHit> = emptyList()
    private var progressItems: List<ChunkTranscribeItem> = emptyList()

    private val hitsAdapter = SearchHitAdapter()
    private val progressAdapter = ProgressItemAdapter()

    private val progressListener: (TranscribeProgress) -> Unit = { p ->
        mainHandler.post { renderProgress(p) }
    }

    private lateinit var tvAiStateBadge: TextView
    private lateinit var tvAiStatus: TextView
    private lateinit var tvProgressSummary: TextView
    private lateinit var pbTranscribe: ProgressBar
    private lateinit var tvSummaryContent: TextView
    private lateinit var tvAiAnswer: TextView

    private lateinit var btnAiPickDate: Button
    private lateinit var tabProgress: Button
    private lateinit var tabSummary: Button
    private lateinit var tabSearch: Button
    private lateinit var tabConfig: Button
    private lateinit var btnRefreshProgress: Button
    private lateinit var btnStartBatchAsr: Button
    private lateinit var btnStopBatchAsr: Button
    private lateinit var btnModeOverview: Button
    private lateinit var btnModeCalls: Button
    private lateinit var btnModeAmbient: Button
    private lateinit var btnFetchCloud: Button
    private lateinit var btnRunAiDay: Button
    private lateinit var btnShowAllPlain: Button
    private lateinit var btnSearchKeyword: Button
    private lateinit var btnSearchAi: Button
    private lateinit var btnFetchAsrModels: Button
    private lateinit var btnFetchAsrCallModels: Button
    private lateinit var btnFetchLlmModels: Button
    private lateinit var btnToggleAsrKey: Button
    private lateinit var btnToggleLlmKey: Button
    private lateinit var btnSaveAiConfig: Button
    private lateinit var btnTestLlm: Button

    private var showAsrKey = false
    private var showLlmKey = false

    private lateinit var panelProgress: LinearLayout
    private lateinit var panelSummary: LinearLayout
    private lateinit var panelSearch: LinearLayout
    private lateinit var panelConfig: ScrollView

    private lateinit var lvTranscribeItems: ListView
    private lateinit var etSearchQuery: EditText
    private lateinit var lvSearchHits: ListView

    private lateinit var swAiEnabled: Switch
    private lateinit var swAsrAutoRun: Switch
    private lateinit var swAiAutoSync: Switch
    private lateinit var etAsrBase: EditText
    private lateinit var etAsrKey: EditText
    private lateinit var etAsrModel: EditText
    private lateinit var etAsrCallModel: EditText
    private lateinit var etLlmBase: EditText
    private lateinit var etLlmKey: EditText
    private lateinit var etLlmModel: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.init(this)
        prefs = SecurePrefs(this)
        setContentView(R.layout.activity_ai)
        PrivacyScreenHelper.apply(this, prefs.loadPrivacyScreenEnabledFast())

        intent?.getStringExtra(EXTRA_INITIAL_DATE)?.let { dateStr ->
            runCatching {
                SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(dateStr)?.let { selectedDay.time = dOrNow(it) }
            }
        }

        applyInsets()
        bindViews()
        loadConfigIntoUi()
        bindActions()

        renderDateButton()
        renderBadge()
        // 兼容旧版 PlaybackActivity 传来的 tab=1（检索）映射为 tab=2
        val reqTab = intent?.getIntExtra(EXTRA_INITIAL_TAB, 0) ?: 0
        switchTab(reqTab.coerceIn(0, 3))
        loadLocalCacheForSelectedDay()
        renderProgress(AutoTranscribeManager.latestProgress)
        if (prefs.loadConfig().isWebDavConfigured) {
            fetchCloudArtifacts(silentIfMissing = true)
            AutoTranscribeManager.refreshDayProgress(this, currentDateStr())
        }
    }

    private fun dOrNow(d: java.util.Date): java.util.Date = d

    override fun onResume() {
        super.onResume()
        PrivacyScreenHelper.apply(this, prefs.loadPrivacyScreenEnabledFast())
        PrivacyScreenHelper.clearBlur(this)
        AutoTranscribeManager.addListener(progressListener)
        renderProgress(AutoTranscribeManager.latestProgress)
    }

    override fun onPause() {
        super.onPause()
        PrivacyScreenHelper.applyBlurOnPause(this, prefs.loadPrivacyScreenEnabledFast())
        AutoTranscribeManager.removeListener(progressListener)
    }

    override fun onDestroy() {
        super.onDestroy()
        workerExecutor.shutdownNow()
    }

    private fun applyInsets() {
        val root = findViewById<LinearLayout>(R.id.aiRoot)
        val baseL = root.paddingLeft
        val baseT = root.paddingTop
        val baseR = root.paddingRight
        val baseB = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(baseL + bars.left, baseT + bars.top, baseR + bars.right, baseB + bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private fun bindViews() {
        tvAiStateBadge = findViewById(R.id.tvAiStateBadge)
        tvAiStatus = findViewById(R.id.tvAiStatus)
        tvProgressSummary = findViewById(R.id.tvProgressSummary)
        pbTranscribe = findViewById(R.id.pbTranscribe)
        tvSummaryContent = findViewById(R.id.tvSummaryContent)
        tvAiAnswer = findViewById(R.id.tvAiAnswer)
        tvAiAnswer.movementMethod = ScrollingMovementMethod()

        btnAiPickDate = findViewById(R.id.btnAiPickDate)
        tabProgress = findViewById(R.id.tabProgress)
        tabSummary = findViewById(R.id.tabSummary)
        tabSearch = findViewById(R.id.tabSearch)
        tabConfig = findViewById(R.id.tabConfig)
        btnRefreshProgress = findViewById(R.id.btnRefreshProgress)
        btnStartBatchAsr = findViewById(R.id.btnStartBatchAsr)
        btnStopBatchAsr = findViewById(R.id.btnStopBatchAsr)
        btnModeOverview = findViewById(R.id.btnModeOverview)
        btnModeCalls = findViewById(R.id.btnModeCalls)
        btnModeAmbient = findViewById(R.id.btnModeAmbient)
        btnFetchCloud = findViewById(R.id.btnFetchCloud)
        btnRunAiDay = findViewById(R.id.btnRunAiDay)
        btnShowAllPlain = findViewById(R.id.btnShowAllPlain)
        btnSearchKeyword = findViewById(R.id.btnSearchKeyword)
        btnSearchAi = findViewById(R.id.btnSearchAi)
        btnFetchAsrModels = findViewById(R.id.btnFetchAsrModels)
        btnFetchAsrCallModels = findViewById(R.id.btnFetchAsrCallModels)
        btnFetchLlmModels = findViewById(R.id.btnFetchLlmModels)
        btnToggleAsrKey = findViewById(R.id.btnToggleAsrKey)
        btnToggleLlmKey = findViewById(R.id.btnToggleLlmKey)
        btnSaveAiConfig = findViewById(R.id.btnSaveAiConfig)
        btnTestLlm = findViewById(R.id.btnTestLlm)

        panelProgress = findViewById(R.id.panelProgress)
        panelSummary = findViewById(R.id.panelSummary)
        panelSearch = findViewById(R.id.panelSearch)
        panelConfig = findViewById(R.id.panelConfig)

        lvTranscribeItems = findViewById(R.id.lvTranscribeItems)
        lvTranscribeItems.adapter = progressAdapter

        etSearchQuery = findViewById(R.id.etSearchQuery)
        lvSearchHits = findViewById(R.id.lvSearchHits)
        lvSearchHits.adapter = hitsAdapter

        swAiEnabled = findViewById(R.id.swAiEnabled)
        swAsrAutoRun = findViewById(R.id.swAsrAutoRun)
        swAiAutoSync = findViewById(R.id.swAiAutoSync)
        etAsrBase = findViewById(R.id.etAsrBase)
        etAsrKey = findViewById(R.id.etAsrKey)
        etAsrModel = findViewById(R.id.etAsrModel)
        etAsrCallModel = findViewById(R.id.etAsrCallModel)
        etLlmBase = findViewById(R.id.etLlmBase)
        etLlmKey = findViewById(R.id.etLlmKey)
        etLlmModel = findViewById(R.id.etLlmModel)
    }

    private fun loadConfigIntoUi() {
        val cfg = prefs.loadConfig()
        swAiEnabled.isChecked = cfg.aiEnabled
        swAsrAutoRun.isChecked = cfg.asrAutoRun
        swAiAutoSync.isChecked = cfg.aiAutoSyncSummary
        etAsrBase.setText(cfg.asrApiBase)
        etAsrKey.setText(cfg.asrApiKey)
        etAsrModel.setText(cfg.asrModel)
        etAsrCallModel.setText(cfg.asrCallModel)
        etLlmBase.setText(cfg.llmApiBase)
        etLlmKey.setText(cfg.llmApiKey)
        etLlmModel.setText(cfg.llmModel)
    }

    private fun saveAiConfigFromUi() {
        val cur = prefs.loadConfig()
        val updated = cur.copy(
            aiEnabled = swAiEnabled.isChecked,
            asrAutoRun = swAsrAutoRun.isChecked,
            aiAutoSyncSummary = swAiAutoSync.isChecked,
            asrApiBase = etAsrBase.text.toString().trim().trimEnd('/'),
            asrApiKey = etAsrKey.text.toString().trim(),
            asrModel = etAsrModel.text.toString().trim().ifEmpty { "FunAudioLLM/SenseVoiceSmall" },
            asrCallModel = etAsrCallModel.text.toString().trim(),
            llmApiBase = etLlmBase.text.toString().trim().trimEnd('/'),
            llmApiKey = etLlmKey.text.toString().trim(),
            llmModel = etLlmModel.text.toString().trim()
        )
        prefs.saveConfig(updated)
        renderBadge()
    }

    private fun bindActions() {
        findViewById<Button>(R.id.btnAiBack).setOnClickListener { finish() }

        findViewById<Button>(R.id.btnAiPrevDay).setOnClickListener {
            selectedDay.add(Calendar.DAY_OF_MONTH, -1)
            onDateChanged()
        }
        findViewById<Button>(R.id.btnAiNextDay).setOnClickListener {
            selectedDay.add(Calendar.DAY_OF_MONTH, 1)
            onDateChanged()
        }
        btnAiPickDate.setOnClickListener {
            DatePickerDialog(
                this,
                { _, y, m, d ->
                    selectedDay.set(y, m, d)
                    onDateChanged()
                },
                selectedDay.get(Calendar.YEAR),
                selectedDay.get(Calendar.MONTH),
                selectedDay.get(Calendar.DAY_OF_MONTH)
            ).show()
        }

        tabProgress.setOnClickListener { switchTab(0) }
        tabSummary.setOnClickListener { switchTab(1) }
        tabSearch.setOnClickListener { switchTab(2) }
        tabConfig.setOnClickListener { switchTab(3) }

        btnRefreshProgress.setOnClickListener {
            loadLocalCacheForSelectedDay()
            AutoTranscribeManager.refreshDayProgress(this, currentDateStr())
        }
        btnStartBatchAsr.setOnClickListener {
            saveAiConfigFromUi()
            val cfg = prefs.loadConfig()
            if (!cfg.isAsrConfigured) {
                toast("请先配置独立转文字 API (ASR)")
                switchTab(3)
                return@setOnClickListener
            }
            AutoTranscribeManager.startBatch(this, currentDateStr())
        }
        btnStopBatchAsr.setOnClickListener {
            AutoTranscribeManager.stop()
        }

        lvTranscribeItems.setOnItemClickListener { _, _, position, _ ->
            if (position !in progressItems.indices) return@setOnItemClickListener
            val item = progressItems[position]
            when (item.state) {
                ChunkTranscribeState.DONE -> showChunkPlainTextDialog(item)
                ChunkTranscribeState.RUNNING -> toast("正在转写中: ${item.fileName}")
                else -> {
                    AlertDialog.Builder(this)
                        .setTitle(item.fileName)
                        .setMessage(
                            when {
                                item.error.isNotEmpty() -> "上次失败: ${item.error}\n\n是否立即重试转写这一片？"
                                item.state == ChunkTranscribeState.NO_SPEECH -> "该片已识别完成，但仅含静音或底噪语气词。\n\n是否强制重新转写？"
                                else -> "此切片尚未转写，是否立即单独优先转写？"
                            }
                        )
                        .setPositiveButton("立即转写") { _, _ ->
                            saveAiConfigFromUi()
                            AutoTranscribeManager.startBatch(this, currentDateStr(), onlySingleFile = item.fileName)
                        }
                        .setNeutralButton("直接听原声") { _, _ ->
                            val startSec = TimelinePlanner.parseStartSecOfDay(item.fileName) ?: 0.0
                            jumpToPlayback(currentDateStr(), startSec)
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            }
        }

        btnModeOverview.setOnClickListener { summaryMode = 0; renderSummaryMode() }
        btnModeCalls.setOnClickListener { summaryMode = 1; renderSummaryMode() }
        btnModeAmbient.setOnClickListener { summaryMode = 2; renderSummaryMode() }

        btnFetchCloud.setOnClickListener { fetchCloudArtifacts(silentIfMissing = false) }
        btnRunAiDay.setOnClickListener { runGenerateSummariesOnly() }

        btnShowAllPlain.setOnClickListener { showAllPlainText() }
        btnSearchKeyword.setOnClickListener { runKeywordSearch() }
        btnSearchAi.setOnClickListener { runAiQuestionSearch() }

        lvSearchHits.setOnItemClickListener { _, _, position, _ ->
            if (position !in searchHits.indices) return@setOnItemClickListener
            val seg = searchHits[position].segment
            jumpToPlayback(seg.dateStr, seg.startSecOfDay)
        }

        swAiEnabled.setOnCheckedChangeListener { _, _ -> saveAiConfigFromUi() }
        swAsrAutoRun.setOnCheckedChangeListener { _, _ -> saveAiConfigFromUi() }
        swAiAutoSync.setOnCheckedChangeListener { _, _ -> saveAiConfigFromUi() }

        btnFetchAsrModels.setOnClickListener {
            fetchAndPickModel(
                apiBase = etAsrBase.text.toString().trim(),
                apiKey = etAsrKey.text.toString().trim(),
                preferAudio = true,
                title = "选择 24h 环境录音 ASR 模型",
                targetEdit = etAsrModel
            )
        }
        btnFetchAsrCallModels.setOnClickListener {
            fetchAndPickModel(
                apiBase = etAsrBase.text.toString().trim(),
                apiKey = etAsrKey.text.toString().trim(),
                preferAudio = true,
                title = "选择电话通话 ASR 模型",
                targetEdit = etAsrCallModel
            )
        }
        btnFetchLlmModels.setOnClickListener {
            fetchAndPickModel(
                apiBase = etLlmBase.text.toString().trim(),
                apiKey = etLlmKey.text.toString().trim(),
                preferAudio = false,
                title = "选择大模型 (LLM)",
                targetEdit = etLlmModel
            )
        }

        btnToggleAsrKey.setOnClickListener {
            showAsrKey = !showAsrKey
            val pos = etAsrKey.selectionStart
            etAsrKey.inputType = if (showAsrKey) {
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            etAsrKey.setSelection(pos.coerceIn(0, etAsrKey.text.length))
            btnToggleAsrKey.text = if (showAsrKey) "隐藏" else "显示"
        }

        btnToggleLlmKey.setOnClickListener {
            showLlmKey = !showLlmKey
            val pos = etLlmKey.selectionStart
            etLlmKey.inputType = if (showLlmKey) {
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            etLlmKey.setSelection(pos.coerceIn(0, etLlmKey.text.length))
            btnToggleLlmKey.text = if (showLlmKey) "隐藏" else "显示"
        }

        btnSaveAiConfig.setOnClickListener {
            saveAiConfigFromUi()
            AppLogger.log("AI", "已保存独立 AI 接口配置（密钥已加密存储）")
            toast("AI 配置已保存")
        }

        btnTestLlm.setOnClickListener {
            saveAiConfigFromUi()
            val cfg = prefs.loadConfig()
            if (!cfg.isLlmConfigured) {
                toast("请先填写大模型 API 地址与模型 ID")
                return@setOnClickListener
            }
            setStatus("正在测试大模型连通性...")
            btnTestLlm.isEnabled = false
            workerExecutor.execute {
                val msg = try {
                    LlmApiClient(cfg.llmApiBase, cfg.llmApiKey, cfg.llmModel).testConnection()
                } catch (e: Exception) {
                    "失败: ${e.message ?: e.javaClass.simpleName}"
                }
                mainHandler.post {
                    btnTestLlm.isEnabled = true
                    setStatus(msg)
                    AppLogger.log("AI", msg)
                    AlertDialog.Builder(this)
                        .setTitle(if (msg.startsWith("大模型连通成功")) "连通成功" else "连通失败")
                        .setMessage(msg)
                        .setPositiveButton("知道了", null)
                        .show()
                }
            }
        }
    }

    private fun fetchAndPickModel(
        apiBase: String,
        apiKey: String,
        preferAudio: Boolean,
        title: String,
        targetEdit: EditText
    ) {
        if (apiBase.isBlank()) {
            toast("请先填写接口 Base URL")
            return
        }
        setStatus("正在从 $apiBase 拉取模型列表...")
        workerExecutor.execute {
            try {
                val models = ModelDiscoveryClient.fetchModels(apiBase, apiKey, preferAudio)
                mainHandler.post {
                    if (models.isEmpty()) {
                        setStatus("接口未返回可用模型")
                        toast("接口未返回可用模型")
                        return@post
                    }
                    setStatus("已拉取 ${models.size} 个模型")
                    val arr = models.toTypedArray()
                    AlertDialog.Builder(this)
                        .setTitle("$title (${models.size})")
                        .setItems(arr) { _, which ->
                            targetEdit.setText(arr[which])
                            saveAiConfigFromUi()
                            toast("已选择: ${arr[which]}")
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            } catch (e: Exception) {
                mainHandler.post {
                    val msg = "拉取模型失败: ${e.message ?: e.javaClass.simpleName}"
                    setStatus(msg)
                    AlertDialog.Builder(this)
                        .setTitle("拉取模型失败")
                        .setMessage(msg)
                        .setPositiveButton("知道了", null)
                        .show()
                }
            }
        }
    }

    private fun showChunkPlainTextDialog(item: ChunkTranscribeItem) {
        loadLocalCacheForSelectedDay()
        val segs = loadedBundle.segments.filter { it.fileName == item.fileName }.sortedBy { it.startSecOfDay }
        val text = if (segs.isEmpty()) {
            "本地暂未加载到该切片明文，请先点「拉取云端纪要」。"
        } else {
            segs.joinToString("\n\n") { s ->
                val spk = if (s.speaker.isNotBlank()) "[${s.speaker}] " else ""
                "[${TimelinePlanner.formatSecOfDay(s.startSecOfDay)}] $spk${s.text}"
            }
        }
        val tv = TextView(this).apply {
            this.text = text
            setTextIsSelectable(true)
            setPadding(40, 24, 40, 24)
            textSize = 13f
            setLineSpacing(4f, 1.1f)
            setTextColor(getColor(R.color.text_primary))
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        val startSec = TimelinePlanner.parseStartSecOfDay(item.fileName) ?: 0.0
        AlertDialog.Builder(this)
            .setTitle("${if (item.isCall) "通话" else "环境"}明文 · ${item.fileName}")
            .setView(scroll)
            .setPositiveButton("跳播原声 ▶") { _, _ -> jumpToPlayback(currentDateStr(), startSec) }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun jumpToPlayback(dateStr: String, secOfDay: Double) {
        val intent = Intent(this, PlaybackActivity::class.java).apply {
            putExtra(PlaybackActivity.EXTRA_INITIAL_DATE, dateStr)
            putExtra(PlaybackActivity.EXTRA_SEEK_SEC, secOfDay)
        }
        startActivity(intent)
    }

    private fun onDateChanged() {
        renderDateButton()
        loadLocalCacheForSelectedDay()
        if (prefs.loadConfig().isWebDavConfigured) {
            fetchCloudArtifacts(silentIfMissing = true)
            AutoTranscribeManager.refreshDayProgress(this, currentDateStr())
        }
    }

    private fun switchTab(idx: Int) {
        currentTab = idx
        panelProgress.visibility = if (idx == 0) View.VISIBLE else View.GONE
        panelSummary.visibility = if (idx == 1) View.VISIBLE else View.GONE
        panelSearch.visibility = if (idx == 2) View.VISIBLE else View.GONE
        panelConfig.visibility = if (idx == 3) View.VISIBLE else View.GONE

        fun styleTab(btn: Button, active: Boolean) {
            btn.setBackgroundResource(if (active) R.drawable.bg_btn_primary else R.drawable.bg_btn_secondary)
            btn.setTextColor(if (active) Color.WHITE else getColor(R.color.text_primary))
        }
        styleTab(tabProgress, idx == 0)
        styleTab(tabSummary, idx == 1)
        styleTab(tabSearch, idx == 2)
        styleTab(tabConfig, idx == 3)
    }

    private fun renderProgress(p: TranscribeProgress) {
        if (p.dateStr.isNotEmpty() && p.dateStr != currentDateStr()) return
        progressItems = p.items
        progressAdapter.notifyDataSetChanged()
        pbTranscribe.progress = p.percent
        tvProgressSummary.text =
            "已处理: ${p.completedCount} / ${p.totalCount} 片 (${p.percent}%)  ·  有效 ${p.doneCount}  ·  无声 ${p.noSpeechCount}  ·  待转 ${p.pendingCount}" +
                if (p.failedCount > 0) "  ·  失败 ${p.failedCount}" else ""
        btnStartBatchAsr.isEnabled = !p.isRunning
        btnStopBatchAsr.isEnabled = p.isRunning
        if (p.statusText.isNotEmpty()) {
            setStatus(p.statusText)
        }
        // 转写完成后同步刷新本地明文缓存
        if (!p.isRunning && p.doneCount > 0) {
            loadLocalCacheForSelectedDay()
        }
    }

    private fun renderDateButton() {
        btnAiPickDate.text = currentDateStr()
    }

    private fun renderBadge() {
        val cfg = prefs.loadConfig()
        val label = when {
            cfg.aiEnabled && cfg.asrAutoRun -> "自动转写中"
            cfg.aiEnabled -> "AI 已启用"
            else -> "AI 已关闭"
        }
        tvAiStateBadge.text = label
        tvAiStateBadge.setTextColor(
            if (cfg.aiEnabled) getColor(R.color.accent_success) else getColor(R.color.text_muted)
        )
    }

    private fun renderSummaryMode() {
        fun style(btn: Button, active: Boolean) {
            btn.setBackgroundResource(if (active) R.drawable.bg_badge else R.drawable.bg_btn_secondary)
            btn.setTextColor(if (active) getColor(R.color.accent_primary) else getColor(R.color.text_primary))
        }
        style(btnModeOverview, summaryMode == 0)
        style(btnModeCalls, summaryMode == 1)
        style(btnModeAmbient, summaryMode == 2)

        val content = when (summaryMode) {
            1 -> callsMd.ifBlank { "当日暂无【电话通话录音纪要】。\n可点「拉取云端纪要」或「生成纪要并同步云端」。" }
            2 -> ambientMd.ifBlank { "当日暂无【24小时环境录音纪要】。\n可点「拉取云端纪要」或「生成纪要并同步云端」。" }
            else -> overviewMd.ifBlank { "当日暂无【每日总索引纪要】。\n可点「拉取云端纪要」或「生成纪要并同步云端」。" }
        }
        tvSummaryContent.text = content
    }

    private fun currentDateStr(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(selectedDay.time)
    private fun currentDatePath(): String = currentDateStr().replace('-', '/')
    private fun currentCompactDate(): String = currentDateStr().replace("-", "")

    private fun cacheDirForDay(dateStr: String): File = File(filesDir, "ai_cache/$dateStr").apply { mkdirs() }

    private fun loadLocalCacheForSelectedDay() {
        val dateStr = currentDateStr()
        val compact = currentCompactDate()
        val dir = cacheDirForDay(dateStr)

        overviewMd = File(dir, "summary_$compact.md").takeIf { it.exists() }?.readText().orEmpty()
        callsMd = File(dir, "summary_calls_$compact.md").takeIf { it.exists() }?.readText().orEmpty()
        ambientMd = File(dir, "summary_ambient_$compact.md").takeIf { it.exists() }?.readText().orEmpty()
        loadedBundle = File(dir, "transcript_$compact.json").takeIf { it.exists() }?.let {
            runCatching { DayTranscriptBundle.fromJsonString(it.readText(), dateStr) }.getOrNull()
        } ?: DayTranscriptBundle(dateStr)

        renderSummaryMode()
    }

    private fun fetchCloudArtifacts(silentIfMissing: Boolean) {
        val cfg = prefs.loadConfig()
        if (!cfg.isWebDavConfigured) {
            if (!silentIfMissing) toast("请先在主页配置 WebDAV 服务器")
            return
        }
        val dateStr = currentDateStr()
        val datePath = currentDatePath()
        val compact = currentCompactDate()
        val dir = cacheDirForDay(dateStr)

        setStatus("正在从 WebDAV 拉取 $dateStr 纪要与明文索引...")
        btnFetchCloud.isEnabled = false
        workerExecutor.execute {
            try {
                val dav = WebDavClient(cfg.webDavUrl, cfg.username, cfg.password, 15_000, 45_000)
                val remoteDay = WebDavClient.joinPaths(cfg.remoteBaseDir, datePath)
                val rOverview = dav.downloadText(WebDavClient.joinPaths(remoteDay, "summary_$compact.md"))
                val rCalls = dav.downloadText(WebDavClient.joinPaths(remoteDay, "summary_calls_$compact.md"))
                val rAmbient = dav.downloadText(WebDavClient.joinPaths(remoteDay, "summary_ambient_$compact.md"))
                val rTranscript = dav.downloadText(WebDavClient.joinPaths(remoteDay, "transcript_$compact.json"))

                var hitCount = 0
                if (!rOverview.isNullOrBlank()) { File(dir, "summary_$compact.md").writeText(rOverview); hitCount++ }
                if (!rCalls.isNullOrBlank()) { File(dir, "summary_calls_$compact.md").writeText(rCalls); hitCount++ }
                if (!rAmbient.isNullOrBlank()) { File(dir, "summary_ambient_$compact.md").writeText(rAmbient); hitCount++ }
                if (!rTranscript.isNullOrBlank()) { File(dir, "transcript_$compact.json").writeText(rTranscript); hitCount++ }

                mainHandler.post {
                    btnFetchCloud.isEnabled = true
                    if (hitCount > 0) {
                        loadLocalCacheForSelectedDay()
                        setStatus("云端同步成功：已拉取 $hitCount 个文件（${loadedBundle.segments.size} 条明文）")
                    } else if (!silentIfMissing) {
                        setStatus("云端当日尚无 AI 纪要")
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    btnFetchCloud.isEnabled = true
                    val msg = "拉取失败: ${e.message ?: e.javaClass.simpleName}"
                    setStatus(msg)
                    if (!silentIfMissing) toast(msg)
                }
            }
        }
    }

    private fun runGenerateSummariesOnly() {
        val cfg = prefs.loadConfig()
        if (!cfg.aiEnabled) {
            toast("请先在「接口开关」启用 AI 总开关")
            switchTab(3)
            return
        }
        if (!cfg.isLlmConfigured) {
            toast("请先配置独立大模型 API")
            switchTab(3)
            return
        }
        loadLocalCacheForSelectedDay()
        if (loadedBundle.segments.isEmpty()) {
            toast("暂无已转写明文，请先在「转写进度」转写或拉取云端")
            switchTab(0)
            return
        }

        val dateStr = currentDateStr()
        val datePath = currentDatePath()
        val compact = currentCompactDate()
        val dir = cacheDirForDay(dateStr)

        btnRunAiDay.isEnabled = false
        btnRunAiDay.text = "生成中..."
        workerExecutor.execute {
            try {
                val llm = LlmApiClient(cfg.llmApiBase, cfg.llmApiKey, cfg.llmModel)
                val callSegs = loadedBundle.segments.filter { it.isCall }
                val ambientSegs = loadedBundle.segments.filter { !it.isCall }

                mainHandler.post { setStatus("正在生成独立【电话通话纪要】...") }
                val newCallsMd = AiSummaryBuilder.buildCallsSummary(llm, dateStr, callSegs)
                File(dir, "summary_calls_$compact.md").writeText(newCallsMd)

                val newAmbientMd = AiSummaryBuilder.buildAmbientSummary(llm, dateStr, ambientSegs) { msg ->
                    mainHandler.post { setStatus(msg) }
                }
                File(dir, "summary_ambient_$compact.md").writeText(newAmbientMd)

                val newOverviewMd = AiSummaryBuilder.buildOverview(
                    dateStr, callSegs.size, ambientSegs.size, newCallsMd, newAmbientMd, compact
                )
                File(dir, "summary_$compact.md").writeText(newOverviewMd)

                if (cfg.aiAutoSyncSummary && cfg.isWebDavConfigured) {
                    mainHandler.post { setStatus("正在校验并同步纪要至云端 WebDAV...") }
                    val dav = WebDavClient(cfg.webDavUrl, cfg.username, cfg.password, 20_000, 60_000)
                    val remoteDay = WebDavClient.joinPaths(cfg.remoteBaseDir, datePath)
                    dav.ensureDirectoryRecursive(remoteDay)
                    dav.uploadText(newCallsMd, WebDavClient.joinPaths(remoteDay, "summary_calls_$compact.md"), "text/markdown; charset=utf-8")
                    dav.uploadText(newAmbientMd, WebDavClient.joinPaths(remoteDay, "summary_ambient_$compact.md"), "text/markdown; charset=utf-8")
                    dav.uploadText(newOverviewMd, WebDavClient.joinPaths(remoteDay, "summary_$compact.md"), "text/markdown; charset=utf-8")
                }

                mainHandler.post {
                    btnRunAiDay.isEnabled = true
                    btnRunAiDay.text = "生成并同步"
                    loadLocalCacheForSelectedDay()
                    val msg = "纪要已生成" + if (cfg.aiAutoSyncSummary) "并上传云端" else ""
                    setStatus(msg)
                    toast(msg)
                }
            } catch (e: Exception) {
                mainHandler.post {
                    btnRunAiDay.isEnabled = true
                    btnRunAiDay.text = "生成并同步"
                    val msg = "生成失败: ${e.message ?: e.javaClass.simpleName}"
                    setStatus(msg)
                    AlertDialog.Builder(this)
                        .setTitle("生成纪要失败")
                        .setMessage(msg)
                        .setPositiveButton("知道了", null)
                        .show()
                }
            }
        }
    }

    private fun showAllPlainText() {
        loadLocalCacheForSelectedDay()
        if (loadedBundle.segments.isEmpty()) {
            toast("当日暂无明文记录，请先拉取云端或完成转写")
            return
        }
        val hits = loadedBundle.segments.sortedBy { it.startSecOfDay }.map { SearchHit(it, 1.0) }
        searchHits = hits
        hitsAdapter.notifyDataSetChanged()
        tvAiAnswer.text = "已列出 ${currentDateStr()} 全部 ${hits.size} 条明文原话（按时间排序，点击任意行直接跳播原声）。"
    }

    private fun runKeywordSearch() {
        val q = etSearchQuery.text.toString().trim()
        if (q.isEmpty()) {
            showAllPlainText()
            return
        }
        loadLocalCacheForSelectedDay()
        if (loadedBundle.segments.isEmpty()) {
            toast("当日暂无明文记录，请先拉取云端或完成转写")
            return
        }
        val hits = AiSearchEngine.keywordSearch(loadedBundle.segments, q, limit = 100)
        searchHits = hits
        hitsAdapter.notifyDataSetChanged()
        tvAiAnswer.text = "手工搜词「$q」命中 ${hits.size} 条（免费本地秒查，点击跳播原声）。"
    }

    private fun runAiQuestionSearch() {
        val q = etSearchQuery.text.toString().trim()
        if (q.isEmpty()) {
            toast("请输入要问 AI 的问题")
            return
        }
        val cfg = prefs.loadConfig()
        if (!cfg.aiEnabled) {
            toast("请先在「接口开关」启用 AI 总开关")
            switchTab(3)
            return
        }
        if (!cfg.isLlmConfigured) {
            toast("请先配置独立大模型 API")
            switchTab(3)
            return
        }
        loadLocalCacheForSelectedDay()
        if (loadedBundle.segments.isEmpty()) {
            toast("当日暂无明文记录")
            return
        }
        btnSearchAi.isEnabled = false
        btnSearchAi.text = "思考中..."
        tvAiAnswer.text = "AI 正在检索证据并组织答案..."
        workerExecutor.execute {
            try {
                val llm = LlmApiClient(cfg.llmApiBase, cfg.llmApiKey, cfg.llmModel)
                val res = AiSearchEngine.aiSearch(loadedBundle.segments, llm, q)
                mainHandler.post {
                    btnSearchAi.isEnabled = true
                    btnSearchAi.text = "AI 问答"
                    tvAiAnswer.text = res.answer
                    searchHits = res.citations
                    hitsAdapter.notifyDataSetChanged()
                }
            } catch (e: Exception) {
                mainHandler.post {
                    btnSearchAi.isEnabled = true
                    btnSearchAi.text = "AI 问答"
                    tvAiAnswer.text = "AI 检索失败: ${e.message ?: e.javaClass.simpleName}"
                }
            }
        }
    }

    private fun setStatus(msg: String) {
        tvAiStatus.text = msg
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private inner class ProgressItemAdapter : BaseAdapter() {
        override fun getCount(): Int = progressItems.size
        override fun getItem(position: Int): ChunkTranscribeItem = progressItems[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = (convertView as? LinearLayout) ?: LinearLayout(this@AiAssistantActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(6, 12, 6, 12)
                val top = TextView(this@AiAssistantActivity).apply {
                    id = android.R.id.text1
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                }
                val sub = TextView(this@AiAssistantActivity).apply {
                    id = android.R.id.text2
                    textSize = 11f
                }
                addView(top)
                addView(sub)
            }
            val item = progressItems[position]
            val top = row.findViewById<TextView>(android.R.id.text1)
            val sub = row.findViewById<TextView>(android.R.id.text2)
            val badge = when (item.state) {
                ChunkTranscribeState.DONE -> "✅ 已转"
                ChunkTranscribeState.NO_SPEECH -> "⚪ 无声"
                ChunkTranscribeState.RUNNING -> "⏳ 转写中"
                ChunkTranscribeState.FAILED -> "❌ 失败"
                ChunkTranscribeState.PENDING -> "⏸ 待转"
            }
            val kindLabel = if (item.isCall) "通话" else "环境"
            top.text = "$badge  [$kindLabel] ${item.fileName}"
            top.setTextColor(
                when (item.state) {
                    ChunkTranscribeState.DONE -> getColor(R.color.accent_success)
                    ChunkTranscribeState.NO_SPEECH -> getColor(R.color.text_muted)
                    ChunkTranscribeState.RUNNING -> getColor(R.color.accent_primary)
                    ChunkTranscribeState.FAILED -> getColor(R.color.accent_danger)
                    ChunkTranscribeState.PENDING -> getColor(R.color.text_secondary)
                }
            )
            sub.text = when (item.state) {
                ChunkTranscribeState.DONE -> "${FormatUtils.formatBytes(item.sizeBytes)} · ${item.segmentCount} 条 / ${item.charCount} 字（点击查看明文）"
                ChunkTranscribeState.NO_SPEECH -> "${FormatUtils.formatBytes(item.sizeBytes)} · 静音或纯底噪（已跳过重复转写，点击可重转）"
                ChunkTranscribeState.FAILED -> "${FormatUtils.formatBytes(item.sizeBytes)} · ${item.error}"
                ChunkTranscribeState.RUNNING -> "${FormatUtils.formatBytes(item.sizeBytes)} · 正在上传 ASR 接口识别..."
                ChunkTranscribeState.PENDING -> "${FormatUtils.formatBytes(item.sizeBytes)} · 未转写（点击可单独优先转）"
            }
            sub.setTextColor(getColor(R.color.text_muted))
            return row
        }
    }

    private inner class SearchHitAdapter : BaseAdapter() {
        override fun getCount(): Int = searchHits.size
        override fun getItem(position: Int): SearchHit = searchHits[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val box = (convertView as? LinearLayout) ?: LinearLayout(this@AiAssistantActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(6, 14, 6, 14)
                val meta = TextView(this@AiAssistantActivity).apply {
                    id = android.R.id.text1
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                }
                val body = TextView(this@AiAssistantActivity).apply {
                    id = android.R.id.text2
                    textSize = 13f
                    maxLines = 4
                }
                addView(meta)
                addView(body)
            }
            val hit = searchHits[position].segment
            val meta = box.findViewById<TextView>(android.R.id.text1)
            val body = box.findViewById<TextView>(android.R.id.text2)
            val time = TimelinePlanner.formatSecOfDay(hit.startSecOfDay)
            val tag = if (hit.isCall) "通话" else "环境"
            val spk = if (hit.speaker.isNotBlank()) " · ${hit.speaker}" else ""
            meta.text = "[$time][$tag$spk] ${hit.fileName}  (跳播 ▶)"
            meta.setTextColor(
                if (hit.isCall) Color.parseColor("#A855F7") else getColor(R.color.accent_success)
            )
            body.text = hit.text
            body.setTextColor(getColor(R.color.text_primary))
            return box
        }
    }

    companion object {
        const val EXTRA_INITIAL_DATE = "extra_initial_date"
        const val EXTRA_INITIAL_TAB = "extra_initial_tab"
    }
}
