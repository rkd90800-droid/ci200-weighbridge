package kr.jbscale.ci200weighbridge

import java.util.Locale

/** 저울이 되돌려 보내는 명령 메아리(echo)의 종류. */
enum class CommandEchoKind { ZERO, WEIGHT_REQUEST, SETPOINT, PRINT, TOTAL_PRINT }

/**
 * CI-600/CI-200A 가 받은 명령을 그대로 되돌려 보낸 메아리(예: `D00S100200`, `D00KZ`, `D00KW`).
 *
 * CAS CI-600A 매뉴얼 Appendix 2 (Command Mode 2, Menu-2207 = 6):
 *  - `D{ID}S{step}{5자리}` (접점 설정) → "Return the received"
 *  - `D{ID}KZ` (영점) → "Return the received"
 *  - `D{ID}KB` (프린터 키) → "Return the received" (v2.2.0)
 *  - `D{ID}KC` (합계 프린터 키) → "Return the received" (v2.2.0)
 * 즉 저울이 명령을 **받아 적용했을 때** 보낸 명령을 그대로 되돌려 보낸다.
 */
data class CommandEcho(
    /** 공백·CR/LF 를 지우고 대문자로 정규화한 명령 문자열. 예: "D00S100200", "D00KZ" */
    val ascii: String,
    val deviceId: Int,
    val kind: CommandEchoKind,
    /** SETPOINT 일 때 접점 번호 1~6 */
    val step: Int? = null,
    /** SETPOINT 일 때 소수점 없는 정수 값 0~99999 */
    val rawValue: Int? = null
)

/**
 * 명령 메아리 문자열을 해석한다.
 *  - 앞뒤 공백·CR/LF·중간 공백과 대소문자를 정규화한다. (" d00s100200 \r\n" → "D00S100200")
 *  - `D{dd}KZ` → ZERO, `D{dd}KW` → WEIGHT_REQUEST, `D{dd}KB` → PRINT, `D{dd}KC` → TOTAL_PRINT,
 *    `D{dd}S{1..6}{5자리}` → SETPOINT
 *  - 접점 번호가 1~6 밖이거나 숫자가 아니면 null (메아리로 취급하지 않는다)
 */
object CommandEchoParser {

    /** 공백(스페이스·탭·CR·LF)을 모두 지우고 대문자로 만든다. */
    fun normalize(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            if (ch.isWhitespace()) continue
            sb.append(ch.uppercaseChar())
        }
        return sb.toString()
    }

    fun parse(text: String): CommandEcho? {
        val t = normalize(text)
        if (t.length == 5 && t[0] == 'D') {
            val id = t.substring(1, 3)
            if (!isDigits(id)) return null
            return when (t.substring(3)) {
                "KZ" -> CommandEcho(t, id.toInt(), CommandEchoKind.ZERO)
                "KW" -> CommandEcho(t, id.toInt(), CommandEchoKind.WEIGHT_REQUEST)
                "KB" -> CommandEcho(t, id.toInt(), CommandEchoKind.PRINT)
                "KC" -> CommandEcho(t, id.toInt(), CommandEchoKind.TOTAL_PRINT)
                else -> null
            }
        }
        if (t.length == 10 && t[0] == 'D') {
            val id = t.substring(1, 3)
            if (!isDigits(id)) return null
            if (t[3] != 'S') return null
            val stepCh = t[4]
            if (stepCh !in '1'..'6') return null
            val value = t.substring(5)
            if (!isDigits(value)) return null
            return CommandEcho(t, id.toInt(), CommandEchoKind.SETPOINT, stepCh - '0', value.toInt())
        }
        return null
    }

    /**
     * CR LF 로 잘라낸 프레임 후보 바이트가 명령 메아리인지 해석한다.
     * ASCII 출력 가능 문자(0x20~0x7E)로만 된 짧은 조각만 메아리로 본다.
     */
    fun parseBytes(candidate: ByteArray): CommandEcho? {
        if (candidate.isEmpty() || candidate.size > 32) return null
        for (b in candidate) {
            val v = b.toInt() and 0xFF
            if (v < 0x20 || v > 0x7E) return null
        }
        return parse(String(candidate, Charsets.US_ASCII))
    }

    private fun isDigits(s: String): Boolean {
        if (s.isEmpty()) return false
        for (c in s) if (c !in '0'..'9') return false
        return true
    }
}

/** 보낸 명령 1건의 확인(ACK) 대기 항목. */
data class PendingCommand(
    val id: Long,
    val ascii: String,
    val kind: CommandEchoKind,
    val step: Int?,
    val rawValue: Int?,
    val label: String,
    val startedAtMs: Long,
    val timeoutMs: Long
) {
    fun isExpired(nowMs: Long): Boolean = nowMs - startedAtMs >= timeoutMs
}

/**
 * 보낸 제어 명령(접점 S1/S2·영점 KZ·인쇄 KB/KC)의 저울 메아리(ACK)를 추적하는 순수 Kotlin 상태기계.
 *  - [register] 로 보낸 명령을 대기 목록에 넣고
 *  - [match] 로 들어온 메아리와 **정확히 같은 명령**일 때만 그 대기 항목을 돌려준다 (다른 값·다른 ID·다른 종류는 null)
 *  - [cancel] 로 시간 초과(응답 없음)를 처리한다.
 */
class CommandAckTracker {

    private val pending = ArrayList<PendingCommand>()
    private var nextId = 1L

    /**
     * 보낸 명령(예: "D00S100200", "D00KZ")을 대기 목록에 넣는다.
     * 중량 요청(D{dd}KW)이나 해석할 수 없는 문자열은 추적하지 않는다(null).
     */
    fun register(
        ascii: String,
        label: String = "",
        nowMs: Long,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): PendingCommand? {
        val echo = CommandEchoParser.parse(ascii) ?: return null
        if (echo.kind == CommandEchoKind.WEIGHT_REQUEST) return null
        val p = PendingCommand(
            id = nextId++,
            ascii = echo.ascii,
            kind = echo.kind,
            step = echo.step,
            rawValue = echo.rawValue,
            label = label,
            startedAtMs = nowMs,
            timeoutMs = timeoutMs.coerceAtLeast(1L)
        )
        pending.add(p)
        return p
    }

    /**
     * 들어온 메아리와 정확히 같은 명령을 기다리고 있으면 그 항목을 제거하고 돌려준다.
     * 같은 명령을 연달아 여러 번 보냈으면 가장 최근 항목을 맞춘다.
     */
    fun match(echo: CommandEcho, nowMs: Long): PendingCommand? {
        expire(nowMs)
        if (echo.kind == CommandEchoKind.WEIGHT_REQUEST) return null
        for (i in pending.indices.reversed()) {
            if (pending[i].ascii == echo.ascii) return pending.removeAt(i)
        }
        return null
    }

    /** 시간 초과된 대기 항목을 제거하고 돌려준다. */
    fun expire(nowMs: Long): List<PendingCommand> {
        val expired = ArrayList<PendingCommand>()
        val it = pending.iterator()
        while (it.hasNext()) {
            val p = it.next()
            if (p.isExpired(nowMs)) {
                it.remove()
                expired.add(p)
            }
        }
        return expired
    }

    /** 지정한 id 의 대기 항목을 취소(시간 초과 처리)한다. 이미 처리됐으면 null. */
    fun cancel(id: Long): PendingCommand? {
        for (i in pending.indices) {
            if (pending[i].id == id) return pending.removeAt(i)
        }
        return null
    }

    fun pendingCount(): Int = pending.size

    fun clear() {
        pending.clear()
    }

    companion object {
        /** 명령 송신 후 메아리를 기다리는 최대 시간 (기본 1.8초) */
        const val DEFAULT_TIMEOUT_MS = 1800L
    }
}
