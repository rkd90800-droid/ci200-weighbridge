package kr.jbscale.ci200weighbridge

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * v3.0.0 — 측정 기록 CSV(엑셀용) 만들기 (순수 Kotlin, Android 의존 없음).
 *
 *  - 맨 앞에 **UTF-8 BOM (`\uFEFF`)** 을 붙여 엑셀에서 한글이 깨지지 않는다.
 *  - 쉼표 · 큰따옴표 · 줄바꿈이 든 칸은 RFC 4180 방식으로 `"` 로 감싸고 `"` 는 `""` 로 두 번 적는다.
 *  - 첫 두 줄은 머리말 메타데이터(`# 앱 · 업체 · A/S 전화`, `# 내보낸 시각 · 건수`), 다음 줄이 열 이름.
 *  - 파일 쓰기·공유는 [FileShareHelper] 가 캐시 폴더에서 `FileProvider` 로 처리한다(저장소 권한 불필요).
 */
object CsvExportHelper {

    /** 엑셀이 UTF-8 한글을 바로 읽게 하는 BOM. */
    const val BOM = "\uFEFF"

    val HEADER: List<String> = listOf(
        "번호", "측정시각", "메모",
        "저울1 이름", "저울1 중량", "저울1 상태",
        "저울2 이름", "저울2 중량", "저울2 상태",
        "총중량", "단위", "총중량 상태"
    )

    /** 한 칸을 CSV 규칙에 맞게 적는다. */
    fun escape(field: String): String {
        var needsQuote = false
        for (ch in field) {
            if (ch == ',' || ch == '"' || ch == '\n' || ch == '\r') {
                needsQuote = true
                break
            }
        }
        if (!needsQuote) return field
        return "\"" + field.replace("\"", "\"\"") + "\""
    }

    /** 한 줄(쉼표로 이은 칸들). */
    fun row(cells: List<String>): String = cells.joinToString(",") { escape(it) }

    /**
     * 측정 기록 목록을 CSV 문자열로 만든다. 결과에는 맨 앞 BOM 이 포함되어 있다.
     * [records] 순서 그대로 기록하며 `번호` 는 1부터 매긴다.
     */
    fun buildCsv(
        records: List<MeasurementRecord>,
        branding: BrandingSettings,
        exportedAtMs: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        val sb = StringBuilder()
        sb.append(BOM)

        // 머리말 메타데이터 두 줄
        val meta1 = buildString {
            append("# ").append(branding.appTitle).append(" v").append(AppInfo.VERSION_NAME)
            if (branding.company.isNotBlank()) append("  |  ").append(branding.company)
            if (branding.phone.isNotBlank()) append("  |  A/S ").append(branding.phone)
        }
        val exportedAt = MeasurementRecords.formatDateTime(exportedAtMs, timeZone)
        val meta2 = "# 내보낸 시각 $exportedAt  |  ${records.size}건"
        sb.append(row(listOf(meta1))).append("\r\n")
        sb.append(row(listOf(meta2))).append("\r\n")

        // 열 이름
        sb.append(row(HEADER)).append("\r\n")

        // 행
        var no = 0
        for (r in records) {
            no++
            sb.append(
                row(
                    listOf(
                        no.toString(),
                        MeasurementRecords.formatDateTime(r.tsMs, timeZone),
                        r.memo,
                        r.s1Label,
                        r.s1Value,
                        r.s1Status,
                        r.s2Label,
                        r.s2Value,
                        r.s2Status,
                        r.totalValue,
                        r.totalUnit,
                        r.totalStatus
                    )
                )
            ).append("\r\n")
        }
        return sb.toString()
    }

    /** 내보낼 파일 이름 (예: `CI600_측정기록_20270102_163000.csv`). */
    fun fileName(nowMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        fmt.timeZone = timeZone
        return "CI600_측정기록_${fmt.format(Date(nowMs))}.csv"
    }
}
