package kr.jbscale.ci200weighbridge

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** 설정 백업 JSON 이 올바르지 않을 때 — 메시지를 그대로 사용자에게 보여 준다. */
class BackupFormatException(message: String) : IllegalArgumentException(message)

/** 설정 백업 파일 하나의 내용. */
data class SettingsBackup(
    val app: String,
    val version: String,
    val exportedAt: String,
    val settings: Map<String, String>
)

/**
 * v3.0.0 — 설정 JSON 백업/복원 코덱 (순수 Kotlin, Android·org.json 의존 없음).
 *
 * 내보내기 형식:
 * ```json
 * {
 *   "app": "CI-600 Monitor",
 *   "version": "3.0.0",
 *   "exported_at": "2027-01-02 16:40:00",
 *   "settings": {
 *     "admin_pin_enabled": "0",
 *     "brand_app_title": "CI-600 모니터",
 *     ...
 *   }
 * }
 * ```
 *
 *  - 내보내기는 **비어 있지 않은 설정만** 키 이름 순으로 적는다.
 *  - 복원([decode])은 최상위가 객체이고 `"app"` 이 [AppInfo.BACKUP_APP_NAME] 이며
 *    `"settings"` 가 객체일 때만 받아들인다. 깨진 JSON · 잘못된 이스케이프 · 끝에 붙은 쓰레기 ·
 *    문자열이 아닌 설정값은 [BackupFormatException] 으로 거절한다.
 *  - [allowedKeys] 를 주면 그 목록에 있는 설정 키만 가져온다(모르는 키 무시).
 *  - 4자리 PIN 이 아닌 `admin_pin_code` 는 버리고, `admin_pin_enabled` 는 `"1"`/`"0"` 으로 맞춘다.
 */
object SettingsBackupCodec {

    /** 최상위 `"app"` 값 — 이 앱의 설정 백업임을 나타낸다. */
    const val APP_NAME: String = AppInfo.BACKUP_APP_NAME

    const val KEY_PIN_CODE = "admin_pin_code"
    const val KEY_PIN_ENABLED = "admin_pin_enabled"

    /** 이보다 큰 파일은 설정 백업으로 받지 않는다. */
    const val MAX_JSON_CHARS = 256 * 1024
    const val MAX_KEYS = 500
    const val MAX_VALUE_CHARS = 4096
    const val MAX_DEPTH = 32

    const val DATE_TIME_PATTERN = "yyyy-MM-dd HH:mm:ss"

    private val PIN_REGEX = Regex("^\\d{4}$")
    private val TRUTHY = setOf("1", "true", "yes", "on", "y")

    // ------------------------------------------------------------------
    // 내보내기
    // ------------------------------------------------------------------

    fun encode(
        settings: Map<String, String>,
        version: String = AppInfo.VERSION_NAME,
        exportedAtMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        val cleaned = settings.filter { it.key.isNotBlank() && it.value.isNotEmpty() }.toSortedMap()
        val sb = StringBuilder()
        sb.append("{\n")
        sb.append("  \"app\": ").append(quote(APP_NAME)).append(",\n")
        sb.append("  \"version\": ").append(quote(version)).append(",\n")
        sb.append("  \"exported_at\": ").append(quote(formatDateTime(exportedAtMs, timeZone))).append(",\n")
        if (cleaned.isEmpty()) {
            sb.append("  \"settings\": {}\n}")
            return sb.toString()
        }
        sb.append("  \"settings\": {\n")
        var i = 0
        for ((k, v) in cleaned) {
            sb.append("    ").append(quote(k)).append(": ").append(quote(v))
            i++
            if (i < cleaned.size) sb.append(',')
            sb.append('\n')
        }
        sb.append("  }\n}")
        return sb.toString()
    }

    /** 공백을 뺀 들인 JSON 문자열 하나(큰따옴표 포함). */
    fun quote(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> {
                    if (ch < ' ') {
                        sb.append("\\u").append(String.format(Locale.US, "%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    // ------------------------------------------------------------------
    // 복원
    // ------------------------------------------------------------------

    /**
     * 백업 JSON 을 검증해 읽는다.
     * @param allowedKeys null 이 아니면 그 키만 [SettingsBackup.settings] 에 담는다.
     * @throws BackupFormatException 형식이 잘못됐을 때
     */
    fun decode(json: String, allowedKeys: Set<String>? = null): SettingsBackup {
        if (json.length > MAX_JSON_CHARS) throw BackupFormatException("설정 백업 파일이 너무 큽니다")
        var text = json
        if (text.startsWith("\uFEFF")) text = text.substring(1)
        text = text.trim()
        if (text.isEmpty()) throw BackupFormatException("빈 파일입니다")
        if (!text.startsWith("{")) throw BackupFormatException("설정 백업 JSON 이 아닙니다")

        val root = JsonReader(text).parseDocument() as? JsonObject
            ?: throw BackupFormatException("설정 백업 JSON 의 최상위가 객체가 아닙니다")

        val app = (root["app"] as? JsonString)?.value ?: ""
        if (app != APP_NAME) throw BackupFormatException("CI-600 모니터 설정 백업 파일이 아닙니다")

        val version = when (val v = root["version"]) {
            null, is JsonNull -> ""
            is JsonString -> v.value
            else -> throw BackupFormatException("\"version\" 값이 올바르지 않습니다")
        }
        val exportedAt = when (val v = root["exported_at"]) {
            null, is JsonNull -> ""
            is JsonString -> v.value
            else -> throw BackupFormatException("\"exported_at\" 값이 올바르지 않습니다")
        }

        val settingsObj = root["settings"] as? JsonObject
            ?: throw BackupFormatException("설정 항목(settings)이 없습니다")
        if (settingsObj.size > MAX_KEYS) throw BackupFormatException("설정 항목이 너무 많습니다")

        val out = LinkedHashMap<String, String>()
        for ((k, v) in settingsObj.entries) {
            if (k.isBlank()) continue
            if (allowedKeys != null && k !in allowedKeys) continue
            val raw: String = when (v) {
                is JsonString -> v.value
                is JsonNumber -> v.raw
                is JsonBool -> if (v.value) "true" else "false"
                is JsonNull -> continue
                else -> throw BackupFormatException("설정 '$k' 값은 문자열이어야 합니다")
            }
            if (raw.length > MAX_VALUE_CHARS) throw BackupFormatException("설정 '$k' 값이 너무 깁니다")
            val clean = sanitize(k, raw) ?: continue
            out[k] = clean
        }
        return SettingsBackup(app = app, version = version, exportedAt = exportedAt, settings = out)
    }

    /** 복원해도 안전한 값인지 다듬는다. 버릴 값이면 null. */
    private fun sanitize(key: String, value: String): String? {
        return when (key) {
            KEY_PIN_CODE -> if (PIN_REGEX.matches(value.trim())) value.trim() else null
            KEY_PIN_ENABLED -> if (value.trim().lowercase(Locale.US) in TRUTHY) "1" else "0"
            else -> value
        }
    }

    /** 형식이 올바른 백업 JSON 인가. */
    fun isValid(json: String, allowedKeys: Set<String>? = null): Boolean {
        return try {
            decode(json, allowedKeys)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun formatDateTime(tsMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val fmt = SimpleDateFormat(DATE_TIME_PATTERN, Locale.KOREA)
        fmt.timeZone = timeZone
        return fmt.format(Date(tsMs))
    }

    // ------------------------------------------------------------------
    // 아주 작은 JSON 읽기 (RFC 8259 문법 검사 포함)
    // ------------------------------------------------------------------

    private sealed class JsonValue
    private class JsonObject(val entries: LinkedHashMap<String, JsonValue>) : JsonValue() {
        val size: Int get() = entries.size
        operator fun get(key: String): JsonValue? = entries[key]
    }
    private class JsonArray(val items: List<JsonValue>) : JsonValue()
    private class JsonString(val value: String) : JsonValue()
    private class JsonNumber(val raw: String) : JsonValue()
    private class JsonBool(val value: Boolean) : JsonValue()
    private object JsonNull : JsonValue()

    private class JsonReader(private val s: String) {
        private var pos = 0
        private var depth = 0

        fun parseDocument(): JsonValue {
            skipWs()
            val v = parseValue()
            skipWs()
            if (pos != s.length) fail("JSON 끝에 불필요한 내용이 있습니다")
            return v
        }

        private fun parseValue(): JsonValue {
            skipWs()
            if (pos >= s.length) fail("JSON 이 중간에 끝났습니다")
            return when (val ch = s[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> JsonString(parseString())
                't' -> {
                    expectLiteral("true")
                    JsonBool(true)
                }
                'f' -> {
                    expectLiteral("false")
                    JsonBool(false)
                }
                'n' -> {
                    expectLiteral("null")
                    JsonNull
                }
                else -> if (ch == '-' || ch in '0'..'9') parseNumber() else fail("JSON 문자가 올바르지 않습니다 (위치 $pos)")
            }
        }

        private fun parseObject(): JsonObject {
            enter()
            pos++ // '{'
            val map = LinkedHashMap<String, JsonValue>()
            skipWs()
            if (peek() == '}') {
                pos++
                leave()
                return JsonObject(map)
            }
            while (true) {
                skipWs()
                if (peek() != '"') fail("JSON 키는 큰따옴표 문자열이어야 합니다 (위치 $pos)")
                val key = parseString()
                skipWs()
                if (peek() != ':') fail("JSON 키 뒤에 ':' 이 없습니다 (위치 $pos)")
                pos++
                val value = parseValue()
                map[key] = value
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        leave()
                        return JsonObject(map)
                    }
                    else -> fail("JSON 객체 구분자가 올바르지 않습니다 (위치 $pos)")
                }
            }
        }

        private fun parseArray(): JsonArray {
            enter()
            pos++ // '['
            val items = ArrayList<JsonValue>()
            skipWs()
            if (peek() == ']') {
                pos++
                leave()
                return JsonArray(items)
            }
            while (true) {
                items.add(parseValue())
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        leave()
                        return JsonArray(items)
                    }
                    else -> fail("JSON 배열 구분자가 올바르지 않습니다 (위치 $pos)")
                }
            }
        }

        private fun parseString(): String {
            pos++ // 여는 큰따옴표
            val sb = StringBuilder()
            while (true) {
                if (pos >= s.length) fail("JSON 문자열이 닫히지 않았습니다")
                val ch = s[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (pos >= s.length) fail("JSON 문자열 이스케이프가 잘못되었습니다")
                        val e = s[pos++]
                        when (e) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) fail("JSON 유니코드 이스케이프가 잘못되었습니다")
                                val hex = s.substring(pos, pos + 4)
                                if (!hex.all { isHex(it) }) fail("JSON 유니코드 이스케이프가 잘못되었습니다")
                                sb.append(hex.toInt(16).toChar())
                                pos += 4
                            }
                            else -> fail("JSON 이스케이프 문자를 알 수 없습니다: \\$e")
                        }
                    }
                    ch < ' ' -> fail("JSON 문자열에 제어 문자가 그대로 들어 있습니다")
                    else -> sb.append(ch)
                }
            }
        }

        private fun isHex(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

        private fun parseNumber(): JsonNumber {
            val start = pos
            if (peek() == '-') pos++
            when {
                peek() == '0' -> pos++
                peek() in '1'..'9' -> while (peek() in '0'..'9') pos++
                else -> fail("JSON 숫자가 올바르지 않습니다 (위치 $start)")
            }
            if (peek() == '.') {
                pos++
                if (peek() !in '0'..'9') fail("JSON 숫자가 올바르지 않습니다 (위치 $start)")
                while (peek() in '0'..'9') pos++
            }
            if (peek() == 'e' || peek() == 'E') {
                pos++
                if (peek() == '+' || peek() == '-') pos++
                if (peek() !in '0'..'9') fail("JSON 숫자가 올바르지 않습니다 (위치 $start)")
                while (peek() in '0'..'9') pos++
            }
            return JsonNumber(s.substring(start, pos))
        }

        private fun expectLiteral(lit: String) {
            if (!s.startsWith(lit, pos)) fail("JSON 값이 올바르지 않습니다 (위치 $pos)")
            pos += lit.length
        }

        private fun skipWs() {
            while (pos < s.length) {
                val c = s[pos]
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++ else break
            }
        }

        private fun peek(): Char = if (pos < s.length) s[pos] else '\u0000'

        private fun enter() {
            depth++
            if (depth > MAX_DEPTH) fail("JSON 중첩이 너무 깊습니다")
        }

        private fun leave() {
            depth--
        }

        private fun fail(message: String): Nothing = throw BackupFormatException(message)
    }
}
