package kr.jbscale.ci200weighbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/**
 * v2.2.0 전표 인쇄 — TotalTicketData(순수 Kotlin) 내용 테스트:
 * 두 저울 연결 · 한 대 미연결 · 음수 합계 · 단위 불일치 · 과부하/불안정/미사용 · 시각 표기.
 */
class TotalTicketTest {

    private val kst: TimeZone = TimeZone.getTimeZone("Asia/Seoul")

    private fun reading(
        status: String = "ST",
        unit: String = "kg",
        weight: String? = null,
        decimals: Int = 0,
        connected: Boolean = true,
        enabled: Boolean = true
    ) = ScaleReading(
        enabled = enabled,
        connected = connected,
        status = status,
        unit = unit,
        weight = weight?.let { BigDecimal(it) },
        decimals = decimals
    )

    private fun ts(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int): Long {
        val c = GregorianCalendar(kst, Locale.KOREA)
        c.clear()
        c.set(y, mo - 1, d, h, mi, s)
        return c.timeInMillis
    }

    @Test
    fun bothStableProducesFullTicket() {
        val t = TotalTicketData.build(
            "저울 1", reading(weight = "346", decimals = 0),
            "저울 2", reading(weight = "1.65", decimals = 2),
            ts(2027, 1, 2, 15, 24, 31), kst, Locale.KOREA
        )
        assertEquals("중량 측정 전표", t.title)
        assertEquals("2027-01-02 15:24:31", t.dateTime)
        assertEquals("저울 1", t.scale1Label)
        assertEquals("346 kg (안정)", t.scale1Value)
        assertEquals("저울 2", t.scale2Label)
        assertEquals("1.65 kg (안정)", t.scale2Value)
        assertEquals("총중량 (합계)", t.totalLabel)
        assertEquals("347.65 kg", t.totalValue)
        assertEquals("✓ 양쪽 안정", t.totalNote)
        assertTrue(t.totalAvailable)
        assertEquals("CI-600 모니터", t.footer)
    }

    @Test
    fun oneDisconnectedPrintsSingleScaleTotal() {
        val t = TotalTicketData.build(
            "저울 1", reading(weight = "216"),
            "저울 2", reading(connected = false),
            ts(2027, 1, 2, 9, 5, 7), kst
        )
        assertEquals("216 kg (안정)", t.scale1Value)
        assertEquals("미연결", t.scale2Value)
        assertEquals("216 kg", t.totalValue)
        assertTrue(t.totalAvailable)
        assertEquals("저울 2 미연결 (저울 1만)", t.totalNote)
        assertEquals("2027-01-02 09:05:07", t.dateTime)

        // 반대 방향: 저울 2 만 연결
        val t2 = TotalTicketData.build(
            "저울 1", reading(connected = false),
            "저울 2", reading(weight = "12.5", decimals = 1),
            ts(2027, 1, 2, 9, 5, 7), kst
        )
        assertEquals("미연결", t2.scale1Value)
        assertEquals("12.5 kg (안정)", t2.scale2Value)
        assertEquals("12.5 kg", t2.totalValue)
        assertEquals("저울 1 미연결 (저울 2만)", t2.totalNote)
    }

    @Test
    fun negativeTotalKeepsSignAndGrouping() {
        val t = TotalTicketData.build(
            "저울 1", reading(weight = "-500"),
            "저울 2", reading(weight = "100"),
            ts(2027, 1, 2, 12, 0, 0), kst
        )
        assertEquals("-500 kg (안정)", t.scale1Value)
        assertEquals("100 kg (안정)", t.scale2Value)
        assertEquals("-400 kg", t.totalValue)
        assertTrue(t.totalAvailable)
        assertEquals("✓ 양쪽 안정", t.totalNote)

        // 소수 + 천 단위 쉼표 + 음수 합계
        val t2 = TotalTicketData.build(
            "저울 1", reading(weight = "-1234.5", decimals = 1),
            "저울 2", reading(weight = "0", decimals = 1),
            ts(2027, 1, 2, 12, 0, 0), kst
        )
        assertEquals("-1,234.5 kg (안정)", t2.scale1Value)
        assertEquals("0.0 kg (안정)", t2.scale2Value)
        assertEquals("-1,234.5 kg", t2.totalValue)
    }

    @Test
    fun unitMismatchPrintsNoTotal() {
        val t = TotalTicketData.build(
            "저울 1", reading(weight = "346", unit = "kg"),
            "저울 2", reading(weight = "1.65", unit = "t", decimals = 2),
            ts(2027, 1, 2, 15, 0, 0), kst
        )
        assertFalse(t.totalAvailable)
        assertEquals("----", t.totalValue)
        assertEquals("단위 불일치 — 합산하지 않음", t.totalNote)
        // 각 저울 줄은 자기 단위 그대로 적는다
        assertEquals("346 kg (안정)", t.scale1Value)
        assertEquals("1.65 t (안정)", t.scale2Value)
    }

    @Test
    fun bothDisconnectedPrintsWaitingTicket() {
        val t = TotalTicketData.build(
            "저울 1", reading(connected = false),
            "저울 2", reading(connected = false),
            ts(2027, 1, 2, 15, 0, 0), kst
        )
        assertFalse(t.totalAvailable)
        assertEquals("----", t.totalValue)
        assertEquals("연결 대기", t.totalNote)
        assertEquals("미연결", t.scale1Value)
        assertEquals("미연결", t.scale2Value)
    }

    @Test
    fun unstableScaleStillSumsButSaysUnstable() {
        val t = TotalTicketData.build(
            "저울 1", reading(status = "US", weight = "120"),
            "저울 2", reading(weight = "30"),
            ts(2027, 1, 2, 15, 0, 0), kst
        )
        assertEquals("120 kg (불안정)", t.scale1Value)
        assertEquals("30 kg (안정)", t.scale2Value)
        assertEquals("150 kg", t.totalValue)
        assertTrue(t.totalAvailable)
        assertEquals("일부 불안정", t.totalNote)
    }

    @Test
    fun overloadAndDisabledAreDescribedWithReasons() {
        // 과부하(OL) + 미연결 → 합계 없음, 사유는 과부하
        val overload = TotalTicketData.build(
            "저울 1", reading(status = "OL", weight = null),
            "저울 2", reading(connected = false),
            ts(2027, 1, 2, 15, 0, 0), kst
        )
        assertEquals("과부하", overload.scale1Value)
        assertEquals("미연결", overload.scale2Value)
        assertFalse(overload.totalAvailable)
        assertEquals("----", overload.totalValue)
        assertEquals("과부하", overload.totalNote)
    }

    @Test
    fun disabledAndWaitingScales() {
        // 사용 안 하는 저울 → 미사용
        val disabled = TotalTicketData.build(
            "저울 1", reading(weight = "80"),
            "저울 2", reading(enabled = false, connected = false),
            ts(2027, 1, 2, 15, 0, 0), kst
        )
        assertEquals("80 kg (안정)", disabled.scale1Value)
        assertEquals("미사용", disabled.scale2Value)
        assertEquals("80 kg", disabled.totalValue)
        assertEquals("저울 2 미사용 (저울 1만)", disabled.totalNote)

        // 연결됐지만 아직 프레임이 없음 → 대기
        val waiting = TotalTicketData.build(
            "저울 1", reading(weight = "80"),
            "저울 2", reading(status = "", weight = null, connected = true),
            ts(2027, 1, 2, 15, 0, 0), kst
        )
        assertEquals("대기", waiting.scale2Value)
        assertEquals("저울 2 대기 (저울 1만)", waiting.totalNote)
    }

    @Test
    fun customScaleLabelsAppearOnTicket() {
        val t = TotalTicketData.build(
            "1번 계근대", reading(weight = "1000"),
            "2번 계근대", reading(weight = "250"),
            ts(2027, 1, 2, 15, 0, 0), kst
        )
        assertEquals("1번 계근대", t.scale1Label)
        assertEquals("2번 계근대", t.scale2Label)
        assertEquals("1,250 kg", t.totalValue)
    }

    @Test
    fun dateTimeFormattingIsFixedToGivenTimeZone() {
        val ms = ts(2027, 1, 2, 15, 24, 31)
        assertEquals("2027-01-02 15:24:31", TotalTicketData.formatDateTime(ms, kst, Locale.KOREA))
        // 같은 순간을 UTC 로 찍으면 6시간 전 — 시간대를 지킨다
        assertEquals("2027-01-02 06:24:31", TotalTicketData.formatDateTime(ms, TimeZone.getTimeZone("UTC"), Locale.KOREA))
        // 자정·한 자리 월/일도 두 자리로 채운다
        assertEquals("2027-01-02 00:00:05", TotalTicketData.formatDateTime(ts(2027, 1, 2, 0, 0, 5), kst, Locale.KOREA))
    }

    @Test
    fun describeScaleUnitForZeroAndGrams() {
        // 0 kg 도 유효한 값(안정) — "미연결" 과 구분된다
        val zero = TotalTicketData.build(
            "저울 1", reading(weight = "0"),
            "저울 2", reading(weight = "500", unit = "g"),
            ts(2027, 1, 2, 15, 0, 0), kst
        )
        assertEquals("0 kg (안정)", zero.scale1Value)
        assertEquals("500 g (안정)", zero.scale2Value)
        // kg + g 은 단위가 달라 합산하지 않는다
        assertFalse(zero.totalAvailable)
        assertEquals("----", zero.totalValue)
        assertEquals("단위 불일치 — 합산하지 않음", zero.totalNote)
    }
}
