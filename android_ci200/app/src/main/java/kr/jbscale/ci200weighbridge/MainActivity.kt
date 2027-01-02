package kr.jbscale.ci200weighbridge

import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.bottomnavigation.BottomNavigationView
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

data class MonitorEntry(val time: String, val text: String)

/** 보낸 제어 명령(접점·영점)의 저울 메아리 확인 결과. */
data class AckOutcome(
    val confirmed: Boolean,
    val command: PendingCommand,
    val echo: CommandEcho?,
    val timestampMs: Long,
    val simulated: Boolean
)

class MainActivity : AppCompatActivity() {

    lateinit var db: WeighbridgeDb
        private set

    private lateinit var connPill: TextView
    private lateinit var bottomNav: BottomNavigationView

    private lateinit var monitorFrag: MonitorFragment
    private lateinit var settingsFrag: SettingsFragment

    private val mainHandler = Handler(Looper.getMainLooper())
    private val frameListeners = ArrayList<(Ci200Frame) -> Unit>()
    private val stateListeners = ArrayList<(String) -> Unit>()
    private val monitorListeners = ArrayList<() -> Unit>()

    @Volatile
    var latestFrame: Ci200Frame? = null
        private set

    /** 마지막으로 수신한 CI-200 프레임의 무게 필드에서 감지한 소수 자리수 (AUTO 설정의 기준값). */
    @Volatile
    var detectedDecimals: Int = 0
        private set

    var sourceState: String = "disconnected"
        private set

    /** 서버 모드에서 접속한 클라이언트 IP (없으면 ""). */
    var sourcePeer: String = ""
        private set

    var isSimMode: Boolean = true
        private set

    /** true = 폰이 TCP 서버(수신 대기), false = 폰이 TCP 클라이언트(직접 접속). */
    var isTcpServerMode: Boolean = true
        private set

    var activeListenPort: Int = 4001
        private set
    var activeHost: String = "10.11.105.123"
        private set
    var activePort: Int = 5051
        private set

    private var simulator: Ci200Simulator? = null
    private var tcpClient: Ci200TcpClient? = null
    private var tcpServer: Ci200TcpServer? = null
    private var sourceGen = 0

    /** 원격 영점·접점 설정 명령 등 소켓 쓰기 전용 백그라운드 스레드 (UI 스레드에서 소켓 쓰기 금지). */
    private val txExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Ci200ZeroTx").apply { isDaemon = true }
    }

    // ------------------------------------------------------------------
    // F31=4 명령 모드 중량 자동 요청 (D{dd}KW 폴링)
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
    // 명령 적용 확인 (저울 메아리 ACK, v2.0.0)
    // ------------------------------------------------------------------
    private val ackTracker = CommandAckTracker()
    private val ackCallbacks = HashMap<Long, (AckOutcome) -> Unit>()
    private val ackTimeouts = HashMap<Long, Runnable>()

    // ------------------------------------------------------------------
    // 수신 모니터 (설정 화면 콘솔)
    // ------------------------------------------------------------------
    private val monitorEntries = ArrayDeque<MonitorEntry>()
    private val monitorTimeFormat = SimpleDateFormat("HH:mm:ss", Locale.KOREA)
    private var lastRxMillis: Long = 0L
    private var lastRxSize: Int = 0
    private var totalRxBytes: Long = 0L
    private var frameCountTotal: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = WeighbridgeDb(applicationContext)
        detectedDecimals = (db.getSetting(WeightFormat.DETECTED_KEY) ?: "0").trim().toIntOrNull()
            ?.coerceIn(0, WeightFormat.MAX_DECIMALS) ?: 0
        setContentView(R.layout.activity_main)

        connPill = findViewById(R.id.connPill)
        bottomNav = findViewById(R.id.bottomNav)

        monitorFrag = findOrAdd("monitor", MonitorFragment()) as MonitorFragment
        settingsFrag = findOrAdd("settings", SettingsFragment()) as SettingsFragment

        bottomNav.setOnItemSelectedListener { item ->
            val index = when (item.itemId) {
                R.id.nav_settings -> 1
                else -> 0
            }
            showTab(index)
            true
        }
        showTab(0)
        bottomNav.selectedItemId = R.id.nav_monitor

        restartSource()
    }

    private fun findOrAdd(tag: String, fragment: Fragment): Fragment {
        val existing = supportFragmentManager.findFragmentByTag(tag)
        if (existing != null) return existing
        supportFragmentManager.beginTransaction()
            .add(R.id.fragmentContainer, fragment, tag)
            .commitNow()
        return fragment
    }

    fun showTab(index: Int) {
        val fragments = arrayListOf<Fragment>(monitorFrag, settingsFrag)
        val idx = index.coerceIn(0, fragments.size - 1)
        val target = fragments[idx]
        val tx = supportFragmentManager.beginTransaction()
        for (f in fragments) {
            if (f === target) tx.show(f) else tx.hide(f)
        }
        tx.commitAllowingStateLoss()
        when (idx) {
            1 -> settingsFrag.onShown()
            else -> monitorFrag.onShown()
        }
    }

    /** 모니터 화면의 '연결 설정' 배너 버튼에서 설정 탭으로 이동할 때. */
    fun openSettingsTab() {
        bottomNav.selectedItemId = R.id.nav_settings
    }

    fun addFrameListener(l: (Ci200Frame) -> Unit) {
        if (!frameListeners.contains(l)) frameListeners.add(l)
    }

    fun removeFrameListener(l: (Ci200Frame) -> Unit) {
        frameListeners.remove(l)
    }

    fun addStateListener(l: (String) -> Unit) {
        if (!stateListeners.contains(l)) stateListeners.add(l)
    }

    fun removeStateListener(l: (String) -> Unit) {
        stateListeners.remove(l)
    }

    // ------------------------------------------------------------------
    // 수신 모니터 API
    // ------------------------------------------------------------------
    fun addMonitorListener(l: () -> Unit) {
        if (!monitorListeners.contains(l)) monitorListeners.add(l)
    }

    fun removeMonitorListener(l: () -> Unit) {
        monitorListeners.remove(l)
    }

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
        for (l in ArrayList(monitorListeners)) {
            try {
                l()
            } catch (e: Exception) {
                // 리스너 오류 무시
            }
        }
    }

    private fun appendMonitor(text: String) {
        monitorEntries.addLast(MonitorEntry(monitorTimeFormat.format(Date()), text))
        while (monitorEntries.size > MONITOR_MAX_ENTRIES) monitorEntries.removeFirst()
    }

    private fun appendEvent(text: String) {
        appendMonitor(text)
        notifyMonitor()
    }

    private fun appendRaw(data: ByteArray) {
        lastRxMillis = System.currentTimeMillis()
        lastRxSize = data.size
        totalRxBytes += data.size
        appendMonitor(formatRawLine(data))
        notifyMonitor()
    }

    /** 송신(TX) 바이트를 수신 모니터 콘솔에 남긴다. 예: TX 7B | D00KZ.. | 44 30 30 4B 5A 0D 0A */
    private fun appendTx(data: ByteArray) {
        appendMonitor(formatByteLine("TX", data))
        notifyMonitor()
    }

    private fun formatRawLine(data: ByteArray): String = formatByteLine("RX", data)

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

    /** 시뮬레이터 모드에서 영점(ZERO) 요청 — 다음 프레임부터 0.0kg 안정 상태로 돌아간다. */
    fun zeroSimulator() {
        simulator?.zero()
        appendEvent("영점(ZERO) 시뮬레이터 처리")
    }

    /**
     * 원격 영점 명령(D{dd}KZ CR LF)을 현재 활성 소켓으로 보낸다.
     * 소켓 쓰기는 반드시 백그라운드 스레드에서 수행하고, 결과는 메인 스레드 콜백으로 전달한다.
     * 연결된 저울이 없으면 콜백에 false 를 준다.
     */
    fun sendZeroCommand(deviceId: Int, onResult: (Boolean) -> Unit) {
        val bytes = Ci200Protocol.encodeZeroCommand(deviceId)
        val ascii = Ci200Protocol.zeroCommandAscii(deviceId)
        sendControlCommand(bytes, ascii, onResult)
    }

    /**
     * CI-600 접점 설정값 명령(D{dd}S{step}{5자리} CR LF)을 현재 활성 소켓으로 보낸다.
     * 영점(D{dd}KZ)과 똑같은 충돌 방지 창(pollLock + 500ms 폴링 정지) 안에서 보낸다.
     */
    fun sendSetpointCommand(deviceId: Int, step: Int, rawIntValue: Int, onResult: (Boolean) -> Unit) {
        val bytes = Ci200Protocol.encodeSetpointCommand(deviceId, step, rawIntValue)
        val ascii = Ci200Protocol.setpointCommandAscii(deviceId, step, rawIntValue)
        sendControlCommand(bytes, ascii, onResult)
    }

    /**
     * 영점·접점 설정 같은 제어 명령을 활성 소켓으로 보내는 공통 경로.
     * 보내기 전에 pollPausedUntil 을 세워 그 동안 D{dd}KW 폴링이 끼어들지 못하게 한다.
     * 보낸 바이트는 수신 모니터에 TX 줄로 남긴다.
     */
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
        synchronized(pollLock) {
            pollPausedUntil = System.currentTimeMillis() + COMMAND_POLL_PAUSE_MS
        }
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
    fun previewSetpointSimulator(deviceId: Int, step: Int, rawIntValue: Int) {
        val ascii = Ci200Protocol.setpointCommandAscii(deviceId, step, rawIntValue)
        appendEvent("시뮬레이터: ${step}차 접점 전송 미리보기 ($ascii)")
    }

    // ------------------------------------------------------------------
    // 명령 적용 확인 (저울 메아리 ACK) — 접점 S1/S2 · 영점 KZ
    // ------------------------------------------------------------------
    /**
     * 보낸 명령([ascii], 예: "D00S100200" · "D00KZ")의 저울 메아리를 [PendingCommand.timeoutMs](기본 1.8초) 동안 기다린다.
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

    private fun isCommandModePollEnabled(): Boolean {
        return try {
            (db.getSetting(WeighbridgeDb.SETTING_COMMAND_MODE_POLL) ?: "1").trim() == "1"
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
            WeighbridgeDb.clampPollIntervalMs(db.getSetting(WeighbridgeDb.SETTING_POLL_INTERVAL_MS))
        } catch (e: Exception) {
            WeighbridgeDb.DEFAULT_POLL_INTERVAL_MS
        }
        val deviceId = Ci200Protocol.normalizeDeviceId(
            try {
                db.getSetting("device_id")
            } catch (e: Exception) {
                null
            }
        ).toIntOrNull() ?: 0
        val command = Ci200Protocol.encodeWeightRequestCommand(deviceId)
        synchronized(pollLock) { pollPausedUntil = 0L }
        pollCount = 0L
        pollRunning = true
        val t = Thread({ pollLoop(server, client, command, intervalMs) }, "Ci200WeightPoll")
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
    // CI-200 데이터 소스 (시뮬레이터 / TCP 서버(수신 대기) / TCP 클라이언트(직접 접속))
    // ------------------------------------------------------------------
    fun restartSource() {
        val s = db.getSettings()
        isSimMode = s["sim_mode"] == "1"
        val mode = (s["tcp_mode"] ?: "SERVER").trim().uppercase(Locale.US)
        isTcpServerMode = mode != "CLIENT"
        activeListenPort = (s["tcp_listen_port"] ?: "4001").trim().toIntOrNull()?.coerceIn(1, 65535) ?: 4001
        activeHost = (s["tcp_host"] ?: "10.11.105.123").trim().ifEmpty { "10.11.105.123" }
        activePort = (s["tcp_port"] ?: "5051").trim().toIntOrNull()?.coerceIn(1, 65535) ?: 5051

        sourceGen++
        val gen = sourceGen
        failAllPendingAcks()
        stopSourcesOnly()
        latestFrame = null
        sourcePeer = ""
        setSourceState("connecting")

        if (isSimMode) {
            appendEvent("시뮬레이터 시작")
            val sim = Ci200Simulator(
                onFrame = { frame -> onFrameFromSource(gen, frame) },
                onState = { state -> onStateFromSource(gen, state) }
            )
            simulator = sim
            sim.start()
        } else if (isTcpServerMode) {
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
        } else {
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

    fun stopSource() {
        sourceGen++
        failAllPendingAcks()
        stopSourcesOnly()
        latestFrame = null
        sourcePeer = ""
        appendEvent("연결 정지")
        setSourceState("disconnected")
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
            latestFrame = frame
            if (frame.decimalPlaces != detectedDecimals) {
                detectedDecimals = frame.decimalPlaces
                try {
                    db.setSetting(WeightFormat.DETECTED_KEY, frame.decimalPlaces.toString())
                } catch (e: Exception) {
                    // 설정 저장 실패가 수신을 막지 않는다
                }
            }
            frameCountTotal++
            notifyMonitor()
            for (l in ArrayList(frameListeners)) l(frame)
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
            updatePill(sourceState)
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
        updatePill(state)
        if (state == "connected" && !isSimMode) {
            startPolling()
        } else {
            stopPolling()
        }
        for (l in ArrayList(stateListeners)) l(state)
    }

    /** 상단 연결 배지: ● 연결됨(초록) / ● 연결 중(호박) / ● 연결 안 됨(회색·빨강) */
    private fun updatePill(state: String) {
        val text: String
        val bgRes: Int
        val textRes: Int
        when (state) {
            "sim" -> {
                text = "● 시뮬레이터"
                bgRes = R.color.pill_warn_bg
                textRes = R.color.pill_warn_text
            }
            "listening", "connecting", "reconnecting" -> {
                text = "● 연결 중"
                bgRes = R.color.pill_warn_bg
                textRes = R.color.pill_warn_text
            }
            "connected" -> {
                text = "● 연결됨"
                bgRes = R.color.pill_ok_bg
                textRes = R.color.pill_ok_text
            }
            "error" -> {
                text = "● 연결 안 됨"
                bgRes = R.color.pill_err_bg
                textRes = R.color.pill_err_text
            }
            else -> {
                text = "● 연결 안 됨"
                bgRes = R.color.pill_off_bg
                textRes = R.color.pill_off_text
            }
        }
        connPill.text = text
        connPill.setTextColor(ContextCompat.getColor(this, textRes))
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.RECTANGLE
        bg.cornerRadius = 14f * resources.displayMetrics.density
        bg.setColor(ContextCompat.getColor(this, bgRes))
        connPill.background = bg
        val px = resources.displayMetrics.density
        connPill.setPadding((10f * px).toInt(), (5f * px).toInt(), (10f * px).toInt(), (5f * px).toInt())
    }

    override fun onDestroy() {
        sourceGen++
        failAllPendingAcks()
        stopPolling()
        stopSourcesOnly()
        txExecutor.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        private const val MONITOR_MAX_ENTRIES = 150

        /** 영점(D{dd}KZ)·접점 설정(D{dd}S…) 명령 송신 후 중량 요청(D{dd}KW)을 멈춰 두는 시간 — 저울이 명령을 처리할 시간. */
        private const val COMMAND_POLL_PAUSE_MS = 500L

        /** 시뮬레이터 모드에서 보낸 명령의 메아리를 돌려주는 지연 (120ms). */
        private const val SIM_ECHO_DELAY_MS = 120L
    }
}
