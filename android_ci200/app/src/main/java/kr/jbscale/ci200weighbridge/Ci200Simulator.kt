package kr.jbscale.ci200weighbridge

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.atomic.AtomicBoolean

/**
 * CI-200 계근대 시뮬레이터.
 *
 * 자동 사이클: 0kg 안정(ST, 3초) -> 목표까지 상승(US, 3초) -> 목표 유지(ST, 8초)
 *              -> 0kg 으로 하강(US, 3초) -> 다음 목표 ...
 * 실제 장비 없이 1차(ST 저장) -> 2차(하강/상승 중 다른 값) 흐름을 그대로 시험할 수 있다.
 */
class Ci200Simulator(
    private val onFrame: (Ci200Frame) -> Unit,
    private val onState: (String) -> Unit,
    private val deviceId: Int = 0,
    private val rateHz: Double = 10.0
) {
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    @Volatile
    private var forcedStatus: String? = null

    @Volatile
    private var currentWeight: Double = 0.0

    @Volatile
    private var zeroRequested: Boolean = false

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val t = Thread({ runLoop() }, "Ci200Simulator")
        t.isDaemon = true
        thread = t
        t.start()
    }

    fun stop() {
        running.set(false)
        thread?.interrupt()
        thread = null
    }

    fun isRunning(): Boolean = running.get()

    /** null(자동) / "ST" / "US" / "OL" 강제 (시험용). */
    fun setForcedStatus(status: String?) {
        forcedStatus = status
    }

    fun currentKg(): Double = currentWeight

    /** 원격 영점(ZERO) 요청 — 다음 프레임부터 0.0kg 안정(ST) 상태로 되돌린다. */
    fun zero() {
        currentWeight = 0.0
        zeroRequested = true
    }

    private fun runLoop() {
        onState("sim")
        val intervalMs = (1000.0 / rateHz.coerceAtLeast(1.0)).toLong().coerceAtLeast(20L)
        var last = System.nanoTime()
        var cycleElapsed = 0.0
        var cycleIndex = 0
        while (running.get()) {
            val now = System.nanoTime()
            val dt = (now - last) / 1_000_000_000.0
            last = now
            cycleElapsed += dt
            val target = TARGETS[cycleIndex % TARGETS.size]
            if (zeroRequested) {
                zeroRequested = false
                cycleElapsed = 0.0
                currentWeight = 0.0
            }
            val forced = forcedStatus
            var weight = 0.0
            var status = "ST"
            if (forced == "OL") {
                weight = 0.0
                status = "OL"
            } else if (forced == "US") {
                weight = currentWeight
                status = "US"
            } else if (forced == "ST") {
                weight = currentWeight
                status = "ST"
            } else {
                if (cycleElapsed < 3.0) {
                    weight = 0.0
                    status = "ST"
                } else if (cycleElapsed < 6.0) {
                    weight = target * ease((cycleElapsed - 3.0) / 3.0)
                    status = "US"
                } else if (cycleElapsed < 14.0) {
                    weight = target
                    status = "ST"
                } else if (cycleElapsed < 17.0) {
                    weight = target * (1.0 - ease((cycleElapsed - 14.0) / 3.0))
                    status = "US"
                } else {
                    cycleElapsed = 0.0
                    cycleIndex++
                    weight = 0.0
                    status = "ST"
                }
            }
            currentWeight = weight
            val frame = buildFrame(weight, status)
            if (frame != null) {
                try {
                    onFrame(frame)
                } catch (e: Exception) {
                    // 콜백 오류는 시뮬레이터를 멈추지 않는다
                }
            }
            try {
                Thread.sleep(intervalMs)
            } catch (e: InterruptedException) {
                break
            }
        }
        onState("disconnected")
    }

    private fun ease(t: Double): Double {
        val c = t.coerceIn(0.0, 1.0)
        return 1.0 - (1.0 - c) * (1.0 - c)
    }

    private fun buildFrame(weight: Double, status: String): Ci200Frame? {
        val rounded = BigDecimal.valueOf(weight).setScale(1, RoundingMode.HALF_UP)
        val stable = status == "ST"
        val zero = status != "OL" && kotlin.math.abs(weight) < 0.05
        val lamp = Ci200Protocol.buildLamp(stable = stable, gross = true, zero = zero)
        val raw = Ci200Protocol.encodeFrame(
            weight = if (status == "OL") null else rounded,
            status = status,
            mode = "GS",
            deviceId = deviceId,
            unit = "kg",
            lamp = lamp
        )
        return Ci200Protocol.tryParse(raw)
    }

    companion object {
        private val TARGETS = doubleArrayOf(12450.0, 8730.0, 15680.0)
    }
}
