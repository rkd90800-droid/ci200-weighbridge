package kr.jbscale.ci200weighbridge

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * RS-232 <-> Wi-Fi 컨버터(USR-TCP232 / WIZnet / Elfin-EW11 등)의 TCP 서버에 접속해
 * CI-200 22바이트 프레임을 읽는 TCP 클라이언트.
 *
 * - 백그라운드 스레드에서 host:port 로 연결, 끊기면 2초 후 자동 재연결.
 * - 콜백(onFrame/onState)은 백그라운드 스레드에서 호출된다 — UI 에서는 main Handler 로 넘겨 쓴다.
 * - onState 상태값: "connecting" / "connected" / "reconnecting" / "disconnected"
 */
class Ci200TcpClient(
    private val host: String,
    private val port: Int,
    private val onFrame: (Ci200Frame) -> Unit,
    private val onState: (String) -> Unit,
    private val connectTimeoutMs: Int = 3000,
    private val reconnectDelayMs: Long = 2000L
) {
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    @Volatile
    private var socket: Socket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val t = Thread({ runLoop() }, "Ci200TcpClient")
        t.isDaemon = true
        thread = t
        t.start()
    }

    fun stop() {
        running.set(false)
        val s = socket
        socket = null
        if (s != null) {
            try {
                s.close()
            } catch (e: IOException) {
                // 이미 닫힘
            }
        }
        val t = thread
        thread = null
        if (t != null) {
            t.interrupt()
            try {
                t.join(500L)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    fun isRunning(): Boolean = running.get()

    private fun runLoop() {
        val buffer = Ci200FrameBuffer()
        while (running.get()) {
            onState("connecting")
            val s = Socket()
            try {
                socket = s
                s.connect(InetSocketAddress(host, port), connectTimeoutMs)
                s.tcpNoDelay = true
                s.soTimeout = 1000
                buffer.clear()
                onState("connected")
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
            } catch (e: Exception) {
                // 연결 실패/끊김 -> 아래에서 재연결
            } finally {
                try {
                    s.close()
                } catch (e: Exception) {
                    // 무시
                }
                if (socket === s) socket = null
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
