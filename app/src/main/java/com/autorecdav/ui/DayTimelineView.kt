package com.autorecdav.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import com.autorecdav.playback.RecordingSource
import com.autorecdav.playback.TimelinePlanner
import com.autorecdav.playback.TimelineSegment
import kotlin.math.ceil
import kotlin.math.floor

/**
 * 监控 NVR 风格的 24 小时可缩放、可惯性拖拽音频回放时间轴：
 * - 固定居中红色游标指针 + 左右拖动时间尺
 * - 双指捏合平滑缩放（10 分钟 ~ 24 小时窗口）
 * - 云端切片（翠绿）与本地待传切片（琥珀）双色块可视化，无录音时段灰底空档
 */
class DayTimelineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface OnTimelineListener {
        fun onScrubStart()
        fun onScrubbing(secOfDay: Double)
        fun onSeekCommitted(secOfDay: Double)
    }

    var listener: OnTimelineListener? = null

    private var segments: List<TimelineSegment> = emptyList()
    private var activeIndex: Int = -1
    private var currentSecOfDay: Double = 0.0
    private var visibleWindowSec: Double = 3600.0 * 6.0 // 默认 6 小时视野，兼顾宏观与精度
    private var isUserDragging = false
    private var isScaling = false

    private val density = resources.displayMetrics.density
    private val labelTextPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, resources.displayMetrics)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackBgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val segRemotePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#10B981") }
    private val segLocalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F59E0B") }
    private val segCallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#A855F7") }
    private val segActiveBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2563EB")
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1f * density }
    private val majorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.5f * density }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = labelTextPx
        textAlign = Paint.Align.CENTER
    }
    private val playheadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EF4444")
        strokeWidth = 2.2f * density
    }
    private val trianglePath = Path()
    private val rectF = RectF()
    private val scroller = OverScroller(context)

    private val pixelsPerSec: Float
        get() = (width.coerceAtLeast(1) / visibleWindowSec).toFloat()

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            if (!scroller.isFinished) scroller.forceFinished(true)
            return true
        }

        override fun onScroll(
            e1: MotionEvent?,
            e2: MotionEvent,
            distanceX: Float,
            distanceY: Float
        ): Boolean {
            if (isScaling) return false
            if (!isUserDragging) {
                isUserDragging = true
                listener?.onScrubStart()
            }
            val deltaSec = distanceX / pixelsPerSec
            currentSecOfDay = (currentSecOfDay + deltaSec).coerceIn(0.0, TimelineSegment.SECONDS_IN_DAY)
            listener?.onScrubbing(currentSecOfDay)
            invalidate()
            return true
        }

        override fun onFling(
            e1: MotionEvent?,
            e2: MotionEvent,
            velocityX: Float,
            velocityY: Float
        ): Boolean {
            if (isScaling) return false
            val pps = pixelsPerSec.coerceAtLeast(0.0001f)
            val maxX = (TimelineSegment.SECONDS_IN_DAY * pps).toInt()
            val curX = (currentSecOfDay * pps).toInt()
            scroller.fling(curX, 0, (-velocityX).toInt(), 0, 0, maxX, 0, 0)
            postInvalidateOnAnimation()
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val centerX = width / 2f
            val tappedSec = (currentSecOfDay + (e.x - centerX) / pixelsPerSec)
                .coerceIn(0.0, TimelineSegment.SECONDS_IN_DAY)
            currentSecOfDay = tappedSec
            listener?.onSeekCommitted(currentSecOfDay)
            invalidate()
            return true
        }
    })

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            isScaling = true
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val factor = detector.scaleFactor
            if (factor > 0f) {
                visibleWindowSec = (visibleWindowSec / factor).coerceIn(MIN_WINDOW_SEC, MAX_WINDOW_SEC)
                invalidate()
            }
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            isScaling = false
        }
    })

    init {
        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        if (isDark) {
            bgPaint.color = Color.parseColor("#0F172A")
            trackBgPaint.color = Color.parseColor("#1E293B")
            tickPaint.color = Color.parseColor("#475569")
            majorTickPaint.color = Color.parseColor("#94A3B8")
            labelPaint.color = Color.parseColor("#CBD5E1")
        } else {
            bgPaint.color = Color.parseColor("#F8FAFC")
            trackBgPaint.color = Color.parseColor("#E2E8F0")
            tickPaint.color = Color.parseColor("#CBD5E1")
            majorTickPaint.color = Color.parseColor("#64748B")
            labelPaint.color = Color.parseColor("#334155")
        }
    }

    fun setSegments(list: List<TimelineSegment>, activeIdx: Int = -1) {
        segments = list
        activeIndex = activeIdx
        invalidate()
    }

    fun setActiveIndex(activeIdx: Int) {
        if (activeIndex != activeIdx) {
            activeIndex = activeIdx
            invalidate()
        }
    }

    fun setCurrentTimeSec(secOfDay: Double, force: Boolean = false) {
        if (isUserDragging && !force) return
        if (!scroller.isFinished && !force) return
        currentSecOfDay = secOfDay.coerceIn(0.0, TimelineSegment.SECONDS_IN_DAY)
        invalidate()
    }

    fun setVisibleWindowSeconds(windowSec: Double) {
        visibleWindowSec = windowSec.coerceIn(MIN_WINDOW_SEC, MAX_WINDOW_SEC)
        invalidate()
    }

    fun getCurrentTimeSec(): Double = currentSecOfDay

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            val pps = pixelsPerSec.coerceAtLeast(0.0001f)
            currentSecOfDay = (scroller.currX / pps).toDouble().coerceIn(0.0, TimelineSegment.SECONDS_IN_DAY)
            listener?.onScrubbing(currentSecOfDay)
            postInvalidateOnAnimation()
            if (scroller.isFinished && isUserDragging) {
                isUserDragging = false
                listener?.onSeekCommitted(currentSecOfDay)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        scaleDetector.onTouchEvent(event)
        val handled = gestureDetector.onTouchEvent(event)

        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            parent?.requestDisallowInterceptTouchEvent(false)
            if (isUserDragging && scroller.isFinished) {
                isUserDragging = false
                listener?.onSeekCommitted(currentSecOfDay)
            }
        }
        return handled || true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val pps = pixelsPerSec
        val centerX = w / 2f

        // 1) 背景
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val rulerBottom = h - 22f * density
        val trackTop = 26f * density
        val trackBottom = rulerBottom - 16f * density

        // 2) 空档底槽（00:00 ~ 24:00）
        val dayStartX = (centerX + (0.0 - currentSecOfDay) * pps).toFloat().coerceAtLeast(0f)
        val dayEndX = (centerX + (TimelineSegment.SECONDS_IN_DAY - currentSecOfDay) * pps).toFloat().coerceAtMost(w)
        if (dayEndX > dayStartX) {
            rectF.set(dayStartX, trackTop, dayEndX, trackBottom)
            canvas.drawRoundRect(rectF, 4f * density, 4f * density, trackBgPaint)
        }

        // 3) 录制色块（云端绿 / 本地橙）
        for (i in segments.indices) {
            val seg = segments[i]
            val sx = (centerX + (seg.startSecOfDay - currentSecOfDay) * pps).toFloat()
            val ex = (centerX + (seg.endSecOfDay - currentSecOfDay) * pps).toFloat()
            if (ex < 0f || sx > w) continue
            val drawLeft = sx.coerceAtLeast(0f)
            val drawRight = ex.coerceAtMost(w).coerceAtLeast(drawLeft + 1.8f * density)

            val paint = when {
                seg.isCallRecording -> segCallPaint
                seg.source == RecordingSource.REMOTE -> segRemotePaint
                else -> segLocalPaint
            }
            rectF.set(drawLeft, trackTop, drawRight, trackBottom)
            canvas.drawRect(rectF, paint)
            if (i == activeIndex) {
                canvas.drawRect(rectF, segActiveBorderPaint)
            }
        }

        // 4) 动态自适应刻度
        val (majorStep, minorStep) = when {
            visibleWindowSec >= 3600 * 14 -> (3600 * 4) to 3600
            visibleWindowSec >= 3600 * 4 -> 3600 to 900
            visibleWindowSec >= 3600 * 1.2 -> 600 to 120
            visibleWindowSec >= 1200 -> 300 to 60
            else -> 120 to 30
        }

        val leftSec = (currentSecOfDay - centerX / pps).coerceAtLeast(0.0)
        val rightSec = (currentSecOfDay + centerX / pps).coerceAtMost(TimelineSegment.SECONDS_IN_DAY)
        val firstTick = (floor(leftSec / minorStep) * minorStep).toInt()
        val lastTick = (ceil(rightSec / minorStep) * minorStep).toInt().coerceAtMost(TimelineSegment.SECONDS_IN_DAY.toInt())

        var sec = firstTick
        while (sec <= lastTick) {
            val x = (centerX + (sec - currentSecOfDay) * pps).toFloat()
            val isMajor = sec % majorStep == 0
            if (isMajor) {
                canvas.drawLine(x, trackBottom + 2f * density, x, rulerBottom, majorTickPaint)
                val label = TimelinePlanner.formatSecOfDay(sec.toDouble(), includeSeconds = false)
                canvas.drawText(label, x, h - 6f * density, labelPaint)
            } else {
                canvas.drawLine(x, trackBottom + 6f * density, x, rulerBottom - 3f * density, tickPaint)
            }
            sec += minorStep
        }

        // 5) 居中红色固定游标指针 + 顶部三角
        canvas.drawLine(centerX, 0f, centerX, rulerBottom, playheadPaint)
        trianglePath.reset()
        val tri = 6f * density
        trianglePath.moveTo(centerX - tri, 0f)
        trianglePath.lineTo(centerX + tri, 0f)
        trianglePath.lineTo(centerX, tri * 1.4f)
        trianglePath.close()
        canvas.drawPath(trianglePath, playheadPaint)
    }

    companion object {
        const val WINDOW_24H = 86_400.0
        const val WINDOW_6H = 21_600.0
        const val WINDOW_1H = 3_600.0
        const val WINDOW_15M = 900.0

        private const val MIN_WINDOW_SEC = 300.0
        private const val MAX_WINDOW_SEC = 86_400.0
    }
}
