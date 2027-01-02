package kr.jbscale.ci200weighbridge

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * v2.1.0 — 합계 중량 카드(총중량)를 위한 저울 한 대의 현재 읽기 상태(순수 Kotlin).
 * 화면(MainActivity/ScaleChannel)이 실제 통신 상태와 프레임에서 이 값만 뽑아 [DualWeightSum.compute] 에 넘긴다.
 */
data class ScaleReading(
    val enabled: Boolean = true,
    /** 통신이 살아 있고(connected/sim) 사용 중인 저울인가 */
    val connected: Boolean = false,
    /** 프레임 상태 "ST"(안정) / "US"(불안정) / "OL"(과부하), 프레임이 없으면 "" */
    val status: String = "",
    /** 프레임 단위(kg/g/t …) */
    val unit: String = "",
    /** 프레임 중량(과부하·오류면 null) */
    val weight: BigDecimal? = null,
    /** 이 저울의 표시 소수 자리수(설정 AUTO 해석 후) */
    val decimals: Int = 0
) {
    val isStable: Boolean get() = status == "ST"
    val isUnstable: Boolean get() = status == "US"
    val isOverload: Boolean get() = status == "OL"
}

/** 합계 카드 상태 pill 색 구분. */
enum class SumSeverity { OK, WARN, ERROR, IDLE }

/** 합계 판정 상태. */
enum class SumStatus {
    /** 두 저울 모두 유효·안정 → 합산 */
    BOTH_STABLE,
    /** 두 저울 모두 유효하지만 하나 이상 불안정 → 합산(호박) */
    PARTIAL_UNSTABLE,
    /** 한 대만 유효 → 그 저울만 합산(호박, 나머지 이유를 pill 에 표시) */
    ONLY_ONE,
    /** 유효한 저울 없음(연결 대기/미사용) → 합계 표시 안 함 */
    WAITING,
    /** 두 저울 단위가 달라 합산 불가 → 합계 표시 안 함 */
    UNIT_MISMATCH,
    /** 유효한 저울 없이 과부하만 있음 → 합계 표시 안 함 */
    OVERLOAD,
    /** 유효한 저울 없이 오류만 있음 → 합계 표시 안 함 */
    ERROR
}

/** 합계 줄 아래에 표시할 저울 하나의 몫. */
data class ScaleContribution(
    /** 실제 합계에 더해졌는가 */
    val included: Boolean,
    /** 더해진 값(자기 표시 소수 자리로 반올림) — 제외됐으면 null */
    val weight: BigDecimal?,
    val unit: String,
    /** 예: "346 kg" / "미연결" / "과부하" / "미사용" */
    val text: String
)

/** 합계 계산 결과. */
data class SumResult(
    val status: SumStatus,
    val severity: SumSeverity,
    /** 상태 pill 문구: "✓ 양쪽 안정" / "일부 불안정" / "저울 2 미연결 (저울 1만)" … */
    val pillText: String,
    /** 정확 합계(BigDecimal). 표시할 수 없으면 null("----") */
    val total: BigDecimal?,
    val unit: String,
    /** 합계 표시 소수 자리수 = max(저울 1 표시 자리, 저울 2 표시 자리) */
    val decimals: Int,
    val scale1: ScaleContribution,
    val scale2: ScaleContribution,
    /** "저울 1  346 kg  +  저울 2  120 kg" */
    val breakdown: String
) {
    val totalText: String
        get() = if (total == null) DualWeightSum.NO_VALUE_TEXT else DualWeightSum.formatWeight(total, decimals)
}

/**
 * v2.1.0 — 저울 2대 합계 중량 순수 계산기 (축중기 총중량 방식).
 *
 * 규칙(단위 테스트 `DualWeightSumTest` 로 고정):
 *  1. **정확 합산**: BigDecimal 로만 더한다 — 부동소수점 오차 없음(0.1 + 0.2 = 0.3, -22 + 346 = 324).
 *  2. **표시 자리 맞춤**: 각 저울의 중량을 그 저울의 표시 소수 자리수로 먼저 반올림(HALF_UP)한 뒤 더한다.
 *     그래야 아래 줄의 식(`저울 1  346 kg  +  저울 2  120.5 kg`)과 큰 합계 숫자가 정확히 맞는다.
 *     합계의 표시 자리수는 `max(저울 1 표시 자리, 저울 2 표시 자리)` 라 정밀도가 조용히 사라지지 않는다.
 *  3. **유효 조건**: 사용 중(enabled) + 통신 살아 있음(connected) + 프레임 있음 + 상태 ST/US +
 *     중량 있음 + 단위가 kg/g/t 중 하나.
 *  4. **둘 다 유효**: 단위가 같으면 합산.
 *     - 둘 다 안정(ST) → `BOTH_STABLE` (`✓ 양쪽 안정`, 초록)
 *     - 하나라도 불안정(US) → `PARTIAL_UNSTABLE` (`일부 불안정`, 호박) — 값은 그대로 합산
 *     - 단위가 다르면(`kg` vs `t`) → `UNIT_MISMATCH` (`단위 불일치`, 빨강), **합산하지 않고 `----`**
 *  5. **한 대만 유효**: 그 저울만 합산하고 `저울 N 사유 (저울 M만)` 를 호박 pill 로 표시.
 *     사유: 미연결 / 대기(연결됐지만 프레임 아직 없음) / 미사용 / 과부하 / 오류.
 *     과부하(OL)·오류 저울은 합계에서 제외하되 숨기지 않고 아래 식에 `과부하`·`오류` 로 적는다.
 *  6. **유효한 저울이 없음**: 합계 `----`.
 *     - 하나라도 과부하 → `OVERLOAD` (`과부하`, 빨강)
 *     - 아니면 하나라도 오류 → `ERROR` (`오류`, 빨강)
 *     - 아니면 `WAITING` (`연결 대기`, 회색)
 */
object DualWeightSum {

    const val NO_VALUE_TEXT = "----"
    const val TEXT_DISABLED = "미사용"
    const val TEXT_NO_LINK = "미연결"
    const val TEXT_NO_FRAME = "대기"
    const val TEXT_OVERLOAD = "과부하"
    const val TEXT_ERROR = "오류"
    const val DEFAULT_UNIT = "kg"

    /** 합산할 수 있는 단위(두 저울이 같은 단위일 때만 더한다). */
    val SUM_UNITS: Set<String> = setOf("kg", "g", "t")

    private enum class PartKind { VALID, DISABLED, NO_LINK, NO_FRAME, OVERLOAD, ERROR }

    private data class Part(
        val reading: ScaleReading,
        val kind: PartKind,
        val unit: String,
        /** VALID 일 때만 자기 표시 소수 자리로 반올림한 값 */
        val weight: BigDecimal?
    ) {
        val isValid: Boolean get() = kind == PartKind.VALID
        val reasonText: String
            get() = when (kind) {
                PartKind.DISABLED -> TEXT_DISABLED
                PartKind.NO_LINK -> TEXT_NO_LINK
                PartKind.NO_FRAME -> TEXT_NO_FRAME
                PartKind.OVERLOAD -> TEXT_OVERLOAD
                PartKind.ERROR -> TEXT_ERROR
                PartKind.VALID -> ""
            }
    }

    /**
     * 두 저울의 현재 읽기로 총중량 결과를 만든다.
     * [label1]/[label2] 는 설정된 저울 이름(기본 "저울 1", "저울 2").
     */
    fun compute(
        label1: String,
        r1: ScaleReading,
        label2: String,
        r2: ScaleReading
    ): SumResult {
        val p1 = classify(r1)
        val p2 = classify(r2)
        val d1 = r1.decimals.coerceIn(0, WeightFormat.MAX_DECIMALS)
        val d2 = r2.decimals.coerceIn(0, WeightFormat.MAX_DECIMALS)
        val maxDecimals = maxOf(d1, d2)

        val validParts = listOf(p1, p2).filter { it.isValid }

        // 1) 둘 다 유효
        if (validParts.size == 2) {
            if (p1.unit != p2.unit) {
                val c1 = contribution(p1, included = false)
                val c2 = contribution(p2, included = false)
                return SumResult(
                    status = SumStatus.UNIT_MISMATCH,
                    severity = SumSeverity.ERROR,
                    pillText = "단위 불일치",
                    total = null,
                    unit = p1.unit.ifEmpty { DEFAULT_UNIT },
                    decimals = maxDecimals,
                    scale1 = c1,
                    scale2 = c2,
                    breakdown = breakdown(label1, c1, label2, c2)
                )
            }
            val total = p1.weight!!.add(p2.weight!!).setScale(maxDecimals, RoundingMode.HALF_UP)
            val bothStable = p1.reading.isStable && p2.reading.isStable
            val c1 = contribution(p1, included = true)
            val c2 = contribution(p2, included = true)
            return SumResult(
                status = if (bothStable) SumStatus.BOTH_STABLE else SumStatus.PARTIAL_UNSTABLE,
                severity = if (bothStable) SumSeverity.OK else SumSeverity.WARN,
                pillText = if (bothStable) "✓ 양쪽 안정" else "일부 불안정",
                total = total,
                unit = p1.unit,
                decimals = maxDecimals,
                scale1 = c1,
                scale2 = c2,
                breakdown = breakdown(label1, c1, label2, c2)
            )
        }

        // 2) 한 대만 유효
        if (validParts.size == 1) {
            val validPart = validParts[0]
            val validIsFirst = validPart === p1
            val otherPart = if (validIsFirst) p2 else p1
            val validLabel = if (validIsFirst) label1 else label2
            val otherLabel = if (validIsFirst) label2 else label1
            val total = validPart.weight!!.setScale(maxDecimals, RoundingMode.HALF_UP)
            val c1 = contribution(p1, included = p1.isValid)
            val c2 = contribution(p2, included = p2.isValid)
            return SumResult(
                status = SumStatus.ONLY_ONE,
                severity = SumSeverity.WARN,
                pillText = "$otherLabel ${otherPart.reasonText} (" + validLabel + "만)",
                total = total,
                unit = validPart.unit,
                decimals = maxDecimals,
                scale1 = c1,
                scale2 = c2,
                breakdown = breakdown(label1, c1, label2, c2)
            )
        }

        // 3) 유효한 저울 없음
        val c1 = contribution(p1, included = false)
        val c2 = contribution(p2, included = false)
        val status: SumStatus
        val severity: SumSeverity
        val pill: String
        when {
            p1.kind == PartKind.OVERLOAD || p2.kind == PartKind.OVERLOAD -> {
                status = SumStatus.OVERLOAD
                severity = SumSeverity.ERROR
                pill = TEXT_OVERLOAD
            }
            p1.kind == PartKind.ERROR || p2.kind == PartKind.ERROR -> {
                status = SumStatus.ERROR
                severity = SumSeverity.ERROR
                pill = TEXT_ERROR
            }
            else -> {
                status = SumStatus.WAITING
                severity = SumSeverity.IDLE
                pill = "연결 대기"
            }
        }
        val unit = listOf(p1.unit, p2.unit).firstOrNull { it.isNotEmpty() } ?: DEFAULT_UNIT
        return SumResult(
            status = status,
            severity = severity,
            pillText = pill,
            total = null,
            unit = unit,
            decimals = maxDecimals,
            scale1 = c1,
            scale2 = c2,
            breakdown = breakdown(label1, c1, label2, c2)
        )
    }

    private fun classify(r: ScaleReading): Part {
        val unit = r.unit.trim()
        if (!r.enabled) return Part(r, PartKind.DISABLED, unit, null)
        if (!r.connected) return Part(r, PartKind.NO_LINK, unit, null)
        val status = r.status.trim().uppercase(Locale.US)
        if (status.isEmpty()) return Part(r, PartKind.NO_FRAME, unit, null)
        if (status == "OL") return Part(r, PartKind.OVERLOAD, unit, null)
        if (status != "ST" && status != "US") return Part(r, PartKind.ERROR, unit, null)
        val w = r.weight ?: return Part(r, PartKind.ERROR, unit, null)
        if (unit !in SUM_UNITS) return Part(r, PartKind.ERROR, unit, null)
        val d = r.decimals.coerceIn(0, WeightFormat.MAX_DECIMALS)
        var rounded = w.setScale(d, RoundingMode.HALF_UP)
        // -0.004 를 2자리로 반올림한 "-0.00" 이 되지 않도록 0 으로 정리한다.
        if (rounded.compareTo(BigDecimal.ZERO) == 0) rounded = BigDecimal.ZERO.setScale(d)
        return Part(r, PartKind.VALID, unit, rounded)
    }

    private fun contribution(p: Part, included: Boolean): ScaleContribution {
        return if (p.isValid) {
            val d = p.reading.decimals.coerceIn(0, WeightFormat.MAX_DECIMALS)
            ScaleContribution(
                included = included,
                weight = p.weight,
                unit = p.unit,
                text = "${formatWeight(p.weight!!, d)} ${p.unit}"
            )
        } else {
            ScaleContribution(
                included = false,
                weight = null,
                unit = p.unit,
                text = p.reasonText
            )
        }
    }

    /** 합계 카드 아래 식: "저울 1  346 kg  +  저울 2  120 kg" */
    fun breakdown(label1: String, c1: ScaleContribution, label2: String, c2: ScaleContribution): String {
        return "$label1  ${c1.text}  +  $label2  ${c2.text}"
    }

    /** BigDecimal 값을 천 단위 쉼표 + 고정 소수 자리로 표시한다 (부동소수점 변환 없음). */
    fun formatWeight(value: BigDecimal, decimals: Int): String {
        val d = decimals.coerceIn(0, WeightFormat.MAX_DECIMALS)
        var bd = value.setScale(d, RoundingMode.HALF_UP)
        if (bd.compareTo(BigDecimal.ZERO) == 0) bd = BigDecimal.ZERO.setScale(d)
        val pattern = if (d == 0) "#,##0" else "#,##0." + "0".repeat(d)
        return DecimalFormat(pattern, DecimalFormatSymbols(Locale.US)).format(bd)
    }

    /** 실제 통신 상태·프레임에서 [ScaleReading] 을 만든다. */
    fun readingFor(enabled: Boolean, connected: Boolean, frame: Ci200Frame?, decimals: Int): ScaleReading {
        if (!enabled) {
            return ScaleReading(enabled = false, connected = false, decimals = decimals)
        }
        if (!connected || frame == null) {
            return ScaleReading(enabled = true, connected = connected, decimals = decimals)
        }
        return ScaleReading(
            enabled = true,
            connected = true,
            status = frame.status,
            unit = frame.unit.trim(),
            weight = if (frame.isOverload) null else frame.weight,
            decimals = decimals
        )
    }
}
