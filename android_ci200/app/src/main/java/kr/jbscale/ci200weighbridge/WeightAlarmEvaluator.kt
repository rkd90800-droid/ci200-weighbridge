package kr.jbscale.ci200weighbridge

import java.math.BigDecimal

/** 알림 심각도 — HIGH(빨강) 가 WARN(호박) 보다 먼저 표시된다. */
enum class AlarmSeverity(val label: String) {
    HIGH("긴급"),
    WARN("주의")
}

/**
 * 알림 종류. 선언 순서가 같은 심각도 안의 표시 우선순위다
 * (HIGH: 과부하 → SP2 도달, WARN: SP1 도달 → 연결 끊김/수신 정지).
 */
enum class AlarmKind(val title: String) {
    OVERLOAD("과부하 (OL)"),
    SP2_REACHED("SP2 도달"),
    SP1_REACHED("SP1 도달"),
    CONNECTION_LOST("연결 끊김 / 수신 정지")
}

/** 지금 화면에 띄울 알림 한 건. */
data class AlarmCondition(
    val scaleIndex: Int,
    val scaleLabel: String,
    val kind: AlarmKind,
    val severity: AlarmSeverity,
    val message: String
) {
    val title: String get() = kind.title
    val isHigh: Boolean get() = severity == AlarmSeverity.HIGH
}

/**
 * 알림 판정에 넘기는 저울 한 대의 현재 상태.
 *  - [everConnected] 이번 세션에서 한 번이라도 연결(또는 시뮬레이터)됐는가 — 앱 시작 직후의 연결 전 상태를
 *    `연결 끊김` 으로 오인해 울리지 않기 위한 값이다.
 *  - [live] 지금 통신이 살아 있는가(connected / sim).
 *  - [dataDelayed] 연결은 살아 있는데 수신이 끊긴 지 오래됐는가(`수신 지연`).
 *  - [weightKg] 지금 유효한 중량(kg). 과부하·미수신·불안정 아님(ST/US)일 때만 값이 있다.
 *  - [sp1Kg]/[sp2Kg] 설정된 접점 값(kg). 비었거나 0 이하면 무시한다.
 */
data class AlarmScaleInput(
    val index: Int,
    val label: String,
    val enabled: Boolean,
    val everConnected: Boolean,
    val live: Boolean,
    val dataDelayed: Boolean = false,
    val overload: Boolean = false,
    val weightKg: BigDecimal? = null,
    val sp1Kg: BigDecimal? = null,
    val sp2Kg: BigDecimal? = null,
    val unit: String = "kg"
)

/** 한 번의 갱신 결과. */
data class AlarmEvaluation(
    /** 지금 켜져 있으면서 아직 확인(닫기)하지 않은 알림 — 우선순위 높은 순. */
    val active: List<AlarmCondition>,
    /** 이번 갱신에서 새로 켜진 알림(진동·비프는 이것만 보고 울린다) — 우선순위 높은 순. */
    val newlyTriggered: List<AlarmCondition>,
    /** 배너에 띄울 가장 높은 우선순위 알림. 없으면 null. */
    val banner: AlarmCondition?,
    /** 배너 문구 — 여러 건이면 `… 외 N건`. 없으면 빈 문자열. */
    val bannerText: String
) {
    val hasBanner: Boolean get() = banner != null
    val isHigh: Boolean get() = banner?.isHigh == true
}

/**
 * v3.0.0 — SP1 / SP2 도달 · 과부하(OL) · 연결 끊김/수신 정지 알림 판정기 (순수 Kotlin, Android 의존 없음).
 *
 * 규칙(단위 테스트 `WeightAlarmTest` 로 고정):
 *  - 저울마다 **독립**으로 판정한다(저울 1 알림이 저울 2 알림을 지우거나 만지지 않는다).
 *  - **SP2 도달**(HIGH) 은 지금 유효한 중량이 SP2 이상일 때, **SP1 도달**(WARN) 은 SP1 이상이면서 SP2 미만일 때.
 *    SP1·SP2 가 비었거나 0 이하면 그 접점은 보지 않는다(빈 설정으로 오작동 금지).
 *  - **과부하 (OL)** 는 연결이 살아 있고 프레임이 과부하일 때(HIGH).
 *  - **연결 끊김 / 수신 정지**(WARN) 는 이번 세션에서 한 번이라도 연결된 적이 있고(enabled + everConnected)
 *    지금 살아 있지 않거나 수신이 끊겼을(dataDelayed) 때. 처음 연결 전에는 울리지 않는다.
 *    또 `connLossGraceMs` 동안 계속 끊겨 있어야 새로 울린다 — 설정 저장 등으로 채널이 잠깐 재시작할 때의 오탐 방지.
 *  - **에지 트리거 + 히스테리시스**: 조건이 꺼져 있다가 켜지는 순간에만 `newlyTriggered` 에 들어간다(0.25초마다 반복 알림 금지).
 *    이미 켜진 SP 조건은 기준보다 `hysteresisKg` 만큼 아래로 내려가도 유지되고, 그 아래로 내려가야 꺼진다.
 *    SP2 가 켜져 있는 동안에는 SP1 이 켜지지 않는다.
 *  - **쿨다운**: 한 번 울린 (저울, 종류) 는 `cooldownMs` 안에 꺼졌다 다시 켜져도 `newlyTriggered` 에 또 들어가지 않는다
 *    (배너는 실제 상태대로 다시 보인다).
 *  - **확인(닫기)**: [dismiss] 는 지금 켜진 알림을 모두 확인 처리해 배너를 내린다. 조건이 꺼졌다가 다시 켜지면 다시 뜬다.
 *  - 사용 안 함(`enabled=false`) 저울은 어떤 조건도 켜지 않는다(켜져 있던 알림은 꺼진다).
 *
 * 시계는 모두 인자([nowMs])로만 받으므로 JVM 테스트에서 시간을 마음대로 흘려 시험할 수 있다.
 */
class WeightAlarmEvaluator(
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val hysteresisKg: BigDecimal = DEFAULT_HYSTERESIS_KG,
    private val connLossGraceMs: Long = DEFAULT_CONN_LOSS_GRACE_MS
) {
    private data class AlarmKey(val scaleIndex: Int, val kind: AlarmKind)

    private class KeyState {
        var active: Boolean = false
        var acknowledged: Boolean = false
        var lastTriggerMs: Long = NEVER
        var lostSinceMs: Long = NEVER
    }

    private val states = HashMap<AlarmKey, KeyState>()

    /**
     * 지금 상태로 알림을 갱신한다.
     * @param connectionLossEnabled `alarm_conn_loss` 설정 — false 면 연결 끊김/수신 정지 조건은 켜지지 않는다.
     */
    fun update(
        nowMs: Long,
        inputs: List<AlarmScaleInput>,
        connectionLossEnabled: Boolean = true
    ): AlarmEvaluation {
        val present = HashSet<Int>()
        for (i in inputs) present.add(i.index)
        // 이번 갱신에 없는 저울의 상태는 지운다
        val it = states.entries.iterator()
        while (it.hasNext()) {
            if (!present.contains(it.next().key.scaleIndex)) it.remove()
        }

        val newly = ArrayList<AlarmCondition>()
        val unacked = ArrayList<AlarmCondition>()

        for (input in inputs) {
            val connected = input.enabled && input.live
            val weight = input.weightKg
            val weightValid = connected && !input.overload && weight != null
            val sp1 = input.sp1Kg?.takeIf { it.signum() > 0 }
            val sp2 = input.sp2Kg?.takeIf { it.signum() > 0 }
            val sp2Hit = sp2 != null && weightValid && weight!! >= sp2
            val overloadHit = connected && input.overload
            val connLostRaw = connectionLossEnabled && input.enabled && input.everConnected &&
                !(input.live && !input.dataDelayed)

            for (kind in AlarmKind.values()) {
                val key = AlarmKey(input.index, kind)
                val st = states.getOrPut(key) { KeyState() }
                val raw = when (kind) {
                    AlarmKind.OVERLOAD -> overloadHit
                    AlarmKind.SP2_REACHED -> sp2Hit
                    AlarmKind.SP1_REACHED -> {
                        val sp2On = states[AlarmKey(input.index, AlarmKind.SP2_REACHED)]?.active == true
                        sp1 != null && weightValid && weight!! >= sp1 && !sp2Hit && !sp2On
                    }
                    AlarmKind.CONNECTION_LOST -> connLostRaw
                }
                // 이미 켜진 조건은 히스테리시스 안이면 그대로 유지한다
                val held = raw || (st.active && holdsInHysteresis(kind, input, connected, weightValid, weight, sp1, sp2))

                if (held) {
                    if (!st.active) {
                        if (kind == AlarmKind.CONNECTION_LOST) {
                            if (st.lostSinceMs == NEVER) st.lostSinceMs = nowMs
                            if (connLossGraceMs > 0L && nowMs - st.lostSinceMs < connLossGraceMs) {
                                // 유예 시간이 지날 때까지는 아직 울리지 않는다
                                continue
                            }
                        }
                        st.active = true
                        st.acknowledged = false
                        val fire = st.lastTriggerMs == NEVER || (nowMs - st.lastTriggerMs) >= cooldownMs
                        if (fire) {
                            st.lastTriggerMs = nowMs
                            newly.add(conditionOf(input, kind, weight, sp1, sp2))
                        }
                    }
                    if (!st.acknowledged) {
                        unacked.add(conditionOf(input, kind, weight, sp1, sp2))
                    }
                } else {
                    if (st.active) {
                        st.active = false
                        st.acknowledged = false
                    }
                    st.lostSinceMs = NEVER
                }
            }
        }

        val order = compareBy<AlarmCondition>({ it.severity.ordinal }, { it.kind.ordinal }, { it.scaleIndex })
        unacked.sortWith(order)
        newly.sortWith(order)
        val banner = unacked.firstOrNull()
        val bannerText = when {
            banner == null -> ""
            unacked.size > 1 -> "${banner.message} 외 ${unacked.size - 1}건"
            else -> banner.message
        }
        return AlarmEvaluation(active = unacked, newlyTriggered = newly, banner = banner, bannerText = bannerText)
    }

    /** 이미 켜진 조건이 꺼지지 않고 버티는 범위인가(히스테리시스). */
    private fun holdsInHysteresis(
        kind: AlarmKind,
        input: AlarmScaleInput,
        connected: Boolean,
        weightValid: Boolean,
        weight: BigDecimal?,
        sp1: BigDecimal?,
        sp2: BigDecimal?
    ): Boolean {
        if (!connected || !weightValid || weight == null) return false
        val h = if (hysteresisKg.signum() < 0) BigDecimal.ZERO else hysteresisKg
        return when (kind) {
            AlarmKind.OVERLOAD -> false
            AlarmKind.CONNECTION_LOST -> false
            AlarmKind.SP2_REACHED -> sp2 != null && weight >= sp2.subtract(h)
            AlarmKind.SP1_REACHED -> sp1 != null && weight >= sp1.subtract(h) &&
                !(sp2 != null && weight >= sp2)
        }
    }

    private fun conditionOf(
        input: AlarmScaleInput,
        kind: AlarmKind,
        weight: BigDecimal?,
        sp1: BigDecimal?,
        sp2: BigDecimal?
    ): AlarmCondition {
        val label = input.label.trim().ifEmpty { "저울 ${input.index}" }
        val unit = input.unit.trim().ifEmpty { "kg" }
        val severity = when (kind) {
            AlarmKind.OVERLOAD, AlarmKind.SP2_REACHED -> AlarmSeverity.HIGH
            AlarmKind.SP1_REACHED, AlarmKind.CONNECTION_LOST -> AlarmSeverity.WARN
        }
        val message = when (kind) {
            AlarmKind.OVERLOAD -> "$label 과부하 (OL)"
            AlarmKind.SP2_REACHED -> "$label SP2 도달 — ${fmt(weight)} $unit (기준 ${fmt(sp2)} $unit)"
            AlarmKind.SP1_REACHED -> "$label SP1 도달 — ${fmt(weight)} $unit (기준 ${fmt(sp1)} $unit)"
            AlarmKind.CONNECTION_LOST ->
                if (input.live && input.dataDelayed) "$label 수신 정지 — 저울 데이터가 들어오지 않습니다"
                else "$label 연결 끊김 — 저울 연결을 확인하세요"
        }
        return AlarmCondition(input.index, label, kind, severity, message)
    }

    private fun fmt(v: BigDecimal?): String {
        if (v == null) return "-"
        return v.stripTrailingZeros().toPlainString()
    }

    // ------------------------------------------------------------------
    // 확인 · 초기화 · 조회
    // ------------------------------------------------------------------

    /** 지금 켜진 알림을 모두 확인(닫기) 처리한다 — 배너가 내려간다. 조건 자체는 그대로다. */
    fun dismiss() {
        for (st in states.values) {
            if (st.active) st.acknowledged = true
        }
    }

    /** 한 알림만 확인 처리한다. */
    fun acknowledge(scaleIndex: Int, kind: AlarmKind) {
        val st = states[AlarmKey(scaleIndex, kind)] ?: return
        if (st.active) st.acknowledged = true
    }

    /** 모든 상태를 지운다(알림 기능 끔 · 채널 재시작 등). */
    fun reset() {
        states.clear()
    }

    /** 이 (저울, 종류) 조건이 지금 켜져 있는가(확인 여부와 무관). */
    fun isActive(scaleIndex: Int, kind: AlarmKind): Boolean =
        states[AlarmKey(scaleIndex, kind)]?.active == true

    /** 지금 켜진 조건 수(확인 여부 무관). */
    fun activeCount(): Int = states.values.count { it.active }

    companion object {
        /** 같은 조건이 꺼졌다 다시 켜져도 이 시간 안에는 진동·비프를 다시 울리지 않는다. */
        const val DEFAULT_COOLDOWN_MS = 3_000L

        /** SP1·SP2 해제 히스테리시스(kg) — 기준 아래 이만큼까지 내려가도 조건을 유지한다. */
        val DEFAULT_HYSTERESIS_KG: BigDecimal = BigDecimal("0.5")

        /** 연결 끊김이 이만큼 계속돼야 새로 울린다(채널 재시작 중 오탐 방지). */
        const val DEFAULT_CONN_LOSS_GRACE_MS = 2_000L

        /** 아직 한 번도 울린 적 없음. */
        const val NEVER = Long.MIN_VALUE
    }
}
