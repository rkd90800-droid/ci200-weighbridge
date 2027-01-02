package kr.jbscale.ci200weighbridge

import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 모니터 탭 (v2.0.0) — 외부에서 CI-600 원격 중량을 확인하는 화면.
 *
 *  - 다크 히어로 카드: 큰 현재 중량 · 상태(안정/불안정/과부하) · 마지막 수신 시각 · 연결 원본 · 영점(ZERO)
 *  - 접점 설정 카드: SP1(1차) / SP2(2차) 값 입력 + 전송
 *  - 연결이 끊겼을 때만 나타나는 빠른 연결 배너(다시 연결 / 연결 설정)
 *  - 보낸 명령(SP1·SP2·영점)은 저울이 되돌려 보내는 메아리로 '저울 적용 확인'을 표시한다.
 * 그래프·계근 입력·차량 정보는 없다.
 */
class MonitorFragment : Fragment() {

    private lateinit var db: WeighbridgeDb

    private lateinit var connectBanner: View
    private lateinit var tvBannerText: TextView
    private lateinit var btnBannerReconnect: MaterialButton
    private lateinit var btnBannerSettings: MaterialButton

    private lateinit var tvStatusPill: TextView
    private lateinit var tvLastUpdate: TextView
    private lateinit var tvWeight: TextView
    private lateinit var tvUnit: TextView
    private lateinit var tvSource: TextView
    private lateinit var btnZero: MaterialButton
    private lateinit var tvZeroStatus: TextView

    private lateinit var tvDeviceIdPill: TextView
    private lateinit var etSp1: EditText
    private lateinit var etSp2: EditText
    private lateinit var btnSendSp1: MaterialButton
    private lateinit var btnSendSp2: MaterialButton
    private lateinit var tvSp1Status: TextView
    private lateinit var tvSp2Status: TextView

    private var pendingFrame: Ci200Frame? = null
    private var lastFrameAtMs: Long = 0L
    private var weightFormat = WeightFormatConfig()

    private var sp1Seq = 0
    private var sp2Seq = 0
    private var zeroSeq = 0
    private var loadingInputs = false

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.KOREA)
    private val uiHandler = Handler(Looper.getMainLooper())

    private val frameListener: (Ci200Frame) -> Unit = { frame ->
        pendingFrame = frame
        lastFrameAtMs = System.currentTimeMillis()
        renderTick()
    }
    private val stateListener: (String) -> Unit = { _ -> renderTick() }

    private val ticker = object : Runnable {
        override fun run() {
            renderTick()
            uiHandler.postDelayed(this, 250L)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_monitor, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val act = requireActivity() as MainActivity
        db = act.db
        bindViews(view)
        setupBanner()
        setupZero()
        setupSetpoints()

        act.addFrameListener(frameListener)
        act.addStateListener(stateListener)
        pendingFrame = act.latestFrame

        applySettings()
        updateDeviceIdPill()
        renderTick()
        uiHandler.post(ticker)
    }

    override fun onDestroyView() {
        uiHandler.removeCallbacks(ticker)
        val act = activity as? MainActivity
        act?.removeFrameListener(frameListener)
        act?.removeStateListener(stateListener)
        super.onDestroyView()
    }

    fun onShown() {
        if (!isAdded || view == null || !::db.isInitialized) return
        applySettings()
        updateDeviceIdPill()
        renderTick()
    }

    private fun bindViews(view: View) {
        connectBanner = view.findViewById(R.id.connectBanner)
        tvBannerText = view.findViewById(R.id.tvBannerText)
        btnBannerReconnect = view.findViewById(R.id.btnBannerReconnect)
        btnBannerSettings = view.findViewById(R.id.btnBannerSettings)

        tvStatusPill = view.findViewById(R.id.tvStatusPill)
        tvLastUpdate = view.findViewById(R.id.tvLastUpdate)
        tvWeight = view.findViewById(R.id.tvWeight)
        tvUnit = view.findViewById(R.id.tvUnit)
        tvSource = view.findViewById(R.id.tvSource)
        btnZero = view.findViewById(R.id.btnZero)
        tvZeroStatus = view.findViewById(R.id.tvZeroStatus)

        tvDeviceIdPill = view.findViewById(R.id.tvDeviceIdPill)
        etSp1 = view.findViewById(R.id.etSp1)
        etSp2 = view.findViewById(R.id.etSp2)
        btnSendSp1 = view.findViewById(R.id.btnSendSp1)
        btnSendSp2 = view.findViewById(R.id.btnSendSp2)
        tvSp1Status = view.findViewById(R.id.tvSp1Status)
        tvSp2Status = view.findViewById(R.id.tvSp2Status)
    }

    private fun applySettings() {
        if (!isAdded || !::db.isInitialized) return
        weightFormat = WeightFormatConfig.from(db.getSettings())
    }

    private fun updateDeviceIdPill() {
        if (!::tvDeviceIdPill.isInitialized || !::db.isInitialized) return
        val id = Ci200Protocol.normalizeDeviceId(db.getSetting("device_id"))
        val text = "ID $id"
        if (tvDeviceIdPill.text.toString() != text) tvDeviceIdPill.text = text
    }

    /** 지금 적용 중인 표시 소수 자리수 (AUTO 면 최근 수신한 저울 프레임에서 감지한 자리수). */
    private fun activeDecimals(): Int {
        return WeightFormat.resolveDecimals(weightFormat.setting, weightFormat.detectedDecimals)
    }

    /** 설정의 저울 Device ID(F26, 00~99)를 정수로 읽는다. */
    private fun currentDeviceId(): Int {
        return Ci200Protocol.normalizeDeviceId(db.getSetting("device_id")).toIntOrNull() ?: 0
    }

    // ------------------------------------------------------------------
    // 빠른 연결 배너
    // ------------------------------------------------------------------
    private fun setupBanner() {
        btnBannerReconnect.setOnClickListener {
            val act = activity as? MainActivity ?: return@setOnClickListener
            act.restartSource()
        }
        btnBannerSettings.setOnClickListener {
            (activity as? MainActivity)?.openSettingsTab()
        }
    }

    // ------------------------------------------------------------------
    // 영점 (ZERO) + 저울 적용 확인
    // ------------------------------------------------------------------
    private fun setupZero() {
        btnZero.setOnClickListener { onZeroClicked() }
    }

    private fun onZeroClicked() {
        val act = activity as? MainActivity ?: return
        if (!isAdded || !::btnZero.isInitialized) return
        val seq = ++zeroSeq
        fun isCurrent(): Boolean = zeroSeq == seq
        val deviceId = currentDeviceId()
        val ascii = Ci200Protocol.zeroCommandAscii(deviceId)

        fun awaitAck(simulated: Boolean) {
            if (!isCurrent()) return
            setCaption(tvZeroStatus, "확인 중…", R.color.hero_feedback_warn)
            act.awaitCommandAck(ascii, "영점", simulated) { outcome ->
                if (!isAdded || !isCurrent() || !::tvZeroStatus.isInitialized) return@awaitCommandAck
                if (outcome.confirmed) {
                    val time = timeFormat.format(Date(outcome.timestampMs))
                    val sim = if (outcome.simulated) " (시뮬레이터)" else ""
                    setCaption(tvZeroStatus, "✓ 영점 적용 확인 · $time$sim", R.color.hero_feedback_ok)
                    view?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                } else {
                    setCaption(tvZeroStatus, "⚠ 응답 없음 (연결·Menu-2207=6 확인)", R.color.hero_feedback_error)
                }
            }
        }

        if (act.isSimMode) {
            act.zeroSimulator()
            awaitAck(simulated = true)
            return
        }
        setCaption(tvZeroStatus, "전송 중…", R.color.hero_feedback_warn)
        act.sendZeroCommand(deviceId) { ok ->
            if (!isAdded || !isCurrent()) return@sendZeroCommand
            if (ok) {
                awaitAck(simulated = false)
            } else {
                setCaption(tvZeroStatus, "✗ 전송 실패 — 연결된 저울이 없습니다", R.color.hero_feedback_error)
            }
        }
    }

    // ------------------------------------------------------------------
    // CI-600 접점 설정 (SP1 / SP2) — Command Mode 2 (Menu-2207 = 6)
    // D{dd}S{step}{5자리}\r\n — 소수점 없이 정수로 보낸다 (매뉴얼: "Please input without the decimal point.")
    // ------------------------------------------------------------------
    private fun setupSetpoints() {
        loadingInputs = true
        etSp1.setText(db.getSetting(WeighbridgeDb.SETTING_SP1_VALUE) ?: "")
        etSp2.setText(db.getSetting(WeighbridgeDb.SETTING_SP2_VALUE) ?: "")
        loadingInputs = false

        val watcher1 = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (loadingInputs) return
                sp1Seq++
                hideCaption(tvSp1Status)
            }
        }
        val watcher2 = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (loadingInputs) return
                sp2Seq++
                hideCaption(tvSp2Status)
            }
        }
        etSp1.addTextChangedListener(watcher1)
        etSp2.addTextChangedListener(watcher2)

        etSp1.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                onSendSetpointClicked(1)
                true
            } else {
                false
            }
        }
        etSp2.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                onSendSetpointClicked(2)
                true
            } else {
                false
            }
        }
        btnSendSp1.setOnClickListener { onSendSetpointClicked(1) }
        btnSendSp2.setOnClickListener { onSendSetpointClicked(2) }
    }

    /**
     * 전송 버튼: 입력값을 sp1_value / sp2_value 에 저장하고 저울 명령으로 바꿔 보낸다.
     * 보낸 뒤에는 저울이 같은 명령을 되돌려 보내는지(메아리) 기다려 '저울 적용 확인'을 표시한다.
     */
    private fun onSendSetpointClicked(step: Int) {
        val act = activity as? MainActivity ?: return
        if (!isAdded || !::tvSp1Status.isInitialized) return
        val et = if (step == 1) etSp1 else etSp2
        val statusView = if (step == 1) tvSp1Status else tvSp2Status
        val key = if (step == 1) WeighbridgeDb.SETTING_SP1_VALUE else WeighbridgeDb.SETTING_SP2_VALUE
        val label = if (step == 1) "SP1" else "SP2"
        val text = et.text.toString().trim()
        db.setSetting(key, text)

        val seq = if (step == 1) ++sp1Seq else ++sp2Seq
        fun isCurrent(): Boolean = if (step == 1) sp1Seq == seq else sp2Seq == seq

        val dp = activeDecimals()
        val raw = Ci200Protocol.parseSetpointToRawInt(text, dp)
        if (raw == null) {
            val numeric = text.replace(",", "").replace(" ", "").toBigDecimalOrNull()
            val msg = if (numeric == null) "숫자를 입력해 주세요" else "0 ~ 99999 범위로 입력해 주세요"
            setCaption(statusView, msg, R.color.feedback_error)
            return
        }
        val deviceId = currentDeviceId()
        val ascii = Ci200Protocol.setpointCommandAscii(deviceId, step, raw)
        val display = text.ifEmpty { raw.toString() }
        val labelText = "$label $display"

        fun awaitAck(simulated: Boolean) {
            if (!isCurrent()) return
            setCaption(statusView, "확인 중…", R.color.feedback_warn)
            act.awaitCommandAck(ascii, labelText, simulated) { outcome ->
                if (!isAdded || !isCurrent() || !::tvSp1Status.isInitialized) return@awaitCommandAck
                if (outcome.confirmed) {
                    val time = timeFormat.format(Date(outcome.timestampMs))
                    val sim = if (outcome.simulated) " (시뮬레이터)" else ""
                    setCaption(statusView, "✓ 저울 적용 확인 ($display) · $time 확인$sim", R.color.feedback_ok)
                    view?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                } else {
                    setCaption(statusView, "⚠ 응답 없음 (연결·Menu-2207=6 확인)", R.color.feedback_error)
                }
            }
        }

        if (act.isSimMode) {
            act.previewSetpointSimulator(deviceId, step, raw)
            awaitAck(simulated = true)
            return
        }
        setCaption(statusView, "전송 중…", R.color.feedback_warn)
        act.sendSetpointCommand(deviceId, step, raw) { ok ->
            if (!isAdded || !isCurrent()) return@sendSetpointCommand
            if (ok) {
                awaitAck(simulated = false)
            } else {
                setCaption(statusView, "✗ 전송 실패 — 연결된 저울이 없습니다", R.color.feedback_error)
            }
        }
    }

    // ------------------------------------------------------------------
    // 실시간 표시 (중량 · 상태 · 연결 원본 · 배너)
    // ------------------------------------------------------------------
    private fun renderTick() {
        val act = activity as? MainActivity ?: return
        if (!isAdded || !::tvWeight.isInitialized) return
        val state = act.sourceState
        val connected = state == "connected" || state == "sim"
        val frame = pendingFrame ?: act.latestFrame

        // AUTO 설정이면 지금 들어오는 저울 프레임의 소수 자리수를 바로 따라간다.
        if (connected && frame != null && frame.decimalPlaces != weightFormat.detectedDecimals) {
            weightFormat = weightFormat.copy(detectedDecimals = frame.decimalPlaces)
        }

        renderSource(act, state)
        renderBanner(state)

        if (!connected || frame == null) {
            setWeightText("----", R.color.hero_weight_idle)
            tvUnit.text = "kg"
            tvUnit.setTextColor(color(R.color.hero_label))
            if (state == "listening" || state == "connecting" || state == "reconnecting") {
                setHeroPill("연결 중", R.color.hero_pill_idle_bg, R.color.hero_pill_idle_text)
            } else {
                setHeroPill("대기", R.color.hero_pill_idle_bg, R.color.hero_pill_idle_text)
            }
            tvLastUpdate.text = "--:--:--"
            return
        }

        val kg = frame.weightKg?.toDouble()
        when {
            frame.isOverload -> {
                setWeightText("--------", R.color.hero_weight_error)
                setHeroPill("과부하", R.color.hero_pill_error_bg, R.color.hero_pill_error_text)
            }
            kg == null -> {
                setWeightText("----", R.color.hero_weight_error)
                setHeroPill("오류", R.color.hero_pill_error_bg, R.color.hero_pill_error_text)
            }
            frame.isStable -> {
                setWeightText(weightFormat.format(kg), R.color.hero_weight)
                setHeroPill("안정", R.color.hero_pill_stable_bg, R.color.hero_pill_stable_text)
            }
            frame.isUnstable -> {
                setWeightText(weightFormat.format(kg), R.color.hero_weight_unstable)
                setHeroPill("불안정", R.color.hero_pill_unstable_bg, R.color.hero_pill_unstable_text)
            }
            else -> {
                setWeightText("----", R.color.hero_weight_idle)
                setHeroPill(frame.status.ifEmpty { "대기" }, R.color.hero_pill_idle_bg, R.color.hero_pill_idle_text)
            }
        }
        tvUnit.text = "kg"
        tvUnit.setTextColor(color(R.color.hero_label))
        val at = if (lastFrameAtMs > 0L) lastFrameAtMs else System.currentTimeMillis()
        val timeText = timeFormat.format(Date(at))
        if (tvLastUpdate.text.toString() != timeText) tvLastUpdate.text = timeText
    }

    private fun renderSource(act: MainActivity, state: String) {
        val text = when {
            act.isSimMode || state == "sim" -> "내장 시뮬레이터"
            act.isTcpServerMode -> when (state) {
                "connected" -> if (act.sourcePeer.isNotEmpty()) {
                    "수신됨 (${act.sourcePeer}) · :${act.activeListenPort}"
                } else {
                    "수신됨 · :${act.activeListenPort}"
                }
                "listening" -> "NetEye 접속 대기 · 포트 ${act.activeListenPort}"
                "connecting", "reconnecting" -> "연결 중… · 포트 ${act.activeListenPort}"
                "error" -> "연결 실패 · 포트 ${act.activeListenPort}"
                else -> "연결 안 됨 · 포트 ${act.activeListenPort}"
            }
            else -> {
                val target = "${act.activeHost}:${act.activePort}"
                when (state) {
                    "connected" -> target
                    "connecting", "reconnecting" -> "$target · 연결 중…"
                    "error" -> "$target · 연결 실패"
                    "disconnected" -> "$target · 연결 안 됨"
                    else -> target
                }
            }
        }
        if (tvSource.text.toString() != text) tvSource.text = text
    }

    private fun renderBanner(state: String) {
        val show = state != "connected" && state != "sim"
        if (!show) {
            if (connectBanner.visibility != View.GONE) connectBanner.visibility = View.GONE
            return
        }
        if (connectBanner.visibility != View.VISIBLE) connectBanner.visibility = View.VISIBLE
        val errorStyle = state == "disconnected" || state == "error"
        val text = when (state) {
            "listening" -> "저울(NetEye) 접속을 기다리는 중입니다"
            "connecting", "reconnecting" -> "저울에 연결 중입니다…"
            "error" -> "저울 연결에 실패했습니다"
            else -> "저울 연결이 끊어져 있습니다"
        }
        if (tvBannerText.text.toString() != text) tvBannerText.text = text
        tvBannerText.setTextColor(color(if (errorStyle) R.color.banner_error_text else R.color.banner_warn_text))
        val bgRes = if (errorStyle) R.drawable.bg_banner_error else R.drawable.bg_banner_warn
        if (connectBanner.tag != bgRes) {
            connectBanner.setBackgroundResource(bgRes)
            connectBanner.tag = bgRes
        }
    }

    private fun setWeightText(text: String, colorRes: Int) {
        if (tvWeight.text.toString() != text) tvWeight.text = text
        tvWeight.setTextColor(color(colorRes))
    }

    private fun setHeroPill(text: String, bgRes: Int, textRes: Int) {
        if (tvStatusPill.text.toString() != text) tvStatusPill.text = text
        if (tvStatusPill.tag != bgRes) {
            val bg = GradientDrawable()
            bg.shape = GradientDrawable.RECTANGLE
            bg.cornerRadius = 12f * resources.displayMetrics.density
            bg.setColor(color(bgRes))
            tvStatusPill.background = bg
            tvStatusPill.setPadding(dp(10), dp(3), dp(10), dp(3))
            tvStatusPill.tag = bgRes
        }
        tvStatusPill.setTextColor(color(textRes))
    }

    private fun setCaption(tv: TextView, text: String, colorRes: Int) {
        if (tv.text.toString() != text) tv.text = text
        tv.setTextColor(color(colorRes))
        if (tv.visibility != View.VISIBLE) tv.visibility = View.VISIBLE
    }

    private fun hideCaption(tv: TextView) {
        if (tv.visibility != View.GONE) tv.visibility = View.GONE
    }

    private fun color(resId: Int): Int = ContextCompat.getColor(requireContext(), resId)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
