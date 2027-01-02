package kr.jbscale.ci200weighbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

/**
 * v2.1.0 — 저울 2대 합계(총중량) 규칙·ScaleConfig 채널 격리 테스트.
 */
class DualWeightSumTest {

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
        weight = weight?.let { BigDecimal(it) },
        decimals = decimals
    )

    private fun sum(r1: ScaleReading, r2: ScaleReading): SumResult =
        DualWeightSum.compute("저울 1", r1, "저울 2", r2)

    // ------------------------------------------------------------------
    // 정상 합산
    // ------------------------------------------------------------------
    @Test
    fun bothStablePositiveSums() {
        val r = sum(reading(weight = "346"), reading(weight = "120"))
        assertEquals(SumStatus.BOTH_STABLE, r.status)
        assertEquals(SumSeverity.OK, r.severity)
        assertEquals("✓ 양쪽 안정", r.pillText)
        assertEquals("466", r.totalText)
        assertEquals("kg", r.unit)
        assertEquals(0, r.decimals)
        assertEquals("저울 1  346 kg  +  저울 2  120 kg", r.breakdown)
        assertTrue(r.scale1.included)
        assertTrue(r.scale2.included)
    }

    @Test
    fun negativePlusPositiveAddsExactly() {
        val r = sum(reading(weight = "-22"), reading(weight = "346"))
        assertEquals(SumStatus.BOTH_STABLE, r.status)
        assertEquals("324", r.totalText)
        assertEquals("저울 1  -22 kg  +  저울 2  346 kg", r.breakdown)
    }

    @Test
    fun bothNegativeAddsExactly() {
        val r = sum(reading(weight = "-22"), reading(weight = "-135"))
        assertEquals("-157", r.totalText)
        assertEquals(SumStatus.BOTH_STABLE, r.status)
    }

    @Test
    fun exactBigDecimalAdditionHasNoFloatDrift() {
        // 0.1 + 0.2 는 Double 이면 0.30000000000000004 지만 BigDecimal 합은 정확히 0.3
        val r = sum(
            reading(status = "ST", weight = "0.1", decimals = 1),
            reading(status = "ST", weight = "0.2", decimals = 1)
        )
        assertEquals("0.3", r.totalText)
        assertEquals(BigDecimal("0.3"), r.total)
        assertEquals(1, r.decimals)
    }

    @Test
    fun mixedDecimalPlacesUseMaxDecimals() {
        val r = sum(
            reading(weight = "1.5", decimals = 1),
            reading(weight = "1.25", decimals = 2)
        )
        assertEquals(2, r.decimals)
        assertEquals("2.75", r.totalText)
        assertEquals("저울 1  1.5 kg  +  저울 2  1.25 kg", r.breakdown)
    }

    @Test
    fun thousandsSeparatorFormatting() {
        val r = sum(reading(weight = "12450"), reading(weight = "8730"))
        assertEquals("21,180", r.totalText)
        assertEquals("저울 1  12,450 kg  +  저울 2  8,730 kg", r.breakdown)
    }

    @Test
    fun totalDecimalsUseMaxOfBothEvenWhenOneDisconnected() {
        val r = sum(
            reading(weight = "346", decimals = 0),
            reading(connected = false, weight = null, decimals = 2)
        )
        assertEquals(2, r.decimals)
        assertEquals("346.00", r.totalText)
        assertEquals(SumStatus.ONLY_ONE, r.status)
    }

    @Test
    fun eachScaleRoundsToOwnDecimalsBeforeSummingSoBreakdownAddsUp() {
        // 저울 1: 346.4 → 표시 346 (0자리), 저울 2: 120.5 (1자리) → 합계 표시는 346 + 120.5 = 466.5
        val r = sum(
            reading(weight = "346.4", decimals = 0),
            reading(weight = "120.5", decimals = 1)
        )
        assertEquals("466.5", r.totalText)
        assertEquals("저울 1  346 kg  +  저울 2  120.5 kg", r.breakdown)
    }

    @Test
    fun negativeZeroIsNormalizedToPositiveZero() {
        val r = sum(
            reading(weight = "-0.004", decimals = 2),
            reading(weight = "-0.004", decimals = 2)
        )
        assertEquals("0.00", r.totalText)
        assertFalse(r.totalText.startsWith("-"))
    }

    // ------------------------------------------------------------------
    // 한 대만 유효 / 연결 대기
    // ------------------------------------------------------------------
    @Test
    fun oneDisconnectedShowsOnlyLiveScale() {
        val r = sum(
            reading(weight = "346"),
            reading(connected = false, status = "", weight = null)
        )
        assertEquals(SumStatus.ONLY_ONE, r.status)
        assertEquals(SumSeverity.WARN, r.severity)
        assertEquals("저울 2 미연결 (저울 1만)", r.pillText)
        assertEquals("346", r.totalText)
        assertEquals("저울 1  346 kg  +  저울 2  미연결", r.breakdown)
        assertTrue(r.scale1.included)
        assertFalse(r.scale2.included)
    }

    @Test
    fun onlyScale2LiveShowsScale2Only() {
        val r = sum(
            reading(connected = false, status = "", weight = null),
            reading(weight = "120")
        )
        assertEquals("저울 1 미연결 (저울 2만)", r.pillText)
        assertEquals("120", r.totalText)
        assertEquals("저울 1  미연결  +  저울 2  120 kg", r.breakdown)
    }

    @Test
    fun bothDisconnectedWaits() {
        val r = sum(
            reading(connected = false, status = "", weight = null),
            reading(connected = false, status = "", weight = null)
        )
        assertEquals(SumStatus.WAITING, r.status)
        assertEquals(SumSeverity.IDLE, r.severity)
        assertEquals("연결 대기", r.pillText)
        assertNull(r.total)
        assertEquals("----", r.totalText)
        assertEquals("저울 1  미연결  +  저울 2  미연결", r.breakdown)
    }

    @Test
    fun connectedButNoFrameYetIsWaitingReason() {
        val r = sum(
            reading(weight = "346"),
            reading(status = "", weight = null)
        )
        assertEquals(SumStatus.ONLY_ONE, r.status)
        assertEquals("저울 2 대기 (저울 1만)", r.pillText)
        assertEquals("저울 1  346 kg  +  저울 2  대기", r.breakdown)
    }

    @Test
    fun disabledScaleIsShownAsUnused() {
        val r = sum(
            reading(weight = "346"),
            reading(enabled = false, connected = false, status = "", weight = null)
        )
        assertEquals(SumStatus.ONLY_ONE, r.status)
        assertEquals("저울 2 미사용 (저울 1만)", r.pillText)
        assertEquals("346", r.totalText)
        assertEquals("저울 1  346 kg  +  저울 2  미사용", r.breakdown)
    }

    @Test
    fun bothDisabledWaitsWithoutSum() {
        val r = sum(
            reading(enabled = false, connected = false, status = "", weight = null),
            reading(enabled = false, connected = false, status = "", weight = null)
        )
        assertEquals(SumStatus.WAITING, r.status)
        assertNull(r.total)
    }

    @Test
    fun disconnectedReadingIgnoresLeftoverWeight() {
        // 연결이 끊긴 저울에 예전 값이 남아 있어도 합산하지 않는다
        val r = sum(
            reading(weight = "346"),
            reading(connected = false, status = "ST", weight = "999")
        )
        assertEquals("346", r.totalText)
        assertEquals(SumStatus.ONLY_ONE, r.status)
    }

    // ------------------------------------------------------------------
    // 불안정
    // ------------------------------------------------------------------
    @Test
    fun oneUnstableStillSumsButWarns() {
        val r = sum(
            reading(status = "ST", weight = "346"),
            reading(status = "US", weight = "120")
        )
        assertEquals(SumStatus.PARTIAL_UNSTABLE, r.status)
        assertEquals(SumSeverity.WARN, r.severity)
        assertEquals("일부 불안정", r.pillText)
        assertEquals("466", r.totalText)
        assertTrue(r.scale2.included)
    }

    @Test
    fun bothUnstableIsAlsoPartialUnstable() {
        val r = sum(
            reading(status = "US", weight = "346"),
            reading(status = "US", weight = "120")
        )
        assertEquals(SumStatus.PARTIAL_UNSTABLE, r.status)
        assertEquals("466", r.totalText)
    }

    // ------------------------------------------------------------------
    // 단위 불일치 — 합산 금지
    // ------------------------------------------------------------------
    @Test
    fun unitMismatchRefusesToSum() {
        val r = sum(
            reading(unit = "kg", weight = "346"),
            reading(unit = "t", weight = "0.5", decimals = 1)
        )
        assertEquals(SumStatus.UNIT_MISMATCH, r.status)
        assertEquals(SumSeverity.ERROR, r.severity)
        assertEquals("단위 불일치", r.pillText)
        assertNull(r.total)
        assertEquals("----", r.totalText)
        assertEquals("저울 1  346 kg  +  저울 2  0.5 t", r.breakdown)
        assertFalse(r.scale1.included)
        assertFalse(r.scale2.included)
    }

    @Test
    fun sameNonKgUnitSumsInThatUnit() {
        val r = sum(
            reading(unit = "t", weight = "1.5", decimals = 1),
            reading(unit = "t", weight = "2.25", decimals = 2)
        )
        assertEquals(SumStatus.BOTH_STABLE, r.status)
        assertEquals("3.75", r.totalText)
        assertEquals("t", r.unit)
    }

    @Test
    fun unsupportedUnitIsError() {
        val r = sum(
            reading(unit = "lb", weight = "10"),
            reading(unit = "kg", weight = "20")
        )
        assertEquals(SumStatus.ONLY_ONE, r.status)
        assertEquals("저울 1 오류 (저울 2만)", r.pillText)
        assertEquals("20", r.totalText)
        assertEquals("저울 1  오류  +  저울 2  20 kg", r.breakdown)
    }

    // ------------------------------------------------------------------
    // 과부하(OL) · 오류 처리
    // ------------------------------------------------------------------
    @Test
    fun overloadedScaleIsExcludedFromSumButNamedHonestly() {
        val r = sum(
            reading(status = "OL", weight = null),
            reading(weight = "120")
        )
        assertEquals(SumStatus.ONLY_ONE, r.status)
        assertEquals(SumSeverity.WARN, r.severity)
        assertEquals("저울 1 과부하 (저울 2만)", r.pillText)
        assertEquals("120", r.totalText)
        assertEquals("저울 1  과부하  +  저울 2  120 kg", r.breakdown)
        assertFalse(r.scale1.included)
        assertTrue(r.scale2.included)
    }

    @Test
    fun bothOverloadedShowsNoTotal() {
        val r = sum(
            reading(status = "OL", weight = null),
            reading(status = "OL", weight = null)
        )
        assertEquals(SumStatus.OVERLOAD, r.status)
        assertEquals(SumSeverity.ERROR, r.severity)
        assertEquals("과부하", r.pillText)
        assertNull(r.total)
        assertEquals("----", r.totalText)
        assertEquals("저울 1  과부하  +  저울 2  과부하", r.breakdown)
    }

    @Test
    fun overloadWithOtherDisconnectedShowsOverload() {
        val r = sum(
            reading(status = "OL", weight = null),
            reading(connected = false, status = "", weight = null)
        )
        assertEquals(SumStatus.OVERLOAD, r.status)
        assertEquals("과부하", r.pillText)
        assertNull(r.total)
    }

    @Test
    fun nullWeightWithStableStatusIsError() {
        val r = sum(
            reading(status = "ST", weight = null),
            reading(weight = "120")
        )
        assertEquals(SumStatus.ONLY_ONE, r.status)
        assertEquals("저울 1 오류 (저울 2만)", r.pillText)
        assertEquals("120", r.totalText)
        assertEquals("저울 1  오류  +  저울 2  120 kg", r.breakdown)
    }

    @Test
    fun bothInvalidShowsError() {
        val r = sum(
            reading(status = "ST", weight = null),
            reading(status = "ST", weight = null)
        )
        assertEquals(SumStatus.ERROR, r.status)
        assertEquals(SumSeverity.ERROR, r.severity)
        assertEquals("오류", r.pillText)
        assertNull(r.total)
    }

    @Test
    fun customLabelsAppearInPillAndBreakdown() {
        val r = DualWeightSum.compute(
            "A동 저울",
            reading(weight = "346"),
            "B동 저울",
            reading(connected = false, status = "", weight = null)
        )
        assertEquals("B동 저울 미연결 (A동 저울만)", r.pillText)
        assertEquals("A동 저울  346 kg  +  B동 저울  미연결", r.breakdown)
    }

    // ------------------------------------------------------------------
    // 실제 프레임 → ScaleReading 연결
    // ------------------------------------------------------------------
    @Test
    fun readingForBridgesFramesAndConnectionState() {
        val stable = Ci200Protocol.parseFrame(
            Ci200Protocol.encodeFrame(BigDecimal("346"), "ST", "GS", 0, "kg")
        )
        val overload = Ci200Protocol.parseFrame(
            Ci200Protocol.encodeFrame(null, "OL", "GS", 0, "kg")
        )
        val live = DualWeightSum.readingFor(true, true, stable, 0)
        assertTrue(live.connected)
        assertEquals("ST", live.status)
        assertEquals("kg", live.unit)
        assertEquals(BigDecimal("346"), live.weight)

        val offline = DualWeightSum.readingFor(true, false, stable, 0)
        assertFalse(offline.connected)
        assertEquals("", offline.status)
        assertNull(offline.weight)

        val ol = DualWeightSum.readingFor(true, true, overload, 0)
        assertEquals("OL", ol.status)
        assertNull(ol.weight)

        val disabled = DualWeightSum.readingFor(false, true, stable, 0)
        assertFalse(disabled.enabled)
        assertFalse(disabled.connected)
    }

    // ------------------------------------------------------------------
    // ScaleConfig — 저울 1(v2.0.0 키 이관) / 저울 2(s2_* 키) 격리
    // ------------------------------------------------------------------
    @Test
    fun scale1ReusesLegacyV2Keys() {
        val settings = mapOf(
            "tcp_mode" to "CLIENT",
            "tcp_host" to "14.5.175.83",
            "tcp_port" to "45051",
            "tcp_listen_port" to "4101",
            "device_id" to "7",
            "decimal_places" to "2",
            "command_mode_poll" to "0",
            "poll_interval_ms" to "450",
            "sp1_value" to "200",
            "sp2_value" to "350",
            "sim_mode" to "0",
            "detected_decimals" to "2"
        )
        val cfg = ScaleConfig.from(settings, ScaleConfig.SCALE1)
        assertEquals(1, cfg.index)
        assertTrue(cfg.enabled)
        assertEquals("저울 1", cfg.label)
        assertEquals(ScaleConfig.MODE_CLIENT, cfg.connMode)
        assertFalse(cfg.isTcpServerMode)
        assertEquals("14.5.175.83", cfg.host)
        assertEquals(45051, cfg.port)
        assertEquals(4101, cfg.serverPort)
        assertEquals("07", cfg.deviceId)
        assertEquals(7, cfg.deviceIdInt())
        assertEquals("2", cfg.decimalPlaces)
        assertEquals(2, cfg.activeDecimals())
        assertFalse(cfg.commandModePoll)
        assertEquals(450L, cfg.pollIntervalMs)
        assertEquals("200", cfg.sp1Value)
        assertEquals("350", cfg.sp2Value)
        assertFalse(cfg.simMode)
    }

    @Test
    fun scale2DefaultsAreReadyOutOfTheBox() {
        val cfg = ScaleConfig.from(emptyMap(), ScaleConfig.SCALE2)
        assertEquals(2, cfg.index)
        assertTrue(cfg.enabled)
        assertEquals("저울 2", cfg.label)
        assertEquals(ScaleConfig.MODE_SERVER, cfg.connMode)
        assertEquals("", cfg.host)
        assertEquals(45052, cfg.port)
        assertEquals(4002, cfg.serverPort)
        assertEquals("00", cfg.deviceId)
        assertEquals(WeightFormat.AUTO, cfg.decimalPlaces)
        assertTrue(cfg.commandModePoll)
        assertEquals(300L, cfg.pollIntervalMs)
        assertEquals("", cfg.sp1Value)
        assertEquals("", cfg.sp2Value)
        assertFalse(cfg.simMode)
    }

    @Test
    fun scale2ReadsOnlyS2Keys() {
        val settings = mapOf(
            "s2_enabled" to "0",
            "s2_label" to "보조 저울",
            "s2_conn_mode" to "CLIENT",
            "s2_tcp_host" to "221.150.10.20",
            "s2_tcp_port" to "45052",
            "s2_server_port" to "4002",
            "s2_device_id" to "11",
            "s2_decimal_places" to "1",
            "s2_command_mode_poll" to "0",
            "s2_poll_interval_ms" to "500",
            "s2_sp1_value" to "1500",
            "s2_sp2_value" to "3000",
            "s2_sim_mode" to "1",
            "s2_detected_decimals" to "1"
        )
        val cfg = ScaleConfig.from(settings, ScaleConfig.SCALE2)
        assertFalse(cfg.enabled)
        assertEquals("보조 저울", cfg.label)
        assertEquals(ScaleConfig.MODE_CLIENT, cfg.connMode)
        assertEquals("221.150.10.20", cfg.host)
        assertEquals(45052, cfg.port)
        assertEquals(4002, cfg.serverPort)
        assertEquals("11", cfg.deviceId)
        assertEquals("1", cfg.decimalPlaces)
        assertEquals(1, cfg.activeDecimals())
        assertFalse(cfg.commandModePoll)
        assertEquals(500L, cfg.pollIntervalMs)
        assertEquals("1500", cfg.sp1Value)
        assertEquals("3000", cfg.sp2Value)
        assertTrue(cfg.simMode)
    }

    @Test
    fun scaleConfigsAreCompletelyIsolatedFromEachOther() {
        // 같은 맵에 저울 1(기존 키)과 저울 2(s2_*) 값이 서로 다르게 들어 있어도 섞이지 않는다
        val settings = mapOf(
            "tcp_mode" to "CLIENT",
            "tcp_host" to "14.5.175.83",
            "tcp_port" to "45051",
            "tcp_listen_port" to "4001",
            "device_id" to "00",
            "decimal_places" to "AUTO",
            "sim_mode" to "0",
            "sp1_value" to "200",
            "s2_conn_mode" to "SERVER",
            "s2_tcp_host" to "10.0.0.99",
            "s2_tcp_port" to "45052",
            "s2_server_port" to "4002",
            "s2_device_id" to "22",
            "s2_decimal_places" to "3",
            "s2_sim_mode" to "1",
            "s2_sp1_value" to "999"
        )
        val c1 = ScaleConfig.from(settings, ScaleConfig.SCALE1)
        val c2 = ScaleConfig.from(settings, ScaleConfig.SCALE2)
        assertEquals("14.5.175.83", c1.host)
        assertEquals(45051, c1.port)
        assertEquals(4001, c1.serverPort)
        assertEquals("00", c1.deviceId)
        assertEquals("200", c1.sp1Value)
        assertFalse(c1.simMode)

        assertEquals("SERVER", c2.connMode)
        assertEquals("10.0.0.99", c2.host)
        assertEquals(45052, c2.port)
        assertEquals(4002, c2.serverPort)
        assertEquals("22", c2.deviceId)
        assertEquals("3", c2.decimalPlaces)
        assertEquals("999", c2.sp1Value)
        assertTrue(c2.simMode)

        // 저울 2 설정만 바꿔도 저울 1 은 그대로다
        val changed2 = settings + mapOf("s2_tcp_host" to "1.2.3.4", "s2_device_id" to "33")
        val c1Again = ScaleConfig.from(changed2, ScaleConfig.SCALE1)
        assertEquals("14.5.175.83", c1Again.host)
        assertEquals("00", c1Again.deviceId)
    }

    @Test
    fun keyMappingIsDistinctPerChannel() {
        val logicalNames = listOf(
            "enabled", "label", "conn_mode", "host", "port", "server_port", "device_id",
            "decimal_places", "command_mode_poll", "poll_interval_ms", "sp1_value", "sp2_value",
            "sim_mode", "detected_decimals"
        )
        for (name in logicalNames) {
            assertNotEquals("key collision: $name", ScaleConfig.key(1, name), ScaleConfig.key(2, name))
        }
        assertEquals("tcp_mode", ScaleConfig.key(1, "conn_mode"))
        assertEquals("tcp_host", ScaleConfig.key(1, "host"))
        assertEquals("tcp_port", ScaleConfig.key(1, "port"))
        assertEquals("tcp_listen_port", ScaleConfig.key(1, "server_port"))
        assertEquals("s2_conn_mode", ScaleConfig.key(2, "conn_mode"))
        assertEquals("s2_tcp_host", ScaleConfig.key(2, "host"))
        assertEquals("s2_tcp_port", ScaleConfig.key(2, "port"))
        assertEquals("s2_server_port", ScaleConfig.key(2, "server_port"))
        assertEquals("s2_device_id", ScaleConfig.key(2, "device_id"))
        assertEquals("s2_sp1_value", ScaleConfig.key(2, "sp1_value"))
    }

    @Test
    fun invalidConfigValuesFallBackSafely() {
        val settings = mapOf(
            "tcp_port" to "abc",
            "tcp_listen_port" to "99999",
            "decimal_places" to "9",
            "poll_interval_ms" to "50",
            "device_id" to "123",
            "s2_poll_interval_ms" to "9999",
            "s2_decimal_places" to "XYZ",
            "s2_conn_mode" to "weird"
        )
        val c1 = ScaleConfig.from(settings, ScaleConfig.SCALE1)
        assertEquals(5051, c1.port)
        assertEquals(65535, c1.serverPort)
        assertEquals(WeightFormat.AUTO, c1.decimalPlaces)
        assertEquals(150L, c1.pollIntervalMs)
        assertEquals("99", c1.deviceId)

        val c2 = ScaleConfig.from(settings, ScaleConfig.SCALE2)
        assertEquals(2000L, c2.pollIntervalMs)
        assertEquals(WeightFormat.AUTO, c2.decimalPlaces)
        assertEquals(ScaleConfig.MODE_SERVER, c2.connMode)
    }

    @Test
    fun activeDecimalsFollowsDetectedWhenAuto() {
        val auto = ScaleConfig.from(mapOf("decimal_places" to "AUTO", "detected_decimals" to "1"), 1)
        assertEquals(1, auto.activeDecimals())
        val fixed = ScaleConfig.from(mapOf("decimal_places" to "2", "detected_decimals" to "1"), 1)
        assertEquals(2, fixed.activeDecimals())
    }
}
