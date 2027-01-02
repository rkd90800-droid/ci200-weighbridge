package kr.jbscale.ci200weighbridge

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 모니터 탭 (v3.0.0) — 저울 2대 동시 모니터 + 총중량(합계) + 저장 · 알림.
 *
 *  - **저울 1 카드 · 저울 2 카드** (다크 슬레이트 #111827, 완전 독립):
 *      이름 · 상태 pill · HH:mm:ss · 큰 중량(40sp) · 연결 원본 한 줄 · 영점 · 인쇄(D{dd}KB) · 접점 ▾(접힌 SP1/SP2 패널)
 *  - **총중량 (합계) 카드** (딥 네이비 #0F172A + 스카이 강조):
 *      48sp 큰 합계 · 정직한 상태 pill · 식(`저울 1  346 kg  +  저울 2  120 kg`) · 현장/거래처 메모 입력칸 ·
 *      전체 영점 · 전표 인쇄 · **저장**(에메랄드 — 누르면 바로 기록 탭에 스냅샷 저장)
 *  - v3.0.0 **알림 배너**: SP1/SP2 도달 · 과부하(OL) · 연결 끊김/수신 정지([WeightAlarmEvaluator])를 맨 위에 띄우고
 *      `닫기(확인)` 로 내린다. 설정의 알림 스위치(`alarm_enabled` · `alarm_vibrate` · `alarm_sound` · `alarm_conn_loss`)를 따른다.
 *  - 접점 패널은 기본으로 접혀 있어 두 저울 카드와 합계 카드가 한 화면에 함께 들어온다.
 *  - 연결이 끊긴 저울이 있을 때만 카드 위에 빠른 연결 배너가 나타난다.
 */
class MonitorFragment : Fragment() {

    private lateinit var db: WeighbridgeDb

    private lateinit var alarmBanner: View
    private lateinit var tvAlarmText: TextView
    private lateinit var btnAlarmDismiss: MaterialButton

    private lateinit var connectBanner: View
    private lateinit var tvBannerText: TextView
    private lateinit var btnBannerReconnect: MaterialButton
    private lateinit var btnBannerSettings: MaterialButton

    private lateinit var tvTotalPill: TextView
    private lateinit var tvTotalWeight: TextView
    private lateinit var tvTotalUnit: TextView
    private lateinit var tvTotalBreakdown: TextView
    private lateinit var tvTotalCaption: TextView
    private lateinit var btnZeroAll: MaterialButton
    private lateinit var btnTicketPrint: MaterialButton
    private lateinit var btnSaveRecord: MaterialButton
    private lateinit var etTotalMemo: EditText

    /** 알림 스위치 캐시 (설정 탭에서 바꾸면 모니터 탭 onShown 에서 다시 읽는다). */
    private class AlarmUiConfig(
        val enabled: Boolean = true,
        val vibrate: Boolean = true,
        val sound: Boolean = false,
        val connLoss: Boolean = true
    )

    private var alarmCfg = AlarmUiConfig()
    private val alarmEvaluator = WeightAlarmEvaluator()
    /** 이번 앱 실행에서 저울별로 한 번이라도 연결됐었는지 — 연결 전 `연결 끊김` 오알림 방지. */
    private val everConnected = HashMap<Int, Boolean>()
    private var toneGenerator: ToneGenerator? = null

    private class CardViews(
        val slot: View,
        val root: View,
        val tvLabel: TextView,
        val tvPill: TextView,
        val tvTime: TextView,
        val tvWeight: TextView,
        val tvUnit: TextView,
        val tvEndpoint: TextView,
        val tvCaption: TextView,
        val btnZero: MaterialButton,
        val btnPrint: MaterialButton,
        val btnSpToggle: MaterialButton,
        val spPanel: View,
        val tvDeviceId: TextView,
        val etSp1: EditText,
        val etSp2: EditText,
        val btnSendSp1: MaterialButton,
        val btnSendSp2: MaterialButton,
        val tvSp1Status: TextView,
        val tvSp2Status: TextView
    )

    private class CardState(val index: Int) {
        var lastFrameAtMs: Long = 0L
        var zeroSeq: Int = 0
        var printSeq: Int = 0
        var sp1Seq: Int = 0
        var sp2Seq: Int = 0
        var spExpanded: Boolean = false
        var loadingInputs: Boolean = false
    }

    private val cardViews = HashMap<Int, CardViews>()
    private val cardStates = HashMap<Int, CardState>()

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.KOREA)
    private val uiHandler = Handler(Looper.getMainLooper())

    private val frameListener: (Int, Ci200Frame) -> Unit = { index, _ ->
        cardStates[index]?.lastFrameAtMs = System.currentTimeMillis()
        renderTick()
    }
    private val stateListener: (Int, String) -> Unit = { _, _ -> renderTick() }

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
        bindTopViews(view)
        setupBanner()
        setupTotal()
        inflateScaleCards(view, act)

        act.addFrameListener(frameListener)
        act.addStateListener(stateListener)

        loadSpInputs(act)
        loadAlarmConfig()
        renderTick()
        uiHandler.post(ticker)
    }

    override fun onDestroyView() {
        uiHandler.removeCallbacks(ticker)
        val act = activity as? MainActivity
        act?.removeFrameListener(frameListener)
        act?.removeStateListener(stateListener)
        releaseTone()
        cardViews.clear()
        cardStates.clear()
        super.onDestroyView()
    }

    fun onShown() {
        if (!isAdded || view == null || !::db.isInitialized || cardViews.isEmpty()) return
        val act = activity as? MainActivity ?: return
        act.applyBranding()
        act.refreshConfigs()
        loadSpInputs(act)
        loadAlarmConfig()
        renderTick()
    }

    private fun bindTopViews(view: View) {
        alarmBanner = view.findViewById(R.id.alarmBanner)
        tvAlarmText = view.findViewById(R.id.tvAlarmText)
        btnAlarmDismiss = view.findViewById(R.id.btnAlarmDismiss)

        connectBanner = view.findViewById(R.id.connectBanner)
        tvBannerText = view.findViewById(R.id.tvBannerText)
        btnBannerReconnect = view.findViewById(R.id.btnBannerReconnect)
        btnBannerSettings = view.findViewById(R.id.btnBannerSettings)

        tvTotalPill = view.findViewById(R.id.tvTotalPill)
        tvTotalWeight = view.findViewById(R.id.tvTotalWeight)
        tvTotalUnit = view.findViewById(R.id.tvTotalUnit)
        tvTotalBreakdown = view.findViewById(R.id.tvTotalBreakdown)
        tvTotalCaption = view.findViewById(R.id.tvTotalCaption)
        btnZeroAll = view.findViewById(R.id.btnZeroAll)
        btnTicketPrint = view.findViewById(R.id.btnTicketPrint)
        btnSaveRecord = view.findViewById(R.id.btnSaveRecord)
        etTotalMemo = view.findViewById(R.id.etTotalMemo)
    }

    private fun setupBanner() {
        btnBannerReconnect.setOnClickListener {
            val act = activity as? MainActivity ?: return@setOnClickListener
            act.restartAll()
        }
        btnBannerSettings.setOnClickListener {
            (activity as? MainActivity)?.openSettingsTab()
        }
    }

    private fun setupTotal() {
        btnZeroAll.setOnClickListener { onZeroAllClicked() }
        btnTicketPrint.setOnClickListener { onTicketPrintClicked() }
        btnSaveRecord.setOnClickListener { onSaveRecordClicked() }
        etTotalMemo.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                onSaveRecordClicked()
                true
            } else {
                false
            }
        }
        btnAlarmDismiss.setOnClickListener {
            alarmEvaluator.dismiss()
            renderAlarm(activity as? MainActivity ?: return@setOnClickListener)
            renderTick()
        }
    }

    private fun inflateScaleCards(view: View, act: MainActivity) {
        for (index in listOf(ScaleConfig.SCALE1, ScaleConfig.SCALE2)) {
            val slot = view.findViewById<LinearLayout>(
                if (index == ScaleConfig.SCALE1) R.id.scaleCardSlot1 else R.id.scaleCardSlot2
            )
            val card = layoutInflater.inflate(R.layout.view_scale_card, slot, false)
            slot.addView(card)
            val cv = CardViews(
                slot = slot,
                root = card,
                tvLabel = card.findViewById(R.id.tvCardLabel),
                tvPill = card.findViewById(R.id.tvCardPill),
                tvTime = card.findViewById(R.id.tvCardTime),
                tvWeight = card.findViewById(R.id.tvCardWeight),
                tvUnit = card.findViewById(R.id.tvCardUnit),
                tvEndpoint = card.findViewById(R.id.tvCardEndpoint),
                tvCaption = card.findViewById(R.id.tvCardCaption),
                btnZero = card.findViewById(R.id.btnCardZero),
                btnPrint = card.findViewById(R.id.btnCardPrint),
                btnSpToggle = card.findViewById(R.id.btnCardSpToggle),
                spPanel = card.findViewById(R.id.spPanel),
                tvDeviceId = card.findViewById(R.id.tvCardDeviceId),
                etSp1 = card.findViewById(R.id.etCardSp1),
                etSp2 = card.findViewById(R.id.etCardSp2),
                btnSendSp1 = card.findViewById(R.id.btnCardSendSp1),
                btnSendSp2 = card.findViewById(R.id.btnCardSendSp2),
                tvSp1Status = card.findViewById(R.id.tvCardSp1Status),
                tvSp2Status = card.findViewById(R.id.tvCardSp2Status)
            )
            val st = CardState(index)
            cardViews[index] = cv
            cardStates[index] = st

            cv.btnZero.setOnClickListener { onZeroClicked(index) }
            cv.btnPrint.setOnClickListener { onPrintClicked(index) }
            cv.btnSpToggle.setOnClickListener { toggleSpPanel(index) }
            setupSetpoints(index, cv, st)

            // 저장해 둔 접점 값 (v2.0.0 저울 1 값은 그대로 이어받는다)
            val cfg = act.channel(index).config
            st.loadingInputs = true
            cv.etSp1.setText(cfg.sp1Value)
            cv.etSp2.setText(cfg.sp2Value)
            st.loadingInputs = false
            applySpPanel(st, cv)
        }
    }

    // ------------------------------------------------------------------
    // 접점 패널 (접힘 기본 · 접점 ▾ 로 펼치기)
    // ------------------------------------------------------------------
    private fun toggleSpPanel(index: Int) {
        val st = cardStates[index] ?: return
        val cv = cardViews[index] ?: return
        st.spExpanded = !st.spExpanded
        applySpPanel(st, cv)
    }

    private fun applySpPanel(st: CardState, cv: CardViews) {
        cv.spPanel.visibility = if (st.spExpanded) View.VISIBLE else View.GONE
        val text = if (st.spExpanded) "접점 ▴" else "접점 ▾"
        if (cv.btnSpToggle.text.toString() != text) cv.btnSpToggle.text = text
    }

    private fun loadSpInputs(act: MainActivity) {
        for (index in listOf(ScaleConfig.SCALE1, ScaleConfig.SCALE2)) {
            val cv = cardViews[index] ?: continue
            val st = cardStates[index] ?: continue
            val cfg = act.channel(index).config
            st.loadingInputs = true
            if (!cv.etSp1.hasFocus() && cv.etSp1.text.toString() != cfg.sp1Value) cv.etSp1.setText(cfg.sp1Value)
            if (!cv.etSp2.hasFocus() && cv.etSp2.text.toString() != cfg.sp2Value) cv.etSp2.setText(cfg.sp2Value)
            st.loadingInputs = false
        }
    }

    private fun setupSetpoints(index: Int, cv: CardViews, st: CardState) {
        cv.etSp1.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (st.loadingInputs) return
                st.sp1Seq++
                hideCaption(cv.tvSp1Status)
            }
        })
        cv.etSp2.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (st.loadingInputs) return
                st.sp2Seq++
                hideCaption(cv.tvSp2Status)
            }
        })
        cv.etSp1.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                onSendSetpointClicked(index, 1)
                true
            } else {
                false
            }
        }
        cv.etSp2.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                onSendSetpointClicked(index, 2)
                true
            } else {
                false
            }
        }
        cv.btnSendSp1.setOnClickListener { onSendSetpointClicked(index, 1) }
        cv.btnSendSp2.setOnClickListener { onSendSetpointClicked(index, 2) }
    }

    /**
     * 전송 버튼: 입력값을 그 저울의 접점 저장 키에 저장하고 저울 명령으로 바꿔 보낸다.
     * 보낸 뒤에는 저울이 같은 명령을 되돌려 보내는지(메아리) 기다려 '저울 적용 확인'을 표시한다.
     */
    private fun onSendSetpointClicked(index: Int, step: Int) {
        val act = activity as? MainActivity ?: return
        val cv = cardViews[index] ?: return
        val st = cardStates[index] ?: return
        if (!isAdded) return
        val ch = act.channel(index)
        val et = if (step == 1) cv.etSp1 else cv.etSp2
        val statusView = if (step == 1) cv.tvSp1Status else cv.tvSp2Status
        val key = ScaleConfig.key(index, if (step == 1) "sp1_value" else "sp2_value")
        val label = if (step == 1) "SP1" else "SP2"
        val text = et.text.toString().trim()
        db.setSetting(key, text)

        val seq = if (step == 1) ++st.sp1Seq else ++st.sp2Seq
        fun isCurrent(): Boolean = if (step == 1) st.sp1Seq == seq else st.sp2Seq == seq

        val dp = ch.activeDecimals()
        val raw = Ci200Protocol.parseSetpointToRawInt(text, dp)
        if (raw == null) {
            val numeric = text.replace(",", "").replace(" ", "").toBigDecimalOrNull()
            val msg = if (numeric == null) "숫자를 입력해 주세요" else "0 ~ 99999 범위로 입력해 주세요"
            setCaption(statusView, msg, R.color.hero_feedback_error)
            return
        }
        val deviceId = ch.currentDeviceId()
        val ascii = Ci200Protocol.setpointCommandAscii(deviceId, step, raw)
        val display = text.ifEmpty { raw.toString() }

        fun awaitAck(simulated: Boolean) {
            if (!isCurrent()) return
            setCaption(statusView, "확인 중…", R.color.hero_feedback_warn)
            ch.awaitCommandAck(ascii, "$label $display", simulated) { outcome ->
                if (!isAdded || !isCurrent()) return@awaitCommandAck
                if (outcome.confirmed) {
                    val time = timeFormat.format(Date(outcome.timestampMs))
                    val sim = if (outcome.simulated) " (시뮬레이터)" else ""
                    setCaption(statusView, "✓ $label $display 적용 확인 · $time$sim", R.color.hero_feedback_ok)
                    view?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                } else {
                    setCaption(statusView, "⚠ 응답 없음 (연결·Menu-2207=6 확인)", R.color.hero_feedback_error)
                }
            }
        }

        if (ch.isSimMode) {
            ch.previewSetpointSimulator(step, raw)
            awaitAck(simulated = true)
            return
        }
        setCaption(statusView, "전송 중…", R.color.hero_feedback_warn)
        ch.sendSetpointCommand(step, raw) { ok ->
            if (!isAdded || !isCurrent()) return@sendSetpointCommand
            if (ok) {
                awaitAck(simulated = false)
            } else {
                setCaption(statusView, "✗ 전송 실패 — 연결된 저울이 없습니다", R.color.hero_feedback_error)
            }
        }
    }

    // ------------------------------------------------------------------
    // 영점 (ZERO) + 저울 적용 확인 — 저울별 독립
    // ------------------------------------------------------------------
    private fun onZeroClicked(index: Int) {
        val act = activity as? MainActivity ?: return
        val cv = cardViews[index] ?: return
        val st = cardStates[index] ?: return
        if (!isAdded) return
        val ch = act.channel(index)
        val seq = ++st.zeroSeq
        // 앞서 누른 인쇄 명령의 '응답 대기' 결과가 이 캡션을 덮어쓰지 못하게 막는다
        st.printSeq++
        fun isCurrent(): Boolean = st.zeroSeq == seq
        val deviceId = ch.currentDeviceId()
        val ascii = Ci200Protocol.zeroCommandAscii(deviceId)

        fun awaitAck(simulated: Boolean) {
            if (!isCurrent()) return
            setCaption(cv.tvCaption, "확인 중…", R.color.hero_feedback_warn)
            ch.awaitCommandAck(ascii, "영점", simulated) { outcome ->
                if (!isAdded || !isCurrent()) return@awaitCommandAck
                if (outcome.confirmed) {
                    val time = timeFormat.format(Date(outcome.timestampMs))
                    val sim = if (outcome.simulated) " (시뮬레이터)" else ""
                    setCaption(cv.tvCaption, "✓ 영점 적용 확인 · $time$sim", R.color.hero_feedback_ok)
                    view?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                } else {
                    setCaption(cv.tvCaption, "⚠ 응답 없음 (연결·Menu-2207=6 확인)", R.color.hero_feedback_error)
                }
            }
        }

        if (ch.isSimMode) {
            ch.zeroSimulator()
            awaitAck(simulated = true)
            return
        }
        setCaption(cv.tvCaption, "전송 중…", R.color.hero_feedback_warn)
        ch.sendZeroCommand { ok ->
            if (!isAdded || !isCurrent()) return@sendZeroCommand
            if (ok) {
                awaitAck(simulated = false)
            } else {
                setCaption(cv.tvCaption, "✗ 전송 실패 — 연결된 저울이 없습니다", R.color.hero_feedback_error)
            }
        }
    }

    // ------------------------------------------------------------------
    // 인쇄 (프린터 키 D{dd}KB) — 저울별 독립 · v2.2.0
    // ------------------------------------------------------------------
    /**
     * 저울 카드의 `인쇄` 버튼 — 그 저울에만 프린터 키 명령(D{dd}KB CR LF)을 보낸다.
     * CI-600A Command Mode 2(Menu-2207 = 6)에서 저울은 받은 명령을 그대로 되돌려 보낸다(메아리 = ACK).
     * 영점 버튼과 똑같은 캡션 줄에 진행·결과를 표시한다:
     *   전송 중… → 확인 중… → ✓ 인쇄 명령 확인 · HH:mm:ss  /  ⚠ 응답 없음 (연결·Menu-2207=6 확인)
     */
    private fun onPrintClicked(index: Int) {
        val act = activity as? MainActivity ?: return
        val cv = cardViews[index] ?: return
        val st = cardStates[index] ?: return
        if (!isAdded) return
        val ch = act.channel(index)
        val seq = ++st.printSeq
        // 앞서 누른 영점 명령의 '응답 대기' 결과가 이 캡션을 덮어쓰지 못하게 막는다
        st.zeroSeq++
        fun isCurrent(): Boolean = st.printSeq == seq
        val deviceId = ch.currentDeviceId()
        val ascii = Ci200Protocol.printCommandAscii(deviceId)

        fun awaitAck(simulated: Boolean) {
            if (!isCurrent()) return
            setCaption(cv.tvCaption, "확인 중…", R.color.hero_feedback_warn)
            ch.awaitCommandAck(ascii, "인쇄 명령", simulated) { outcome ->
                if (!isAdded || !isCurrent()) return@awaitCommandAck
                if (outcome.confirmed) {
                    val time = timeFormat.format(Date(outcome.timestampMs))
                    val sim = if (outcome.simulated) " (시뮬레이터)" else ""
                    setCaption(cv.tvCaption, "✓ 인쇄 명령 확인 · $time$sim", R.color.hero_feedback_ok)
                    view?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                } else {
                    setCaption(cv.tvCaption, "⚠ 응답 없음 (연결·Menu-2207=6 확인)", R.color.hero_feedback_error)
                }
            }
        }

        if (ch.isSimMode) {
            ch.printSimulator()
            awaitAck(simulated = true)
            return
        }
        setCaption(cv.tvCaption, "전송 중…", R.color.hero_feedback_warn)
        ch.sendPrintCommand { ok ->
            if (!isAdded || !isCurrent()) return@sendPrintCommand
            if (ok) {
                awaitAck(simulated = false)
            } else {
                setCaption(cv.tvCaption, "✗ 전송 실패 — 연결된 저울이 없습니다", R.color.hero_feedback_error)
            }
        }
    }

    // ------------------------------------------------------------------
    // 전표 인쇄 (총중량 카드) — v2.2.0
    // ------------------------------------------------------------------
    /**
     * `전표 인쇄` 버튼 — 지금 화면의 저울 1·2 중량과 총중량을 1장짜리 A4 전표 PDF로 만들어
     * Android 기본 인쇄 창을 연다(Wi-Fi/블루투스 프린터 · Mopria/Samsung/HP/Epson · "PDF로 저장").
     * 합산된 총중량이 없으면(둘 다 미연결·과부하·단위 불일치 등) 전표를 만들지 않고 이유를 보여 준다.
     */
    private fun onTicketPrintClicked() {
        val act = activity as? MainActivity ?: return
        if (!isAdded) return
        val ch1 = act.channel1
        val ch2 = act.channel2
        val brand = act.currentBranding()
        val data = TotalTicketData.build(
            ch1.config.label, ch1.reading(),
            ch2.config.label, ch2.reading(),
            System.currentTimeMillis(),
            ticketTitle = brand.ticketTitle,
            footer = brand.footer
        )
        if (!data.totalAvailable) {
            setCaption(tvTotalCaption, "인쇄할 총중량이 없습니다 — ${data.totalNote}", R.color.hero_feedback_error)
            return
        }
        hideCaption(tvTotalCaption)
        val opened = TotalTicketPrinter.print(requireContext(), data)
        if (!opened) {
            setCaption(tvTotalCaption, "인쇄 창을 열 수 없습니다 — 인쇄 서비스를 확인하세요", R.color.hero_feedback_error)
        }
    }

    // ------------------------------------------------------------------
    // 측정 기록 저장 (총중량 카드) — v3.0.0
    // ------------------------------------------------------------------
    /**
     * `저장` 버튼 — 지금 화면의 저울 1·2 중량과 총중량을 `measurements` 표에 바로 저장한다(1탭).
     * 메모 입력칸에 미리 적어 둔 현장 · 거래처 메모가 있으면 함께 저장하고 입력칸을 비운다.
     * 저장 결과는 카드 캡션과 토스트(`✓ 저장됨`)로 한 번에 알린다.
     */
    private fun onSaveRecordClicked() {
        val act = activity as? MainActivity ?: return
        if (!isAdded) return
        val ch1 = act.channel1
        val ch2 = act.channel2
        val now = System.currentTimeMillis()
        val memo = etTotalMemo.text?.toString()?.trim().orEmpty()
        val record = MeasurementRecords.fromReadings(
            ch1.config.label, ch1.reading(),
            ch2.config.label, ch2.reading(),
            now, memo
        )
        if (record.totalValue.isBlank() && record.s1Value.isBlank() && record.s2Value.isBlank()) {
            setCaption(tvTotalCaption, "저장할 측정값이 없습니다 — 저울 연결을 확인하세요", R.color.hero_feedback_error)
            return
        }
        val id = db.insertMeasurement(record)
        if (id <= 0L) {
            setCaption(tvTotalCaption, "저장하지 못했습니다 — 저장 공간을 확인하세요", R.color.hero_feedback_error)
            return
        }
        etTotalMemo.setText("")
        val time = timeFormat.format(Date(now))
        val summary = MeasurementRecords.totalDisplay(record).ifEmpty { record.totalStatus.ifEmpty { "기록" } }
        val memoPart = if (memo.isNotEmpty()) " · 메모: $memo" else ""
        setCaption(tvTotalCaption, "✓ 저장됨 · $time · $summary$memoPart", R.color.hero_feedback_ok)
        Toast.makeText(requireContext(), "✓ 저장됨 — 기록 탭에서 확인하세요", Toast.LENGTH_SHORT).show()
        view?.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    /**
     * 전체 영점 — 켜져 있고 살아 있는 저울 모두에게 각자의 Device ID 로 D{dd}KZ CR LF 를 보낸다.
     * 결과 확인은 각 저울 카드의 캡션에 따로 표시된다(저울마다 독립 ACK).
     */
    private fun onZeroAllClicked() {
        val act = activity as? MainActivity ?: return
        val targets = listOf(ScaleConfig.SCALE1, ScaleConfig.SCALE2).filter { index ->
            val ch = act.channel(index)
            ch.config.enabled && ch.isLive
        }
        if (targets.isEmpty()) {
            setCaption(tvTotalCaption, "연결된 저울이 없습니다", R.color.hero_feedback_error)
            return
        }
        hideCaption(tvTotalCaption)
        for (index in targets) onZeroClicked(index)
    }

    // ------------------------------------------------------------------
    // 실시간 표시
    // ------------------------------------------------------------------
    private fun renderTick() {
        val act = activity as? MainActivity ?: return
        if (!isAdded || !::tvTotalWeight.isInitialized) return

        for (index in listOf(ScaleConfig.SCALE1, ScaleConfig.SCALE2)) {
            renderScaleCard(act, index)
        }
        renderAlarm(act)
        renderBanner(act)
        renderTotal(act)
    }

    // ------------------------------------------------------------------
    // v3.0.0 알림 배너 — SP1/SP2 도달 · 과부하(OL) · 연결 끊김/수신 정지
    // ------------------------------------------------------------------
    /** 설정의 알림 스위치를 읽는다(탭을 열 때마다 · 설정 탭에서 돌아올 때). */
    private fun loadAlarmConfig() {
        alarmCfg = try {
            AlarmUiConfig(
                enabled = db.getBool("alarm_enabled", true),
                vibrate = db.getBool("alarm_vibrate", true),
                sound = db.getBool("alarm_sound", false),
                connLoss = db.getBool("alarm_conn_loss", true)
            )
        } catch (e: Exception) {
            AlarmUiConfig()
        }
    }

    /** 지금 두 저울 상태로 알림을 판정해 배너를 그리고, 새로 켜진 알림이면 진동·비프를 울린다. */
    private fun renderAlarm(act: MainActivity) {
        if (!alarmCfg.enabled) {
            if (alarmEvaluator.activeCount() > 0) alarmEvaluator.reset()
            if (alarmBanner.visibility != View.GONE) alarmBanner.visibility = View.GONE
            return
        }
        val now = System.currentTimeMillis()
        val inputs = ArrayList<AlarmScaleInput>()
        for (index in listOf(ScaleConfig.SCALE1, ScaleConfig.SCALE2)) {
            val ch = act.channel(index)
            val cfg = ch.config
            val live = cfg.enabled && ch.isLive
            if (live) everConnected[index] = true
            val frame = if (live) ch.latestFrame else null
            val valid = frame != null && !frame.isOverload && (frame.isStable || frame.isUnstable)
            val weightKg: BigDecimal? = if (valid) frame?.weightKg else null
            inputs.add(
                AlarmScaleInput(
                    index = index,
                    label = cfg.label,
                    enabled = cfg.enabled,
                    everConnected = everConnected[index] == true,
                    live = live,
                    dataDelayed = live && ch.isDataDelayed(now),
                    overload = live && frame?.isOverload == true,
                    weightKg = weightKg,
                    sp1Kg = MeasurementRecords.parseDecimal(cfg.sp1Value),
                    sp2Kg = MeasurementRecords.parseDecimal(cfg.sp2Value),
                    unit = "kg"
                )
            )
        }
        val ev = alarmEvaluator.update(now, inputs, connectionLossEnabled = alarmCfg.connLoss)
        applyAlarmBanner(ev)
        if (ev.newlyTriggered.isNotEmpty()) {
            val high = ev.newlyTriggered.any { it.severity == AlarmSeverity.HIGH }
            if (alarmCfg.vibrate) vibrateForAlarm(high)
            if (alarmCfg.sound) beepForAlarm(high)
        }
    }

    private fun applyAlarmBanner(ev: AlarmEvaluation) {
        val cond = ev.banner
        if (cond == null) {
            if (alarmBanner.visibility != View.GONE) alarmBanner.visibility = View.GONE
            return
        }
        if (alarmBanner.visibility != View.VISIBLE) alarmBanner.visibility = View.VISIBLE
        val text = "⚠ " + ev.bannerText
        if (tvAlarmText.text.toString() != text) tvAlarmText.text = text
        val high = cond.severity == AlarmSeverity.HIGH
        val bgRes = if (high) R.drawable.bg_alert_banner_high else R.drawable.bg_alert_banner_warn
        if (alarmBanner.tag != bgRes) {
            alarmBanner.setBackgroundResource(bgRes)
            alarmBanner.tag = bgRes
        }
        val textColor = color(if (high) R.color.alert_high_text else R.color.alert_warn_text)
        if (tvAlarmText.currentTextColor != textColor) tvAlarmText.setTextColor(textColor)
        if (btnAlarmDismiss.currentTextColor != textColor) btnAlarmDismiss.setTextColor(textColor)
    }

    private fun vibrateForAlarm(high: Boolean) {
        try {
            val ctx = context ?: return
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator == null || !vibrator.hasVibrator()) return
            val ms = if (high) 350L else 120L
            vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (e: Exception) {
            // 진동을 울리지 못해도 알림 배너는 그대로 보인다
        }
    }

    private fun beepForAlarm(high: Boolean) {
        try {
            var tg = toneGenerator
            if (tg == null) {
                tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
                toneGenerator = tg
            }
            tg.startTone(if (high) ToneGenerator.TONE_PROP_BEEP2 else ToneGenerator.TONE_PROP_BEEP, if (high) 350 else 150)
        } catch (e: Throwable) {
            // 소리 장치를 쓸 수 없어도 알림 배너는 그대로 보인다
            toneGenerator = null
        }
    }

    private fun releaseTone() {
        try {
            toneGenerator?.release()
        } catch (e: Exception) {
            // 이미 정리됨
        }
        toneGenerator = null
    }

    private fun renderScaleCard(act: MainActivity, index: Int) {
        val cv = cardViews[index] ?: return
        val st = cardStates[index] ?: return
        val ch = act.channel(index)
        val cfg = ch.config

        // 사용 안 하는 저울은 카드를 통째로 숨긴다
        val slotVisibility = if (cfg.enabled) View.VISIBLE else View.GONE
        if (cv.slot.visibility != slotVisibility) cv.slot.visibility = slotVisibility
        if (!cfg.enabled) return

        if (cv.tvLabel.text.toString() != cfg.label) cv.tvLabel.text = cfg.label
        val idText = String.format(Locale.US, "ID %02d", ch.currentDeviceId())
        if (cv.tvDeviceId.text.toString() != idText) cv.tvDeviceId.text = idText

        val state = ch.sourceState
        val connected = ch.isLive
        val frame = if (connected) ch.latestFrame else null
        renderEndpoint(cv, ch, cfg, state)

        if (!connected || frame == null) {
            setWeight(cv.tvWeight, "----", R.color.hero_weight_idle)
            cv.tvUnit.text = "kg"
            cv.tvUnit.setTextColor(color(R.color.hero_label))
            if (ch.isRecovering) {
                // v2.2.1: 수신 정지로 자동 재연결하는 동안 조용한 호박색 표시
                setHeroPill(cv.tvPill, "재연결 중…", R.color.hero_pill_unstable_bg, R.color.hero_pill_unstable_text)
            } else if (connected && ch.isDataDelayed()) {
                setHeroPill(cv.tvPill, "수신 지연", R.color.hero_pill_unstable_bg, R.color.hero_pill_unstable_text)
            } else if (state == "listening" || state == "connecting" || state == "reconnecting") {
                setHeroPill(cv.tvPill, "연결 중", R.color.hero_pill_idle_bg, R.color.hero_pill_idle_text)
            } else {
                setHeroPill(cv.tvPill, "대기", R.color.hero_pill_idle_bg, R.color.hero_pill_idle_text)
            }
            if (cv.tvTime.text.toString() != "--:--:--") cv.tvTime.text = "--:--:--"
            return
        }

        val kg = frame.weightKg?.toDouble()
        when {
            frame.isOverload -> {
                setWeight(cv.tvWeight, "--------", R.color.hero_weight_error)
                setHeroPill(cv.tvPill, "과부하", R.color.hero_pill_error_bg, R.color.hero_pill_error_text)
            }
            kg == null -> {
                setWeight(cv.tvWeight, "----", R.color.hero_weight_error)
                setHeroPill(cv.tvPill, "오류", R.color.hero_pill_error_bg, R.color.hero_pill_error_text)
            }
            frame.isStable -> {
                setWeight(cv.tvWeight, WeightFormat.formatWeight(kg, cfg.decimalPlaces, ch.detectedDecimals), R.color.hero_weight)
                setHeroPill(cv.tvPill, "안정", R.color.hero_pill_stable_bg, R.color.hero_pill_stable_text)
            }
            frame.isUnstable -> {
                setWeight(cv.tvWeight, WeightFormat.formatWeight(kg, cfg.decimalPlaces, ch.detectedDecimals), R.color.hero_weight_unstable)
                setHeroPill(cv.tvPill, "불안정", R.color.hero_pill_unstable_bg, R.color.hero_pill_unstable_text)
            }
            else -> {
                setWeight(cv.tvWeight, "----", R.color.hero_weight_idle)
                setHeroPill(
                    cv.tvPill,
                    frame.status.ifEmpty { "대기" },
                    R.color.hero_pill_idle_bg,
                    R.color.hero_pill_idle_text
                )
            }
        }
        // v2.2.1: 복구 중이면 `재연결 중…`, 그렇지 않고 3초 넘게 수신이 없으면 `수신 지연` (호박색)
        if (ch.isRecovering) {
            setHeroPill(cv.tvPill, "재연결 중…", R.color.hero_pill_unstable_bg, R.color.hero_pill_unstable_text)
        } else if (ch.isDataDelayed()) {
            setHeroPill(cv.tvPill, "수신 지연", R.color.hero_pill_unstable_bg, R.color.hero_pill_unstable_text)
        }
        cv.tvUnit.text = "kg"
        cv.tvUnit.setTextColor(color(R.color.hero_label))
        val at = if (st.lastFrameAtMs > 0L) st.lastFrameAtMs else System.currentTimeMillis()
        val timeText = timeFormat.format(Date(at))
        if (cv.tvTime.text.toString() != timeText) cv.tvTime.text = timeText
    }

    private fun renderEndpoint(cv: CardViews, ch: ScaleChannel, cfg: ScaleConfig, state: String) {
        val text = when {
            !cfg.enabled -> "사용 안 함"
            ch.isSimMode || state == "sim" -> "내장 시뮬레이터"
            ch.isTcpServerMode -> {
                val p = ch.activeListenPort
                when (state) {
                    "connected" -> if (ch.sourcePeer.isNotEmpty()) {
                        "수신됨 (${ch.sourcePeer}) · :$p"
                    } else {
                        "수신됨 · :$p"
                    }
                    "listening" -> "NetEye 접속 대기 · 포트 $p"
                    "connecting", "reconnecting" -> "연결 중… · 포트 $p"
                    "error" -> "연결 실패 · 포트 $p"
                    else -> "미연결 · 포트 $p"
                }
            }
            ch.activeHost.isBlank() -> "NetEye IP 미입력 — 설정에서 입력"
            else -> {
                val target = "${ch.activeHost}:${ch.activePort}"
                when (state) {
                    "connected" -> target
                    "connecting", "reconnecting" -> "$target · 연결 중…"
                    "error" -> "$target · 연결 실패"
                    "disconnected" -> "$target · 연결 안 됨"
                    else -> target
                }
            }
        }
        if (cv.tvEndpoint.text.toString() != text) cv.tvEndpoint.text = text
    }

    private fun renderBanner(act: MainActivity) {
        val enabled = act.channels.filter { it.config.enabled }
        val show = enabled.isNotEmpty() && enabled.none { it.isLive }
        if (!show) {
            if (connectBanner.visibility != View.GONE) connectBanner.visibility = View.GONE
            return
        }
        if (connectBanner.visibility != View.VISIBLE) connectBanner.visibility = View.VISIBLE
        val waiting = enabled.any { it.sourceState == "listening" || it.sourceState == "connecting" || it.sourceState == "reconnecting" }
        val errorStyle = !waiting && enabled.any { it.sourceState == "error" || it.sourceState == "disconnected" }
        val text = when {
            enabled.any { it.sourceState == "listening" } -> "저울(NetEye) 접속을 기다리는 중입니다"
            enabled.any { it.sourceState == "connecting" || it.sourceState == "reconnecting" } -> "저울에 연결 중입니다…"
            enabled.any { it.sourceState == "error" } -> "저울 연결에 실패했습니다"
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

    private fun renderTotal(act: MainActivity) {
        val ch1 = act.channel1
        val ch2 = act.channel2
        val result = DualWeightSum.compute(ch1.config.label, ch1.reading(), ch2.config.label, ch2.reading())

        val pillBg: Int
        val pillTextColor: Int
        when (result.severity) {
            SumSeverity.OK -> {
                pillBg = R.color.hero_pill_stable_bg
                pillTextColor = R.color.hero_pill_stable_text
            }
            SumSeverity.WARN -> {
                pillBg = R.color.hero_pill_unstable_bg
                pillTextColor = R.color.hero_pill_unstable_text
            }
            SumSeverity.ERROR -> {
                pillBg = R.color.hero_pill_error_bg
                pillTextColor = R.color.hero_pill_error_text
            }
            SumSeverity.IDLE -> {
                pillBg = R.color.hero_pill_idle_bg
                pillTextColor = R.color.hero_pill_idle_text
            }
        }
        setHeroPill(tvTotalPill, result.pillText, pillBg, pillTextColor)

        val weightColor = when {
            result.total == null && result.severity == SumSeverity.ERROR -> R.color.total_weight_error
            result.total == null -> R.color.total_weight_idle
            result.severity == SumSeverity.OK -> R.color.total_weight
            result.severity == SumSeverity.WARN -> R.color.total_weight_warn
            else -> R.color.total_weight_error
        }
        setWeight(tvTotalWeight, result.totalText, weightColor)
        if (tvTotalUnit.text.toString() != result.unit) tvTotalUnit.text = result.unit
        if (tvTotalBreakdown.text.toString() != result.breakdown) tvTotalBreakdown.text = result.breakdown
    }

    // ------------------------------------------------------------------
    // 작은 그리기 도우미
    // ------------------------------------------------------------------
    private fun setWeight(tv: TextView, text: String, colorRes: Int) {
        if (tv.text.toString() != text) tv.text = text
        tv.setTextColor(color(colorRes))
    }

    private fun setHeroPill(tv: TextView, text: String, bgRes: Int, textRes: Int) {
        if (tv.text.toString() != text) tv.text = text
        if (tv.tag != bgRes) {
            val bg = GradientDrawable()
            bg.shape = GradientDrawable.RECTANGLE
            bg.cornerRadius = 12f * resources.displayMetrics.density
            bg.setColor(color(bgRes))
            tv.background = bg
            tv.setPadding(dp(9), dp(2), dp(9), dp(2))
            tv.tag = bgRes
        }
        tv.setTextColor(color(textRes))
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
