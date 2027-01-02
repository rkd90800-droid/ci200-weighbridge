package kr.jbscale.ci200weighbridge

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/** 실시간 중량 그래프의 한 점 — 저울에서 읽은 중량(kg)과 그 시각(ms). 음수 중량도 그대로 기록한다. */
data class WeightSample(val timestampMs: Long, val weight: Double)

/** 그래프 X축 시간 표기 방식. */
enum class TimeAxisMode { RELATIVE, CLOCK_HHMM, CLOCK_DATE_HHMM }

/** 보기 구간 칩 하나 — 창 길이(ms)와 버튼 라벨. */
data class GraphWindowPreset(val windowMs: Long, val label: String)

/**
 * 그래프 기록 주기 (v1.0.8).
 *
 *  - [REALTIME] 실시간 — 들어오는 유효 중량을 그대로(100ms 합침) 기록한다. 메모리 버퍼만 쓴다.
 *  - [ONE_MIN] 1분 — 진입 직후 첫 유효 중량 1점, 그 뒤 60초마다 1점. SQLite(graph_samples)에 저장한다.
 *  - [TEN_MIN] 10분 — 진입 직후 첫 유효 중량 1점, 그 뒤 600초마다 1점. SQLite(graph_samples)에 저장한다.
 *
 * LED 중량 표시·F31=4 폴링은 이 주기와 무관하게 그대로 실시간으로 갱신된다.
 */
enum class GraphInterval(
    val key: String,
    val label: String,
    /** 자동 기록 간격(ms). REALTIME 은 0 (프레임마다 기록). */
    val recordIntervalMs: Long,
    /** 보기 구간 칩 3개 (왼쪽부터). */
    val presets: List<GraphWindowPreset>,
    /** 이 주기로 들어왔을 때의 기본 보기 구간. */
    val defaultWindowMs: Long,
    /** 이보다 오래 끊긴 두 표본 사이는 선을 잇지 않는다 — 정상 주기 간격보다 넉넉하게. */
    val gapMs: Long,
    /** 메모리 버퍼 최대 표본 수. */
    val maxCapacity: Int,
    /** 메모리 버퍼 최대 보관 시간(ms, 가장 새 표본 기준). */
    val maxAgeMs: Long,
    /** SQLite graph_samples 에 남기는 최대 기간(ms). 0 = DB 에 저장하지 않음. */
    val retentionMs: Long,
    /** SQLite graph_samples 에 남기는 최대 행 수. 0 = 저장하지 않음. */
    val maxRows: Int,
    /** 이 간격 안에 들어온 표본은 마지막 점의 값만 바꾼다. 예약 주기 모드는 0. */
    val minSampleIntervalMs: Long
) {
    REALTIME(
        key = "REALTIME",
        label = "실시간",
        recordIntervalMs = 0L,
        presets = listOf(
            GraphWindowPreset(30_000L, "30초"),
            GraphWindowPreset(60_000L, "60초"),
            GraphWindowPreset(300_000L, "5분")
        ),
        defaultWindowMs = 60_000L,
        gapMs = 4_000L,
        maxCapacity = WeightHistory.DEFAULT_CAPACITY,
        maxAgeMs = WeightHistory.MAX_AGE_MS,
        retentionMs = 0L,
        maxRows = 0,
        minSampleIntervalMs = WeightHistory.MIN_SAMPLE_INTERVAL_MS
    ),
    ONE_MIN(
        key = "ONE_MIN",
        label = "1분",
        recordIntervalMs = 60_000L,
        presets = listOf(
            GraphWindowPreset(30 * 60_000L, "30분"),
            GraphWindowPreset(60 * 60_000L, "1시간"),
            GraphWindowPreset(6 * 3_600_000L, "6시간")
        ),
        defaultWindowMs = 60 * 60_000L,
        gapMs = 150_000L,
        maxCapacity = 1500,
        maxAgeMs = 24 * 3_600_000L,
        retentionMs = 24 * 3_600_000L,
        maxRows = 1500,
        minSampleIntervalMs = 0L
    ),
    TEN_MIN(
        key = "TEN_MIN",
        label = "10분",
        recordIntervalMs = 600_000L,
        presets = listOf(
            GraphWindowPreset(6 * 3_600_000L, "6시간"),
            GraphWindowPreset(24 * 3_600_000L, "24시간"),
            GraphWindowPreset(7 * 24 * 3_600_000L, "7일")
        ),
        defaultWindowMs = 24 * 3_600_000L,
        gapMs = 1_500_000L,
        maxCapacity = 2100,
        maxAgeMs = 14 * 24 * 3_600_000L,
        retentionMs = 14 * 24 * 3_600_000L,
        maxRows = 2100,
        minSampleIntervalMs = 0L
    );

    /** 예약 기록 주기(1분·10분)인지 — true 면 SQLite 저장·게이트를 쓴다. */
    val isScheduled: Boolean get() = recordIntervalMs > 0L

    companion object {
        /** 설정값(graph_interval_mode)을 읽는다. 모르는 값·빈 값이면 REALTIME. */
        fun fromKey(key: String?): GraphInterval =
            entries.firstOrNull { it.key.equals(key?.trim(), ignoreCase = true) } ?: REALTIME
    }
}

/**
 * 1분 · 10분 예약 기록 게이트 (순수 Kotlin — JVM 단위 테스트로 검증).
 *
 * - 처음(또는 [reset] 뒤) 표본은 즉시 기록한다.
 * - 그 뒤 [intervalMs] 가 지나기 전에는 기록하지 않고, 경계(>= intervalMs)에 오면 기록한다.
 * - 시계가 뒤로 간 경우(시간 변경 등)는 새 기준점으로 기록하고 다시 [intervalMs] 를 센다.
 */
class IntervalSampleGate(val intervalMs: Long) {
    init {
        require(intervalMs > 0L) { "intervalMs must be positive" }
    }

    private var lastRecordedMs: Long? = null

    val hasAnchor: Boolean get() = lastRecordedMs != null

    /** 다음 기록 예정 시각(ms). 기준점이 없으면 null. */
    fun nextDueMs(): Long? = lastRecordedMs?.let { it + intervalMs }

    /** 지금 표본을 기록해야 하면 true 를 돌려주고 기준점을 [nowMs] 로 옮긴다. */
    fun shouldRecord(nowMs: Long): Boolean {
        val last = lastRecordedMs
        if (last == null || nowMs < last || nowMs - last >= intervalMs) {
            lastRecordedMs = nowMs
            return true
        }
        return false
    }

    /** 직전 기록 시각으로 기준점을 맞춘다(앱 시작 시 DB 마지막 표본 이어가기). */
    fun seed(lastSampleMs: Long) {
        lastRecordedMs = lastSampleMs
    }

    /** 기준점을 지운다 — 다음 [shouldRecord] 는 즉시 true. */
    fun reset() {
        lastRecordedMs = null
    }

    /** [nowMs] 기준 다음 기록까지 남은 시간(ms). 기준점이 없으면 0, 시계 역행 시 최대 [intervalMs]. */
    fun msUntilNext(nowMs: Long): Long {
        val due = nextDueMs() ?: return 0L
        return (due - nowMs).coerceIn(0L, intervalMs)
    }
}

/**
 * 기록 주기별로 독립된 표본 버퍼 저장소 (순수 Kotlin — JVM 단위 테스트로 검증).
 *
 * 모드마다 자기 용량·보관 시간·합침 간격이 맞춰진 [WeightHistory] 를 하나씩 가진다.
 * 한 모드를 비워도(초기화) 다른 모드의 표본은 그대로 남는다.
 */
class GraphSampleStore {
    private val histories: Map<GraphInterval, WeightHistory> =
        GraphInterval.entries.associateWith { mode ->
            WeightHistory(
                capacity = mode.maxCapacity,
                maxAgeMs = mode.maxAgeMs,
                minSampleIntervalMs = mode.minSampleIntervalMs
            )
        }

    fun history(mode: GraphInterval): WeightHistory = histories.getValue(mode)

    fun add(mode: GraphInterval, timestampMs: Long, weight: Double): Boolean =
        histories.getValue(mode).add(timestampMs, weight)

    /** 모드 버퍼를 [samples](오래된 순)로 바꾼다 — 앱 시작 시 SQLite 에서 불러온 표본 복원. */
    fun replaceAll(mode: GraphInterval, samples: List<WeightSample>) {
        histories.getValue(mode).replaceAll(samples)
    }

    fun clear(mode: GraphInterval) {
        histories.getValue(mode).clear()
    }

    fun size(mode: GraphInterval): Int = histories.getValue(mode).size

    fun last(mode: GraphInterval): WeightSample? = histories.getValue(mode).last()

    fun visibleSamples(mode: GraphInterval, nowMs: Long, windowMs: Long): List<WeightSample> =
        histories.getValue(mode).visibleSamples(nowMs, windowMs)

    fun windowSamples(mode: GraphInterval, nowMs: Long, windowMs: Long): List<WeightSample> =
        histories.getValue(mode).windowSamples(nowMs, windowMs)
}

/** 그래프 X축 눈금 라벨 계산 (순수 Kotlin — JVM 단위 테스트로 검증). */
object GraphTimeAxis {
    const val TICK_COUNT = 3
    const val SEVEN_DAYS_MS = 7L * 24 * 3_600_000L
    private val HHMM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.KOREA)
    private val DATE_HHMM: DateTimeFormatter = DateTimeFormatter.ofPattern("MM/dd HH:mm", Locale.KOREA)

    /** 주기·창 길이에 맞는 X축 표기 방식. */
    fun axisModeFor(interval: GraphInterval, windowMs: Long): TimeAxisMode = when (interval) {
        GraphInterval.REALTIME -> TimeAxisMode.RELATIVE
        GraphInterval.ONE_MIN -> TimeAxisMode.CLOCK_HHMM
        GraphInterval.TEN_MIN ->
            if (windowMs >= SEVEN_DAYS_MS) TimeAxisMode.CLOCK_DATE_HHMM else TimeAxisMode.CLOCK_HHMM
    }

    /** 왼쪽·가운데·오른쪽 눈금 시각(ms) — nowMs - windowMs 부터 nowMs 까지 같은 간격. */
    fun tickTimes(nowMs: Long, windowMs: Long): List<Long> {
        val steps = TICK_COUNT - 1
        return (0 until TICK_COUNT).map { i -> nowMs - windowMs + windowMs * i / steps }
    }

    /** 시각 눈금 라벨. RELATIVE 는 시각 눈금이 없으므로 빈 문자열. */
    fun formatTick(timeMs: Long, mode: TimeAxisMode, zone: ZoneId = ZoneId.systemDefault()): String {
        val zdt = Instant.ofEpochMilli(timeMs).atZone(zone)
        return when (mode) {
            TimeAxisMode.CLOCK_HHMM -> zdt.format(HHMM)
            TimeAxisMode.CLOCK_DATE_HHMM -> zdt.format(DATE_HHMM)
            TimeAxisMode.RELATIVE -> ""
        }
    }

    /** 실시간 모드의 상대 시간 라벨 — 예: "-60초", "-30초", "지금". */
    fun relativeTickLabels(windowMs: Long): List<String> = listOf(
        "-" + relativeDurationText(windowMs),
        "-" + relativeDurationText(windowMs / 2),
        "지금"
    )

    /** ms 를 "30초" · "60초" · "5분" · "2분 30초" 처럼 적는다 (2분 미만은 초로 적는다). */
    fun relativeDurationText(ms: Long): String {
        val totalSec = Math.round(ms / 1000.0).toInt().coerceAtLeast(0)
        return when {
            totalSec < 120 -> "${totalSec}초"
            totalSec % 60 == 0 -> "${totalSec / 60}분"
            else -> "${totalSec / 60}분 ${totalSec % 60}초"
        }
    }

    /** 지금 주기·창 길이에서 X축 왼쪽·가운데·오른쪽에 찍을 라벨 3개. */
    fun tickLabels(
        interval: GraphInterval,
        windowMs: Long,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault()
    ): List<String> {
        val mode = axisModeFor(interval, windowMs)
        if (mode == TimeAxisMode.RELATIVE) return relativeTickLabels(windowMs)
        return tickTimes(nowMs, windowMs).map { formatTick(it, mode, zone) }
    }
}

/**
 * 실시간 중량 표본을 담는 링 버퍼 (순수 Kotlin — JVM 단위 테스트로 검증).
 *
 * - [capacity] 개를 넘으면 가장 오래된 표본부터 버린다.
 * - [maxAgeMs] 보다 오래된 표본(가장 새 표본 기준)도 버린다 — 5분 창 + 여유.
 * - 표본이 아주 촘촘하게 들어와도(F31=1 연속 전송 등) [minSampleIntervalMs] 안에 들어온
 *   표본은 마지막 점의 값을 새 값으로 바꿔(시각은 유지) 5분 창 전체가 버퍼에 남도록 한다.
 */
class WeightHistory(
    val capacity: Int = DEFAULT_CAPACITY,
    val maxAgeMs: Long = MAX_AGE_MS,
    val minSampleIntervalMs: Long = MIN_SAMPLE_INTERVAL_MS
) {
    private val buffer = ArrayDeque<WeightSample>()

    val size: Int get() = buffer.size

    fun isEmpty(): Boolean = buffer.isEmpty()

    fun last(): WeightSample? = buffer.peekLast()

    fun clear() {
        buffer.clear()
    }

    /** 표본 하나를 기록한다. 실제로 버퍼에 반영되면 true (NaN·무한대는 버린다). */
    fun add(timestampMs: Long, weight: Double): Boolean {
        if (!weight.isFinite()) return false
        val last = buffer.peekLast()
        if (last != null) {
            if (timestampMs < last.timestampMs) {
                // 시계가 뒤로 간 경우: 순서를 유지하도록 마지막 점의 값만 바꾼다.
                buffer.removeLast()
                buffer.addLast(WeightSample(last.timestampMs, weight))
                return true
            }
            if (timestampMs - last.timestampMs < minSampleIntervalMs) {
                // 같은 칸 안에 들어온 표본은 마지막 점의 값만 새 값으로 바꾼다 (시각은 유지).
                buffer.removeLast()
                buffer.addLast(WeightSample(last.timestampMs, weight))
                return true
            }
        }
        buffer.addLast(WeightSample(timestampMs, weight))
        while (buffer.size > capacity) buffer.removeFirst()
        while (buffer.isNotEmpty() && timestampMs - buffer.peekFirst().timestampMs > maxAgeMs) {
            buffer.removeFirst()
        }
        return true
    }

    /** 버퍼를 [samples](오래된 순)로 완전히 바꾼다 — SQLite 에서 복원할 때 사용. */
    fun replaceAll(samples: List<WeightSample>) {
        buffer.clear()
        for (s in samples) add(s.timestampMs, s.weight)
    }

    /**
     * [nowMs] 기준 [windowMs] 창에 보이는 표본을 오래된 순으로 돌려준다.
     * 창 바로 앞의 표본 하나(앵커)가 있으면 맨 앞에 함께 넣어 선이 왼쪽 끝까지 이어지게 한다.
     */
    fun visibleSamples(nowMs: Long, windowMs: Long): List<WeightSample> {
        if (buffer.isEmpty()) return emptyList()
        val startMs = nowMs - windowMs
        val out = ArrayList<WeightSample>(buffer.size)
        var anchor: WeightSample? = null
        for (s in buffer) {
            if (s.timestampMs < startMs) {
                anchor = s
            } else if (s.timestampMs <= nowMs) {
                out.add(s)
            }
        }
        if (anchor != null) out.add(0, anchor)
        return out
    }

    /** 창 안의 표본만(앵커 제외) 오래된 순으로. */
    fun windowSamples(nowMs: Long, windowMs: Long): List<WeightSample> {
        if (buffer.isEmpty()) return emptyList()
        val startMs = nowMs - windowMs
        val out = ArrayList<WeightSample>()
        for (s in buffer) {
            if (s.timestampMs in startMs..nowMs) out.add(s)
        }
        return out
    }

    companion object {
        /** 링 버퍼 기본 크기 — 10 Hz 표본으로 5분(300초) = 3000개 + 여유. */
        const val DEFAULT_CAPACITY = 3200
        /** 버퍼에 남기는 최대 시간 — 5분 창 + 20초 여유. */
        const val MAX_AGE_MS = 320_000L
        /** 표본 최소 간격 — 이보다 촘촘한 표본은 마지막 점 값을 바꾼다. */
        const val MIN_SAMPLE_INTERVAL_MS = 100L
    }
}

/** 그래프 아래 통계 줄 값. 표본이 없으면 min/max/current 는 null. */
data class GraphStats(
    val min: Double?,
    val max: Double?,
    val current: Double?,
    val count: Int,
    val elapsedMs: Long
)

/** 그래프 세로 눈금 범위. [step] 간격으로 [min]~[max] 가로 눈금선을 그린다. */
data class YAxisRange(val min: Double, val max: Double, val step: Double) {
    val span: Double get() = max - min

    /** value 의 세로 위치 비율 (0 = min 바닥, 1 = max 꼭대기). 범위 밖은 0..1 로 자른다. */
    fun fractionOf(value: Double): Float {
        if (span <= 0.0) return 0f
        return ((value - min) / span).coerceIn(0.0, 1.0).toFloat()
    }

    fun contains(value: Double): Boolean = value >= min - 1e-9 && value <= max + 1e-9

    /** min 부터 max 까지 step 간격 눈금 값 목록 (누적 오차 없이 min + i*step). */
    fun tickValues(): List<Double> {
        if (step <= 0.0 || span <= 0.0) return listOf(min, max)
        val out = ArrayList<Double>()
        var i = 0
        while (i <= MAX_TICKS) {
            val v = min + i * step
            if (v > max + step * 1e-6) break
            out.add(if (abs(v) < step * 1e-9) 0.0 else v)
            i++
        }
        if (out.isEmpty()) out.add(min)
        return out
    }

    companion object {
        private const val MAX_TICKS = 200
    }
}

/** 그래프 눈금·통계 계산 (순수 Kotlin — JVM 단위 테스트로 검증). */
object WeightGraphMath {
    const val DEFAULT_TARGET_TICKS = 4
    /** 값이 거의 일정할 때 확보하는 최소 세로 폭(kg). */
    const val MIN_SPAN_ABS = 0.2
    /** 값이 거의 일정할 때 값 크기에 비례해 확보하는 최소 세로 폭 비율. */
    const val MIN_SPAN_REL = 0.05
    /** 접점선을 눈금에 포함할지 정하는 여유 배수 — 자료 폭의 이 배수 안에 있을 때만 포함한다. */
    const val SP_INCLUDE_FACTOR = 4.0
    private const val AXIS_PAD_RATIO = 0.05

    /**
     * 접점 입력칸(sp1_value / sp2_value) 문자열을 숫자로 읽는다.
     * 천 단위 쉼표·공백은 허용하고, 비었거나 숫자가 아니거나 무한대면 null.
     */
    fun parseSetpoint(text: String?): Double? {
        val t = (text ?: "").trim().replace(",", "").replace(" ", "")
        if (t.isEmpty()) return null
        val v = t.toDoubleOrNull() ?: return null
        if (!v.isFinite()) return null
        return v
    }

    /** 1·2·5 × 10^n 중 [rawStep] 보다 작지 않은 가장 작은 수 (눈금 간격을 보기 좋게). */
    fun niceStep(rawStep: Double): Double {
        if (!rawStep.isFinite() || rawStep <= 0.0) return 1.0
        val exp = floor(log10(rawStep))
        val base = 10.0.pow(exp)
        val f = rawStep / base
        val nice = when {
            f <= 1.0 + 1e-9 -> 1.0
            f <= 2.0 + 1e-9 -> 2.0
            f <= 5.0 + 1e-9 -> 5.0
            else -> 10.0
        }
        return nice * base
    }

    /**
     * 표본과 접점선(SP1/SP2)에 맞춘 세로 눈금 범위를 고른다.
     *  - 표본이 없으면 0 ~ 10 기본 범위.
     *  - 상수 값·작은 흔들림은 최소 폭([MIN_SPAN_ABS], 값의 [MIN_SPAN_REL] 배)만큼 벌려 평평하게 뭉개지지 않게 한다.
     *  - 음수·0 교차를 그대로 다룬다.
     *  - 접점선은 자료 범위의 [SP_INCLUDE_FACTOR] 배 안에 있을 때만 눈금에 넣는다
     *    (0.24 kg 을 재는데 SP 200 이 그래프를 납작하게 누르지 않게).
     */
    fun computeYAxis(
        samples: List<WeightSample>,
        sp1: Double? = null,
        sp2: Double? = null,
        targetTicks: Int = DEFAULT_TARGET_TICKS
    ): YAxisRange {
        val ticks = targetTicks.coerceAtLeast(2)
        if (samples.isEmpty()) {
            return YAxisRange(0.0, 10.0, niceStep(10.0 / ticks))
        }
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        for (s in samples) {
            if (!s.weight.isFinite()) continue
            if (s.weight < lo) lo = s.weight
            if (s.weight > hi) hi = s.weight
        }
        if (!lo.isFinite() || !hi.isFinite()) {
            return YAxisRange(0.0, 10.0, niceStep(10.0 / ticks))
        }
        val center = (lo + hi) / 2.0
        val minSpan = max(MIN_SPAN_ABS, abs(center) * MIN_SPAN_REL)
        if (hi - lo < minSpan) {
            lo = center - minSpan / 2.0
            hi = center + minSpan / 2.0
        }
        val dataSpan = hi - lo
        for (sp in listOfNotNull(sp1, sp2)) {
            if (!sp.isFinite()) continue
            if (sp >= lo - SP_INCLUDE_FACTOR * dataSpan && sp <= hi + SP_INCLUDE_FACTOR * dataSpan) {
                if (sp < lo) lo = sp
                if (sp > hi) hi = sp
            }
        }
        val rawLo = lo
        val rawHi = hi
        val pad = (hi - lo) * AXIS_PAD_RATIO
        lo -= pad
        hi += pad
        // 자료가 모두 0 이상이면 바닥을 0 아래로 내리지 않고, 모두 0 이하이면 꼭대기를 0 위로 올리지 않는다.
        if (rawLo >= 0.0 && lo < 0.0) lo = 0.0
        if (rawHi <= 0.0 && hi > 0.0) hi = 0.0
        val step = niceStep((hi - lo) / ticks)
        var niceLo = floor(lo / step + 1e-9) * step
        var niceHi = ceil(hi / step - 1e-9) * step
        if (niceHi - niceLo < step * 1.0001) niceHi = niceLo + step
        if (abs(niceLo) < step * 1e-9) niceLo = 0.0
        if (abs(niceHi) < step * 1e-9) niceHi = 0.0
        return YAxisRange(niceLo, niceHi, step)
    }

    /** [nowMs] 기준 [windowMs] 창 안 표본의 최소·최대·현재·개수·경과 시간. */
    fun graphStats(samples: List<WeightSample>, nowMs: Long, windowMs: Long): GraphStats {
        val startMs = nowMs - windowMs
        var min: Double? = null
        var max: Double? = null
        var current: Double? = null
        var count = 0
        var firstMs = 0L
        for (s in samples) {
            if (s.timestampMs < startMs || s.timestampMs > nowMs) continue
            if (!s.weight.isFinite()) continue
            if (min == null || s.weight < min) min = s.weight
            if (max == null || s.weight > max) max = s.weight
            if (count == 0) firstMs = s.timestampMs
            current = s.weight
            count++
        }
        val elapsed = if (count > 0) (nowMs - firstMs).coerceAtLeast(0L) else 0L
        return GraphStats(min, max, current, count, elapsed)
    }
}
