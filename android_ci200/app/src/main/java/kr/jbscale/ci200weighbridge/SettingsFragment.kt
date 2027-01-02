package kr.jbscale.ci200weighbridge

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
import com.google.android.material.button.MaterialButton
import java.util.Locale

/**
 * 설정 탭 (v2.0.0) — 원격 모니터에 필요한 것만 깔끔한 카드로 모았다.
 *  1. 원격 연결 (Wi-Fi / LTE) — TCP 서버/클라이언트 · IP · 포트 · 내 폰 IP · 시뮬레이터 · 연결
 *  2. 저울 설정 — Device ID(F26) · 소수점 자리수 · F31=4 명령 모드 · Menu-2207=6 안내
 *  3. 통신 모니터 — ASCII/HEX 원시 로그 (접기/펼치기 · 로그 지우기)
 * 계근·증명서용 설정 키(회사 정보 등)는 DB 에 그대로 두고 건드리지 않는다.
 */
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
    private lateinit var btnToggleMonitor: MaterialButton
    private lateinit var monitorBody: View
    private lateinit var spDecimalPlaces: Spinner
    private lateinit var tvDecimalHint: TextView
    private lateinit var etDeviceId: EditText
    private lateinit var swCommandModePoll: SwitchCompat
    private lateinit var btnSaveSettings: MaterialButton

    private var loading = false
    private var decimalPosition = 0
    private var monitorExpanded = true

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
        renderMonitor(true)
        applyMonitorExpanded()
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
        btnToggleMonitor = view.findViewById(R.id.btnToggleMonitor)
        monitorBody = view.findViewById(R.id.monitorBody)
        spDecimalPlaces = view.findViewById(R.id.spDecimalPlaces)
        tvDecimalHint = view.findViewById(R.id.tvDecimalHint)
        etDeviceId = view.findViewById(R.id.etDeviceId)
        swCommandModePoll = view.findViewById(R.id.swCommandModePoll)
        btnSaveSettings = view.findViewById(R.id.btnSaveSettings)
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

    /** 소수점 자리수 스피너: 바꾸는 즉시 DB 에 저장해 모니터 화면에 바로 반영되게 한다. */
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
        tvDecimalHint.text = "자동(저울 맞춤)은 연결된 CI-600 표시의 소수 자리수를 그대로 따라갑니다. (현재 감지 ${detected}자리)"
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
        btnToggleMonitor.setOnClickListener {
            monitorExpanded = !monitorExpanded
            applyMonitorExpanded()
        }
        swSim.setOnCheckedChangeListener { _, isChecked ->
            if (loading) return@setOnCheckedChangeListener
            db.setSetting("sim_mode", if (isChecked) "1" else "0")
            if (!isChecked) saveConnectionSettings()
            toast(if (isChecked) "시뮬레이터 모드로 전환합니다." else "시뮬레이터를 끄고 원격 연결을 시작합니다.")
            (activity as? MainActivity)?.restartSource()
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
    }

    private fun applyMonitorExpanded() {
        if (!::monitorBody.isInitialized) return
        monitorBody.visibility = if (monitorExpanded) View.VISIBLE else View.GONE
        btnToggleMonitor.text = if (monitorExpanded) "접기" else "펼치기"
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
        values[WeighbridgeDb.SETTING_COMMAND_MODE_POLL] = if (swCommandModePoll.isChecked) "1" else "0"
        values[WeightFormat.SETTING_KEY] = decimalValues.getOrElse(spDecimalPlaces.selectedItemPosition) { WeightFormat.AUTO }
        val deviceId = Ci200Protocol.normalizeDeviceId(etDeviceId.text?.toString())
        etDeviceId.setText(deviceId)
        values["device_id"] = deviceId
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
            // 시뮬레이터를 끄고 곧바로 Wi-Fi/LTE 연결로 전환 (sim_mode=0 저장)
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
            "sim" -> "시뮬레이터 동작 중 — '연결'을 누르면 시뮬레이터를 끄고 원격 연결로 전환합니다."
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
                    "연결됨 — ${etHost.text.toString().trim()} : ${etPort.text.toString().trim()}"
                }
            }
            "connecting" -> "연결 중…"
            "reconnecting" -> "연결이 끊겨 2초 후 다시 연결합니다…"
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

    private fun toast(message: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val MONITOR_MAX_LINES = 25
    }
}
