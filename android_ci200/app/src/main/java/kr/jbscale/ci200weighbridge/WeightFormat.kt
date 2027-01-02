package kr.jbscale.ci200weighbridge

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * 계량 중량 표시 형식(화면·증명서·CSV 공통).
 *
 * 설정 `decimal_places`:
 *  - `"AUTO"` : 최근 수신한 CI-200 프레임에서 감지한 소수 자리수(fallbackDecimals)를 그대로 따른다.
 *  - `"0"` / `"1"` / `"2"` / `"3"` : 그 소수 자리수로 고정한다.
 *
 * 예) value = -1.62
 *   "0" → "-2", "1" → "-1.6", "2" → "-1.62", "3" → "-1.620", AUTO(2) → "-1.62"
 *   value = 12450, "0" → "12,450"
 */
object WeightFormat {
    const val AUTO = "AUTO"
    const val SETTING_KEY = "decimal_places"
    const val DETECTED_KEY = "detected_decimals"
    const val MAX_DECIMALS = 3

    /** `decimal_places` 설정값을 실제 표시 소수 자리수로 해석한다. AUTO 면 저울에서 감지한 값(fallbackDecimals). */
    fun resolveDecimals(setting: String?, fallbackDecimals: Int = 0): Int {
        val s = (setting ?: AUTO).trim().uppercase(Locale.US)
        val fixed = if (s == AUTO) null else s.toIntOrNull()
        return (fixed ?: fallbackDecimals).coerceIn(0, MAX_DECIMALS)
    }

    /**
     * 천 단위 쉼표 + 고정 소수 자리로 중량을 표시한다.
     * 예: (12450.0, "0") → "12,450" / (-1.62, "2") → "-1.62" / (-1.62, "3") → "-1.620"
     */
    fun formatWeight(value: Double, setting: String?, fallbackDecimals: Int = 0): String {
        val decimals = resolveDecimals(setting, fallbackDecimals)
        val rounded = round(value, decimals)
        val pattern = if (decimals == 0) "#,##0" else "#,##0." + "0".repeat(decimals)
        return DecimalFormat(pattern, DecimalFormatSymbols(Locale.US)).format(rounded)
    }

    /** CSV 처럼 쉼표 구분을 방해하지 않는 곳에서 쓰는 천 단위 쉼표 없는 숫자 형식. */
    fun formatPlain(value: Double, setting: String?, fallbackDecimals: Int = 0): String {
        val decimals = resolveDecimals(setting, fallbackDecimals)
        return round(value, decimals).toPlainString()
    }

    private fun round(value: Double, decimals: Int): BigDecimal {
        var bd = BigDecimal.valueOf(value).setScale(decimals, RoundingMode.HALF_UP)
        // -0.001 을 2자리로 반올림할 때 "-0.00" 이 되지 않도록 0 으로 정리한다.
        if (bd.compareTo(BigDecimal.ZERO) == 0) bd = BigDecimal.ZERO.setScale(decimals)
        return bd
    }
}

/** 불러 둔 설정 스냅샷으로 중량 문자열을 만든다. (매 행마다 DB 를 읽지 않도록) */
data class WeightFormatConfig(
    val setting: String = WeightFormat.AUTO,
    val detectedDecimals: Int = 0
) {
    fun format(value: Double): String = WeightFormat.formatWeight(value, setting, detectedDecimals)

    fun formatPlain(value: Double): String = WeightFormat.formatPlain(value, setting, detectedDecimals)

    companion object {
        fun from(settings: Map<String, String>): WeightFormatConfig {
            val setting = settings[WeightFormat.SETTING_KEY] ?: WeightFormat.AUTO
            val detected = (settings[WeightFormat.DETECTED_KEY] ?: "0").trim().toIntOrNull() ?: 0
            return WeightFormatConfig(setting, detected.coerceIn(0, WeightFormat.MAX_DECIMALS))
        }
    }
}
