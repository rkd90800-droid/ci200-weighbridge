package kr.jbscale.ci200weighbridge

/**
 * v3.0.0 — 앱 이름·버전 상수(순수 Kotlin).
 *
 * `app/build.gradle.kts` 의 versionName/versionCode 와 같은 값을 유지한다.
 * 전표·공유 글·CSV ·설정 백업 JSON·`앱 정보` 카드가 모두 이 값을 읽는다.
 */
object AppInfo {
    const val VERSION_NAME = "3.0.0"
    const val VERSION_CODE = 14
    const val RELEASE_NAME = "상용 납품 에디션"

    /** 설정 백업 JSON 의 최상위 `"app"` 값 — 다른 앱의 JSON 과 섞이지 않게 하는 식별자. */
    const val BACKUP_APP_NAME = "CI-600 Monitor"
}
