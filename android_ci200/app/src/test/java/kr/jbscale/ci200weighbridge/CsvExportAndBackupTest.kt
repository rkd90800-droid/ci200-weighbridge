package kr.jbscale.ci200weighbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigDecimal
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/**
 * v3.0.0 — CSV 내보내기 · 측정 기록 요약/필터 · 업체 브랜딩 · 설정 JSON 백업/복원 · 관리자 PIN 규칙 JVM 단위 테스트.
 *
 *  - CSV: UTF-8 BOM · 머리말 메타데이터 · 쉼표/따옴표/줄바꿈 이스케이프 · 한글 그대로
 *  - 요약: 단위가 같을 때만 BigDecimal 로 정확히 합산(0.1 + 0.2 = 0.3), 섞이면 합산 거부
 *  - 필터: 전체 / 오늘 / 이번 주(월요일 시작) + 검색어
 *  - 기록: 화면 총중량 카드와 같은 DualWeightSum 결과로 만들어지고, 전표/공유 글이 브랜딩을 따른다
 *  - JSON 백업: `"app": "CI-600 Monitor"` · `"version": "3.0.0"` · 비어 있지 않은 설정만 · 왕복 동일
 *  - JSON 복원: 깨진 JSON · 다른 앱 · 잘못된 값 거절, 허용 키만 가져오기, PIN 값 다듬기
 */
class CsvExportAndBackupTest {

    private val kst: TimeZone = TimeZone.getTimeZone("Asia/Seoul")

    private fun ts(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int): Long {
        val c = GregorianCalendar(kst, Locale.KOREA)
        c.clear()
        c.set(y, mo - 1, d, h, mi, s)
        return c.timeInMillis
    }

    private fun bd(s: String) = BigDecimal(s)

    private fun reading(
        enabled: Boolean = true,
        connected: Boolean = true,
        status: String = "ST",
        unit: String = "kg",
        weight: String? = "0",
        decimals: Int = 0
    ): ScaleReading = ScaleReading(
        enabled = enabled,
        connected = connected,
        status = status,
        unit = unit,
        weight = weight?.let { bd(it) },
        decimals = decimals
    )

    private fun rec(
        tsMs: Long = 0L,
        memo: String = "",
        s1Label: String = "저울 1",
        s1Value: String = "346 kg",
        s1Status: String = "안정",
        s2Label: String = "저울 2",
        s2Value: String = "120 kg",
        s2Status: String = "안정",
        totalValue: String = "466",
        totalUnit: String = "kg",
        totalStatus: String = "✓ 양쪽 안정"
    ) = MeasurementRecord(
        id = 0L, tsMs = tsMs, memo = memo,
        s1Label = s1Label, s1Value = s1Value, s1Status = s1Status,
        s2Label = s2Label, s2Value = s2Value, s2Status = s2Status,
        totalValue = totalValue, totalUnit = totalUnit, totalStatus = totalStatus
    )

    /** 테스트용 최소 CSV 한 줄 파서(RFC 4180 큰따옴표 규칙). */
    private fun parseCsvLine(line: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var i = 0
        var inQuotes = false
        while (i < line.length) {
            val c = line[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length && line[i + 1] == '"') {
                        sb.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    sb.append(c)
                }
            } else {
                when (c) {
                    '"' -> inQuotes = true
                    ',' -> {
                        out.add(sb.toString())
                        sb.setLength(0)
                    }
                    else -> sb.append(c)
                }
            }
            i++
        }
        out.add(sb.toString())
        return out
    }

    // ------------------------------------------------------------------
    // 앱 정보
    // ------------------------------------------------------------------

    @Test
    fun appInfoMatchesReleaseVersion() {
        assertEquals("3.0.0", AppInfo.VERSION_NAME)
        assertEquals(14, AppInfo.VERSION_CODE)
        assertEquals("CI-600 Monitor", AppInfo.BACKUP_APP_NAME)
        assertEquals(AppInfo.BACKUP_APP_NAME, SettingsBackupCodec.APP_NAME)
    }

    // ------------------------------------------------------------------
    // CSV
    // ------------------------------------------------------------------

    @Test
    fun csvStartsWithUtf8BomAndMetadataHeader() {
        val records = listOf(
            rec(
                tsMs = ts(2027, 1, 2, 15, 24, 31),
                memo = "3번 창고",
                s1Value = "346 kg", s1Status = "안정",
                s2Value = "1.65 kg", s2Status = "안정",
                totalValue = "347.65", totalUnit = "kg", totalStatus = "✓ 양쪽 안정"
            )
        )
        val csv = CsvExportHelper.buildCsv(records, BrandingSettings(), ts(2027, 1, 2, 16, 30, 0), kst)

        // UTF-8 BOM 이 맨 앞에 정확히 한 번
        assertTrue(csv.startsWith("\uFEFF"))
        assertFalse("BOM 은 맨 앞 한 번만", csv.substring(1).startsWith("\uFEFF"))
        assertTrue(csv.endsWith("\r\n"))

        val lines = csv.removePrefix("\uFEFF").split("\r\n").filter { it.isNotEmpty() }
        assertEquals(4, lines.size) // 메타 2줄 + 열 이름 + 기록 1줄

        // 머리말 메타데이터(앱 · 업체 · A/S 전화, 내보낸 시각 · 건수)
        assertTrue(lines[0].contains("CI-600 모니터 v3.0.0"))
        assertTrue(lines[0].contains("전자저울 전북총판"))
        assertTrue(lines[0].contains("A/S 010-8555-5033"))
        assertTrue(lines[1].contains("2027-01-02 16:30:00"))
        assertTrue(lines[1].contains("1건"))

        // 열 이름
        assertEquals(CsvExportHelper.HEADER, parseCsvLine(lines[2]))

        // 값
        val row = parseCsvLine(lines[3])
        assertEquals(12, row.size)
        assertEquals("1", row[0])
        assertEquals("2027-01-02 15:24:31", row[1])
        assertEquals("3번 창고", row[2])
        assertEquals("저울 1", row[3])
        assertEquals("346 kg", row[4])
        assertEquals("안정", row[5])
        assertEquals("저울 2", row[6])
        assertEquals("1.65 kg", row[7])
        assertEquals("안정", row[8])
        assertEquals("347.65", row[9])
        assertEquals("kg", row[10])
        assertEquals("✓ 양쪽 안정", row[11])
    }

    @Test
    fun csvEscapesCommasQuotesAndNewlines() {
        assertEquals("그냥 글자", CsvExportHelper.escape("그냥 글자"))
        assertEquals("한글 346 kg", CsvExportHelper.escape("한글 346 kg"))
        assertEquals("\"3번 창고, 상차\"", CsvExportHelper.escape("3번 창고, 상차"))
        assertEquals("\"그는 \"\"안녕\"\" 이라 했다\"", CsvExportHelper.escape("그는 \"안녕\" 이라 했다"))
        assertEquals("\"줄1\n줄2\"", CsvExportHelper.escape("줄1\n줄2"))
        assertEquals("\"줄1\r\n줄2\"", CsvExportHelper.escape("줄1\r\n줄2"))
        assertEquals("", CsvExportHelper.escape(""))
    }

    @Test
    fun csvQuotedMemoSurvivesRowParsing() {
        val memo = "3번 창고, \"긴급\" 상차"
        val csv = CsvExportHelper.buildCsv(
            listOf(rec(tsMs = ts(2027, 1, 2, 9, 5, 7), memo = memo)),
            BrandingSettings(), ts(2027, 1, 2, 16, 30, 0), kst
        )
        val lines = csv.removePrefix("\uFEFF").split("\r\n").filter { it.isNotEmpty() }
        // 원문에 쉼표·따옴표가 있어도 한 줄 · 한 칸으로 돌아온다
        assertTrue(lines[3].contains("\"3번 창고, \"\"긴급\"\" 상차\""))
        val row = parseCsvLine(lines[3])
        assertEquals(12, row.size)
        assertEquals(memo, row[2])
        // 메모가 비어 있으면 빈 칸
        val csv2 = CsvExportHelper.buildCsv(listOf(rec(tsMs = 0L, memo = "")), BrandingSettings(), 0L, kst)
        val row2 = parseCsvLine(csv2.removePrefix("\uFEFF").split("\r\n").filter { it.isNotEmpty() }[3])
        assertEquals("", row2[2])
    }

    @Test
    fun csvFileNameHasTimestamp() {
        assertEquals("CI600_측정기록_20270102_163000.csv", CsvExportHelper.fileName(ts(2027, 1, 2, 16, 30, 0), kst))
    }

    // ------------------------------------------------------------------
    // 요약 (BigDecimal · 단위 안전)
    // ------------------------------------------------------------------

    @Test
    fun summarySumsWithBigDecimalOnlyWhenUnitsMatch() {
        // 0.1 + 0.2 = 0.3 (부동소수점 오차 없음)
        val s1 = MeasurementRecords.summarize(
            listOf(rec(totalValue = "0.1", totalUnit = "kg"), rec(totalValue = "0.2", totalUnit = "kg"))
        )
        assertEquals(2, s1.count)
        assertNotNull(s1.total)
        assertEquals(0, s1.total!!.compareTo(bd("0.3")))
        assertFalse(s1.hasMixedUnits)
        assertEquals("kg", s1.unit)
        assertEquals("합계 0.3 kg", s1.totalText)
        assertEquals("총 2건 · 합계 0.3 kg", s1.line)

        // 천 단위 쉼표가 든 값도 숫자로 읽고, 소수 자리는 가장 많은 자리에 맞춘다
        val s2 = MeasurementRecords.summarize(
            listOf(rec(totalValue = "1,234.5"), rec(totalValue = "0.5"), rec(totalValue = "0.1"))
        )
        assertEquals(0, s2.total!!.compareTo(bd("1235.1")))
        assertEquals("총 3건 · 합계 1,235.1 kg", s2.line)

        // 총중량이 없는 기록은 건수에만 들고 합계에서 빠진다
        val s3 = MeasurementRecords.summarize(
            listOf(rec(totalValue = "346", totalUnit = "kg"), rec(totalValue = "", totalStatus = "단위 불일치"))
        )
        assertEquals(2, s3.count)
        assertEquals("총 2건 · 합계 346 kg", s3.line)
    }

    @Test
    fun summaryRefusesMixedUnitsAndHandlesEmpty() {
        val mixed = MeasurementRecords.summarize(
            listOf(rec(totalValue = "346", totalUnit = "kg"), rec(totalValue = "5000", totalUnit = "g"))
        )
        assertTrue(mixed.hasMixedUnits)
        assertNull(mixed.total)
        assertEquals("합계 단위 혼합", mixed.totalText)
        assertEquals("총 2건 · 합계 단위 혼합", mixed.line)

        val noTotal = MeasurementRecords.summarize(listOf(rec(totalValue = "", totalStatus = "과부하")))
        assertEquals(1, noTotal.count)
        assertNull(noTotal.total)
        assertEquals("총 1건", noTotal.line)

        val empty = MeasurementRecords.summarize(emptyList())
        assertEquals(0, empty.count)
        assertNull(empty.total)
        assertEquals("총 0건", empty.line)

        // 숫자가 아닌 총중량 문자열은 합계에서 조용히 빠진다
        val junk = MeasurementRecords.summarize(listOf(rec(totalValue = "----")))
        assertNull(junk.total)
        assertEquals("총 1건", junk.line)
    }

    // ------------------------------------------------------------------
    // 필터 (전체 · 오늘 · 이번 주 + 검색)
    // ------------------------------------------------------------------

    @Test
    fun filterByRangeTodayWeekAll() {
        val now = ts(2027, 1, 2, 16, 0, 0) // 2027-01-02(토)
        val today = rec(tsMs = ts(2027, 1, 2, 9, 0, 0), memo = "오늘 아침")
        val yesterday = rec(tsMs = ts(2027, 1, 1, 23, 59, 59), memo = "어제 밤")
        val monday = rec(tsMs = ts(2026, 12, 28, 0, 0, 0), memo = "이번 주 월요일")
        val lastWeek = rec(tsMs = ts(2026, 12, 27, 23, 59, 59), memo = "지난 주 일요일")
        val all = listOf(today, yesterday, monday, lastWeek)

        // 이번 주 시작은 월요일 00:00
        assertEquals(ts(2027, 1, 2, 0, 0, 0), MeasurementRecords.rangeStartMs(HistoryRange.TODAY, now, kst))
        assertEquals(ts(2026, 12, 28, 0, 0, 0), MeasurementRecords.rangeStartMs(HistoryRange.WEEK, now, kst))
        assertNull(MeasurementRecords.rangeStartMs(HistoryRange.ALL, now, kst))

        assertEquals(4, MeasurementRecords.filter(all, HistoryRange.ALL, "", now, kst).size)
        assertEquals(listOf(today), MeasurementRecords.filter(all, HistoryRange.TODAY, "", now, kst))
        assertEquals(listOf(today, yesterday, monday), MeasurementRecords.filter(all, HistoryRange.WEEK, "", now, kst))
    }

    @Test
    fun filterByQueryMatchesMemoLabelsValuesAndStatus() {
        val now = ts(2027, 1, 2, 16, 0, 0)
        val a = rec(tsMs = ts(2027, 1, 2, 10, 0, 0), memo = "3번 창고 상차", s1Value = "346 kg", totalValue = "466")
        val b = rec(tsMs = ts(2027, 1, 2, 11, 0, 0), memo = "납품", s1Label = "1호 저울", s1Value = "1200 kg", totalValue = "1200", totalStatus = "저울 2 미연결 (저울 1만)")
        val c = rec(tsMs = ts(2027, 1, 1, 12, 0, 0), memo = "정산", s1Status = "불안정", totalValue = "500", totalStatus = "일부 불안정")
        val all = listOf(a, b, c)

        // 메모로 찾기(한글)
        assertEquals(listOf(a), MeasurementRecords.filter(all, HistoryRange.ALL, "3번", now, kst))
        // 저울 이름으로 찾기
        assertEquals(listOf(b), MeasurementRecords.filter(all, HistoryRange.ALL, "1호", now, kst))
        // 중량 값으로 찾기
        assertEquals(listOf(a), MeasurementRecords.filter(all, HistoryRange.ALL, "466", now, kst))
        // 상태로 찾기
        assertEquals(listOf(b), MeasurementRecords.filter(all, HistoryRange.ALL, "미연결", now, kst))
        assertEquals(listOf(c), MeasurementRecords.filter(all, HistoryRange.ALL, "불안정", now, kst))
        // 범위 + 검색 함께: 어제 기록은 오늘 범위에서 빠진다
        assertEquals(listOf(c), MeasurementRecords.filter(all, HistoryRange.ALL, "정산", now, kst))
        assertTrue(MeasurementRecords.filter(all, HistoryRange.TODAY, "정산", now, kst).isEmpty())
        // 없는 말은 빈 목록
        assertTrue(MeasurementRecords.filter(all, HistoryRange.ALL, "없는말", now, kst).isEmpty())
    }

    // ------------------------------------------------------------------
    // 브랜딩
    // ------------------------------------------------------------------

    @Test
    fun brandingDefaultsAndFooter() {
        val d = BrandingSettings.from(emptyMap())
        assertEquals("CI-600 모니터", d.appTitle)
        assertEquals("전자저울 전북총판", d.company)
        assertEquals("010-8555-5033", d.phone)
        assertEquals("중량 측정 전표", d.ticketTitle)
        assertEquals("전자저울 전북총판  |  A/S 010-8555-5033", d.footer)
        assertEquals("CI-600 모니터 · 전자저울 전북총판 · A/S 010-8555-5033", d.signature)

        // 다른 거래처 납품: 상호 · 전화 · 제목을 바꾸면 바로 반영
        val custom = BrandingSettings.from(
            mapOf(
                BrandingSettings.KEY_APP_TITLE to "경남 저울",
                BrandingSettings.KEY_COMPANY to "대한계기",
                BrandingSettings.KEY_PHONE to "010-1111-2222",
                BrandingSettings.KEY_TICKET_TITLE to "계량 전표"
            )
        )
        assertEquals("경남 저울", custom.appTitle)
        assertEquals("대한계기  |  A/S 010-1111-2222", custom.footer)
        assertEquals("경남 저울 · 대한계기 · A/S 010-1111-2222", custom.signature)

        // 비어 있는 상호·전화는 꼬리말이 자연스럽게 줄어든다
        assertEquals("대한계기", BrandingSettings(company = "대한계기", phone = "").footer)
        assertEquals("A/S 010-1111-2222", BrandingSettings(company = "", phone = "010-1111-2222").footer)
        assertEquals("X", BrandingSettings(appTitle = "X", company = "", phone = "").footer)

        // 앱 제목 · 전표 제목은 비면 기본값으로 되돌아간다
        val blank = BrandingSettings.from(
            mapOf(BrandingSettings.KEY_APP_TITLE to "   ", BrandingSettings.KEY_TICKET_TITLE to "")
        )
        assertEquals("CI-600 모니터", blank.appTitle)
        assertEquals("중량 측정 전표", blank.ticketTitle)
    }

    // ------------------------------------------------------------------
    // 측정 기록 만들기 · 전표 · 공유 글
    // ------------------------------------------------------------------

    @Test
    fun recordBuiltFromReadingsMatchesTotalCard() {
        val both = MeasurementRecords.fromReadings(
            "저울 1", reading(weight = "346", decimals = 0),
            "저울 2", reading(weight = "1.65", decimals = 2),
            ts(2027, 1, 2, 15, 24, 31), "  3번 창고  "
        )
        assertEquals("3번 창고", both.memo)
        assertEquals("저울 1", both.s1Label)
        assertEquals("346 kg", both.s1Value)
        assertEquals("안정", both.s1Status)
        assertEquals("저울 2", both.s2Label)
        assertEquals("1.65 kg", both.s2Value)
        assertEquals("안정", both.s2Status)
        assertEquals("347.65", both.totalValue)
        assertEquals("kg", both.totalUnit)
        assertEquals("✓ 양쪽 안정", both.totalStatus)
        assertTrue(both.hasTotal)

        // 한 대 미연결 → 있는 저울만 합산하고 사유를 남긴다
        val one = MeasurementRecords.fromReadings(
            "저울 1", reading(weight = "216"),
            "저울 2", reading(connected = false, status = "", weight = null),
            ts(2027, 1, 2, 9, 5, 7)
        )
        assertEquals("", one.s2Value)
        assertEquals("미연결", one.s2Status)
        assertEquals("216", one.totalValue)
        assertEquals("저울 2 미연결 (저울 1만)", one.totalStatus)

        // 과부하 → 값 없이 사유만, 합계 없음
        val ol = MeasurementRecords.fromReadings(
            "저울 1", reading(status = "OL", weight = null),
            "저울 2", reading(connected = false, status = "", weight = null),
            ts(2027, 1, 2, 9, 5, 7)
        )
        assertEquals("", ol.s1Value)
        assertEquals("과부하", ol.s1Status)
        assertEquals("", ol.totalValue)
        assertEquals("과부하", ol.totalStatus)

        // 한 대가 불안정(US) 이면 두 대 모두 유효하므로 합계는 나오고 상태만 `일부 불안정`
        val unstable = MeasurementRecords.fromReadings(
            "저울 1", reading(status = "US", weight = "100.5", decimals = 1),
            "저울 2", reading(weight = "50"),
            ts(2027, 1, 2, 9, 5, 7)
        )
        assertEquals("100.5 kg", unstable.s1Value)
        assertEquals("불안정", unstable.s1Status)
        assertEquals("50 kg", unstable.s2Value)
        assertEquals("안정", unstable.s2Status)
        assertEquals("150.5", unstable.totalValue)
        assertEquals("일부 불안정", unstable.totalStatus)

        // 단위 불일치 → 합산하지 않지만 각 저울 값은 남는다
        val mismatched = MeasurementRecords.fromReadings(
            "저울 1", reading(weight = "1000", unit = "kg"),
            "저울 2", reading(weight = "500", unit = "g"),
            ts(2027, 1, 2, 9, 5, 7)
        )
        assertEquals("", mismatched.totalValue)
        assertEquals("단위 불일치", mismatched.totalStatus)
        assertEquals("1000 kg", mismatched.s1Value)
        assertEquals("500 g", mismatched.s2Value)
    }

    @Test
    fun recordToTicketDataUsesBranding() {
        val record = MeasurementRecord(
            tsMs = ts(2027, 1, 2, 15, 24, 31),
            memo = "3번 창고",
            s1Label = "저울 1", s1Value = "346 kg", s1Status = "안정",
            s2Label = "저울 2", s2Value = "1.65 kg", s2Status = "안정",
            totalValue = "347.65", totalUnit = "kg", totalStatus = "✓ 양쪽 안정"
        )
        val brand = BrandingSettings(
            appTitle = "경남 저울", company = "대한계기", phone = "010-1111-2222", ticketTitle = "계량 전표"
        )
        val t = MeasurementRecords.toTicketData(record, brand, kst, Locale.KOREA)
        assertEquals("계량 전표", t.title)
        assertEquals("2027-01-02 15:24:31", t.dateTime)
        assertEquals("저울 1", t.scale1Label)
        assertEquals("346 kg (안정)", t.scale1Value)
        assertEquals("저울 2", t.scale2Label)
        assertEquals("1.65 kg (안정)", t.scale2Value)
        assertEquals("총중량 (합계)", t.totalLabel)
        assertEquals("347.65 kg", t.totalValue)
        assertEquals("✓ 양쪽 안정", t.totalNote)
        assertTrue(t.totalAvailable)
        assertEquals("대한계기  |  A/S 010-1111-2222", t.footer)

        // 기본 브랜딩이면 기존 v2.2.0 전표와 같은 제목 · 꼬리말
        val d = MeasurementRecords.toTicketData(record, BrandingSettings(), kst, Locale.KOREA)
        assertEquals("중량 측정 전표", d.title)
        assertEquals("전자저울 전북총판  |  A/S 010-8555-5033", d.footer)

        // 합계 없는 기록은 ---- 와 사유
        val noTotal = record.copy(totalValue = "", totalStatus = "단위 불일치")
        val t2 = MeasurementRecords.toTicketData(noTotal, brand, kst, Locale.KOREA)
        assertFalse(t2.totalAvailable)
        assertEquals("----", t2.totalValue)
        assertEquals("단위 불일치", t2.totalNote)
        assertEquals("346 kg (안정)", t2.scale1Value)
    }

    @Test
    fun shareTextContainsBrandAndValues() {
        val record = MeasurementRecord(
            tsMs = ts(2027, 1, 2, 15, 24, 31),
            memo = "3번 창고",
            s1Label = "저울 1", s1Value = "346 kg", s1Status = "안정",
            s2Label = "저울 2", s2Value = "1.65 kg", s2Status = "안정",
            totalValue = "347.65", totalUnit = "kg", totalStatus = "✓ 양쪽 안정"
        )
        val text = MeasurementRecords.shareText(record, BrandingSettings(), kst, Locale.KOREA)
        assertTrue(text.startsWith("[CI-600 모니터] 중량 측정 전표"))
        assertTrue(text.contains("2027-01-02 15:24:31"))
        assertTrue(text.contains("메모: 3번 창고"))
        assertTrue(text.contains("저울 1: 346 kg (안정)"))
        assertTrue(text.contains("저울 2: 1.65 kg (안정)"))
        assertTrue(text.contains("총중량: 347.65 kg (✓ 양쪽 안정)"))
        assertTrue(text.contains("CI-600 모니터 · 전자저울 전북총판 · A/S 010-8555-5033"))

        // 메모가 없으면 메모 줄을 넣지 않는다 · 다른 브랜딩이면 그 이름이 들어간다
        val custom = BrandingSettings(appTitle = "경남 저울", company = "대한계기", phone = "010-1111-2222", ticketTitle = "계량 전표")
        val text2 = MeasurementRecords.shareText(record.copy(memo = ""), custom, kst, Locale.KOREA)
        assertFalse(text2.contains("메모:"))
        assertTrue(text2.startsWith("[경남 저울] 계량 전표"))
        assertTrue(text2.contains("A/S 010-1111-2222"))

        // 한 대 미연결 기록
        val one = MeasurementRecords.shareText(
            record.copy(s2Value = "", s2Status = "미연결", totalValue = "216", totalStatus = "저울 2 미연결 (저울 1만)"),
            BrandingSettings(), kst, Locale.KOREA
        )
        assertTrue(one.contains("저울 2: 미연결"))
        assertTrue(one.contains("총중량: 216 kg (저울 2 미연결 (저울 1만))"))
    }

    // ------------------------------------------------------------------
    // 설정 JSON 백업 / 복원
    // ------------------------------------------------------------------

    @Test
    fun jsonBackupEncodesNonEmptySettingsWithSchema() {
        val settings = mapOf(
            "brand_app_title" to "CI-600 모니터",
            "brand_phone" to "010-8555-5033",
            "empty_setting" to "",
            "quote" to "그는 \"안녕\" 이라 했다\n다음 줄"
        )
        val json = SettingsBackupCodec.encode(settings, version = "3.0.0", exportedAtMs = ts(2027, 1, 2, 16, 40, 0), timeZone = kst)
        assertTrue(json.contains("\"app\": \"CI-600 Monitor\""))
        assertTrue(json.contains("\"version\": \"3.0.0\""))
        assertTrue(json.contains("\"exported_at\": \"2027-01-02 16:40:00\""))
        assertTrue(json.contains("\"brand_app_title\": \"CI-600 모니터\""))
        assertTrue(json.contains("\"brand_phone\": \"010-8555-5033\""))
        assertFalse("빈 설정은 내보내지 않는다", json.contains("\"empty_setting\""))
        assertTrue(json.contains("\\\"안녕\\\""))
        assertTrue(json.contains("\\n"))
        // 키 이름 순 정렬
        assertTrue(json.indexOf("brand_app_title") < json.indexOf("brand_phone"))
        assertTrue(json.indexOf("brand_phone") < json.indexOf("quote"))
    }

    @Test
    fun jsonBackupRoundTripKeepsEveryValue() {
        val settings = linkedMapOf(
            "brand_app_title" to "CI-600 모니터",
            "brand_company" to "전자저울 전북총판",
            "admin_pin_code" to "0420",
            "admin_pin_enabled" to "1",
            "quote_and_backslash" to "a\"b\\c",
            "multi_line" to "줄1\n줄2\r\n탭\t끝",
            "control" to "\u0001\u001f",
            "space_value" to " "
        )
        val json = SettingsBackupCodec.encode(settings, version = AppInfo.VERSION_NAME, exportedAtMs = 0L, timeZone = kst)
        val back = SettingsBackupCodec.decode(json)
        assertEquals("CI-600 Monitor", back.app)
        assertEquals("3.0.0", back.version)
        assertEquals("1970-01-01 09:00:00", back.exportedAt)
        assertEquals(settings, back.settings)
        assertTrue(SettingsBackupCodec.isValid(json))
    }

    @Test
    fun jsonBackupRestoresOnlyAllowedKeys() {
        val json = SettingsBackupCodec.encode(
            mapOf("brand_app_title" to "X", "unknown_key" to "1", "s1_label" to "저울 1")
        )
        val back = SettingsBackupCodec.decode(json, setOf("brand_app_title", "s1_label"))
        assertEquals(setOf("brand_app_title", "s1_label"), back.settings.keys)
        assertEquals("저울 1", back.settings["s1_label"])
        // 허용 목록 없이는 모두 읽는다
        assertEquals(3, SettingsBackupCodec.decode(json).settings.size)
    }

    @Test
    fun jsonBackupAcceptsBomPrimitiveValuesAndWhitespace() {
        val json = SettingsBackupCodec.encode(mapOf("brand_company" to "전자저울 전북총판"))
        assertEquals("전자저울 전북총판", SettingsBackupCodec.decode("\uFEFF" + json).settings["brand_company"])

        // 숫자 · 참/거짓 값도 문자열 설정으로 받아 준다 (관대한 복원)
        val mixed = "{\"app\":\"CI-600 Monitor\",\"settings\":{\"poll_interval_ms\":500,\"command_mode_poll\":true,\"s1_label\":\"저울 1\",\"s2_sp1_value\":null}}"
        val back = SettingsBackupCodec.decode(mixed)
        assertEquals("500", back.settings["poll_interval_ms"])
        assertEquals("true", back.settings["command_mode_poll"])
        assertEquals("저울 1", back.settings["s1_label"])
        assertFalse("null 설정은 건너뛴다", back.settings.containsKey("s2_sp1_value"))
        assertTrue(SettingsBackupCodec.isValid(mixed))
    }

    @Test
    fun jsonBackupSanitizesAdminPinValues() {
        val json = "{\"app\":\"CI-600 Monitor\",\"version\":\"3.0.0\",\"settings\":{\"admin_pin_code\":\"12ab\",\"admin_pin_enabled\":\"true\",\"brand_app_title\":\"X\"}}"
        val back = SettingsBackupCodec.decode(json)
        assertFalse("4자리 숫자가 아닌 PIN 은 버린다", back.settings.containsKey("admin_pin_code"))
        assertEquals("1", back.settings["admin_pin_enabled"])
        assertEquals("X", back.settings["brand_app_title"])

        val ok = SettingsBackupCodec.decode("{\"app\":\"CI-600 Monitor\",\"settings\":{\"admin_pin_code\":\"0420\",\"admin_pin_enabled\":\"no\"}}")
        assertEquals("0420", ok.settings["admin_pin_code"])
        assertEquals("0", ok.settings["admin_pin_enabled"])
    }

    @Test
    fun jsonBackupRejectsInvalidInput() {
        val bad = listOf(
            "" to "빈 파일",
            "   \n\t " to "공백뿐",
            "\uFEFF   " to "BOM+공백",
            "[]" to "최상위 배열",
            "\"text\"" to "최상위 문자열",
            "{" to "잘린 객체",
            "{\"app\":\"CI-600 Monitor\",\"settings\":{\"a\":\"1\"}" to "닫히지 않음",
            "{\"app\":\"CI-600 Monitor\",\"settings\":{\"a\":\"1\"}} extra" to "끝에 쓰레기",
            "{\"app\":\"CI-600 Monitor\",\"settings\":{\"a\":\"1\",}}" to "마지막 쉼표",
            "{\"app\":\"Other App\",\"settings\":{\"a\":\"1\"}}" to "다른 앱",
            "{\"settings\":{\"a\":\"1\"}}" to "app 없음",
            "{\"app\":\"CI-600 Monitor\"}" to "settings 없음",
            "{\"app\":\"CI-600 Monitor\",\"settings\":[]}" to "settings 가 배열",
            "{\"app\":\"CI-600 Monitor\",\"settings\":\"x\"}" to "settings 가 문자열",
            "{\"app\":\"CI-600 Monitor\",\"settings\":{\"a\":{\"nested\":\"1\"}}}" to "중첩 객체 값",
            "{\"app\":\"CI-600 Monitor\",\"settings\":{\"a\":[1,2]}}" to "배열 값",
            "{\"app\":\"CI-600 Monitor\",\"settings\":{\"a\":\"잘못된 \\x 이스케이프\"}}" to "잘못된 이스케이프",
            "{\"app\":\"CI-600 Monitor\",\"settings\":{\"a\":\"닫히지 않은 문자열}}" to "닫히지 않은 문자열",
            "{\"app\":\"CI-600 Monitor\",\"settings\":{\"a\":01}}" to "잘못된 숫자",
            "{\"app\":\"CI-600 Monitor\",\"settings\":{app:\"x\"}}" to "따옴표 없는 키",
            "{\"app\":\"CI-600 Monitor\",\"settings\":{\"a\":\"1\",\"a\":}}" to "값 없는 키"
        )
        for ((json, why) in bad) {
            try {
                val back = SettingsBackupCodec.decode(json)
                fail("잘못된 JSON 인데 통과했다 ($why): $back")
            } catch (e: BackupFormatException) {
                // 기대한 거절
                assertTrue("메시지가 비어 있으면 안 된다 ($why)", e.message?.isNotBlank() == true)
            } catch (e: Exception) {
                fail("BackupFormatException 이 아니라 ${e.javaClass.simpleName} 가 났다 ($why): ${e.message}")
            }
            assertFalse("isValid 는 false ($why)", SettingsBackupCodec.isValid(json))
        }
    }

    @Test
    fun jsonBackupRejectsOversizedOrDeeplyNestedInput() {
        // 크기 제한
        val huge = SettingsBackupCodec.encode(mapOf("big" to "x".repeat(SettingsBackupCodec.MAX_JSON_CHARS)))
        try {
            SettingsBackupCodec.decode(huge)
            fail("크기 제한을 넘은 파일이 통과했다")
        } catch (e: BackupFormatException) {
            // ok
        }
        // 중첩 깊이 제한
        val deep = "{\"app\":\"CI-600 Monitor\",\"settings\":{\"a\":" + "[".repeat(80) + "]".repeat(80) + "}}"
        try {
            SettingsBackupCodec.decode(deep)
            fail("너무 깊은 중첩이 통과했다")
        } catch (e: BackupFormatException) {
            // ok
        }
    }

    // ------------------------------------------------------------------
    // 관리자 PIN 규칙
    // ------------------------------------------------------------------

    @Test
    fun adminPinRules() {
        assertTrue(AdminPin.isValid("0420"))
        assertFalse(AdminPin.isValid("042"))
        assertFalse(AdminPin.isValid("04200"))
        assertFalse(AdminPin.isValid("04a0"))
        assertFalse(AdminPin.isValid(""))
        assertFalse(AdminPin.isValid("    "))

        assertFalse(AdminPin.isLocked("0", "0420"))
        assertTrue(AdminPin.isLocked("1", "0420"))
        assertFalse("PIN 코드가 없으면 잠그지 않는다(사용자 갇힘 방지)", AdminPin.isLocked("1", ""))
        assertFalse(AdminPin.isLocked("1", "12"))
        assertFalse(AdminPin.isLocked(null, null))
    }
}
