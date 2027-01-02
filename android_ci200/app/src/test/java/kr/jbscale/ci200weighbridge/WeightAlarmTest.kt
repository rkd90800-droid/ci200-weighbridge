package kr.jbscale.ci200weighbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

/**
 * v3.0.0 — SP1 / SP2 도달 · 과부하(OL) · 연결 끊김/수신 정지 알림 판정기([WeightAlarmEvaluator]) JVM 단위 테스트.
 *
 *  - SP1 · SP2 도달은 경계에서 한 번만(에지 트리거) 울리고, 조건이 유지되는 동안에는 다시 울리지 않는다
 *  - SP2 가 켜져 있는 동안에는 SP1 이 켜지지 않는다 (SP2 HIGH > SP1 WARN)
 *  - 빈 · 0 접점과 값이 없는 프레임으로는 울리지 않는다
 *  - 히스테리시스 밴드 안에서는 조건이 유지되고, 밴드 아래로 내려가야 꺼진다
 *  - 쿨다운 안에 꺼졌다 다시 켜져도 진동·비프(새 알림)는 다시 울리지 않는다
 *  - 과부하(OL) 는 HIGH, 해제되면 즉시 꺼진다
 *  - 연결 끊김/수신 정지는 이번 세션에서 한 번이라도 연결된 뒤에만 · 유예 시간 뒤에만 울린다
 *  - 닫기(확인)는 배너를 내리지만 조건이 꺼졌다 다시 켜지면 다시 뜬다
 *  - 사용 안 함 저울은 어떤 조건도 켜지 않는다 · 두 저울은 서로 독립이다
 */
class WeightAlarmTest {

    private fun bd(s: String) = BigDecimal(s)

    private fun input(
        index: Int = 1,
        label: String = "저울 1",
        enabled: Boolean = true,
        everConnected: Boolean = true,
        live: Boolean = true,
        dataDelayed: Boolean = false,
        overload: Boolean = false,
        weight: String? = "100",
        sp1: String? = "100",
        sp2: String? = "200"
    ): AlarmScaleInput = AlarmScaleInput(
        index = index,
        label = label,
        enabled = enabled,
        everConnected = everConnected,
        live = live,
        dataDelayed = dataDelayed,
        overload = overload,
        weightKg = weight?.let { bd(it) },
        sp1Kg = sp1?.let { bd(it) },
        sp2Kg = sp2?.let { bd(it) }
    )

    private fun evaluator(
        cooldownMs: Long = WeightAlarmEvaluator.DEFAULT_COOLDOWN_MS,
        hysteresis: String = "0.5",
        graceMs: Long = 0L
    ) = WeightAlarmEvaluator(cooldownMs = cooldownMs, hysteresisKg = bd(hysteresis), connLossGraceMs = graceMs)

    @Test
    fun constantsMatchBrief() {
        assertEquals(3_000L, WeightAlarmEvaluator.DEFAULT_COOLDOWN_MS)
        assertEquals(0, WeightAlarmEvaluator.DEFAULT_HYSTERESIS_KG.compareTo(BigDecimal("0.5")))
        assertEquals(2_000L, WeightAlarmEvaluator.DEFAULT_CONN_LOSS_GRACE_MS)
        // 같은 심각도 안의 표시 순서: 과부하 → SP2(HIGH), SP1 → 연결 끊김(WARN)
        assertTrue(AlarmKind.OVERLOAD.ordinal < AlarmKind.SP2_REACHED.ordinal)
        assertTrue(AlarmKind.SP2_REACHED.ordinal < AlarmKind.SP1_REACHED.ordinal)
        assertTrue(AlarmKind.SP1_REACHED.ordinal < AlarmKind.CONNECTION_LOST.ordinal)
        assertTrue(AlarmSeverity.HIGH.ordinal < AlarmSeverity.WARN.ordinal)
    }

    @Test
    fun sp1ReachedTriggersOnceOnRisingEdge() {
        val ev = evaluator()
        val below = input(weight = "99.9", sp1 = "100", sp2 = "200")
        val r0 = ev.update(1_000L, listOf(below))
        assertNull(r0.banner)
        assertTrue(r0.newlyTriggered.isEmpty())
        assertTrue(r0.active.isEmpty())

        val at = input(weight = "100", sp1 = "100", sp2 = "200")
        val r1 = ev.update(1_300L, listOf(at))
        assertEquals(1, r1.newlyTriggered.size)
        assertEquals(AlarmKind.SP1_REACHED, r1.newlyTriggered[0].kind)
        assertEquals(AlarmSeverity.WARN, r1.newlyTriggered[0].severity)
        assertEquals(AlarmKind.SP1_REACHED, r1.banner?.kind)
        assertTrue(r1.bannerText.contains("저울 1"))
        assertTrue(r1.bannerText.contains("SP1 도달"))
        assertTrue(r1.bannerText.contains("100"))
        assertFalse(r1.isHigh)

        // 같은 조건이 계속 유지되는 동안 0.3초마다 갱신해도 다시 울리지 않는다
        var t = 1_600L
        while (t <= 2_200L) {
            val again = ev.update(t, listOf(at))
            assertTrue("t=$t", again.newlyTriggered.isEmpty())
            assertNotNull("t=$t banner", again.banner)
            assertEquals(1, again.active.size)
            t += 300L
        }
    }

    @Test
    fun sp2TakesPriorityOverSp1() {
        val ev = evaluator()
        val r = ev.update(0L, listOf(input(weight = "250", sp1 = "100", sp2 = "200")))
        assertEquals(1, r.active.size)
        assertEquals(AlarmKind.SP2_REACHED, r.banner?.kind)
        assertEquals(AlarmSeverity.HIGH, r.banner?.severity)
        assertTrue(r.isHigh)
        assertTrue(r.bannerText.contains("SP2 도달"))
        assertTrue(ev.isActive(1, AlarmKind.SP2_REACHED))
        assertFalse(ev.isActive(1, AlarmKind.SP1_REACHED))
    }

    @Test
    fun sp1OnlyBetweenSp1AndSp2() {
        val ev = evaluator()
        val r = ev.update(0L, listOf(input(weight = "150", sp1 = "100", sp2 = "200")))
        assertEquals(AlarmKind.SP1_REACHED, r.banner?.kind)
        assertFalse(ev.isActive(1, AlarmKind.SP2_REACHED))
        assertTrue(ev.isActive(1, AlarmKind.SP1_REACHED))
    }

    @Test
    fun invalidOrZeroSetpointsAndMissingWeightNeverTrigger() {
        val ev = evaluator()
        assertTrue(ev.update(0L, listOf(input(weight = "500", sp1 = null, sp2 = null))).active.isEmpty())
        assertTrue(ev.update(100L, listOf(input(weight = "500", sp1 = "0", sp2 = "0"))).active.isEmpty())
        assertTrue(ev.update(200L, listOf(input(weight = "-3", sp1 = "-10", sp2 = "-20"))).active.isEmpty())
        // 중량이 없는 프레임(연결 대기·오류)으로는 접점 알림이 울리지 않는다
        assertTrue(ev.update(300L, listOf(input(weight = null, sp1 = "100", sp2 = "200"))).active.isEmpty())
        // 살아 있지 않으면(미연결) 접점 알림이 울리지 않는다 (연결된 적 없는 저울이라 연결 끊김도 없다)
        assertTrue(
            ev.update(400L, listOf(input(live = false, everConnected = false, weight = "500", sp1 = "100", sp2 = "200"))).active.isEmpty()
        )
    }

    @Test
    fun overloadTriggersHighAndClears() {
        val ev = evaluator()
        val r = ev.update(0L, listOf(input(overload = true, weight = null)))
        assertEquals(AlarmKind.OVERLOAD, r.banner?.kind)
        assertEquals(AlarmSeverity.HIGH, r.banner?.severity)
        assertTrue(r.bannerText.contains("과부하"))
        // 유지 중에는 다시 울리지 않는다
        assertTrue(ev.update(300L, listOf(input(overload = true, weight = null))).newlyTriggered.isEmpty())
        // 해제되면 즉시 꺼진다
        val cleared = ev.update(600L, listOf(input(overload = false, weight = "10")))
        assertNull(cleared.banner)
        assertFalse(ev.isActive(1, AlarmKind.OVERLOAD))
    }

    @Test
    fun hysteresisKeepsSp1UntilBelowBand() {
        val ev = evaluator(hysteresis = "0.5")
        ev.update(0L, listOf(input(weight = "100", sp1 = "100", sp2 = "200")))
        assertTrue(ev.isActive(1, AlarmKind.SP1_REACHED))

        // 기준 아래지만 히스테리시스 밴드 안(99.6 >= 99.5) → 유지
        val r1 = ev.update(300L, listOf(input(weight = "99.6", sp1 = "100", sp2 = "200")))
        assertTrue(ev.isActive(1, AlarmKind.SP1_REACHED))
        assertNotNull(r1.banner)
        assertTrue(r1.newlyTriggered.isEmpty())

        // 밴드 아래(99.4 < 99.5) → 해제
        val r2 = ev.update(600L, listOf(input(weight = "99.4", sp1 = "100", sp2 = "200")))
        assertFalse(ev.isActive(1, AlarmKind.SP1_REACHED))
        assertNull(r2.banner)
    }

    @Test
    fun sp2HeldDoesNotTriggerSp1() {
        val ev = evaluator(hysteresis = "0.5")
        ev.update(0L, listOf(input(weight = "200", sp1 = "100", sp2 = "200")))
        assertTrue(ev.isActive(1, AlarmKind.SP2_REACHED))

        // SP2 히스테리시스 밴드 안(199.7) — SP2 유지, SP1 은 켜지지 않는다
        val r1 = ev.update(300L, listOf(input(weight = "199.7", sp1 = "100", sp2 = "200")))
        assertTrue(ev.isActive(1, AlarmKind.SP2_REACHED))
        assertFalse(ev.isActive(1, AlarmKind.SP1_REACHED))
        assertEquals(1, r1.active.size)
        assertEquals(AlarmKind.SP2_REACHED, r1.banner?.kind)

        // SP2 밴드 아래(199.4) → SP2 해제, SP1 켜짐
        val r2 = ev.update(600L, listOf(input(weight = "199.4", sp1 = "100", sp2 = "200")))
        assertFalse(ev.isActive(1, AlarmKind.SP2_REACHED))
        assertTrue(ev.isActive(1, AlarmKind.SP1_REACHED))
        assertEquals(AlarmKind.SP1_REACHED, r2.banner?.kind)
    }

    @Test
    fun cooldownSuppressesRepeatedRisingEdges() {
        val ev = evaluator(cooldownMs = 3_000L, hysteresis = "0")
        val hi = input(weight = "150", sp1 = "100", sp2 = "200")
        val lo = input(weight = "50", sp1 = "100", sp2 = "200")
        val t0 = 10_000L

        assertTrue(ev.update(t0, listOf(hi)).newlyTriggered.isNotEmpty())
        ev.update(t0 + 500L, listOf(lo))
        assertFalse(ev.isActive(1, AlarmKind.SP1_REACHED))

        // 쿨다운 안(1.5초) 에 다시 켜짐 → 배너는 뜨지만 새 알림(진동·비프)은 없다
        val r1 = ev.update(t0 + 1_500L, listOf(hi))
        assertNotNull(r1.banner)
        assertTrue(r1.newlyTriggered.isEmpty())

        // 다시 꺼졌다가 쿨다운이 지난 뒤(3.6초) 켜짐 → 새 알림
        ev.update(t0 + 2_500L, listOf(lo))
        val r2 = ev.update(t0 + 3_600L, listOf(hi))
        assertEquals(1, r2.newlyTriggered.size)
        assertEquals(AlarmKind.SP1_REACHED, r2.newlyTriggered[0].kind)
    }

    @Test
    fun connectionLossOnlyAfterEverConnected() {
        val ev = evaluator()
        // 앱 시작 직후: 한 번도 연결된 적 없음 → 울리지 않는다
        val r0 = ev.update(0L, listOf(input(live = false, everConnected = false, weight = null)))
        assertNull(r0.banner)
        assertTrue(r0.active.isEmpty())

        // 연결됐다가 끊김 → 울린다
        ev.update(1_000L, listOf(input(live = true, weight = "10")))
        val r1 = ev.update(2_000L, listOf(input(live = false, everConnected = true, weight = null)))
        assertEquals(AlarmKind.CONNECTION_LOST, r1.banner?.kind)
        assertEquals(AlarmSeverity.WARN, r1.banner?.severity)
        assertTrue(r1.bannerText.contains("연결 끊김"))

        // 다시 연결되면 해제
        val r2 = ev.update(3_000L, listOf(input(live = true, weight = "10")))
        assertFalse(ev.isActive(1, AlarmKind.CONNECTION_LOST))
        assertNull(r2.banner)
    }

    @Test
    fun connectionLossWaitsForGracePeriod() {
        val ev = evaluator(graceMs = 2_000L)
        ev.update(0L, listOf(input(live = true, weight = "10")))
        // 끊긴 순간부터 2초 동안은 울리지 않는다 (설정 저장으로 채널이 잠깐 재시작할 때 오탐 방지)
        assertNull(ev.update(1_000L, listOf(input(live = false, weight = null))).banner)
        assertNull(ev.update(2_999L, listOf(input(live = false, weight = null))).banner)
        val r = ev.update(3_000L, listOf(input(live = false, weight = null)))
        assertEquals(AlarmKind.CONNECTION_LOST, r.banner?.kind)

        // 1초 만에 다시 연결되면 울리지 않는다
        val ev2 = evaluator(graceMs = 2_000L)
        ev2.update(0L, listOf(input(live = true, weight = "10")))
        assertNull(ev2.update(1_000L, listOf(input(live = false, weight = null))).banner)
        assertNull(ev2.update(2_000L, listOf(input(live = true, weight = "10"))).banner)
        assertFalse(ev2.isActive(1, AlarmKind.CONNECTION_LOST))
        // 그 뒤 다시 2초 넘게 끊기면 울린다
        assertNull(ev2.update(3_000L, listOf(input(live = false, weight = null))).banner)
        assertNotNull(ev2.update(5_000L, listOf(input(live = false, weight = null))).banner)
    }

    @Test
    fun dataDelayedCountsAsConnectionLoss() {
        val ev = evaluator()
        ev.update(0L, listOf(input(live = true, weight = "10")))
        val r = ev.update(300L, listOf(input(live = true, dataDelayed = true, weight = "10")))
        assertEquals(AlarmKind.CONNECTION_LOST, r.banner?.kind)
        assertTrue(r.bannerText.contains("수신 정지"))
    }

    @Test
    fun connectionLossSettingOffNeverTriggers() {
        val ev = evaluator()
        ev.update(0L, listOf(input(live = true, weight = "10")), connectionLossEnabled = true)
        val r = ev.update(300L, listOf(input(live = false, weight = null)), connectionLossEnabled = false)
        assertTrue(r.active.isEmpty())
        assertNull(r.banner)
        // 켜져 있던 연결 끊김 알림도 설정을 끄면 꺼진다
        val ev2 = evaluator()
        ev2.update(0L, listOf(input(live = true, weight = "10")))
        assertNotNull(ev2.update(300L, listOf(input(live = false, weight = null))).banner)
        assertNull(ev2.update(600L, listOf(input(live = false, weight = null)), connectionLossEnabled = false).banner)
    }

    @Test
    fun dismissHidesBannerUntilConditionReTriggers() {
        val ev = evaluator(cooldownMs = 0L, hysteresis = "0")
        val hi = input(weight = "250", sp1 = "100", sp2 = "200")
        val ok = input(weight = "10", sp1 = "100", sp2 = "200")

        ev.update(0L, listOf(hi))
        assertNotNull(ev.update(300L, listOf(hi)).banner)

        ev.dismiss()
        val r1 = ev.update(600L, listOf(hi))
        assertNull(r1.banner)
        assertTrue(r1.active.isEmpty())
        assertTrue(ev.isActive(1, AlarmKind.SP2_REACHED)) // 조건 자체는 살아 있다

        // 꺼졌다가 다시 켜지면 다시 뜬다
        ev.update(900L, listOf(ok))
        val r2 = ev.update(1_200L, listOf(hi))
        assertEquals(AlarmKind.SP2_REACHED, r2.banner?.kind)
        assertFalse(r2.newlyTriggered.isEmpty())
    }

    @Test
    fun acknowledgeSingleCondition() {
        val ev = evaluator()
        val s1 = input(index = 1, label = "저울 1", weight = "150")
        val s2 = input(index = 2, label = "저울 2", weight = "150")
        ev.update(0L, listOf(s1, s2))
        ev.acknowledge(1, AlarmKind.SP1_REACHED)
        val r1 = ev.update(300L, listOf(s1, s2))
        assertEquals(1, r1.active.size)
        assertEquals(2, r1.banner?.scaleIndex)
        ev.acknowledge(2, AlarmKind.SP1_REACHED)
        assertNull(ev.update(600L, listOf(s1, s2)).banner)
    }

    @Test
    fun disabledScaleNeverTriggersAndClearsExisting() {
        val ev = evaluator()
        val r = ev.update(
            0L,
            listOf(input(enabled = false, live = true, overload = true, weight = "999", sp1 = "100", sp2 = "200"))
        )
        assertTrue(r.active.isEmpty())

        // 켜져 있던 알림도 사용 안 함이 되면 꺼진다
        ev.update(0L, listOf(input(weight = "250")))
        assertTrue(ev.isActive(1, AlarmKind.SP2_REACHED))
        val r2 = ev.update(300L, listOf(input(enabled = false, live = true, weight = null)))
        assertTrue(r2.active.isEmpty())
        assertNull(r2.banner)
    }

    @Test
    fun twoScalesIndependentAndSortedByPriority() {
        val ev = evaluator()
        val s1 = input(index = 1, label = "저울 1", weight = "150", sp1 = "100", sp2 = "200") // SP1 (WARN)
        val s2 = input(index = 2, label = "저울 2", weight = "250", sp1 = "100", sp2 = "200") // SP2 (HIGH)
        val r = ev.update(0L, listOf(s1, s2))
        assertEquals(2, r.active.size)
        assertEquals(2, r.newlyTriggered.size)
        assertEquals(AlarmKind.SP2_REACHED, r.newlyTriggered[0].kind)
        assertEquals(AlarmKind.SP2_REACHED, r.banner?.kind)
        assertEquals(2, r.banner?.scaleIndex)
        assertTrue(r.bannerText.contains("저울 2"))
        assertTrue(r.bannerText.endsWith("외 1건"))

        // 저울 1 이 정상으로 돌아가도 저울 2 알림은 그대로 남는다
        val r2 = ev.update(300L, listOf(input(index = 1, label = "저울 1", weight = "10"), s2))
        assertEquals(1, r2.active.size)
        assertEquals(2, r2.banner?.scaleIndex)
        assertTrue(ev.isActive(2, AlarmKind.SP2_REACHED))
        assertFalse(ev.isActive(1, AlarmKind.SP1_REACHED))
    }

    @Test
    fun resetClearsEverything() {
        val ev = evaluator()
        ev.update(0L, listOf(input(weight = "250")))
        assertEquals(1, ev.activeCount())
        ev.reset()
        assertEquals(0, ev.activeCount())
        assertFalse(ev.isActive(1, AlarmKind.SP2_REACHED))
        // 초기화 뒤에는 같은 조건이라도 처음부터 다시 에지로 울린다
        val r = ev.update(300L, listOf(input(weight = "250")))
        assertNotNull(r.banner)
        assertEquals(1, r.newlyTriggered.size)
    }
}
