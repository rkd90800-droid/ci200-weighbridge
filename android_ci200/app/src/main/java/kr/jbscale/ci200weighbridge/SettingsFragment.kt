package kr.jbscale.ci200weighbridge

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.Locale

class SettingsFragment : Fragment() {

    private lateinit var db: WeighbridgeDb
    private lateinit var rgTcpMode: RadioGroup
    private lateinit var rbModeServer: android.widget.RadioButton
    private lateinit var rbModeClient: android.widget.RadioButton
    private lateinit var tvMyIp: TextView
    private lateinit var tvIpHint: TextView
    private lateinit var btnRefreshIp: MaterialButton
    private lateinit var rowListenPort: View
    private lateinit var rowClientTarget: View
    private lateinit var etListenPort: EditText
    private lateinit var etHost: EditText
    private lateinit var etPort: EditText
    private lateinit var swSim: SwitchCompat
    private lateinit var btnConnect: MaterialButton
    private lateinit var tvConnStatus: TextView
    private lateinit var tvMonitorSummary: TextView
    private lateinit var svMonitorLog: ScrollView
    private lateinit var tvMonitorLog: TextView
    private lateinit var btnClearLog: MaterialButton
    private lateinit var swUnstable: SwitchCompat
    private lateinit var swPopup: SwitchCompat
    private lateinit var swPrice: SwitchCompat
    private lateinit var swAutoPrint: SwitchCompat
    private lateinit var spDecimalPlaces: Spinner
    private lateinit var tvDecimalHint: TextView
    private lateinit var etDeviceId: EditText
    private lateinit var swCommandModePoll: SwitchCompat
    private lateinit var etCompanyName: EditText
    private lateinit var etCompanyPhone: EditText
    private lateinit var etCompanyFax: EditText
    private lateinit var etCompanyAddr: EditText
    private lateinit var etTicketPrefix: EditText
    private lateinit var btnSaveSettings: MaterialButton
    private lateinit var btnVehicleManage: MaterialButton
    private lateinit var tvVehicleCount: TextView

    private var loading = false
    private var decimalPosition = 0

    private val decimalLabels = listOf(
        "자동(저울 맞춤)",
        "0자리 (1,234)",
        "1자리 (1,234.5)",
        "2자리 (1,234.56)",
        "3자리 (1,234.567)"
    )
    private val decimalValues = listOf(WeightFormat.AUTO, "0", "1", "2", "3")

    private val stateListener: (String) -> Unit = { state -> updateConnStatus(state) }
    private val monitorListener: () -> Unit = { renderMonitor(false) }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_settings, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val act = requireActivity() as MainActivity
        db = act.db
        bindViews(view)
        setupDecimalSpinner()
        loadSettings()
        setupListeners()
        act.addStateListener(stateListener)
        act.addMonitorListener(monitorListener)
        updateConnStatus(act.sourceState)
        refreshVehicleCount()
        renderMonitor(true)
    }

    override fun onDestroyView() {
        val act = activity as? MainActivity
        act?.removeStateListener(stateListener)
        act?.removeMonitorListener(monitorListener)
        super.onDestroyView()
    }

    fun onShown() {
        if (!isAdded || view == null || !::db.isInitialized) return
        val act = activity as? MainActivity
        refreshMyIp()
        updateConnStatus(act?.sourceState ?: "disconnected")
        refreshVehicleCount()
        refreshDecimalHint()
        renderMonitor(true)
    }

    private fun bindViews(view: View) {
        rgTcpMode = view.findViewById(R.id.rgTcpMode)
        rbModeServer = view.findViewById(R.id.rbModeServer)
        rbModeClient = view.findViewById(R.id.rbModeClient)
        tvMyIp = view.findViewById(R.id.tvMyIp)
        tvIpHint = view.findViewById(R.id.tvIpHint)
        btnRefreshIp = view.findViewById(R.id.btnRefreshIp)
        rowListenPort = view.findViewById(R.id.rowListenPort)
        rowClientTarget = view.findViewById(R.id.rowClientTarget)
        etListenPort = view.findViewById(R.id.etListenPort)
        etHost = view.findViewById(R.id.etHost)
        etPort = view.findViewById(R.id.etPort)
        swSim = view.findViewById(R.id.swSim)
        btnConnect = view.findViewById(R.id.btnConnect)
        tvConnStatus = view.findViewById(R.id.tvConnStatus)
        tvMonitorSummary = view.findViewById(R.id.tvMonitorSummary)
        svMonitorLog = view.findViewById(R.id.svMonitorLog)
        tvMonitorLog = view.findViewById(R.id.tvMonitorLog)
        btnClearLog = view.findViewById(R.id.btnClearLog)
        swUnstable = view.findViewById(R.id.swUnstable)
        swPopup = view.findViewById(R.id.swPopup)
        swPrice = view.findViewById(R.id.swPrice)
        swAutoPrint = view.findViewById(R.id.swAutoPrint)
        spDecimalPlaces = view.findViewById(R.id.spDecimalPlaces)
        tvDecimalHint = view.findViewById(R.id.tvDecimalHint)
        etDeviceId = view.findViewById(R.id.etDeviceId)
        swCommandModePoll = view.findViewById(R.id.swCommandModePoll)
        etCompanyName = view.findViewById(R.id.etCompanyName)
        etCompanyPhone = view.findViewById(R.id.etCompanyPhone)
        etCompanyFax = view.findViewById(R.id.etCompanyFax)
        etCompanyAddr = view.findViewById(R.id.etCompanyAddr)
        etTicketPrefix = view.findViewById(R.id.etTicketPrefix)
        btnSaveSettings = view.findViewById(R.id.btnSaveSettings)
        btnVehicleManage = view.findViewById(R.id.btnVehicleManage)
        tvVehicleCount = view.findViewById(R.id.tvVehicleCount)
    }

    private fun loadSettings() {
        loading = true
        val s = db.getSettings()
        val server = (s["tcp_mode"] ?: "SERVER").trim().uppercase(Locale.US) != "CLIENT"
        rbModeServer.isChecked = server
        rbModeClient.isChecked = !server
        etListenPort.setText(s["tcp_listen_port"] ?: "4001")
        etHost.setText(s["tcp_host"] ?: "10.11.105.123")
        etPort.setText(s["tcp_port"] ?: "5051")
        swSim.isChecked = (s["sim_mode"] ?: "1") == "1"
        swUnstable.isChecked = (s["allow_unstable"] ?: "1") == "1"
        swPopup.isChecked = (s["vehicle_popup_enabled"] ?: "1") == "1"
        swPrice.isChecked = (s["show_price"] ?: "0") == "1"
        swAutoPrint.isChecked = (s["auto_print"] ?: "1") == "1"
        etCompanyName.setText(s["company_name"] ?: "")
        etCompanyPhone.setText(s["company_phone"] ?: "")
        etCompanyFax.setText(s["company_fax"] ?: "")
        etCompanyAddr.setText(s["company_addr"] ?: "")
        etTicketPrefix.setText(s["ticket_prefix"] ?: "W")
        val dp = (s[WeightFormat.SETTING_KEY] ?: WeightFormat.AUTO).trim().uppercase(Locale.US)
        decimalPosition = decimalValues.indexOf(dp).let { if (it >= 0) it else 0 }
        spDecimalPlaces.setSelection(decimalPosition, false)
        etDeviceId.setText(Ci200Protocol.normalizeDeviceId(s["device_id"]))
        swCommandModePoll.isChecked = (s[WeighbridgeDb.SETTING_COMMAND_MODE_POLL] ?: "1").trim() == "1"
        loading = false
        updateModeVisibility()
        refreshMyIp()
        refreshDecimalHint()
    }

    /** 소수점 자리수 스피너: 바꾸는 즉시 DB 에 저장해 계량 화면에 바로 반영되게 한다. */
    private fun setupDecimalSpinner() {
        loading = true
        val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_item, decimalLabels)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spDecimalPlaces.adapter = adapter
        spDecimalPlaces.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (loading) return
                if (position == decimalPosition) return
                decimalPosition = position
                val value = decimalValues.getOrElse(position) { WeightFormat.AUTO }
                db.setSetting(WeightFormat.SETTING_KEY, value)
                refreshDecimalHint()
                toast("소수점 자리수: ${decimalLabels.getOrElse(position) { decimalLabels[0] }}")
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun refreshDecimalHint() {
        if (!isAdded || !::tvDecimalHint.isInitialized || !::db.isInitialized) return
        val detected = (db.getSetting(WeightFormat.DETECTED_KEY) ?: "0").trim().toIntOrNull()
            ?.coerceIn(0, WeightFormat.MAX_DECIMALS) ?: 0
        tvDecimalHint.text = "자동(저울 맞춤)은 연결된 CI-200 표시의 소수 자리수를 그대로 따라갑니다. (현재 감지 ${detected}자리)"
    }

    private fun setupListeners() {
        rgTcpMode.setOnCheckedChangeListener { _, checkedId ->
            if (loading) return@setOnCheckedChangeListener
            val server = checkedId == R.id.rbModeServer
            db.setSetting("tcp_mode", if (server) "SERVER" else "CLIENT")
            saveConnectionSettings()
            updateModeVisibility()
            val act = activity as? MainActivity
            if (act != null && !swSim.isChecked && isWifiRunning(act.sourceState)) {
                act.restartSource()
            }
        }
        btnRefreshIp.setOnClickListener { refreshMyIp(true) }
        btnClearLog.setOnClickListener {
            (activity as? MainActivity)?.clearMonitor()
            renderMonitor(true)
        }
        swSim.setOnCheckedChangeListener { _, isChecked ->
            if (loading) return@setOnCheckedChangeListener
            db.setSetting("sim_mode", if (isChecked) "1" else "0")
            if (!isChecked) saveConnectionSettings()
            toast(if (isChecked) "시뮬레이터 모드로 전환합니다." else "시뮬레이터를 끄고 Wi-Fi 연결을 시작합니다.")
            (activity as? MainActivity)?.restartSource()
        }
        swUnstable.setOnCheckedChangeListener { _, isChecked ->
            if (loading) return@setOnCheckedChangeListener
            db.setSetting("allow_unstable", if (isChecked) "1" else "0")
        }
        swPopup.setOnCheckedChangeListener { _, isChecked ->
            if (loading) return@setOnCheckedChangeListener
            db.setSetting("vehicle_popup_enabled", if (isChecked) "1" else "0")
        }
        swPrice.setOnCheckedChangeListener { _, isChecked ->
            if (loading) return@setOnCheckedChangeListener
            db.setSetting("show_price", if (isChecked) "1" else "0")
        }
        swAutoPrint.setOnCheckedChangeListener { _, isChecked ->
            if (loading) return@setOnCheckedChangeListener
            db.setSetting("auto_print", if (isChecked) "1" else "0")
        }
        swCommandModePoll.setOnCheckedChangeListener { _, isChecked ->
            if (loading) return@setOnCheckedChangeListener
            db.setSetting(WeighbridgeDb.SETTING_COMMAND_MODE_POLL, if (isChecked) "1" else "0")
            // 재연결 없이 바로 폴링을 시작/중지한다
            (activity as? MainActivity)?.onPollSettingChanged()
            val interval = WeighbridgeDb.clampPollIntervalMs(db.getSetting(WeighbridgeDb.SETTING_POLL_INTERVAL_MS))
            toast(
                if (isChecked) "F31=4 명령 모드: ${interval}ms 마다 중량을 자동 요청합니다."
                else "중량 자동 요청을 껐습니다."
            )
        }
        btnSaveSettings.setOnClickListener { saveAll() }
        btnConnect.setOnClickListener { onConnectClicked() }
        btnVehicleManage.setOnClickListener { showVehicleListDialog() }
    }

    private fun listenPortValue(): Int {
        return (etListenPort.text.toString().trim().toIntOrNull() ?: 4001).coerceIn(1, 65535)
    }

    private fun saveConnectionSettings() {
        val server = rbModeServer.isChecked
        val listenPort = listenPortValue()
        val host = etHost.text.toString().trim().ifEmpty { "10.11.105.123" }
        val port = (etPort.text.toString().trim().toIntOrNull() ?: 5051).coerceIn(1, 65535)
        etListenPort.setText(listenPort.toString())
        val values = LinkedHashMap<String, String>()
        values["tcp_mode"] = if (server) "SERVER" else "CLIENT"
        values["tcp_listen_port"] = listenPort.toString()
        values["tcp_host"] = host
        values["tcp_port"] = port.toString()
        db.setSettings(values)
    }

    private fun updateModeVisibility() {
        if (!::rowListenPort.isInitialized) return
        val server = rbModeServer.isChecked
        rowListenPort.visibility = if (server) View.VISIBLE else View.GONE
        rowClientTarget.visibility = if (server) View.GONE else View.VISIBLE
        tvIpHint.text = if (server) {
            "NetEye 설정의 Client Mode Target(Server) IP 에 위 내 폰 IP 를, Target Port 에 수신 대기 포트(${listenPortValue()})를 입력하세요."
        } else {
            "클라이언트 모드에서는 폰이 NetEye 의 WAN IP:Listen Port 로 직접 접속합니다. (NetEye가 Server 모드일 때)"
        }
    }

    private fun refreshMyIp(showToast: Boolean = false) {
        if (!isAdded || !::tvMyIp.isInitialized) return
        val ip = NetworkUtils.currentWifiIpv4()
        val iface = NetworkUtils.wifiInterfaceName()
        tvMyIp.text = when {
            ip != null && iface != null -> "내 폰 IP: $ip ($iface)"
            ip != null -> "내 폰 IP: $ip"
            else -> "내 폰 IP: Wi-Fi 연결 없음"
        }
        if (showToast) {
            toast(if (ip != null) "내 폰 IP: $ip" else "Wi-Fi에 연결된 상태가 아닙니다.")
        }
    }

    private fun saveAll() {
        saveConnectionSettings()
        val values = LinkedHashMap<String, String>()
        values["sim_mode"] = if (swSim.isChecked) "1" else "0"
        values["allow_unstable"] = if (swUnstable.isChecked) "1" else "0"
        values["vehicle_popup_enabled"] = if (swPopup.isChecked) "1" else "0"
        values["show_price"] = if (swPrice.isChecked) "1" else "0"
        values["auto_print"] = if (swAutoPrint.isChecked) "1" else "0"
        values[WeighbridgeDb.SETTING_COMMAND_MODE_POLL] = if (swCommandModePoll.isChecked) "1" else "0"
        values[WeightFormat.SETTING_KEY] = decimalValues.getOrElse(spDecimalPlaces.selectedItemPosition) { WeightFormat.AUTO }
        val deviceId = Ci200Protocol.normalizeDeviceId(etDeviceId.text?.toString())
        etDeviceId.setText(deviceId)
        values["device_id"] = deviceId
        values["company_name"] = etCompanyName.text.toString().trim()
        values["company_phone"] = etCompanyPhone.text.toString().trim()
        values["company_fax"] = etCompanyFax.text.toString().trim()
        values["company_addr"] = etCompanyAddr.text.toString().trim()
        values["ticket_prefix"] = etTicketPrefix.text.toString().trim().ifEmpty { "W" }
        db.setSettings(values)
        toast("설정을 저장했습니다.")
        (activity as? MainActivity)?.restartSource()
    }

    private fun isWifiRunning(state: String): Boolean {
        return state == "connected" || state == "listening" || state == "connecting" || state == "reconnecting"
    }

    private fun onConnectClicked() {
        val act = activity as? MainActivity ?: return
        val state = act.sourceState
        if (state == "sim") {
            // 시뮬레이터를 끄고 곧바로 Wi-Fi 연결로 전환 (sim_mode=0 저장)
            if (swSim.isChecked) {
                swSim.isChecked = false
            } else {
                saveConnectionSettings()
                act.restartSource()
            }
            return
        }
        if (isWifiRunning(state)) {
            act.stopSource()
            toast("연결을 해제했습니다.")
            return
        }
        // 연결 전 시뮬레이터가 켜져 있으면 자동으로 끄고 저장한다
        if (swSim.isChecked) {
            loading = true
            swSim.isChecked = false
            loading = false
        }
        db.setSetting("sim_mode", "0")
        saveConnectionSettings()
        act.restartSource()
        toast(
            if (rbModeServer.isChecked) "TCP 서버 대기 시작 — 포트 ${listenPortValue()}"
            else "TCP 클라이언트 접속 시작 — ${etHost.text.toString().trim()}:${etPort.text.toString().trim()}"
        )
    }

    private fun updateConnStatus(state: String) {
        if (!isAdded || !::tvConnStatus.isInitialized) return
        val act = activity as? MainActivity
        val serverMode = rbModeServer.isChecked
        val text = when (state) {
            "sim" -> "SIM 동작 중 — 시뮬레이터로 시험 중입니다. 'Wi-Fi 연결'을 누르면 시뮬레이터를 끄고 Wi-Fi로 전환합니다."
            "listening" -> {
                val ip = NetworkUtils.chooseBestIpv4(NetworkUtils.listIpv4()) ?: "폰 IP 확인 필요"
                val p = act?.activeListenPort ?: listenPortValue()
                "서버 대기 중 — 포트 $p 에서 NetEye 접속을 기다립니다. (내 폰 IP $ip → NetEye Target IP)"
            }
            "connected" -> {
                val peer = act?.sourcePeer ?: ""
                if (serverMode && act?.isTcpServerMode != false) {
                    "NetEye 접속됨${if (peer.isNotEmpty()) " ($peer)" else ""} — 데이터 수신 중"
                } else {
                    "Wi-Fi 연결됨 — ${etHost.text.toString().trim()} : ${etPort.text.toString().trim()}"
                }
            }
            "connecting" -> "연결 중…"
            "reconnecting" -> "연결이 끊겨 2초 후 재연결합니다…"
            "error" -> if (serverMode) "오류 — 포트 ${listenPortValue()} 를 열지 못했습니다. 잠시 후 다시 시도합니다."
            else "연결 실패 — IP/포트와 Wi-Fi 컨버터 설정을 확인하세요."
            "disconnected" -> "연결 해제됨"
            else -> state
        }
        btnConnect.text = when {
            state == "sim" -> "Wi-Fi 연결"
            isWifiRunning(state) -> "연결 해제"
            else -> "연결"
        }
        tvConnStatus.text = text
    }

    private fun renderMonitor(force: Boolean) {
        if (!isAdded || !::tvMonitorLog.isInitialized) return
        val act = activity as? MainActivity ?: return
        if (!force && !isVisible) return
        tvMonitorSummary.text = act.monitorLastRxText()
        val entries = act.monitorSnapshot()
        val tail = if (entries.size > MONITOR_MAX_LINES) entries.subList(entries.size - MONITOR_MAX_LINES, entries.size) else entries
        tvMonitorLog.text = if (tail.isEmpty()) {
            "(아직 수신된 데이터가 없습니다)"
        } else {
            tail.joinToString("\n") { "${it.time} ${it.text}" }
        }
        svMonitorLog.post { svMonitorLog.fullScroll(View.FOCUS_DOWN) }
    }

    private fun refreshVehicleCount() {
        if (!isAdded || !::db.isInitialized || !::tvVehicleCount.isInitialized) return
        val count = db.listVehicles().size
        tvVehicleCount.text = "등록 차량 ${count}대"
    }

    // ------------------------------------------------------------------
    // 차량등록 관리
    // ------------------------------------------------------------------
    private fun showVehicleListDialog() {
        val ctx = context ?: return
        val view = layoutInflater.inflate(R.layout.dialog_vehicle_list, null)
        val rv = view.findViewById<RecyclerView>(R.id.rvVehicles)
        val tvNoVehicles = view.findViewById<TextView>(R.id.tvNoVehicles)
        val btnNew = view.findViewById<MaterialButton>(R.id.btnNewVehicle)
        val adapter = VehicleAdapter()
        adapter.weightFormat = WeightFormatConfig.from(db.getSettings())
        rv.layoutManager = LinearLayoutManager(ctx)
        rv.adapter = adapter

        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle("차량등록 관리")
            .setView(view)
            .setNegativeButton("닫기", null)
            .create()

        fun refresh() {
            val list = db.listVehicles()
            adapter.setItems(list)
            tvNoVehicles.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            rv.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
            refreshVehicleCount()
        }

        adapter.onEdit = { v -> showVehicleEditDialog(v) { refresh() } }
        adapter.onDelete = { v -> confirmDeleteVehicle(v) { refresh() } }
        btnNew.setOnClickListener { showVehicleEditDialog(null) { refresh() } }
        refresh()
        dialog.show()
    }

    private fun showVehicleEditDialog(existing: Vehicle?, onDone: () -> Unit) {
        val ctx = context ?: return
        val view = layoutInflater.inflate(R.layout.dialog_vehicle_edit, null)
        val etPlate = view.findViewById<EditText>(R.id.etVPlate)
        val etCompany = view.findViewById<EditText>(R.id.etVCompany)
        val etItem = view.findViewById<EditText>(R.id.etVItem)
        val etCustomer = view.findViewById<EditText>(R.id.etVCustomer)
        val etDriver = view.findViewById<EditText>(R.id.etVDriver)
        val etManager = view.findViewById<EditText>(R.id.etVManager)
        val etTare = view.findViewById<EditText>(R.id.etVTare)
        val etPassengers = view.findViewById<EditText>(R.id.etVPassengers)
        val spDirection = view.findViewById<Spinner>(R.id.spVDirection)
        val etMemo = view.findViewById<EditText>(R.id.etVMemo)
        val weightFormat = WeightFormatConfig.from(db.getSettings())

        val dirAdapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_item, listOf("입고", "출고"))
        dirAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spDirection.adapter = dirAdapter

        if (existing != null) {
            etPlate.setText(existing.plate)
            etCompany.setText(existing.companyAffil)
            etItem.setText(existing.itemName)
            etCustomer.setText(existing.customer)
            etDriver.setText(existing.driver)
            etManager.setText(existing.manager)
            etTare.setText(if (existing.tareWeight > 0.0) weightFormat.format(existing.tareWeight) else "")
            etPassengers.setText(if (existing.passengers > 0) existing.passengers.toString() else "")
            spDirection.setSelection(if (existing.direction == "출고") 1 else 0)
            etMemo.setText(existing.memo)
        }

        val builder = MaterialAlertDialogBuilder(ctx)
            .setTitle(if (existing == null) "차량 등록" else "차량 수정")
            .setView(view)
            .setPositiveButton("저장", null)
            .setNegativeButton("취소", null)
        if (existing != null) builder.setNeutralButton("삭제", null)
        val dialog = builder.create()

        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val plate = etPlate.text.toString().trim()
                if (plate.isEmpty()) {
                    Toast.makeText(ctx, "차량번호를 입력하세요.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val dir = if (spDirection.selectedItemPosition == 1) "출고" else "입고"
                val v = Vehicle(
                    plate = plate,
                    companyAffil = etCompany.text.toString().trim(),
                    customer = etCustomer.text.toString().trim(),
                    itemName = etItem.text.toString().trim(),
                    driver = etDriver.text.toString().trim(),
                    manager = etManager.text.toString().trim(),
                    tareWeight = etTare.text.toString().trim().replace(",", "").replace(" ", "").toDoubleOrNull() ?: 0.0,
                    passengers = etPassengers.text.toString().trim().toIntOrNull() ?: 0,
                    direction = dir,
                    memo = etMemo.text.toString().trim()
                )
                db.saveVehicle(v)
                Toast.makeText(ctx, "차량 $plate 저장했습니다.", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                onDone()
            }
            if (existing != null) {
                dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener {
                    confirmDeleteVehicle(existing) {
                        dialog.dismiss()
                        onDone()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun confirmDeleteVehicle(v: Vehicle, onDeleted: () -> Unit) {
        val ctx = context ?: return
        MaterialAlertDialogBuilder(ctx)
            .setTitle("차량 삭제")
            .setMessage("등록 차량 ${v.plate} 를 삭제할까요?")
            .setPositiveButton("삭제") { _, _ ->
                db.deleteVehicle(v.plate)
                onDeleted()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun toast(message: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val MONITOR_MAX_LINES = 25
    }
}
