package kr.jbscale.ci200weighbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1.0.7 실시간 중량 그래프 — 링 버퍼·창 자르기·통계·Y축 자동 눈금·SP 기준선 파싱 단위 테스트. */
class WeightGraphModelTest {

    private fun samples(vararg pairs: Pair<Long, Double>): List<WeightSample> =
        pairs.map { WeightSample(it.first, it.second) }

    // ------------------------------------------------------------------
    // WeightHistory — 링 버퍼
    // ------------------------------------------------------------------
    @Test
    fun ringBufferDropsOldestBeyondCapacity() {
        val h = WeightHistory(capacity = 3, maxAgeMs = 1_000_000L, minSampleIntervalMs = 0L)
        for (i in 1..5) h.add(i * 200L, i * 10.0)
        assertEquals(3, h.size)
        assertEquals(50.0, h.last()!!.weight, 0.0)
        val vis = h.visibleSamples(10_000L, 10_000L)
        assertEquals(listOf(600L, 800L, 1_000L), vis.map { it.timestampMs })
        assertEquals(listOf(30.0, 40.0, 50.0), vis.map { it.weight })
    }

    @Test
    fun rapidSamplesCoalesceIntoBucketKeepingOriginalTimestamp() {
        val h = WeightHistory(capacity = 3200, maxAgeMs = 320_000L, minSampleIntervalMs = 100L)
        // 0ms 에 1.0 → 30ms 2.0, 60ms 3.0 은 같은 칸이라 값만 바뀐다 (시각은 0 유지)
        assertTrue(h.add(0L, 1.0))
        assertTrue(h.add(30L, 2.0))
        assertTrue(h.add(60L, 3.0))
        // 120ms 는 새 칸
        assertTrue(h.add(120L, 4.0))
        // 150ms 는 120ms 칸의 값을 바꾼다
        assertTrue(h.add(150L, 5.0))
        assertTrue(h.add(250L, 6.0))
        val vis = h.visibleSamples(1_000L, 1_000L)
        assertEquals(listOf(0L, 120L, 250L), vis.map { it.timestampMs })
        assertEquals(listOf(3.0, 5.0, 6.0), vis.map { it.weight })
        assertEquals(3, h.size)
    }

    @Test
    fun rejectsNonFiniteWeightsAndHandlesBackwardClock() {
        val h = WeightHistory(capacity = 10, maxAgeMs = 100_000L, minSampleIntervalMs = 100L)
        assertFalse(h.add(0L, Double.NaN))
        assertFalse(h.add(0L, Double.POSITIVE_INFINITY))
        assertTrue(h.isEmpty())
        assertTrue(h.add(1_000L, 12.5))
        // 시계가 뒤로 간 표본은 순서를 깨지 않고 마지막 점 값만 바꾼다
        assertTrue(h.add(500L, -22.0))
        assertEquals(1, h.size)
        assertEquals(1_000L, h.last()!!.timestampMs)
        assertEquals(-22.0, h.last()!!.weight, 0.0)
    }

    @Test
    fun prunesSamplesOlderThanMaxAge() {
        val h = WeightHistory(capacity = 100, maxAgeMs = 1_000L, minSampleIntervalMs = 100L)
        h.add(0L, 1.0)
        h.add(500L, 2.0)
        h.add(1_200L, 3.0)
        // 1200 - 0 > 1000 → 0ms 표본은 버려진다
        val vis = h.visibleSamples(1_200L, 5_000L)
        assertEquals(listOf(500L, 1_200L), vis.map { it.timestampMs })
    }

    @Test
    fun fiveMinutesOfRapidSamplesFitInDefaultBuffer() {
        // 50ms(20 Hz) 간격으로 5분 = 6000번 들어와도 100ms 칸으로 합쳐져 약 3001개 → 5분 창을 모두 담는다
        val h = WeightHistory()
        var t = 0L
        for (i in 0..6000) {
            h.add(t, 100.0 + (i % 50))
            t += 50L
        }
        val now = 300_000L
        val vis = h.visibleSamples(now, 300_000L)
        assertTrue("size=${h.size}", h.size in 3000..WeightHistory.DEFAULT_CAPACITY)
        assertEquals(0L, vis.first().timestampMs)
        assertEquals(now, vis.last().timestampMs)
        assertTrue(vis.size >= 3000)
    }

    @Test
    fun visibleSamplesClipsWindowAndAddsAnchorPoint() {
        val h = WeightHistory(capacity = 100, maxAgeMs = 1_000_000L, minSampleIntervalMs = 0L)
        for (i in 0..10) h.add(i * 1_000L, i.toDouble())
        // now=10_000, 5초 창 → 시작 5_000. 바로 앞 4_000 표본이 앵커로 맨 앞에 붙는다
        val vis = h.visibleSamples(10_000L, 5_000L)
        assertEquals(listOf(4_000L, 5_000L, 6_000L, 7_000L, 8_000L, 9_000L, 10_000L), vis.map { it.timestampMs })
        // 창 안 표본만(앵커 제외)
        val win = h.windowSamples(10_000L, 5_000L)
        assertEquals(6, win.size)
        assertEquals(5_000L, win.first().timestampMs)
        // 표본이 없을 때
        assertTrue(WeightHistory().visibleSamples(1_000L, 60_000L).isEmpty())
    }

    // ------------------------------------------------------------------
    // graphStats — 최소·최대·현재·개수·경과
    // ------------------------------------------------------------------
    @Test
    fun statsOverWindowIgnoreOutOfWindowSamples() {
        val list = samples(
            0L to 999.0,      // 창 밖
            5_000L to -22.0,
            6_000L to 346.0,
            7_000L to 120.0
        )
        val st = WeightGraphMath.graphStats(list, nowMs = 10_000L, windowMs = 5_000L)
        assertEquals(-22.0, st.min!!, 0.0)
        assertEquals(346.0, st.max!!, 0.0)
        assertEquals(120.0, st.current!!, 0.0)
        assertEquals(3, st.count)
        assertEquals(5_000L, st.elapsedMs)
    }

    @Test
    fun statsEmptyWhenNoSamplesInWindow() {
        val st = WeightGraphMath.graphStats(samples(0L to 10.0), nowMs = 100_000L, windowMs = 60_000L)
        assertNull(st.min)
        assertNull(st.max)
        assertNull(st.current)
        assertEquals(0, st.count)
        assertEquals(0L, st.elapsedMs)
    }

    @Test
    fun statsIncludeNegativeWeights() {
        val list = samples(1_000L to -22.0, 1_100L to -10.0, 1_200L to -30.0)
        val st = WeightGraphMath.graphStats(list, 2_000L, 60_000L)
        assertEquals(-30.0, st.min!!, 0.0)
        assertEquals(-10.0, st.max!!, 0.0)
        assertEquals(-30.0, st.current!!, 0.0)
        assertEquals(3, st.count)
        assertEquals(1_000L, st.elapsedMs)
    }

    // ------------------------------------------------------------------
    // parseSetpoint — SP1 / SP2 입력칸 값
    // ------------------------------------------------------------------
    @Test
    fun parseSetpointHandlesCommonInputs() {
        assertEquals(200.0, WeightGraphMath.parseSetpoint("200")!!, 0.0)
        assertEquals(350.0, WeightGraphMath.parseSetpoint(" 350 ")!!, 0.0)
        assertEquals(1500.0, WeightGraphMath.parseSetpoint("1,500")!!, 0.0)
        assertEquals(12.5, WeightGraphMath.parseSetpoint("12.5")!!, 0.0)
        assertEquals(-22.0, WeightGraphMath.parseSetpoint("-22")!!, 0.0)
        assertNull(WeightGraphMath.parseSetpoint(null))
        assertNull(WeightGraphMath.parseSetpoint(""))
        assertNull(WeightGraphMath.parseSetpoint("   "))
        assertNull(WeightGraphMath.parseSetpoint("abc"))
        assertNull(WeightGraphMath.parseSetpoint("1.2.3"))
        assertNull(WeightGraphMath.parseSetpoint("NaN"))
        assertNull(WeightGraphMath.parseSetpoint("Infinity"))
    }

    // ------------------------------------------------------------------
    // niceStep · computeYAxis — Y축 자동 눈금
    // ------------------------------------------------------------------
    @Test
    fun niceStepRoundsUpTo125Series() {
        assertEquals(1.0, WeightGraphMath.niceStep(1.0), 0.0)
        assertEquals(2.0, WeightGraphMath.niceStep(1.1), 0.0)
        assertEquals(2.0, WeightGraphMath.niceStep(2.0), 0.0)
        assertEquals(5.0, WeightGraphMath.niceStep(2.1), 0.0)
        assertEquals(5.0, WeightGraphMath.niceStep(5.0), 0.0)
        assertEquals(10.0, WeightGraphMath.niceStep(5.1), 0.0)
        assertEquals(10.0, WeightGraphMath.niceStep(7.425), 0.0)
        assertEquals(0.05, WeightGraphMath.niceStep(0.03), 1e-12)
        assertEquals(0.2, WeightGraphMath.niceStep(0.2), 1e-12)
        assertEquals(100.0, WeightGraphMath.niceStep(96.25), 1e-9)
        assertEquals(1.0, WeightGraphMath.niceStep(0.0), 0.0)
        assertEquals(1.0, WeightGraphMath.niceStep(-5.0), 0.0)
    }

    @Test
    fun yAxisEmptySamplesUsesDefaultRange() {
        val r = WeightGraphMath.computeYAxis(emptyList())
        assertEquals(0.0, r.min, 0.0)
        assertEquals(10.0, r.max, 0.0)
        assertEquals(5.0, r.step, 0.0)
    }

    @Test
    fun yAxisConstantWeightExpandsToReadableSpanAndIncludesNearbySp() {
        val data = List(10) { WeightSample(1_000L + it * 100L, 346.0) }
        val r = WeightGraphMath.computeYAxis(data, sp1 = 200.0, sp2 = 350.0)
        assertTrue("span=${r.span}", r.span >= 5.0)
        assertTrue(r.contains(346.0))
        assertTrue("SP2 350 should be visible: $r", r.contains(350.0))
        assertFalse("far SP1 200 must not stretch the axis: $r", r.contains(200.0))
        assertEquals(5.0, r.step, 0.0)
        assertEquals(335.0, r.min, 1e-9)
        assertEquals(360.0, r.max, 1e-9)
    }

    @Test
    fun yAxisZeroTo346WithSp1AndSp2FitsBothSetpointsWithoutGoingNegative() {
        val data = listOf(WeightSample(0L, 0.0), WeightSample(1_000L, 173.0), WeightSample(2_000L, 346.0))
        val r = WeightGraphMath.computeYAxis(data, sp1 = 200.0, sp2 = 350.0)
        assertEquals(0.0, r.min, 0.0)
        assertEquals(400.0, r.max, 0.0)
        assertEquals(100.0, r.step, 0.0)
        assertTrue(r.contains(200.0))
        assertTrue(r.contains(350.0))
        assertTrue(r.contains(346.0))
    }

    @Test
    fun yAxisTinyWeightIsNotFlattenedByHugeSetpoint() {
        val data = listOf(WeightSample(0L, 0.0), WeightSample(1_000L, 0.24), WeightSample(2_000L, 0.50))
        val r = WeightGraphMath.computeYAxis(data, sp1 = 200.0, sp2 = 350.0)
        assertTrue("huge SP must not stretch tiny axis: $r", r.max <= 1.0)
        assertTrue(r.contains(0.5))
        assertFalse(r.contains(200.0))
        assertEquals(0.6, r.max, 1e-9)
        assertEquals(0.2, r.step, 1e-9)
    }

    @Test
    fun yAxisConstantNegativeWeight() {
        val data = List(5) { WeightSample(it * 100L, -22.0) }
        val r = WeightGraphMath.computeYAxis(data, sp1 = null, sp2 = null)
        assertEquals(-23.0, r.min, 1e-9)
        assertEquals(-21.0, r.max, 1e-9)
        assertEquals(0.5, r.step, 1e-9)
        assertTrue(r.contains(-22.0))
        assertFalse(r.contains(0.0))
    }

    @Test
    fun yAxisZeroCrossingRange() {
        val data = listOf(WeightSample(0L, -22.0), WeightSample(1_000L, 5.0))
        val r = WeightGraphMath.computeYAxis(data)
        assertEquals(-30.0, r.min, 0.0)
        assertEquals(10.0, r.max, 0.0)
        assertEquals(10.0, r.step, 0.0)
        val ticks = r.tickValues()
        assertEquals(listOf(-30.0, -20.0, -10.0, 0.0, 10.0), ticks)
        assertTrue(ticks.contains(0.0))
    }

    @Test
    fun yAxisFractionAndTicks() {
        val r = YAxisRange(-10.0, 10.0, 5.0)
        assertEquals(0f, r.fractionOf(-10.0), 1e-6f)
        assertEquals(1f, r.fractionOf(10.0), 1e-6f)
        assertEquals(0.5f, r.fractionOf(0.0), 1e-6f)
        // 범위 밖은 0..1 로 자른다
        assertEquals(0f, r.fractionOf(-99.0), 1e-6f)
        assertEquals(1f, r.fractionOf(99.0), 1e-6f)
        assertEquals(listOf(-10.0, -5.0, 0.0, 5.0, 10.0), r.tickValues())
        assertTrue(r.contains(5.0))
        assertTrue(r.contains(-10.0))
        assertFalse(r.contains(10.1))
        // 폭이 0 인 범위는 안전하게 0
        assertEquals(0f, YAxisRange(5.0, 5.0, 1.0).fractionOf(5.0), 0f)
    }

    @Test
    fun yAxisTicksNeverExceedMaxAndStepIsPositive() {
        val data = listOf(WeightSample(0L, 12_345.0), WeightSample(1_000L, 12_350.0))
        val r = WeightGraphMath.computeYAxis(data)
        assertTrue(r.step > 0.0)
        assertTrue(r.span > 0.0)
        val ticks = r.tickValues()
        assertNotNull(ticks)
        assertTrue(ticks.size in 2..12)
        assertEquals(r.min, ticks.first(), 1e-9)
        assertTrue(ticks.last() <= r.max + 1e-6)
        assertTrue(r.contains(12_345.0) && r.contains(12_350.0))
    }
}
