package kr.jbscale.ci200weighbridge

/**
 * v2.2.1 — 저울 한 대의 **수신 정지 감시기(Stale-Data Watchdog)**. 순수 Kotlin (Android 의존 없음).
 *
 * 5G + NetEye S4101WD 환경에서 중량 프레임이 간헐적으로 멈춘 채 연결만 살아 있는 경우를 잡아
 * 5초(정확히는 `max(5000ms, poll_interval_ms × 5)`) 동안 **유효한 중량 프레임도 명령 메아리도**
 * 들어오지 않으면 그 채널만 조용히 재연결하도록 판단한다.
 *
 *  - [connected] 는 TCP 클라이언트 접속됨 또는 TCP 서버에 클라이언트(NetEye)가 붙어 있을 때만 true.
 *  - [paused] 는 사용자가 연결을 끊었거나 사용 안 함으로 둔 상태 — 절대 재연결하지 않는다.
 *  - [simMode] 는 시뮬레이터 — 절대 재연결하지 않는다.
 *  - 재연결 시도 뒤에는 [RECONNECT_COOLDOWN_MS] (6초) 쿨다운을 둬서 NetEye 에 재연결 폭주를 만들지 않는다.
 *  - 제어 명령(영점·인쇄·접점)을 보내면 [onCommandSent] 로 1.5초 유예를 둬 명령을 기다리는 동안
 *    수신 정지로 오인해 재연결하지 않는다.
 *  - 연결되는 순간([setConnected] true)과 재연결 시도 순간([markReconnect])에 수신 기준 시각을
 *    새로 잡아 곧바로 다시 트리거되지 않게 한다.
 *
 * 이 클래스는 시계를 인자([nowMs])로만 받으므로 JVM 단위 테스트에서 시간을 마음대로 흘려 시험할 수 있다.
 */
class StaleWatchdog(
    private val staleReconnectMs: Long = STALE_RECONNECT_MS,
    private val reconnectCooldownMs: Long = RECONNECT_COOLDOWN_MS,
    private val dataDelayedMs: Long = DATA_DELAYED_MS,
    private val commandGraceMs: Long = COMMAND_GRACE_MS
) {
    /** 마지막으로 유효한 중량 프레임 또는 명령 메아리를 받은 시각 (System.currentTimeMillis 기준). */
    @Volatile
    var lastRxMs: Long = 0L
        private set

    /** 마지막 자동 재연결 시도 시각. 아직 시도한 적이 없으면 [NEVER_RECONNECTED]. */
    @Volatile
    var lastReconnectMs: Long = NEVER_RECONNECTED
        private set

    /** TCP 클라이언트 접속됨 또는 TCP 서버에 클라이언트가 붙어 데이터를 받는 상태. */
    @Volatile
    var connected: Boolean = false
        private set

    /** 사용자가 수동으로 끊었거나 사용 안 함 — 재연결하지 않는다. */
    @Volatile
    var paused: Boolean = false
        private set

    /** 내장 시뮬레이터 모드 — 재연결하지 않는다. */
    @Volatile
    var simMode: Boolean = false
        private set

    /** 현재 적용 중인 중량 요청 간격(ms). 길면 정지 판정도 그에 맞춰 늘어난다. */
    @Volatile
    var pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS
        private set

    /** 재연결해도 되는 정지 기준 시간 — 최소 5초, 요청 간격이 길면 그 5배까지 늘린다. */
    @Volatile
    private var silentSinceMs: Long = 0L

    /** 제어 명령 송신 뒤 이 시각까지는 재연결하지 않는다 (명령 처리 유예 1.5초). */
    @Volatile
    private var graceUntilMs: Long = 0L

    /** 수신 정지 판정 기준 시간(ms) = max(5000, pollIntervalMs × 5). */
    val staleThresholdMs: Long
        get() = maxOf(staleReconnectMs, pollIntervalMs * POLL_SCALE_FACTOR)

    /** 연결 상태가 바뀔 때 부른다. 연결되면 그 시각을 수신 기준으로 새로 잡는다. */
    @Synchronized
    fun setConnected(nowMs: Long, connected: Boolean) {
        if (this.connected == connected) return
        this.connected = connected
        if (connected) {
            lastRxMs = nowMs
            silentSinceMs = nowMs
        }
    }

    @Synchronized
    fun setPaused(paused: Boolean) {
        this.paused = paused
    }

    @Synchronized
    fun setSimMode(simMode: Boolean) {
        this.simMode = simMode
    }

    @Synchronized
    fun setPollIntervalMs(intervalMs: Long) {
        pollIntervalMs = intervalMs.coerceAtLeast(1L)
    }

    /** 유효한 중량 프레임 또는 명령 메아리를 받았을 때 부른다. */
    @Synchronized
    fun onRx(nowMs: Long) {
        lastRxMs = nowMs
        silentSinceMs = nowMs
    }

    /** 영점·인쇄·접점 같은 제어 명령을 보냈을 때 부른다 — 1.5초 동안 재연결을 유예한다. */
    @Synchronized
    fun onCommandSent(nowMs: Long) {
        graceUntilMs = maxOf(graceUntilMs, nowMs + commandGraceMs)
    }

    /** 자동 재연결을 시작할 때 부른다 — 쿨다운과 수신 기준 시각을 이 시점으로 잡는다. */
    @Synchronized
    fun markReconnect(nowMs: Long) {
        lastReconnectMs = nowMs
        silentSinceMs = nowMs
    }

    /** 지금 자동 재연결해야 하는가? */
    @Synchronized
    fun shouldReconnect(nowMs: Long): Boolean {
        if (!connected || paused || simMode) return false
        if (nowMs - silentSinceMs < staleThresholdMs) return false
        if (nowMs < graceUntilMs) return false
        if (lastReconnectMs != NEVER_RECONNECTED && nowMs - lastReconnectMs < reconnectCooldownMs) return false
        return true
    }

    /**
     * 화면에 `수신 지연` 을 조용히 띄울지 — 연결되어 있고 시뮬레이터·일시정지가 아니면서
     * 마지막 수신 뒤 3,000ms 를 **넘었을 때** true.
     */
    @Synchronized
    fun isDataDelayed(nowMs: Long): Boolean {
        if (!connected || paused || simMode) return false
        return nowMs - lastRxMs > dataDelayedMs
    }

    /** 채널이 완전히 멈췄을 때(화면 종료 등) 상태를 비운다. */
    @Synchronized
    fun reset() {
        lastRxMs = 0L
        lastReconnectMs = NEVER_RECONNECTED
        connected = false
        paused = false
        simMode = false
        pollIntervalMs = DEFAULT_POLL_INTERVAL_MS
        silentSinceMs = 0L
        graceUntilMs = 0L
    }

    companion object {
        /** 이만큼 수신이 없으면 자동 재연결한다. */
        const val STALE_RECONNECT_MS = 5_000L

        /** 자동 재연결 시도 사이의 최소 간격 — NetEye 재연결 폭주 방지. */
        const val RECONNECT_COOLDOWN_MS = 6_000L

        /** 이만큼 수신이 없으면 카드에 `수신 지연` 을 조용히 표시한다. */
        const val DATA_DELAYED_MS = 3_000L

        /** 제어 명령 송신 뒤 재연결을 유예하는 시간. */
        const val COMMAND_GRACE_MS = 1_500L

        /** 정지 판정을 요청 간격의 몇 배로 늘릴지 — 최소 [STALE_RECONNECT_MS] 보다 짧아지지 않는다. */
        const val POLL_SCALE_FACTOR = 5L

        const val DEFAULT_POLL_INTERVAL_MS = 300L

        /** 아직 자동 재연결을 시도한 적 없음. */
        const val NEVER_RECONNECTED = Long.MIN_VALUE
    }
}
