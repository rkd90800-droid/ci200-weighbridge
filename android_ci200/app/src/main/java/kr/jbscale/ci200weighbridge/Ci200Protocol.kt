package kr.jbscale.ci200weighbridge

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/**
 * CAS CI-200 (계근대용 인디케이터) 22바이트 ASCII 프레임 파서 / 인코더 / 스트림 버퍼.
 *
 * 바이트 위치(0-based):
 *   0..1   상태        "ST"(안정) / "US"(불안정) / "OL"(과부하)
 *   2      ',' (0x2C)
 *   3..4   모드        "GS"(총중량) / "NT"(순중량)
 *   5      ',' (0x2C)
 *   6      Device ID   1바이트 RAW (F26 값 0~99, 44 -> 0x2C ',', 10 -> 0x0A LF)
 *   7      Lamp Status 1바이트 RAW (bit7=1 고정, bit6=Stable, bit5=0 고정,
 *                       bit4=Hold, bit3=Printer, bit2=Gross, bit1=Tare, bit0=Zero)
 *   8      ',' (0x2C)
 *   9..16  무게        ASCII 8바이트, 공백 패딩 (예: "     0.0", "   12450", "   -135 ")
 *   17     공백        (무게와 단위 사이 구분자)
 *   18..19 단위        ASCII 2바이트 ("kg", " t")
 *   20..21 CR LF       (0x0D 0x0A)
 *
 * Device ID 가 원시 바이트라서 ','(0x2C) 나 LF(0x0A) 가 들어올 수 있으므로
 * 절대 split(',') / splitlines() 로 자르지 않고, CR LF 쌍으로만 프레임을 가른 뒤
 * 고정 바이트 인덱스로 읽는다.
 */
class FrameException(message: String) : Exception(message)

data class Ci200Frame(
    val status: String,
    val mode: String,
    val deviceId: Int,
    val lamp: Int,
    val weightText: String,
    /** 무게 원문(8바이트 ASCII 필드)에서 센 소수점 아래 자리수. 예: "   -1.62" → 2, "   12450" → 0, 과부하 → 0 */
    val decimalPlaces: Int,
    val unit: String,
    val weight: BigDecimal?,
    val stable: Boolean,
    val hold: Boolean,
    val printer: Boolean,
    val grossLamp: Boolean,
    val tareLamp: Boolean,
    val zeroLamp: Boolean,
    val lampValid: Boolean,
    val raw: ByteArray
) {
    val isStable: Boolean get() = status == "ST"
    val isUnstable: Boolean get() = status == "US"
    val isOverload: Boolean get() = status == "OL"
    val isGross: Boolean get() = mode == "GS"

    /** 단위를 kg 로 환산한 값 (t 이면 x1000, g 이면 /1000). 환산 불가면 null. */
    val weightKg: BigDecimal?
        get() {
            val w = weight ?: return null
            return when (unit) {
                "kg" -> w
                "t" -> w.multiply(BigDecimal(1000))
                "g" -> w.divide(BigDecimal(1000))
                else -> null
            }
        }

    fun summary(): String {
        val w = if (weight == null) "OL" else "${weight.toPlainString()} $unit"
        return "$status/$mode ID=$deviceId $w (lamp=0x${Integer.toHexString(lamp)})"
    }
}

object Ci200Protocol {
    const val FRAME_LENGTH = 22
    const val MIN_FRAME_LENGTH = 21

    val CR: Byte = 0x0D.toByte()
    val LF: Byte = 0x0A.toByte()
    private val COMMA: Byte = ','.code.toByte()
    private val SPACE: Byte = ' '.code.toByte()

    val VALID_STATUS: Set<String> = setOf("ST", "US", "OL")
    val VALID_MODES: Set<String> = setOf("GS", "NT")
    val VALID_UNITS: Set<String> = setOf("kg", "g", "t", "lb", "oz")

    const val LAMP_FIXED_7 = 0x80
    const val LAMP_STABLE = 0x40
    const val LAMP_FIXED_5 = 0x20
    const val LAMP_HOLD = 0x10
    const val LAMP_PRINTER = 0x08
    const val LAMP_GROSS = 0x04
    const val LAMP_TARE = 0x02
    const val LAMP_ZERO = 0x01

    /** Lamp Status 바이트를 플래그로 만든다 (고정 비트 bit7=1, bit5=0 자동). */
    fun buildLamp(
        stable: Boolean = false,
        gross: Boolean = false,
        hold: Boolean = false,
        printer: Boolean = false,
        tare: Boolean = false,
        zero: Boolean = false
    ): Int {
        var lamp = LAMP_FIXED_7
        if (stable) lamp = lamp or LAMP_STABLE
        if (hold) lamp = lamp or LAMP_HOLD
        if (printer) lamp = lamp or LAMP_PRINTER
        if (gross) lamp = lamp or LAMP_GROSS
        if (tare) lamp = lamp or LAMP_TARE
        if (zero) lamp = lamp or LAMP_ZERO
        return lamp
    }

    /** CI-200 22바이트 프레임을 만든다. weight == null 이면 과부하("--------") 프레임. */
    fun encodeFrame(
        weight: BigDecimal?,
        status: String = "ST",
        mode: String = "GS",
        deviceId: Int = 0,
        unit: String = "kg",
        lamp: Int? = null,
        stable: Boolean? = null,
        zero: Boolean? = null
    ): ByteArray {
        val st = status.uppercase()
        val md = mode.uppercase()
        if (st !in VALID_STATUS) throw FrameException("unknown status: $status")
        if (md !in VALID_MODES) throw FrameException("unknown mode: $mode")
        if (deviceId < 0 || deviceId > 255) throw FrameException("deviceId must be 0..255")
        if (unit.length > 2) throw FrameException("unit must be at most 2 characters")

        val weightField: ByteArray = if (weight == null) {
            "--------".toByteArray(Charsets.US_ASCII)
        } else {
            val s = weight.toPlainString()
            if (s.length > 8) throw FrameException("weight $s does not fit in 8 bytes")
            s.padStart(8, ' ').toByteArray(Charsets.US_ASCII)
        }

        val isStable = stable ?: (st == "ST")
        val isZero = zero ?: (weight != null && weight.compareTo(BigDecimal.ZERO) == 0)
        val lampByte = lamp ?: buildLamp(stable = isStable, gross = (md == "GS"), zero = isZero)
        val unitField = unit.padStart(2, ' ').toByteArray(Charsets.US_ASCII)

        val out = ByteArray(FRAME_LENGTH)
        val head = "$st,$md,".toByteArray(Charsets.US_ASCII) // 6 bytes
        for (i in head.indices) out[i] = head[i]
        out[6] = (deviceId and 0xFF).toByte()
        out[7] = (lampByte and 0xFF).toByte()
        out[8] = COMMA
        for (i in 0 until 8) out[9 + i] = weightField[i]
        out[17] = SPACE
        out[18] = unitField[0]
        out[19] = unitField[1]
        out[20] = CR
        out[21] = LF
        return out
    }

    /** 22바이트(또는 21바이트 변형) 프레임 1개를 고정 위치로 해석한다. */
    fun parseFrame(frame: ByteArray, strict: Boolean = false): Ci200Frame {
        var bytes = frame
        if (bytes.size >= 2 && bytes[bytes.size - 2] == CR && bytes[bytes.size - 1] == LF) {
            bytes = bytes.copyOfRange(0, bytes.size - 2)
        }
        if (strict && bytes.size != FRAME_LENGTH - 2) {
            throw FrameException("strict: frame length ${bytes.size + 2} != 22")
        }
        if (bytes.size < MIN_FRAME_LENGTH - 2 || bytes.size > FRAME_LENGTH - 2) {
            throw FrameException("unexpected frame length: ${bytes.size + 2} bytes")
        }

        val status = String(bytes, 0, 2, Charsets.US_ASCII)
        if (status !in VALID_STATUS) throw FrameException("bad status header: $status")
        val mode = String(bytes, 3, 2, Charsets.US_ASCII)
        if (mode !in VALID_MODES) throw FrameException("bad mode header: $mode")
        if (bytes[2] != COMMA || bytes[5] != COMMA) {
            throw FrameException("missing comma separators in header")
        }

        val deviceId = bytes[6].toInt() and 0xFF
        val lamp = bytes[7].toInt() and 0xFF
        if (bytes[8] != COMMA) throw FrameException("missing comma after lamp byte")

        val weightField = bytes.copyOfRange(9, 17)
        // 단위 자리([17:20]):
        //   - 표준 CAS 22바이트(Menu-2206=1)는 [17]=구분자 공백, [18:20]=단위("kg", " g", " t").
        //   - CI-600A Menu-2206=4 "CAS 22Bytes with relay status" 는 그 [17] 자리에
        //     릴레이 상태 바이트(Out1~Out8, 8비트)가 와도 단위는 그대로 [18:20] 이다.
        //     그래서 [17] 이 공백이 아니라는 이유만으로 단위 위치를 [17:19] 로 옮기지 않는다.
        //   - [17] 에 단위가 바로 붙고 [19] 가 공백인 22바이트 변형(예: "...610.0kg \r\n")과
        //     구분자 공백이 없는 21바이트 변형만 [17:19] 를 단위로 읽는다.
        val unitField: ByteArray = if (bytes.size == FRAME_LENGTH - 2 && (bytes[17] == SPACE || bytes[19] != SPACE)) {
            bytes.copyOfRange(18, 20)
        } else {
            bytes.copyOfRange(17, 19)
        }

        if (weightField.any { (it.toInt() and 0xFF) > 0x7F } || unitField.any { (it.toInt() and 0xFF) > 0x7F }) {
            throw FrameException("non-ascii weight/unit field")
        }
        val weightText = String(weightField, Charsets.US_ASCII)
        val decimalPlaces = countDecimalPlaces(weightText)
        val unit = String(unitField, Charsets.US_ASCII).trim().lowercase()
        if (unit !in VALID_UNITS) throw FrameException("bad unit field: $unit")

        var weight: BigDecimal? = null
        if (status != "OL") {
            // CI-600A 매뉴얼 예시 " -  135 " 처럼 부호와 숫자 사이에 공백이 있어도 "-135" 로 읽는다.
            val t = normalizeWeightNumber(weightText)
            if (t.isNotEmpty() && !t.all { it == '-' }) {
                weight = try {
                    BigDecimal(t)
                } catch (e: NumberFormatException) {
                    null
                }
            }
        }

        val lampValid = (lamp and LAMP_FIXED_7) != 0 && (lamp and LAMP_FIXED_5) == 0
        val raw = ByteArray(bytes.size + 2)
        System.arraycopy(bytes, 0, raw, 0, bytes.size)
        raw[bytes.size] = CR
        raw[bytes.size + 1] = LF

        return Ci200Frame(
            status = status,
            mode = mode,
            deviceId = deviceId,
            lamp = lamp,
            weightText = weightText,
            decimalPlaces = decimalPlaces,
            unit = unit,
            weight = weight,
            stable = (lamp and LAMP_STABLE) != 0,
            hold = (lamp and LAMP_HOLD) != 0,
            printer = (lamp and LAMP_PRINTER) != 0,
            grossLamp = (lamp and LAMP_GROSS) != 0,
            tareLamp = (lamp and LAMP_TARE) != 0,
            zeroLamp = (lamp and LAMP_ZERO) != 0,
            lampValid = lampValid,
            raw = raw
        )
    }

    fun tryParse(frame: ByteArray, strict: Boolean = false): Ci200Frame? {
        return try {
            parseFrame(frame, strict)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * CAS CI-200A 공식 "Zero Point Key" 원격 명령을 만든다.
     * 형식: 'D' + dd(F26 Device ID 2자리 ASCII, 00~99) + 'K' + 'Z' + CR + LF
     * 예) Device ID 00 → "D00KZ\r\n" (44 30 30 4B 5A 0D 0A)
     *     Device ID 11 → "D11KZ\r\n" (44 31 31 4B 5A 0D 0A) — 공식 매뉴얼 예시
     * 범위를 벗어난 Device ID 는 0~99 로 잘라낸다.
     */
    fun encodeZeroCommand(deviceId: Int = 0): ByteArray {
        val head = zeroCommandAscii(deviceId).toByteArray(Charsets.US_ASCII)
        val out = ByteArray(head.size + 2)
        System.arraycopy(head, 0, out, 0, head.size)
        out[head.size] = CR
        out[head.size + 1] = LF
        return out
    }

    /** 영점 명령의 ASCII 부분 (예: "D00KZ"). 토스트·모니터 표시용. */
    fun zeroCommandAscii(deviceId: Int = 0): String {
        return String.format(Locale.US, "D%02dKZ", deviceId.coerceIn(0, 99))
    }

    /**
     * CAS CI-200A 공식 "Weight Request" 원격 명령을 만든다 (F31=4 명령 모드에서 실시간 중량을 받을 때).
     * 형식: 'D' + dd(F26 Device ID 2자리 ASCII, 00~99) + 'K' + 'W' + CR + LF
     * 예) Device ID 00 → "D00KW\r\n" (44 30 30 4B 57 0D 0A)
     *     Device ID 11 → "D11KW\r\n" (44 31 31 4B 57 0D 0A)
     * 저울은 이 명령을 받을 때마다 22바이트 중량 프레임 1개로 응답한다.
     * 범위를 벗어난 Device ID 는 0~99 로 잘라낸다.
     */
    fun encodeWeightRequestCommand(deviceId: Int = 0): ByteArray {
        val head = weightRequestAscii(deviceId).toByteArray(Charsets.US_ASCII)
        val out = ByteArray(head.size + 2)
        System.arraycopy(head, 0, out, 0, head.size)
        out[head.size] = CR
        out[head.size + 1] = LF
        return out
    }

    /** 중량 요청 명령의 ASCII 부분 (예: "D00KW"). */
    fun weightRequestAscii(deviceId: Int = 0): String {
        return String.format(Locale.US, "D%02dKW", deviceId.coerceIn(0, 99))
    }

    // ------------------------------------------------------------------
    // CAS CI-600A Command Mode 2 (Menu-2207 = 6) — 프린터 키 (v2.2.0)
    // 매뉴얼 Appendix 2:
    //   D{ID}KB  Print key       → Indicator response: "Return the received"
    //   D{ID}KC  Total print key → Indicator response: "Return the received"
    // 영점(D{ID}KZ)과 똑같이 저울이 받은 명령을 그대로 되돌려 보내면(메아리) 인쇄가 처리된 것이다.
    // 예) ID 00 → "D00KB\r\n" (44 30 30 4B 42 0D 0A, 6바이트) · "D00KC\r\n" (44 30 30 4B 43 0D 0A, 6바이트)
    //     ID 11 → "D11KB\r\n" (44 31 31 4B 42 0D 0A)
    // ------------------------------------------------------------------

    /** 프린터 키 명령(D{dd}KB CR LF)을 만든다. */
    fun encodePrintCommand(deviceId: Int = 0): ByteArray = commandWithCrlf(printCommandAscii(deviceId))

    /** 프린터 키 명령 — "7" · "07" 같은 Device ID 문자열도 받는다 (0~99 로 정규화). */
    fun encodePrintCommand(deviceId: String?): ByteArray =
        encodePrintCommand(normalizeDeviceId(deviceId).toIntOrNull() ?: 0)

    /** 프린터 키 명령의 ASCII 부분 (예: "D00KB"). 토스트·모니터 표시용. */
    fun printCommandAscii(deviceId: Int = 0): String =
        String.format(Locale.US, "D%02dKB", deviceId.coerceIn(0, 99))

    /** 합계 프린터 키 명령(D{dd}KC CR LF)을 만든다. */
    fun encodeTotalPrintCommand(deviceId: Int = 0): ByteArray = commandWithCrlf(totalPrintCommandAscii(deviceId))

    /** 합계 프린터 키 명령의 ASCII 부분 (예: "D00KC"). */
    fun totalPrintCommandAscii(deviceId: Int = 0): String =
        String.format(Locale.US, "D%02dKC", deviceId.coerceIn(0, 99))

    /** ASCII 명령 끝에 CR LF 를 붙여 바이트 명령으로 만든다. */
    private fun commandWithCrlf(ascii: String): ByteArray {
        val head = ascii.toByteArray(Charsets.US_ASCII)
        val out = ByteArray(head.size + 2)
        System.arraycopy(head, 0, out, 0, head.size)
        out[head.size] = CR
        out[head.size + 1] = LF
        return out
    }

    /** "0" / "00" / "11" 같은 입력을 2자리 Device ID 문자열(00~99)로 정규화한다. */
    fun normalizeDeviceId(raw: String?): String {
        val n = raw?.trim()?.toIntOrNull() ?: 0
        return String.format(Locale.US, "%02d", n.coerceIn(0, 99))
    }

    // ------------------------------------------------------------------
    // CAS CI-600A Command Mode 2 (Menu-2207 = 6) — 1·2차 접점(S1/S2) 설정값 전송
    // 형식: 'D' + dd(F26 Device ID 2자리) + 'S' + step(1~6) + 00000(5자리, 소수점 없음) + CR + LF
    // 예) ID 00, 1차 접점 1500 → "D00S101500\r\n" (44 30 30 53 31 30 31 35 30 30 0D 0A, 12바이트)
    //     ID 00, 2차 접점 3000 → "D00S203000\r\n" (44 30 30 53 32 30 33 30 30 30 0D 0A, 12바이트)
    // 매뉴얼 원문: "* Please input without the decimal point." — 저울은 소수점 없는 정수로 받는다.
    // ------------------------------------------------------------------
    const val SETPOINT_COMMAND_LENGTH = 10
    const val SETPOINT_STEP_MIN = 1
    const val SETPOINT_STEP_MAX = 6
    const val SETPOINT_MAX_RAW = 99999

    /**
     * 접점 설정값 명령(D{dd}S{step}{5자리}\r\n)을 만든다.
     * step 은 1~6, rawIntValue 는 소수점을 뺀 정수 0~99999 만 허용한다.
     */
    fun encodeSetpointCommand(deviceId: Int = 0, step: Int, rawIntValue: Int): ByteArray {
        val head = setpointCommandAscii(deviceId, step, rawIntValue).toByteArray(Charsets.US_ASCII)
        val out = ByteArray(head.size + 2)
        System.arraycopy(head, 0, out, 0, head.size)
        out[head.size] = CR
        out[head.size + 1] = LF
        return out
    }

    /** 접점 설정값 명령의 ASCII 부분 (예: "D00S101500"). 토스트·모니터 표시용. */
    fun setpointCommandAscii(deviceId: Int = 0, step: Int, rawIntValue: Int): String {
        if (step !in SETPOINT_STEP_MIN..SETPOINT_STEP_MAX) {
            throw FrameException("setpoint step must be $SETPOINT_STEP_MIN..$SETPOINT_STEP_MAX: $step")
        }
        if (rawIntValue < 0 || rawIntValue > SETPOINT_MAX_RAW) {
            throw FrameException("setpoint value must be 0..$SETPOINT_MAX_RAW: $rawIntValue")
        }
        return String.format(Locale.US, "D%02dS%d%05d", deviceId.coerceIn(0, 99), step, rawIntValue)
    }

    /**
     * 사용자가 입력한 접점 설정값(예: "1.50" · "1,500")을 저울이 받는 소수점 없는 정수로 바꾼다.
     *
     * 표시 소수 자리수(decimalPlaces)만큼 10^dp 를 곱해 정수로 만들고 반올림(HALF_UP)한다.
     * 예) "1.50", dp=2 → 150 / "1500", dp=0 → 1500 / "12.5", dp=1 → 125 / "1,500", dp=0 → 1500
     * 비었거나 숫자가 아니거나, 음수이거나 99999 를 넘으면 null.
     */
    fun parseSetpointToRawInt(input: String, decimalPlaces: Int): Int? {
        val t = input.replace(",", "").replace(" ", "").trim()
        if (t.isEmpty()) return null
        val value = try {
            BigDecimal(t)
        } catch (e: NumberFormatException) {
            return null
        }
        // 음수는 반올림해서 0 이 되더라도 거부한다
        if (value < BigDecimal.ZERO) return null
        val dp = decimalPlaces.coerceIn(0, 6)
        val scaled = value.movePointRight(dp).setScale(0, RoundingMode.HALF_UP)
        if (scaled < BigDecimal.ZERO) return null
        if (scaled > BigDecimal(SETPOINT_MAX_RAW)) return null
        return scaled.toInt()
    }

    /** 부호('-', '+') 바로 뒤에 붙은 공백들 — CAS CI-600A 는 마이너스 무게를 "-  135" 처럼 보낸다. */
    private val SIGN_SPACES = Regex("^([+-])\\s+")

    /**
     * 무게 원문(8바이트 ASCII 필드)을 BigDecimal 이 읽을 수 있는 숫자 문자열로 바꾼다.
     *
     * CAS CI-600A 매뉴얼(9-4, Weight Data 8 byte)의 마이너스 무게는 부호와 숫자 사이가 공백이다.
     *   135kg  → ' ' ' ' ' ' ' ' '1' '3' '5' ' '  = "    135 "
     *   -135kg → ' ' '-' ' ' ' ' '1' '3' '5' ' '  = " -  135 "
     * 앞뒤 공백을 지우고 부호 바로 뒤의 공백을 붙여 "-135" 로 만든다.
     * 예) " -  135 " → "-135", "-   1.62" → "-1.62", "+  2.5" → "2.5"
     * 숫자 사이에 공백이 낀 이상한 문자열("1 2")은 그대로 두어 BigDecimal 이 걸러 내게 한다.
     */
    fun normalizeWeightNumber(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return t
        return t.replace(SIGN_SPACES, "$1").removePrefix("+")
    }

    /**
     * 무게 원문(8바이트 ASCII 필드)에서 소수점 아래 자리수를 센다.
     * 소수점이 없으면 0, 과부하("--------")도 0. 예: "    0.24" → 2, "   -1.62" → 2, " -  1.62" → 2, "   123.5" → 1
     */
    fun countDecimalPlaces(weightText: String): Int {
        val t = normalizeWeightNumber(weightText)
        val dot = t.indexOf('.')
        if (dot < 0) return 0
        var count = 0
        var i = dot + 1
        while (i < t.length && t[i].isDigit()) {
            count++
            i++
        }
        return count
    }
}

private val HEADER_MARKERS: Array<ByteArray> = arrayOf(
    "ST,".toByteArray(Charsets.US_ASCII),
    "US,".toByteArray(Charsets.US_ASCII),
    "OL,".toByteArray(Charsets.US_ASCII)
)
private val CRLF_BYTES: ByteArray = byteArrayOf(0x0D, 0x0A)
private val CR_BYTE: Byte = 0x0D.toByte()
private val LF_BYTE: Byte = 0x0A.toByte()

private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, from: Int): Int {
    if (needle.isEmpty()) return from
    val last = haystack.size - needle.size
    var i = from
    while (i <= last) {
        var ok = true
        for (j in needle.indices) {
            if (haystack[i + j] != needle[j]) {
                ok = false
                break
            }
        }
        if (ok) return i
        i++
    }
    return -1
}

private fun indexOfCrlf(data: ByteArray): Int {
    var i = 0
    while (i + 1 < data.size) {
        if (data[i] == CR_BYTE && data[i + 1] == LF_BYTE) return i
        i++
    }
    return -1
}

private fun startsWithHeaderPrefix(candidate: ByteArray): Boolean {
    if (candidate.size < 3) return false
    val head = String(candidate, 0, 3, Charsets.US_ASCII)
    return head == "ST," || head == "US," || head == "OL,"
}

private fun resyncBuffer(input: ByteArray): ByteArray {
    var p = -1
    for (marker in HEADER_MARKERS) {
        val q = indexOfBytes(input, marker, 0)
        if (q >= 0 && (p < 0 || q < p)) p = q
    }
    return if (p >= 0) {
        if (p > 0) input.copyOfRange(p, input.size) else input
    } else {
        if (input.size > 3) input.copyOfRange(input.size - 3, input.size) else input
    }
}

/**
 * TCP/시리얼로 조각조각 들어오는 바이트를 모아 CR LF 쌍으로만 프레임을 가르는 버퍼.
 * Device ID 가 0x2C/0x0A 여도 22바이트가 그대로 보존된다.
 *
 * 저울이 보낸 명령을 그대로 되돌려 보내는 메아리(예: "D00S100200", "D00KZ", "D00KW")는
 * 오류로 세지 않고 [onCommandEcho] 로 넘긴다 (v2.0.0 — 접점·영점 적용 확인용).
 */
class Ci200FrameBuffer(
    private val strictLength: Boolean = false,
    private val maxBuffer: Int = 4096,
    private val onCommandEcho: (CommandEcho) -> Unit = {}
) {
    private var buf: ByteArray = ByteArray(0)

    var errorCount: Int = 0
        private set
    var lastError: String? = null
        private set

    val pending: ByteArray
        get() = buf.copyOf()

    fun clear() {
        buf = ByteArray(0)
    }

    fun feed(data: ByteArray): List<ByteArray> {
        if (data.isEmpty()) return emptyList()
        buf = buf + data
        val frames = ArrayList<ByteArray>()

        while (true) {
            val idx = indexOfCrlf(buf)
            if (idx < 0) break
            val candidate = buf.copyOfRange(0, idx)
            buf = buf.copyOfRange(idx + 2, buf.size)

            if (Ci200Protocol.tryParse(candidate, strictLength) != null) {
                frames.add(candidate)
                continue
            }
            val echo = CommandEchoParser.parseBytes(candidate)
            if (echo != null) {
                try {
                    onCommandEcho(echo)
                } catch (e: Exception) {
                    // 메아리 콜백 오류가 프레임 파싱을 막지 않는다
                }
                continue
            }

            errorCount++
            lastError = "invalid candidate (${candidate.size} bytes)"

            var nxt = -1
            for (marker in HEADER_MARKERS) {
                val p = indexOfBytes(candidate, marker, 1)
                if (p >= 0 && (nxt < 0 || p < nxt)) nxt = p
            }
            if (nxt >= 0) {
                buf = candidate.copyOfRange(nxt, candidate.size) + CRLF_BYTES + buf
                continue
            }
            if (startsWithHeaderPrefix(candidate)) {
                continue
            }
            buf = resyncBuffer(buf)
            if (indexOfCrlf(buf) < 0) break
        }

        if (buf.size > maxBuffer) {
            buf = buf.copyOfRange(buf.size - Ci200Protocol.FRAME_LENGTH, buf.size)
            errorCount++
            lastError = "buffer overflow"
        }
        return frames
    }

    fun feedParsed(data: ByteArray): List<Ci200Frame> {
        val out = ArrayList<Ci200Frame>()
        for (f in feed(data)) {
            val parsed = Ci200Protocol.tryParse(f, strictLength)
            if (parsed != null) out.add(parsed)
        }
        return out
    }
}
