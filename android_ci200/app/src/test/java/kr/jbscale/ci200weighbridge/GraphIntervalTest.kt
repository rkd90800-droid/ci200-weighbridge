package kr.jbscale.ci200weighbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** v1.0.8 그래프 기록 주기(실시간 / 1분 / 10분) — 게이트·주기 설정·X축 눈금·모드별 버퍼 단위 테스트. */
class GraphIntervalTest {

    private val seoul: ZoneId = ZoneId.of("Asia/Seoul")

    private fun seoulMs(y: Int, mo: Int, d: Int, h: Int, mi: Int): Long =
        ZonedDateTime.of(y, mo, d, h, mi, 0, 0, seoul).toInstant().toEpochMilli()

    // ------------------------------------------------------------------
    // IntervalSampleGate — 1분 · 10분 예약 기록 게이트
    // ------------------------------------------------------------------
    @Test
    fun gateRecordsFirstSampleImmediately() {
        val g = IntervalSampleGate(60_000L)
        assertFalse(g.hasAnchor)
        assertNull(g.nextDueMs())
        assertTrue(g.shouldRecord(1_000L))
        assertTrue(g.hasAnchor)
        assertEquals(61_000L, g.nextDueMs())
    }

    @Test
    fun gateSkipsInsideIntervalAndAcceptsAtBoundary() {
        val g = IntervalSampleGate(60_000L)
        assertTrue(g.shouldRecord(0L))
        assertFalse(g.shouldRecord(1L))
        assertFalse(g.shouldRecord(30_000L))
        assertFalse(g.shouldRecord(59_999L))
        // 정확히 60초 경계에서 기록한다
        assertTrue(g.shouldRecord(60_000L))
        assertFalse(g.shouldRecord(60_001L))
        assertFalse(g.shouldRecord(119_999L))
        assertTrue(g.shouldRecord(120_000L))
    }

    @Test
    fun gateTenMinuteInterval() {
        val g = IntervalSampleGate(600_000L)
        assertTrue(g.shouldRecord(0L))
        assertFalse(g.shouldRecord(300_000L))
        assertFalse(g.shouldRecord(599_999L))
        assertTrue(g.shouldRecord(600_000L))
        assertFalse(g.shouldRecord(600_001L))
        assertTrue(g.shouldRecord(1_200_000L))
    }

    @Test
    fun gateHandlesClockJumpBackwards() {
        val g = IntervalSampleGate(60_000L)
        assertTrue(g.shouldRecord(100_000L))
        // 시계가 뒤로 간 경우: 새 기준점으로 즉시 기록하고 다시 60초를 센다
        assertTrue(g.shouldRecord(40_000L))
        assertEquals(100_000L, g.nextDueMs())
        assertFalse(g.shouldRecord(99_999L))
        assertTrue(g.shouldRecord(100_000L))
    }

    @Test
    fun gateResetAllowsImmediateRecordAgain() {
        val g = IntervalSampleGate(60_000L)
        assertTrue(g.shouldRecord(0L))
        assertFalse(g.shouldRecord(10_000L))
        g.reset()
        assertFalse(g.hasAnchor)
        assertTrue(g.shouldRecord(10_000L))
        assertEquals(70_000L, g.nextDueMs())
    }

    @Test
    fun gateSeedContinuesScheduleFromLastSavedSample() {
        val g = IntervalSampleGate(60_000L)
        g.seed(1_000L)
        assertTrue(g.hasAnchor)
        assertFalse(g.shouldRecord(30_000L))
        assertEquals(31_000L, g.msUntilNext(30_000L))
        assertTrue(g.shouldRecord(61_000L))
    }

    @Test
    fun gateCountsDownUntilNextRecord() {
        val g = IntervalSampleGate(60_000L)
        assertEquals(0L, g.msUntilNext(5_000L))
        g.shouldRecord(1_000L)
        assertEquals(60_000L, g.msUntilNext(1_000L))
        assertEquals(40_000L, g.msUntilNext(21_000L))
        assertEquals(1_000L, g.msUntilNext(60_000L))
        assertEquals(0L, g.msUntilNext(61_000L))
        // 시계 역행 중에는 최대 간격으로 보여 준다
        assertEquals(60_000L, g.msUntilNext(0L))
    }

    @Test
    fun gateRequiresPositiveInterval() {
        assertThrows(IllegalArgumentException::class.java) { IntervalSampleGate(0L) }
        assertThrows(IllegalArgumentException::class.java) { IntervalSampleGate(-1L) }
    }

    // ------------------------------------------------------------------
    // GraphInterval — 주기별 설정값
    // ------------------------------------------------------------------
    @Test
    fun realtimeIntervalKeepsExistingBehavior() {
        val m = GraphInterval.REALTIME
        assertEquals("REALTIME", m.key)
        assertEquals("실시간", m.label)
        assertFalse(m.isScheduled)
        assertEquals(0L, m.recordIntervalMs)
        assertEquals(listOf("30초", "60초", "5분"), m.presets.map { it.label })
        assertEquals(listOf(30_000L, 60_000L, 300_000L), m.presets.map { it.windowMs })
        assertEquals(60_000L, m.defaultWindowMs)
        assertEquals(4_000L, m.gapMs)
        assertEquals(3200, m.maxCapacity)
        assertEquals(320_000L, m.maxAgeMs)
        assertEquals(100L, m.minSampleIntervalMs)
        // 실시간은 DB 에 저장하지 않는다
        assertEquals(0L, m.retentionMs)
        assertEquals(0, m.maxRows)
    }

    @Test
    fun oneMinuteIntervalConfig() {
        val m = GraphInterval.ONE_MIN
        assertEquals("ONE_MIN", m.key)
        assertEquals("1분", m.label)
        assertTrue(m.isScheduled)
        assertEquals(60_000L, m.recordIntervalMs)
        assertEquals(listOf("30분", "1시간", "6시간"), m.presets.map { it.label })
        assertEquals(listOf(30 * 60_000L, 60 * 60_000L, 6 * 3_600_000L), m.presets.map { it.windowMs })
        assertEquals(60 * 60_000L, m.defaultWindowMs)
        assertTrue("1분 간격은 항상 이어져야 한다: gap=${m.gapMs}", m.gapMs > m.recordIntervalMs)
        assertEquals(150_000L, m.gapMs)
        assertEquals(1500, m.maxCapacity)
        assertEquals(1500, m.maxRows)
        assertEquals(24 * 3_600_000L, m.maxAgeMs)
        assertEquals(24 * 3_600_000L, m.retentionMs)
        assertEquals(0L, m.minSampleIntervalMs)
    }

    @Test
    fun tenMinuteIntervalConfig() {
        val m = GraphInterval.TEN_MIN
        assertEquals("TEN_MIN", m.key)
        assertEquals("10분", m.label)
        assertTrue(m.isScheduled)
        assertEquals(600_000L, m.recordIntervalMs)
        assertEquals(listOf("6시간", "24시간", "7일"), m.presets.map { it.label })
        assertEquals(listOf(6 * 3_600_000L, 24 * 3_600_000L, 7L * 24 * 3_600_000L), m.presets.map { it.windowMs })
        assertEquals(24 * 3_600_000L, m.defaultWindowMs)
        assertTrue("10분 간격은 항상 이어져야 한다: gap=${m.gapMs}", m.gapMs > m.recordIntervalMs)
        assertEquals(1_500_000L, m.gapMs)
        assertEquals(2100, m.maxCapacity)
        assertEquals(2100, m.maxRows)
        assertEquals(14L * 24 * 3_600_000L, m.maxAgeMs)
        assertEquals(14L * 24 * 3_600_000L, m.retentionMs)
        assertEquals(0L, m.minSampleIntervalMs)
    }

    @Test
    fun intervalFromKeyHandlesKnownAndUnknownValues() {
        assertEquals(GraphInterval.REALTIME, GraphInterval.fromKey("REALTIME"))
        assertEquals(GraphInterval.ONE_MIN, GraphInterval.fromKey("ONE_MIN"))
        assertEquals(GraphInterval.TEN_MIN, GraphInterval.fromKey("TEN_MIN"))
        assertEquals(GraphInterval.TEN_MIN, GraphInterval.fromKey(" ten_min "))
        assertEquals(GraphInterval.REALTIME, GraphInterval.fromKey(null))
        assertEquals(GraphInterval.REALTIME, GraphInterval.fromKey(""))
        assertEquals(GraphInterval.REALTIME, GraphInterval.fromKey("garbage"))
    }

    // ------------------------------------------------------------------
    // GraphTimeAxis — X축 눈금 표기
    // ------------------------------------------------------------------
    @Test
    fun axisModeMatchesIntervalAndWindow() {
        assertEquals(TimeAxisMode.RELATIVE, GraphTimeAxis.axisModeFor(GraphInterval.REALTIME, 30_000L))
        assertEquals(TimeAxisMode.RELATIVE, GraphTimeAxis.axisModeFor(GraphInterval.REALTIME, 60_000L))
        assertEquals(TimeAxisMode.RELATIVE, GraphTimeAxis.axisModeFor(GraphInterval.REALTIME, 300_000L))

        assertEquals(TimeAxisMode.CLOCK_HHMM, GraphTimeAxis.axisModeFor(GraphInterval.ONE_MIN, 30 * 60_000L))
        assertEquals(TimeAxisMode.CLOCK_HHMM, GraphTimeAxis.axisModeFor(GraphInterval.ONE_MIN, 60 * 60_000L))
        assertEquals(TimeAxisMode.CLOCK_HHMM, GraphTimeAxis.axisModeFor(GraphInterval.ONE_MIN, 6 * 3_600_000L))

        assertEquals(TimeAxisMode.CLOCK_HHMM, GraphTimeAxis.axisModeFor(GraphInterval.TEN_MIN, 6 * 3_600_000L))
        assertEquals(TimeAxisMode.CLOCK_HHMM, GraphTimeAxis.axisModeFor(GraphInterval.TEN_MIN, 24 * 3_600_000L))
        assertEquals(TimeAxisMode.CLOCK_DATE_HHMM, GraphTimeAxis.axisModeFor(GraphInterval.TEN_MIN, 7L * 24 * 3_600_000L))
    }

    @Test
    fun relativeLabelsKeepExistingRealtimeStyle() {
        assertEquals(listOf("-30초", "-15초", "지금"), GraphTimeAxis.relativeTickLabels(30_000L))
        assertEquals(listOf("-60초", "-30초", "지금"), GraphTimeAxis.relativeTickLabels(60_000L))
        assertEquals(listOf("-5분", "-2분 30초", "지금"), GraphTimeAxis.relativeTickLabels(300_000L))
        assertEquals(
            listOf("-60초", "-30초", "지금"),
            GraphTimeAxis.tickLabels(GraphInterval.REALTIME, 60_000L, seoulMs(2027, 1, 2, 13, 45), seoul)
        )
    }

    @Test
    fun oneMinuteWindowShowsClockTimeLabels() {
        val now = seoulMs(2027, 1, 2, 13, 45)
        assertEquals(
            listOf("12:45", "13:15", "13:45"),
            GraphTimeAxis.tickLabels(GraphInterval.ONE_MIN, 60 * 60_000L, now, seoul)
        )
        assertEquals(
            listOf("13:15", "13:30", "13:45"),
            GraphTimeAxis.tickLabels(GraphInterval.ONE_MIN, 30 * 60_000L, now, seoul)
        )
        assertEquals(
            listOf("07:45", "10:45", "13:45"),
            GraphTimeAxis.tickLabels(GraphInterval.ONE_MIN, 6 * 3_600_000L, now, seoul)
        )
    }

    @Test
    fun tenMinuteWindowShowsClockAndDateLabels() {
        val now = seoulMs(2027, 1, 2, 13, 45)
        assertEquals(
            listOf("07:45", "10:45", "13:45"),
            GraphTimeAxis.tickLabels(GraphInterval.TEN_MIN, 6 * 3_600_000L, now, seoul)
        )
        assertEquals(
            listOf("13:45", "01:45", "13:45"),
            GraphTimeAxis.tickLabels(GraphInterval.TEN_MIN, 24 * 3_600_000L, now, seoul)
        )
        val weekNow = seoulMs(2027, 1, 8, 13, 45)
        assertEquals(
            listOf("01/01 13:45", "01/05 01:45", "01/08 13:45"),
            GraphTimeAxis.tickLabels(GraphInterval.TEN_MIN, 7L * 24 * 3_600_000L, weekNow, seoul)
        )
    }

    @Test
    fun tickTimesSpanWindowEndToEnd() {
        val now = 1_000_000L
        val times = GraphTimeAxis.tickTimes(now, 60_000L)
        assertEquals(3, times.size)
        assertEquals(940_000L, times[0])
        assertEquals(970_000L, times[1])
        assertEquals(now, times[2])
    }

    // ------------------------------------------------------------------
    // GraphSampleStore — 모드별 독립 버퍼 · 정리
    // ------------------------------------------------------------------
    @Test
    fun buffersAreIndependentPerMode() {
        val store = GraphSampleStore()
        for (i in 0..4) store.add(GraphInterval.REALTIME, i * 100L, i.toDouble())
        store.add(GraphInterval.ONE_MIN, 1_000L, 50.0)
        store.add(GraphInterval.ONE_MIN, 61_000L, 51.0)
        store.add(GraphInterval.TEN_MIN, 5_000L, 99.0)

        assertEquals(5, store.size(GraphInterval.REALTIME))
        assertEquals(2, store.size(GraphInterval.ONE_MIN))
        assertEquals(1, store.size(GraphInterval.TEN_MIN))

        // 한 모드를 초기화해도 다른 모드 표본은 그대로 남는다
        store.clear(GraphInterval.ONE_MIN)
        assertEquals(0, store.size(GraphInterval.ONE_MIN))
        assertEquals(5, store.size(GraphInterval.REALTIME))
        assertEquals(1, store.size(GraphInterval.TEN_MIN))
        assertEquals(99.0, store.last(GraphInterval.TEN_MIN)!!.weight, 0.0)
    }

    @Test
    fun realtimeBufferCoalescesButOneMinuteBufferKeepsExactPoints() {
        val store = GraphSampleStore()
        store.add(GraphInterval.REALTIME, 1_000L, 1.0)
        store.add(GraphInterval.REALTIME, 1_050L, 2.0)
        assertEquals("100ms 안의 실시간 표본은 합쳐진다", 1, store.size(GraphInterval.REALTIME))
        assertEquals(2.0, store.last(GraphInterval.REALTIME)!!.weight, 0.0)

        store.add(GraphInterval.ONE_MIN, 1_000L, 1.0)
        store.add(GraphInterval.ONE_MIN, 1_050L, 2.0)
        assertEquals("예약 주기 버퍼는 합치지 않는다", 2, store.size(GraphInterval.ONE_MIN))
    }

    @Test
    fun oneMinuteBufferPrunesOlderThan24Hours() {
        val store = GraphSampleStore()
        val hour = 3_600_000L
        store.add(GraphInterval.ONE_MIN, 0L, 10.0)
        store.add(GraphInterval.ONE_MIN, 23 * hour, 11.0)
        store.add(GraphInterval.ONE_MIN, 25 * hour, 12.0)
        // 25시간 뒤 표본을 넣으면 24시간보다 오래된 0ms 표본은 정리된다
        val vis = store.visibleSamples(GraphInterval.ONE_MIN, 25 * hour, 48 * hour)
        assertEquals(listOf(23 * hour, 25 * hour), vis.map { it.timestampMs })
        // 같은 표본은 1분 버퍼에만 있고 실시간 버퍼에는 없다
        assertEquals(0, store.size(GraphInterval.REALTIME))
    }

    @Test
    fun oneMinuteBufferKeepsLast24HoursWithinCapacity() {
        val store = GraphSampleStore()
        var t = 0L
        for (i in 0 until 2000) {
            store.add(GraphInterval.ONE_MIN, t, 100.0 + i)
            t += 60_000L
        }
        val newest = (2000 - 1) * 60_000L
        // 24시간 = 1440 간격 + 1 점 = 1441 점 (버퍼 용량 1500 안)
        assertEquals(1441, store.size(GraphInterval.ONE_MIN))
        assertTrue(store.size(GraphInterval.ONE_MIN) <= GraphInterval.ONE_MIN.maxCapacity)
        val first = store.history(GraphInterval.ONE_MIN).let { h ->
            h.visibleSamples(newest, Long.MAX_VALUE / 4).first().timestampMs
        }
        assertEquals(newest - 24 * 3_600_000L, first)
        assertEquals(newest, store.last(GraphInterval.ONE_MIN)!!.timestampMs)
    }

    @Test
    fun tenMinuteBufferPrunesBeyond14DaysAndCapsAt2100Rows() {
        val store = GraphSampleStore()
        var t = 0L
        for (i in 0 until 2500) {
            store.add(GraphInterval.TEN_MIN, t, 200.0 + i)
            t += 600_000L
        }
        val newest = 2499L * 600_000L
        // 14일 = 144 * 14 = 2016 간격 + 1 점 = 2017 점 (용량 2100 안)
        assertEquals(2017, store.size(GraphInterval.TEN_MIN))
        val first = store.history(GraphInterval.TEN_MIN).let { h ->
            h.visibleSamples(newest, Long.MAX_VALUE / 4).first().timestampMs
        }
        assertEquals(newest - 14L * 24 * 3_600_000L, first)
        assertTrue(store.size(GraphInterval.TEN_MIN) <= GraphInterval.TEN_MIN.maxRows)
        assertEquals(newest, store.last(GraphInterval.TEN_MIN)!!.timestampMs)
    }

    @Test
    fun tenMinuteBufferRespects2100CapacityEvenWithinRetention() {
        // 10분 간격 2100개는 14.58일 — 보관 기간(14일) 안에 들어오도록 2099개를 먼저 채운다.
        val h = WeightHistory(
            capacity = GraphInterval.TEN_MIN.maxCapacity,
            maxAgeMs = Long.MAX_VALUE / 4,
            minSampleIntervalMs = GraphInterval.TEN_MIN.minSampleIntervalMs
        )
        for (i in 0 until 2100) h.add(i * 600_000L, i.toDouble())
        assertEquals(2100, h.size)
        h.add(2100 * 600_000L, 2100.0)
        assertEquals(2100, h.size)
        // 가장 오래된 표본(0ms)이 밀려나고 첫 표본은 1*600_000ms 가 된다
        val vis = h.visibleSamples(2100 * 600_000L, Long.MAX_VALUE / 4)
        assertEquals(600_000L, vis.first().timestampMs)
        assertEquals(2100 * 600_000L, vis.last().timestampMs)
    }

    @Test
    fun replaceAllRestoresSavedSamplesIntoModeBuffer() {
        val store = GraphSampleStore()
        // 다른 모드에 이미 표본이 있어도 서로 영향을 주지 않는다
        store.add(GraphInterval.TEN_MIN, 5_000L, 7.0)
        val saved = listOf(
            WeightSample(1_000L, 10.0),
            WeightSample(61_000L, 11.0),
            WeightSample(121_000L, 12.0)
        )
        store.replaceAll(GraphInterval.ONE_MIN, saved)
        assertEquals(3, store.size(GraphInterval.ONE_MIN))
        assertEquals(listOf(1_000L, 61_000L, 121_000L), store.windowSamples(GraphInterval.ONE_MIN, 121_000L, 200_000L).map { it.timestampMs })
        assertEquals(1, store.size(GraphInterval.TEN_MIN))

        // 다시 복원하면 이전 표본을 지우고 새 목록으로 바꾼다
        store.replaceAll(GraphInterval.ONE_MIN, listOf(WeightSample(500_000L, 20.0)))
        assertEquals(1, store.size(GraphInterval.ONE_MIN))
        assertEquals(20.0, store.last(GraphInterval.ONE_MIN)!!.weight, 0.0)
    }
}
