package com.autorecdav.ui

import android.app.Activity
import android.app.DatePickerDialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.autorecdav.R
import com.autorecdav.playback.RecordingSource
import com.autorecdav.playback.TimelinePlanner
import com.autorecdav.playback.TimelineSegment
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
 * 监控级 24 小时回放页面：
 * - 基于 Google 开源 Media3 ExoPlayer + OkHttpDataSource 直接流式读取 WebDAV 私有音频
 * - 跨切片 Playlist 无缝拼接连播，合并本地 queue 未传片段
 * - 拖动时间轴任意时刻精确定位（空档自动吸附到下一段）
 */
@UnstableApi
class PlaybackActivity : Activity() {

    private lateinit var prefs: SecurePrefs
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var player: ExoPlayer? = null
    private var segments: List<TimelineSegment> = emptyList()
    private var activeIndex: Int = -1
    private val selectedDay: Calendar = Calendar.getInstance()
    private val speedOptions = floatArrayOf(1.0f, 1.25f, 1.5f, 2.0f)
    private var speedIndex = 0
    private var isScrubbing = false
    private var pendingSeekSecOfDay: Double? = null

    private lateinit var btnBack: Button
    private lateinit var btnRefresh: Button
    private lateinit var btnPrevDay: Button
    private lateinit var btnPickDate: Button
    private lateinit var btnNextDay: Button
    private lateinit var btnZoom24h: Button
    private lateinit var btnZoom6h: Button
    private lateinit var btnZoom1h: Button
    private lateinit var btnZoom15m: Button
    private lateinit var btnPrevSeg: Button
    private lateinit var btnRewind: Button
    private lateinit var btnPlayPause: Button
    private lateinit var btnForward: Button
    private lateinit var btnNextSeg: Button
    private lateinit var btnSpeed: Button

    private lateinit var tvCursorTime: TextView
    private lateinit var tvDaySummary: TextView
    private lateinit var tvNowPlaying: TextView
    private lateinit var tvListHeader: TextView
    private lateinit var timelineView: DayTimelineView
    private lateinit var lvSegments: ListView

    private val listAdapter = SegmentListAdapter()

    private val progressTicker = object : Runnable {
        override fun run() {
            val p = player
            if (p != null && segments.isNotEmpty() && !isScrubbing) {
                val idx = p.currentMediaItemIndex
                if (idx in segments.indices) {
                    if (idx != activeIndex) {
                        activeIndex = idx
                        timelineView.setActiveIndex(idx)
                        listAdapter.notifyDataSetChanged()
                    }
                    // 当 ExoPlayer 解析出真实精确时长后，动态修正时间轴色块长度
                    val realDurMs = p.duration
                    if (realDurMs > 0L && !segments[idx].exactDuration) {
                        segments = TimelinePlanner.updateSegmentDuration(segments, idx, realDurMs / 1000.0)
                        timelineView.setSegments(segments, activeIndex)
                        renderSummary()
                    }
                    val curSec = segments[idx].startSecOfDay + (p.currentPosition.coerceAtLeast(0L) / 1000.0)
                    timelineView.setCurrentTimeSec(curSec)
                    tvCursorTime.text = TimelinePlanner.formatSecOfDay(curSec)
                    val seg = segments[idx]
                    val srcTag = when {
                        seg.isCallRecording && seg.source == RecordingSource.REMOTE -> "云端通话"
                        seg.isCallRecording -> "本地通话"
                        seg.source == RecordingSource.REMOTE -> "云端"
                        else -> "本地"
                    }
                    val stateTag = when (p.playbackState) {
                        Player.STATE_BUFFERING -> "缓冲中"
                        Player.STATE_READY -> if (p.isPlaying) "播放中" else "已暂停"
                        Player.STATE_ENDED -> "当日已播完"
                        else -> "就绪"
                    }
                    tvNowPlaying.text = "[$srcTag · $stateTag] ${seg.fileName}  (${idx + 1}/${segments.size})"
                }
            }
            mainHandler.postDelayed(this, 250L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = SecurePrefs(this)
        setContentView(R.layout.activity_playback)
        PrivacyScreenHelper.apply(this, prefs.loadPrivacyScreenEnabledFast())

        applyInsets()
        bindViews()
        setupPlayer()
        bindActions()

        intent?.getStringExtra(EXTRA_INITIAL_DATE)?.let { dateStr ->
            runCatching {
                SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(dateStr)?.let { d ->
                    selectedDay.time = d
                }
            }
        }
        if (intent?.hasExtra(EXTRA_SEEK_SEC) == true) {
            pendingSeekSecOfDay = intent.getDoubleExtra(EXTRA_SEEK_SEC, -1.0).takeIf { it >= 0.0 }
        }

        renderDateButton()
        loadDayRecordings()
    }

    override fun onResume() {
        super.onResume()
        PrivacyScreenHelper.apply(this, prefs.loadPrivacyScreenEnabledFast())
        PrivacyScreenHelper.clearBlur(this)
        mainHandler.post(progressTicker)
    }

    override fun onPause() {
        super.onPause()
        PrivacyScreenHelper.applyBlurOnPause(this, prefs.loadPrivacyScreenEnabledFast())
        mainHandler.removeCallbacks(progressTicker)
        player?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(progressTicker)
        player?.release()
        player = null
        ioExecutor.shutdownNow()
    }

    private fun applyInsets() {
        val root = findViewById<LinearLayout>(R.id.playbackRoot)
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
        btnBack = findViewById(R.id.btnBack)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnPrevDay = findViewById(R.id.btnPrevDay)
        btnPickDate = findViewById(R.id.btnPickDate)
        btnNextDay = findViewById(R.id.btnNextDay)
        btnZoom24h = findViewById(R.id.btnZoom24h)
        btnZoom6h = findViewById(R.id.btnZoom6h)
        btnZoom1h = findViewById(R.id.btnZoom1h)
        btnZoom15m = findViewById(R.id.btnZoom15m)
        btnPrevSeg = findViewById(R.id.btnPrevSeg)
        btnRewind = findViewById(R.id.btnRewind)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnForward = findViewById(R.id.btnForward)
        btnNextSeg = findViewById(R.id.btnNextSeg)
        btnSpeed = findViewById(R.id.btnSpeed)

        tvCursorTime = findViewById(R.id.tvCursorTime)
        tvDaySummary = findViewById(R.id.tvDaySummary)
        tvNowPlaying = findViewById(R.id.tvNowPlaying)
        tvListHeader = findViewById(R.id.tvListHeader)
        timelineView = findViewById(R.id.timelineView)
        lvSegments = findViewById(R.id.lvSegments)
        lvSegments.adapter = listAdapter
    }

    private fun setupPlayer() {
        val cfg = prefs.loadConfig()
        val okHttp = if (cfg.isWebDavConfigured) {
            runCatching {
                WebDavClient(cfg.webDavUrl, cfg.username, cfg.password).buildPlaybackOkHttpClient()
            }.getOrNull()
        } else {
            null
        }

        val mediaSourceFactory = if (okHttp != null) {
            val httpFactory = OkHttpDataSource.Factory(okHttp)
            val dataSourceFactory = DefaultDataSource.Factory(this, httpFactory)
            DefaultMediaSourceFactory(dataSourceFactory)
        } else {
            DefaultMediaSourceFactory(this)
        }

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
            .apply {
                addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        btnPlayPause.text = if (isPlaying) "⏸ 暂停" else "▶ 播放"
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val msg = "播放出错: ${error.localizedMessage ?: error.errorCodeName}"
                        AppLogger.log("PLAY", msg)
                        toast(msg)
                    }

                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        activeIndex = currentMediaItemIndex
                        timelineView.setActiveIndex(activeIndex)
                        listAdapter.notifyDataSetChanged()
                        if (activeIndex in segments.indices) {
                            lvSegments.smoothScrollToPosition(activeIndex)
                        }
                    }
                })
            }
    }

    private fun bindActions() {
        btnBack.setOnClickListener { finish() }
        findViewById<Button>(R.id.btnOpenAiFromPlayback).setOnClickListener {
            val i = Intent(this, AiAssistantActivity::class.java).apply {
                putExtra(AiAssistantActivity.EXTRA_INITIAL_DATE, SimpleDateFormat("yyyy-MM-dd", Locale.US).format(selectedDay.time))
                putExtra(AiAssistantActivity.EXTRA_INITIAL_TAB, 2)
            }
            startActivity(i)
        }
        btnRefresh.setOnClickListener { loadDayRecordings() }

        btnPrevDay.setOnClickListener {
            selectedDay.add(Calendar.DAY_OF_MONTH, -1)
            renderDateButton()
            loadDayRecordings()
        }
        btnNextDay.setOnClickListener {
            selectedDay.add(Calendar.DAY_OF_MONTH, 1)
            renderDateButton()
            loadDayRecordings()
        }
        btnPickDate.setOnClickListener {
            DatePickerDialog(
                this,
                { _, y, m, d ->
                    selectedDay.set(y, m, d)
                    renderDateButton()
                    loadDayRecordings()
                },
                selectedDay.get(Calendar.YEAR),
                selectedDay.get(Calendar.MONTH),
                selectedDay.get(Calendar.DAY_OF_MONTH)
            ).show()
        }

        btnZoom24h.setOnClickListener { timelineView.setVisibleWindowSeconds(DayTimelineView.WINDOW_24H) }
        btnZoom6h.setOnClickListener { timelineView.setVisibleWindowSeconds(DayTimelineView.WINDOW_6H) }
        btnZoom1h.setOnClickListener { timelineView.setVisibleWindowSeconds(DayTimelineView.WINDOW_1H) }
        btnZoom15m.setOnClickListener { timelineView.setVisibleWindowSeconds(DayTimelineView.WINDOW_15M) }

        timelineView.listener = object : DayTimelineView.OnTimelineListener {
            override fun onScrubStart() {
                isScrubbing = true
            }

            override fun onScrubbing(secOfDay: Double) {
                tvCursorTime.text = TimelinePlanner.formatSecOfDay(secOfDay)
            }

            override fun onSeekCommitted(secOfDay: Double) {
                isScrubbing = false
                seekToSecOfDay(secOfDay, autoPlay = true)
            }
        }

        btnPlayPause.setOnClickListener {
            val p = player ?: return@setOnClickListener
            if (segments.isEmpty()) {
                toast("当天暂无录音切片")
                return@setOnClickListener
            }
            if (p.isPlaying) {
                p.pause()
            } else {
                if (p.playbackState == Player.STATE_ENDED) {
                    p.seekTo(0, 0L)
                }
                p.play()
            }
        }

        btnPrevSeg.setOnClickListener {
            val p = player ?: return@setOnClickListener
            if (segments.isEmpty()) return@setOnClickListener
            val target = (p.currentMediaItemIndex - 1).coerceAtLeast(0)
            p.seekTo(target, 0L)
            p.play()
        }

        btnNextSeg.setOnClickListener {
            val p = player ?: return@setOnClickListener
            if (segments.isEmpty()) return@setOnClickListener
            val target = (p.currentMediaItemIndex + 1).coerceAtMost(segments.lastIndex)
            p.seekTo(target, 0L)
            p.play()
        }

        btnRewind.setOnClickListener { seekRelativeSeconds(-15.0) }
        btnForward.setOnClickListener { seekRelativeSeconds(15.0) }

        btnSpeed.setOnClickListener {
            speedIndex = (speedIndex + 1) % speedOptions.size
            val spd = speedOptions[speedIndex]
            player?.playbackParameters = PlaybackParameters(spd)
            btnSpeed.text = "${spd}x"
        }

        lvSegments.setOnItemClickListener { _, _, position, _ ->
            val p = player ?: return@setOnItemClickListener
            if (position !in segments.indices) return@setOnItemClickListener
            activeIndex = position
            p.seekTo(position, 0L)
            p.play()
            timelineView.setActiveIndex(position)
            timelineView.setCurrentTimeSec(segments[position].startSecOfDay, force = true)
            listAdapter.notifyDataSetChanged()
        }
    }

    private fun seekRelativeSeconds(deltaSec: Double) {
        if (segments.isEmpty()) return
        val curSec = timelineView.getCurrentTimeSec()
        seekToSecOfDay(curSec + deltaSec, autoPlay = true)
    }

    private fun seekToSecOfDay(secOfDay: Double, autoPlay: Boolean) {
        val p = player ?: return
        val target = TimelinePlanner.resolveSeekTarget(segments, secOfDay) ?: return
        activeIndex = target.segmentIndex
        p.seekTo(target.segmentIndex, target.offsetMs)
        timelineView.setActiveIndex(target.segmentIndex)
        timelineView.setCurrentTimeSec(target.targetSecOfDay, force = true)
        tvCursorTime.text = TimelinePlanner.formatSecOfDay(target.targetSecOfDay)
        listAdapter.notifyDataSetChanged()
        if (target.jumpedGap) {
            toast("已自动跳过无录音空档 → ${TimelinePlanner.formatSecOfDay(target.targetSecOfDay)}")
        }
        if (autoPlay) p.play()
    }

    private fun renderDateButton() {
        btnPickDate.text = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(selectedDay.time)
    }

    private fun currentDatePath(): String {
        return SimpleDateFormat("yyyy/MM/dd", Locale.US).format(selectedDay.time)
    }

    private fun loadDayRecordings() {
        val cfg = prefs.loadConfig()
        val datePath = currentDatePath()
        tvDaySummary.text = "加载中..."
        btnRefresh.isEnabled = false

        ioExecutor.execute {
            val localEntries = loadLocalQueueEntries(datePath, cfg.profile.bitRateBps)
            var remoteError = ""
            val remoteEntries = if (cfg.isWebDavConfigured) {
                try {
                    val client = WebDavClient(cfg.webDavUrl, cfg.username, cfg.password, 15_000, 30_000)
                    val dir = WebDavClient.joinPaths(cfg.remoteBaseDir, datePath)
                    client.listRecordingsInDir(dir)
                } catch (e: Exception) {
                    remoteError = e.message ?: e.javaClass.simpleName
                    AppLogger.log("PLAY", "读取远端失败: $remoteError")
                    emptyList()
                }
            } else {
                emptyList()
            }

            val merged = TimelinePlanner.buildDaySegments(
                remoteEntries = remoteEntries,
                localEntries = localEntries,
                datePath = datePath,
                defaultBitRateBps = cfg.profile.bitRateBps
            )

            mainHandler.post {
                btnRefresh.isEnabled = true
                segments = merged
                listAdapter.notifyDataSetChanged()

                val p = player
                if (p != null) {
                    p.stop()
                    p.clearMediaItems()
                    if (merged.isNotEmpty()) {
                        val items = merged.map { MediaItem.fromUri(Uri.parse(it.uri)) }
                        p.setMediaItems(items)
                        p.prepare()
                        val targetJump = pendingSeekSecOfDay
                        pendingSeekSecOfDay = null
                        if (targetJump != null) {
                            seekToSecOfDay(targetJump, autoPlay = true)
                            timelineView.setVisibleWindowSeconds(DayTimelineView.WINDOW_1H)
                        } else {
                            activeIndex = 0
                            timelineView.setSegments(merged, 0)
                            timelineView.setCurrentTimeSec(merged.first().startSecOfDay, force = true)
                            tvCursorTime.text = TimelinePlanner.formatSecOfDay(merged.first().startSecOfDay)
                            lvSegments.setSelection(0)
                        }
                    } else {
                        activeIndex = -1
                        timelineView.setSegments(emptyList(), -1)
                        tvCursorTime.text = "00:00:00"
                        tvNowPlaying.text = if (remoteError.isNotEmpty()) {
                            "远端读取失败: $remoteError"
                        } else {
                            "当天暂无云端或本地录音切片"
                        }
                    }
                }
                renderSummary(remoteError)
            }
        }
    }

    private fun loadLocalQueueEntries(datePath: String, bitRateBps: Int): List<TimelineSegment> {
        val qDir = File(filesDir, "queue")
        if (!qDir.exists()) return emptyList()
        return (qDir.listFiles { f -> f.isFile && FormatUtils.isManagedAudioFileName(f.name) } ?: emptyArray())
            .mapNotNull { f ->
                if (!TimelinePlanner.matchesDate(f.name, datePath)) return@mapNotNull null
                val startSec = TimelinePlanner.parseStartSecOfDay(f.name) ?: return@mapNotNull null
                TimelineSegment(
                    fileName = f.name,
                    uri = Uri.fromFile(f).toString(),
                    source = RecordingSource.LOCAL_QUEUE,
                    sizeBytes = f.length(),
                    startSecOfDay = startSec,
                    durationSec = TimelinePlanner.estimateDurationSec(f.length(), bitRateBps),
                    exactDuration = false
                )
            }
    }

    private fun renderSummary(remoteError: String = "") {
        val remoteCount = segments.count { it.source == RecordingSource.REMOTE }
        val localCount = segments.count { it.source == RecordingSource.LOCAL_QUEUE }
        val coveredSec = TimelinePlanner.totalCoveredSeconds(segments).toLong()
        val totalBytes = segments.sumOf { it.sizeBytes }
        tvDaySummary.text = if (segments.isEmpty()) {
            if (remoteError.isNotEmpty()) "远端异常" else "0 片"
        } else {
            "云端 $remoteCount / 本地 $localCount\n总时长 ${FormatUtils.formatDuration(coveredSec)} · ${FormatUtils.formatBytes(totalBytes)}"
        }
        tvListHeader.text = "当日片段列表（共 ${segments.size} 片，自动无缝拼接连播）"
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private inner class SegmentListAdapter : BaseAdapter() {
        override fun getCount(): Int = segments.size
        override fun getItem(position: Int): TimelineSegment = segments[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = (convertView as? LinearLayout) ?: LinearLayout(this@PlaybackActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(8, 18, 8, 18)
                val title = TextView(this@PlaybackActivity).apply {
                    id = android.R.id.text1
                    textSize = 13f
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val meta = TextView(this@PlaybackActivity).apply {
                    id = android.R.id.text2
                    textSize = 11f
                }
                addView(title)
                addView(meta)
            }

            val seg = segments[position]
            val title = row.findViewById<TextView>(android.R.id.text1)
            val meta = row.findViewById<TextView>(android.R.id.text2)
            val isCurrent = position == activeIndex
            val timeRange = "${TimelinePlanner.formatSecOfDay(seg.startSecOfDay)} - ${TimelinePlanner.formatSecOfDay(seg.endSecOfDay)}"
            val badge = when {
                seg.isCallRecording && seg.source == RecordingSource.REMOTE -> "通话·云端"
                seg.isCallRecording -> "通话·本地"
                seg.source == RecordingSource.REMOTE -> "云端"
                else -> "本地"
            }

            title.text = (if (isCurrent) "▶ " else "") + timeRange
            title.typeface = if (isCurrent) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            title.setTextColor(
                if (isCurrent) getColor(R.color.accent_primary) else getColor(R.color.text_primary)
            )
            meta.text = "$badge · ${FormatUtils.formatBytes(seg.sizeBytes)}"
            meta.setTextColor(
                when {
                    seg.isCallRecording -> android.graphics.Color.parseColor("#A855F7")
                    seg.source == RecordingSource.REMOTE -> getColor(R.color.accent_success)
                    else -> getColor(R.color.accent_warning)
                }
            )
            return row
        }
    }

    companion object {
        const val EXTRA_INITIAL_DATE = "extra_initial_date"
        const val EXTRA_SEEK_SEC = "extra_seek_sec"
    }
}
