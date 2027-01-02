package kr.jbscale.ci200weighbridge

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * RS-232 <-> Wi-Fi 컨버터(USR-TCP232 / WIZnet / Elfin-EW11 / NetEye S4101WD 등)가
 * TCP **서버(Server)** 모드일 때, 그 host:port 로 직접 접속해 CI-200 22바이트 프레임을 읽는 TCP 클라이언트.
 *
 * - 백그라운드 스레드에서 host:port 로 연결, 끊기면 2초 후 자동 재연결.
 * - 콜백(onFrame/onState/onEvent/onPeer/onRaw)은 백그라운드 스레드에서 호출된다 — UI 에서는 main Handler 로 넘겨 쓴다.
 * - onState 상태값: "connecting" / "connected" / "reconnecting" / "disconnected"
 */
class Ci200TcpClient(
    private val host: String,
    private val port: Int,
    private val onFrame: (Ci200Frame) -> Unit,
    private val onState: (String) -> Unit,
    private val connectTimeoutMs: Int = 4000,
    private val reconnectDelayMs: Long = 2000L,
    private val onEvent: (String) -> Unit = {},
    private val onPeer: (String) -> Unit = {},
    private val onRaw: (ByteArray) -> Unit = {},
    private val onCommandEcho: (CommandEcho) -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    @Volatile
    private var socket: Socket? = null

    private val writeLock = Any()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val t = Thread({ runLoop() }, "Ci200TcpClient")
        t.isDaemon = true
        thread = t
        t.start()
    }

    fun stop() {
        running.set(false)
        // v2.2.1: 이전 소켓을 먼저 확실히 닫아 NetEye S4101WD 가 이전 세션을 바로 놓게 한다
        val s = socket
        socket = null
        if (s != null) {
            try {
                if (!s.isClosed) s.close()
            } catch (e: Exception) {
                // 이미 닫힘
            }
        }
        val t = thread
        thread = null
        if (t != null && t !== Thread.currentThread()) {
            t.interrupt()
            try {
                t.join(500L)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    fun isRunning(): Boolean = running.get()

    /**
     * 현재 연결된 서버(저울) 소켓으로 바이트를 전송한다. (백그라운드 스레드에서 호출할 것)
     * 연결되어 있지 않거나 쓰기에 실패하면 false 를 돌려준다.
     */
    fun send(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        synchronized(writeLock) {
            val s = socket ?: return false
            return try {
                if (s.isClosed || !s.isConnected) return false
                val out = s.getOutputStream()
                out.write(bytes)
                out.flush()
                true
            } catch (e: IOException) {
                false
            }
        }
    }

    private fun runLoop() {
        val buffer = Ci200FrameBuffer(onCommandEcho = { echo ->
            try {
                onCommandEcho(echo)
            } catch (e: Exception) {
                // 메아리 콜백 오류는 연결 루프를 끊지 않는다
            }
        })
        while (running.get()) {
            onState("connecting")
            onEvent("클라이언트 연결 시도 $host:$port")
            val s = Socket()
            try {
                socket = s
                s.connect(InetSocketAddress(host, port), connectTimeoutMs)
                // v2.2.1: 소켓 하드닝 — 작은 패킷 즉시 전송 + 5G/NAT 유휴 세션 유지
                try {
                    s.tcpNoDelay = true
                } catch (e: Exception) {
                    // 플랫폼이 거부하면 무시
                }
                try {
                    s.keepAlive = true
                } catch (e: Exception) {
                    // 플랫폼이 거부하면 무시
                }
                s.soTimeout = 1000
                buffer.clear()
                onPeer(host)
                onState("connected")
                onEvent("서버 연결됨 $host:$port")
                val input = s.getInputStream()
                val chunk = ByteArray(256)
                while (running.get()) {
                    val n: Int = try {
                        input.read(chunk)
                    } catch (e: SocketTimeoutException) {
                        continue
                    }
                    if (n < 0) break
                    if (n == 0) continue
                    val data = chunk.copyOfRange(0, n)
                    try {
                        onRaw(data)
                    } catch (e: Exception) {
                        // 모니터 콜백 오류는 연결 루프를 끊지 않는다
                    }
                    val frames = buffer.feed(data)
                    for (raw in frames) {
                        val frame = Ci200Protocol.tryParse(raw)
                        if (frame != null) {
                            try {
                                onFrame(frame)
                            } catch (e: Exception) {
                                // 콜백 오류는 연결 루프를 끊지 않는다
                            }
                        }
                    }
                }
                if (running.get()) onEvent("연결 해제 ($host:$port)")
            } catch (e: Exception) {
                // 연결 실패/끊김 -> 아래에서 재연결
                if (running.get()) {
                    val msg = e.message ?: e.javaClass.simpleName
                    onEvent("오류: $msg")
                }
            } finally {
                // 다음 연결을 열기 전에 이전 소켓을 반드시 닫는다
                try {
                    if (!s.isClosed) s.close()
                } catch (e: Exception) {
                    // 무시
                }
                if (socket === s) socket = null
                onPeer("")
            }
            if (!running.get()) break
            onState("reconnecting")
            try {
                Thread.sleep(reconnectDelayMs)
            } catch (e: InterruptedException) {
                break
            }
        }
        onState("disconnected")
    }
}
