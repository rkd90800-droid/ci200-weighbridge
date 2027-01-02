package kr.jbscale.ci200weighbridge

import java.util.Locale

/**
 * v2.1.0 — 저울 한 대(저울 1 / 저울 2)의 설정 스냅샷.
 *
 * 저장 키(DB settings)를 채널별로 완전히 분리한다:
 *  - **저울 1** 은 v2.0.0 의 기존 키를 그대로 쓴다 — 덮어 설치해도 저장해 둔
 *    `14.5.175.83:45051` 연결·Device ID·접점 값이 그대로 살아난다(자동 이관).
 *      conn_mode → `tcp_mode`, host → `tcp_host`, port → `tcp_port`, server_port → `tcp_listen_port`,
 *      device_id → `device_id`, decimal_places → `decimal_places`, command_mode_poll → `command_mode_poll`,
 *      poll_interval_ms → `poll_interval_ms`, sp1_value/sp2_value/sim_mode → 같은 이름,
 *      detected_decimals → `detected_decimals` (새 키 `s1_enabled`, `s1_label` 만 추가)
 *  - **저울 2** 는 `s2_` 접두사 키를 쓴다 — `s2_enabled`, `s2_label`, `s2_conn_mode`, `s2_tcp_host`,
 *    `s2_tcp_port`, `s2_server_port`, `s2_device_id`, `s2_decimal_places`, `s2_command_mode_poll`,
 *    `s2_poll_interval_ms`, `s2_sp1_value`, `s2_sp2_value`, `s2_sim_mode`, `s2_detected_decimals`.
 *
 * 순수 Kotlin 이다(Android·DB 의존 없음) — [from] 으로 설정 맵에서 읽기만 한다.
 */
data class ScaleConfig(
    val index: Int,
    val enabled: Boolean,
    val label: String,
    /** "SERVER" = 폰이 TCP 서버(수신 대기, NetEye 가 Client) / "CLIENT" = 폰이 직접 접속(NetEye 가 Server) */
    val connMode: String,
    val host: String,
    /** CLIENT 모드에서 접속할 NetEye 포트 */
    val port: Int,
    /** SERVER 모드에서 폰이 수신 대기할 포트 */
    val serverPort: Int,
    /** CI-600 F26 Device ID 두 자리 문자열 "00"~"99" */
    val deviceId: String,
    /** "AUTO" | "0" | "1" | "2" | "3" */
    val decimalPlaces: String,
    val commandModePoll: Boolean,
    val pollIntervalMs: Long,
    val sp1Value: String,
    val sp2Value: String,
    val simMode: Boolean,
    val detectedDecimals: Int
) {
    val isTcpServerMode: Boolean get() = connMode != "CLIENT"

    /** 지금 적용 중인 표시 소수 자리수 (AUTO 면 최근 수신 프레임에서 감지한 자리수). */
    fun activeDecimals(): Int = WeightFormat.resolveDecimals(decimalPlaces, detectedDecimals)

    /** 설정의 저울 Device ID(F26, 00~99)를 정수로. */
    fun deviceIdInt(): Int = Ci200Protocol.normalizeDeviceId(deviceId).toIntOrNull() ?: 0

    companion object {
        const val SCALE1 = 1
        const val SCALE2 = 2

        const val MODE_SERVER = "SERVER"
        const val MODE_CLIENT = "CLIENT"

        const val DEFAULT_POLL_MS = 300L
        const val MIN_POLL_MS = 150L
        const val MAX_POLL_MS = 2000L

        /** 논리 이름 → 실제 DB settings 키. 채널(1/2)마다 완전히 다른 키를 돌려준다. */
        private val SCALE1_KEYS: Map<String, String> = mapOf(
            "enabled" to "s1_enabled",
            "label" to "s1_label",
            "conn_mode" to "tcp_mode",
            "host" to "tcp_host",
            "port" to "tcp_port",
            "server_port" to "tcp_listen_port",
            "device_id" to "device_id",
            "decimal_places" to "decimal_places",
            "command_mode_poll" to "command_mode_poll",
            "poll_interval_ms" to "poll_interval_ms",
            "sp1_value" to "sp1_value",
            "sp2_value" to "sp2_value",
            "sim_mode" to "sim_mode",
            "detected_decimals" to "detected_decimals"
        )

        private val SCALE2_KEYS: Map<String, String> = mapOf(
            "enabled" to "s2_enabled",
            "label" to "s2_label",
            "conn_mode" to "s2_conn_mode",
            "host" to "s2_tcp_host",
            "port" to "s2_tcp_port",
            "server_port" to "s2_server_port",
            "device_id" to "s2_device_id",
            "decimal_places" to "s2_decimal_places",
            "command_mode_poll" to "s2_command_mode_poll",
            "poll_interval_ms" to "s2_poll_interval_ms",
            "sp1_value" to "s2_sp1_value",
            "sp2_value" to "s2_sp2_value",
            "sim_mode" to "s2_sim_mode",
            "detected_decimals" to "s2_detected_decimals"
        )

        private val SCALE1_DEFAULTS: Map<String, String> = mapOf(
            "enabled" to "1",
            "label" to "저울 1",
            "conn_mode" to MODE_SERVER,
            "host" to "10.11.105.123",
            "port" to "5051",
            "server_port" to "4001",
            "device_id" to "00",
            "decimal_places" to WeightFormat.AUTO,
            "command_mode_poll" to "1",
            "poll_interval_ms" to "300",
            "sp1_value" to "",
            "sp2_value" to "",
            "sim_mode" to "1",
            "detected_decimals" to "0"
        )

        private val SCALE2_DEFAULTS: Map<String, String> = mapOf(
            "enabled" to "1",
            "label" to "저울 2",
            "conn_mode" to MODE_SERVER,
            "host" to "",
            "port" to "45052",
            "server_port" to "4002",
            "device_id" to "00",
            "decimal_places" to WeightFormat.AUTO,
            "command_mode_poll" to "1",
            "poll_interval_ms" to "300",
            "sp1_value" to "",
            "sp2_value" to "",
            "sim_mode" to "0",
            "detected_decimals" to "0"
        )

        fun keysFor(index: Int): Map<String, String> = if (index == SCALE2) SCALE2_KEYS else SCALE1_KEYS

        private fun defaultsFor(index: Int): Map<String, String> = if (index == SCALE2) SCALE2_DEFAULTS else SCALE1_DEFAULTS

        /** 채널의 실제 DB settings 키. 예) key(1, "host") = "tcp_host", key(2, "host") = "s2_tcp_host". */
        fun key(index: Int, name: String): String = keysFor(index).getValue(name)

        /** 아무 설정이 없는 상태의 기본값. */
        fun defaults(index: Int): ScaleConfig = from(emptyMap(), index)

        /** poll_interval_ms 를 150~2000ms 로 제한한다. 비었거나 숫자가 아니면 300ms. */
        fun clampPollMs(raw: String?): Long {
            val n = raw?.trim()?.toLongOrNull() ?: DEFAULT_POLL_MS
            return n.coerceIn(MIN_POLL_MS, MAX_POLL_MS)
        }

        /**
         * 설정 맵에서 채널 하나의 설정을 읽는다. 맵에 없는 키는 그 채널의 기본값을 쓴다.
         * 저울 1 은 v2.0.0 키(tcp_mode/tcp_host/…)에서, 저울 2 는 s2_* 키에서만 읽으므로
         * 서로의 값을 절대 섞지 않는다.
         */
        fun from(settings: Map<String, String>, index: Int): ScaleConfig {
            val keys = keysFor(index)
            val defaults = defaultsFor(index)
            fun raw(name: String): String {
                val key = keys.getValue(name)
                val fromSettings = settings[key]
                if (fromSettings != null) return fromSettings.trim()
                return defaults.getValue(name).trim()
            }

            val mode = raw("conn_mode").uppercase(Locale.US).let { if (it == MODE_CLIENT) MODE_CLIENT else MODE_SERVER }
            val hostRaw = raw("host")
            val host = if (hostRaw.isEmpty() && index == SCALE1) defaults.getValue("host") else hostRaw
            val port = raw("port").toIntOrNull()?.coerceIn(1, 65535) ?: defaults.getValue("port").toInt()
            val serverPort = raw("server_port").toIntOrNull()?.coerceIn(1, 65535) ?: defaults.getValue("server_port").toInt()
            val deviceId = Ci200Protocol.normalizeDeviceId(raw("device_id"))
            val decimals = raw("decimal_places").uppercase(Locale.US).let {
                if (it == WeightFormat.AUTO) WeightFormat.AUTO
                else {
                    val n = it.toIntOrNull()
                    if (n != null && n in 0..WeightFormat.MAX_DECIMALS) n.toString() else WeightFormat.AUTO
                }
            }
            val detected = raw("detected_decimals").toIntOrNull()?.coerceIn(0, WeightFormat.MAX_DECIMALS) ?: 0
            val labelRaw = raw("label")
            val label = labelRaw.ifEmpty { defaults.getValue("label") }

            return ScaleConfig(
                index = if (index == SCALE2) SCALE2 else SCALE1,
                enabled = raw("enabled") == "1",
                label = label,
                connMode = mode,
                host = host,
                port = port,
                serverPort = serverPort,
                deviceId = deviceId,
                decimalPlaces = decimals,
                commandModePoll = raw("command_mode_poll") == "1",
                pollIntervalMs = clampPollMs(raw("poll_interval_ms")),
                sp1Value = settings[keys.getValue("sp1_value")] ?: defaults.getValue("sp1_value"),
                sp2Value = settings[keys.getValue("sp2_value")] ?: defaults.getValue("sp2_value"),
                simMode = raw("sim_mode") == "1",
                detectedDecimals = detected
            )
        }
    }
}
