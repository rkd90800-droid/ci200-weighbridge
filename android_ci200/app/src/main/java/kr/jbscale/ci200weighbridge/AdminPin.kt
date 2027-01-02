package kr.jbscale.ci200weighbridge

/**
 * v3.0.0 — 관리자 PIN 잠금 규칙 (순수 Kotlin).
 *
 * 설정 탭을 열 때 묻는 4자리 숫자 PIN. 설정(DB settings)의 두 키를 쓴다:
 *  - `admin_pin_enabled` 기본 "0" (꺼짐 — 덮어 설치한 사용자가 잠기지 않게)
 *  - `admin_pin_code`    4자리 숫자 문자열, 기본 ""
 *
 * `admin_pin_enabled` 가 "1" 이어도 저장된 코드가 4자리 숫자가 아니면(손상·복원 사고) 잠그지 않는다 —
 * 들어갈 방법이 없는 잠금을 만들어 사용자를 가두지 않기 위해서다.
 */
object AdminPin {
    const val KEY_ENABLED = "admin_pin_enabled"
    const val KEY_CODE = "admin_pin_code"
    const val LENGTH = 4

    private val PIN_REGEX = Regex("^\\d{4}$")

    /** 4자리 숫자인가. */
    fun isValid(code: String?): Boolean = PIN_REGEX.matches((code ?: "").trim())

    /** 설정값으로 실제 잠금이 걸려 있는가. */
    fun isLocked(enabledRaw: String?, code: String?): Boolean {
        return enabledRaw?.trim() == "1" && isValid(code)
    }
}
