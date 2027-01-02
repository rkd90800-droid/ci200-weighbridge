package kr.jbscale.ci200weighbridge

/**
 * v3.0.0 — 상호 · 연락처 커스텀 브랜딩(순수 Kotlin, Android 의존 없음).
 *
 * 설정(DB settings)의 `brand_*` 키 네 개를 읽어 앱 상단 제목 · A4 전표 · 공유 글 · CSV 머리말에
 * 그대로 반영한다. 기본값은 강병열 팀장(전자저울 전북총판) 기준이지만, 다른 거래처에 납품할 때는
 * 설정 탭의 `업체 · 전표 브랜딩` 카드에서 그 업체 정보로 바꾸면 된다.
 *
 *  - `brand_app_title`     기본 "CI-600 모니터"      → 상단 앱 바 제목 · 공유/CSV/전표 이름
 *  - `brand_company`       기본 "전자저울 전북총판"   → 전표 꼬리말 · 공유 서명 · CSV 머리말
 *  - `brand_phone`         기본 "010-8555-5033"       → 전표 꼬리말 `A/S ...` · `앱 정보 · A/S` 전화 버튼
 *  - `brand_ticket_title`  기본 "중량 측정 전표"      → A4 전표 제목
 */
data class BrandingSettings(
    val appTitle: String = DEFAULT_APP_TITLE,
    val company: String = DEFAULT_COMPANY,
    val phone: String = DEFAULT_PHONE,
    val ticketTitle: String = DEFAULT_TICKET_TITLE
) {
    /** 전표 꼬리말: `전자저울 전북총판  |  A/S 010-8555-5033` (비어 있는 항목은 자연스럽게 줄인다). */
    val footer: String
        get() {
            val c = company.trim()
            val p = phone.trim()
            return when {
                c.isNotEmpty() && p.isNotEmpty() -> "$c  |  A/S $p"
                c.isNotEmpty() -> c
                p.isNotEmpty() -> "A/S $p"
                else -> appTitle.trim().ifEmpty { DEFAULT_APP_TITLE }
            }
        }

    /** 공유 글 · CSV 머리말에 쓰는 한 줄 서명: `CI-600 모니터 · 전자저울 전북총판 · A/S 010-8555-5033` */
    val signature: String
        get() {
            val parts = ArrayList<String>()
            val t = appTitle.trim()
            val c = company.trim()
            val p = phone.trim()
            if (t.isNotEmpty()) parts.add(t)
            if (c.isNotEmpty()) parts.add(c)
            if (p.isNotEmpty()) parts.add("A/S $p")
            return parts.joinToString(" · ")
        }

    /** 업체명과 전화를 함께 보여 주는 한 줄: `전자저울 전북총판  |  A/S 010-8555-5033` */
    val footerLine: String get() = footer

    companion object {
        const val KEY_APP_TITLE = "brand_app_title"
        const val KEY_COMPANY = "brand_company"
        const val KEY_PHONE = "brand_phone"
        const val KEY_TICKET_TITLE = "brand_ticket_title"

        const val DEFAULT_APP_TITLE = "CI-600 모니터"
        const val DEFAULT_COMPANY = "전자저울 전북총판"
        const val DEFAULT_PHONE = "010-8555-5033"
        const val DEFAULT_TICKET_TITLE = "중량 측정 전표"

        /** 브랜딩 설정 키 네 개(설정 백업 · 복원에서 쓰는 허용 목록 보조). */
        val KEYS: List<String> = listOf(KEY_APP_TITLE, KEY_COMPANY, KEY_PHONE, KEY_TICKET_TITLE)

        val DEFAULTS: Map<String, String> = linkedMapOf(
            KEY_APP_TITLE to DEFAULT_APP_TITLE,
            KEY_COMPANY to DEFAULT_COMPANY,
            KEY_PHONE to DEFAULT_PHONE,
            KEY_TICKET_TITLE to DEFAULT_TICKET_TITLE
        )

        /**
         * 설정 맵에서 브랜딩을 읽는다.
         * 앱 제목과 전표 제목은 비어 있으면 기본값으로 되돌린다(제목 없는 화면·전표를 막는다).
         * 업체명·전화는 사용자가 일부러 비울 수 있으므로 빈 값을 그대로 둔다(꼬리말이 자연스럽게 줄어든다).
         */
        fun from(settings: Map<String, String>): BrandingSettings {
            fun raw(key: String, def: String): String = (settings[key] ?: def).trim()
            return BrandingSettings(
                appTitle = raw(KEY_APP_TITLE, DEFAULT_APP_TITLE).ifEmpty { DEFAULT_APP_TITLE },
                company = raw(KEY_COMPANY, DEFAULT_COMPANY),
                phone = raw(KEY_PHONE, DEFAULT_PHONE),
                ticketTitle = raw(KEY_TICKET_TITLE, DEFAULT_TICKET_TITLE).ifEmpty { DEFAULT_TICKET_TITLE }
            )
        }
    }
}
