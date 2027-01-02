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
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class WeighFragment : Fragment() {

    private enum class Mode { FIRST, SECOND, SINGLE }

    private lateinit var db: WeighbridgeDb

    private lateinit var tvModeChip: TextView
    private lateinit var tvManualBadge: TextView
    private lateinit var tvSourceBadge: TextView
    private lateinit var tvClock: TextView
    private lateinit var tvWeight: TextView
    private lateinit var tvUnit: TextView
    private lateinit var tvStatusChip: TextView
    private lateinit var tvStateInfo: TextView

    private lateinit var etWeight1: EditText
    private lateinit var etWeight2: EditText
    private lateinit var etNet: EditText

    private lateinit var etVehicle: AutoCompleteTextView
    private lateinit var etCompany: EditText
    private lateinit var etItem: EditText
    private lateinit var etCustomer: EditText
    private lateinit var etDriver: EditText
    private lateinit var etManager: EditText
    private lateinit var etLossKg: EditText
    private lateinit var etPassengers: EditText
    private lateinit var spDirection: Spinner
    private lateinit var etNote: EditText
    private lateinit var etUnitPrice: EditText
    private lateinit var etAmount: EditText
    private lateinit var rowPrice: View

    // v1.0.5: CI-600 접점 설정 (S1 / S2)
    private lateinit var etSp1: EditText
    private lateinit var etSp2: EditText
    private lateinit var tvSpPreview: TextView
    private lateinit var btnSendSp1: MaterialButton
    private lateinit var btnSendSp2: MaterialButton

    private lateinit var btnFirst: MaterialButton
    private lateinit var btnSecond: MaterialButton
    private lateinit var btnSingle: MaterialButton
    private lateinit var btnManual: MaterialButton
    private lateinit var btnSave: MaterialButton
    private lateinit var btnReset: MaterialButton
    private lateinit var btnZero: MaterialButton

    private var mode = Mode.FIRST
    private var manual = false
    private var currentRecord: Weighing? = null
    private var pendingFrame: Ci200Frame? = null
    private var updating = false
    private var showPriceCached = false
    private var allowUnstableCached = true
    private var weightFormat = WeightFormatConfig()

    private val clockFormat = SimpleDateFormat("MM-dd HH:mm:ss", Locale.KOREA)
    private val uiHandler = Handler(Looper.getMainLooper())

    private val frameListener: (Ci200Frame) -> Unit = { frame -> pendingFrame = frame }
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
        setupDirectionSpinner()
        setupVehicleDropdown()
        setupButtons()
        setupWatchers()

        act.addFrameListener(frameListener)
        act.addStateListener(stateListener)
        pendingFrame = act.latestFrame

        applySettingsVisibility()
        setupSetpoints()
        updateManualUi()
        updateModeUi()
        refreshVehicleAdapter()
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
        refreshVehicleAdapter()
        updateManualUi()
        updateModeUi()
        updateSetpointPreview()
        renderTick()
    }

    private fun bindViews(view: View) {
        tvModeChip = view.findViewById(R.id.tvModeChip)
        tvManualBadge = view.findViewById(R.id.tvManualBadge)
        tvSourceBadge = view.findViewById(R.id.tvSourceBadge)
        tvClock = view.findViewById(R.id.tvClock)
        tvWeight = view.findViewById(R.id.tvWeight)
        tvUnit = view.findViewById(R.id.tvUnit)
        tvStatusChip = view.findViewById(R.id.tvStatusChip)
        tvStateInfo = view.findViewById(R.id.tvStateInfo)

        etWeight1 = view.findViewById(R.id.etWeight1)
        etWeight2 = view.findViewById(R.id.etWeight2)
        etNet = view.findViewById(R.id.etNet)

        etVehicle = view.findViewById(R.id.etVehicle)
        etCompany = view.findViewById(R.id.etCompany)
        etItem = view.findViewById(R.id.etItem)
        etCustomer = view.findViewById(R.id.etCustomer)
        etDriver = view.findViewById(R.id.etDriver)
        etManager = view.findViewById(R.id.etManager)
        etLossKg = view.findViewById(R.id.etLossKg)
        etPassengers = view.findViewById(R.id.etPassengers)
        spDirection = view.findViewById(R.id.spDirection)
        etNote = view.findViewById(R.id.etNote)
        etUnitPrice = view.findViewById(R.id.etUnitPrice)
        etAmount = view.findViewById(R.id.etAmount)
        rowPrice = view.findViewById(R.id.rowPrice)

        etSp1 = view.findViewById(R.id.etSp1)
        etSp2 = view.findViewById(R.id.etSp2)
        tvSpPreview = view.findViewById(R.id.tvSpPreview)
        btnSendSp1 = view.findViewById(R.id.btnSendSp1)
        btnSendSp2 = view.findViewById(R.id.btnSendSp2)

        btnFirst = view.findViewById(R.id.btnFirst)
        btnSecond = view.findViewById(R.id.btnSecond)
        btnSingle = view.findViewById(R.id.btnSingle)
        btnManual = view.findViewById(R.id.btnManual)
        btnSave = view.findViewById(R.id.btnSave)
        btnReset = view.findViewById(R.id.btnReset)
        btnZero = view.findViewById(R.id.btnZero)
    }

    private fun setupDirectionSpinner() {
        val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, listOf("입고", "출고"))
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spDirection.adapter = adapter
    }

    private fun setDirection(value: String) {
        val idx = if (value.trim() == "출고") 1 else 0
        if (spDirection.selectedItemPosition != idx) spDirection.setSelection(idx)
    }

    private fun selectedDirection(): String {
        val v = spDirection.selectedItem?.toString() ?: "입고"
        return if (v == "출고") "출고" else "입고"
    }

    private fun setupVehicleDropdown() {
        etVehicle.setThreshold(0)
        etVehicle.setOnClickListener { showVehicleDropdown() }
        etVehicle.setOnItemClickListener { _, _, position, _ ->
            val adapter = etVehicle.adapter ?: return@setOnItemClickListener
            val item = adapter.getItem(position) as? String ?: return@setOnItemClickListener
            etVehicle.setText(item)
            etVehicle.setSelection(item.length)
            applyVehicleInfo(item)
        }
    }

    private fun refreshVehicleAdapter() {
        if (!isAdded || !::db.isInitialized || !::etVehicle.isInitialized) return
        val names = db.savedVehicleNumbers()
        val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_dropdown_item_1line, names)
        etVehicle.setAdapter(adapter)
    }

    private fun showVehicleDropdown() {
        if (!db.getBool("vehicle_popup_enabled", true)) return
        refreshVehicleAdapter()
        etVehicle.post { etVehicle.showDropDown() }
    }

    private fun applyVehicleInfo(plate: String) {
        val info = db.getVehicleOrLatest(plate) ?: return
        if (info.companyAffil.isNotEmpty()) etCompany.setText(info.companyAffil)
        if (info.itemName.isNotEmpty()) etItem.setText(info.itemName)
        if (info.customer.isNotEmpty()) etCustomer.setText(info.customer)
        if (info.driver.isNotEmpty()) etDriver.setText(info.driver)
        if (info.manager.isNotEmpty()) etManager.setText(info.manager)
        if (info.passengers > 0) etPassengers.setText(info.passengers.toString())
        if (info.direction.isNotEmpty()) setDirection(info.direction)
        if (manual && info.tareWeight > 0.0) {
            etWeight1.setText(fmtWeight(info.tareWeight))
            recomputeDisplayNet()
        }
    }

    private fun setupButtons() {
        btnFirst.setOnClickListener { onModeButton(Mode.FIRST) }
        btnSecond.setOnClickListener { onModeButton(Mode.SECOND) }
        btnSingle.setOnClickListener { onModeButton(Mode.SINGLE) }
        btnManual.setOnClickListener { toggleManual() }
        btnSave.setOnClickListener { onSaveClicked() }
        btnReset.setOnClickListener { resetForm(clearAll = true) }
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
            }
        }
        etSp1.addTextChangedListener(spWatcher)
        etSp2.addTextChangedListener(spWatcher)
        btnSendSp1.setOnClickListener { onSendSetpointClicked(1) }
        btnSendSp2.setOnClickListener { onSendSetpointClicked(2) }
        updateSetpointPreview()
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
        etLossKg.addTextChangedListener(watcher)
        etUnitPrice.addTextChangedListener(watcher)
    }

    private fun onModeButton(target: Mode) {
        when (target) {
            Mode.FIRST -> {
                resetForm(clearAll = true)
            }
            Mode.SECOND -> {
                if (currentRecord != null) {
                    mode = Mode.SECOND
                    updateModeUi()
                    renderTick()
                } else {
                    val plate = etVehicle.text.toString().trim()
                    val rec = if (plate.isNotEmpty()) db.findWaitingByVehicle(plate) else null
                    if (rec != null) {
                        loadSecondWeighing(rec)
                    } else {
                        toast("「체류」 탭에서 2차 계량할 차량을 선택하세요.")
                    }
                }
            }
            Mode.SINGLE -> {
                currentRecord = null
                mode = Mode.SINGLE
                updateModeUi()
                renderTick()
            }
        }
    }

    private fun toggleManual() {
        manual = !manual
        updateManualUi()
        renderTick()
    }

    private fun resetForm(clearAll: Boolean) {
        updating = true
        if (clearAll) {
            etVehicle.setText("")
            etCompany.setText("")
            etItem.setText("")
            etCustomer.setText("")
            etDriver.setText("")
            etManager.setText("")
            etLossKg.setText("")
            etPassengers.setText("")
            etNote.setText("")
            etUnitPrice.setText("")
            etAmount.setText("")
            setDirection("입고")
        }
        etWeight1.setText("")
        etWeight2.setText("")
        etNet.setText("")
        updating = false
        currentRecord = null
        manual = false
        mode = Mode.FIRST
        updateManualUi()
        updateModeUi()
        renderTick()
    }

    private fun applySettingsVisibility() {
        if (!isAdded || !::db.isInitialized) return
        val settings = db.getSettings()
        showPriceCached = db.getBool("show_price", false)
        allowUnstableCached = db.getBool("allow_unstable", true)
        weightFormat = WeightFormatConfig.from(settings)
        rowPrice.visibility = if (showPriceCached) View.VISIBLE else View.GONE
    }

    private fun updateManualUi() {
        val ctx = context ?: return
        tvManualBadge.visibility = if (manual) View.VISIBLE else View.GONE
        styleChip(tvManualBadge, R.color.manual_yellow, R.color.black)
        if (manual) {
            btnManual.text = "수동 ON"
            btnManual.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.orange_sim))
            btnManual.setTextColor(Color.WHITE)
        } else {
            btnManual.text = "수동"
            btnManual.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            btnManual.setTextColor(ContextCompat.getColor(ctx, R.color.royal_blue))
        }
        val bgRes = if (manual) R.drawable.bg_field_manual else R.drawable.bg_field_calc
        etWeight1.setBackgroundResource(bgRes)
        etWeight2.setBackgroundResource(bgRes)
        etWeight1.isEnabled = manual
        etWeight2.isEnabled = manual
        etNet.isEnabled = false
    }

    private fun updateModeUi() {
        val ctx = context ?: return
        tvModeChip.text = when (mode) {
            Mode.FIRST -> "1차 대기"
            Mode.SECOND -> "2차 대기"
            Mode.SINGLE -> "1회"
        }
        styleChip(tvModeChip, R.color.royal_blue_light, R.color.royal_blue)

        val blueTint = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.royal_blue))
        val transparent = ColorStateList.valueOf(Color.TRANSPARENT)
        val blueText = ContextCompat.getColor(ctx, R.color.royal_blue)
        styleModeButton(btnFirst, mode == Mode.FIRST, blueTint, transparent, blueText, Color.WHITE)
        styleModeButton(btnSecond, mode == Mode.SECOND, blueTint, transparent, blueText, Color.WHITE)
        styleModeButton(btnSingle, mode == Mode.SINGLE, blueTint, transparent, blueText, Color.WHITE)
    }

    private fun styleModeButton(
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
        val lossKg = parseNum(etLossKg.text) ?: 0.0
        val net: Double? = if (w1 == null) null else WeighMath.calcNet(w1, w2 ?: 0.0, 0.0, lossKg).netWeight
        updating = true
        etNet.setText(if (net == null) "" else fmtWeight(net))
        if (showPriceCached) {
            val price = parseNum(etUnitPrice.text) ?: 0.0
            val amount = if (net == null) 0L else WeighMath.calcAmount(net, "kg", "kg", price)
            etAmount.setText(fmtWon(amount.toDouble()))
        }
        updating = false
    }

    private fun renderTick() {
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
            if (!manual) {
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
            }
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

        if (!manual) {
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
                Mode.SINGLE -> {
                    etWeight1.setText(if (kg != null) fmtWeight(kg) else "")
                    etWeight2.setText("")
                }
            }
            updating = false
        }
        recomputeDisplayNet()
    }

    /** 무게 원문 8바이트를 상태 줄에 보여 줄 수 있게 앞뒤 공백을 지우고 제어문자는 '?' 로 바꾼다. */
    private fun printableWeightText(weightText: String): String {
        val t = weightText.trim()
        if (t.isEmpty()) return "(빈칸)"
        return t.map { if (it.code < 0x20 || it.code == 0x7F) '?' else it }.joinToString("")
    }

    private fun buildInput(weight: Double, unstable: Boolean): WeighInput {
        val unitPrice = if (showPriceCached) (parseNum(etUnitPrice.text) ?: 0.0) else 0.0
        return WeighInput(
            vehicleNo = etVehicle.text.toString().trim(),
            weight = weight,
            companyAffil = etCompany.text.toString().trim(),
            itemName = etItem.text.toString().trim(),
            customer = etCustomer.text.toString().trim(),
            driver = etDriver.text.toString().trim(),
            manager = etManager.text.toString().trim(),
            passengers = parseNum(etPassengers.text)?.toInt() ?: 0,
            direction = selectedDirection(),
            lossKg = parseNum(etLossKg.text) ?: 0.0,
            unitPrice = unitPrice,
            memo = etNote.text.toString().trim(),
            unstable = unstable,
            unit = "kg"
        )
    }

    private fun onSaveClicked() {
        val act = activity as? MainActivity ?: return
        val vehicle = etVehicle.text.toString().trim()
        val item = etItem.text.toString().trim()
        val customer = etCustomer.text.toString().trim()
        if (vehicle.isEmpty()) {
            toast("차량 번호를 입력하세요.")
            etVehicle.requestFocus()
            return
        }
        if (item.isEmpty()) {
            toast("품 명을 입력하세요.")
            etItem.requestFocus()
            return
        }
        if (customer.isEmpty()) {
            toast("거 래 처를 입력하세요.")
            etCustomer.requestFocus()
            return
        }

        var weight = 0.0
        var unstable = false
        var manualSecond = 0.0
        var manualTwoWeight = false

        if (manual) {
            val w1 = parseNum(etWeight1.text)
            if (w1 == null) {
                toast("수동 모드: 1차 중량을 입력하세요.")
                etWeight1.requestFocus()
                return
            }
            manualSecond = parseNum(etWeight2.text) ?: 0.0
            if (mode == Mode.SECOND) {
                if (manualSecond == 0.0) {
                    toast("수동 모드: 2차 중량을 입력하세요.")
                    etWeight2.requestFocus()
                    return
                }
                weight = manualSecond
            } else {
                weight = w1
                if (mode == Mode.SINGLE && manualSecond > 0.0) manualTwoWeight = true
            }
        } else {
            val frame = pendingFrame ?: act.latestFrame
            val state = act.sourceState
            val connected = state == "sim" || state == "connected"
            if (frame == null || !connected) {
                toast(
                    if (state == "listening") "NetEye 접속 대기 중입니다. 수동 입력은 사용할 수 있습니다."
                    else "저울 연결이 끊겨 있습니다. 수동 입력은 사용할 수 있습니다."
                )
                return
            }
            if (frame.isOverload) {
                toast("과부하(OL) 상태에서는 계량할 수 없습니다.")
                return
            }
            if (frame.isUnstable && !allowUnstableCached) {
                toast("중량 불안정(US) — 안정된 후 계량하세요.")
                return
            }
            if (!frame.isStable && !frame.isUnstable) {
                toast("계량할 수 없는 상태입니다 (${frame.status})")
                return
            }
            val kg = frame.weightKg
            if (kg == null) {
                toast("무게를 읽지 못했습니다.")
                return
            }
            weight = kg.toDouble()
            unstable = frame.isUnstable
        }

        when (mode) {
            Mode.FIRST -> {
                val existing = db.findWaitingByVehicle(vehicle)
                if (existing != null) {
                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle("2차 계량으로 전환")
                        .setMessage("$vehicle 차량의 1차 대기 기록이 있습니다.\n2차 계량으로 전환할까요?")
                        .setPositiveButton("전환") { dialog, _ ->
                            dialog.dismiss()
                            loadSecondWeighing(existing)
                        }
                        .setNegativeButton("취소", null)
                        .show()
                    return
                }
                try {
                    val saved = db.saveFirst(buildInput(weight, unstable))
                    currentRecord = saved
                    mode = Mode.SECOND
                    updateModeUi()
                    etWeight1.setText(fmtWeight(saved.firstWeight))
                    toast("1차 계량 저장 — ${saved.ticketNo}" + if (unstable) " (불안정 중량으로 저장됨)" else "")
                    act.notifyDataChanged()
                    refreshVehicleAdapter()
                    renderTick()
                } catch (e: Exception) {
                    toast("저장 오류: ${e.message}")
                }
            }
            Mode.SECOND -> {
                val rec = currentRecord ?: db.findWaitingByVehicle(vehicle)
                if (rec == null) {
                    toast("2차 계량할 1차 대기 기록이 없습니다. 먼저 1차 계량하세요.")
                    return
                }
                try {
                    val updated = db.completeSecond(rec.id, buildInput(weight, unstable), weight)
                    toast("계량 완료 — 실중량 ${fmtWeight(updated.netWeight)} kg" + if (unstable) " (불안정 중량으로 저장됨)" else "")
                    afterCompleted(updated, act)
                } catch (e: Exception) {
                    toast("저장 오류: ${e.message}")
                }
            }
            Mode.SINGLE -> {
                try {
                    val input = buildInput(weight, unstable)
                    val saved = if (manual && manualTwoWeight) {
                        val w1 = parseNum(etWeight1.text) ?: weight
                        db.saveManual(input, w1, manualSecond)
                    } else {
                        db.saveSingle(input)
                    }
                    toast("계량 완료(1회) — 실중량 ${fmtWeight(saved.netWeight)} kg" + if (unstable) " (불안정 중량으로 저장됨)" else "")
                    afterCompleted(saved, act)
                } catch (e: Exception) {
                    toast("저장 오류: ${e.message}")
                }
            }
        }
    }

    private fun afterCompleted(rec: Weighing, act: MainActivity) {
        resetForm(clearAll = true)
        act.notifyDataChanged()
        refreshVehicleAdapter()
        if (db.getBool("auto_print", true)) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("계량 완료 — ${rec.ticketNo}")
                .setMessage("${rec.vehicleNo} · 실중량 ${fmtWeight(rec.netWeight)} kg\n계량증명서를 공유하거나 인쇄할까요?")
                .setPositiveButton("PDF 공유") { dialog, _ ->
                    dialog.dismiss()
                    shareSlip(rec)
                }
                .setNeutralButton("인쇄") { dialog, _ ->
                    dialog.dismiss()
                    printSlip(rec)
                }
                .setNegativeButton("닫기", null)
                .show()
        }
    }

    fun loadSecondWeighing(rec: Weighing) {
        if (!isAdded || !::etVehicle.isInitialized) return
        currentRecord = rec
        mode = Mode.SECOND
        manual = false
        updating = true
        etVehicle.setText(rec.vehicleNo)
        etCompany.setText(rec.companyAffil)
        etItem.setText(rec.itemName)
        etCustomer.setText(rec.customer)
        etDriver.setText(rec.driver)
        etManager.setText(rec.manager)
        etPassengers.setText(if (rec.passengers > 0) rec.passengers.toString() else "")
        etLossKg.setText(if (rec.lossKg > 0.0) fmtWeight(rec.lossKg) else "")
        etNote.setText(rec.memo)
        etUnitPrice.setText(if (showPriceCached && rec.unitPrice > 0.0) fmtPrice(rec.unitPrice) else "")
        setDirection(rec.direction)
        etWeight1.setText(fmtWeight(rec.firstWeight))
        etWeight2.setText("")
        etNet.setText("")
        updating = false
        updateManualUi()
        updateModeUi()
        renderTick()
    }

    private fun shareSlip(rec: Weighing) {
        try {
            val ctx = requireContext()
            val file = SlipPdfGenerator.generate(ctx, rec, db.getSettings(), showPriceCached)
            SlipPdfGenerator.sharePdf(ctx, file, "계량증명서_${rec.ticketNo}")
        } catch (e: Exception) {
            toast("계량증명서 생성 오류: ${e.message}")
        }
    }

    private fun printSlip(rec: Weighing) {
        try {
            val ctx = requireContext()
            val file = SlipPdfGenerator.generate(ctx, rec, db.getSettings(), showPriceCached)
            SlipPdfGenerator.printPdf(ctx, file, "계량증명서_${rec.ticketNo}")
        } catch (e: Exception) {
            toast("계량증명서 생성 오류: ${e.message}")
        }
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

    private fun fmtPrice(v: Double): String {
        return DecimalFormat("#,##0.###", DecimalFormatSymbols(Locale.US)).format(v)
    }

    private fun fmtWon(v: Double): String {
        return DecimalFormat("#,##0", DecimalFormatSymbols(Locale.US)).format(v)
    }
}
