package kr.jbscale.ci200weighbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v2.2.1 — 수신 정지 감시기(StaleWatchdog) JVM 단위 테스트.
 *
 *  - 정상 수신이 이어지면 절대 재연결하지 않는다
 *  - 5초 정지하면 정확히 한 번 트리거, 재연결 시도 뒤 6초 쿨다운으로 폭주를 막는다
 *  - 제어 명령 송신 유예(1.5초) 중에는 재연결하지 않는다
 *  - 시뮬레이터 / 일시정지 / 미연결 상태에서는 재연결하지 않는다
 *  - `수신 지연` 은 마지막 수신 뒤 3초를 넘었을 때만 true
 *  - 요청 간격이 길면 정지 기준이 그 5배까지 늘어난다
 *  - 두 채널(두 감시기)은 서로 영향을 주지 않는다
 */
class StaleWatchdogTest {

    private fun connected(nowMs: Long = 0L, pollMs: Long = 300L): StaleWatchdog {
        val w = StaleWatchdog()
        w.setPollIntervalMs(pollMs)
        w.setConnected(nowMs, true)
        return w
    }

    @Test
    fun constantsMatchBrief() {
        assertEquals(5_000L, StaleWatchdog.STALE_RECONNECT_MS)
        assertEquals(6_000L, StaleWatchdog.RECONNECT_COOLDOWN_MS)
        assertEquals(3_000L, StaleWatchdog.DATA_DELAYED_MS)
        assertEquals(1_500L, StaleWatchdog.COMMAND_GRACE_MS)
        assertEquals(5_000L, StaleWatchdog().staleThresholdMs)
        assertEquals(StaleWatchdog.NEVER_RECONNECTED, StaleWatchdog().lastReconnectMs)
    }

    @Test
    fun healthyFramesNeverTrigger() {
        val w = connected(0L)
        var t = 0L
        while (t <= 60_000L) {
            w.onRx(t)
            assertFalse("t=$t", w.shouldReconnect(t))
            assertFalse("t=$t (+4999)", w.shouldReconnect(t + 4_999L))
            assertFalse("t=$t isDataDelayed", w.isDataDelayed(t))
            t += 1_000L
        }
    }

    @Test
    fun fiveSecondSilenceTriggersOnce() {
        val w = connected(0L)
        assertFalse(w.shouldReconnect(4_999L))
        assertTrue(w.shouldReconnect(5_000L))

        // 자동 재연결을 시작하면 쿨다운 6초 동안은 다시 트리거되지 않는다
        w.markReconnect(5_000L)
        var t = 5_001L
        while (t < 11_000L) {
            assertFalse("cooldown t=$t", w.shouldReconnect(t))
            t += 100L
        }
        // 쿨다운이 끝난 뒤에도 여전히 정지 상태면 그때 한 번만 다시 시도한다
        assertTrue(w.shouldReconnect(11_000L))
        w.markReconnect(11_000L)
        assertFalse(w.shouldReconnect(11_001L))
        assertFalse(w.shouldReconnect(16_999L))
    }

    @Test
    fun cooldownPreventsReconnectStorm() {
        val w = connected(0L)
        var attempts = 0
        var lastAttempt = -1L
        var t = 0L
        while (t <= 30_000L) {
            if (w.shouldReconnect(t)) {
                attempts++
                if (lastAttempt >= 0L) {
                    assertTrue("시도 간격이 6초 미만: ${t - lastAttempt}ms", t - lastAttempt >= 6_000L)
                }
                lastAttempt = t
                w.markReconnect(t)
            }
            t += 100L
        }
        // 30초 동안 수신이 전혀 없을 때: 5초 → 이후 6초마다 = 5, 11, 17, 23, 29초 (5번)
        assertEquals(5, attempts)
        assertEquals(29_000L, lastAttempt)
    }

    @Test
    fun commandGracePreventsSpuriousTrigger() {
        val w = connected(0L)
        w.onRx(0L)
        // 4.8초에 영점·인쇄·접점 명령을 보내면 1.5초 유예 → 6.3초 전에는 재연결하지 않는다
        w.onCommandSent(4_800L)
        assertFalse(w.shouldReconnect(5_000L))
        assertFalse(w.shouldReconnect(6_299L))
        assertTrue(w.shouldReconnect(6_300L))
    }

    @Test
    fun earlyCommandDoesNotDelayBeyondSilenceThreshold() {
        val w = connected(0L)
        w.onCommandSent(500L) // 유예는 2초까지 — 5초 정지 기준보다 짧다
        assertFalse(w.shouldReconnect(4_999L))
        assertTrue(w.shouldReconnect(5_000L))
    }

    @Test
    fun commandGraceIsExtendedWhenAnotherCommandIsSent() {
        val w = connected(0L)
        w.onCommandSent(4_600L) // 6.1초까지
        w.onCommandSent(4_900L) // 6.4초까지
        assertFalse(w.shouldReconnect(6_300L))
        assertTrue(w.shouldReconnect(6_400L))
    }

    @Test
    fun simPausedDisconnectedNeverTrigger() {
        // 시뮬레이터 모드
        val sim = StaleWatchdog()
        sim.setPollIntervalMs(300L)
        sim.setConnected(0L, true)
        sim.setSimMode(true)
        assertFalse(sim.shouldReconnect(60_000L))
        assertFalse(sim.isDataDelayed(60_000L))

        // 일시정지 (사용 안 함 · 수동 연결 해제)
        val paused = StaleWatchdog()
        paused.setPollIntervalMs(300L)
        paused.setConnected(0L, true)
        paused.setPaused(true)
        assertFalse(paused.shouldReconnect(60_000L))
        assertFalse(paused.isDataDelayed(60_000L))

        // 연결 안 됨 (TCP 서버 대기 중 포함)
        val off = StaleWatchdog()
        assertFalse(off.shouldReconnect(60_000L))
        off.setConnected(1_000L, true)
        off.setConnected(2_000L, false)
        assertFalse(off.shouldReconnect(60_000L))
        assertFalse(off.isDataDelayed(60_000L))
    }

    @Test
    fun connectStartsFreshSilenceClock() {
        val w = StaleWatchdog()
        w.setPollIntervalMs(300L)
        w.setConnected(10_000L, true)
        assertFalse(w.shouldReconnect(14_999L))
        assertTrue(w.shouldReconnect(15_000L))

        // 끊겼다가 다시 연결되면 그 시각부터 새로 5초를 센다
        w.setConnected(15_000L, false)
        w.setConnected(20_000L, true)
        assertFalse(w.shouldReconnect(24_999L))
        assertTrue(w.shouldReconnect(25_000L))
    }

    @Test
    fun dataDelayedThresholdAtThreeSeconds() {
        val w = connected(0L)
        assertFalse(w.isDataDelayed(3_000L))
        assertTrue(w.isDataDelayed(3_001L))

        // 수신이 들어오면 지연 표시가 바로 사라지고 다시 3초를 센다
        w.onRx(4_000L)
        assertFalse(w.isDataDelayed(4_000L))
        assertFalse(w.isDataDelayed(7_000L))
        assertTrue(w.isDataDelayed(7_001L))

        // 3초 지연은 5초 정지 기준보다 먼저 나타나되 재연결은 아직 하지 않는다
        assertFalse(w.shouldReconnect(7_001L))
    }

    @Test
    fun pollIntervalScalesStaleThreshold() {
        val fast = connected(0L, 300L)
        assertEquals(5_000L, fast.staleThresholdMs)
        assertFalse(fast.shouldReconnect(4_999L))
        assertTrue(fast.shouldReconnect(5_000L))

        // 요청 간격 1000ms — 요청 5회(5초)보다 짧아지지 않는다
        val oneSecond = connected(0L, 1_000L)
        assertEquals(5_000L, oneSecond.staleThresholdMs)
        assertFalse(oneSecond.shouldReconnect(4_999L))
        assertTrue(oneSecond.shouldReconnect(5_000L))

        // 요청 간격이 더 길면 정지 기준도 poll × 5 로 늘어난다 (2000ms → 10초)
        val slow = connected(0L, 2_000L)
        assertEquals(10_000L, slow.staleThresholdMs)
        assertFalse(slow.shouldReconnect(9_999L))
        assertTrue(slow.shouldReconnect(10_000L))

        // 실행 중 간격을 바꿔도 즉시 반영된다
        val live = connected(0L, 300L)
        live.setPollIntervalMs(2_000L)
        assertEquals(10_000L, live.staleThresholdMs)
        assertFalse(live.shouldReconnect(5_000L))
        assertTrue(live.shouldReconnect(10_000L))
    }

    @Test
    fun perChannelIndependence() {
        val ch1 = connected(0L)
        val ch2 = connected(0L)

        // 저울 1만 1초마다 계속 수신한다
        for (t in 1_000L..20_000L step 1_000L) {
            ch1.onRx(t)
            assertFalse("ch1 t=$t", ch1.shouldReconnect(t))
        }
        // 저울 2는 한 번도 받지 못해 5초에 트리거 — 저울 1의 수신에 영향받지 않는다
        assertTrue(ch2.shouldReconnect(5_000L))
        assertTrue(ch2.shouldReconnect(20_000L))
        assertEquals(0L, ch2.lastRxMs)
        assertEquals(20_000L, ch1.lastRxMs)

        // 저울 2의 재연결·수신이 저울 1에 영향을 주지 않는다
        ch2.markReconnect(20_000L)
        ch1.onRx(30_000L)
        assertFalse(ch1.shouldReconnect(30_000L))
        assertTrue(ch2.shouldReconnect(26_000L))
        assertFalse(ch2.shouldReconnect(25_999L))
    }

    @Test
    fun resetClearsMonitoringState() {
        val w = connected(0L)
        w.onRx(1_000L)
        w.onCommandSent(2_000L)
        w.markReconnect(5_000L)
        w.reset()
        assertEquals(0L, w.lastRxMs)
        assertEquals(StaleWatchdog.NEVER_RECONNECTED, w.lastReconnectMs)
        assertFalse(w.connected)
        assertFalse(w.paused)
        assertFalse(w.simMode)
        assertFalse(w.shouldReconnect(100_000L))
    }
}
