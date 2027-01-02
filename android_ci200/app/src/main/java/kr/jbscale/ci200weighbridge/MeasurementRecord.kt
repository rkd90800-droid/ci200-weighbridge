package kr.jbscale.ci200weighbridge

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * v3.0.0 — 측정 기록 한 건(순수 Kotlin). `measurements` SQLite 표 한 행과 1:1 이다.
 *
 *  - [s1Value] / [s2Value] 는 단위를 포함한 중량 문자열(`"346 kg"` · `"1.65 kg"`), 천 단위 쉼표 없음.
 *    그 저울이 유효하지 않으면(미연결·과부하 등) 빈 문자열이고 사유는 [s1Status]/[s2Status] 에 들어간다.
 *  - [s1Status] / [s2Status] 는 `"안정"` · `"불안정"` 또는 사유(`"미연결"` · `"과부하"` · `"미사용"` · `"대기"` · `"오류"`).
 *  - [totalValue] 는 단위 없는 숫자 문자열(`"347.65"`), 합계가 없으면 빈 문자열. [totalUnit] 은 `"kg"`.
 *  - [totalStatus] 는 화면 총중량 카드의 상태 pill 그대로(`"✓ 양쪽 안정"` · `"저울 2 미연결 (저울 1만)"` · `"단위 불일치"` …).
 *
 * 값은 모두 화면(총중량 카드 · 전표)과 똑같은 [DualWeightSum.compute] 결과에서 뽑는다.
 */
data class MeasurementRecord(
    val id: Long = 0L,
    val tsMs: Long = 0L,
    val memo: String = "",
    val s1Label: String = "",
    val s1Value: String = "",
    val s1Status: String = "",
    val s2Label: String = "",
    val s2Value: String = "",
    val s2Status: String = "",
    val totalValue: String = "",
    val totalUnit: String = "kg",
    val totalStatus: String = ""
) {
    /** 합산된 총중량 숫자가 있는가. */
    val hasTotal: Boolean get() = totalValue.trim().isNotEmpty()

    /** 저장된 총중량 문자열을 BigDecimal 로 (쉼표가 있어도 읽는다). */
    val totalNumber: BigDecimal? get() = MeasurementRecords.parseDecimal(totalValue)
}

/** 측정 기록의 표시 범위 — 기록 탭 필터 칩. */
enum class HistoryRange(val label: String) {
    ALL("전체"),
    TODAY("오늘"),
    WEEK("이번 주")
}

/** 기록 목록 요약: `총 N건 · 합계 XXX kg` (단위가 섞이면 합산하지 않는다). */
data class MeasurementSummary(
    val count: Int,
    /** 단위가 모두 같고 합산할 총중량이 있을 때만 값이 있다. */
    val total: BigDecimal?,
    /** 합산 단위(합산할 값이 없으면 빈 문자열). */
    val unit: String,
    /** 총중량 단위가 서로 달라 합산하지 않았는가. */
    val hasMixedUnits: Boolean,
    /** 합계 부분 문구: `합계 1,234.5 kg` · `합계 단위 혼합` · 빈 문자열 */
    val totalText: String,
    /** 요약 줄 전체: `총 3건 · 합계 1,234.5 kg` · `총 3건` · `총 3건 · 합계 단위 혼합` */
    val line: String
)

/**
 * v3.0.0 — 측정 기록을 만들고 · 요약하고 · 걸러내고 · 전표/공유 글로 바꾸는 순수 Kotlin 도우미.
 * Android·DB 의존이 없어 JVM 단위 테스트(`CsvExportAndBackupTest`)로 그대로 검증한다.
 */
object MeasurementRecords {

    const val STATUS_STABLE = "안정"
    const val STATUS_UNSTABLE = "불안정"
    const val STATUS_OVERLOAD = "과부하"
    const val DATE_TIME_PATTERN = "yyyy-MM-dd HH:mm:ss"
    const val DEFAULT_UNIT = "kg"

    // ------------------------------------------------------------------
    // 기록 만들기
    // ------------------------------------------------------------------

    /**
     * 지금 두 저울의 읽기로 저장할 기록을 만든다.
     * 화면의 총중량 카드·전표와 같은 [DualWeightSum.compute] 결과를 쓴다.
     */
    fun fromReadings(
        label1: String,
        r1: ScaleReading,
        label2: String,
        r2: ScaleReading,
        tsMs: Long,
        memo: String = ""
    ): MeasurementRecord {
        val result = DualWeightSum.compute(label1, r1, label2, r2)
        val s1 = scaleFields(r1, result.scale1)
        val s2 = scaleFields(r2, result.scale2)
        return MeasurementRecord(
            tsMs = tsMs,
            memo = memo.trim(),
            s1Label = label1,
            s1Value = s1.first,
            s1Status = s1.second,
            s2Label = label2,
            s2Value = s2.first,
            s2Status = s2.second,
            totalValue = result.total?.let { plainWeight(it, result.decimals) } ?: "",
            totalUnit = result.unit.ifBlank { DEFAULT_UNIT },
            totalStatus = result.pillText
        )
    }

    /** 저울 한 대의 (중량 값, 상태) — 유효하면 `("346 kg", "안정")`, 아니면 `("", "미연결")`. */
    private fun scaleFields(reading: ScaleReading, contribution: ScaleContribution): Pair<String, String> {
        val w = contribution.weight ?: return "" to contribution.text
        val d = reading.decimals.coerceIn(0, WeightFormat.MAX_DECIMALS)
        val unit = contribution.unit.trim().ifEmpty { DEFAULT_UNIT }
        val value = "${plainWeight(w, d)} $unit"
        val status = when (reading.status.trim().uppercase(Locale.US)) {
            "ST" -> STATUS_STABLE
            "US" -> STATUS_UNSTABLE
            "OL" -> STATUS_OVERLOAD
            else -> reading.status.trim()
        }
        return value to status
    }

    /** 반올림한 BigDecimal 을 천 단위 쉼표 없이 소수 자리까지 그대로 적는다 (`"1234.50"`). */
    fun plainWeight(value: BigDecimal, decimals: Int): String {
        val d = decimals.coerceIn(0, WeightFormat.MAX_DECIMALS)
        var bd = value.setScale(d, RoundingMode.HALF_UP)
        if (bd.compareTo(BigDecimal.ZERO) == 0) bd = BigDecimal.ZERO.setScale(d)
        return bd.toPlainString()
    }

    /** `"1,234.5"` · `"-22"` 같은 문자열을 BigDecimal 로. 비었거나 숫자가 아니면 null. */
    fun parseDecimal(raw: String): BigDecimal? {
        val s = raw.trim().replace(",", "")
        if (s.isEmpty()) return null
        return try {
            BigDecimal(s)
        } catch (e: NumberFormatException) {
            null
        }
    }

    // ------------------------------------------------------------------
    // 표시하기
    // ------------------------------------------------------------------

    fun formatDateTime(
        tsMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
        locale: Locale = Locale.KOREA
    ): String {
        val fmt = SimpleDateFormat(DATE_TIME_PATTERN, locale)
        fmt.timeZone = timeZone
        return fmt.format(Date(tsMs))
    }

    /** 저장된 총중량 숫자(`"1234.5"`)를 천 단위 쉼표가 있는 표시 문자열로 (`"1,234.5"`). */
    fun displayNumber(raw: String): String {
        val d = parseDecimal(raw) ?: return raw.trim()
        val scale = d.scale().coerceAtLeast(0).coerceAtMost(WeightFormat.MAX_DECIMALS)
        return DualWeightSum.formatWeight(d, scale)
    }

    /** 기록 카드에 크게 보여 줄 총중량: `"466 kg"` (총중량이 없으면 `""`). */
    fun totalDisplay(record: MeasurementRecord): String {
        if (!record.hasTotal) return ""
        val unit = record.totalUnit.trim().ifEmpty { DEFAULT_UNIT }
        return "${displayNumber(record.totalValue)} $unit"
    }

    /** 전표 한 줄 문구: 값과 상태를 합쳐 `"346 kg (안정)"` · `"미연결"`. */
    fun scaleLine(value: String, status: String): String {
        val v = value.trim()
        val s = status.trim()
        return when {
            v.isNotEmpty() && s.isNotEmpty() -> "$v ($s)"
            v.isNotEmpty() -> v
            else -> s
        }
    }

    /** 기록 하나의 총중량 줄: `"466 kg (✓ 양쪽 안정)"` · `"---- (단위 불일치)"` · `"미연결"`. */
    fun totalLine(record: MeasurementRecord): String {
        val status = record.totalStatus.trim()
        if (!record.hasTotal) return status.ifEmpty { DualWeightSum.NO_VALUE_TEXT }
        val value = totalDisplay(record)
        return if (status.isNotEmpty()) "$value ($status)" else value
    }

    // ------------------------------------------------------------------
    // 요약 (단위가 같을 때만 BigDecimal 합산)
    // ------------------------------------------------------------------

    fun summarize(records: List<MeasurementRecord>): MeasurementSummary {
        val count = records.size
        var sum = BigDecimal.ZERO
        var maxScale = 0
        var any = false
        val units = LinkedHashSet<String>()
        for (r in records) {
            if (!r.hasTotal) continue
            val d = parseDecimal(r.totalValue) ?: continue
            any = true
            val sc = d.scale().coerceAtLeast(0)
            if (sc > maxScale) maxScale = sc
            sum = sum.add(d)
            units.add(r.totalUnit.trim().ifEmpty { DEFAULT_UNIT })
        }
        val mixed = units.size > 1
        if (count == 0) {
            return MeasurementSummary(0, null, "", false, "", "총 0건")
        }
        if (!any) {
            return MeasurementSummary(count, null, "", false, "", "총 ${count}건")
        }
        if (mixed) {
            val totalText = "합계 단위 혼합"
            return MeasurementSummary(count, null, "", true, totalText, "총 ${count}건 · $totalText")
        }
        val unit = units.first()
        val total = sum.setScale(maxScale.coerceAtMost(WeightFormat.MAX_DECIMALS), RoundingMode.HALF_UP)
        val totalText = "합계 ${DualWeightSum.formatWeight(total, total.scale().coerceAtLeast(0))} $unit"
        return MeasurementSummary(count, total, unit, false, totalText, "총 ${count}건 · $totalText")
    }

    // ------------------------------------------------------------------
    // 거르기 (전체 / 오늘 / 이번 주 + 검색)
    // ------------------------------------------------------------------

    /** 범위의 시작 시각(epoch ms). [HistoryRange.ALL] 이면 null. 주의 시작은 월요일 00:00. */
    fun rangeStartMs(
        range: HistoryRange,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long? {
        if (range == HistoryRange.ALL) return null
        val cal = Calendar.getInstance(timeZone, Locale.KOREA)
        cal.timeInMillis = nowMs
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        if (range == HistoryRange.TODAY) return cal.timeInMillis
        // 이번 주(월요일 시작)
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val daysSinceMonday = (dow - Calendar.MONDAY + 7) % 7
        return cal.timeInMillis - daysSinceMonday * 24L * 60L * 60L * 1000L
    }

    /**
     * 기록을 범위와 검색어로 거른다. 순서(최신순)는 입력 그대로 유지한다.
     * 검색어는 메모 · 저울 이름 · 중량 값 · 상태를 대소문자 구분 없이 부분 일치로 찾는다.
     */
    fun filter(
        records: List<MeasurementRecord>,
        range: HistoryRange,
        query: String,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): List<MeasurementRecord> {
        val start = rangeStartMs(range, nowMs, timeZone)
        val q = query.trim().lowercase(Locale.KOREA)
        val out = ArrayList<MeasurementRecord>()
        for (r in records) {
            if (start != null && r.tsMs < start) continue
            if (q.isNotEmpty() && !matches(r, q)) continue
            out.add(r)
        }
        return out
    }

    private fun matches(r: MeasurementRecord, lowerQuery: String): Boolean {
        val fields = listOf(
            r.memo, r.s1Label, r.s1Value, r.s1Status, r.s2Label, r.s2Value, r.s2Status,
            r.totalValue, r.totalUnit, r.totalStatus
        )
        for (f in fields) {
            if (f.lowercase(Locale.KOREA).contains(lowerQuery)) return true
        }
        return false
    }

    // ------------------------------------------------------------------
    // 공유 글 · 전표
    // ------------------------------------------------------------------

    /** Android 공유 시트(KakaoTalk·SMS·Mail)로 보낼 글. */
    fun shareText(
        record: MeasurementRecord,
        branding: BrandingSettings,
        timeZone: TimeZone = TimeZone.getDefault(),
        locale: Locale = Locale.KOREA
    ): String {
        val sb = StringBuilder()
        sb.append("[${branding.appTitle}] ${branding.ticketTitle}").append('\n')
        sb.append(formatDateTime(record.tsMs, timeZone, locale)).append('\n')
        val memo = record.memo.trim()
        if (memo.isNotEmpty()) sb.append("메모: ").append(memo).append('\n')
        val l1 = record.s1Label.ifBlank { "저울 1" }
        val l2 = record.s2Label.ifBlank { "저울 2" }
        sb.append(l1).append(": ").append(scaleLine(record.s1Value, record.s1Status).ifEmpty { "-" }).append('\n')
        sb.append(l2).append(": ").append(scaleLine(record.s2Value, record.s2Status).ifEmpty { "-" }).append('\n')
        sb.append("총중량: ").append(totalLine(record))
        if (branding.signature.isNotEmpty()) sb.append('\n').append(branding.signature)
        return sb.toString()
    }

    /**
     * 저장된 기록 하나로 A4 전표([TotalTicketData])를 다시 만든다. `기록` 탭의 `인쇄` 가 쓴다.
     * 화면에서 바로 뽑는 전표([TotalTicketData.build])와 같은 그리기([TotalTicketPrinter])를 쓴다.
     */
    fun toTicketData(
        record: MeasurementRecord,
        branding: BrandingSettings,
        timeZone: TimeZone = TimeZone.getDefault(),
        locale: Locale = Locale.KOREA
    ): TotalTicketData {
        val hasTotal = record.hasTotal
        val totalText = if (hasTotal) {
            "${displayNumber(record.totalValue)} ${record.totalUnit.trim().ifEmpty { DEFAULT_UNIT }}"
        } else {
            TotalTicketData.NO_VALUE
        }
        val note = record.totalStatus.trim().ifEmpty { if (hasTotal) "" else "총중량 없음" }
        return TotalTicketData(
            title = branding.ticketTitle,
            dateTime = formatDateTime(record.tsMs, timeZone, locale),
            scale1Label = record.s1Label,
            scale1Value = scaleLine(record.s1Value, record.s1Status),
            scale2Label = record.s2Label,
            scale2Value = scaleLine(record.s2Value, record.s2Status),
            totalLabel = TotalTicketData.TOTAL_LABEL,
            totalValue = totalText,
            totalNote = note,
            totalAvailable = hasTotal,
            footer = branding.footer
        )
    }
}
