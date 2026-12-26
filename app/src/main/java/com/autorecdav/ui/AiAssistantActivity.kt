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
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.autorecdav.R
import com.autorecdav.ai.AiSearchEngine
import com.autorecdav.ai.AiSummaryBuilder
import com.autorecdav.ai.AsrApiClient
import com.autorecdav.ai.DayTranscriptBundle
import com.autorecdav.ai.LlmApiClient
import com.autorecdav.ai.SearchHit
import com.autorecdav.ai.TranscriptSegment
import com.autorecdav.playback.TimelinePlanner
import com.autorecdav.util.AppLogger
import com.autorecdav.util.SecurePrefs
import com.autorecdav.webdav.WebDavClient
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 独立 AI 纪要与双模检索界面（纯加法模块，不影响后台录音与 WebDAV 同步）：
 * - 区分【电话通话纪要】与【24小时环境录音纪要】
 * - 独立 ASR 转文字接口 + 独立 LLM 大模型接口
 * - 手工关键词秒查 + AI 语义问答，点击结果直跳 24h 时间轴播放原声
 */
class AiAssistantActivity : Activity() {

    private lateinit var prefs: SecurePrefs
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerExecutor = Executors.newSingleThreadExecutor()

    private val selectedDay: Calendar = Calendar.getInstance()
    private var currentTab = 0 // 0=summary, 1=search, 2=config
    private var summaryMode = 0 // 0=overview, 1=calls, 2=ambient

    private var overviewMd = ""
    private var callsMd = ""
    private var ambientMd = ""
    private var loadedBundle: DayTranscriptBundle = DayTranscriptBundle("")
    private var searchHits: List<SearchHit> = emptyList()
    private val hitsAdapter = SearchHitAdapter()

    private lateinit var tvAiStateBadge: TextView
    private lateinit var tvAiStatus: TextView
    private lateinit var tvSummaryContent: TextView
    private lateinit var tvAiAnswer: TextView

    private lateinit var btnAiPickDate: Button
    private lateinit var tabSummary: Button
    private lateinit var tabSearch: Button
    private lateinit var tabConfig: Button
    private lateinit var btnModeOverview: Button
    private lateinit var btnModeCalls: Button
    private lateinit var btnModeAmbient: Button
    private lateinit var btnFetchCloud: Button
    private lateinit var btnRunAiDay: Button
    private lateinit var btnSearchKeyword: Button
    private lateinit var btnSearchAi: Button
    private lateinit var btnSaveAiConfig: Button
    private lateinit var btnTestLlm: Button

    private lateinit var panelSummary: LinearLayout
    private lateinit var panelSearch: LinearLayout
    private lateinit var panelConfig: ScrollView

    private lateinit var etSearchQuery: EditText
    private lateinit var lvSearchHits: ListView

    private lateinit var swAiEnabled: Switch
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

        intent?.getStringExtra(EXTRA_INITIAL_DATE)?.let { dateStr ->
            runCatching {
                SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(dateStr)?.let { d ->
                    selectedDay.time = d
                }
            }
        }

        applyInsets()
        bindViews()
        loadConfigIntoUi()
        bindActions()

        renderDateButton()
        renderBadge()
        switchTab(intent?.getIntExtra(EXTRA_INITIAL_TAB, 0) ?: 0)
        loadLocalCacheForSelectedDay()
        if (prefs.loadConfig().isWebDavConfigured) {
            fetchCloudArtifacts(silentIfMissing = true)
        }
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
        tvSummaryContent = findViewById(R.id.tvSummaryContent)
        tvAiAnswer = findViewById(R.id.tvAiAnswer)
        tvAiAnswer.movementMethod = ScrollingMovementMethod()

        btnAiPickDate = findViewById(R.id.btnAiPickDate)
        tabSummary = findViewById(R.id.tabSummary)
        tabSearch = findViewById(R.id.tabSearch)
        tabConfig = findViewById(R.id.tabConfig)
        btnModeOverview = findViewById(R.id.btnModeOverview)
        btnModeCalls = findViewById(R.id.btnModeCalls)
        btnModeAmbient = findViewById(R.id.btnModeAmbient)
        btnFetchCloud = findViewById(R.id.btnFetchCloud)
        btnRunAiDay = findViewById(R.id.btnRunAiDay)
        btnSearchKeyword = findViewById(R.id.btnSearchKeyword)
        btnSearchAi = findViewById(R.id.btnSearchAi)
        btnSaveAiConfig = findViewById(R.id.btnSaveAiConfig)
        btnTestLlm = findViewById(R.id.btnTestLlm)

        panelSummary = findViewById(R.id.panelSummary)
        panelSearch = findViewById(R.id.panelSearch)
        panelConfig = findViewById(R.id.panelConfig)

        etSearchQuery = findViewById(R.id.etSearchQuery)
        lvSearchHits = findViewById(R.id.lvSearchHits)
        lvSearchHits.adapter = hitsAdapter

        swAiEnabled = findViewById(R.id.swAiEnabled)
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

        tabSummary.setOnClickListener { switchTab(0) }
        tabSearch.setOnClickListener { switchTab(1) }
        tabConfig.setOnClickListener { switchTab(2) }

        btnModeOverview.setOnClickListener { summaryMode = 0; renderSummaryMode() }
        btnModeCalls.setOnClickListener { summaryMode = 1; renderSummaryMode() }
        btnModeAmbient.setOnClickListener { summaryMode = 2; renderSummaryMode() }

        btnFetchCloud.setOnClickListener { fetchCloudArtifacts(silentIfMissing = false) }
        btnRunAiDay.setOnClickListener { runOnPhoneAiPipeline() }

        btnSearchKeyword.setOnClickListener { runKeywordSearch() }
        btnSearchAi.setOnClickListener { runAiQuestionSearch() }

        lvSearchHits.setOnItemClickListener { _, _, position, _ ->
            if (position !in searchHits.indices) return@setOnItemClickListener
            val seg = searchHits[position].segment
            val intent = Intent(this, PlaybackActivity::class.java).apply {
                putExtra(PlaybackActivity.EXTRA_INITIAL_DATE, seg.dateStr)
                putExtra(PlaybackActivity.EXTRA_SEEK_SEC, seg.startSecOfDay)
            }
            startActivity(intent)
        }

        swAiEnabled.setOnCheckedChangeListener { _, _ -> saveAiConfigFromUi() }
        swAiAutoSync.setOnCheckedChangeListener { _, _ -> saveAiConfigFromUi() }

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

    private fun onDateChanged() {
        renderDateButton()
        loadLocalCacheForSelectedDay()
        if (prefs.loadConfig().isWebDavConfigured) {
            fetchCloudArtifacts(silentIfMissing = true)
        }
    }

    private fun switchTab(idx: Int) {
        currentTab = idx
        panelSummary.visibility = if (idx == 0) View.VISIBLE else View.GONE
        panelSearch.visibility = if (idx == 1) View.VISIBLE else View.GONE
        panelConfig.visibility = if (idx == 2) View.VISIBLE else View.GONE

        fun styleTab(btn: Button, active: Boolean) {
            btn.setBackgroundResource(if (active) R.drawable.bg_btn_primary else R.drawable.bg_btn_secondary)
            btn.setTextColor(if (active) Color.WHITE else getColor(R.color.text_primary))
        }
        styleTab(tabSummary, idx == 0)
        styleTab(tabSearch, idx == 1)
        styleTab(tabConfig, idx == 2)
    }

    private fun renderDateButton() {
        btnAiPickDate.text = currentDateStr()
    }

    private fun renderBadge() {
        val enabled = prefs.loadAiEnabledFast()
        tvAiStateBadge.text = if (enabled) "AI 已启用" else "AI 已关闭"
        tvAiStateBadge.setTextColor(
            if (enabled) getColor(R.color.accent_success) else getColor(R.color.text_muted)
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
        if (loadedBundle.segments.isNotEmpty()) {
            setStatus("已加载本地缓存：$dateStr 共 ${loadedBundle.segments.size} 条可检索转写片段")
        }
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

        setStatus("正在从 WebDAV 拉取 $dateStr 纪要与转写索引...")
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
                if (!rOverview.isNullOrBlank()) {
                    File(dir, "summary_$compact.md").writeText(rOverview)
                    hitCount++
                }
                if (!rCalls.isNullOrBlank()) {
                    File(dir, "summary_calls_$compact.md").writeText(rCalls)
                    hitCount++
                }
                if (!rAmbient.isNullOrBlank()) {
                    File(dir, "summary_ambient_$compact.md").writeText(rAmbient)
                    hitCount++
                }
                if (!rTranscript.isNullOrBlank()) {
                    File(dir, "transcript_$compact.json").writeText(rTranscript)
                    hitCount++
                }

                mainHandler.post {
                    btnFetchCloud.isEnabled = true
                    if (hitCount > 0) {
                        loadLocalCacheForSelectedDay()
                        setStatus("云端同步成功：已拉取 $hitCount 个文件（含 ${loadedBundle.segments.size} 条转写）")
                    } else if (!silentIfMissing) {
                        setStatus("云端当日尚无 AI 纪要，可开启 AI 后点击「生成纪要并同步云端」")
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    btnFetchCloud.isEnabled = true
                    val msg = "拉取云端纪要失败: ${e.message ?: e.javaClass.simpleName}"
                    setStatus(msg)
                    if (!silentIfMissing) toast(msg)
                }
            }
        }
    }

    private fun runOnPhoneAiPipeline() {
        val cfg = prefs.loadConfig()
        if (!cfg.aiEnabled) {
            toast("请先在「接口与开关」开启 AI 功能总开关")
            switchTab(2)
            return
        }
        if (!cfg.isWebDavConfigured) {
            toast("请先配置 WebDAV")
            return
        }
        if (!cfg.isLlmConfigured) {
            toast("请先配置独立大模型 API（LLM）")
            switchTab(2)
            return
        }

        val dateStr = currentDateStr()
        val datePath = currentDatePath()
        val compact = currentCompactDate()
        val dir = cacheDirForDay(dateStr)

        btnRunAiDay.isEnabled = false
        btnRunAiDay.text = "处理中..."
        setStatus("正在扫描当日音频与已有转写...")

        workerExecutor.execute {
            try {
                val dav = WebDavClient(cfg.webDavUrl, cfg.username, cfg.password, 20_000, 120_000)
                val remoteDay = WebDavClient.joinPaths(cfg.remoteBaseDir, datePath)
                val remoteEntries = dav.listRecordingsInDir(remoteDay)

                // 先读取已有转写并做增量跳过（绝不重复浪费 ASR 额度）
                val existingByFile = loadedBundle.segments.groupBy { it.fileName }.toMutableMap()
                val missing = remoteEntries.filter { !existingByFile.containsKey(it.fileName) }

                if (missing.isNotEmpty()) {
                    if (!cfg.isAsrConfigured) {
                        throw IllegalStateException("尚有 ${missing.size} 个未转写切片，请先配置独立转文字 API (ASR)")
                    }
                    val asr = AsrApiClient(cfg.asrApiBase, cfg.asrApiKey, cfg.asrModel, cfg.asrCallModel)
                    val tmpDir = File(cacheDir, "ai_tmp").apply { mkdirs() }
                    missing.forEachIndexed { idx, entry ->
                        val startSec = TimelinePlanner.parseStartSecOfDay(entry.fileName) ?: 0.0
                        val isCall = entry.fileName.startsWith("call_")
                        val estDur = TimelinePlanner.estimateDurationSec(entry.sizeBytes, cfg.profile.bitRateBps)
                        val tmpAudio = File(tmpDir, entry.fileName)
                        mainHandler.post {
                            setStatus("正在转写 (${idx + 1}/${missing.size}): ${entry.fileName}")
                        }
                        try {
                            dav.downloadFile(entry.remoteRelativePath, tmpAudio)
                            val newSegs = asr.transcribeFile(tmpAudio, dateStr, startSec, isCall, estDur)
                            existingByFile[entry.fileName] = newSegs
                        } finally {
                            tmpAudio.delete()
                        }
                    }
                }

                val mergedSegs = existingByFile.values.flatten().sortedBy { it.startSecOfDay }
                val newBundle = DayTranscriptBundle(
                    dateStr = dateStr,
                    asrModel = cfg.asrModel,
                    asrCallModel = cfg.asrCallModel,
                    llmModel = cfg.llmModel,
                    segments = mergedSegs
                )
                val jsonStr = newBundle.toJsonString()
                File(dir, "transcript_$compact.json").writeText(jsonStr)

                val llm = LlmApiClient(cfg.llmApiBase, cfg.llmApiKey, cfg.llmModel)
                val callSegs = mergedSegs.filter { it.isCall }
                val ambientSegs = mergedSegs.filter { !it.isCall }

                mainHandler.post { setStatus("正在生成独立【电话通话纪要】(${callSegs.size} 条)...") }
                val newCallsMd = AiSummaryBuilder.buildCallsSummary(llm, dateStr, callSegs)
                File(dir, "summary_calls_$compact.md").writeText(newCallsMd)

                val newAmbientMd = AiSummaryBuilder.buildAmbientSummary(llm, dateStr, ambientSegs) { progress ->
                    mainHandler.post { setStatus(progress) }
                }
                File(dir, "summary_ambient_$compact.md").writeText(newAmbientMd)

                val newOverviewMd = AiSummaryBuilder.buildOverview(
                    dateStr, callSegs.size, ambientSegs.size, newCallsMd, newAmbientMd, compact
                )
                File(dir, "summary_$compact.md").writeText(newOverviewMd)

                if (cfg.aiAutoSyncSummary) {
                    mainHandler.post { setStatus("正在校验并同步纪要至云端 WebDAV...") }
                    dav.ensureDirectoryRecursive(remoteDay)
                    dav.uploadText(jsonStr, WebDavClient.joinPaths(remoteDay, "transcript_$compact.json"), "application/json; charset=utf-8")
                    dav.uploadText(newCallsMd, WebDavClient.joinPaths(remoteDay, "summary_calls_$compact.md"), "text/markdown; charset=utf-8")
                    dav.uploadText(newAmbientMd, WebDavClient.joinPaths(remoteDay, "summary_ambient_$compact.md"), "text/markdown; charset=utf-8")
                    dav.uploadText(newOverviewMd, WebDavClient.joinPaths(remoteDay, "summary_$compact.md"), "text/markdown; charset=utf-8")
                }

                mainHandler.post {
                    btnRunAiDay.isEnabled = true
                    btnRunAiDay.text = "生成纪要并同步云端"
                    loadLocalCacheForSelectedDay()
                    val syncNote = if (cfg.aiAutoSyncSummary) "并已上传云端" else "（仅保存本地）"
                    val msg = "完成：通话 ${callSegs.size} 条 / 环境 ${ambientSegs.size} 条$syncNote"
                    setStatus(msg)
                    AppLogger.log("AI", msg)
                    toast(msg)
                }
            } catch (e: Exception) {
                mainHandler.post {
                    btnRunAiDay.isEnabled = true
                    btnRunAiDay.text = "生成纪要并同步云端"
                    val msg = "AI 处理失败: ${e.message ?: e.javaClass.simpleName}"
                    setStatus(msg)
                    AppLogger.log("AI", msg)
                    AlertDialog.Builder(this)
                        .setTitle("AI 处理失败")
                        .setMessage(msg)
                        .setPositiveButton("知道了", null)
                        .show()
                }
            }
        }
    }

    private fun runKeywordSearch() {
        val q = etSearchQuery.text.toString().trim()
        if (q.isEmpty()) {
            toast("请输入关键词")
            return
        }
        if (loadedBundle.segments.isEmpty()) {
            toast("请先点击「拉取云端纪要」或生成当日转写")
            return
        }
        val hits = AiSearchEngine.keywordSearch(loadedBundle.segments, q)
        searchHits = hits
        hitsAdapter.notifyDataSetChanged()
        tvAiAnswer.text = "手工关键词检索「$q」命中 ${hits.size} 条（点击列表项直接跳播原声）。"
    }

    private fun runAiQuestionSearch() {
        val q = etSearchQuery.text.toString().trim()
        if (q.isEmpty()) {
            toast("请输入要问 AI 的问题")
            return
        }
        val cfg = prefs.loadConfig()
        if (!cfg.aiEnabled) {
            toast("请先在「接口与开关」启用 AI 总开关")
            switchTab(2)
            return
        }
        if (!cfg.isLlmConfigured) {
            toast("请先配置独立大模型 API")
            switchTab(2)
            return
        }
        if (loadedBundle.segments.isEmpty()) {
            toast("请先拉取云端转写记录或先生成当日纪要")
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
                    btnSearchAi.text = "AI 语义问答"
                    tvAiAnswer.text = res.answer
                    searchHits = res.citations
                    hitsAdapter.notifyDataSetChanged()
                }
            } catch (e: Exception) {
                mainHandler.post {
                    btnSearchAi.isEnabled = true
                    btnSearchAi.text = "AI 语义问答"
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
                    maxLines = 3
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
            meta.text = "[$time][$tag$spk] ${hit.fileName}  (点此跳播 ▶)"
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
