package kr.jbscale.ci200weighbridge

import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/** 실시간 중량 그래프의 한 점 — 저울에서 읽은 중량(kg)과 그 시각(ms). 음수 중량도 그대로 기록한다. */
data class WeightSample(val timestampMs: Long, val weight: Double)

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
