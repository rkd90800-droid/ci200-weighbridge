package kr.jbscale.ci200weighbridge

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class WeighFragment : Fragment() {

    private enum class Mode { FIRST, SECOND }

    private lateinit var db: WeighbridgeDb

    private lateinit var tvModeChip: TextView
    private lateinit var tvSourceBadge: TextView
    private lateinit var tvClock: TextView
    private lateinit var tvWeight: TextView
    private lateinit var tvUnit: TextView
    private lateinit var tvStatusChip: TextView
    private lateinit var tvStateInfo: TextView

    private lateinit var etWeight1: EditText
    private lateinit var etWeight2: EditText
    private lateinit var etNet: EditText

    // v1.0.5: CI-600 접점 설정 (S1 / S2)
    private lateinit var etSp1: EditText
    private lateinit var etSp2: EditText
    private lateinit var tvSpPreview: TextView
    private lateinit var btnSendSp1: MaterialButton
    private lateinit var btnSendSp2: MaterialButton

    // v1.0.7: 실시간 중량 그래프
    private lateinit var graphView: WeightGraphView
    private lateinit var tvGraphStats: TextView
    private lateinit var btnRange30: MaterialButton
    private lateinit var btnRange60: MaterialButton
    private lateinit var btnRange300: MaterialButton
    private lateinit var btnGraphPause: MaterialButton
    private lateinit var btnGraphReset: MaterialButton

    private lateinit var btnZero: MaterialButton

    private var mode = Mode.FIRST
    private var currentRecord: Weighing? = null
    private var pendingFrame: Ci200Frame? = null
    private var updating = false
    private var allowUnstableCached = true
    private var weightFormat = WeightFormatConfig()

    private var rangeMs = WeightGraphView.DEFAULT_WINDOW_MS
    private var graphPaused = false

    private val clockFormat = SimpleDateFormat("MM-dd HH:mm:ss", Locale.KOREA)
    private val uiHandler = Handler(Looper.getMainLooper())

    private val frameListener: (Ci200Frame) -> Unit = { frame ->
        pendingFrame = frame
        recordGraphSample(frame)
    }
    private val stateListener: (String) -> Unit = { _ -> renderTick() }

    private val ticker = object : Runnable {
        override fun run() {
            renderTick()
            uiHandler.postDelayed(this, 200L)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_weigh, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val act = requireActivity() as MainActivity
        db = act.db
        bindViews(view)
        setupButtons()
        setupWatchers()
        setupSetpoints()
        setupGraph()

        act.addFrameListener(frameListener)
        act.addStateListener(stateListener)
        pendingFrame = act.latestFrame

        applySettingsVisibility()
        updateModeUi()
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
        applySettingsVisibility()
        updateModeUi()
        updateSetpointPreview()
        applyGraphSetpoints()
        renderTick()
    }

    private fun bindViews(view: View) {
        tvModeChip = view.findViewById(R.id.tvModeChip)
        tvSourceBadge = view.findViewById(R.id.tvSourceBadge)
        tvClock = view.findViewById(R.id.tvClock)
        tvWeight = view.findViewById(R.id.tvWeight)
        tvUnit = view.findViewById(R.id.tvUnit)
        tvStatusChip = view.findViewById(R.id.tvStatusChip)
        tvStateInfo = view.findViewById(R.id.tvStateInfo)

        etWeight1 = view.findViewById(R.id.etWeight1)
        etWeight2 = view.findViewById(R.id.etWeight2)
        etNet = view.findViewById(R.id.etNet)

        etSp1 = view.findViewById(R.id.etSp1)
        etSp2 = view.findViewById(R.id.etSp2)
        tvSpPreview = view.findViewById(R.id.tvSpPreview)
        btnSendSp1 = view.findViewById(R.id.btnSendSp1)
        btnSendSp2 = view.findViewById(R.id.btnSendSp2)

        graphView = view.findViewById(R.id.weightGraph)
        tvGraphStats = view.findViewById(R.id.tvGraphStats)
        btnRange30 = view.findViewById(R.id.btnRange30)
        btnRange60 = view.findViewById(R.id.btnRange60)
        btnRange300 = view.findViewById(R.id.btnRange300)
        btnGraphPause = view.findViewById(R.id.btnGraphPause)
        btnGraphReset = view.findViewById(R.id.btnGraphReset)

        btnZero = view.findViewById(R.id.btnZero)
    }

    private fun setupButtons() {
        btnZero.setOnClickListener { onZeroClicked() }
    }

    /** LED 판의 영점 버튼: SIM 이면 시뮬레이터를 0으로, Wi-Fi 면 CI-200 에 원격 영점 명령(D{dd}KZ)을 보낸다. */
    private fun onZeroClicked() {
        val act = activity as? MainActivity ?: return
        if (act.isSimMode) {
            act.zeroSimulator()
            toast("시뮬레이터 영점 처리됨")
            return
        }
        val deviceId = Ci200Protocol.normalizeDeviceId(db.getSetting("device_id")).toIntOrNull() ?: 0
        act.sendZeroCommand(deviceId) { ok ->
            if (!isAdded) return@sendZeroCommand
            if (ok) {
                toast("영점 명령 전송 (${Ci200Protocol.zeroCommandAscii(deviceId)})")
            } else {
                toast("연결된 저울이 없습니다")
            }
        }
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
    // CI-600 접점 설정 (S1 / S2) — Command Mode 2 (Menu-2207 = 6), v1.0.5
    // D{dd}S{step}{5자리}\r\n — 소수점 없이 정수로 보낸다 (매뉴얼: "Please input without the decimal point.")
    // ------------------------------------------------------------------
    private fun setupSetpoints() {
        etSp1.setText(db.getSetting(WeighbridgeDb.SETTING_SP1_VALUE) ?: "")
        etSp2.setText(db.getSetting(WeighbridgeDb.SETTING_SP2_VALUE) ?: "")
        val spWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateSetpointPreview()
                applyGraphSetpoints()
            }
        }
        etSp1.addTextChangedListener(spWatcher)
        etSp2.addTextChangedListener(spWatcher)
        btnSendSp1.setOnClickListener { onSendSetpointClicked(1) }
        btnSendSp2.setOnClickListener { onSendSetpointClicked(2) }
        updateSetpointPreview()
        applyGraphSetpoints()
    }

    /** 입력된 두 값을 지금 설정(Device ID·소수 자리수)대로 바꿨을 때 나갈 명령을 작은 미리보기 줄에 보여 준다. */
    private fun updateSetpointPreview() {
        if (!isAdded || !::db.isInitialized || !::tvSpPreview.isInitialized) return
        val id = Ci200Protocol.normalizeDeviceId(db.getSetting("device_id")).toIntOrNull() ?: 0
        val idText = Ci200Protocol.normalizeDeviceId(id.toString())
        val dp = activeDecimals()
        val r1 = Ci200Protocol.parseSetpointToRawInt(etSp1.text.toString(), dp)
        val r2 = Ci200Protocol.parseSetpointToRawInt(etSp2.text.toString(), dp)
        val s1 = if (r1 != null) Ci200Protocol.setpointCommandAscii(id, 1, r1) else "—"
        val s2 = if (r2 != null) Ci200Protocol.setpointCommandAscii(id, 2, r2) else "—"
        val text = "ID $idText · 소수 ${dp}자리 → $s1 / $s2 (Menu-2207=6)"
        if (tvSpPreview.text.toString() != text) tvSpPreview.text = text
    }

    /** 그래프의 SP1/SP2 기준선에 지금 입력칸 값을 바로 반영한다 (숫자가 아니면 선을 그리지 않는다). */
    private fun applyGraphSetpoints() {
        if (!::graphView.isInitialized || !::etSp1.isInitialized || !::etSp2.isInitialized) return
        val s1 = WeightGraphMath.parseSetpoint(etSp1.text?.toString())
        val s2 = WeightGraphMath.parseSetpoint(etSp2.text?.toString())
        graphView.setSetpoints(s1, s2)
    }

    /**
     * 전송 버튼: 입력값을 sp1_value / sp2_value 에 저장하고 저울 명령으로 바꿔 보낸다.
     * Wi-Fi 모드는 영점과 같은 충돌 방지 창(pollLock + 500ms)을 쓰고, SIM 모드는 미리보기만 안내한다.
     */
    private fun onSendSetpointClicked(step: Int) {
        val act = activity as? MainActivity ?: return
        val et = if (step == 1) etSp1 else etSp2
        val key = if (step == 1) WeighbridgeDb.SETTING_SP1_VALUE else WeighbridgeDb.SETTING_SP2_VALUE
        val text = et.text.toString().trim()
        db.setSetting(key, text)
        applyGraphSetpoints()
        val dp = activeDecimals()
        val raw = Ci200Protocol.parseSetpointToRawInt(text, dp)
        if (raw == null) {
            val numeric = text.replace(",", "").replace(" ", "").toBigDecimalOrNull()
            toast(if (numeric == null) "숫자를 입력해 주세요" else "0 ~ 99999 범위로 입력해 주세요")
            return
        }
        val deviceId = currentDeviceId()
        val ascii = Ci200Protocol.setpointCommandAscii(deviceId, step, raw)
        val label = if (step == 1) "1차" else "2차"
        if (act.isSimMode) {
            act.previewSetpointSimulator(deviceId, step, raw)
            toast("시뮬레이터: ${label} 접점 전송 미리보기 ($ascii)")
            return
        }
        act.sendSetpointCommand(deviceId, step, raw) { ok ->
            if (!isAdded) return@sendSetpointCommand
            if (ok) {
                toast("${label} 접점 전송 ($ascii)")
            } else {
                toast("연결된 저울이 없습니다")
            }
        }
    }

    // ------------------------------------------------------------------
    // 실시간 중량 그래프 (v1.0.7)
    // ------------------------------------------------------------------
    private fun setupGraph() {
        graphView.setWindowMs(rangeMs)
        graphView.setFormat(weightFormat)
        btnRange30.setOnClickListener { selectRange(30_000L) }
        btnRange60.setOnClickListener { selectRange(60_000L) }
        btnRange300.setOnClickListener { selectRange(300_000L) }
        btnGraphPause.setOnClickListener { toggleGraphPause() }
        btnGraphReset.setOnClickListener { resetGraph() }
        styleRangeButtons()
        stylePauseButton()
    }

    private fun selectRange(ms: Long) {
        rangeMs = ms
        graphView.setWindowMs(ms)
        styleRangeButtons()
        refreshGraphUi()
    }

    private fun toggleGraphPause() {
        graphPaused = !graphPaused
        graphView.setPaused(graphPaused)
        stylePauseButton()
        refreshGraphUi()
    }

    private fun resetGraph() {
        graphView.clearSamples()
        refreshGraphUi()
    }

    private fun styleRangeButtons() {
        val ctx = context ?: return
        val activeBg = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.royal_blue))
        val transparent = ColorStateList.valueOf(Color.TRANSPARENT)
        val blue = ContextCompat.getColor(ctx, R.color.royal_blue)
        val white = ContextCompat.getColor(ctx, R.color.white)
        styleToggleButton(btnRange30, rangeMs == 30_000L, activeBg, transparent, blue, white)
        styleToggleButton(btnRange60, rangeMs == 60_000L, activeBg, transparent, blue, white)
        styleToggleButton(btnRange300, rangeMs == 300_000L, activeBg, transparent, blue, white)
    }

    private fun stylePauseButton() {
        val ctx = context ?: return
        if (graphPaused) {
            btnGraphPause.text = "재개"
            btnGraphPause.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.orange_sim))
            btnGraphPause.setTextColor(Color.WHITE)
        } else {
            btnGraphPause.text = "일시정지"
            btnGraphPause.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            btnGraphPause.setTextColor(ContextCompat.getColor(ctx, R.color.royal_blue))
        }
    }

    private fun styleToggleButton(
        button: MaterialButton,
        active: Boolean,
        activeTint: ColorStateList,
        inactiveTint: ColorStateList,
        inactiveText: Int,
        activeText: Int
    ) {
        button.backgroundTintList = if (active) activeTint else inactiveTint
        button.setTextColor(if (active) activeText else inactiveText)
    }

    /** 들어온 유효 중량 표본(음수 포함)을 그래프에 기록한다. 과부하(OL)·숫자 없음 프레임은 버린다. */
    private fun recordGraphSample(frame: Ci200Frame) {
        if (!isAdded || !::graphView.isInitialized) return
        val act = activity as? MainActivity ?: return
        val connected = act.sourceState == "connected" || act.sourceState == "sim"
        if (!connected) return
        if (frame.isOverload) return
        if (!frame.isStable && !frame.isUnstable) return
        val kg = frame.weightKg?.toDouble() ?: return
        if (!kg.isFinite()) return
        graphView.addSample(System.currentTimeMillis(), kg)
    }

    /** 그래프 통계 줄(최소·최대·현재·표본·경과)을 새로 그린다. */
    private fun refreshGraphUi() {
        if (!isAdded || !::graphView.isInitialized) return
        graphView.setFormat(weightFormat)
        graphView.tick()
        val st = graphView.statsNow()
        val minText = st.min?.let { weightFormat.format(it) } ?: "—"
        val maxText = st.max?.let { weightFormat.format(it) } ?: "—"
        val curText = st.current?.let { weightFormat.format(it) } ?: "—"
        val sb = StringBuilder()
        sb.append("최소 ").append(minText)
            .append(" · 최대 ").append(maxText)
            .append(" · 현재 ").append(curText)
            .append(" · 표본 ").append(st.count)
        if (st.count > 0) sb.append(" · ").append(elapsedText(st.elapsedMs))
        val text = sb.toString()
        if (tvGraphStats.text.toString() != text) tvGraphStats.text = text
    }

    private fun elapsedText(ms: Long): String {
        val totalSec = Math.round(ms / 1000.0).toInt().coerceAtLeast(0)
        return when {
            totalSec < 60 -> "${totalSec}초"
            totalSec % 60 == 0 -> "${totalSec / 60}분"
            else -> "${totalSec / 60}분 ${totalSec % 60}초"
        }
    }

    private fun setupWatchers() {
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!updating) recomputeDisplayNet()
            }
        }
        etWeight1.addTextChangedListener(watcher)
        etWeight2.addTextChangedListener(watcher)
    }

    private fun applySettingsVisibility() {
        if (!isAdded || !::db.isInitialized) return
        val settings = db.getSettings()
        allowUnstableCached = db.getBool("allow_unstable", true)
        weightFormat = WeightFormatConfig.from(settings)
    }

    private fun updateModeUi() {
        tvModeChip.text = when (mode) {
            Mode.FIRST -> "1차 대기"
            Mode.SECOND -> "2차 대기"
        }
        styleChip(tvModeChip, R.color.royal_blue_light, R.color.royal_blue)
    }

    private fun styleChip(view: TextView, bgColorRes: Int, textColorRes: Int) {
        val ctx = context ?: return
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.RECTANGLE
        bg.cornerRadius = 10f * resources.displayMetrics.density
        bg.setColor(ContextCompat.getColor(ctx, bgColorRes))
        view.background = bg
        view.setTextColor(ContextCompat.getColor(ctx, textColorRes))
    }

    private fun recomputeDisplayNet() {
        if (!isAdded) return
        val w1 = parseNum(etWeight1.text)
        val w2 = parseNum(etWeight2.text)
        val net: Double? = if (w1 == null) null else WeighMath.calcNet(w1, w2 ?: 0.0, 0.0, 0.0).netWeight
        updating = true
        etNet.setText(if (net == null) "" else fmtWeight(net))
        updating = false
    }

    private fun renderTick() {
        renderLiveTick()
        refreshGraphUi()
    }

    private fun renderLiveTick() {
        val act = activity as? MainActivity ?: return
        if (!isAdded || !::tvWeight.isInitialized) return
        val frame = pendingFrame ?: act.latestFrame
        val state = act.sourceState

        tvClock.text = clockFormat.format(Date())
        tvSourceBadge.text = if (act.isSimMode) "SIM" else "Wi-Fi"

        val connected = state == "sim" || state == "connected"
        // AUTO 설정이면 지금 들어오는 저울 프레임의 소수 자리수를 바로 따라간다.
        if (connected && frame != null && frame.decimalPlaces != weightFormat.detectedDecimals) {
            weightFormat = weightFormat.copy(detectedDecimals = frame.decimalPlaces)
        }
        updateSetpointPreview()
        if (frame == null || !connected) {
            tvWeight.text = if (frame != null && frame.isOverload) "--------" else "----"
            tvUnit.text = "kg"
            if (state == "disconnected" || state == "error") {
                styleChip(tvStatusChip, R.color.chip_red_bg, R.color.chip_red_text)
                tvStatusChip.text = "연결 끊김"
            } else if (state == "listening") {
                styleChip(tvStatusChip, R.color.chip_gray_bg, R.color.chip_gray_text)
                tvStatusChip.text = "대기 중"
            } else {
                styleChip(tvStatusChip, R.color.chip_gray_bg, R.color.chip_gray_text)
                tvStatusChip.text = "연결 중"
            }
            tvStateInfo.text = when (state) {
                "connecting" -> "연결 중..."
                "reconnecting" -> "재연결 중..."
                "listening" -> "NetEye 접속 대기 중 · 포트 ${act.activeListenPort}"
                "disconnected" -> "저울 연결이 끊겨 있습니다"
                "error" -> "연결 오류"
                else -> ""
            }
            updating = true
            if (mode == Mode.SECOND) {
                val rec = currentRecord
                etWeight1.setText(if (rec != null) fmtWeight(rec.firstWeight) else "")
                etWeight2.setText("")
            } else {
                etWeight1.setText("")
                etWeight2.setText("")
            }
            updating = false
            recomputeDisplayNet()
            return
        }

        val kg = frame.weightKg?.toDouble()
        if (frame.isOverload) {
            tvWeight.text = "--------"
            styleChip(tvStatusChip, R.color.chip_red_bg, R.color.chip_red_text)
            tvStatusChip.text = "과부하"
            tvStateInfo.text = "OL — 계량할 수 없습니다"
        } else if (kg == null) {
            // ST/US 인데 무게 숫자를 읽지 못한 프레임 — 예전 숫자를 남겨 표시가 멈춘 것처럼 두지 않고
            // "----" 로 비우고, 무게 원문 8바이트를 상태 줄에 보여 준다.
            tvWeight.text = "----"
            styleChip(tvStatusChip, R.color.chip_red_bg, R.color.chip_red_text)
            tvStatusChip.text = "무게 오류"
            val rawWeight = printableWeightText(frame.weightText)
            val stateInfo = frame.status + " · 무게 원문 [" + rawWeight + "]"
            tvStateInfo.text = stateInfo
        } else if (frame.isStable) {
            tvWeight.text = fmtWeight(kg)
            styleChip(tvStatusChip, R.color.chip_green_bg, R.color.chip_green_text)
            tvStatusChip.text = "안정"
            tvStateInfo.text = "ST · " + frame.unit
        } else if (frame.isUnstable) {
            tvWeight.text = fmtWeight(kg)
            styleChip(tvStatusChip, R.color.chip_orange_bg, R.color.chip_orange_text)
            tvStatusChip.text = "불안정"
            tvStateInfo.text = if (allowUnstableCached) "US · 허용 설정 ON" else "US · 안정 후 계량"
        } else {
            tvWeight.text = "----"
            styleChip(tvStatusChip, R.color.chip_gray_bg, R.color.chip_gray_text)
            tvStatusChip.text = frame.status
            tvStateInfo.text = ""
        }
        tvUnit.text = frame.unit.ifEmpty { "kg" }

        updating = true
        when (mode) {
            Mode.FIRST -> {
                etWeight1.setText(if (kg != null) fmtWeight(kg) else "")
                etWeight2.setText("")
            }
            Mode.SECOND -> {
                val rec = currentRecord
                etWeight1.setText(if (rec != null) fmtWeight(rec.firstWeight) else "")
                etWeight2.setText(if (kg != null) fmtWeight(kg) else "")
            }
        }
        updating = false
        recomputeDisplayNet()
    }

    /** 무게 원문 8바이트를 상태 줄에 보여 줄 수 있게 앞뒤 공백을 지우고 제어문자는 '?' 로 바꾼다. */
    private fun printableWeightText(weightText: String): String {
        val t = weightText.trim()
        if (t.isEmpty()) return "(빈칸)"
        return t.map { if (it.code < 0x20 || it.code == 0x7F) '?' else it }.joinToString("")
    }

    /** 체류 탭에서 1차 대기 차량을 골라 2차 계량 대기로 불러온다 (1차 중량 고정, 2차·실중량 실시간 표시). */
    fun loadSecondWeighing(rec: Weighing) {
        if (!isAdded || !::etWeight1.isInitialized) return
        currentRecord = rec
        mode = Mode.SECOND
        updateModeUi()
        renderTick()
    }

    private fun toast(message: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }

    /** 천 단위 쉼표("12,450")가 있어도 숫자로 읽는다. */
    private fun parseNum(text: CharSequence?): Double? {
        val t = (text ?: "").toString().trim().replace(",", "").replace(" ", "")
        if (t.isEmpty()) return null
        return t.toDoubleOrNull()
    }

    private fun fmtWeight(v: Double): String {
        return weightFormat.format(v)
    }
}
