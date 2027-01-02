package kr.jbscale.ci200weighbridge

import android.os.Handler
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** 통신 모니터 콘솔 한 줄. */
data class MonitorEntry(val time: String, val text: String)

/** 보낸 제어 명령(접점·영점)의 저울 메아리 확인 결과. */
data class AckOutcome(
    val confirmed: Boolean,
    val command: PendingCommand,
    val echo: CommandEcho?,
    val timestampMs: Long,
    val simulated: Boolean
)

/**
 * v2.1.0 — 저울 한 대(저울 1 / 저울 2)의 **완전 독립 통신 채널**.
 *
 * 채널마다 따로 가진다:
 *  - 시뮬레이터 / TCP 서버 / TCP 클라이언트 소스와 상태·접속 IP·포트
 *  - 중량 요청(D{dd}KW) 폴링 스레드·잠금·일시정지 창
 *  - 제어 명령(D{dd}KZ·D{dd}S…) 송신 스레드
 *  - 저울 메아리 ACK 추적기(CommandAckTracker)와 대기 콜백
 *  - 수신 모니터 로그·통계(마지막 수신, 수신 바이트, 프레임 수, 요청 횟수)
 *  - 설정 키(저울 1 = v2.0.0 기존 키, 저울 2 = `s2_*` 키 — [ScaleConfig] 참고)
 *
 * 그래서 저울 1 의 메아리·폴링·영점이 저울 2 로 새지 않고, 그 반대도 없다.
 * 소켓 I/O 는 모두 백그라운드 스레드에서만 수행한다.
 */
class ScaleChannel(
    val index: Int,
    private val db: WeighbridgeDb,
    private val mainHandler: Handler,
    private val onFrameCallback: (Int, Ci200Frame) -> Unit,
    private val onStateCallback: (Int, String) -> Unit,
    private val onMonitorCallback: () -> Unit
) {
    @Volatile
    var config: ScaleConfig = ScaleConfig.defaults(index)
        private set

    @Volatile
    var latestFrame: Ci200Frame? = null
        private set

    /** 마지막으로 수신한 프레임의 무게 필드에서 감지한 소수 자리수 (AUTO 설정의 기준값). */
    @Volatile
    var detectedDecimals: Int = 0
        private set

    var sourceState: String = "disconnected"
        private set

    /** 서버 모드에서 접속한 클라이언트 IP (없으면 ""). */
    var sourcePeer: String = ""
        private set

    var isSimMode: Boolean = false
        private set

    /** true = 폰이 TCP 서버(수신 대기), false = 폰이 TCP 클라이언트(직접 접속). */
    var isTcpServerMode: Boolean = true
        private set

    var activeListenPort: Int = 4001
        private set
    var activeHost: String = ""
        private set
    var activePort: Int = 5051
        private set

    private var simulator: Ci200Simulator? = null
    private var tcpClient: Ci200TcpClient? = null
    private var tcpServer: Ci200TcpServer? = null
    private var sourceGen = 0

    /** 원격 영점·접점 설정 명령 등 소켓 쓰기 전용 백그라운드 스레드 (UI 스레드에서 소켓 쓰기 금지). */
    private val txExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Ci200Tx-$index").apply { isDaemon = true }
    }

    // ------------------------------------------------------------------
    // F31=4 명령 모드 중량 자동 요청 (D{dd}KW 폴링) — 채널 전용
    // ------------------------------------------------------------------
    @Volatile
    private var pollRunning: Boolean = false
    private var pollThread: Thread? = null

    /** 중량 요청(D{dd}KW)·영점 명령(D{dd}KZ)·접점 설정(D{dd}S…) 송신 순서를 지키는 잠금 (충돌 방지). */
    private val pollLock = Any()

    /** 영점·접점 설정 명령을 보낸 뒤 이 시각까지는 D{dd}KW 폴링을 멈춘다 (System.currentTimeMillis 기준). */
    private var pollPausedUntil: Long = 0L

    /** 폴링으로 보낸 중량 요청(D{dd}KW) 횟수 — 수신 모니터 요약 줄에 조용히 표시한다. */
    @Volatile
    var pollCount: Long = 0L
        private set

    // ------------------------------------------------------------------
    // v2.2.1 수신 정지 감시(Stale-Data Watchdog) — 채널 전용
    // ------------------------------------------------------------------
    private val watchdog = StaleWatchdog()

    /** 자동 재연결로 복구하는 중 — 첫 수신이 들어올 때까지 카드에 `재연결 중…` 을 표시한다. */
    @Volatile
    var isRecovering: Boolean = false
        private set

    private val watchdogTick = object : Runnable {
        override fun run() {
            try {
                checkWatchdog()
            } catch (e: Exception) {
                // 감시 오류가 폴링·수신을 막지 않는다
            }
            mainHandler.postDelayed(this, WATCHDOG_TICK_MS)
        }
    }

    // ------------------------------------------------------------------
    // 명령 적용 확인 (저울 메아리 ACK) — 채널 전용
    // ------------------------------------------------------------------
    private val ackTracker = CommandAckTracker()
    private val ackCallbacks = HashMap<Long, (AckOutcome) -> Unit>()
    private val ackTimeouts = HashMap<Long, Runnable>()

    // ------------------------------------------------------------------
    // 수신 모니터 — 채널 전용
    // ------------------------------------------------------------------
    private val monitorEntries = ArrayDeque<MonitorEntry>()
    private val monitorTimeFormat = SimpleDateFormat("HH:mm:ss", Locale.KOREA)
    private var lastRxMillis: Long = 0L
    private var lastRxSize: Int = 0
    private var totalRxBytes: Long = 0L
    var frameCountTotal: Long = 0L
        private set

    init {
        refreshConfig()
        detectedDecimals = config.detectedDecimals
        activeListenPort = config.serverPort
        activeHost = config.host
        activePort = config.port
        isTcpServerMode = config.isTcpServerMode
        watchdog.setPollIntervalMs(config.pollIntervalMs)
        mainHandler.postDelayed(watchdogTick, WATCHDOG_TICK_MS)
    }

    val label: String get() = config.label

    /** 통신이 살아 데이터가 흐르는 상태(연결됨 또는 시뮬레이터). */
    val isLive: Boolean get() = sourceState == "connected" || sourceState == "sim"

    /** v2.2.1 — 연결은 살아 있는데 3초 넘게 수신이 없으면 true (`수신 지연` 표시용). */
    fun isDataDelayed(nowMs: Long = System.currentTimeMillis()): Boolean = watchdog.isDataDelayed(nowMs)

    /** 지금 적용 중인 수신 정지 판정 기준(ms) — `max(5000, 요청 간격 × 5)`. */
    fun staleThresholdMs(): Long = watchdog.staleThresholdMs

    /** 설정만 다시 읽는다(소스 재시작 없음) — 이름·소수 자리수 등 화면 표시용. */
    fun refreshConfig() {
        val s = try {
            db.getSettings()
        } catch (e: Exception) {
            emptyMap()
        }
        config = ScaleConfig.from(s, index)
    }

    /** 지금 적용 중인 표시 소수 자리수 (AUTO 면 최근 수신한 저울 프레임에서 감지한 자리수). */
    fun activeDecimals(): Int = WeightFormat.resolveDecimals(config.decimalPlaces, detectedDecimals)

    /** 설정의 저울 Device ID(F26, 00~99)를 정수로 읽는다. (저장된 최신 값을 우선) */
    fun currentDeviceId(): Int {
        val raw = try {
            db.getSetting(ScaleConfig.key(index, "device_id"))
        } catch (e: Exception) {
            config.deviceId
        }
        return Ci200Protocol.normalizeDeviceId(raw ?: config.deviceId).toIntOrNull() ?: 0
    }

    /** 합계 카드 계산에 넘길 이 저울의 현재 읽기 상태. */
    fun reading(): ScaleReading {
        val cfg = config
        val live = cfg.enabled && isLive
        val frame = if (live) latestFrame else null
        return DualWeightSum.readingFor(cfg.enabled, live, frame, activeDecimals())
    }

    // ------------------------------------------------------------------
    // 수신 모니터 API
    // ------------------------------------------------------------------
    fun monitorSnapshot(): List<MonitorEntry> = ArrayList(monitorEntries)

    fun monitorLastRxText(): String {
        val base = if (lastRxMillis <= 0L) {
            "마지막 수신: 없음 · 프레임 0"
        } else {
            val t = monitorTimeFormat.format(Date(lastRxMillis))
            "마지막 수신: $t · ${lastRxSize}B (총 ${totalRxBytes}B · 프레임 $frameCountTotal)"
        }
        if (pollCount <= 0L) return base
        return "$base · 중량 요청 ${pollCount}회${if (pollRunning) " (폴링 중)" else ""}"
    }

    fun clearMonitor() {
        monitorEntries.clear()
        lastRxMillis = 0L
        lastRxSize = 0
        totalRxBytes = 0L
        frameCountTotal = 0L
        pollCount = 0L
        notifyMonitor()
    }

    private fun notifyMonitor() {
        try {
            onMonitorCallback()
        } catch (e: Exception) {
            // 리스너 오류 무시
        }
    }

    private fun appendMonitor(text: String) {
        monitorEntries.addLast(MonitorEntry(monitorTimeFormat.format(Date()), text))
        while (monitorEntries.size > MONITOR_MAX_ENTRIES) monitorEntries.removeFirst()
    }

    fun appendEvent(text: String) {
        appendMonitor(text)
        notifyMonitor()
    }

    private fun appendRaw(data: ByteArray) {
        lastRxMillis = System.currentTimeMillis()
        lastRxSize = data.size
        totalRxBytes += data.size
        appendMonitor(formatByteLine("RX", data))
        notifyMonitor()
    }

    /** 송신(TX) 바이트를 수신 모니터 콘솔에 남긴다. 예: TX 7B | D00KZ.. | 44 30 30 4B 5A 0D 0A */
    private fun appendTx(data: ByteArray) {
        appendMonitor(formatByteLine("TX", data))
        notifyMonitor()
    }

    private fun formatByteLine(tag: String, data: ByteArray): String {
        val asciiMax = minOf(data.size, 64)
        val ascii = StringBuilder()
        for (i in 0 until asciiMax) {
            val v = data[i].toInt() and 0xFF
            if (v in 0x20..0x7E) ascii.append(v.toChar()) else ascii.append('.')
        }
        if (data.size > asciiMax) ascii.append("…")
        val hexMax = minOf(data.size, 32)
        val hex = StringBuilder()
        for (i in 0 until hexMax) {
            if (i > 0) hex.append(' ')
            hex.append(String.format(Locale.US, "%02X", data[i].toInt() and 0xFF))
        }
        if (data.size > hexMax) hex.append(" …")
        return "$tag ${data.size}B | $ascii | $hex"
    }

    // ------------------------------------------------------------------
    // 영점 · 접점 설정 명령
    // ------------------------------------------------------------------
    /** 시뮬레이터 모드에서 영점(ZERO) 요청 — 다음 프레임부터 0.0kg 안정 상태로 돌아간다. */
    fun zeroSimulator() {
        simulator?.zero()
        appendEvent("영점(ZERO) 시뮬레이터 처리")
    }

    /**
     * 원격 영점 명령(D{dd}KZ CR LF)을 이 채널의 활성 소켓으로 보낸다.
     * 소켓 쓰기는 반드시 백그라운드 스레드에서 수행하고, 결과는 메인 스레드 콜백으로 전달한다.
     * 연결된 저울이 없으면 콜백에 false 를 준다.
     */
    fun sendZeroCommand(onResult: (Boolean) -> Unit) {
        val deviceId = currentDeviceId()
        val bytes = Ci200Protocol.encodeZeroCommand(deviceId)
        val ascii = Ci200Protocol.zeroCommandAscii(deviceId)
        sendControlCommand(bytes, ascii, onResult)
    }

    /**
     * CI-600 접점 설정값 명령(D{dd}S{step}{5자리} CR LF)을 이 채널의 활성 소켓으로 보낸다.
     * 영점(D{dd}KZ)과 똑같은 충돌 방지 창(pollLock + 500ms 폴링 정지) 안에서 보낸다.
     */
    fun sendSetpointCommand(step: Int, rawIntValue: Int, onResult: (Boolean) -> Unit) {
        val deviceId = currentDeviceId()
        val bytes = Ci200Protocol.encodeSetpointCommand(deviceId, step, rawIntValue)
        val ascii = Ci200Protocol.setpointCommandAscii(deviceId, step, rawIntValue)
        sendControlCommand(bytes, ascii, onResult)
    }

    /**
     * v2.2.0 — 프린터 키 명령(D{dd}KB CR LF)을 이 채널의 활성 소켓으로 보낸다.
     * CI-600A Command Mode 2(Menu-2207 = 6)에서 저울은 받은 명령을 그대로 되돌려 보낸다(메아리 = ACK).
     * 보낸 뒤 [awaitCommandAck] 로 "D{dd}KB" 메아리를 기다려 '인쇄 명령 확인'을 표시한다.
     * 영점(D{dd}KZ)과 똑같은 충돌 방지 창(pollLock + 500ms 폴링 정지) 안에서 보낸다.
     */
    fun sendPrintCommand(onResult: (Boolean) -> Unit) {
        val deviceId = currentDeviceId()
        val bytes = Ci200Protocol.encodePrintCommand(deviceId)
        val ascii = Ci200Protocol.printCommandAscii(deviceId)
        sendControlCommand(bytes, ascii, onResult)
    }

    /**
     * v2.2.0 — 합계 프린터 키 명령(D{dd}KC CR LF)을 이 채널의 활성 소켓으로 보낸다.
     * (저울에 누적된 합계를 인쇄하는 명령 — 화면 버튼은 두지 않고 프로토콜·확인만 지원)
     */
    fun sendTotalPrintCommand(onResult: (Boolean) -> Unit) {
        val deviceId = currentDeviceId()
        val bytes = Ci200Protocol.encodeTotalPrintCommand(deviceId)
        val ascii = Ci200Protocol.totalPrintCommandAscii(deviceId)
        sendControlCommand(bytes, ascii, onResult)
    }

    /** 시뮬레이터 모드에서 인쇄 명령을 눌렀을 때 수신 모니터에 미리보기를 남긴다 (실제 저울 없음). */
    fun printSimulator() {
        val ascii = Ci200Protocol.printCommandAscii(currentDeviceId())
        appendEvent("인쇄 명령(PRINT) 시뮬레이터 처리 ($ascii)")
    }

    private fun sendControlCommand(bytes: ByteArray, ascii: String, onResult: (Boolean) -> Unit) {
        val server = if (!isSimMode && isTcpServerMode) tcpServer else null
        val client = if (!isSimMode && !isTcpServerMode) tcpClient else null
        val gen = sourceGen
        if (server == null && client == null) {
            appendEvent("TX 실패 — 연결된 저울이 없습니다 ($ascii)")
            mainHandler.post { onResult(false) }
            return
        }
        // 충돌 방지: 제어 명령이 저울에 처리되는 동안 D{dd}KW 폴링을 잠시 멈춘다
        val now = System.currentTimeMillis()
        synchronized(pollLock) {
            pollPausedUntil = now + COMMAND_POLL_PAUSE_MS
        }
        // 명령을 보내고 메아리를 기다리는 동안 수신 정지로 오인해 재연결하지 않도록 1.5초 유예
        watchdog.onCommandSent(now)
        txExecutor.execute {
            val sent = try {
                if (server != null) server.send(bytes) else client?.send(bytes) ?: false
            } catch (e: Exception) {
                false
            }
            mainHandler.post {
                if (gen == sourceGen) {
                    if (sent) {
                        appendTx(bytes)
                    } else {
                        synchronized(pollLock) { pollPausedUntil = 0L }
                        appendEvent("TX 실패 — 연결된 저울이 없습니다 ($ascii)")
                    }
                }
                onResult(sent)
            }
        }
    }

    /** 시뮬레이터 모드에서 접점 설정값 전송을 눌렀을 때 수신 모니터에 미리보기만 남긴다 (실제 저울 없음). */
    fun previewSetpointSimulator(step: Int, rawIntValue: Int) {
        val ascii = Ci200Protocol.setpointCommandAscii(currentDeviceId(), step, rawIntValue)
        appendEvent("시뮬레이터: ${step}차 접점 전송 미리보기 ($ascii)")
    }

    // ------------------------------------------------------------------
    // 명령 적용 확인 (저울 메아리 ACK) — 이 채널이 보낸 명령만 확인한다
    // ------------------------------------------------------------------
    /**
     * 보낸 명령([ascii], 예: "D00S100200" · "D00KZ" · "D00KB")의 저울 메아리를 [PendingCommand.timeoutMs](기본 1.8초) 동안 기다린다.
     *  - 정확히 같은 메아리가 들어오면 onResult(AckOutcome(confirmed = true, ...)) 를 메인 스레드로 부른다.
     *  - 시간 안에 오지 않으면 onResult(AckOutcome(confirmed = false, ...)).
     *  - [simulated] 이면 실제 저울 대신 120ms 뒤 같은 메아리를 시뮬레이터가 돌려준 것처럼 처리한다.
     * 결과는 한 번만, 메인 스레드에서 호출된다.
     */
    fun awaitCommandAck(ascii: String, label: String, simulated: Boolean, onResult: (AckOutcome) -> Unit) {
        val pending = ackTracker.register(ascii, label, System.currentTimeMillis()) ?: return
        ackCallbacks[pending.id] = onResult
        val timeout = Runnable {
            ackTimeouts.remove(pending.id)
            val cb = ackCallbacks.remove(pending.id)
            // 이미 다른 메아리 처리에서 만료됐더라도, 기다리던 콜백은 반드시 한 번 '응답 없음'으로 부른다
            val removed = ackTracker.cancel(pending.id) ?: pending
            if (cb != null) {
                cb(AckOutcome(false, removed, null, System.currentTimeMillis(), simulated))
            }
        }
        ackTimeouts[pending.id] = timeout
        mainHandler.postDelayed(timeout, pending.timeoutMs)
        if (simulated) {
            val echo = CommandEchoParser.parse(ascii)
            if (echo != null) {
                mainHandler.postDelayed({ deliverEcho(echo, simulated = true) }, SIM_ECHO_DELAY_MS)
            }
        }
    }

    /** 소스(서버/클라이언트)에서 들어온 메아리를 메인 스레드에서 확인 처리한다. */
    private fun onEchoFromSource(gen: Int, echo: CommandEcho) {
        mainHandler.post {
            if (gen != sourceGen) return@post
            // v2.2.1: 명령 메아리도 수신으로 친다 — 정지 감시를 다시 센다
            watchdog.onRx(System.currentTimeMillis())
            if (isRecovering) isRecovering = false
            deliverEcho(echo, simulated = false)
        }
    }

    private fun deliverEcho(echo: CommandEcho, simulated: Boolean) {
        if (echo.kind == CommandEchoKind.WEIGHT_REQUEST) return
        val now = System.currentTimeMillis()
        val matched = ackTracker.match(echo, now) ?: return
        ackTimeouts.remove(matched.id)?.let { mainHandler.removeCallbacks(it) }
        val cb = ackCallbacks.remove(matched.id)
        val labelText = if (matched.label.isNotBlank()) " — ${matched.label}" else ""
        val simText = if (simulated) " (시뮬레이터)" else ""
        appendEvent("[ACK 확인] ${echo.ascii}$labelText 적용 확인$simText")
        cb?.invoke(AckOutcome(true, matched, echo, now, simulated))
    }

    /** 연결이 바뀌거나 화면이 닫힐 때, 아직 응답을 기다리는 확인 요청을 모두 '응답 없음'으로 정리한다. */
    private fun failAllPendingAcks() {
        val ids = ArrayList(ackCallbacks.keys)
        for (id in ids) {
            ackTimeouts.remove(id)?.let { mainHandler.removeCallbacks(it) }
            val removed = ackTracker.cancel(id)
            val cb = ackCallbacks.remove(id)
            if (removed != null && cb != null) {
                cb(AckOutcome(false, removed, null, System.currentTimeMillis(), false))
            }
        }
        ackTracker.clear()
    }

    // ------------------------------------------------------------------
    // F31=4 명령 모드 중량 자동 요청 (D{dd}KW)
    // ------------------------------------------------------------------
    /** 설정 화면에서 'F31=4 명령 모드' 스위치를 바꿨을 때 즉시 반영한다 (재연결 불필요). */
    fun onPollSettingChanged() {
        if (!isSimMode && sourceState == "connected" && isCommandModePollEnabled()) {
            startPolling()
        } else {
            stopPolling()
        }
    }

    /**
     * v2.2.1 — 설정 화면에서 `요청 간격`(poll_interval_ms)을 바꿨을 때 즉시 반영한다.
     * 다시 읽어 감시 기준을 갱신하고, 폴링 중이면 새 간격으로 폴링 스레드를 다시 시작한다.
     * (연결·소켓은 건드리지 않는다)
     */
    fun onPollIntervalChanged() {
        val intervalMs = try {
            ScaleConfig.clampPollMs(db.getSetting(ScaleConfig.key(index, "poll_interval_ms")))
        } catch (e: Exception) {
            ScaleConfig.DEFAULT_POLL_MS
        }
        watchdog.setPollIntervalMs(intervalMs)
        if (pollRunning) {
            if (!isSimMode && sourceState == "connected" && isCommandModePollEnabled()) {
                startPolling()
            } else {
                stopPolling()
            }
        }
    }

    private fun isCommandModePollEnabled(): Boolean {
        return try {
            val v = db.getSetting(ScaleConfig.key(index, "command_mode_poll"))?.trim()
            v == null || v == "1"
        } catch (e: Exception) {
            true
        }
    }

    private fun startPolling() {
        stopPolling()
        if (isSimMode || sourceState != "connected") return
        if (!isCommandModePollEnabled()) return
        val server = if (isTcpServerMode) tcpServer else null
        val client = if (isTcpServerMode) null else tcpClient
        if (server == null && client == null) return
        val intervalMs = try {
            ScaleConfig.clampPollMs(db.getSetting(ScaleConfig.key(index, "poll_interval_ms")))
        } catch (e: Exception) {
            ScaleConfig.DEFAULT_POLL_MS
        }
        watchdog.setPollIntervalMs(intervalMs)
        val command = Ci200Protocol.encodeWeightRequestCommand(currentDeviceId())
        synchronized(pollLock) { pollPausedUntil = 0L }
        pollCount = 0L
        pollRunning = true
        val t = Thread({ pollLoop(server, client, command, intervalMs) }, "Ci200WeightPoll-$index")
        t.isDaemon = true
        pollThread = t
        t.start()
        notifyMonitor()
    }

    private fun stopPolling() {
        pollRunning = false
        val t = pollThread
        pollThread = null
        if (t != null && t !== Thread.currentThread()) {
            t.interrupt()
            try {
                t.join(600L)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /**
     * intervalMs 마다 D{dd}KW 를 보내 저울의 22바이트 중량 프레임을 유도한다 (백그라운드 스레드).
     * sendZeroCommand()·sendSetpointCommand() 가 pollPausedUntil 을 세우면 그 동안은 보내지 않는다 — 제어 명령과 겹치지 않는다.
     * 송신(D{dd}KW)은 수신 모니터에 남기지 않고 pollCount 로만 조용히 센다.
     */
    private fun pollLoop(
        server: Ci200TcpServer?,
        client: Ci200TcpClient?,
        command: ByteArray,
        intervalMs: Long
    ) {
        while (pollRunning && !Thread.currentThread().isInterrupted) {
            var waitMs = intervalMs
            var sent = false
            synchronized(pollLock) {
                val now = System.currentTimeMillis()
                if (now < pollPausedUntil) {
                    waitMs = (pollPausedUntil - now).coerceAtLeast(20L)
                } else {
                    sent = try {
                        if (server != null) server.send(command) else client?.send(command) ?: false
                    } catch (e: Exception) {
                        false
                    }
                }
            }
            if (sent) pollCount++
            try {
                Thread.sleep(waitMs)
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    // ------------------------------------------------------------------
    // 데이터 소스 (시뮬레이터 / TCP 서버(수신 대기) / TCP 클라이언트(직접 접속))
    // ------------------------------------------------------------------
    /** 설정을 다시 읽고 이 채널의 소스를 (재)시작한다. */
    fun restart() {
        restartInternal(keepRecovering = false)
    }

    private fun restartInternal(keepRecovering: Boolean) {
        if (!keepRecovering) isRecovering = false
        refreshConfig()
        val cfg = config
        isSimMode = cfg.simMode
        isTcpServerMode = cfg.isTcpServerMode
        activeListenPort = cfg.serverPort
        activeHost = cfg.host
        activePort = cfg.port

        sourceGen++
        val gen = sourceGen
        failAllPendingAcks()
        stopSourcesOnly()
        stopPolling()
        latestFrame = null
        sourcePeer = ""

        // 다시 연결하는 동안에는 감시기를 연결 안 됨으로 둔다 (구 소켓의 늦은 수신으로 오판 방지)
        val now = System.currentTimeMillis()
        watchdog.setPollIntervalMs(cfg.pollIntervalMs)
        watchdog.setSimMode(isSimMode)
        watchdog.setConnected(now, false)
        watchdog.setPaused(!cfg.enabled || isSimMode)

        if (!cfg.enabled) {
            if (sourceState != "disabled") appendEvent("${cfg.label} 사용 안 함")
            setSourceState("disabled")
            return
        }

        setSourceState("connecting")

        if (isSimMode) {
            appendEvent("${cfg.label}: 시뮬레이터 시작")
            val sim = Ci200Simulator(
                onFrame = { frame -> onFrameFromSource(gen, frame) },
                onState = { state -> onStateFromSource(gen, state) },
                deviceId = cfg.deviceIdInt()
            )
            simulator = sim
            sim.start()
        } else if (isTcpServerMode) {
            appendEvent("${cfg.label}: TCP 서버 대기 시작 · 포트 $activeListenPort")
            val server = Ci200TcpServer(
                port = activeListenPort,
                onFrame = { frame -> onFrameFromSource(gen, frame) },
                onState = { state -> onStateFromSource(gen, state) },
                onEvent = { text -> onEventFromSource(gen, text) },
                onPeer = { peer -> onPeerFromSource(gen, peer) },
                onRaw = { data -> onRawFromSource(gen, data) },
                onCommandEcho = { echo -> onEchoFromSource(gen, echo) }
            )
            tcpServer = server
            server.start()
        } else if (activeHost.isBlank()) {
            appendEvent("${cfg.label}: NetEye IP 주소가 비어 있습니다 — 설정에서 입력하세요")
            setSourceState("disconnected")
        } else {
            appendEvent("${cfg.label}: TCP 클라이언트 접속 $activeHost:$activePort")
            val client = Ci200TcpClient(
                host = activeHost,
                port = activePort,
                onFrame = { frame -> onFrameFromSource(gen, frame) },
                onState = { state -> onStateFromSource(gen, state) },
                onEvent = { text -> onEventFromSource(gen, text) },
                onPeer = { peer -> onPeerFromSource(gen, peer) },
                onRaw = { data -> onRawFromSource(gen, data) },
                onCommandEcho = { echo -> onEchoFromSource(gen, echo) }
            )
            tcpClient = client
            client.start()
        }
    }

    /** 이 채널의 연결만 끊는다 (다른 채널은 그대로). */
    fun stop() {
        sourceGen++
        isRecovering = false
        val now = System.currentTimeMillis()
        watchdog.setConnected(now, false)
        watchdog.setPaused(true)
        failAllPendingAcks()
        stopPolling()
        stopSourcesOnly()
        latestFrame = null
        sourcePeer = ""
        appendEvent("${label}: 연결 정지")
        setSourceState(if (!config.enabled) "disabled" else "disconnected")
    }

    /** 화면이 닫힐 때: 소스·폴링·송신 스레드 모두 정리. */
    fun shutdown() {
        sourceGen++
        isRecovering = false
        watchdog.setConnected(System.currentTimeMillis(), false)
        mainHandler.removeCallbacks(watchdogTick)
        failAllPendingAcks()
        stopPolling()
        stopSourcesOnly()
        txExecutor.shutdownNow()
    }

    private fun stopSourcesOnly() {
        val sim = simulator
        simulator = null
        sim?.stop()
        val client = tcpClient
        tcpClient = null
        client?.stop()
        val server = tcpServer
        tcpServer = null
        server?.stop()
    }

    private fun onFrameFromSource(gen: Int, frame: Ci200Frame) {
        mainHandler.post {
            if (gen != sourceGen) return@post
            // v2.2.1: 유효한 중량 프레임 수신 — 정지 감시를 다시 세고 복구 표시를 끈다
            watchdog.onRx(System.currentTimeMillis())
            if (isRecovering) isRecovering = false
            latestFrame = frame
            if (frame.decimalPlaces != detectedDecimals) {
                detectedDecimals = frame.decimalPlaces
                try {
                    db.setSetting(ScaleConfig.key(index, "detected_decimals"), frame.decimalPlaces.toString())
                } catch (e: Exception) {
                    // 설정 저장 실패가 수신을 막지 않는다
                }
            }
            frameCountTotal++
            notifyMonitor()
            onFrameCallback(index, frame)
        }
    }

    private fun onStateFromSource(gen: Int, state: String) {
        mainHandler.post {
            if (gen != sourceGen) return@post
            setSourceState(state)
        }
    }

    private fun onPeerFromSource(gen: Int, peer: String) {
        mainHandler.post {
            if (gen != sourceGen) return@post
            sourcePeer = peer
            onStateCallback(index, sourceState)
        }
    }

    private fun onEventFromSource(gen: Int, text: String) {
        mainHandler.post {
            if (gen != sourceGen) return@post
            appendEvent(text)
        }
    }

    private fun onRawFromSource(gen: Int, data: ByteArray) {
        mainHandler.post {
            if (gen != sourceGen) return@post
            appendRaw(data)
        }
    }

    private fun setSourceState(state: String) {
        sourceState = state
        val now = System.currentTimeMillis()
        watchdog.setSimMode(isSimMode || state == "sim")
        watchdog.setConnected(now, state == "connected" && !isSimMode)
        watchdog.setPaused(state == "disabled" || state == "disconnected")
        if (state == "connected" && !isSimMode) {
            startPolling()
        } else {
            stopPolling()
        }
        onStateCallback(index, state)
    }

    // ------------------------------------------------------------------
    // v2.2.1 수신 정지 감시 — 이 채널만 조용히 재연결한다
    // ------------------------------------------------------------------
    private fun checkWatchdog() {
        val now = System.currentTimeMillis()
        if (!config.enabled || isSimMode) return
        if (watchdog.shouldReconnect(now)) {
            watchdog.markReconnect(now)
            triggerAutoReconnect()
        }
    }

    /**
     * 5초(요청 간격이 길면 그 5배) 동안 중량 프레임도 명령 메아리도 없을 때 이 채널만 깨끗하게
     * 재연결한다. 소켓을 먼저 닫은 뒤 다시 열어 NetEye S4101WD 가 이전 세션을 바로 놓게 한다.
     * 다른 채널은 건드리지 않는다.
     */
    private fun triggerAutoReconnect() {
        if (!config.enabled || isSimMode) return
        isRecovering = true
        appendEvent("[자동 복구] 5초간 수신 없음 → 자동 재연결")
        restartInternal(keepRecovering = true)
    }

    companion object {
        private const val MONITOR_MAX_ENTRIES = 150

        /** 수신 정지 감시 주기 — 0.5초마다 확인한다. */
        private const val WATCHDOG_TICK_MS = 500L

        /** 영점(D{dd}KZ)·접점 설정(D{dd}S…) 명령 송신 후 중량 요청(D{dd}KW)을 멈춰 두는 시간 — 저울이 명령을 처리할 시간. */
        private const val COMMAND_POLL_PAUSE_MS = 500L

        /** 시뮬레이터 모드에서 보낸 명령의 메아리를 돌려주는 지연 (120ms). */
        private const val SIM_ECHO_DELAY_MS = 120L
    }
}
