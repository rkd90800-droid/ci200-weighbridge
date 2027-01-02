package kr.jbscale.ci200weighbridge

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * v2.2.0 — `전표 인쇄` 로 뽑는 1장짜리 중량 측정 전표의 내용(순수 Kotlin, Android 의존 없음).
 *
 * 값은 모두 [DualWeightSum] 의 합계 결과에서 그대로 가져온다 — 화면에 보이는 합계 숫자·상태와
 * 종이 전표가 어긋나지 않는다. PDF 그리기([TotalTicketPrinter])는 이 데이터만 받아 그린다.
 *
 * 예 (두 저울 모두 안정):
 *   title       = "중량 측정 전표"
 *   dateTime    = "2027-01-02 15:24:31"
 *   scale1Label = "저울 1",  scale1Value = "346 kg (안정)"
 *   scale2Label = "저울 2",  scale2Value = "1.65 kg (안정)"
 *   totalLabel  = "총중량 (합계)", totalValue = "347.65 kg", totalNote = "✓ 양쪽 안정"
 *   footer      = "CI-600 모니터"
 */
data class TotalTicketData(
    /** 전표 제목 — "중량 측정 전표" */
    val title: String,
    /** 측정 시각 — "yyyy-MM-dd HH:mm:ss" */
    val dateTime: String,
    val scale1Label: String,
    /** 예: "346 kg (안정)" · "1.65 kg (불안정)" · "미연결" · "미사용" · "과부하" */
    val scale1Value: String,
    val scale2Label: String,
    val scale2Value: String,
    /** 합계 줄 이름 — "총중량 (합계)" */
    val totalLabel: String,
    /** 합계 값 + 단위 (예: "347.65 kg") 또는 값이 없으면 "----" */
    val totalValue: String,
    /** 합계 상태 메모 — "✓ 양쪽 안정" · "일부 불안정" · "저울 2 미연결 (저울 1만)" · "단위 불일치 — 합산하지 않음" 등 */
    val totalNote: String,
    /** 합산된 총중량이 있는가 (false 면 totalValue = "----") */
    val totalAvailable: Boolean,
    /** 아래 여백 표시 — "CI-600 모니터" */
    val footer: String
) {
    companion object {
        const val TITLE = "중량 측정 전표"
        const val TOTAL_LABEL = "총중량 (합계)"
        const val FOOTER = "CI-600 모니터"
        const val NO_VALUE = DualWeightSum.NO_VALUE_TEXT
        const val DATE_TIME_PATTERN = "yyyy-MM-dd HH:mm:ss"

        const val TEXT_STABLE = "안정"
        const val TEXT_UNSTABLE = "불안정"
        const val NOTE_UNIT_MISMATCH = "단위 불일치 — 합산하지 않음"

        /**
         * 두 저울의 현재 읽기로 전표 내용을 만든다.
         *
         * - 합계·상태 판정은 화면과 똑같은 [DualWeightSum.compute] 를 그대로 쓴다.
         * - 저울 한 대의 줄은 그 저울의 몫([SumResult.scale1]/[SumResult.scale2])을 쓰고,
         *   유효한 저울이면 상태를 괄호로 붙인다: `346 kg (안정)` · `1.65 kg (불안정)`.
         *   유효하지 않으면 그대로 `미연결` · `미사용` · `대기` · `과부하` · `오류`.
         * - 합계가 없으면(단위 불일치·과부하·오류·연결 대기) `totalValue = "----"`, `totalAvailable = false`.
         * - [timestampMs] 는 millis epoch, [timeZone] 은 기본적으로 기기 시간대(Asia/Seoul).
         * - v3.0.0: [ticketTitle] · [footer] 는 설정의 업체 브랜딩([BrandingSettings])에서 온다.
         *   기본값은 기존 전표와 같아(v2.2.0 테스트·동작 유지) 브랜딩을 안 넘기면 그대로다.
         */
        fun build(
            label1: String,
            r1: ScaleReading,
            label2: String,
            r2: ScaleReading,
            timestampMs: Long,
            timeZone: TimeZone = TimeZone.getDefault(),
            locale: Locale = Locale.KOREA,
            ticketTitle: String = TITLE,
            footer: String = FOOTER
        ): TotalTicketData {
            val result = DualWeightSum.compute(label1, r1, label2, r2)
            val total = result.total
            val note = if (total == null && result.status == SumStatus.UNIT_MISMATCH) {
                NOTE_UNIT_MISMATCH
            } else {
                result.pillText
            }
            return TotalTicketData(
                title = ticketTitle.trim().ifEmpty { TITLE },
                dateTime = formatDateTime(timestampMs, timeZone, locale),
                scale1Label = label1,
                scale1Value = describeScale(r1, result.scale1),
                scale2Label = label2,
                scale2Value = describeScale(r2, result.scale2),
                totalLabel = TOTAL_LABEL,
                totalValue = if (total != null) "${result.totalText} ${result.unit}" else NO_VALUE,
                totalNote = note,
                totalAvailable = total != null,
                footer = footer
            )
        }

        /** 전표 한 줄의 값: 유효한 저울이면 `346 kg (안정)`, 아니면 `미연결` 등 사유 그대로. */
        fun describeScale(reading: ScaleReading, contribution: ScaleContribution): String {
            if (contribution.weight == null) return contribution.text
            return when (reading.status.trim().uppercase(Locale.US)) {
                "ST" -> "${contribution.text} ($TEXT_STABLE)"
                "US" -> "${contribution.text} ($TEXT_UNSTABLE)"
                else -> contribution.text
            }
        }

        /** 측정 시각을 "yyyy-MM-dd HH:mm:ss" 로 찍는다. */
        fun formatDateTime(
            timestampMs: Long,
            timeZone: TimeZone = TimeZone.getDefault(),
            locale: Locale = Locale.KOREA
        ): String {
            val fmt = SimpleDateFormat(DATE_TIME_PATTERN, locale)
            fmt.timeZone = timeZone
            return fmt.format(Date(timestampMs))
        }
    }
}
