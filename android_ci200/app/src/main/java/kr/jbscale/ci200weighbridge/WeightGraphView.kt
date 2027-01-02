package kr.jbscale.ci200weighbridge

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * 실시간 중량 그래프 (v1.0.7 → v1.0.8 기록 주기 추가) — 가벼운 커스텀 View, 외부 차트 라이브러리 없음.
 *
 *  - 어두운 배경(#0F1419)에 가로·세로 눈금선과 Y축 중량 라벨(WeightFormat 소수 규칙)
 *  - SP1(1차 접점, 주황 점선) · SP2(2차 접점, 청록 점선) 기준선 + 라벨
 *  - 초록 발광 꺾은선 + 아래 채움 + 최신 점 강조
 *  - 기록 주기(실시간 / 1분 / 10분)마다 독립된 표본 버퍼(GraphSampleStore)
 *  - 보기 구간: 실시간 30초/60초/5분, 1분 30분/1시간/6시간, 10분 6시간/24시간/7일
 *  - 일시정지(화면 정지), 초기화(현재 모드만)
 *  - 주기마다 끊김 임계(gapMs)가 달라 정상 1분·10분 간격은 항상 매끄럽게 이어진다.
 */
class WeightGraphView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val store = GraphSampleStore()

    private var format = WeightFormatConfig()
    private var sp1: Double? = null
    private var sp2: Double? = null
    private var intervalMode: GraphInterval = GraphInterval.REALTIME
    private var windowMs: Long = GraphInterval.REALTIME.defaultWindowMs
    private var paused: Boolean = false
    private var pausedAtMs: Long = 0L

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity

    private val cornerPx = 10f * density
    private val labelWidthPx = 46f * density
    private val rightPadPx = 6f * density
    private val topPadPx = 8f * density
    private val bottomPadPx = 17f * density
    private val labelGapPx = 4f * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_BG
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = COLOR_GRID
    }
    private val timeGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = COLOR_TIME_GRID
    }
    private val axisTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_AXIS_TEXT
        textSize = 9.5f * scaledDensity
    }
    private val spPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
    }
    private val spLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10f * scaledDensity
        isFakeBoldText = true
        textAlign = Paint.Align.RIGHT
    }
    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_LABEL_BG
    }
    private val tracePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        color = COLOR_TRACE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5.5f * density
        color = COLOR_TRACE_GLOW
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_TRACE_GLOW
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_TRACE
    }
    private val dotCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_WHITE
    }
    private val noDataPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_NO_DATA
        textSize = 12f * scaledDensity
        textAlign = Paint.Align.CENTER
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_PAUSED
        textSize = 10.5f * scaledDensity
        isFakeBoldText = true
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_LABEL_BG
    }

    private var gradient: LinearGradient? = null
    private var gradientTop = Float.NaN
    private var gradientBottom = Float.NaN

    // 재그리기 때 새 객체를 만들지 않도록 재사용하는 Path
    private val linePath = Path()
    private val fillPath = Path()

    /** 현재 기록 주기의 버퍼에 유효 중량 표본을 기록한다. 일시정지 중에도 기록은 계속되어 재개하면 이어서 보인다. */
    fun addSample(timestampMs: Long, weight: Double): Boolean {
        val added = store.add(intervalMode, timestampMs, weight)
        if (added && !paused) postInvalidateOnAnimation()
        return added
    }

    /** 현재 기록 주기의 버퍼만 비운다 (다른 주기 표본은 그대로). */
    fun clearSamples() {
        store.clear(intervalMode)
        if (!paused) postInvalidateOnAnimation()
    }

    /** 저장돼 있던 한 주기의 표본(오래된 순)을 그 주기의 버퍼로 복원한다. */
    fun replaceSamples(mode: GraphInterval, samples: List<WeightSample>) {
        store.replaceAll(mode, samples)
        if (mode == intervalMode && !paused) postInvalidateOnAnimation()
    }

    /** 기록 주기(실시간 / 1분 / 10분)를 바꾼다. 버퍼는 주기마다 따로라 바꿔도 서로 섞이지 않는다. */
    fun setIntervalMode(mode: GraphInterval) {
        if (intervalMode == mode) return
        intervalMode = mode
        postInvalidateOnAnimation()
    }

    fun getIntervalMode(): GraphInterval = intervalMode

    fun setWindowMs(ms: Long) {
        if (ms <= 0L || windowMs == ms) return
        windowMs = ms
        postInvalidateOnAnimation()
    }

    fun setFormat(newFormat: WeightFormatConfig) {
        if (format == newFormat) return
        format = newFormat
        postInvalidateOnAnimation()
    }

    /** 1차·2차 접점(SP1/SP2) 기준선 값. 숫자가 아니면 null 을 넘긴다. 바뀌면 바로 다시 그린다. */
    fun setSetpoints(newSp1: Double?, newSp2: Double?) {
        if (sp1 == newSp1 && sp2 == newSp2) return
        sp1 = newSp1
        sp2 = newSp2
        postInvalidateOnAnimation()
    }

    /** 일시정지: 화면을 그 순간에 멈춘다(표본 기록은 계속). 재개하면 현재 시각으로 돌아온다. */
    fun setPaused(value: Boolean) {
        if (paused == value) return
        paused = value
        pausedAtMs = if (value) System.currentTimeMillis() else 0L
        postInvalidateOnAnimation()
    }

    fun isPaused(): Boolean = paused

    /** 현재 창(또는 일시정지한 순간)의 최소·최대·현재·표본 수. */
    fun statsNow(): GraphStats {
        val now = effectiveNowMs()
        return WeightGraphMath.graphStats(
            store.windowSamples(intervalMode, now, windowMs), now, windowMs
        )
    }

    /** 시간 축이 흐르도록 다시 그리기 (일시정지 중이면 아무 것도 안 함). */
    fun tick() {
        if (!paused) postInvalidateOnAnimation()
    }

    private fun effectiveNowMs(): Long = if (paused && pausedAtMs > 0L) pausedAtMs else System.currentTimeMillis()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        canvas.drawRoundRect(0f, 0f, w, h, cornerPx, cornerPx, bgPaint)

        val left = labelWidthPx
        val right = (w - rightPadPx).coerceAtLeast(left + 1f)
        val top = topPadPx
        val bottom = (h - bottomPadPx).coerceAtLeast(top + 1f)
        val chartW = right - left
        val chartH = bottom - top

        val now = effectiveNowMs()
        val start = now - windowMs
        val samples = store.visibleSamples(intervalMode, now, windowMs)
        val range = WeightGraphMath.computeYAxis(samples, sp1, sp2)

        drawGrid(canvas, range, left, right, bottom, chartH)
        drawTimeAxis(canvas, left, right, bottom, chartW, h, now)
        drawSetpointLine(canvas, sp1, "SP1", COLOR_SP1, range, left, right, top, bottom, chartH)
        drawSetpointLine(canvas, sp2, "SP2", COLOR_SP2, range, left, right, top, bottom, chartH)

        if (samples.isEmpty()) {
            drawNoData(canvas, left, right, top, bottom)
        } else {
            drawTrace(canvas, samples, range, start, left, top, bottom, chartW, chartH)
        }
        if (paused) drawPausedBadge(canvas, left, top)
    }

    private fun drawGrid(canvas: Canvas, range: YAxisRange, left: Float, right: Float, bottom: Float, chartH: Float) {
        axisTextPaint.textAlign = Paint.Align.RIGHT
        val baselineFix = -axisTextPaint.ascent() / 2f - 1f * density
        for (t in range.tickValues()) {
            val y = bottom - range.fractionOf(t) * chartH
            canvas.drawLine(left, y, right, y, gridPaint)
            val label = WeightFormat.formatWeight(t, format.setting, format.detectedDecimals)
            canvas.drawText(label, left - labelGapPx, y + baselineFix, axisTextPaint)
        }
    }

    private fun drawTimeAxis(
        canvas: Canvas,
        left: Float,
        right: Float,
        bottom: Float,
        chartW: Float,
        viewH: Float,
        nowMs: Long
    ) {
        // 세로 눈금선 (위에서 아래까지)
        for (i in 0..4) {
            val x = left + chartW * i / 4f
            canvas.drawLine(x, topPadPx, x, bottom, timeGridPaint)
        }
        val labels = GraphTimeAxis.tickLabels(intervalMode, windowMs, nowMs)
        val ty = viewH - 4f * density
        axisTextPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(labels[0], left, ty, axisTextPaint)
        axisTextPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(labels[1], left + chartW / 2f, ty, axisTextPaint)
        axisTextPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(labels[2], right, ty, axisTextPaint)
    }

    private fun drawSetpointLine(
        canvas: Canvas,
        sp: Double?,
        name: String,
        color: Int,
        range: YAxisRange,
        left: Float,
        right: Float,
        top: Float,
        bottom: Float,
        chartH: Float
    ) {
        if (sp == null || !sp.isFinite()) return
        val above = sp > range.max
        val below = sp < range.min
        val y = when {
            above -> top
            below -> bottom
            else -> bottom - range.fractionOf(sp) * chartH
        }
        spPaint.color = color
        val dash = 7f * density
        val gap = 5f * density
        var x = left
        while (x < right) {
            val x2 = min(x + dash, right)
            canvas.drawLine(x, y, x2, y, spPaint)
            x = x2 + gap
        }
        val arrow = if (above) " ▲" else if (below) " ▼" else ""
        val valueText = WeightFormat.formatWeight(sp, format.setting, format.detectedDecimals)
        val label = "$name $valueText$arrow"
        spLabelPaint.color = color
        val textH = -spLabelPaint.ascent()
        val baseline = if (y - labelGapPx < top + textH) (y + textH + 1f * density) else (y - labelGapPx)
        val tw = spLabelPaint.measureText(label)
        val bgLeft = (right - tw - 6f * density).coerceAtLeast(left)
        canvas.drawRoundRect(bgLeft, baseline - textH - 1f * density, right + 1f * density, baseline + 3f * density, 3f * density, 3f * density, labelBgPaint)
        canvas.drawText(label, right - 3f * density, baseline, spLabelPaint)
    }

    private fun drawNoData(canvas: Canvas, left: Float, right: Float, top: Float, bottom: Float) {
        val message = when (intervalMode) {
            GraphInterval.REALTIME -> "실시간 중량 대기 중…"
            GraphInterval.ONE_MIN -> "1분 기록 대기 중…"
            GraphInterval.TEN_MIN -> "10분 기록 대기 중…"
        }
        canvas.drawText(message, (left + right) / 2f, (top + bottom) / 2f + noDataPaint.textSize / 3f, noDataPaint)
    }

    private fun drawTrace(
        canvas: Canvas,
        samples: List<WeightSample>,
        range: YAxisRange,
        startMs: Long,
        left: Float,
        top: Float,
        bottom: Float,
        chartW: Float,
        chartH: Float
    ) {
        if (gradient == null || gradientTop != top || gradientBottom != bottom) {
            gradient = LinearGradient(0f, top, 0f, bottom, COLOR_FILL_TOP, COLOR_FILL_BOTTOM, Shader.TileMode.CLAMP)
            gradientTop = top
            gradientBottom = bottom
            fillPaint.shader = gradient
        }
        linePath.rewind()
        fillPath.rewind()
        var inSegment = false
        var lastX = 0f
        var prevTs = 0L
        var latestX = 0f
        var latestY = 0f
        var haveLatest = false

        fun finishSegment() {
            if (!inSegment) return
            fillPath.lineTo(lastX, bottom)
            fillPath.close()
            canvas.drawPath(fillPath, fillPaint)
            canvas.drawPath(linePath, glowPaint)
            canvas.drawPath(linePath, tracePaint)
            linePath.rewind()
            fillPath.rewind()
            inSegment = false
        }

        val windowMsF = windowMs.toFloat()
        val gapMs = intervalMode.gapMs
        for (s in samples) {
            val frac = ((s.timestampMs - startMs).coerceIn(0L, windowMs).toFloat()) / windowMsF
            val x = left + frac * chartW
            val y = bottom - range.fractionOf(s.weight) * chartH
            val gapBreak = prevTs != 0L && s.timestampMs - prevTs > gapMs
            if (!inSegment || gapBreak) {
                finishSegment()
                linePath.moveTo(x, y)
                fillPath.moveTo(x, bottom)
                fillPath.lineTo(x, y)
                inSegment = true
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
            prevTs = s.timestampMs
            lastX = x
            latestX = x
            latestY = y
            haveLatest = true
        }
        finishSegment()

        if (haveLatest) {
            canvas.drawCircle(latestX, latestY, 9f * density, dotGlowPaint)
            canvas.drawCircle(latestX, latestY, 5f * density, dotPaint)
            canvas.drawCircle(latestX, latestY, 2.2f * density, dotCorePaint)
        }
    }

    private fun drawPausedBadge(canvas: Canvas, left: Float, top: Float) {
        val text = "일시정지"
        val tw = badgeTextPaint.measureText(text)
        val x = left + 8f * density
        val ty = top + 8f * density + -badgeTextPaint.ascent()
        canvas.drawRoundRect(x - 4f * density, ty + badgeTextPaint.ascent() - 2f * density, x + tw + 4f * density, ty + badgeTextPaint.descent() + 2f * density, 3f * density, 3f * density, badgeBgPaint)
        canvas.drawText(text, x, ty, badgeTextPaint)
    }

    companion object {
        private val COLOR_BG = 0xFF0F1419.toInt()
        private val COLOR_GRID = 0xFF22303C.toInt()
        private val COLOR_TIME_GRID = 0xFF1A2732.toInt()
        private val COLOR_AXIS_TEXT = 0xFF8CA0AE.toInt()
        private val COLOR_TRACE = 0xFF33FF66.toInt()
        private val COLOR_TRACE_GLOW = 0x5533FF66
        private val COLOR_FILL_TOP = 0x5533FF66
        private val COLOR_FILL_BOTTOM = 0x0033FF66
        private val COLOR_SP1 = 0xFFFFB300.toInt()
        private val COLOR_SP2 = 0xFF00E5FF.toInt()
        private val COLOR_NO_DATA = 0xFF5F7383.toInt()
        private val COLOR_PAUSED = 0xFFFFD54F.toInt()
        private val COLOR_LABEL_BG = 0xCC0F1419.toInt()
        private val COLOR_WHITE = 0xFFFFFFFF.toInt()
    }
}
