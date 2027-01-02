package kr.jbscale.ci200weighbridge

import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * CI-200 RS-232 ↔ Wi-Fi 브리지(NetEye S4101WD 등)가 TCP **클라이언트(Client)** 모드로
 * 접속해 오는 것을 받아 CI-200 22바이트 프레임을 읽는 TCP 서버.
 *
 * - `0.0.0.0:port` 에서 수신 대기 (`reuseAddress = true`).
 * - NetEye S4101WD 가 Client(Expire Time 30초) 일 때 폰이 서버가 되어 바로 연결을 받는다.
 * - 새 클라이언트가 접속하면 기존 연결을 닫고 새 연결로 교체한다
 *   (NetEye 재접속·중복 접속에도 끊김 없이 이어짐).
 * - 소켓 I/O 는 모두 백그라운드 스레드에서만 수행한다.
 *
 * onState 상태값: "listening" / "connected" / "error" / "disconnected"
 * onEvent: 수신 모니터 콘솔에 남길 사람이 읽는 이벤트 문자열
 * onPeer: 접속한 클라이언트 IP ("" 이면 없음)
 * onRaw: 읽어 들인 원시 바이트 청크 (수신 모니터용)
 */
class Ci200TcpServer(
    private val port: Int,
    private val onFrame: (Ci200Frame) -> Unit,
    private val onState: (String) -> Unit,
    private val onEvent: (String) -> Unit = {},
    private val onPeer: (String) -> Unit = {},
    private val onRaw: (ByteArray) -> Unit = {},
    private val onCommandEcho: (CommandEcho) -> Unit = {},
    private val bindHost: String = "0.0.0.0",
    private val bindRetryDelayMs: Long = 1000L
) {
    private val running = AtomicBoolean(false)
    private var acceptThread: Thread? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var clientSocket: Socket? = null

    @Volatile
    private var generation: Int = 0

    private val writeLock = Any()

    /** 실제로 바인딩된 포트 (port=0 으로 열었을 때 실제 임시 포트 확인용). */
    @Volatile
    var boundPort: Int = port
        private set

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val t = Thread({ acceptLoop() }, "Ci200TcpServer")
        t.isDaemon = true
        acceptThread = t
        t.start()
    }

    fun stop() {
        running.set(false)
        val ss = serverSocket
        serverSocket = null
        try {
            ss?.close()
        } catch (e: IOException) {
            // 이미 닫힘
        }
        closeCurrentClient()
        val t = acceptThread
        acceptThread = null
        if (t != null && t !== Thread.currentThread()) {
            t.interrupt()
            try {
                t.join(800L)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    fun isRunning(): Boolean = running.get()

    /**
     * 현재 접속한 클라이언트(NetEye) 소켓으로 바이트를 전송한다. (백그라운드 스레드에서 호출할 것)
     * 연결된 클라이언트가 없거나 쓰기에 실패하면 false 를 돌려준다.
     */
    fun send(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        synchronized(writeLock) {
            val c = clientSocket ?: return false
            return try {
                if (c.isClosed || !c.isConnected) return false
                val out = c.getOutputStream()
                out.write(bytes)
                out.flush()
                true
            } catch (e: IOException) {
                false
            }
        }
    }

    private fun closeCurrentClient() {
        // v2.2.1: 이전 클라이언트 소켓을 먼저 확실히 닫아 NetEye S4101WD 가 이전 세션을 바로 놓게 한다
        val c = clientSocket
        clientSocket = null
        try {
            if (c != null && !c.isClosed) c.close()
        } catch (e: Exception) {
            // 이미 닫힘
        }
    }

    private fun acceptLoop() {
        var wasListening = false
        while (running.get()) {
            try {
                var ss = serverSocket
                if (ss == null) {
                    val s = ServerSocket()
                    s.reuseAddress = true
                    s.bind(InetSocketAddress(bindHost, port), 4)
                    serverSocket = s
                    boundPort = s.localPort
                    ss = s
                    wasListening = true
                    onState("listening")
                    onEvent("서버 시작 :$boundPort (수신 대기)")
                }
                val client = ss.accept()
                if (!running.get()) {
                    try {
                        client.close()
                    } catch (e: IOException) {
                        // 무시
                    }
                    break
                }
                attachClient(client)
            } catch (e: SocketException) {
                if (!running.get()) break
                // stop() 이 아닌 바인딩/소켓 오류 → 잠시 후 재시도
                serverSocket = null
                onState("error")
                onEvent("오류: ${e.message ?: e.javaClass.simpleName}")
                sleepQuietly(bindRetryDelayMs)
            } catch (e: IOException) {
                if (!running.get()) break
                serverSocket = null
                onState("error")
                onEvent("오류: ${e.message ?: e.javaClass.simpleName}")
                sleepQuietly(bindRetryDelayMs)
            } catch (e: Exception) {
                if (!running.get()) break
                onState("error")
                onEvent("오류: ${e.message ?: e.javaClass.simpleName}")
                sleepQuietly(bindRetryDelayMs)
            }
        }
        val ss = serverSocket
        serverSocket = null
        try {
            ss?.close()
        } catch (e: IOException) {
            // 무시
        }
        closeCurrentClient()
        if (wasListening) onState("disconnected")
    }

    private fun attachClient(client: Socket) {
        val gen = ++generation
        val old = clientSocket
        clientSocket = client
        if (old != null && old !== client) {
            try {
                if (!old.isClosed) old.close()
            } catch (e: Exception) {
                // 무시
            }
            onEvent("기존 연결 교체 (새 클라이언트 접속)")
        }
        val peer = try {
            client.inetAddress?.hostAddress ?: "unknown"
        } catch (e: Exception) {
            "unknown"
        }
        // v2.2.1: 소켓 하드닝 — 작은 패킷 즉시 전송 + 5G/NAT 유휴 세션 유지
        try {
            client.tcpNoDelay = true
        } catch (e: Exception) {
            // 무시
        }
        try {
            client.keepAlive = true
        } catch (e: Exception) {
            // 무시
        }
        try {
            client.soTimeout = 1000
        } catch (e: Exception) {
            // 무시
        }
        onPeer(peer)
        onState("connected")
        onEvent("클라이언트 접속 $peer")

        val t = Thread({ readLoop(client, gen, peer) }, "Ci200TcpServer-Reader-$gen")
        t.isDaemon = true
        t.start()
    }

    private fun readLoop(client: Socket, gen: Int, peer: String) {
        val buffer = Ci200FrameBuffer(onCommandEcho = { echo ->
            try {
                onCommandEcho(echo)
            } catch (e: Exception) {
                // 메아리 콜백 오류는 수신 루프를 끊지 않는다
            }
        })
        val chunk = ByteArray(256)
        var reason = ""
        try {
            val input = client.getInputStream()
            while (running.get() && generation == gen && !client.isClosed) {
                val n: Int = try {
                    input.read(chunk)
                } catch (e: SocketTimeoutException) {
                    continue
                }
                if (n < 0) {
                    reason = "상대방 연결 종료"
                    break
                }
                if (n == 0) continue
                val data = chunk.copyOfRange(0, n)
                try {
                    onRaw(data)
                } catch (e: Exception) {
                    // 모니터 콜백 오류는 수신 루프를 끊지 않는다
                }
                val frames = buffer.feed(data)
                for (raw in frames) {
                    val frame = Ci200Protocol.tryParse(raw)
                    if (frame != null) {
                        try {
                            onFrame(frame)
                        } catch (e: Exception) {
                            // 콜백 오류는 수신 루프를 끊지 않는다
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get() && generation == gen) {
                reason = "오류: ${e.message ?: e.javaClass.simpleName}"
            }
        } finally {
            try {
                client.close()
            } catch (e: IOException) {
                // 무시
            }
            // 교체된 옛 클라이언트라면 상태를 건드리지 않는다
            if (generation == gen) {
                if (clientSocket === client) clientSocket = null
                onPeer("")
                if (running.get()) {
                    onState("listening")
                    onEvent("연결 해제 ($peer)${if (reason.isEmpty()) "" else " — $reason"}")
                } else {
                    onEvent("연결 해제 ($peer)")
                }
            }
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
